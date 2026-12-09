//! One tool delivery spends one work allowance (#222). Raw result validation, snapshot admission,
//! reference preparation and the reader cascade each keep their own result
//! room, but all of them draw on the same work. A phase with room of its own
//! starts on the remaining balance. Reader evaluation also keeps its
//! program-scaled allowance. Each newly suspended reader gets one error row.
//!
//! A walk of a container is charged before it runs, by the container: a hash
//! table's capacity (the buckets a walk visits), a vector's length or the
//! entries a removal shifts (#457). The bookkeeping walks that let a delivery
//! settle once its result is admitted (the error rows' holders, the retry
//! copy, releasing entries, suspending readers, dispatch and publication) are
//! held back from the balance when the delivery starts, so a cascade or a
//! measurement that spends the rest cannot leave them unpaid. What the hold
//! does not use is returned before publication.
use super::*;

pub(super) struct Allowance {
    left: usize,
    // Work held back for the bookkeeping walks, already debited.
    held: usize,
    // An unpaid retirement: see [`Allowance::retire_unpaid`].
    retiring: bool,
    #[cfg(feature = "query-audit")]
    audit: DeliveryWork,
}

/// The work one delivery measured on its own counters, for tests. Outside the
/// supported interface.
#[cfg(feature = "query-audit")]
#[doc(hidden)]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct DeliveryWork {
    /// The ordinary delivery allowance, capped at the work limit for any program size.
    pub limit: usize,
    /// Ordinary work debits across all phases.
    pub spent: usize,
    /// Portion of ordinary work spent comparing the published snapshot, its
    /// walks (counted in `walks`) aside.
    pub publication: usize,
    /// Admission work for newly suspended readers, one error row each.
    pub listing: usize,
    /// Supplied bytes of the prepared references, measured apart from the debits.
    pub prepared_bytes: usize,
    /// Portion of ordinary work charged for walking or moving the manager's
    /// containers, by the container (#457). Work held back and returned
    /// unused is not counted.
    pub walks: usize,
    /// Work held back for bookkeeping walks when the delivery started and
    /// returned unused: when the balance ran out, `spent` and this are the
    /// whole allowance (#457).
    pub returned: usize,
}

impl Allowance {
    pub(super) fn new(limits: Limits) -> Self {
        let left = limits.work_for(usize::MAX);
        Self {
            left,
            held: 0,
            retiring: false,
            #[cfg(feature = "query-audit")]
            audit: DeliveryWork {
                limit: left,
                ..DeliveryWork::default()
            },
        }
    }

