//! Mutation registrations have JavaScript Map lifetimes. A rename updates the
//! same entry, whereas removing and declaring the name again creates a new one.
use super::*;

#[derive(Clone, Default)]
pub(super) struct Mutations {
    entries: HashMap<String, Entry>,
    order: Vec<String>,
    // The string bytes copying the registrations duplicates: each id twice
    // (table and order), each tool name and each string tool value (#457).
    copied: usize,
}

// What copying one registration's strings duplicates.
fn copied_bytes(id: &str, tool: &str, raw: Option<&Value>) -> usize {
    let raw = match raw {
        Some(Value::Str(text)) => text.len(),
        _ => 0,
    };
    id.len()
        .saturating_mul(2)
        .saturating_add(tool.len())
        .saturating_add(raw)
}

#[derive(Clone)]
struct Entry {
    identity: Arc<()>,
    tool: String,
    raw_tool: Option<Value>,
    result: Value,
    error: Option<Value>,
    // The JSON bytes of the result's data, charged to the cache cap (#90).
    bytes: usize,
}

impl Entry {
    fn accepts_submission(&self) -> bool {
        let Value::Obj(fields) = &self.result else {
            return false;
        };
        !matches!(fields.get("status"), Some(Value::Str(s)) if s == "loading")
    }
}

pub(super) struct MutationCall {
    statement: String,
    registration: Weak<()>,
    dispatched_tool: String,
}

impl MutationCall {
    fn belongs_to(&self, entry: &Entry) -> bool {
        self.registration.ptr_eq(&Arc::downgrade(&entry.identity))
    }
}

fn result(status: &str, data: Option<Value>, error: Option<Value>) -> Value {
    let mut fields = JsObject::new();
    fields.define("status", Value::Str(status.into()));
    if let Some(value) = data {
        fields.define("data", value);
    }
    if let Some(value) = error {
        fields.define("error", value);
    }
    Value::Obj(Arc::new(fields))
}

impl QueryManager {
    /// Register a program's mutation statements, evaluating only their tool names.
    /// An empty program removes the registrations.
    ///
    /// The registration is staged on a copy and committed only when it is
    /// published, so a refusal leaves the manager exactly as it was; every
    /// walk is charged to the work limit before it runs (#457).
    pub fn register_mutations(
        &mut self,
        input: &TreeInput<'_>,
        store: &Store,
    ) -> Result<QueryUpdate, QueryCommandError> {
        let limits = self.limits;
        let mut book = work::Allowance::new(limits);
        book.charge_walk("copy", limits, self.copy_walk())?;
        let mut candidate = self.candidate();
        candidate.register_mutation_statements(input, store, &mut book)?;
        book.charge_walk("projection", limits, candidate.projection_walk())?;
        let mut snapshot = candidate.project_snapshot();
        let changed = snapshot.changed(&self.snapshot, limits, &mut book, true)?;
        candidate.snapshot = Arc::new(snapshot);
        let hidden_change =
            candidate
                .mutations
                .hidden_changed_in(&self.mutations, limits, &mut book)?;
        book.charge_walk("diagnostics", limits, candidate.timer_count())?;
        let update = QueryUpdate {
            next_refresh_due_ms: candidate.next_refresh_due_ms(),
            calls: Vec::new(),
            changed,
            hidden_change,
            ..QueryUpdate::default()
        };
        *self = candidate;
        Ok(update)
    }

