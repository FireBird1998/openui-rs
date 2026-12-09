//! Stage a provider result before deciding whether its readers need host functions.
use super::*;

/// A staged delivery. Dropping it leaves the manager and receipt untouched.
pub struct ToolDelivery<'a> {
    pub(super) manager: &'a mut QueryManager,
    pub(super) candidate: QueryManager,
    pub(super) id: &'a ToolCallId,
    refused: Option<ResultLimit>,
    rebuild_snapshot: bool,
    // Whether a reader in the candidate's plan is stale: decided once while
    // staging, and paid for then, however often the host asks (#457).
    stale_readers: bool,
    // The delivery's one work allowance, after staging spent its share.
    work: work::Allowance,
}

impl ToolDelivery<'_> {
    /// The result limit delivered as a tool-error, if any.
    pub fn result_refusal(&self) -> Option<ResultLimit> {
        self.refused
    }

    /// Whether finishing this delivery needs the registration's borrowed context.
    pub fn needs_reader_context(&self) -> bool {
        !self.candidate.disposed
            && self.id.0.lifecycle.strong_count() != 0
            && matches!(self.id.0.target, CallTarget::Query(_))
            && self.stale_readers
            && self
                .candidate
                .readers
                .as_ref()
                .is_some_and(|p| p.needs_context)
    }

    /// Publish the accepted outcome and the resulting calls. An admitted result
    /// survives a downstream evaluation limit. Affected readers expose the cut
    /// until a new registration evaluates them successfully.
    pub fn finish(
        mut self,
        context: Option<(&TreeInput<'_>, &Store)>,
    ) -> Result<QueryUpdate, QueryCommandError> {
        if self.candidate.disposed || self.id.0.lifecycle.strong_count() == 0 {
            self.id.0.consumed.store(true, Ordering::Relaxed);
            return Ok(self.manager.idle_update());
        }
        let limits = self.candidate.limits;
        let remembered = match self.manager.owned_call(self.id) {
            Some(call) => {
                // Whether a query still reads the key walks the registrations.
                let walk = self.candidate.queries.capacity();
                self.work.retirement_pay("remembered", limits, walk)?;
                #[cfg(test)]
                walk_tests::walking("remembered", self.candidate.queries.capacity());
                self.candidate.take_remembered(call.key.clone())
            }
            None => None,
        };
        let mut requests = runs::QueryRequests::default();
        // A refusal cannot change source data. Without its borrowed context,
        // leave a previously bounded cascade stale for the next trigger.
        if self.refused.is_some() && context.is_none() && self.needs_reader_context() {
            self.candidate.reader_rounds_limited = true;
        } else if matches!(self.id.0.target, CallTarget::Query(_))
            && self.stale_readers
            && let Some(mut plan) = self.candidate.readers.clone()
        {
            if plan.needs_context && context.is_none() {
                return Err(QueryCommandError::Evaluation(
                    EvaluationFailure::MissingContext {
                        recovery: "QueryManager::complete_tool_call_with_context",
                    },
                ));
            }
            let mut input = context
                .map(|(i, _)| i.clone())
                .unwrap_or_else(|| TreeInput::new(&plan.program));
            input.result = &plan.program;
            input.shared_result = Some(&plan.program);
            let saved;
            let store = if let Some((_, store)) = context {
                store
            } else {
                saved = plan.store.read();
                &saved
            };
            let budget = EvaluationSession::with_limits(
                &(),
                plan.measured.input_bytes(),
                self.candidate.limits,
            );
            self.rebuild_snapshot = true;
            let work = &mut self.work;
            let candidate = &self.candidate;
            let cascaded = work
                .charge_walk("copy", limits, candidate.copy_walk())
                .and_then(|()| {
                    let mut cascade = candidate.candidate();
                    let nodes = cascade.propagate(
                        &input,
                        store,
                        &budget,
                        &plan.measured,
                        plan.nodes.clone(),
                        plan.walk,
                        cascade::Trigger::Changed,
                        &mut requests,
                        work,
                    )?;
                    let known = cascade.sizes.clone();
                    if let Some(sizes) = cascade.admit_snapshot_values_in(work, Some(&known))? {
                        cascade.sizes = sizes;
                    }
                    Ok((cascade, nodes))
                });
            match cascaded {
                Ok((mut cascade, nodes)) => {
                    plan.nodes = nodes;
                    plan.rounds_limited = cascade.reader_rounds_limited;
                    cascade.readers = Some(plan);
                    self.candidate = cascade;
                }
                Err(QueryCommandError::Limit(limit)) => {
                    requests = runs::QueryRequests::default();
                    self.candidate
                        .suspend_stale_readers(&plan, limit, &mut self.work)?;
                }
                Err(QueryCommandError::Evaluation(_)) if self.refused.is_some() => {
                    requests = runs::QueryRequests::default();
                    self.candidate.reader_rounds_limited = true;
                }
                Err(e) => return Err(e),
            }
        }
        // The work held back for bookkeeping comes back here; each walk
        // below is charged from the balance before it runs.
        #[cfg_attr(not(feature = "query-audit"), allow(unused_variables))]
        let released = self.work.release_held();
        let calls = requests.dispatch(&mut self.candidate, remembered, Some(&mut self.work))?;
        let walk = self.candidate.release_walk();
        self.work.retirement_walk("release", limits, walk)?;
        self.candidate.release_unreferenced();
        #[cfg(feature = "query-audit")]
        let before_publication = (self.work.audit().spent, self.work.audit().walks);
        let mut changed = false;
        let mut hidden_change = false;
        if self.rebuild_snapshot || !calls.is_empty() {
            let retiring = self.work.retiring();
            // A retirement cannot be refused by its publication: a
            // comparison it has no work left to make reports a change.
            let compared = |result: Result<bool, QueryCommandError>| match result {
                Err(QueryCommandError::Limit(_)) if retiring => Ok(true),
                result => result,
            };
            hidden_change = compared(self.candidate.mutations.hidden_changed_in(
                &self.manager.mutations,
                limits,
                &mut self.work,
            ))?;
            let walk = self.candidate.projection_walk();
            self.work.retirement_walk("projection", limits, walk)?;
            let mut snapshot = self.candidate.project_snapshot();
            changed =
                compared(snapshot.changed(&self.manager.snapshot, limits, &mut self.work, true))?;
            // The flat JSON view is built on its first read, not here: a
            // delivery costs what changed, not every held body again (#284).
            self.candidate.snapshot = Arc::new(snapshot);
        }
        let walk = self.candidate.diagnostics_walk(self.manager);
        self.work.retirement_walk("diagnostics", limits, walk)?;
        let update =
            self.candidate
                .update_after_publication(calls, self.manager, changed, hidden_change);
        #[cfg(feature = "query-audit")]
        {
            let mut audit = self.work.audit();
            // What came back and stayed unspent.
            audit.returned = released.min(self.work.left());
            audit.publication =
                (audit.spent - before_publication.0) - (audit.walks - before_publication.1);
            self.candidate.last_delivery_work = Some(audit);
        }
        *self.manager = self.candidate;
        self.id.0.consumed.store(true, Ordering::Relaxed);
        Ok(update)
    }
}