    /// Run a phase with room of its own on the work that is left.
    pub(super) fn phase<T>(
        &mut self,
        limits: Limits,
        f: impl FnOnce(&ExpressionEvaluator<'_>) -> T,
    ) -> (T, EvaluationFlags) {
        let session = EvaluationSession::with_limits(
            &(),
            0,
            crate::admission::fixed(limits).with_work(self.left),
        );
        let out = session.with_evaluator(|eval| {
            let out = f(eval);
            self.left = eval.remaining_work();
            #[cfg(feature = "query-audit")]
            {
                self.audit.spent = self.audit.spent.saturating_add(eval.work_debits());
            }
            out
        });
        (out, session.flags())
    }

    /// Charge a walk of `units` before it runs, so the balance can refuse
    /// it first. Nothing is charged when the balance cannot pay for all of it.
    pub(super) fn charge_walk(
        &mut self,
        site: &'static str,
        limits: Limits,
        units: usize,
    ) -> Result<(), QueryCommandError> {
        #[cfg(not(test))]
        let _ = site;
        let left = self.left;
        if units > left {
            return Err(QueryCommandError::Limit(crate::admission::size_error()));
        }
        let (charged, flags) = self.phase(limits, |eval| eval.charge_work(units));
        check_cuts(flags)?;
        if !charged {
            return Err(QueryCommandError::Limit(crate::admission::size_error()));
        }
        self.note_walk(units);
        #[cfg(test)]
        walk_tests::paid(site, units);
        Ok(())
    }

    /// Count `units` charged within a phase for a walk (#457).
    pub(super) fn note_walk(&mut self, units: usize) {
        #[cfg(feature = "query-audit")]
        {
            self.audit.walks = self.audit.walks.saturating_add(units);
        }
        #[cfg(not(feature = "query-audit"))]
        let _ = units;
    }

    /// Hold `units` back for bookkeeping walks: debited now, spent with
    /// [`Self::pay`], and what is left returned by [`Self::release_held`].
    pub(super) fn hold(&mut self, limits: Limits, units: usize) -> Result<(), QueryCommandError> {
        self.charge_walk("hold", limits, units)?;
        self.held = self.held.saturating_add(units);
        Ok(())
    }

    /// Pay for a bookkeeping walk from the held work, and from the balance
    /// for what the hold does not cover.
    pub(super) fn pay(
        &mut self,
        site: &'static str,
        limits: Limits,
        units: usize,
    ) -> Result<(), QueryCommandError> {
        let from_held = units.min(self.held);
        let rest = units - from_held;
        if rest > 0 {
            self.charge_walk(site, limits, rest)?;
        }
        self.held -= from_held;
        #[cfg(test)]
        if from_held > 0 {
            walk_tests::paid(site, from_held);
        }
        Ok(())
    }

    /// Make this an unpaid retirement (#457, ADR 0013 note of 2026-12-09):
    /// a completion that admits no data (a refused result, a discarded
    /// payload, a missing result, a disposed manager) retires its call at
    /// any work limit its program registered at. Its bookkeeping walks, the
    /// ones made through [`Self::retirement_walk`] and
    /// [`Self::retirement_pay`], are a fixed number of single passes over
    /// tables the registered program bounds, and go unpaid. Every other
    /// charge on this allowance is still taken.
    pub(super) fn retire_unpaid(&mut self) {
        self.retiring = true;
    }

    /// Whether this is an unpaid retirement.
    pub(super) fn retiring(&self) -> bool {
        self.retiring
    }

    /// A bookkeeping walk of a retirement: unpaid in an unpaid retirement,
    /// otherwise [`Self::charge_walk`].
    pub(super) fn retirement_walk(
        &mut self,
        site: &'static str,
        limits: Limits,
        units: usize,
    ) -> Result<(), QueryCommandError> {
        if self.retiring {
            #[cfg(test)]
            walk_tests::exempt(site, units);
            #[cfg(not(test))]
            let _ = site;
            return Ok(());
        }
        self.charge_walk(site, limits, units)
    }

    /// A held bookkeeping walk of a retirement: unpaid in an unpaid
    /// retirement, otherwise [`Self::pay`].
    pub(super) fn retirement_pay(
        &mut self,
        site: &'static str,
        limits: Limits,
        units: usize,
    ) -> Result<(), QueryCommandError> {
        if self.retiring {
            #[cfg(test)]
            walk_tests::exempt(site, units);
            #[cfg(not(test))]
            let _ = site;
            return Ok(());
        }
        self.pay(site, limits, units)
    }

    /// Return the work held back and not spent to the balance.
    pub(super) fn release_held(&mut self) -> usize {
        let held = self.held;
        self.left = self.left.saturating_add(self.held);
        #[cfg(feature = "query-audit")]
        {
            self.audit.spent = self.audit.spent.saturating_sub(self.held);
            self.audit.walks = self.audit.walks.saturating_sub(self.held);
        }
        self.held = 0;
        held
    }

    /// The balance left, held work excluded.
    #[cfg(feature = "query-audit")]
    pub(super) fn left(&self) -> usize {
        self.left
    }

    /// Reader evaluation has its own input credit and local allowance.
    /// Pass the delivery balance through it alongside those local limits.
    pub(super) fn cascade<T>(
        &mut self,
        session: &EvaluationSession<'_>,
        run: impl FnOnce() -> T,
    ) -> T {
        #[cfg(feature = "query-audit")]
        let start = session.with_evaluator(|eval| eval.work_debits());
        let result = session.with_command_work(&mut self.left, run);
        #[cfg(feature = "query-audit")]
        {
            let spent = session.with_evaluator(|eval| eval.work_debits()) - start;
            self.audit.spent = self.audit.spent.saturating_add(spent);
        }
        result
    }

    /// A cut replaces a previously admitted value with null and exactly one
    /// object of string fields. Its construction bounds the separate allowance.
    /// Count the same object visit, text walks and JSON bytes as reserve_value.
    #[cfg(feature = "query-audit")]
    pub(super) fn listing_row(&mut self, fields: &[(&str, &str)]) {
        let mut cost = 3usize.saturating_add(fields.len().saturating_sub(1));
        for &(key, value) in fields {
            cost = cost
                .saturating_add(7) // two text visits, four quotes and a colon
                .saturating_add(key.len())
                .saturating_add(value.len())
                .saturating_add(openui_lang::json_string_len(key))
                .saturating_add(openui_lang::json_string_len(value));
        }
        self.audit.listing = self.audit.listing.saturating_add(cost);
    }

    #[cfg(feature = "query-audit")]
    pub(super) fn prepared(&mut self, bytes: usize) {
        self.audit.prepared_bytes = self.audit.prepared_bytes.saturating_add(bytes);
    }

    #[cfg(feature = "query-audit")]
    pub(super) fn audit(&self) -> DeliveryWork {
        self.audit
    }
}

/// A command's work limit as a plain count, for a command that evaluates
/// nothing: each walk is charged before it runs, and refused, with nothing
/// charged, when the rest cannot pay for it (#457).
pub(super) struct Budget(std::cell::Cell<usize>);

impl Budget {
    pub(super) fn new(limits: Limits) -> Self {
        Self(std::cell::Cell::new(limits.work_for(usize::MAX)))
    }

