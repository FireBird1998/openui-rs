//! Session integration for tool outcomes, registration and drawing.
use super::*;

/// The owned outcome returned by a session's tool provider. Data stays in
/// the evaluator's representation through admission and cache delivery.
#[derive(Debug)]
#[non_exhaustive]
pub enum ToolCallOutcome {
    /// A JavaScript undefined result. Queries cache null and mutations omit data.
    MissingResult,
    /// Host data, including explicit null.
    Result(Value),
    /// Available names in provider order.
    ToolNotFound(Vec<String>),
    /// The tool reported an MCP error.
    McpError(String),
    /// The invocation itself failed.
    CallFailed(String),
}

impl From<crate::McpToolOutcome> for ToolCallOutcome {
    fn from(outcome: crate::McpToolOutcome) -> Self {
        match outcome {
            crate::McpToolOutcome::Result(value) => Self::Result(value),
            crate::McpToolOutcome::ToolReported { message } => Self::McpError(message),
        }
    }
}

impl ToolCallId {
    #[cfg(test)]
    pub(super) fn query_key(&self) -> Option<CacheKey> {
        match &self.0.target {
            CallTarget::Query(target) => target.upgrade().map(|call| call.key.clone()),
            CallTarget::Mutation(_) => None,
        }
    }

    /// Whether the outstanding call is still alive: not completed, not
    /// released by its manager and not ended by disposal. A released query
    /// receipt can still trigger stale readers when its provider finishes.
    /// A staged delivery that is neither finished nor dropped keeps the
    /// calls it copied alive, so they read as pending although the manager
    /// no longer holds them; completing one is discarded (#204).
    pub fn is_pending(&self) -> bool {
        !matches!(&self.0.target, CallTarget::Query(call) if call.strong_count() == 0)
            && self.0.lifecycle.strong_count() != 0
            && self.0.manager.strong_count() != 0
            && !self.0.consumed.load(Ordering::Relaxed)
    }
}

impl ToolCall {
    /// Arguments in the binding's JSON projection. Undefined has no projection.
    pub fn arguments_json(&self) -> Option<String> {
        self.args.as_ref().map(crate::tree::value_json)
    }
}

impl QueryManager {
    /// Stage query registration and its drawing together. Only the read-only
    /// result view escapes to the callback. A refusal preserves pending identities.
    /// When registering with library context, supply it again with
    /// [`Self::complete_tool_call_with_context`] so readers can call borrowed functions.
    pub fn evaluate_transaction<T, E: From<QueryCommandError>>(
        &mut self,
        input: &TreeInput<'_>,
        store: &Store,
        read: impl FnOnce(&Self) -> Result<T, E>,
    ) -> Result<(T, QueryUpdate), E> {
        self.registration_transaction(input, store, false, None, read)
    }

    /// Stage both renderer effects on a settled program, then draw before committing either.
    pub fn settled_transaction<T, E: From<QueryCommandError>>(
        &mut self,
        input: &TreeInput<'_>,
        store: &Store,
        read: impl FnOnce(&Self) -> Result<T, E>,
    ) -> Result<(T, QueryUpdate), E> {
        self.registration_transaction(input, store, true, None, read)
    }

    /// Install new intervals at the host sample only if the draw commits.
    pub fn registration_transaction<T, E: From<QueryCommandError>>(
        &mut self,
        input: &TreeInput<'_>,
        store: &Store,
        mutations: bool,
        now_ms: Option<u64>,
        read: impl FnOnce(&Self) -> Result<T, E>,
    ) -> Result<(T, QueryUpdate), E> {
        self.registration_transaction_with_refusal(input, store, mutations, now_ms, None, read)
    }

