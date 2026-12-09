//! The two rules of #457, checked at every walk of the query runtime's
//! containers on the paths that have a work allowance.
//!
//! 1. A walk is charged by the container it walks or moves (a hash table's
//!    capacity, a vector's length or the tail it shifts), before it runs,
//!    against the command's allowance.
//! 2. A refused command does nothing first: no walk it could not pay for,
//!    and no change to live state, lazy views included.
//!
//! Two records meet here. Every charge credits its site with the units it
//! took. Every walk reports, as it starts, the size of what it is about to
//! walk, move or copy, measured here independently of the charge (a
//! table's capacity, a list's length, the bytes a copy duplicates), and
//! spends that much of its site's credit. A walk that finds less credit
//! than its size was not paid for before it started: charged too little,
//! by the item count instead of the container, after the walk, or not at
//! all. Credit is per command: [`take`] clears it.
use super::*;
use std::cell::RefCell;

#[derive(Clone, Debug)]
pub(super) struct Walk {
    pub(super) site: &'static str,
    /// The site's credit when the walk started.
    pub(super) credit: usize,
    /// What the walk is about to visit, move or copy.
    pub(super) size: usize,
    /// The credit was an unpaid retirement's exemption, not a charge.
    pub(super) exempt: bool,
}

/// The walks an unpaid retirement may leave unpaid (#457, ADR 0013 note of
/// 2026-12-09). An exemption anywhere else fails [`assert_paid`].
pub(super) const RETIREMENT_SITES: [&str; 17] = [
    "copy",
    "current readers",
    "cache admission",
    "mutation data",
    "snapshot admission",
    "body visits",
    "withhold",
    "release",
    "stale readers",
    "remembered",
    "suspension",
    "dispatch",
    "projection",
    "compare",
    "diagnostics",
    "abandon holders",
    "abandon calls",
];

thread_local! {
    static WALKS: RefCell<Vec<Walk>> = const { RefCell::new(Vec::new()) };
    static CREDIT: RefCell<HashMap<&'static str, usize>> = RefCell::new(HashMap::new());
    static EXEMPT: RefCell<HashSet<&'static str>> = RefCell::new(HashSet::new());
}

/// A walk of `units` at `site` an unpaid retirement leaves unpaid: it
/// credits the site as a charge would, marked as an exemption.
pub(super) fn exempt(site: &'static str, units: usize) {
    EXEMPT.with_borrow_mut(|e| e.insert(site));
    paid(site, units);
}

/// A charge of `units` taken for walks at `site`.
pub(super) fn paid(site: &'static str, units: usize) {
    CREDIT.with_borrow_mut(|c| {
        let credit = c.entry(site).or_default();
        *credit = credit.saturating_add(units);
    });
}

/// A walk at `site` of `size` units is starting, the only walk its charge
/// pays for: what the charge left unspent cannot pay for a later walk.
pub(super) fn walking(site: &'static str, size: usize) {
    walking_part(site, size);
    done(site);
}

/// A walk at `site` of `size` units is starting, one of several its charge
/// pays for; [`done`] ends the group.
pub(super) fn walking_part(site: &'static str, size: usize) {
    let credit = CREDIT.with_borrow_mut(|c| {
        let credit = c.entry(site).or_default();
        let before = *credit;
        *credit = before.saturating_sub(size);
        before
    });
    let exempt = EXEMPT.with_borrow(|e| e.contains(site));
    WALKS.with_borrow_mut(|w| {
        w.push(Walk {
            site,
            credit,
            size,
            exempt,
        })
    });
}

/// The walks a charge at `site` paid for are over: its unspent part is gone.
pub(super) fn done(site: &'static str) {
    CREDIT.with_borrow_mut(|c| {
        c.remove(site);
    });
    EXEMPT.with_borrow_mut(|e| {
        e.remove(site);
    });
}

pub(super) fn take() -> Vec<Walk> {
    CREDIT.with_borrow_mut(HashMap::clear);
    EXEMPT.with_borrow_mut(HashSet::clear);
    WALKS.with_borrow_mut(std::mem::take)
}

/// Every walk paid for before it started, or left unpaid only by an unpaid
/// retirement at one of [`RETIREMENT_SITES`].
pub(super) fn assert_all_paid_or_retired(walks: &[Walk]) {
    for walk in walks {
        assert!(walk.credit >= walk.size, "unpaid walk {walk:?}");
        assert!(
            !walk.exempt || RETIREMENT_SITES.contains(&walk.site),
            "a walk outside the retirement's exemption went unpaid: {walk:?}"
        );
    }
}

