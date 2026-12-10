//! Public query commands replay the reference manager's scripted observations.
use std::collections::{BTreeMap, HashSet};

use openui_lang::{JsonValue, Library, ParseResult, parse, parse_json};
use openui_runtime::{
    QueryCommand, QueryManager, Store, ToolCallId, ToolOutcome, Value, value_to_json,
};

#[path = "../../openui-lang/tests/support/component_ids.rs"]
mod component_ids;

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(64 * 1024 * 1024);

fn program(source: &JsonValue, library: &Library, store: &mut Store) -> ParseResult {
    let program = parse(source.as_str().unwrap(), library, None);
    let initialized = store.initialize(
        program
            .state_declarations
            .iter()
            .map(|(name, value)| (name.as_str(), Some(value))),
        [],
    );
    assert!(initialized.refused.is_empty());
    program
}

fn outcome(value: &JsonValue) -> ToolOutcome<'_> {
    static NEGATIVE_ZERO: Value = Value::Num(-0.0);
    static HOST_NAN: Value = Value::Num(f64::NAN);
    match value["kind"].as_str().unwrap() {
        "result" if value["hostNumber"] == "-0" => ToolOutcome::ResultValue(&NEGATIVE_ZERO),
        "result" if value["hostNumber"] == "NaN" => ToolOutcome::ResultValue(&HOST_NAN),
        "result" => ToolOutcome::Result(value.get("value")),
        "tool-not-found" => ToolOutcome::ToolNotFound(
            value["availableTools"]
                .as_array()
                .unwrap()
                .iter()
                .map(|name| name.as_str().unwrap())
                .collect(),
        ),
        "mcp-error" => ToolOutcome::McpError(value["message"].as_str().unwrap()),
        "tool-error" => ToolOutcome::CallFailed(value["message"].as_str().unwrap()),
        kind => panic!("Unknown outcome {kind}"),
    }
}

