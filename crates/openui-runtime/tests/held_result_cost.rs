//! A tool-call completion costs in proportion to what changed, not to all
//! the result data the manager holds (#284, from the audit of #113).
//!
//! Each case holds one unrelated result (1 KB, 100 KB or 8 MiB) at query
//! `held`, then completes a small call for query `small`. The completion's
//! ordinary work (the delivery's `last_delivery_work` record) and the bytes
//! it allocates on this thread are counted, not timed. Before #284 both grew
//! with the held result: snapshot admission walked every held body, twice,
//! and publication serialized the whole snapshot again.
use openui_lang::{JsonValue, Library, Limits, parse};
use openui_runtime::{
    QueryCommand, QueryCommandError, QueryManager, Store, ToolCall, ToolOutcome, TreeInput, Value,
};

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(1024 * 1024 * 1024);

const KB: usize = 1024;
const MIB: usize = 1024 * 1024;

struct Cost {
    /// Ordinary work units the small completion spent.
    work: usize,
    /// Of which publication (comparing and preparing the snapshot).
    publication: usize,
    /// Bytes allocated on this thread by the small completion.
    allocated: usize,
    /// Bytes of results prepared as references for re-evaluated readers.
    prepared: usize,
    /// Bytes allocated by the draw's first read of the published JSON after
    /// the completion. It is not counted work: no command pays for it.
    read_allocated: usize,
}

fn call_for(calls: &mut Vec<ToolCall>, tool: &str) -> ToolCall {
    let at = calls
        .iter()
        .position(|c| c.tool_name == tool)
        .unwrap_or_else(|| panic!("no call for {tool}"));
    calls.remove(at)
}

/// Hold a `held`-byte string result at query `held`, then complete `small`.
/// The limits leave room for the held body plus the small result, so the
/// largest case holds a full 8 MiB beside it.
fn small_completion_with(held: usize, extra_held: usize) -> Cost {
    small_completion_in(held, extra_held, "")
}

/// As above, with `reader` appended to the program.
fn small_completion_in(held: usize, extra_held: usize, reader: &str) -> Cost {
    small_completion_of(held, extra_held, extra_held, reader)
}