/// The walks at `site` that broke rule 1, and how many walks there were.
pub(super) fn unpaid(walks: &[Walk], site: &str) -> (Vec<Walk>, usize) {
    let at: Vec<_> = walks.iter().filter(|w| w.site == site).cloned().collect();
    let count = at.len();
    (
        at.into_iter().filter(|w| w.credit < w.size).collect(),
        count,
    )
}

/// What copying `m` for a candidate duplicates, measured by walking it:
/// every table's buckets and every list's entries, and the bytes of every
/// string the copy duplicates (statement ids in the registrations, the
/// order and the timers; mutation ids, tool names and string tool values;
/// extra-key tool names, field names and string values).
pub(super) fn copy_size(m: &QueryManager) -> usize {
    let ids: usize = m.queries.keys().map(String::len).sum();
    let order: usize = m.order.iter().map(String::len).sum();
    let timers = m.clock.timer_ids();
    let extra: usize = m
        .extra_keys
        .iter()
        .map(|(tool, extra)| {
            tool.len()
                + extra
                    .fields
                    .iter()
                    .map(|(name, ast)| {
                        name.len()
                            + match ast {
                                Ast::Str(text) => text.len(),
                                _ => 0,
                            }
                    })
                    .sum::<usize>()
        })
        .sum();
    m.queries.capacity()
        + m.cache.capacity()
        + m.order.len()
        + m.mutations.capacity()
        + m.mutations.order_len()
        + m.extra_keys.capacity()
        + m.timer_count()
        + ids
        + order
        + timers
        + m.mutations.measured_bytes()
        + extra
}

/// What projecting `m`'s snapshot walks, measured by walking it.
pub(super) fn projection_size(m: &QueryManager) -> usize {
    let reads: usize = m
        .queries
        .values()
        .filter(|q| !q.suspended() && q.waiting())
        .map(|q| q.reads.len())
        .sum();
    2 * m.queries.capacity() + m.order.len() + reads + 2 * m.mutations.order_len()
}

/// A plan's nodes and their reads, measured by walking them.
pub(super) fn nodes_size(nodes: &[Arc<Node>]) -> usize {
    nodes.iter().map(|n| 1 + n.reads.len()).sum()
}

fn lib() -> openui_lang::Library {
    openui_lang::Library::from_json_schema(&JsonValue::Null)
}

fn evaluate(m: &mut QueryManager, source: &str, store: &Store) -> Vec<ToolCall> {
    let program = openui_lang::parse(source, &lib(), None);
    m.apply(QueryCommand::Evaluate {
        program: &program,
        store,
    })
    .unwrap()
    .calls
}

fn call<'a>(calls: &'a [ToolCall], tool: &str) -> &'a ToolCall {
    calls
        .iter()
        .find(|c| c.tool_name == tool)
        .unwrap_or_else(|| panic!("no call for {tool}"))
}

/// What a command left behind, to compare a refusal with the manager before.
fn state(m: &QueryManager) -> String {
    // Read the published fields without building either lazy view.
    let mut fields = JsObject::new();
    for (id, value) in m.snapshot.fields.iter() {
        fields.define(id, value.as_ref().clone());
    }
    let json = crate::tree::value_json(&Value::Obj(Arc::new(fields)));
    format!(
        "{json}|{}|{}|{}|{:?}|{}",
        m.cache.len(),
        m.cache_bytes,
        m.queries.len(),
        m.reader_diagnostic(),
        m.snapshot.json.get().is_some(),
    )
}

/// Deliver `outcome` for `id` on a copy of `base` at each work limit in
/// `limits`, and return every walk. At a limit that refuses the delivery,
/// the copy must be exactly as it was and the receipt still pending.
fn sweep(
    base: &QueryManager,
    id: &ToolCallId,
    outcome: &ToolOutcome<'_>,
    limits: impl IntoIterator<Item = usize>,
) -> (Vec<Walk>, usize, usize) {
    let mut walks = Vec::new();
    let (mut accepted, mut refused) = (0, 0);
    for work in limits {
        let mut m = base.candidate();
        m.limits = base.limits.with_work(work);
        // As if registered under these limits: the reader plan's program
        // receipt belongs to the limits it was measured under.
        if let Some(plan) = m.readers.as_mut() {
            plan.measured = PreparedProgram::new(&plan.program, m.limits);
        }
        let before = state(&m);
        id.0.consumed.store(false, Ordering::Relaxed);
        take();
        let result = m.apply(QueryCommand::Complete {
            id,
            outcome: outcome.clone(),
        });
        let taken = take();
        // A delivery that admits data is no retirement: nothing goes unpaid.
        assert!(
            taken.iter().all(|w| !w.exempt),
            "a data delivery at {work} left walks unpaid"
        );
        walks.extend(taken);
        match result {
            Ok(_) => accepted += 1,
            Err(_) => {
                refused += 1;
                assert!(id.is_pending(), "a refusal at {work} consumed the receipt");
                assert_eq!(state(&m), before, "a refusal at {work} changed the manager");
            }
        }
    }
    id.0.consumed.store(false, Ordering::Relaxed);
    (walks, accepted, refused)
}

