//! One embedder-supplied clock. Timers retain their installation order when
//! their deadlines tie, including after one statement changes its interval.
use super::*;

pub(super) struct Interval {
    raw: Value,
    millis: u64,
}

impl Interval {
    pub(super) fn new(raw: Option<Value>, seconds: f64, minimum_ms: u64) -> Option<Self> {
        if !seconds.is_finite() || seconds <= 0.0 {
            return None;
        }
        // setInterval uses whole milliseconds. Its signed 32-bit delay
        // overflows to one millisecond on the reference platform.
        let delay = seconds * 1000.0;
        let millis = if delay > f64::from(i32::MAX) {
            1
        } else {
            delay as u64
        };
        Some(Self {
            raw: raw?,
            millis: millis.max(minimum_ms),
        })
    }
}

#[derive(Clone)]
struct Timer {
    id: String,
    interval: Arc<Interval>,
    due: u64,
}

#[derive(Clone)]
pub(super) struct Clock {
    now: u64,
    pub(super) minimum_ms: u64,
    timers: Vec<Timer>,
    // The bytes of the timers' statement ids, which a copy of the clock or
    // an edit of its timers duplicates (#457).
    ids: usize,
}

impl Default for Clock {
    fn default() -> Self {
        Self {
            now: 0,
            minimum_ms: 1000,
            timers: Vec::new(),
            ids: 0,
        }
    }
}

// Keep timer installation order across the entire registration or cascade.
pub(super) struct TimerEdits {
    now: u64,
    next: usize,
    by_id: HashMap<String, (usize, Timer)>,
}

impl TimerEdits {
    #[cfg(test)]
    pub(super) fn len(&self) -> usize {
        self.by_id.len()
    }
    pub(super) fn set(&mut self, id: &str, interval: Option<&Arc<Interval>>) {
        if let Some(interval) = interval {
            if self.by_id.get(id).is_some_and(|(_, old)| {
                crate::store::same(Some(&old.interval.raw), Some(&interval.raw))
            }) {
                return;
            }
            self.by_id.insert(
                id.to_owned(),
                (
                    self.next,
                    Timer {
                        id: id.to_owned(),
                        due: self.now + interval.millis,
                        interval: interval.clone(),
                    },
                ),
            );
            self.next = self.next.saturating_add(1);
        } else {
            self.by_id.remove(id);
        }
    }
}

impl Clock {
    /// The bytes of the timers' ids.
    pub(super) fn ids(&self) -> usize {
        self.ids
    }

    /// [`Self::ids`], measured by walking the timers.
    #[cfg(test)]
    pub(super) fn timer_ids(&self) -> usize {
        self.timers.iter().map(|t| t.id.len()).sum()
    }

    pub(super) fn edit(&mut self) -> TimerEdits {
        self.ids = 0;
        TimerEdits {
            now: self.now,
            next: self.timers.len(),
            by_id: self
                .timers
                .drain(..)
                .enumerate()
                .map(|(i, t)| (t.id.clone(), (i, t)))
                .collect(),
        }
    }
    pub(super) fn install(&mut self, edits: TimerEdits) {
        let mut timers: Vec<_> = edits.by_id.into_values().collect();
        timers.sort_unstable_by_key(|(i, _)| *i);
        self.timers.extend(timers.into_iter().map(|(_, t)| t));
        self.ids = self.timers.iter().map(|t| t.id.len()).sum();
    }
    pub(super) fn reconcile(
        &mut self,
        active: &HashSet<&str>,
        intervals: Vec<(&str, Option<Arc<Interval>>)>,
    ) {
        if self.timers.is_empty() && intervals.iter().all(|(_, t)| t.is_none()) {
            return;
        }
        self.timers.retain(|t| active.contains(t.id.as_str()));
        let mut edits = self.edit();
        for (id, interval) in intervals {
            edits.set(id, interval.as_ref());
        }
        self.install(edits);
    }
}

impl QueryManager {
    pub(super) fn idle_update(&self) -> QueryUpdate {
        QueryUpdate {
            calls: Vec::new(),
            changed: false,
            next_refresh_due_ms: self.next_refresh_due_ms(),
            ..QueryUpdate::default()
        }
    }

    /// Construct a manager with a polling floor in whole milliseconds.
    pub fn with_refresh_minimum(
        limits: Limits,
        minimum_ms: u64,
    ) -> Result<Self, QueryCommandError> {
        if !(1..=i32::MAX as u64).contains(&minimum_ms) {
            return Err(QueryCommandError::InvalidClock);
        }
        let mut manager = Self::with_limits(limits);
        manager.clock.minimum_ms = minimum_ms;
        Ok(manager)
    }

    /// The polling floor selected when this manager was constructed.
    pub fn refresh_minimum_ms(&self) -> u64 {
        self.clock.minimum_ms
    }

