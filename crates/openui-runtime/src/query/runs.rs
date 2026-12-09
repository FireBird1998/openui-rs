//! Running queries again: upstream's `invalidate`, with a remembered run that
//! belongs to the key (ADR 0013).
use super::*;

/// What a query last evaluated to call, kept so that a run can start a call
/// without evaluating the statement again, as upstream's `executeFetch` reads
/// the query's stored tool name and arguments.
#[derive(Clone, Default)]
pub(super) struct Request {
    pub(super) tool_name: String,
    pub(super) raw_tool_name: Option<Value>,
    pub(super) args: Option<Value>,
}

// A reader can visit several keys while one command is still evaluating.
// Preserve the first request and its order, but create receipts only once
// the current holders are known. A previous key can retain an older call.
#[derive(Default)]
pub(super) struct QueryRequests {
    keys: HashSet<CacheKey>,
    ordered: Vec<(CacheKey, Arc<Request>)>,
}

impl QueryRequests {
    pub(super) fn request(&mut self, key: CacheKey, request: &Arc<Request>) {
        if self.keys.insert(key.clone()) {
            self.ordered.push((key, request.clone()));
        }
    }

    /// Start the calls asked for. Finding the keys still current walks the
    /// registrations, charged to `work` first when the command has one
    /// (#457).
    pub(super) fn dispatch(
        self,
        manager: &mut QueryManager,
        remembered: Option<(CacheKey, Arc<Request>)>,
        work: Option<&mut work::Allowance>,
    ) -> Result<Vec<ToolCall>, QueryCommandError> {
        if self.ordered.is_empty() && remembered.is_none() {
            return Ok(Vec::new());
        }
        if let Some(work) = work {
            work.charge_walk("dispatch", manager.limits, manager.queries.capacity())?;
        }
        #[cfg(test)]
        walk_tests::walking("dispatch", manager.queries.capacity());
        let current: HashSet<_> = manager
            .queries
            .values()
            .filter(|q| !q.suspended())
            .map(|q| &q.key)
            .collect();
        let remembered = remembered.and_then(|(key, request)| {
            if current.contains(&key) {
                return Some((key, request));
            }
            // The delivery's cascade moved every current holder away. The
            // run is owed to the key, not forgotten: a query that returns to
            // it refetches (#119). An entry no query holds is released.
            if let Some(entry) = manager.cache.get_mut(&key) {
                entry.stale = true;
            }
            None
        });
        Ok(remembered
            .into_iter()
            .chain(self.ordered)
            .filter_map(|(key, request)| {
                if !current.contains(&key) {
                    return None;
                }
                let entry = manager.cache.get_mut(&key)?;
                entry
                    .pending
                    .is_none()
                    .then(|| start_call(&manager.owner, &manager.lifecycle, entry, key, &request))
            })
            .collect())
    }
}

impl QueryManager {
    /// Whether a run of this query must do nothing because it waits for a
    /// query it reads. The only place the rule is decided.
    pub(super) fn waits(&self, statement_id: &str) -> bool {
        self.queries
            .get(statement_id)
            .is_some_and(|q| q.waiting() || q.suspended())
    }

    /// Upstream's `invalidate`. For each named query that is registered and
    /// does not wait, in the order given: start a call for its current key,
    /// or, while that key has a call in flight, remember one more run for the
    /// key. No names means every registered query, in registration order, as
    /// upstream treats an empty list. A repeated name counts again, so it can
    /// remember a run behind the call it just started.
    pub(super) fn invalidate(&mut self, statement_ids: &[&str]) -> Vec<ToolCall> {
        let targets: Vec<String> = if statement_ids.is_empty() {
            self.order.clone()
        } else {
            statement_ids
                .iter()
                .filter(|id| self.queries.contains_key(**id))
                .map(|id| (*id).to_owned())
                .collect()
        };
        let mut calls = Vec::new();
        for id in targets {
            if self.waits(&id) {
                continue;
            }
            let Some(query) = self.queries.get(&id) else {
                continue;
            };
            let Some(entry) = self.cache.get_mut(&query.key) else {
                continue;
            };
            if entry.pending.is_some() {
                // One remembered run per key, however many are asked for.
                // It keeps the first asker's request: two queries can share
                // a key while calling different tools (ADR 0013 keys collide
                // as upstream's do).
                entry.run_again.get_or_insert_with(|| query.request.clone());
            } else {
                calls.push(start_call(
                    &self.owner,
                    &self.lifecycle,
                    entry,
                    query.key.clone(),
                    &query.request,
                ));
            }
        }
        calls
    }