fn assert_paid(walks: &[Walk], sites: &[&str]) {
    assert_all_paid_or_retired(walks);
    for site in sites {
        let (unpaid, count) = unpaid(walks, site);
        assert!(count > 0, "the scenario never walked at {site}");
        assert!(
            unpaid.is_empty(),
            "{} of {count} walks at {site} started with less charged for them than \
             their size, first {:?}",
            unpaid.len(),
            unpaid[0]
        );
    }
}

/// The full work a delivery of `outcome` takes at default limits.
fn full_work(base: &QueryManager, id: &ToolCallId, outcome: &ToolOutcome<'_>) -> usize {
    let mut m = base.candidate();
    id.0.consumed.store(false, Ordering::Relaxed);
    m.apply(QueryCommand::Complete {
        id,
        outcome: outcome.clone(),
    })
    .unwrap();
    id.0.consumed.store(false, Ordering::Relaxed);
    m.last_delivery_work().unwrap().spent
}

/// Readers and previous keys around a source, so a success releases
/// entries, moves readers and publishes. 40 filler queries make the
/// registrations table larger than any single charge in the scenario.
fn readers_scenario() -> (QueryManager, ToolCall) {
    let mut store = Store::default();
    store.set("$f", Some(Value::Num(0.0))).unwrap();
    let fillers: String = (0..40).map(|i| format!("\nf{i}=Query(\"f\")")).collect();
    let source = format!(
        "$f = 0\ns=Query(\"s\",{{f:$f}})\nr=Query(\"r\",{{v:s}})\nt=Query(\"t\",{{v:s==null}}){fillers}"
    );
    let mut m = QueryManager::default().with_cache_limit(usize::MAX);
    let calls = evaluate(&mut m, &source, &store);
    let value = JsonValue::String("one".into());
    m.apply(QueryCommand::Complete {
        id: &call(&calls, "s").id,
        outcome: ToolOutcome::Result(Some(&value)),
    })
    .unwrap();
    store.set("$f", Some(Value::Num(1.0))).unwrap();
    let calls = evaluate(&mut m, &source, &store);
    (m, call(&calls, "s").clone_for_test())
}

impl ToolCall {
    fn clone_for_test(&self) -> ToolCall {
        ToolCall {
            id: self.id.clone(),
            tool_name: self.tool_name.clone(),
            args: self.args.clone(),
        }
    }
}

/// Row "stage a delivery" (every completion entry point stages): the
/// holder count, the manager's copy, the walk for current readers, cache
/// admission, snapshot admission and the release of unheld entries.
#[test]
fn staging_a_delivery_pays_for_every_walk_before_it_runs() {
    let (base, source) = readers_scenario();
    let value = Value::Str("two".repeat(40));
    let outcome = ToolOutcome::ResultValue(&value);
    let full = full_work(&base, &source.id, &outcome);
    let (walks, accepted, refused) = sweep(&base, &source.id, &outcome, 0..=2 * full + 4096);
    assert!(accepted > 0 && refused > 0, "{accepted} {refused}");
    assert_paid(
        &walks,
        &[
            "holders",
            "copy",
            "current readers",
            "cache admission",
            "snapshot admission",
            "release",
        ],
    );
}

/// Row "finish a delivery": the remembered run's holder walk, dispatch,
/// release, the snapshot's projection (including the withheld-error count)
/// and the comparison with the published snapshot.
#[test]
fn finishing_a_delivery_pays_for_every_walk_before_it_runs() {
    let (base, source) = readers_scenario();
    let value = Value::Str("two".repeat(40));
    let outcome = ToolOutcome::ResultValue(&value);
    let full = full_work(&base, &source.id, &outcome);
    let (walks, _, _) = sweep(&base, &source.id, &outcome, 0..=2 * full + 4096);
    assert_paid(
        &walks,
        &["remembered", "dispatch", "projection", "compare", "release"],
    );
    // The cascade's own setup, the suspension a cut leads to, and the
    // update's diagnostics.
    assert_paid(
        &walks,
        &[
            "stale readers",
            "round setup",
            "results",
            "body visits",
            "suspension",
            "diagnostics",
        ],
    );
}