/// As above, with `extra` more queries registered, of which only the first
/// `extra_held` are completed: the rest stay loading and hold nothing.
fn small_completion_of(held: usize, extra: usize, extra_held: usize, reader: &str) -> Cost {
    let mut text = String::from("held=Query(\"held\")\nsmall=Query(\"small\")");
    text.push_str(reader);
    for i in 0..extra {
        text.push_str(&format!("\nh{i}=Query(\"h{i}\")"));
    }
    let program = parse(&text, &Library::from_json_schema(&JsonValue::Null), None);
    let limits = Limits::DEFAULT.with_result_size(held * (extra_held + 1) + MIB);
    let mut m = QueryManager::with_limits(limits).with_cache_limit(usize::MAX);
    let mut calls = m
        .apply(QueryCommand::Evaluate {
            program: &program,
            store: &Store::default(),
        })
        .unwrap()
        .calls;
    let body = Value::Str("x".repeat(held));
    let mut holders = vec!["held".to_owned()];
    holders.extend((0..extra_held).map(|i| format!("h{i}")));
    for tool in &holders {
        let call = call_for(&mut calls, tool);
        m.apply(QueryCommand::Complete {
            id: &call.id,
            outcome: ToolOutcome::ResultValue(&body),
        })
        .unwrap();
        assert!(matches!(m.snapshot().get(tool), Some(Value::Str(s)) if s.len() == held));
    }
    // A host reads the published snapshot between commands, as a draw does.
    assert!(m.snapshot_json().len() > held);
    let small = call_for(&mut calls, "small");
    let value = Value::Str("ok".into());
    let before = test_alloc::allocated_bytes();
    let update = m
        .apply(QueryCommand::Complete {
            id: &small.id,
            outcome: ToolOutcome::ResultValue(&value),
        })
        .unwrap();
    let allocated = test_alloc::allocated_bytes() - before;
    assert!(update.changed);
    assert!(!small.id.is_pending());
    assert_eq!(update.calls.len(), usize::from(!reader.is_empty()));
    // The draw reads the JSON next. Before #284 the delivery had built it,
    // counted; now this read builds it, uncounted, from every held body.
    let before = test_alloc::allocated_bytes();
    let json_len = m.snapshot_json().len();
    let read_allocated = test_alloc::allocated_bytes() - before;
    assert!(json_len > 0);
    assert_eq!(m.snapshot().get("small"), Some(&value));
    // The published view is still exact after the cheaper publication.
    let json = m.snapshot_json();
    assert!(json.contains(r#""small":"ok""#));
    assert!(json.len() > held * (extra_held + 1));
    let work = m.last_delivery_work().unwrap();
    Cost {
        work: work.spent,
        publication: work.publication,
        allocated,
        prepared: work.prepared_bytes,
        read_allocated,
    }
}

fn small_completion(held: usize) -> Cost {
    small_completion_with(held, 0)
}

/// The measurement asked for by #284. Counts only; no time is taken.
#[test]
fn a_small_completion_beside_1_kb_100_kb_and_8_mib_held() {
    for held in [KB, 100 * KB, 8 * MIB] {
        let cost = small_completion(held);
        println!(
            "held {held} bytes: work {} (publication {}), allocated {} bytes; \
             the draw's first JSON read then allocates {} bytes, uncounted",
            cost.work, cost.publication, cost.allocated, cost.read_allocated
        );
    }
}

/// The acceptance criterion: the completion's counted work and allocation do
/// not grow with an unrelated held result.
#[test]
fn a_small_completions_work_does_not_grow_with_an_unrelated_held_result() {
    let base = small_completion(KB);
    for held in [100 * KB, 8 * MIB] {
        let cost = small_completion(held);
        assert_eq!(
            (cost.work, cost.publication),
            (base.work, base.publication),
            "work beside {held} held bytes"
        );
        // Allocation may differ by container growth, never by the held body.
        assert!(
            cost.allocated < base.allocated + 4 * KB,
            "allocated {} beside {held} held bytes, {} beside 1 KB",
            cost.allocated,
            base.allocated
        );
    }
}

/// Many held results cost the same few counted units each, whatever their
/// size: admission still visits every projected body, and that visit is
/// charged to the delivery's work allowance (#284 review), but it never
/// walks the bytes. The same 35 queries are registered in each run, so the
/// walks of the registrations, charged by the table's capacity, are the same.
#[test]
fn a_small_completions_work_grows_by_the_same_few_units_per_held_result() {
    let one = small_completion_of(KB, 32, 0, "");
    // One unit for visiting the held result's projected body, and one fewer
    // for comparing the loading list, which no longer lists the query (#457).
    let per = small_completion_of(KB, 32, 1, "").work - one.work;
    assert_eq!(per, 0, "units per held result");
    for held in [KB, 100 * KB] {
        let many = small_completion_of(held, 32, 32, "");
        assert_eq!(many.work, one.work + 32 * per, "33 held results of {held}");
        assert!(
            many.allocated < one.allocated + 64 * KB,
            "allocated {} with 33 held results of {held}, {} with one",
            many.allocated,
            one.allocated
        );
    }
}

/// How a registration transaction failed: the host's read refused the
/// candidate, or the manager failed before the read could run.
enum Refusal {
    Host,
    Command(QueryCommandError),
}

impl From<QueryCommandError> for Refusal {
    fn from(error: QueryCommandError) -> Self {
        Refusal::Command(error)
    }
}

/// Register `program` and have the host's read refuse the candidate. The
/// read must run and its refusal must be the transaction's error: an earlier
/// manager error is not a host refusal (#284 round-2 review).
fn refuse_registration(m: &mut QueryManager, program: &openui_lang::ParseResult) {
    let mut ran = false;
    let refused = m.evaluate_transaction(&TreeInput::new(program), &Store::default(), |_| {
        ran = true;
        Err::<(), Refusal>(Refusal::Host)
    });
    match refused {
        Err(Refusal::Host) => assert!(ran),
        Err(Refusal::Command(error)) => {
            panic!("the manager failed before the host's read (ran: {ran}): {error:?}")
        }
        Ok(_) => panic!("the host's refusal was not returned (ran: {ran})"),
    }
}

/// A refused registration leaves the manager exactly as it was (#284
/// review): the remembered sizes belong to the candidate until it commits,
/// so a later completion spends the same work and settles the same way.
#[test]
fn a_refused_registration_leaves_a_later_completion_unchanged() {
    let library = Library::from_json_schema(&JsonValue::Null);
    let program = parse(
        "held=Query(\"held\")\nsmall=Query(\"small\")",
        &library,
        None,
    );
    let other = parse("other=Query(\"other\")", &library, None);
    let held = Value::Str("h".repeat(4 * KB));
    let small = Value::Str("s".repeat(4 * KB));
    // The small completion's work, whether it settled with its result.
    let run = |limits: Limits, refuse: bool| -> (usize, bool) {
        let mut m = QueryManager::with_limits(limits).with_cache_limit(usize::MAX);
        let mut calls = m
            .apply(QueryCommand::Evaluate {
                program: &program,
                store: &Store::default(),
            })
            .unwrap()
            .calls;
        let call = call_for(&mut calls, "held");
        m.apply(QueryCommand::Complete {
            id: &call.id,
            outcome: ToolOutcome::ResultValue(&held),
        })
        .unwrap();
        if refuse {
            refuse_registration(&mut m, &other);
            assert_eq!(m.snapshot().get("held"), Some(&held));
        }
        let call = call_for(&mut calls, "small");
        m.apply(QueryCommand::Complete {
            id: &call.id,
            outcome: ToolOutcome::ResultValue(&small),
        })
        .unwrap();
        assert!(!call.id.is_pending());
        let settled = m.snapshot().get("small") == Some(&small) && m.failed_query_ids().is_empty();
        (m.last_delivery_work().unwrap().spent, settled)
    };
    let (spent, settled) = run(Limits::DEFAULT, false);
    assert!(settled);
    assert_eq!(run(Limits::DEFAULT, true), (spent, true));
    // A work limit with less room than measuring the held body again.
    let tight = Limits::DEFAULT.with_work(spent + KB);
    assert_eq!(run(tight, false), (spent, true));
    assert_eq!(run(tight, true), (spent, true));
}

/// Nothing a refused registration does reaches live state before the host
/// answers, including the lazily built views of the published snapshot: the
/// first read after the refusal builds exactly what it builds without one
/// (#284 round-2 review measured 17,528 bytes against zero).
#[test]
fn a_refused_registration_leaves_the_live_snapshot_views_unbuilt() {
    let library = Library::from_json_schema(&JsonValue::Null);
    let program = parse(
        "held=Query(\"held\")\nsmall=Query(\"small\")",
        &library,
        None,
    );
    let other = parse("other=Query(\"other\")", &library, None);
    let held = Value::Str("h".repeat(16 * KB));
    // The bytes the first JSON read and the first value read allocate, and
    // the JSON they show.
    let run = |refuse: bool| -> (usize, usize, String) {
        let mut m = QueryManager::default().with_cache_limit(usize::MAX);
        let mut calls = m
            .apply(QueryCommand::Evaluate {
                program: &program,
                store: &Store::default(),
            })
            .unwrap()
            .calls;
        let call = call_for(&mut calls, "held");
        m.apply(QueryCommand::Complete {
            id: &call.id,
            outcome: ToolOutcome::ResultValue(&held),
        })
        .unwrap();
        if refuse {
            refuse_registration(&mut m, &other);
        }
        let before = test_alloc::allocated_bytes();
        let json = m.snapshot_json().to_owned();
        let json_read = test_alloc::allocated_bytes() - before - json.len();
        let before = test_alloc::allocated_bytes();
        assert_eq!(m.snapshot().get("held"), Some(&held));
        let values_read = test_alloc::allocated_bytes() - before;
        (json_read, values_read, json)
    };
    let (json_read, values_read, json) = run(false);
    // The views are built on the first read after a delivery, not before.
    assert!(json_read > 16 * KB, "{json_read}");
    let refused = run(true);
    assert_eq!((refused.0, refused.1), (json_read, values_read));
    assert!(refused.2 == json, "the refusal changed the published JSON");
}

/// A query that reads the completed one is evaluated again. Snapshot
/// admission and publication still do not walk the unrelated held body. The
/// only part that grows is preparing every result as a reference for the
/// reader (ADR 0010's reference receipts), which #284 leaves open.
#[test]
fn with_a_reader_only_reference_preparation_grows_with_the_held_result() {
    let reader = "\nr=Query(\"r\",{v:small})";
    let base = small_completion_in(KB, 0, reader);
    for held in [100 * KB, 8 * MIB] {
        let cost = small_completion_in(held, 0, reader);
        println!(
            "reader, held {held} bytes: work {} (publication {}), prepared {} bytes, allocated {} bytes",
            cost.work, cost.publication, cost.prepared, cost.allocated
        );
        assert_eq!(cost.publication, base.publication);
        assert!(cost.prepared >= held);
        assert_eq!(
            cost.work - cost.prepared,
            base.work - base.prepared,
            "work besides preparation, beside {held} held bytes"
        );
    }
}

/// Remembered sizes are exact and belong to one body: a refetch that
/// replaces a held body is measured again, and the snapshot's room is
/// still decided to the byte.
#[test]
fn a_replaced_body_is_measured_again_to_the_byte() {
    let program = parse(
        "a=Query(\"a\")\nb=Query(\"b\")",
        &Library::from_json_schema(&JsonValue::Null),
        None,
    );
    // Each string projects its length plus two quotes: 402 + 402 of 1,000.
    for (refetch, fits) in [(596, true), (597, false)] {
        let limits = Limits::DEFAULT.with_result_size(1000);
        let mut m = QueryManager::with_limits(limits).with_cache_limit(usize::MAX);
        let mut calls = m
            .apply(QueryCommand::Evaluate {
                program: &program,
                store: &Store::default(),
            })
            .unwrap()
            .calls;
        for tool in ["a", "b"] {
            let call = call_for(&mut calls, tool);
            let body = Value::Str(tool.repeat(400));
            m.apply(QueryCommand::Complete {
                id: &call.id,
                outcome: ToolOutcome::ResultValue(&body),
            })
            .unwrap();
            assert_eq!(m.snapshot().get(tool), Some(&body));
        }
        let mut calls = m
            .apply(QueryCommand::Invalidate {
                statement_ids: &["a"],
            })
            .unwrap()
            .calls;
        let call = call_for(&mut calls, "a");
        let body = Value::Str("c".repeat(refetch));
        m.apply(QueryCommand::Complete {
            id: &call.id,
            outcome: ToolOutcome::ResultValue(&body),
        })
        .unwrap();
        assert!(!call.id.is_pending());
        assert_eq!(m.snapshot().get("a") == Some(&body), fits, "{refetch}");
        assert_eq!(m.failed_query_ids().is_empty(), fits, "{refetch}");
        assert_eq!(m.snapshot().get("b"), Some(&Value::Str("b".repeat(400))));
    }
}