    /// Retry the failed registrations after a propagation cut. Rebuild suspended
    /// readers against the accepted program and live scope before invalidating
    /// their current keys. A failed rebuild leaves the cut and receipts intact.
    pub fn retry_suspended_queries(
        &mut self,
        input: &TreeInput<'_>,
        store: &Store,
    ) -> Result<QueryUpdate, QueryCommandError> {
        // As a registration: its bookkeeping walks (the failed ids, the
        // copy, publication) are charged to an allowance of their own (#457).
        let mut book = work::Allowance::new(self.limits);
        // The failed ids are found in the order and copied (#457).
        book.charge_walk(
            "failed ids",
            self.limits,
            self.order.len().saturating_add(self.id_bytes),
        )?;
        #[cfg(test)]
        walk_tests::walking(
            "failed ids",
            self.order.len()
                + self
                    .order
                    .iter()
                    .filter(|id| self.queries.get(*id).is_some_and(|q| q.error.is_some()))
                    .map(String::len)
                    .sum::<usize>(),
        );
        let failed = self.failed_query_ids();
        let ids: Vec<_> = failed.iter().map(String::as_str).collect();
        let Some(mut plan) = self
            .readers
            .clone()
            .filter(|_| self.reader_limit.is_some() && !self.disposed)
        else {
            return self.apply(QueryCommand::Invalidate {
                statement_ids: &ids,
            });
        };
        let mut input = input.clone();
        input.result = &plan.program;
        input.shared_result = Some(&plan.program);
        let budget = EvaluationSession::with_limits(&(), plan.measured.input_bytes(), self.limits);
        book.charge_walk("copy", self.limits, self.copy_walk())?;
        let mut candidate = self.candidate();
        // Rebuild the suspended registrations, then follow any cached values
        // they uncover through ordinary propagation rounds before dispatch.
        plan.nodes = candidate.propagate(
            &input,
            store,
            &budget,
            &plan.measured,
            plan.nodes,
            plan.walk,
            cascade::Trigger::RetrySuspended,
            &mut QueryRequests::default(),
            &mut work::Allowance::new(self.limits),
        )?;
        if candidate.reader_rounds_limited {
            return Err(QueryCommandError::Limit(crate::admission::size_error()));
        }
        candidate.reader_limit = plan.retained_limit;
        candidate.reader_rounds_limited = plan.rounds_limited;
        candidate.readers = Some(plan);
        // Invalidation itself requests every ready failed key, even one with
        // cached data. Dispatching apply_node's requests too would run it twice.
        let calls = candidate.invalidate(&ids);
        let update = candidate.publish(calls, self, &mut book)?;
        *self = candidate;
        Ok(update)
    }

    /// Start the calls the registered queries are owed by rule 4 (ADR
    /// 0013), with the tool names and arguments of their last accepted
    /// registration, evaluating nothing. [`QueryCommand::Dispose`] releases
    /// every call and only a registration asks for them again, so a session
    /// whose own re-registration after [`QueryCommand::Activate`] is refused
    /// by a limit calls this to keep a query from staying idle with no
    /// result, error or call (#142). In registration order; a key shared by
    /// several queries gets one call, with the request of the first. Nothing
    /// changes while disposed or when nothing is owed.
    pub fn request_owed_calls(&mut self) -> QueryUpdate {
        if self.disposed {
            return self.idle_update();
        }
        let mut requests = QueryRequests::default();
        for id in &self.order {
            let Some(query) = self.queries.get(id).filter(|q| !q.suspended()) else {
                continue;
            };
            if self
                .cache
                .get(&query.key)
                .is_some_and(|entry| owes_call(query, entry))
            {
                requests.request(query.key.clone(), &query.request);
            }
        }
        // No allowance: the walks here are bounded by the registration that
        // was charged for them (#457, reported).
        let Ok(calls) = requests.dispatch(self, None, None) else {
            return self.idle_update();
        };
        if calls.is_empty() {
            return self.idle_update();
        }
        QueryUpdate {
            calls,
            changed: self.rebuild_snapshot(),
            ..self.idle_update()
        }
    }