/// Row "stage a delivery", the refusal branch (#284 round-3 review): with
/// 129 queries on one key and a result that spends the allowance in raw
/// validation and admission, hiding the errors walks the registrations, and
/// the projection counts the hidden errors. Neither may run unpaid.
#[test]
fn withholding_errors_pays_for_its_walk() {
    let fillers: String = (0..128).map(|i| format!("\nq{i}=Query(\"s\")")).collect();
    let mut m =
        QueryManager::with_limits(Limits::DEFAULT.with_work(16_000)).with_cache_limit(usize::MAX);
    let calls = evaluate(
        &mut m,
        &format!("s=Query(\"s\"){fillers}"),
        &Store::default(),
    );
    let source = call(&calls, "s");
    let mut walks = Vec::new();
    for len in (15_700..16_000).step_by(3) {
        let value = Value::Str("x".repeat(len));
        let (w, _, _) = sweep(&m, &source.id, &ToolOutcome::ResultValue(&value), [16_000]);
        walks.extend(w);
    }
    assert_paid(&walks, &["withhold"]);
}

/// Row "stage a delivery" for a mutation: the other registrations' data is
/// summed by walking them.
#[test]
fn a_mutation_delivery_pays_for_its_walk_of_the_registrations() {
    let fillers: String = (0..40).map(|i| format!("\nm{i}=Mutation(\"x\")")).collect();
    let program = openui_lang::parse(&format!("m=Mutation(\"m\"){fillers}"), &lib(), None);
    let mut base = QueryManager::default();
    base.register_mutations(&TreeInput::new(&program), &Store::default())
        .unwrap();
    let call = base.fire_mutation("m", None).unwrap().calls.remove(0);
    let value = Value::Str("ok".into());
    let outcome = ToolOutcome::ResultValue(&value);
    let full = full_work(&base, &call.id, &outcome);
    let (walks, _, _) = sweep(&base, &call.id, &outcome, 0..=2 * full + 4096);
    assert_paid(&walks, &["mutation data"]);
}

/// Row `discards_tool_outcome` (#284 round-3 review): the public preflight
/// counts the holders by walking the registrations.
#[test]
fn the_outcome_preflight_pays_for_its_holder_count() {
    let (base, source) = readers_scenario();
    take();
    assert!(!base.discards_tool_outcome(&source.id).unwrap());
    assert_paid(&take(), &["holders"]);
}

/// Row `ToolDelivery::needs_reader_context`: the host asks it of a staged
/// delivery, maybe repeatedly. It walks the reader plan.
#[test]
fn asking_whether_readers_need_context_is_paid_for() {
    let (mut base, source) = readers_scenario();
    let value = Value::Str("two".into());
    let staged = base
        .stage_tool_call(&source.id, ToolCallOutcome::Result(value))
        .unwrap();
    take();
    for _ in 0..3 {
        assert!(!staged.needs_reader_context());
    }
    let walks = take();
    assert!(
        walks.iter().all(|w| w.site != "stale readers"),
        "the plan was walked again unpaid: {walks:?}"
    );
}

/// Row "register" (the registration transactions and `apply(Evaluate)`):
/// the manager's copy, the removal of registrations no longer in the
/// program, the release of unheld entries, the projection and the
/// comparison with the published snapshot. A small program replacing a
/// large one walks the large one's tables.
#[test]
fn a_registration_pays_for_every_walk_before_it_runs() {
    let fillers: String = (0..300)
        .map(|i| format!("\nf{i}=Query(\"f{i}\")"))
        .collect();
    let mut m = QueryManager::default();
    evaluate(
        &mut m,
        &format!("s=Query(\"s\"){fillers}"),
        &Store::default(),
    );
    take();
    evaluate(&mut m, "s=Query(\"s\")", &Store::default());
    // The same program again: the snapshot has the same fields to compare.
    evaluate(&mut m, "s=Query(\"s\")", &Store::default());
    assert_paid(
        &take(),
        &["copy", "registrations", "release", "projection", "compare"],
    );
}

/// Row `register_mutations`: a small set of mutations replacing a large one
/// walks the large one's registrations, then projects and compares.
#[test]
fn registering_mutations_pays_for_every_walk_before_it_runs() {
    let mutations = |n: usize| -> openui_lang::ParseResult {
        let text: Vec<_> = (0..n).map(|i| format!("m{i}=Mutation(\"t\")")).collect();
        openui_lang::parse(&text.join("\n"), &lib(), None)
    };
    let mut m = QueryManager::default();
    m.register_mutations(&TreeInput::new(&mutations(300)), &Store::default())
        .unwrap();
    take();
    for n in [1, 1] {
        m.register_mutations(&TreeInput::new(&mutations(n)), &Store::default())
            .unwrap();
    }
    assert_paid(&take(), &["registrations", "projection", "compare"]);
}