    pub(super) fn register_mutation_statements(
        &mut self,
        input: &TreeInput<'_>,
        store: &Store,
        book: &mut work::Allowance,
    ) -> Result<(), QueryCommandError> {
        let statements = &input.result.mutation_statements;
        // Replacing the registrations walks the old ones: their order, and
        // their table to remove or drop entries (#457).
        // A shrink afterwards moves the entries left.
        let walk = self
            .mutations
            .order
            .len()
            .saturating_add(self.mutations.entries.capacity())
            .saturating_add(self.mutations.entries.len());
        if statements.is_empty() {
            book.charge_walk("registrations", self.limits, walk)?;
            #[cfg(test)]
            walk_tests::walking_part(
                "registrations",
                self.mutations.order.len() + self.mutations.entries.capacity(),
            );
            self.mutations = Mutations::default();
            #[cfg(test)]
            walk_tests::done("registrations");
            return Ok(());
        }
        let measured = PreparedProgram::new(input.result, self.limits);
        check_cuts(measured.flags())?;
        let budget = EvaluationSession::with_limits(&(), measured.input_bytes(), self.limits);
        let nodes =
            self.with_statement_evaluator(input, store, &budget, &measured, |scope, eval| {
                let mut nodes = Vec::new();
                for statement in statements {
                    eval.charge_work(statement.statement_id.len().saturating_add(1));
                    check_cuts(eval.flags())?;
                    let (tool, raw) = if let Some(ast) = &statement.tool {
                        let raw = scope.evaluate(ast, Inspection::Tool, eval)?;
                        (scope.inspected.take().unwrap_or_default(), raw)
                    } else {
                        (String::new(), Some(Value::Str(String::new())))
                    };
                    nodes.push((statement.statement_id.as_str(), tool, raw));
                }
                Ok(nodes)
            })?;
        let active: HashSet<_> = nodes.iter().map(|(id, _, _)| *id).collect();
        book.charge_walk("registrations", self.limits, walk)?;
        #[cfg(test)]
        walk_tests::walking_part("registrations", self.mutations.order.len());
        self.mutations
            .order
            .retain(|id| active.contains(id.as_str()));
        #[cfg(test)]
        walk_tests::walking_part("registrations", self.mutations.entries.capacity());
        let copied = &mut self.mutations.copied;
        self.mutations.entries.retain(|id, entry| {
            let keep = active.contains(id.as_str());
            if !keep {
                *copied =
                    copied.saturating_sub(copied_bytes(id, &entry.tool, entry.raw_tool.as_ref()));
            }
            keep
        });
        // Walks are charged by capacity: let it follow the entries down.
        shrink_after_removal("registrations", &mut self.mutations.entries);
        #[cfg(test)]
        walk_tests::done("registrations");
        for (id, tool, raw) in nodes {
            if let Some(entry) = self.mutations.entries.get_mut(id) {
                // JavaScript strict equality differs from Object.is for signed zero and NaN.
                let equal = match (&entry.raw_tool, &raw) {
                    (Some(Value::Num(a)), Some(Value::Num(b))) => a == b,
                    (a, b) => crate::store::same(a.as_ref(), b.as_ref()),
                };
                if !equal {
                    self.mutations.copied = self
                        .mutations
                        .copied
                        .saturating_sub(copied_bytes(id, &entry.tool, entry.raw_tool.as_ref()))
                        .saturating_add(copied_bytes(id, &tool, raw.as_ref()));
                    entry.tool = tool;
                    entry.raw_tool = raw;
                    entry.result = result("idle", Some(Value::Null), Some(Value::Null));
                    entry.error = None;
                    entry.bytes = 0;
                }
            } else {
                self.mutations.copied =
                    self.mutations
                        .copied
                        .saturating_add(copied_bytes(id, &tool, raw.as_ref()));
                self.mutations.order.push(id.into());
                self.mutations.entries.insert(
                    id.into(),
                    Entry {
                        identity: Arc::new(()),
                        tool,
                        raw_tool: raw,
                        result: result("idle", None, None),
                        error: None,
                        bytes: 0,
                    },
                );
            }
        }
        Ok(())
    }

    /// Whether the registration exists and accepts a submission now.
    pub fn can_fire_mutation(&self, statement: &str) -> bool {
        !self.disposed
            && self
                .mutations
                .entries
                .get(statement)
                .is_some_and(Entry::accepts_submission)
    }

    /// Start a mutation with click-time arguments. Unknown or loading statements
    /// return an empty update. A dispatched call retains the registration identity.
    ///
    /// The manager keeps no receipt of a mutation call: the returned
    /// [`ToolCall`] owns its memory, its statement id, a copy of the tool name
    /// for the receipt and another for the call, and the arguments, which
    /// share the caller's value. A rename (a new tool name for the same
    /// statement) resets the registration to idle, so it accepts another
    /// submission while earlier calls are still out, and their receipts stay
    /// valid. A caller that keeps every call across renames therefore holds
    /// one of these per submission, and a manager used directly sets no
    /// bound on how many: each stays until the caller drops it, completing
    /// it does not free it, and once the registration is removed it keeps
    /// only an empty identity allocation alive. A managed session bounds
    /// them with its pending continuation limit, `max_continuations`.
    pub fn fire_mutation(
        &mut self,
        statement: &str,
        args: Option<&Value>,
    ) -> Result<QueryUpdate, QueryCommandError> {
        if self.disposed {
            return Ok(self.idle_update());
        }
        let Some(entry) = self
            .mutations
            .entries
            .get_mut(statement)
            .filter(|entry| entry.accepts_submission())
        else {
            return Ok(QueryUpdate {
                next_refresh_due_ms: self.next_refresh_due_ms(),
                calls: Vec::new(),
                changed: false,
                ..QueryUpdate::default()
            });
        };
        if let Some(value) = args {
            crate::admission::measure(value, self.limits).map_err(QueryCommandError::Limit)?;
        }
        let call = ToolCall {
            id: ToolCallId(Arc::new(CallIdentity {
                manager: Arc::downgrade(&self.owner),
                lifecycle: Arc::downgrade(&self.lifecycle),
                target: CallTarget::Mutation(MutationCall {
                    statement: statement.into(),
                    registration: Arc::downgrade(&entry.identity),
                    dispatched_tool: entry.tool.clone(),
                }),
                consumed: AtomicBool::new(false),
            })),
            tool_name: entry.tool.clone(),
            args: args.cloned(),
        };
        let hidden_change = HIDDEN_NAMES.contains(&statement);
        entry.result = result("loading", None, None);
        entry.bytes = 0;
        Ok(QueryUpdate {
            next_refresh_due_ms: self.next_refresh_due_ms(),
            calls: vec![call],
            hidden_change,
            changed: self.rebuild_snapshot(),
            ..QueryUpdate::default()
        })
    }
}