    /// The timers installed, the length of a walk of them.
    pub(super) fn timer_count(&self) -> usize {
        self.clock.timers.len()
    }

    /// Earliest absolute deadline, in milliseconds on the supplied clock.
    pub fn next_refresh_due_ms(&self) -> Option<u64> {
        self.clock.timers.iter().map(|t| t.due).min()
    }

    /// Whether registrations and calls are suspended until activation.
    pub fn is_disposed(&self) -> bool {
        self.disposed
    }

    pub(super) fn stop(&mut self) {
        self.lifecycle = Arc::new(());
        self.disposed = true;
        self.clock.timers.clear();
        self.clock.ids = 0;
        self.mutations = Mutations::default();
        for entry in self.cache.values_mut() {
            entry.pending = None;
            entry.run_again = None;
        }
    }

    /// After the first registration on resume is refused, re-arm complete,
    /// ready queries of the last accepted program, up to the exclusive
    /// statement position supplied by the session. Sample the draw's clock.
    /// A timer already installed by a delivery keeps its deadline.
    pub fn restore_refreshes(
        &mut self,
        accepted: &ParseResult,
        now_ms: Option<u64>,
        before: usize,
    ) {
        let now = now_ms.unwrap_or(self.clock.now);
        if self.disposed || !self.accepts_clock(now) {
            return;
        }
        // Charge the statement walk as registration does. The second pass
        // visits only the eligible IDs admitted by this walk.
        let mut left = self.limits.work_for(usize::MAX);
        let mut intervals = Vec::new();
        for statement in accepted.query_statements.iter().take(before) {
            let id = statement.statement_id.as_str();
            let Some(remaining) = left.checked_sub(id.len().saturating_add(1)) else {
                return;
            };
            left = remaining;
            if statement.complete
                && !self.waits(id)
                && let Some(interval) = self.queries.get(id).and_then(|q| q.interval.as_ref())
            {
                intervals.push((id, interval));
            }
        }
        self.clock.now = now;
        if !intervals.is_empty() {
            let mut edits = self.clock.edit();
            for (id, interval) in intervals {
                if !edits.by_id.contains_key(id) {
                    edits.set(id, Some(interval));
                }
            }
            self.clock.install(edits);
        }
    }

    fn accepts_clock(&self, now: u64) -> bool {
        // Reserve room for a full platform interval beyond every accepted time.
        now >= self.clock.now && now <= u64::MAX - i32::MAX as u64
    }

    /// Set the origin for intervals installed during a host operation. An
    /// already-queued timer fires only when the host delivers its callback.
    pub fn sample_clock(&mut self, now: u64) -> Result<(), QueryCommandError> {
        if !self.accepts_clock(now) {
            return Err(QueryCommandError::InvalidClock);
        }
        self.clock.now = now;
        Ok(())
    }

    pub(super) fn advance(&mut self, now: u64) -> Result<Vec<ToolCall>, QueryCommandError> {
        self.sample_clock(now)?;
        let mut ticks = Vec::new();
        for timer in &mut self.clock.timers {
            if timer.due <= now {
                ticks.push((timer.due, timer.id.clone()));
                timer.due = now + timer.interval.millis;
            }
        }
        // A late host runs each overdue callback once, earliest deadline first.
        // Re-arming precedes the fetch checks so a skipped tick also waits a full period.
        ticks.sort_by_key(|(due, _)| *due);
        let mut calls = Vec::new();
        for (_, id) in ticks {
            if self.waits(&id) {
                continue;
            }
            if let Some(query) = self.queries.get(&id)
                && let Some(entry) = self.cache.get_mut(&query.key)
                && entry.pending.is_none()
            {
                calls.push(runs::start_call(
                    &self.owner,
                    &self.lifecycle,
                    entry,
                    query.key.clone(),
                    &query.request,
                ));
            }
        }
        Ok(calls)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evaluating_an_interval_leaves_no_seconds_for_the_next_statement() {
        let library = openui_lang::Library::from_json_schema(&JsonValue::Null);
        let program = openui_lang::parse(
            "a=Query(\"a\",{},null,2)\nb=Query(\"b\",{},null,false)",
            &library,
            None,
        );
        assert_eq!(program.query_statements.len(), 2);
        let manager = QueryManager::default();
        let measured = PreparedProgram::new(&program, manager.limits);
        let budget = EvaluationSession::with_limits(&(), measured.input_bytes(), manager.limits);
        manager
            .with_statement_evaluator(
                &TreeInput::new(&program),
                &Store::new(),
                &budget,
                &measured,
                |scope, eval| {
                    for statement in &program.query_statements {
                        scope.node(statement, eval)?;
                        assert_eq!(scope.seconds.get(), 0.0);
                    }
                    Ok(())
                },
            )
            .unwrap();
    }
}