/// Row "register", rule 2 (#284 round-2 review): a registration the host's
/// read refuses must not build the published snapshot's lazy views. A
/// delivery that ran out of work for eager serialization leaves them cold.
#[test]
fn a_refused_registration_leaves_the_published_views_cold() {
    let (mut m, source) = readers_scenario();
    m.apply(QueryCommand::Complete {
        id: &source.id,
        outcome: ToolOutcome::ResultValue(&Value::Str("two".into())),
    })
    .unwrap();
    // The views as a delivery that could not pay for eager serialization
    // leaves them.
    m.snapshot = Arc::new(m.project_snapshot());
    assert!(m.snapshot.json.get().is_none() && m.snapshot.values.get().is_none());
    let program = openui_lang::parse("other=Query(\"other\")", &lib(), None);
    let mut ran = false;
    let refused = m.evaluate_transaction(&TreeInput::new(&program), &Store::default(), |_| {
        ran = true;
        Err::<(), QueryCommandError>(QueryCommandError::InvalidCall)
    });
    assert!(ran && matches!(refused, Err(QueryCommandError::InvalidCall)));
    assert!(
        m.snapshot.json.get().is_none() && m.snapshot.values.get().is_none(),
        "the refused registration built the live snapshot's views"
    );
}

/// Row `set_extra_key_values`: it sums the other tool names' bytes by
/// walking their table.
#[test]
fn setting_extra_key_values_pays_for_its_walk() {
    let mut m = QueryManager::default();
    let value = JsonValue::Bool(true);
    for i in 0..64 {
        m.set_extra_key_values(&format!("t{i}"), [("k", &value)])
            .unwrap();
    }
    take();
    m.set_extra_key_values("t0", [("k", &value)]).unwrap();
    assert_paid(&take(), &["extra keys"]);
    // #284 round-3 review: 32,768 skipped `__proto__` pairs were read with
    // a work limit of zero. Each pair is paid for, skipped or not, and the
    // refusal keeps the previous values.
    let mut tight = QueryManager::with_limits(Limits::DEFAULT.with_work(1_000));
    tight.set_extra_key_values("t", [("k", &value)]).unwrap();
    let before = tight.extra_keys.get("t").map(|extra| extra.bytes);
    let pairs = std::iter::repeat_n(("__proto__", &value), 32_768);
    assert!(matches!(
        tight.set_extra_key_values("t", pairs),
        Err(QueryCommandError::Limit(_))
    ));
    assert_eq!(tight.extra_keys.get("t").map(|extra| extra.bytes), before);
}

/// Row `abandon_unperformed_call`: abandoning retires a call that admits no
/// data, so it decides at any work limit, even one below its walk of the
/// registrations, which goes unpaid as a named retirement exemption.
#[test]
fn abandoning_an_unperformed_call_decides_at_any_work_limit() {
    let mut store = Store::default();
    store.set("$f", Some(Value::Num(0.0))).unwrap();
    let fillers: String = (0..64).map(|i| format!("\nf{i}=Query(\"f\")")).collect();
    let source = format!("$f = 0\nq=Query(\"t\",{{f:$f}},\"q\"){fillers}");
    let mut m = QueryManager::default();
    let calls = evaluate(&mut m, &source, &store);
    let value = JsonValue::String("zero".into());
    m.apply(QueryCommand::Complete {
        id: &call(&calls, "t").id,
        outcome: ToolOutcome::Result(Some(&value)),
    })
    .unwrap();
    let run = m
        .apply(QueryCommand::Invalidate {
            statement_ids: &["q"],
        })
        .unwrap()
        .calls
        .remove(0);
    store.set("$f", Some(Value::Num(1.0))).unwrap();
    evaluate(&mut m, &source, &store);
    m.limits = Limits::DEFAULT.with_work(0);
    take();
    assert!(m.abandon_unperformed_call(&run.id));
    assert!(!run.id.is_pending());
    let walks = take();
    assert_paid(&walks, &["abandon holders"]);
    assert!(walks.iter().all(|w| w.exempt));
}

/// A manager holding a delivered result, so its size memo is not empty.
fn held_result() -> QueryManager {
    let mut m = QueryManager::default().with_cache_limit(usize::MAX);
    let calls = evaluate(&mut m, "held=Query(\"held\")", &Store::default());
    m.apply(QueryCommand::Complete {
        id: &call(&calls, "held").id,
        outcome: ToolOutcome::ResultValue(&Value::Str("h".repeat(4096))),
    })
    .unwrap();
    assert!(m.sizes.len() > 0);
    m
}