fn replay(scenario: &JsonValue, mut observe: impl FnMut(usize, String, usize)) {
    let name = scenario["name"].as_str().unwrap();
    let empty_library = parse_json("{\"$defs\":{}}").unwrap();
    let library = Library::from_json_schema(scenario.get("library").unwrap_or(&empty_library));
    let mut store = Store::new();
    let mut current = program(&scenario["program"], &library, &mut store);
    let mut manager = QueryManager::default();
    let foreign = QueryManager::default();
    let mut calls: Vec<ToolCallId> = Vec::new();
    let mut dispatches = Vec::new();
    let mut outstanding = BTreeMap::new();
    let steps = scenario["steps"].as_array().unwrap();
    let mut registered = HashSet::new();
    for (index, step) in steps.iter().enumerate() {
        let before = registered.clone();
        let snapshot_before = manager.snapshot_json().to_owned();
        let bytes_before = manager.cache_bytes();
        let entries_before = manager.cache_entry_count();
        let pending_before: Vec<_> = calls.iter().map(ToolCallId::is_pending).collect();
        let mut completing = None;
        // Absent ids run every query, as an empty list does.
        let run_ids: Vec<&str> = step
            .get("ids")
            .map(|ids| {
                ids.as_array()
                    .unwrap()
                    .iter()
                    .map(|id| id.as_str().unwrap())
                    .collect()
            })
            .unwrap_or_default();
        if step["kind"] == "evaluate" {
            registered = current
                .query_statements
                .iter()
                .filter(|q| q.complete || registered.contains(&q.statement_id))
                .map(|q| q.statement_id.clone())
                .collect();
        }
        let command = match step["kind"].as_str().unwrap() {
            "evaluate" => Some(QueryCommand::Evaluate {
                program: &current,
                store: &store,
            }),
            "complete" => {
                let call = if let Some(dispatch) = step.get("dispatch") {
                    let mut address = dispatch.clone();
                    let occurrence = address.as_object_mut().unwrap().remove("occurrence");
                    let mut matches = dispatches
                        .iter()
                        .enumerate()
                        .filter(|(_, candidate)| **candidate == address);
                    let first = matches
                        .nth(
                            occurrence
                                .as_ref()
                                .map_or(0, |n| n.as_u64().unwrap() as usize),
                        )
                        .map(|(number, _)| number);
                    assert!(
                        occurrence.is_some() || matches.next().is_none(),
                        "ambiguous dispatch address {dispatch}"
                    );
                    first
                } else {
                    Some(usize::try_from(step["call"].as_u64().unwrap()).unwrap())
                };
                call.map(|call| {
                    assert!(outstanding.contains_key(&call));
                    completing = Some(call);
                    QueryCommand::Complete {
                        id: &calls[call],
                        outcome: outcome(&step["outcome"]),
                    }
                })
            }
            "set" => {
                store
                    .set(
                        step["name"].as_str().unwrap(),
                        step.get("value").map(Value::from_json),
                    )
                    .unwrap();
                None
            }
            "replace" => {
                current = program(&step["program"], &library, &mut store);
                if step["repeatLastReader"] == true {
                    let last = current.query_statements.last().unwrap().clone();
                    assert!(
                        last.wait_for
                            .as_ref()
                            .is_some_and(|reads| !reads.is_empty())
                    );
                    current.query_statements.push(last);
                }
                None
            }
            "extra" => {
                let values = step.get("values").map(|values| values.as_object().unwrap());
                manager
                    .set_extra_key_values(
                        step["toolName"].as_str().unwrap(),
                        values
                            .into_iter()
                            .flatten()
                            .map(|(name, value)| (name.as_str(), value)),
                    )
                    .unwrap_or_else(|error| panic!("{name}, step {index}: {error}"));
                None
            }
            "register" | "fire" => None,
            "invalidate" => Some(QueryCommand::Invalidate {
                statement_ids: &run_ids,
            }),
            kind => panic!("Unknown step {kind}"),
        };
        // A refused command is its own observation: a pinned divergence can
        // refuse what upstream runs. Nothing changes, registrations included.
        if let Some(QueryCommand::Complete { id, outcome }) = command.as_ref() {
            manager
                .audit_delivery(id, outcome)
                .unwrap_or_else(|e| panic!("{name} step {index}: {e}"));
        }
        let applied = match step["kind"].as_str() {
            Some("register") => {
                Some(manager.register_mutations(&openui_runtime::TreeInput::new(&current), &store))
            }
            Some("fire") => Some(manager.fire_mutation(
                step["name"].as_str().unwrap(),
                step.get("args").map(Value::from_json).as_ref(),
            )),
            _ => command.map(|command| manager.apply(command)),
        };
        assert_eq!(
            manager.cache_bytes(),
            manager.measured_cache_bytes(),
            "{name}, step {index}: cache bytes"
        );
        assert!(
            manager.cache_bytes() <= manager.cache_limit(),
            "{name}, step {index}: cache cap"
        );
        let update = match applied {
            Some(Err(error)) => {
                registered = before;
                manager.audit_cache(outstanding.values(), true).unwrap();
                assert_eq!(manager.cache_bytes(), bytes_before);
                assert_eq!(
                    manager.snapshot_json(),
                    snapshot_before,
                    "{name}, step {index}: refused snapshot"
                );
                assert_eq!(
                    manager.cache_entry_count(),
                    entries_before,
                    "{name}, step {index}: refused cache"
                );
                assert!(calls.iter().map(ToolCallId::is_pending).eq(pending_before));
                query_readers::check_identities(&manager, &foreign, &calls, &outstanding);
                let refused = value_to_json(&Value::Str(error.to_string())).unwrap();
                observe(
                    index,
                    format!("{{\"refused\":{refused}}}"),
                    manager.cache_entry_count(),
                );
                continue;
            }
            update => update.map(Result::unwrap),
        };
        assert!(
            manager.cache_entry_count() <= 2 * registered.len(),
            "{name}, step {index}: {} entries for {} queries",
            manager.cache_entry_count(),
            registered.len()
        );
        if let Some(call) = completing {
            assert!(outstanding.remove(&call).is_some());
        }
        if let Some(u) = &update {
            manager.audit_output(&u.calls).unwrap();
        }
        let changed = update.as_ref().is_some_and(|update| update.changed);
        let mut actual = format!("{{\"snapshot\":{},\"calls\":[", manager.snapshot_json());
        for (offset, call) in update
            .into_iter()
            .flat_map(|update| update.calls)
            .enumerate()
        {
            use std::fmt::Write as _;
            if offset != 0 {
                actual.push(',');
            }
            let mut address = JsonValue::Object(Default::default());
            address["step"] = index.into();
            address["toolName"] = call.tool_name.clone().into();
            if let Some(args) = &call.args {
                address["args"] = parse_json(&value_to_json(args).unwrap()).unwrap();
            }
            dispatches.push(address);
            write!(
                actual,
                "{{\"call\":{},\"toolName\":{}",
                calls.len(),
                value_to_json(&Value::Str(call.tool_name)).unwrap()
            )
            .unwrap();
            if let Some(args) = call.args {
                write!(actual, ",\"args\":{}", value_to_json(&args).unwrap()).unwrap();
            }
            actual.push('}');
            outstanding.insert(calls.len(), call.id.clone());
            calls.push(call.id);
        }
        actual.push_str(if changed {
            "],\"changed\":true}"
        } else {
            "],\"changed\":false}"
        });
        manager
            .audit_cache(outstanding.values(), true)
            .unwrap_or_else(|e| panic!("{name} step {index}: {e}"));
        let snapshot = parse_json(manager.snapshot_json()).unwrap();
        let errors = snapshot["__openui_errors"].as_array().unwrap();
        for id in &registered {
            let visible_error = errors
                .iter()
                .any(|error| error["statementId"].as_str() == Some(id));
            assert!(
                manager.current_entry_is_served(id, visible_error, outstanding.values()),
                "{name}, step {index}: {id} has no current result, error or outstanding call"
            );
        }
        query_readers::check_identities(&manager, &foreign, &calls, &outstanding);
        observe(index, actual, manager.cache_entry_count());
    }
}