impl PartialEq for ToolCallId {
    fn eq(&self, other: &Self) -> bool {
        Arc::ptr_eq(&self.0, &other.0)
    }
}
impl Eq for ToolCallId {}

// Prototype assignment also has no own JSON property in the upstream snapshot.
const HIDDEN_NAMES: [&str; 4] = [
    "__openui_loading",
    "__openui_refetching",
    "__openui_errors",
    "__proto__",
];

impl Mutations {
    pub(super) fn hidden_results(&self) -> [Option<Value>; HIDDEN_NAMES.len()] {
        HIDDEN_NAMES.map(|id| self.entries.get(id).map(|m| m.result.clone()))
    }

    pub(super) fn hidden_changed(&self, previous: &[Option<Value>; HIDDEN_NAMES.len()]) -> bool {
        HIDDEN_NAMES.iter().zip(previous).any(|(id, before)| {
            let after = self.entries.get(*id).map(|m| &m.result);
            match (before.as_ref(), after) {
                (None, None) => false,
                (Some(a), Some(b)) => {
                    !crate::store::same(Some(a), Some(b))
                        && crate::tree::value_json(a) != crate::tree::value_json(b)
                }
                _ => true,
            }
        })
    }

    /// Whether a hidden registration's result changed, a registration added
    /// or removed included, comparing on `work`.
    pub(super) fn hidden_changed_in(
        &self,
        previous: &Self,
        limits: Limits,
        work: &mut work::Allowance,
    ) -> Result<bool, QueryCommandError> {
        let mut pairs = Vec::new();
        for id in HIDDEN_NAMES {
            match (self.entries.get(id), previous.entries.get(id)) {
                (None, None) => {}
                (Some(a), Some(b)) => pairs.push((&a.result, &b.result)),
                _ => return Ok(true),
            }
        }
        snapshot::different_values(pairs, limits, work)
    }

    pub(super) fn pending_registration(&self, call: &MutationCall) -> Option<&str> {
        let (name, entry) = self.entries.get_key_value(&call.statement)?;
        (call.belongs_to(entry) && !entry.accepts_submission()).then_some(name.as_str())
    }

    pub(super) fn delivery_holders(&self, call: &MutationCall) -> (usize, usize) {
        // A rename keeps this registration, even if a newer call already settled.
        match self.entries.get(&call.statement) {
            Some(entry) if call.belongs_to(entry) => (1, call.dispatched_tool.len()),
            _ => (0, 0),
        }
    }

    pub(super) fn contains(&self, id: &str) -> bool {
        self.entries.contains_key(id)
    }

    fn ordered(&self) -> impl Iterator<Item = (&String, &Entry)> {
        self.order
            .iter()
            .filter_map(|id| Some((id, self.entries.get(id)?)))
    }
    pub(super) fn write_results(&self, values: &mut JsObject<Value>) {
        for (id, entry) in self.ordered() {
            values.define(id, entry.result.clone());
        }
    }
    pub(super) fn write_snapshot(&self, values: &mut JsObject<Arc<Value>>) {
        for (id, entry) in self.ordered() {
            if !HIDDEN_NAMES.contains(&id.as_str()) {
                values.set(id, Arc::new(entry.result.clone()));
            }
        }
    }
    /// The buckets a walk of the registrations visits.
    pub(super) fn capacity(&self) -> usize {
        self.entries.capacity()
    }
    /// The string bytes a copy of the registrations duplicates.
    pub(super) fn copied(&self) -> usize {
        self.copied
    }
    /// [`Self::copied`], measured by walking the registrations.
    #[cfg(test)]
    pub(super) fn measured_bytes(&self) -> usize {
        self.entries
            .iter()
            .map(|(id, entry)| copied_bytes(id, &entry.tool, entry.raw_tool.as_ref()))
            .sum()
    }
    /// The registrations in order, the length of a walk of them.
    pub(super) fn order_len(&self) -> usize {
        self.order.len()
    }
    /// The data the registrations hold, charged to the cache cap.
    pub(super) fn data_bytes(&self) -> usize {
        self.entries
            .values()
            .fold(0usize, |sum, entry| sum.saturating_add(entry.bytes))
    }
    pub(super) fn data(&self) -> impl Iterator<Item = &Value> {
        self.entries
            .values()
            // Only a success holds result data; an idle `data: null` is a marker.
            .filter_map(|entry| match &entry.result {
                Value::Obj(fields)
                    if matches!(fields.get("status"), Some(Value::Str(s)) if s == "success") =>
                {
                    fields.get("data")
                }
                _ => None,
            })
    }
    pub(super) fn append_errors(&self, errors: &mut Vec<Value>) {
        errors.extend(self.ordered().filter_map(|(_, entry)| entry.error.clone()));
    }