/// Row `register_mutations`, rule 2 (#284 round-3 review): a standalone
/// mutation registration refused by tool-name coercion leaves the manager,
/// its size memo included, exactly as it was. The memo is never written by
/// a command that does not commit.
#[test]
fn a_refused_mutation_registration_leaves_the_size_memo() {
    let mut m = held_result();
    let before = (state(&m), m.sizes.clone());
    let program = openui_lang::parse("m=Mutation({toString: null})", &lib(), None);
    let refused = m.register_mutations(&TreeInput::new(&program), &Store::default());
    assert!(
        matches!(refused, Err(QueryCommandError::Evaluation(_))),
        "{refused:?}"
    );
    assert_eq!(state(&m), before.0);
    assert!(
        m.sizes.same(&before.1),
        "the refusal replaced the size memo"
    );
}

/// Row "register", rule 2: a registration the host's read refuses leaves
/// the size memo as it was, though the candidate measured every body.
#[test]
fn a_registration_the_host_refuses_leaves_the_size_memo() {
    let mut m = held_result();
    let before = (state(&m), m.sizes.clone());
    let program = openui_lang::parse("held=Query(\"held\")\nother=Query(\"o\")", &lib(), None);
    let refused = m.evaluate_transaction(&TreeInput::new(&program), &Store::default(), |c| {
        assert!(!c.sizes.same(&before.1), "the candidate measured afresh");
        Err::<(), QueryCommandError>(QueryCommandError::InvalidCall)
    });
    assert!(matches!(refused, Err(QueryCommandError::InvalidCall)));
    assert_eq!(state(&m), before.0);
    assert!(
        m.sizes.same(&before.1),
        "the refusal replaced the size memo"
    );
}

/// Row "stage a delivery", rule 2: a delivery refused for its work leaves
/// the size memo as it was.
#[test]
fn a_refused_delivery_leaves_the_size_memo() {
    let mut m = QueryManager::default().with_cache_limit(usize::MAX);
    let calls = evaluate(
        &mut m,
        "held=Query(\"held\")\nsmall=Query(\"small\")",
        &Store::default(),
    );
    m.apply(QueryCommand::Complete {
        id: &call(&calls, "held").id,
        outcome: ToolOutcome::ResultValue(&Value::Str("h".repeat(4096))),
    })
    .unwrap();
    let small = call(&calls, "small");
    let value = Value::Str("s".into());
    let outcome = ToolOutcome::ResultValue(&value);
    let full = full_work(&m, &small.id, &outcome);
    for work in 0..=2 * full + 4096 {
        let mut copy = m.candidate();
        copy.limits = m.limits.with_work(work);
        let before = copy.sizes.clone();
        small.id.0.consumed.store(false, Ordering::Relaxed);
        if copy
            .apply(QueryCommand::Complete {
                id: &small.id,
                outcome: outcome.clone(),
            })
            .is_err()
        {
            assert!(copy.sizes.same(&before), "refused at {work}");
        }
    }
}

/// Rule 1, capacity (#284 round-2 review): registration removes queries
/// with `retain`, which keeps the table's buckets, and every walk is charged
/// by them. A small registration replacing a large one shrinks the table to
/// what a fresh small registration has, so a later completion spends exactly
/// the same work; while the large one stays, the work follows its capacity.
#[test]
fn a_small_registration_after_a_large_one_walks_and_pays_for_a_small_table() {
    let fillers = |n: usize| -> String { (0..n).map(|i| format!("\nq{i}=Query(\"t\")")).collect() };
    let small = format!("s=Query(\"s\"){}", fillers(1));
    let large = format!("s=Query(\"s\"){}", fillers(2000));
    let completion = |programs: &[&str]| {
        let mut m = QueryManager::default().with_cache_limit(usize::MAX);
        let mut calls = Vec::new();
        for program in programs {
            calls.extend(evaluate(&mut m, program, &Store::default()));
        }
        let capacity = m.queries.capacity();
        m.apply(QueryCommand::Complete {
            id: &call(&calls, "s").id,
            outcome: ToolOutcome::ResultValue(&Value::Str("ok".into())),
        })
        .unwrap();
        (capacity, m.last_delivery_work().unwrap().spent)
    };
    let fresh = completion(&[&small]);
    assert_eq!(completion(&[&large, &small]), fresh);
    let live = completion(&[&large]);
    assert!(live.0 > 2001, "{live:?}");
    // The holder count, cache admission and snapshot admission each walk it.
    assert!(
        live.1 - fresh.1 >= 3 * (live.0 - fresh.0),
        "{live:?} {fresh:?}"
    );
}