#[test]
fn query_scenarios_match_upstream_after_every_step() {
    // Runs (#87) keep their own corpus and golden file; pins name either.
    let mut scenarios =
        parse_json(include_str!("../../../conformance/query-scenarios.json")).unwrap();
    let mut goldens = parse_json(component_ids::golden("query-scenarios.json")).unwrap();
    let runs = parse_json(include_str!("../../../conformance/query-runs.json")).unwrap();
    let run_goldens =
        parse_json(include_str!("../../../conformance/golden/query-runs.json")).unwrap();
    for (name, golden) in run_goldens.as_object().unwrap() {
        assert!(goldens.get(name).is_none(), "{name} is in both corpora");
        goldens[name.as_str()] = golden.clone();
    }
    let scenarios_array = scenarios.as_array_mut().unwrap();
    scenarios_array.extend(runs.as_array().unwrap().iter().cloned());
    let pins = std::fs::read_dir(concat!(
        env!("CARGO_MANIFEST_DIR"),
        "/../../conformance/divergences"
    ))
    .unwrap()
    .map(Result::unwrap)
    .filter(|entry| entry.file_name().to_string_lossy().starts_with("query-"))
    .map(|entry| {
        let pin = parse_json(&std::fs::read_to_string(entry.path()).unwrap()).unwrap();
        let name = pin["case"].as_str().unwrap().to_owned();
        assert_eq!(
            Some(&pin["reference"]),
            goldens.get(&name),
            "{name} upstream pin"
        );
        assert_ne!(pin["rust"], pin["reference"], "{name} has converged");
        (name, pin)
    })
    .collect::<std::collections::HashMap<_, _>>();
    let scenarios = scenarios.as_array().unwrap();
    assert_eq!(scenarios.len(), goldens.as_object().unwrap().len());
    let filter = std::env::var("OPENUI_QUERY_SCENARIO").ok();
    let mut matched = 0;
    for scenario in scenarios {
        let name = scenario["name"].as_str().unwrap();
        if filter.as_deref().is_some_and(|selected| selected != name) {
            continue;
        }
        matched += 1;
        let expected = pins
            .get(name)
            .map_or(&goldens[name], |pin| &pin["rust"])
            .as_array()
            .unwrap();
        let steps = scenario["steps"].as_array().unwrap();
        assert_eq!(steps.len(), expected.len(), "{name}");
        replay(scenario, |index, actual, _| {
            assert_eq!(
                actual,
                expected[index].as_str().unwrap(),
                "{name}, step {index}: {}",
                steps[index]
            );
        });
    }
    assert!(matched > 0, "Unknown scenario filter {filter:?}");
}