/// A diagnostic beside the query snapshot, also available on a session's draw and drain.
#[derive(Clone, Debug, PartialEq, Eq)]
#[non_exhaustive]
pub enum ReaderDiagnostic {
    /// A change to this query's own result did not re-evaluate its arguments.
    SelfInputChanged(String),
    /// A downstream evaluation was cut after the provider's result was accepted.
    PropagationLimit(LimitError),
}

impl QueryManager {
    /// The diagnostic for the current registration. An explicit registration
    /// evaluates complete self-inputs again and retries complete suspended readers.
    pub fn reader_diagnostic(&self) -> Option<ReaderDiagnostic> {
        if let Some(limit) = self.reader_limit {
            return Some(ReaderDiagnostic::PropagationLimit(limit));
        }
        self.readers.as_ref()?.nodes.iter().find_map(|node| {
            node.reads
                .iter()
                .any(|r| r.id == node.id && self.read_changed(r) && self.version(&r.id).is_some())
                .then(|| ReaderDiagnostic::SelfInputChanged(node.id.clone()))
        })
    }

    /// Suspend the stale readers of `plan` after a cut. It walks the plan
    /// and the registrations twice, paid from the work the delivery held
    /// back, so a cascade that spent the balance can still settle (#457).
    pub(super) fn suspend_stale_readers(
        &mut self,
        plan: &ReaderPlan,
        limit: LimitError,
        allowance: &mut work::Allowance,
    ) -> Result<(), QueryCommandError> {
        allowance.retirement_pay("suspension", self.limits, self.suspension_walk())?;
        #[cfg(test)]
        walk_tests::walking(
            "suspension",
            2 * self.queries.capacity() + walk_tests::nodes_size(&plan.nodes),
        );
        let mut dependents: HashMap<&str, Vec<&str>> = HashMap::new();
        let mut work = Vec::new();
        for node in plan.nodes.iter() {
            // A self read normally only contributes a diagnostic. If its
            // comparison itself was cut, that reader also needs a listed Retry.
            let unresolved_self = node.reads.iter().filter(|r| r.id == node.id).any(|r| {
                self.queries
                    .get(&r.id)
                    .and_then(|q| self.data_entry(q))
                    .and_then(|e| r.string_pair(e))
                    .is_some_and(|pair| !self.reader_comparisons.contains_key(&pair.versions))
            });
            if unresolved_self || self.stale(node) {
                work.push(node.id.as_str());
            }
            for read in node.reads.iter() {
                dependents.entry(&read.id).or_default().push(&node.id);
            }
        }
        while let Some(id) = work.pop() {
            if let Some(q) = self.queries.get_mut(id)
                && !q.suspended()
            {
                q.suspension = Some(limit);
                q.withheld = false;
                q.defaults = Some(Arc::new(Value::Null));
                let message = limit.to_string();
                let fields = [
                    ("source", "query"),
                    ("statementId", id),
                    ("code", "reader-limit"),
                    ("message", &message),
                ];
                #[cfg(feature = "query-audit")]
                allowance.listing_row(&fields);
                let mut error = JsObject::with_capacity(fields.len());
                for (key, value) in fields {
                    error.define(key, Value::Str(value.into()));
                }
                q.error = Some(Value::Obj(Arc::new(error)));
                work.extend(dependents.get(id).into_iter().flatten().copied());
            }
        }
        // A suspended registration no longer wants its old arguments. An
        // unaffected current or previous holder still owns its outstanding call.
        let healthy: HashSet<_> = self
            .queries
            .values()
            .filter(|q| !q.suspended())
            .flat_map(|q| std::iter::once(&q.key).chain(q.previous.as_ref()))
            .collect();
        for q in self.queries.values().filter(|q| q.suspended()) {
            if !healthy.contains(&q.key)
                && let Some(entry) = self.cache.get_mut(&q.key)
            {
                entry.pending = None;
                entry.run_again = None;
            }
        }
        self.reader_limit = plan.retained_limit.or(Some(limit));
        Ok(())
    }