/// Row "stage a delivery", the copy (#457 review B2): copying the manager
/// duplicates every string it holds, a mutation's tool name and its string
/// value among them, so a delivery beside a long tool name pays for those
/// bytes before the copy.
#[test]
fn copying_the_manager_pays_for_the_strings_it_duplicates() {
    let spent = |n: usize| {
        let tool = "x".repeat(n);
        let program = openui_lang::parse(
            &format!("s=Query(\"s\")\nm=Mutation(\"{tool}\")"),
            &lib(),
            None,
        );
        let mut m = QueryManager::default();
        let calls = m
            .apply(QueryCommand::Evaluate {
                program: &program,
                store: &Store::default(),
            })
            .unwrap()
            .calls;
        m.register_mutations(&TreeInput::new(&program), &Store::default())
            .unwrap();
        take();
        m.apply(QueryCommand::Complete {
            id: &call(&calls, "s").id,
            outcome: ToolOutcome::ResultValue(&Value::Str("ok".into())),
        })
        .unwrap();
        assert_paid(&take(), &["copy"]);
        m.last_delivery_work().unwrap().spent
    };
    let (short, long) = (spent(10), spent(60_000));
    // The tool name and its string value, at least once.
    assert!(
        long - short >= 2 * (60_000 - 10),
        "a delivery spent {short} beside a 10-byte tool name and {long} beside 60,000"
    );
}

/// The least work limit at which `program` registers on a fresh manager.
fn least_registering(program: &openui_lang::ParseResult) -> usize {
    let registers = |work: usize| {
        let mut m = QueryManager::with_limits(Limits::DEFAULT.with_work(work));
        m.apply(QueryCommand::Evaluate {
            program,
            store: &Store::default(),
        })
        .is_ok()
    };
    let (mut low, mut high) = (0, 4_000_000);
    while low < high {
        let mid = low + (high - low) / 2;
        if registers(mid) {
            high = mid
        } else {
            low = mid + 1
        }
    }
    low
}

/// #457 review F4: at any work limit at which both programs registered,
/// ending the held calls of the first that the second no longer holds as
/// current decides every one of them, so none is left to be sent to the
/// host to perform. The batch charges one walk of the registrations and
/// four units per call; a registration charges more than that for its
/// own statements and tables, and the batch decides more calls the more
/// work there is.
#[test]
fn every_held_call_is_decided_at_a_limit_both_programs_registered_at() {
    for n in [1usize, 10, 100, 1000] {
        let text: Vec<_> = (0..n)
            .map(|i| format!("q{i}=Query(\"t{i}\",{{f:$f}})"))
            .collect();
        let program = openui_lang::parse(&format!("$f = 0\n{}", text.join("\n")), &lib(), None);
        let limit = least_registering(&program);
        let mut store = Store::default();
        store.set("$f", Some(Value::Num(0.0))).unwrap();
        let mut m = QueryManager::with_limits(Limits::DEFAULT.with_work(limit));
        let held = m
            .apply(QueryCommand::Evaluate {
                program: &program,
                store: &store,
            })
            .unwrap()
            .calls;
        assert_eq!(held.len(), n);
        store.set("$f", Some(Value::Num(1.0))).unwrap();
        let moved = m.apply(QueryCommand::Evaluate {
            program: &program,
            store: &store,
        });
        assert!(moved.is_ok(), "n {n}: the second registration at {limit}");
        let mut calls: Vec<ToolCallId> = held.iter().map(|c| c.id.clone()).collect();
        m.abandon_unperformed_calls(&mut calls, |id| id);
        assert!(
            calls.is_empty() && held.iter().all(|c| !c.id.is_pending()),
            "n {n}: {} of {n} held calls left undecided at the work limit {limit}",
            calls.len()
        );
    }
}

/// The ways a completion admits no data.
#[derive(Clone, Copy, Debug)]
enum Retirement {
    Refused,
    MissingResult,
    Disposed,
    Discarded,
}