#[test]
#[ignore = "differential replay requires the cached Bun reference"]
fn random_query_edits_match_only_documented_entry_lifetime_differences() {
    use std::io::{BufRead, BufReader};
    use std::process::{Command, Stdio};

    let mut reference = Command::new("bun")
        .current_dir(concat!(env!("CARGO_MANIFEST_DIR"), "/../../reference"))
        .args(["--no-install", "query-scenarios.ts", "--random"])
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    let mut scenarios = 0;
    let mut steps = 0;
    let mut counts = documented_situations();
    let mut affected = 0;
    for line in BufReader::new(reference.stdout.take().unwrap()).lines() {
        let row = parse_json(&line.unwrap()).unwrap();
        let scenario = &row["scenario"];
        let name = scenario["name"].as_str().unwrap();
        let upstream = row["reference"].as_array().unwrap();
        let overrides = row["overrides"].as_object().unwrap();
        assert_eq!(upstream.len(), scenario["steps"].as_array().unwrap().len());
        let reasons = row["reasons"].as_object().unwrap();
        assert_eq!(reasons.len(), overrides.len(), "{name} attribution");
        replay(scenario, |index, actual, entry_count| {
            assert_eq!(
                Some(entry_count as u64),
                row["entryCounts"][index].as_u64(),
                "{name}, step {index}: live keys"
            );
            let expected = overrides
                .get(&index.to_string())
                .unwrap_or(&upstream[index]);
            assert_eq!(
                actual,
                expected.as_str().unwrap(),
                "{name}, step {index}: {scenario}"
            );
            if actual != upstream[index].as_str().unwrap() {
                let reason = reasons[&index.to_string()].as_str().unwrap();
                let (_, observed) = counts
                    .get_mut(reason)
                    .unwrap_or_else(|| panic!("{name}: undocumented {reason}"));
                *observed += 1;
            } else {
                assert!(
                    !reasons.contains_key(&index.to_string()),
                    "{name}: identical observation attributed"
                );
            }
        });
        scenarios += 1;
        steps += upstream.len();
        affected += usize::from(!overrides.is_empty());
    }
    assert!(reference.wait().unwrap().success());
    assert_eq!(scenarios, 6000);
    assert!(affected > 0);
    let mut differences = 0;
    for (case, (documented, observed)) in counts {
        assert!(
            observed > 0,
            "{case} was never exercised by the random scripts"
        );
        assert_eq!(observed, documented, "{case} random observations");
        differences += observed;
        eprintln!("{case}: {observed}");
    }
    eprintln!(
        "{scenarios} scripts, {steps} observations, {differences} differences in {affected} scripts"
    );
}

// Each table row names the scenario pin and its observation count. A new
// difference therefore needs a two-sided pin and an entry in CONFORMANCE.md.
fn documented_situations() -> BTreeMap<String, (usize, usize)> {
    let section = include_str!("../../../CONFORMANCE.md")
        .split_once("### Query cache lifetime differences")
        .unwrap()
        .1;
    let mut counts = BTreeMap::new();
    for row in section
        .lines()
        .skip_while(|line| !line.starts_with("| Force |"))
        .skip(2)
        .take_while(|line| line.starts_with('|'))
    {
        let mut fields = row.split('|').skip(1).map(str::trim);
        let force = fields.next().unwrap();
        assert!(
            force.split(", ").all(|reason| matches!(
                reason.to_ascii_lowercase().as_str(),
                "bound" | "loading" | "delivery" | "run"
            )),
            "unknown force in {row}"
        );
        let name = fields
            .next()
            .unwrap()
            .strip_prefix('`')
            .unwrap()
            .strip_suffix('`')
            .unwrap();
        let count = row
            .trim_end_matches('|')
            .rsplit('|')
            .next()
            .unwrap()
            .trim()
            .parse()
            .unwrap();
        let path = format!(
            "{}/../../conformance/divergences/query-{name}.json",
            env!("CARGO_MANIFEST_DIR")
        );
        let pin = parse_json(&std::fs::read_to_string(path).unwrap()).unwrap();
        assert_eq!(pin["case"], name);
        assert_ne!(pin["reference"], pin["rust"], "{name} has converged");
        assert!(
            counts.insert(name.to_owned(), (count, 0)).is_none(),
            "duplicate {name}"
        );
    }
    assert!(!counts.is_empty());
    counts
}

#[path = "support/query_readers.rs"]
mod query_readers;
