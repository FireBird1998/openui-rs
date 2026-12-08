//! Running queries again through the manager's invalidate command, and the
//! action runner handing a query's `@Run` to the embedder instead of a host event.
use openui_lang::{JsonValue, Library, ParseResult, parse, parse_json};
use openui_runtime::{
    Limits, QueryCommand, QueryCommandError, QueryManager, Store, ToolCall, ToolCallId,
    ToolCallOutcome, ToolOutcome, TreeInput, Value, evaluate_tree, run_action,
};

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(64 * 1024 * 1024);

fn program(source: &str) -> ParseResult {
    parse(source, &Library::from_json_schema(&JsonValue::Null), None)
}

fn evaluate(manager: &mut QueryManager, program: &ParseResult, store: &Store) -> Vec<ToolCall> {
    manager
        .apply(QueryCommand::Evaluate { program, store })
        .unwrap()
        .calls
}

fn run(manager: &mut QueryManager, ids: &[&str]) -> Vec<ToolCall> {
    manager
        .apply(QueryCommand::Invalidate { statement_ids: ids })
        .unwrap()
        .calls
}

fn finish(manager: &mut QueryManager, call: &ToolCall, value: &str) -> Vec<ToolCall> {
    let value = JsonValue::String(value.into());
    manager
        .apply(QueryCommand::Complete {
            id: &call.id,
            outcome: ToolOutcome::Result(Some(&value)),
        })
        .unwrap()
        .calls
}