/// A registered program's manager and the call it owes, prepared at default
/// limits. For `Discarded` the call's registration is gone (a query moved to
/// another key, or the mutation removed), so its payload is discarded.
fn owed_call(n: usize, mutation: bool, kind: Retirement) -> (QueryManager, ToolCall) {
    let discarded = matches!(kind, Retirement::Discarded);
    if mutation {
        let text: Vec<_> = (0..n).map(|i| format!("m{i}=Mutation(\"t{i}\")")).collect();
        let program = openui_lang::parse(&text.join("\n"), &lib(), None);
        let mut m = QueryManager::default();
        m.register_mutations(&TreeInput::new(&program), &Store::default())
            .unwrap();
        let call = m.fire_mutation("m0", None).unwrap().calls.remove(0);
        if discarded {
            let empty = openui_lang::parse("", &lib(), None);
            m.register_mutations(&TreeInput::new(&empty), &Store::default())
                .unwrap();
        }
        return (m, call);
    }
    let text: Vec<_> = (0..n)
        .map(|i| format!("q{i}=Query(\"t{i}\",{{f:$f}})"))
        .collect();
    let program = openui_lang::parse(&format!("$f = 0\n{}", text.join("\n")), &lib(), None);
    let mut store = Store::default();
    store.set("$f", Some(Value::Num(0.0))).unwrap();
    let mut m = QueryManager::default();
    let calls = m
        .apply(QueryCommand::Evaluate {
            program: &program,
            store: &store,
        })
        .unwrap()
        .calls;
    if discarded {
        store.set("$f", Some(Value::Num(1.0))).unwrap();
        m.apply(QueryCommand::Evaluate {
            program: &program,
            store: &store,
        })
        .unwrap();
    }
    let call = calls.into_iter().find(|c| c.tool_name == "t0").unwrap();
    (m, call)
}

/// The least work limit at which the program `owed_call` registers would
/// register on a fresh manager.
fn registration_minimum(n: usize, mutation: bool) -> usize {
    let text: Vec<_> = (0..n)
        .map(|i| {
            if mutation {
                format!("m{i}=Mutation(\"t{i}\")")
            } else {
                format!("q{i}=Query(\"t{i}\",{{f:$f}})")
            }
        })
        .collect();
    let program = openui_lang::parse(&format!("$f = 0\n{}", text.join("\n")), &lib(), None);
    let registers = |work: usize| {
        let mut m = QueryManager::with_limits(Limits::DEFAULT.with_work(work));
        if mutation {
            m.register_mutations(&TreeInput::new(&program), &Store::default())
                .is_ok()
        } else {
            m.apply(QueryCommand::Evaluate {
                program: &program,
                store: &Store::default(),
            })
            .is_ok()
        }
    };
    let (mut low, mut high) = (0, 4_000_000);
    while low < high {
        let mid = low + (high - low) / 2;
        if registers(mid) {
            high = mid
        } else {
            low = mid + 1
        }
    }
    low
}

/// #457 review B1, and the maintainer's ruling: a completion that admits no
/// data settles at every work limit its program registered at, as on main
/// and upstream. Its bookkeeping walks go unpaid (ADR 0013, note of
/// 2026-12-09), each recognised by the walk probes as a named retirement
/// exemption; any other unpaid walk fails. Every work limit from the
/// program's registration minimum up to the work round 2 held back for
/// such a completion, for 1, 10, 100 and 1,000 queries and mutations and
/// each kind: refused, missing result, disposed manager, discarded payload.
#[test]
fn a_refused_completion_settles_at_the_limit_its_program_registered_at() {
    for mutation in [false, true] {
        for n in [1usize, 10, 100, 1000] {
            let minimum = registration_minimum(n, mutation);
            for kind in [
                Retirement::Refused,
                Retirement::MissingResult,
                Retirement::Disposed,
                Retirement::Discarded,
            ] {
                let (base, call) = owed_call(n, mutation, kind);
                // What round 2 held back, and then charged, for it.
                let held = base.bookkeeping_walk() + base.copy_walk() + base.queries.capacity();
                for work in minimum..=held.max(minimum) {
                    let mut m = base.candidate();
                    m.limits = Limits::DEFAULT.with_work(work);
                    call.id.0.consumed.store(false, Ordering::Relaxed);
                    if matches!(kind, Retirement::Disposed) {
                        // Disposing has no work allowance (row N1); only the
                        // completion after it is measured.
                        m.apply(QueryCommand::Dispose).unwrap();
                    }
                    take();
                    let settled = match kind {
                        Retirement::Refused => {
                            m.complete_tool_call_refused(&call.id, ResultLimit::Size(1))
                        }
                        Retirement::MissingResult => {
                            m.complete_tool_call(&call.id, ToolCallOutcome::MissingResult)
                        }
                        Retirement::Disposed => m.complete_tool_call(
                            &call.id,
                            ToolCallOutcome::Result(Value::Str("data".into())),
                        ),
                        Retirement::Discarded => m.complete_tool_call(
                            &call.id,
                            ToolCallOutcome::Result(Value::Str("data".into())),
                        ),
                    };
                    let what = format!(
                        "{} n {n} {kind:?} at {work} (registers from {minimum})",
                        if mutation { "mutations" } else { "queries" }
                    );
                    assert!(settled.is_ok(), "{what}: {settled:?}");
                    assert!(!call.id.is_pending(), "{what}: still pending");
                    assert_all_paid_or_retired(&take());
                }
            }
        }
    }
}