    /// Session integration. When requested, report the zero-based position
    /// where upstream's initial application would fail to coerce a tool name.
    /// The refused candidate still leaves the manager as it was.
    #[doc(hidden)]
    pub fn registration_transaction_with_refusal<T, E: From<QueryCommandError>>(
        &mut self,
        input: &TreeInput<'_>,
        store: &Store,
        mutations: bool,
        now_ms: Option<u64>,
        mut coercion_at: Option<&mut Option<usize>>,
        read: impl FnOnce(&Self) -> Result<T, E>,
    ) -> Result<(T, QueryUpdate), E> {
        if let Some(position) = coercion_at.as_deref_mut() {
            *position = None;
        }
        if self.disposed {
            return Ok((read(self)?, self.idle_update()));
        }
        // The registration's bookkeeping walks (copying the manager,
        // removing what the program dropped, releasing, publishing) are
        // charged to an allowance of their own before each runs (#457).
        let mut book = work::Allowance::new(self.limits);
        book.charge_walk("copy", self.limits, self.copy_walk())?;
        let mut candidate = self.candidate();
        if let Some(now) = now_ms {
            candidate.sample_clock(now)?;
        }
        let calls = candidate.register_readers(input, store, coercion_at, &mut book)?;
        if mutations {
            candidate.register_mutation_statements(input, store, &mut book)?;
        }
        let update = candidate.publish(calls, self, &mut book)?;
        #[cfg(feature = "query-audit")]
        candidate.observe_registration(input, self);
        let output = read(&candidate)?;
        *self = candidate;
        Ok((output, update))
    }