    pub(super) fn left(&self) -> usize {
        self.0.get()
    }

    pub(super) fn charge(&self, site: &'static str, units: usize) -> bool {
        #[cfg(not(test))]
        let _ = site;
        let left = self.0.get();
        let Some(rest) = left.checked_sub(units) else {
            return false;
        };
        self.0.set(rest);
        #[cfg(test)]
        walk_tests::paid(site, units);
        true
    }
}

/// Within a phase: charge a walk of `units` before it runs. False, and
/// nothing charged, when the phase cannot pay for all of it (#457).
pub(super) fn charge_walk_in(
    eval: &ExpressionEvaluator<'_>,
    site: &'static str,
    units: usize,
) -> bool {
    #[cfg(not(test))]
    let _ = site;
    let left = eval.remaining_work();
    if units > left || !eval.charge_work(units) {
        return false;
    }
    #[cfg(test)]
    walk_tests::paid(site, units);
    true
}

/// What the manager's walks cost, in units of work, by the containers they
/// walk (#457). A hash table costs its capacity, the buckets a walk visits;
/// a vector its length.
impl QueryManager {
    /// Copying the manager for a candidate: every table and list.
    pub(super) fn copy_walk(&self) -> usize {
        [
            self.queries.capacity(),
            self.cache.capacity(),
            self.order.len(),
            self.mutations.capacity(),
            self.mutations.order_len(),
            self.extra_keys.capacity(),
            self.timer_count(),
            // The strings the copy duplicates (#457 review).
            self.id_bytes,
            self.id_bytes,
            self.clock.ids(),
            self.mutations.copied(),
            self.extra_bytes,
        ]
        .into_iter()
        .fold(0, usize::saturating_add)
    }

    /// The reader plan: its nodes and their reads.
    pub(super) fn plan_walk(&self) -> usize {
        self.readers.as_ref().map_or(0, |plan| plan.walk)
    }

    /// Projecting the snapshot: the registrations for pending calls and for
    /// withheld errors, the waiting queries' reads, the order, and the
    /// mutations for their errors and their results.
    pub(super) fn projection_walk(&self) -> usize {
        let queries = self.queries.capacity();
        let mutations = self.mutations.order_len();
        [
            queries,
            queries,
            self.plan_walk(),
            self.order.len(),
            mutations,
            mutations,
        ]
        .into_iter()
        .fold(0, usize::saturating_add)
    }

    /// Comparing a projection with the published one: at most a field per
    /// query and mutation and the three status lists, an error row per query
    /// and mutation and the withheld-error diagnostic, and a loading and a
    /// refetching entry per query.
    pub(super) fn compare_walk(&self) -> usize {
        let queries = self.order.len();
        let mutations = self.mutations.order_len();
        [
            queries, mutations, 3, queries, mutations, 1, queries, queries,
        ]
        .into_iter()
        .fold(0, usize::saturating_add)
    }

    /// Suspending stale readers after a cut: the plan, and the registrations
    /// twice.
    pub(super) fn suspension_walk(&self) -> usize {
        self.queries
            .capacity()
            .saturating_mul(2)
            .saturating_add(self.plan_walk())
    }

    /// The update's diagnostics: both plans for their reader diagnostics and
    /// the timers for the next deadline.
    pub(super) fn diagnostics_walk(&self, previous: &Self) -> usize {
        self.plan_walk()
            .saturating_add(previous.plan_walk())
            .saturating_add(self.timer_count())
    }

    /// Everything a delivery holds back when it starts, so that an admitted
    /// outcome always settles: settling the readers (twice, if a refused
    /// snapshot retries with the error), the retry's copy, withholding errors,
    /// both releases, the plan's staleness, the remembered run's readers,
    /// suspension after a cut, dispatch, projection, comparison and the
    /// diagnostics. What is not used is returned before publication.
    pub(super) fn bookkeeping_walk(&self) -> usize {
        let queries = self.queries.capacity();
        let release = self.release_walk();
        [
            queries.saturating_mul(2),
            self.copy_walk(),
            queries,
            release,
            self.plan_walk(),
            queries,
            self.suspension_walk(),
            queries,
            release,
            self.projection_walk(),
            self.compare_walk(),
            self.diagnostics_walk(self),
        ]
        .into_iter()
        .fold(0, usize::saturating_add)
    }
}