    /// After a call for `key` was delivered, take the run remembered for the
    /// key, if any, with the request that was asked for, whether or not the
    /// query that asked is still registered. With no query on the key the
    /// run is forgotten.
    /// The caller charges the walk of the registrations first (#457).
    pub(super) fn take_remembered(&mut self, key: CacheKey) -> Option<(CacheKey, Arc<Request>)> {
        let read = self
            .queries
            .values()
            .any(|query| !query.suspended() && query.key == key);
        let entry = self.cache.get_mut(&key)?;
        let asked = entry.run_again.take()?;
        if !read || entry.pending.is_some() {
            return None;
        }
        Some((key, asked))
    }
}

impl QueryManager {
    /// End a query call that was never handed to a tool provider, if no
    /// query holds its key as current: the outcome rule 3 gives that call if
    /// delivered (ADR 0013), now, so no receipt is outstanding for a key only
    /// a previous slot holds. No data, error, fetch history or loading state
    /// changes, the entry keeps its data, a run remembered for it is
    /// forgotten, and a later completion of the identity is refused as
    /// already completed. False, and nothing changes, for a mutation call,
    /// another manager's, a completed identity, a call the manager no longer
    /// holds, or a key still current. Looking for a current holder walks the
    /// registrations, charged to the work limit first: false, and nothing
    /// changes, when the limit cannot pay for that walk (#457).
    pub fn abandon_unperformed_call(&mut self, id: &ToolCallId) -> bool {
        let Some(pending) = self.unperformed(id) else {
            return false;
        };
        let mut work = work::Allowance::new(self.limits);
        if work
            .charge_walk("holders", self.limits, self.queries.capacity())
            .is_err()
        {
            return false;
        }
        #[cfg(test)]
        walk_tests::walking("holders", self.queries.capacity());
        if self
            .queries
            .values()
            .any(|query| !query.suspended() && query.key == pending.key)
        {
            return false;
        }
        self.end_unperformed(id, &pending);
        true
    }

    /// Session integration, outside the supported interface: the session
    /// ends the query calls it held for another program's registrations.
    /// [`Self::abandon_unperformed_call`] for each of `calls`, keeping the
    /// calls it does not end, in order. The keys the queries hold as current
    /// are read once for all of them, so the work is linear in the calls and
    /// the queries (#125 item 18). Ending a call changes no query's key, so
    /// each call is decided as it would be alone.
    ///
    /// Everything is charged to the work limit before it runs (#457): the
    /// walk of the registrations, then four units per call decided, for its
    /// decision and the at most three moves that removing calls makes of it.
    /// Calls are decided from the end of the list, so removing one moves
    /// only decided calls; the calls the limit leaves undecided, at the
    /// front, are neither looked at nor moved. Nothing is decided when the
    /// limit cannot pay for the walk of the registrations.
    #[doc(hidden)]
    pub fn abandon_unperformed_calls<T>(
        &mut self,
        calls: &mut Vec<T>,
        id: impl Fn(&T) -> &ToolCallId,
    ) {
        if calls.is_empty() {
            return;
        }
        let limits = self.limits;
        let mut work = work::Allowance::new(limits);
        if work
            .charge_walk("holders", limits, self.queries.capacity())
            .is_err()
        {
            return;
        }
        let decided = calls.len().min(work.left() / 4);
        if decided == 0
            || work
                .charge_walk("decided calls", limits, decided.saturating_mul(4))
                .is_err()
        {
            return;
        }
        #[cfg(test)]
        walk_tests::walking("holders", self.queries.capacity());
        let current: HashSet<CacheKey> = self
            .queries
            .values()
            .filter(|query| !query.suspended())
            .map(|query| query.key.clone())
            .collect();
        // The decided calls are the last `decided`: taking them off the end
        // moves no other call.
        #[cfg(test)]
        walk_tests::walking_part("decided calls", decided);
        let mut tail = calls.split_off(calls.len() - decided);
        #[cfg(test)]
        walk_tests::walking_part("decided calls", 2 * tail.len());
        tail.retain(|call| {
            let id = id(call);
            match self.unperformed(id).filter(|p| !current.contains(&p.key)) {
                Some(pending) => {
                    self.end_unperformed(id, &pending);
                    false
                }
                None => true,
            }
        });
        #[cfg(test)]
        walk_tests::walking_part("decided calls", tail.len());
        calls.append(&mut tail);
        #[cfg(test)]
        walk_tests::done("decided calls");
    }