    /// Prepare registered results for the evaluator, independently of the
    /// status properties in the serialized snapshot.
    pub fn prepared_results(&self, limits: Limits) -> PreparedReferenceValues<'static> {
        let mut values = JsObject::new();
        let mut undefined = HashSet::new();
        for id in &self.order {
            if let Some(query) = self.queries.get(id) {
                if let Some(value) = self.data(query).or(query.defaults.as_deref()) {
                    values.define(id, value.clone());
                } else {
                    undefined.insert(id.clone());
                }
            }
        }
        self.mutations.write_results(&mut values);
        PreparedReferenceValues::managed(values, undefined, limits)
    }

    /// A copy to stage a command on. Callers charge [`Self::copy_walk`]
    /// first (#457).
    pub(super) fn candidate(&self) -> Self {
        #[cfg(test)]
        walk_tests::walking("copy", walk_tests::copy_size(self));
        Self {
            reader_limit: self.reader_limit,
            readers: self.readers.clone(),
            #[cfg(feature = "query-audit")]
            registration_history: self.registration_history.clone(),
            #[cfg(feature = "query-audit")]
            last_delivery_work: self.last_delivery_work,
            reader_comparisons: self.reader_comparisons.clone(),
            last_result: self.last_result,
            reader_rounds_limited: false,
            owner: self.owner.clone(),
            limits: self.limits,
            lifecycle: self.lifecycle.clone(),
            clock: self.clock.clone(),
            disposed: self.disposed,
            mutations: self.mutations.clone(),
            queries: self.queries.clone(),
            order: self.order.clone(),
            cache: self.cache.clone(),
            extra_keys: self.extra_keys.clone(),
            snapshot: self.snapshot.clone(),
            cache_limit: self.cache_limit,
            cache_bytes: self.cache_bytes,
            sizes: self.sizes.clone(),
            id_bytes: self.id_bytes,
            extra_bytes: self.extra_bytes,
        }
    }

    /// Publish a staged registration over `previous`, the live manager.
    /// Nothing here reads `previous` in a way that changes it, not even its
    /// snapshot's lazy views: the host's read can still refuse this
    /// candidate (#284 review). Each walk is charged to `book` first.
    pub(super) fn publish(
        &mut self,
        calls: Vec<ToolCall>,
        previous: &Self,
        book: &mut work::Allowance,
    ) -> Result<QueryUpdate, QueryCommandError> {
        let limits = self.limits;
        // A registration measures every projected body, as before #284; the
        // measurement is what a later delivery's admission reuses.
        let admitted = self.admit_snapshot_values_in(&mut work::Allowance::new(limits), None)?;
        if let Some(sizes) = admitted {
            self.sizes = sizes;
        }
        book.charge_walk("release", limits, self.release_walk())?;
        self.release_unreferenced();
        book.charge_walk("projection", limits, self.projection_walk())?;
        let mut snapshot = self.project_snapshot();
        let changed = snapshot.changed(&previous.snapshot, limits, book, false)?;
        self.snapshot = Arc::new(snapshot);
        let hidden_change = self
            .mutations
            .hidden_changed_in(&previous.mutations, limits, book)?;
        book.charge_walk("diagnostics", limits, self.diagnostics_walk(previous))?;
        Ok(self.update_after_publication(calls, previous, changed, hidden_change))
    }

    pub(super) fn update_after_publication(
        &self,
        calls: Vec<ToolCall>,
        previous: &Self,
        changed: bool,
        hidden_change: bool,
    ) -> QueryUpdate {
        #[cfg(test)]
        walk_tests::walking(
            "diagnostics",
            self.readers
                .as_ref()
                .map_or(0, |p| walk_tests::nodes_size(&p.nodes))
                + previous
                    .readers
                    .as_ref()
                    .map_or(0, |p| walk_tests::nodes_size(&p.nodes))
                + self.timer_count(),
        );
        QueryUpdate {
            next_refresh_due_ms: self.next_refresh_due_ms(),
            calls,
            hidden_change,
            changed,
            reader_diagnostic_changed: self.reader_diagnostic() != previous.reader_diagnostic(),
            reader_rounds_limited: self.reader_rounds_limited,
        }
    }

    /// Admit the snapshot with room of its own on what `work` has left. The
    /// same entry can be projected at many statement ids: all result and
    /// error bodies are reserved together before any is copied. With
    /// `known`, a body it remembers is not walked again (#284). Returns the
    /// memo of the admitted bodies, for a command that commits to keep.
    pub(super) fn admit_snapshot_values_in(
        &self,
        work: &mut work::Allowance,
        known: Option<&sizes::BodySizes>,
    ) -> Result<Option<sizes::BodySizes>, QueryCommandError> {
        #[cfg(test)]
        round_tests::snapshot_pass();
        // Every registered query is visited: charge the table's walk first.
        work.retirement_walk("snapshot admission", self.limits, self.queries.capacity())?;
        #[cfg(test)]
        walk_tests::walking("snapshot admission", self.queries.capacity());
        let mut bodies = Vec::with_capacity(self.queries.len().saturating_mul(2));
        // Suspended queries project null and their separately admitted error row.
        for q in self.queries.values().filter(|q| !q.suspended()) {
            // The fixed null placeholder is visible even before a call.
            // A fetched null, like every delivered result, is charged.
            let default = q
                .defaults
                .as_ref()
                .filter(|v| !matches!(v.as_ref(), Value::Null));
            if let Some(data) = self
                .data_entry(q)
                .and_then(|entry| entry.data.as_ref())
                .or(default)
            {
                bodies.push(sizes::Projected::Shared(data));
            }
            if let Some(error) = q.error.as_ref().filter(|_| !q.withheld) {
                bodies.push(sizes::Projected::Inline(error));
            }
        }
        sizes::admit(&bodies, known, self.limits, work)
    }

    /// Validate a capability before reading or copying a host outcome.
    pub fn check_call(&self, id: &ToolCallId) -> Result<(), QueryCommandError> {
        if !id.0.manager.ptr_eq(&Arc::downgrade(&self.owner))
            || id.0.consumed.load(Ordering::Relaxed)
        {
            return Err(QueryCommandError::InvalidCall);
        }
        Ok(())
    }

    /// Whether the manager can discard the payload before parsing or admission.
    /// A suspended action may still need to know whether the provider succeeded.
    /// A receipt still needs completion to retire it and process stale readers.
    /// Counting a query call's holders walks the registrations, charged to
    /// the work limit first (#457).
    pub fn discards_tool_outcome(&self, id: &ToolCallId) -> Result<bool, QueryCommandError> {
        self.check_call(id)?;
        if id.0.lifecycle.strong_count() == 0 || self.disposed {
            return Ok(true);
        }
        let holders = self.delivery_holders_in(id, &mut work::Allowance::new(self.limits))?;
        Ok(holders.0 == 0)
    }

    /// The query call `id` was started for, while this manager's entry for
    /// its key still holds that very call: the identity the delivery audit
    /// checks. A live target alone is not ownership. A staged delivery's
    /// candidate can keep a call alive after its entry was released, and the
    /// key can since have been recreated with a call of its own (#204).
    pub(super) fn owned_call(&self, id: &ToolCallId) -> Option<Arc<PendingCall>> {
        let CallTarget::Query(target) = &id.0.target else {
            return None;
        };
        let call = target.upgrade()?;
        let held = self.cache.get(&call.key)?.pending.as_ref()?;
        Arc::ptr_eq(held, &call).then_some(call)
    }

    /// The holders a delivery of `id` reaches, and its tool name's bytes. A
    /// query call's current readers are counted by walking the
    /// registrations, charged to `work` before the walk (#284, #457).
    pub(super) fn delivery_holders_in(
        &self,
        id: &ToolCallId,
        work: &mut work::Allowance,
    ) -> Result<(usize, usize), QueryCommandError> {
        match &id.0.target {
            CallTarget::Mutation(call) => Ok(self.mutations.delivery_holders(call)),
            CallTarget::Query(_) => {
                let Some(p) = self.owned_call(id) else {
                    return Ok((0, 0));
                };
                work.charge_walk("holders", self.limits, self.queries.capacity())?;
                #[cfg(test)]
                walk_tests::walking("holders", self.queries.capacity());
                Ok((
                    self.queries
                        .values()
                        .filter(|q| !q.suspended() && q.key == p.key)
                        .count(),
                    p.tool_name.len(),
                ))
            }
        }
    }

    /// Deliver a result refused before reading it as the call's tool-error.
    pub fn complete_tool_call_refused(
        &mut self,
        id: &ToolCallId,
        limit: ResultLimit,
    ) -> Result<QueryUpdate, QueryCommandError> {
        self.stage_tool_call_refused(id, limit)?.finish(None)
    }

    /// Stage a refusal so a session can supply context to any stale readers.
    pub fn stage_tool_call_refused<'a>(
        &'a mut self,
        id: &'a ToolCallId,
        limit: ResultLimit,
    ) -> Result<ToolDelivery<'a>, QueryCommandError> {
        let message = limit.to_string();
        self.stage_delivery(id, Some(limit), |_, _| {
            Ok(ToolOutcome::CallFailed(&message))
        })
    }

    /// Deliver a provider outcome. A result over a limit ends the call as a tool-error.
    /// Admission counts shared results and errors
    /// at every position in the snapshot. A downstream reader limit consumes
    /// the admitted receipt and is available through [`Self::reader_diagnostic`].
    /// Readers see committed Store writes until it is dropped, then its last
    /// committed state. If a stale reader requires the registration's borrowed
    /// context, retry the receipt with [`Self::complete_tool_call_with_context`].
    /// A result refusal always settles. If readers left stale at the round
    /// bound cannot run with this context, the update keeps the cut flag.
    pub fn complete_tool_call(
        &mut self,
        id: &ToolCallId,
        outcome: ToolCallOutcome,
    ) -> Result<QueryUpdate, QueryCommandError> {
        self.stage_tool_call(id, outcome)?.finish(None)
    }

    /// Complete a call using the live Store and library context. Reader expressions
    /// come from the last successful registration, including during a streaming edit.
    pub fn complete_tool_call_with_context(
        &mut self,
        id: &ToolCallId,
        outcome: ToolCallOutcome,
        input: &TreeInput<'_>,
        store: &Store,
    ) -> Result<QueryUpdate, QueryCommandError> {
        self.stage_tool_call(id, outcome)?
            .finish(Some((input, store)))
    }

    /// Admit a provider outcome before constructing borrowed reader context.
    /// The holders are counted once, by the delivery, before the outcome is
    /// converted: a discarded payload is never converted (#284 review).
    pub fn stage_tool_call<'a>(
        &'a mut self,
        id: &'a ToolCallId,
        outcome: ToolCallOutcome,
    ) -> Result<ToolDelivery<'a>, QueryCommandError> {
        let limits = self.limits;
        let limit = results::result_limit(limits);
        self.stage_delivery(id, None, |discard, work| {
            if discard {
                return Ok(ToolOutcome::Result(None));
            }
            Ok(match &outcome {
                ToolCallOutcome::MissingResult => ToolOutcome::Result(None),
                ToolCallOutcome::Result(value) => ToolOutcome::ResultValue(value),
                ToolCallOutcome::ToolNotFound(names) => {
                    // Bound the temporary list of borrowed names before
                    // conversion, and pay for the conversion's walk (#457).
                    if names.len() > limit / 2 {
                        return Err(QueryCommandError::Limit(crate::admission::size_error()));
                    }
                    work.charge_walk("outcome names", limits, names.len())?;
                    #[cfg(test)]
                    walk_tests::walking("outcome names", names.len());
                    ToolOutcome::ToolNotFound(names.iter().map(String::as_str).collect())
                }
                ToolCallOutcome::McpError(text) => ToolOutcome::McpError(text),
                ToolCallOutcome::CallFailed(text) => ToolOutcome::CallFailed(text),
            })
        })
    }
}