    pub(super) fn stage_borrowed<'a>(
        &'a mut self,
        id: &'a ToolCallId,
        outcome: ToolOutcome<'_>,
    ) -> Result<ToolDelivery<'a>, QueryCommandError> {
        self.stage_delivery(id, None, |_, _| Ok(outcome))
    }

    /// Stage a delivery of the outcome `outcome` gives, once it knows
    /// whether the payload is discarded. Every walk is charged before it
    /// runs, and a refusal leaves the manager untouched (#457): the work
    /// that settles an admitted outcome is held back first, then the
    /// holders are counted once, the manager copied, and only then is the
    /// outcome read.
    pub(super) fn stage_delivery<'a, 'o>(
        &'a mut self,
        id: &'a ToolCallId,
        refusal: Option<ResultLimit>,
        outcome: impl FnOnce(bool, &mut work::Allowance) -> Result<ToolOutcome<'o>, QueryCommandError>,
    ) -> Result<ToolDelivery<'a>, QueryCommandError> {
        self.check_call(id)?;
        let limits = self.limits;
        let mut work = work::Allowance::new(limits);
        let alive = id.0.lifecycle.strong_count() != 0 && !self.disposed;
        // The holder count walks the registrations by their capacity. It is
        // charged, and it can always be paid: every registration that left
        // this table charged twice its capacity to an allowance of the same
        // work limit when it projected the snapshot, and no other command
        // adds a registration.
        let holders = if alive {
            self.delivery_holders_in(id, &mut work)?
        } else {
            (0, 0)
        };
        let discard = holders.0 == 0;
        let outcome = outcome(discard, &mut work)?;
        if refusal.is_some() || !alive || discard || matches!(outcome, ToolOutcome::Result(None)) {
            // A completion that admits no data settles at any work limit its
            // program registered at, as upstream's always does: its
            // bookkeeping walks go unpaid (ADR 0013, note of 2026-12-09).
            work.retire_unpaid();
        } else {
            work.hold(limits, self.bookkeeping_walk())?;
        }
        let owned = self.owned_call(id);
        if let Some(call) = &owned {
            // A delivery pays for its data-derived lookup once. All preflight,
            // candidate and reader probes reuse the canonical key's digest.
            let (_, flags) = work.phase(limits, |eval| eval.charge_work(call.key.work));
            check_cuts(flags)?;
        }
        work.retirement_walk("copy", limits, self.copy_walk())?;
        let mut candidate = self.candidate();
        let mut refused = None;
        let mut rebuild_snapshot = false;
        if !discard {
            if refusal.is_none() {
                let (readers, tool_bytes) = holders;
                outcome.admit_failure(tool_bytes, readers, limits, &mut work)?;
            }
            let success = matches!(
                outcome,
                ToolOutcome::Result(_) | ToolOutcome::ResultValue(_)
            );
            let (applied, limit) = candidate.complete(id, outcome, holders.0, &mut work)?;
            rebuild_snapshot = applied;
            refused = refusal.or(limit);
            let known = candidate.sizes.clone();
            match candidate.admit_snapshot_values_in(&mut work, Some(&known)) {
                Ok(sizes) => {
                    if let Some(sizes) = sizes {
                        candidate.sizes = sizes;
                    }
                }
                Err(_) => {
                    let errors_fit = if success && refused.is_none() {
                        // Undo just the staged success. The receipt is still live.
                        let limit = ResultLimit::Snapshot(results::result_limit(limits));
                        work.retirement_pay("copy", limits, self.copy_walk())?;
                        candidate = self.candidate();
                        candidate.complete(
                            id,
                            ToolOutcome::CallFailed(&limit.to_string()),
                            holders.0,
                            &mut work,
                        )?;
                        refused = Some(limit);
                        let known = candidate.sizes.clone();
                        match candidate.admit_snapshot_values_in(&mut work, Some(&known)) {
                            Ok(sizes) => {
                                if let Some(sizes) = sizes {
                                    candidate.sizes = sizes;
                                }
                                true
                            }
                            Err(_) => false,
                        }
                    } else {
                        false
                    };
                    if !errors_fit && let Some(call) = &owned {
                        // No data changed. Hiding the new errors restores at least
                        // as much room as there was before the delivery.
                        work.retirement_pay("withhold", limits, candidate.queries.capacity())?;
                        candidate.withhold_errors(&call.key);
                    }
                }
            }
        } else if id.0.lifecycle.strong_count() != 0 {
            // A previous-only entry may still own its pending call.
            candidate.complete(id, ToolOutcome::Result(None), holders.0, &mut work)?;
        }
        work.retirement_pay("release", limits, candidate.release_walk())?;
        candidate.release_unreferenced();
        let query = matches!(id.0.target, CallTarget::Query(_));
        if !discard
            && query
            && let Some(plan) = candidate.readers.clone()
        {
            match candidate.refresh_reader_comparisons(
                &plan.nodes,
                plan.walk,
                &self.reader_comparisons,
                &mut work,
            ) {
                Ok(()) => {}
                Err(QueryCommandError::Limit(limit)) => {
                    candidate.suspend_stale_readers(&plan, limit, &mut work)?
                }
                Err(err) => return Err(err),
            }
        }
        // Whether a reader is stale walks the plan: once, here, from the
        // held work. The host may ask again and finishing asks again.
        let stale_readers = match candidate.readers.as_ref().filter(|_| query && alive) {
            Some(plan) => {
                work.retirement_pay("stale readers", limits, plan.walk)?;
                #[cfg(test)]
                walk_tests::walking("stale readers", walk_tests::nodes_size(&plan.nodes));
                plan.nodes.iter().any(|n| candidate.stale(n))
            }
            None => false,
        };
        Ok(ToolDelivery {
            manager: self,
            candidate,
            id,
            refused,
            rebuild_snapshot,
            stale_readers,
            work,
        })
    }
}