    // The query call `id` names, if it is this manager's, not completed, and
    // still held by its entry.
    fn unperformed(&self, id: &ToolCallId) -> Option<Arc<PendingCall>> {
        self.check_call(id).ok()?;
        self.owned_call(id)
    }

    fn end_unperformed(&mut self, id: &ToolCallId, pending: &PendingCall) {
        if let Some(entry) = self.cache.get_mut(&pending.key) {
            entry.pending = None;
            entry.run_again = None;
        }
        id.0.consumed.store(true, Ordering::Relaxed);
    }
}

/// Start a call for an entry with none in flight. The call belongs to the
/// entry, not to the query whose request it uses.
pub(super) fn start_call(
    owner: &Arc<()>,
    lifecycle: &Arc<()>,
    entry: &mut CacheEntry,
    key: CacheKey,
    request: &Request,
) -> ToolCall {
    let pending = Arc::new(PendingCall {
        key,
        tool_name: request.tool_name.clone(),
        raw_tool_name: request.raw_tool_name.clone(),
    });
    let id = ToolCallId(Arc::new(CallIdentity {
        manager: Arc::downgrade(owner),
        lifecycle: Arc::downgrade(lifecycle),
        target: CallTarget::Query(Arc::downgrade(&pending)),
        consumed: AtomicBool::new(false),
    }));
    entry.pending = Some(pending);
    // The call is the run a stale entry owed.
    entry.stale = false;
    ToolCall {
        id,
        tool_name: request.tool_name.clone(),
        args: request.args.clone(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;

    fn evaluate(manager: &mut QueryManager, source: &str, store: &Store) -> Vec<ToolCall> {
        let library = openui_lang::Library::from_json_schema(&JsonValue::Null);
        let program = openui_lang::parse(source, &library, None);
        manager
            .apply(QueryCommand::Evaluate {
                program: &program,
                store,
            })
            .unwrap()
            .calls
    }

    // A manager with runs of `q` and `p` left on keys only previous slots
    // hold, and those two runs' calls. Its work limit then pays for the walk
    // of the registrations and `decisions` calls decided, four units each.
    // Registration needs more work, so the limit is lowered afterwards.
    fn two_abandonable_runs(decisions: usize) -> (QueryManager, Vec<ToolCall>) {
        let source = "$f = 0\nq = Query(\"t\", {f: $f}, \"q\")\np = Query(\"u\", {f: $f}, \"p\")";
        let mut store = Store::default();
        store.set("$f", Some(Value::Num(0.0))).unwrap();
        let mut manager = QueryManager::default();
        for call in evaluate(&mut manager, source, &store) {
            let value = JsonValue::String("zero".into());
            manager
                .apply(QueryCommand::Complete {
                    id: &call.id,
                    outcome: ToolOutcome::Result(Some(&value)),
                })
                .unwrap();
        }
        let runs = manager
            .apply(QueryCommand::Invalidate {
                statement_ids: &["q", "p"],
            })
            .unwrap()
            .calls;
        assert_eq!(runs.len(), 2);
        store.set("$f", Some(Value::Num(1.0))).unwrap();
        evaluate(&mut manager, source, &store);
        let work = manager.queries.capacity() + 4 * decisions;
        manager.limits = Limits::DEFAULT.with_work(work);
        (manager, runs)
    }

    #[test]
    fn a_work_limit_for_one_decision_decides_the_last_supplied_call() {
        // Review round 2 of #239: the batch walked every supplied call
        // whatever the work limit. Each call decided costs four units: its
        // decision and the moves removing calls makes of it. At a limit for
        // one, the last call is decided and the first is kept, still
        // pending, its entry left as it was.
        let (mut batch, runs) = two_abandonable_runs(1);
        let mut calls: Vec<ToolCallId> = runs.iter().map(|call| call.id.clone()).collect();
        let looked = Cell::new(0usize);
        batch.abandon_unperformed_calls(&mut calls, |id| {
            looked.set(looked.get() + 1);
            id
        });
        assert_eq!(looked.get(), 1, "one call decided");
        assert!(!runs[1].id.is_pending(), "the last run is ended");
        assert_eq!(calls.len(), 1, "the first run is kept");
        assert!(calls[0] == runs[0].id && runs[0].id.is_pending());
        // The same manager as ending the last run alone.
        let (mut alone, alone_runs) = two_abandonable_runs(1);
        assert!(alone.abandon_unperformed_call(&alone_runs[1].id));
        assert_eq!(batch.snapshot_json(), alone.snapshot_json());
        assert_eq!(batch.cache_entry_count(), alone.cache_entry_count());
        assert!(
            batch.owned_call(&runs[0].id).is_some(),
            "its entry still holds it"
        );
        // A later batch with the work decides the kept call.
        batch.abandon_unperformed_calls(&mut calls, |id| id);
        assert!(calls.is_empty() && !runs[0].id.is_pending());
    }

    #[test]
    fn calls_the_limit_leaves_undecided_are_neither_looked_at_nor_moved() {
        // Review round 3 of #239: when the one decided call ended, draining
        // it from the front shifted the 99,999 calls behind it, uncharged.
        // Calls are decided from the end, so ending one moves only decided
        // calls: the undecided front is not looked at and keeps its order.
        let (mut many, runs) = two_abandonable_runs(1);
        let mut calls: Vec<(usize, ToolCallId)> = (0..100_000)
            .map(|at| (at, runs[at % 2].id.clone()))
            .collect();
        let looked = Cell::new(0usize);
        many.abandon_unperformed_calls(&mut calls, |(at, id)| {
            assert_eq!(*at, 99_999, "only the last call is looked at");
            looked.set(looked.get() + 1);
            id
        });
        assert_eq!(looked.get(), 1);
        assert_eq!(calls.len(), 99_999);
        assert!(calls.iter().map(|(at, _)| *at).eq(0..99_999));
        assert!(runs[0].id.is_pending() && !runs[1].id.is_pending());
    }

    #[test]
    fn no_work_for_the_walk_of_the_registrations_decides_nothing() {
        let (mut none, runs) = two_abandonable_runs(0);
        none.limits = Limits::DEFAULT.with_work(none.queries.capacity() - 1);
        let mut calls: Vec<ToolCallId> = runs.iter().map(|call| call.id.clone()).collect();
        none.abandon_unperformed_calls(&mut calls, |_| unreachable!("no work to decide a call"));
        assert_eq!(calls.len(), 2);
        assert!(runs.iter().all(|call| call.id.is_pending()));
        // The walk paid for, but nothing left for a decision: still none.
        let (mut walk_only, runs) = two_abandonable_runs(0);
        let mut calls: Vec<ToolCallId> = runs.iter().map(|call| call.id.clone()).collect();
        walk_only
            .abandon_unperformed_calls(&mut calls, |_| unreachable!("no work to decide a call"));
        assert!(runs.iter().all(|call| call.id.is_pending()));
    }
}