    pub(super) fn complete(
        &mut self,
        call: &MutationCall,
        outcome: ToolOutcome<'_>,
        limits: Limits,
        (cap, held): (usize, usize),
        work: &mut work::Allowance,
    ) -> Result<(bool, Option<ResultLimit>), QueryCommandError> {
        if !self
            .entries
            .get(&call.statement)
            .is_some_and(|entry| call.belongs_to(entry))
        {
            return Ok((false, None));
        }
        // The common staging path already bounded provider failure text.
        // A refusal message is generated by the manager itself.
        // Data is admitted as a query result is, by the same function (#90).
        // A missing result has no data and charges nothing. The other
        // registrations' data stays and this one's is replaced: summing it
        // walks the registrations, charged before it runs (#457).
        let entries = &self.entries;
        let admitted = results::admit(&outcome, limits, false, cap, work, |bytes, walk| {
            if !walk("mutation data", entries.capacity()) {
                return None;
            }
            #[cfg(test)]
            walk_tests::walking("mutation data", entries.capacity());
            let others = entries
                .iter()
                .filter(|(id, _)| **id != call.statement)
                .fold(0usize, |sum, (_, entry)| sum.saturating_add(entry.bytes));
            Some(held.saturating_add(others).saturating_add(bytes) <= cap)
        })?;
        let Some(entry) = self.entries.get_mut(&call.statement) else {
            return Ok((false, None));
        };
        let tool = &entry.tool;
        let refused = match admitted {
            Some(Admitted::Data(data, bytes)) => {
                entry.result = result("success", Some(data), None);
                entry.bytes = bytes;
                entry.error = None;
                return Ok((true, None));
            }
            Some(Admitted::Missing) => {
                entry.result = result("success", None, None);
                entry.bytes = 0;
                entry.error = None;
                return Ok((true, None));
            }
            Some(Admitted::Refused(limit)) => Some(limit),
            None => None,
        };
        // A refused result is delivered as a failed call, including for an
        // older submission: lang-core 1.1.0 lets a stale outcome replace a
        // newer one, and a refusal behaves as that call's failure.
        let message = refused.map(|limit| limit.to_string());
        let outcome = match &message {
            Some(message) => ToolOutcome::CallFailed(message),
            None => outcome,
        };
        let (code, detail, message, hint) = match outcome {
            ToolOutcome::Result(_) | ToolOutcome::ResultValue(_) => return Ok((false, None)),
            ToolOutcome::ToolNotFound(names) => {
                let available = names.join(", ");
                let detail = format!(
                    "[openui] No handler for tool \"{}\". Available: {}",
                    call.dispatched_tool,
                    if available.is_empty() {
                        "(none)"
                    } else {
                        &available
                    }
                );
                (
                    "tool-not-found",
                    detail,
                    format!("Mutation tool \"{tool}\" not found"),
                    (!names.is_empty()).then(|| format!("Available tools: {available}")),
                )
            }
            ToolOutcome::McpError(text) => (
                "mcp-error",
                format!(
                    "MCP tool error: {}",
                    if text.is_empty() {
                        "Unknown error"
                    } else {
                        text
                    }
                ),
                format!("Mutation \"{tool}\" returned an error: {text}"),
                None,
            ),
            ToolOutcome::CallFailed(text) => (
                "tool-error",
                text.to_owned(),
                format!("Mutation \"{tool}\" failed: {text}"),
                None,
            ),
        };
        let mut error = JsObject::new();
        for (key, value) in [
            ("source", "mutation"),
            ("code", code),
            ("message", &message),
            ("statementId", &call.statement),
            ("component", "Mutation"),
        ] {
            error.define(key, Value::Str(value.into()));
        }
        if let Some(raw) = &entry.raw_tool {
            error.define("toolName", raw.clone());
        }
        if let Some(hint) = hint {
            error.define("hint", Value::Str(hint));
        }
        entry.error = Some(Value::Obj(Arc::new(error)));
        entry.result = result("error", None, Some(Value::Str(detail)));
        entry.bytes = 0;
        Ok((true, refused))
    }
}