#[test]
fn many_runs_during_one_call_start_exactly_one_more_call() {
    let store = Store::default();
    let source = program("q = Query(\"search\", {}, \"loading\")");
    let mut manager = QueryManager::default();
    let first = evaluate(&mut manager, &source, &store).remove(0);
    for _ in 0..10_000 {
        assert!(run(&mut manager, &["q", "q"]).is_empty());
        assert!(run(&mut manager, &[]).is_empty());
        assert_eq!(manager.cache_entry_count(), 1);
    }
    let again = finish(&mut manager, &first, "first");
    assert_eq!(
        again.len(),
        1,
        "one remembered run, however many were asked for"
    );
    assert!(again[0].id.is_pending() && !first.id.is_pending());
    assert!(finish(&mut manager, &again[0], "second").is_empty());
    assert!(manager.snapshot_json().contains(r#""q":"second""#));
}

#[test]
fn a_refused_completion_keeps_the_call_and_a_refused_result_still_starts_the_remembered_run() {
    let store = Store::default();
    let source = program("q = Query(\"search\", {}, \"loading\")");
    let limits = Limits::DEFAULT.with_depth(8).with_result_size(4096);
    let mut manager = QueryManager::with_limits(limits);
    let first = evaluate(&mut manager, &source, &store).remove(0);
    run(&mut manager, &["q"]);
    let snapshot = manager.snapshot_json().to_owned();
    // Failure text past the limits is the embedder's to shorten: refused,
    // nothing changes and the call stays completable.
    let long = "x".repeat(5000);
    assert!(matches!(
        manager.complete_tool_call(&first.id, ToolCallOutcome::CallFailed(long)),
        Err(QueryCommandError::Limit(error)) if error.flags.size_limited
    ));
    assert_eq!(manager.snapshot_json(), snapshot);
    assert!(first.id.is_pending());
    // A result past the depth limit is the tool's: delivered as the query's
    // tool-error, which ends the call and starts the remembered run (#90).
    let deep = parse_json(&format!("{}1{}", "[".repeat(20), "]".repeat(20))).unwrap();
    let again = manager
        .apply(QueryCommand::Complete {
            id: &first.id,
            outcome: ToolOutcome::Result(Some(&deep)),
        })
        .unwrap()
        .calls;
    assert_eq!(again.len(), 1);
    assert!(!first.id.is_pending());
    assert!(
        manager
            .snapshot_json()
            .contains("tool result nests deeper than the depth limit of 8 levels")
    );
    finish(&mut manager, &again[0], "fits");
    assert!(manager.snapshot_json().contains(r#""__openui_errors":[]"#));
}

#[test]
fn a_remembered_run_calls_with_the_arguments_of_the_query_that_asked() {
    // Both argument records have the cache key of {"v":"__undefined__"}, so
    // the queries share one entry and its call, but they call differently.
    let store = Store::default();
    let source = program(
        "a = Query(\"t\", {v: [0][2]}, \"a\")\nb = Query(\"t\", {v: \"__undefined__\"}, \"b\")",
    );
    let mut manager = QueryManager::default();
    let calls = evaluate(&mut manager, &source, &store);
    assert_eq!(calls.len(), 1);
    assert_eq!(calls[0].arguments_json().as_deref(), Some("{}"));
    run(&mut manager, &["b"]);
    let again = finish(&mut manager, &calls[0], "shared");
    assert_eq!(
        again[0].arguments_json().as_deref(),
        Some(r#"{"v":"__undefined__"}"#)
    );
    // Asked through a, the remembered run uses a's arguments.
    run(&mut manager, &["a"]);
    let third = finish(&mut manager, &again[0], "again");
    assert_eq!(third[0].arguments_json().as_deref(), Some("{}"));
}

#[test]
fn a_remembered_run_is_forgotten_when_no_query_is_left_on_its_key() {
    let mut store = Store::default();
    let source = program("$f = 0\nq = Query(\"t\", {f: $f}, \"q\")");
    store.set("$f", Some(Value::Num(0.0))).unwrap();
    let mut manager = QueryManager::default();
    let first = evaluate(&mut manager, &source, &store).remove(0);
    run(&mut manager, &["q"]);
    store.set("$f", Some(Value::Num(1.0))).unwrap();
    let second = evaluate(&mut manager, &source, &store).remove(0);
    // Delivered to no current query: the call ends and the run is forgotten.
    assert!(finish(&mut manager, &first, "stale").is_empty());
    // The first key is still held as the previous one. Returning to it
    // starts a call there, and its end starts no remembered run.
    store.set("$f", Some(Value::Num(0.0))).unwrap();
    let back = evaluate(&mut manager, &source, &store).remove(0);
    assert!(finish(&mut manager, &back, "back").is_empty());
    assert!(finish(&mut manager, &second, "late").is_empty());
}

fn audit(manager: &QueryManager, calls: &[&ToolCall]) {
    manager
        .audit_cache(calls.iter().map(|c| &c.id), true)
        .unwrap();
}

#[test]
fn a_remembered_run_is_forgotten_on_return_to_a_cached_key() {
    let source = program("$f=0\nq=Query(\"t\",{f:$f})");
    let mut store = Store::default();
    store.set("$f", Some(Value::Num(0.0))).unwrap();
    let mut manager = QueryManager::default();
    let [first] = evaluate(&mut manager, &source, &store).try_into().unwrap();
    audit(&manager, &[&first]);
    assert!(finish(&mut manager, &first, "cached").is_empty());
    audit(&manager, &[]);

    let [refresh] = run(&mut manager, &["q"]).try_into().unwrap();
    audit(&manager, &[&refresh]);
    assert!(run(&mut manager, &["q"]).is_empty());
    audit(&manager, &[&refresh]);
    store.set("$f", Some(Value::Num(1.0))).unwrap();
    audit(&manager, &[&refresh]);
    let [moved] = evaluate(&mut manager, &source, &store).try_into().unwrap();
    audit(&manager, &[&refresh, &moved]);
    assert!(refresh.id.is_pending());
    assert_eq!(moved.arguments_json().as_deref(), Some(r#"{"f":1}"#));

    assert!(finish(&mut manager, &refresh, "late").is_empty());
    audit(&manager, &[&moved]);
    store.set("$f", Some(Value::Num(0.0))).unwrap();
    audit(&manager, &[&moved]);
    assert!(
        evaluate(&mut manager, &source, &store).is_empty(),
        "returning to the cached key started a call"
    );
    audit(&manager, &[&moved]);
    let snapshot = parse_json(manager.snapshot_json()).unwrap();
    assert_eq!(snapshot["q"], "cached");
    assert_eq!(snapshot["__openui_loading"], parse_json("[]").unwrap());
}

#[test]
fn a_suspended_reader_does_not_keep_a_remembered_run_on_its_cached_key() {
    let cached = r#"q=Query("t",{f:0})"#;
    let readers = |q| {
        program(&format!(
            "{q}\na=Query(\"source\",{{}})\nr=Query(\"t\",{{f:a+a}})"
        ))
    };
    let store = Store::default();
    let mut manager = QueryManager::with_limits(Limits::DEFAULT.with_result_size(1024));
    let calls = evaluate(&mut manager, &readers(cached), &store);
    let first = call_for(&calls, "t", r#"{"f":0}"#);
    let input = call_for(&calls, "source", "{}");
    audit(&manager, &[first, input]);
    assert!(finish_number(&mut manager, input, 0.0).is_empty());
    audit(&manager, &[first]);
    assert!(finish(&mut manager, first, "cached").is_empty());
    audit(&manager, &[]);
    assert_eq!(parse_json(manager.snapshot_json()).unwrap()["r"], "cached");

    // Ask twice for r's shared key, then move q away. Its previous key
    // keeps the receipt live even after r's argument exceeds the limit.
    let runs = run(&mut manager, &["r", "r", "a"]);
    let refresh = call_for(&runs, "t", r#"{"f":0}"#);
    let input = call_for(&runs, "source", "{}");
    audit(&manager, &[refresh, input]);
    let [moved] = evaluate(&mut manager, &readers(r#"q=Query("t",{f:1})"#), &store)
        .try_into()
        .unwrap();
    audit(&manager, &[refresh, input, &moved]);
    assert!(finish(&mut manager, input, &"x".repeat(700)).is_empty());
    audit(&manager, &[refresh, &moved]);
    let snapshot = parse_json(manager.snapshot_json()).unwrap();
    assert_eq!(snapshot["__openui_errors"][0]["statementId"], "r");
    assert_eq!(snapshot["__openui_errors"][0]["code"], "reader-limit");
    assert!(refresh.id.is_pending());

    assert!(finish(&mut manager, refresh, "late").is_empty());
    audit(&manager, &[&moved]);
    // Register q alone so the oversized reader argument is no longer evaluated.
    let back = program(cached);
    assert!(
        evaluate(&mut manager, &back, &store).is_empty(),
        "the suspended reader kept a run on the cached key"
    );
    audit(&manager, &[&moved]);
    let snapshot = parse_json(manager.snapshot_json()).unwrap();
    assert_eq!(snapshot["q"], "cached");
    assert_eq!(snapshot["__openui_loading"], parse_json("[]").unwrap());
}

fn plan(source: &str) -> (ParseResult, Library, Store, Value) {
    let schema = parse_json(r#"{"$defs":{"Box":{"properties":{"a":{}}}}}"#).unwrap();
    let library = Library::from_json_schema(&schema);
    let program = parse(source, &library, None);
    let mut store = Store::new();
    let _ = store.initialize(
        program
            .state_declarations
            .iter()
            .map(|(k, v)| (k.as_str(), Some(v))),
        [],
    );
    let tree = evaluate_tree(TreeInput::new(&program).with_library(&library), &store);
    let Some(Value::Element(root)) = &tree.root else {
        panic!("no root element")
    };
    let action = root.props.get("a").unwrap().clone();
    (program, library, store, action)
}

#[test]
fn with_query_runs_a_query_run_is_handed_over_in_step_order_instead_of_an_event() {
    let (program, library, mut store, action) = plan(
        "$n = 1\nq = Query(\"search\", {n: $n})\nm = Mutation(\"save\", {n: $n})\nroot = Box(Action([@Run(q), @Set($n, 2), @Run(q), @ToAssistant(\"done\"), @Run(m)]))",
    );
    let input = || TreeInput::new(&program).with_library(&library);
    let handed = run_action(
        input().with_query_runs(),
        &mut store,
        Some(&action),
        "",
        None,
    );
    assert!(handed.failure.is_none());
    assert_eq!(handed.query_runs, ["q", "q"]);
    let kinds = handed
        .events
        .iter()
        .map(|event| event.to_json().unwrap())
        .collect::<Vec<_>>();
    assert_eq!(
        kinds.len(),
        2,
        "the message and the mutation still emit: {kinds:?}"
    );
    assert!(kinds[1].contains(r#""refType":"mutation""#));
    assert!(handed.is_suspended());
    let (program, library, mut store, action) =
        plan("q = Query(\"search\")\nroot = Box(Action([@Run(q), @Run(q)]))");
    let plain = run_action(
        TreeInput::new(&program).with_library(&library),
        &mut store,
        Some(&action),
        "",
        None,
    );
    assert!(plain.query_runs.is_empty());
    assert_eq!(plain.events.len(), 2);
}

fn call_for<'a>(calls: &'a [ToolCall], tool: &str, args: &str) -> &'a ToolCall {
    calls
        .iter()
        .find(|c| c.tool_name == tool && c.arguments_json().as_deref() == Some(args))
        .unwrap_or_else(|| panic!("no call {tool}|{args}"))
}

fn finish_number(manager: &mut QueryManager, call: &ToolCall, value: f64) -> Vec<ToolCall> {
    let value = JsonValue::from(value);
    manager
        .apply(QueryCommand::Complete {
            id: &call.id,
            outcome: ToolOutcome::Result(Some(&value)),
        })
        .unwrap()
        .calls
}

#[test]
fn a_remembered_run_marks_its_key_stale_when_the_delivery_moves_its_only_holder() {
    // #113, decided in #119: the delivery's own cascade moves `a`, the only
    // holder, to another key. The run asked for while the call was in flight
    // is not forgotten: the entry is stale, so returning to it refetches.
    let store = Store::default();
    let mut manager = QueryManager::default();
    let first = program("a=Query(\"u\",{})\nf=Query(\"t\",{k0:a})\ng=Query(\"t\",{k0:3})");
    let calls = evaluate(&mut manager, &first, &store);
    let f = finish_number(&mut manager, call_for(&calls, "u", "{}"), 1.0);
    finish_number(&mut manager, call_for(&f, "t", r#"{"k0":1}"#), 2.0);
    finish_number(&mut manager, call_for(&calls, "t", r#"{"k0":3}"#), 7.0);
    let cycle = program("a=Query(\"v\",{k0:f})\nf=Query(\"t\",{k0:a})\ng=Query(\"t\",{k0:3})");
    let v2 = evaluate(&mut manager, &cycle, &store);
    let v2 = call_for(&v2, "v", r#"{"k0":2}"#);
    let runs = run(&mut manager, &[]);
    let moved = finish_number(&mut manager, v2, 3.0);
    call_for(&moved, "v", r#"{"k0":7}"#);
    assert!(
        moved
            .iter()
            .all(|c| c.arguments_json().as_deref() != Some(r#"{"k0":2}"#)),
        "the key has no current holder, so its run is not started now"
    );
    manager
        .audit_cache(runs.iter().chain(&moved).map(|c| &c.id), true)
        .unwrap();
    let back = program("a=Query(\"v\",{k0:2})\nf=Query(\"t\",{k0:a})\ng=Query(\"t\",{k0:3})");
    let refetch = evaluate(&mut manager, &back, &store);
    let again = call_for(&refetch, "v", r#"{"k0":2}"#);
    let snapshot: JsonValue = parse_json(manager.snapshot_json()).unwrap();
    assert_eq!(
        snapshot["a"],
        parse_json("3").unwrap(),
        "the earlier data stays on screen"
    );
    assert_eq!(snapshot["__openui_loading"][0], "a");
    assert_eq!(snapshot["__openui_refetching"][0], "a");
    manager
        .audit_cache(
            runs.iter().chain(&moved).chain(&refetch).map(|c| &c.id),
            true,
        )
        .unwrap();
    // The refetch settles the key like any call, and the entry is fresh again.
    finish_number(&mut manager, again, 4.0);
    assert!(evaluate(&mut manager, &back, &store).is_empty());
}

#[test]
fn an_unperformed_call_for_a_previous_key_is_abandoned_without_delivery() {
    // #119: a call the embedder never performed, whose key only a previous
    // slot holds, ends as rule 3 ends it on delivery, with no receipt left.
    let mut store = Store::default();
    store.set("$f", Some(Value::Num(0.0))).unwrap();
    let source = program("$f = 0\nq = Query(\"t\", {f: $f}, \"q\")");
    let mut manager = QueryManager::default();
    let first = evaluate(&mut manager, &source, &store).remove(0);
    finish(&mut manager, &first, "zero");
    let again = run(&mut manager, &["q"]).remove(0);
    // A current key's call is not abandoned.
    assert!(!manager.abandon_unperformed_call(&again.id));
    store.set("$f", Some(Value::Num(1.0))).unwrap();
    let moved = evaluate(&mut manager, &source, &store).remove(0);
    let before = manager.snapshot_json().to_owned();
    assert!(manager.abandon_unperformed_call(&again.id));
    assert!(!again.id.is_pending());
    assert_eq!(
        manager.snapshot_json(),
        before,
        "nothing delivered or shown"
    );
    assert!(manager.snapshot_json().contains(r#""q":"zero""#));
    manager.audit_cache([&moved.id].into_iter(), true).unwrap();
    assert!(matches!(
        manager.apply(QueryCommand::Complete {
            id: &again.id,
            outcome: ToolOutcome::Result(None),
        }),
        Err(QueryCommandError::InvalidCall)
    ));
    assert!(!manager.abandon_unperformed_call(&again.id));
    finish(&mut manager, &moved, "one");
    assert!(manager.snapshot_json().contains(r#""q":"one""#));
}

#[test]
fn abandoning_calls_together_decides_each_as_abandoning_it_alone() {
    // #125 item 18. Two queries' runs left on keys only previous slots hold,
    // the calls that moved them, a call another manager started and one run
    // listed twice: the batch keeps exactly the calls the one-call form
    // keeps, in order, and leaves the same manager behind.
    // The other manager is returned to keep its call live.
    fn setup() -> (QueryManager, QueryManager, Vec<(&'static str, ToolCallId)>) {
        let mut store = Store::default();
        store.set("$f", Some(Value::Num(0.0))).unwrap();
        let source =
            program("$f = 0\nq = Query(\"t\", {f: $f}, \"q\")\np = Query(\"u\", {f: $f}, \"p\")");
        let mut manager = QueryManager::default();
        for call in evaluate(&mut manager, &source, &store) {
            finish(&mut manager, &call, "zero");
        }
        let again = run(&mut manager, &["q", "p"]);
        store.set("$f", Some(Value::Num(1.0))).unwrap();
        let moved = evaluate(&mut manager, &source, &store);
        let mut other = QueryManager::default();
        let foreign = evaluate(&mut other, &source, &store).remove(0);
        let calls = vec![
            ("q run", again[0].id.clone()),
            ("q moved", moved[0].id.clone()),
            ("foreign", foreign.id),
            ("p run", again[1].id.clone()),
            ("q run again", again[0].id.clone()),
            ("p moved", moved[1].id.clone()),
        ];
        (manager, other, calls)
    }
    let seen = |calls: &[(&'static str, ToolCallId)]| -> Vec<(&'static str, bool)> {
        calls
            .iter()
            .map(|(name, id)| (*name, id.is_pending()))
            .collect()
    };
    let (mut alone, _other, mut kept_alone) = setup();
    kept_alone.retain(|(_, id)| !alone.abandon_unperformed_call(id));
    let (mut together, _another, mut kept_together) = setup();
    together.abandon_unperformed_calls(&mut kept_together, |(_, id)| id);
    assert_eq!(seen(&kept_together), seen(&kept_alone));
    // The two runs end. The moved calls are current and the foreign call is
    // not this manager's; a run already ended is kept, as alone.
    assert_eq!(
        seen(&kept_together),
        [
            ("q moved", true),
            ("foreign", true),
            ("q run again", false),
            ("p moved", true)
        ]
    );
    assert_eq!(together.snapshot_json(), alone.snapshot_json());
    assert_eq!(together.cache_entry_count(), alone.cache_entry_count());
    for (manager, kept) in [(&together, &kept_together), (&alone, &kept_alone)] {
        manager
            .audit_cache([&kept[0].1, &kept[3].1].into_iter(), true)
            .unwrap();
    }
    // No calls: nothing changes.
    let snapshot = together.snapshot_json().to_owned();
    let mut none: Vec<ToolCallId> = Vec::new();
    together.abandon_unperformed_calls(&mut none, |id| id);
    assert_eq!(together.snapshot_json(), snapshot);
}
