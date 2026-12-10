//! Upstream's interaction fixtures (`spec/fixtures/1.0/*/*/interactions.json`:
//! a program, user steps, and the events, state and tool calls they lead to),
//! replayed against the session the way upstream's own replay drives its
//! renderer runtime (`packages/lang-core/src/runtime/renderer/__tests__/
//! conformance.interactions.test.ts`): the same walk of the drawn tree, the
//! same handlers, the same comparisons and the same difference lines.
//!
//! Each fixture's outcome is recorded in `conformance/interaction-states.json`:
//! passing, or not passing with the exact differences. A fixture with no
//! record fails, and so does one whose differences no longer match its record,
//! including one recorded as not passing that now passes.
//! `crates/openui-wasm/js/interactions.test.ts` replays them through the
//! WebAssembly package against the same record.
use openui_lang::{JsObject, Library, Limits, parse};
use openui_runtime::PreparedReferenceValues;
use openui_session::*;
use serde_json::{Value as Json, json};
use std::{collections::HashMap, path::PathBuf, sync::Arc};

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(test_alloc::LIMITS);

/// Upstream's settle: five turns, each followed by the redraw it scheduled.
const SETTLE_ROUNDS: usize = 5;

fn conformance() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../conformance")
}
fn text(path: &str) -> String {
    std::fs::read_to_string(conformance().join(path)).unwrap_or_else(|e| panic!("{path}: {e}"))
}
fn load(path: &str) -> Json {
    serde_json::from_str(&text(path)).unwrap_or_else(|e| panic!("{path}: {e}"))
}
fn refs() -> PreparedReferenceValues<'static> {
    PreparedReferenceValues::owned_with_limits(JsObject::new(), Limits::DEFAULT)
}
/// JSON text as JavaScript's `JSON.stringify` writes it for these values.
fn stringify(value: &Json) -> String {
    serde_json::to_string(value).unwrap()
}

/// One user step the walk registered: a Button's click or an Input's typing.
enum Handler {
    Click {
        label: String,
        form: Option<String>,
        /// Root-relative path of a plan or legacy action; none runs the
        /// default (an absent or null action).
        action: Option<Vec<String>>,
    },
    Type {
        form: Option<String>,
        name: String,
        /// The bound `$variable`'s marker, or none for a form field.
        marker: Option<Json>,
    },
}

/// Walk the drawn tree as upstream's replay does: a Form renders its children
/// under its name, an Input and a Button register a handler by statement id,
/// any other component renders all its props. Typing handlers and click
/// handlers are kept apart, as upstream's two maps keep them: keyed by
/// whether the handler types, then by statement id.
fn handlers(root: &Json) -> HashMap<(bool, String), Handler> {
    fn visit(
        value: &Json,
        path: &mut Vec<String>,
        form: Option<&str>,
        out: &mut HashMap<(bool, String), Handler>,
    ) {
        if let Json::Array(items) = value {
            for (index, item) in items.iter().enumerate() {
                path.push(index.to_string());
                visit(item, path, form, out);
                path.pop();
            }
            return;
        }
        if value.get("type") != Some(&json!("element")) {
            return;
        }
        let props = &value["props"];
        let id = value.get("statementId").and_then(Json::as_str);
        match value["typeName"].as_str() {
            Some("Form") => {
                path.extend(["props".into(), "children".into()]);
                visit(&props["children"], path, props["name"].as_str(), out);
                path.truncate(path.len() - 2);
            }
            Some("Input") => {
                let marker = props
                    .get("value")
                    .filter(|v| v.get("__reactive") == Some(&json!("assign")))
                    .cloned();
                if let Some(id) = id {
                    out.insert(
                        (true, id.into()),
                        Handler::Type {
                            form: form.map(Into::into),
                            name: props["name"].as_str().unwrap_or_default().into(),
                            marker,
                        },
                    );
                }
            }
            Some("Button") => {
                let action = props.get("action").filter(|v| !v.is_null()).map(|_| {
                    let mut at = path.clone();
                    at.extend(["props".into(), "action".into()]);
                    at
                });
                if let Some(id) = id {
                    out.insert(
                        (false, id.into()),
                        Handler::Click {
                            label: props["label"].as_str().unwrap_or_default().into(),
                            form: form.map(Into::into),
                            action,
                        },
                    );
                }
            }
            _ => {
                if let Json::Object(props) = props {
                    for (key, prop) in props {
                        path.extend(["props".into(), key.clone()]);
                        visit(prop, path, form, out);
                        path.truncate(path.len() - 2);
                    }
                }
            }
        }
    }
    let mut out = HashMap::new();
    visit(root, &mut Vec::new(), None, &mut out);
    out
}

/// The host side of one replay: the tool map, the calls it served and the
/// events the session handed out.
struct Host {
    session: SessionCore,
    refs: PreparedReferenceValues<'static>,
    /// In insertion order, as `Object.keys` lists a tool map.
    tools: Vec<(String, Json)>,
    calls: Vec<Json>,
    events: Vec<String>,
    drawn: Option<EvaluationOutput>,
}

impl Host {
    fn set_tool(&mut self, name: &str, result: &Json) {
        match self.tools.iter_mut().find(|(n, _)| n == name) {
            Some((_, r)) => *r = result.clone(),
            None => self.tools.push((name.into(), result.clone())),
        }
    }
    fn draw(&mut self) {
        let out = self
            .session
            .evaluate_with_response(&self.refs, ResponseState::from(false))
            .unwrap();
        self.drawn = Some(out);
    }
    /// Serve the wanted calls, hand out resumed actions and redraw, for as
    /// many rounds as upstream's settle.
    fn settle(&mut self) {
        for _ in 0..SETTLE_ROUNDS {
            let update = self.session.take_query_update();
            for action in &update.actions {
                self.events.extend(action.events.iter().cloned());
            }
            for call in &update.calls {
                let outcome = match self.tools.iter().find(|(n, _)| *n == call.tool_name) {
                    Some((_, result)) => {
                        let args = call
                            .arguments_json()
                            .map_or(Json::Null, |a| serde_json::from_str(&a).unwrap());
                        self.calls
                            .push(json!({"tool": call.tool_name, "args": args}));
                        json!({"value": result})
                    }
                    None => {
                        let names: Vec<_> = self.tools.iter().map(|(n, _)| n.clone()).collect();
                        json!({"availableTools": names})
                    }
                };
                self.session
                    .complete_tool_call_json(&call.id, &outcome.to_string())
                    .unwrap();
            }
            self.draw();
        }
    }
}

/// Replay one fixture; the difference lines upstream's replay would print.
fn replay(
    program: &str,
    fixture: &Json,
    library: &Arc<ComponentLibrary>,
    spec: &str,
) -> Vec<String> {
    let steps = fixture["interactions"].as_array().unwrap();
    let expected = &fixture["expected"];
    let session =
        SessionCore::new(library.clone(), Some(spec.into()), RuntimeLimits::default()).unwrap();
    let mut host = Host {
        session,
        refs: refs(),
        tools: Vec::new(),
        calls: Vec::new(),
        events: Vec::new(),
        drawn: None,
    };
    // Tool steps before the first user step apply before the program mounts.
    let mut i = 0;
    while i < steps.len() && steps[i].get("tool").is_some() {
        host.set_tool(steps[i]["tool"].as_str().unwrap(), &steps[i]["result"]);
        i += 1;
    }
    // Upstream's renderer always has a tool provider: the map, empty or not.
    host.session.attach_tool_provider(&host.refs).unwrap();
    let parsed = Arc::new(parse(program, &library.inner, Some("Stack")));
    let program = Arc::new(ParsedProgram {
        json_bytes: parsed.to_json().len() as u64,
        inner: parsed,
    });
    let out = host
        .session
        .replace_program_with_response(
            &host.refs,
            program,
            None,
            None,
            false,
            ResponseState::from(false),
        )
        .unwrap();
    host.drawn = Some(out.evaluation);
    host.settle();

    let mut diffs = Vec::new();
    for (index, step) in steps.iter().enumerate().skip(i) {
        if let Some(tool) = step.get("tool") {
            host.set_tool(tool.as_str().unwrap(), &step["result"]);
            continue;
        }
        let drawn = host.drawn.as_ref().unwrap();
        let tree: Json = serde_json::from_str(&drawn.json).unwrap();
        let handlers = handlers(&tree["root"]);
        let (id, typed) = match step.get("type") {
            Some(t) => (t[0].as_str().unwrap(), Some(t[1].as_str().unwrap())),
            None => (step["click"].as_str().unwrap(), None),
        };
        let Some(handler) = handlers.get(&(typed.is_some(), id.to_owned())) else {
            diffs.push(format!("step {index}: nothing rendered for {id}"));
            break;
        };
        match handler {
            Handler::Click {
                label,
                form,
                action,
            } => {
                let action = action.as_ref().map(|path| {
                    host.session
                        .action_at(&host.refs, drawn.evaluation.clone(), path.clone())
                        .unwrap()
                });
                let out = host
                    .session
                    .run(&host.refs, action, label.clone(), form.clone())
                    .unwrap();
                assert!(
                    out.continuation.is_none(),
                    "a provider-managed run hands off no continuation"
                );
                host.events.extend(out.events);
            }
            Handler::Type { form, name, marker } => {
                let value = stringify(&json!(typed.unwrap()));
                match marker {
                    Some(marker) => {
                        host.session
                            .write_binding(&host.refs, stringify(marker), value)
                            .unwrap();
                    }
                    None => {
                        host.session
                            .set_field(
                                &host.refs,
                                form.clone(),
                                Some("input".into()),
                                name.clone(),
                                Some(value),
                                true,
                            )
                            .unwrap();
                    }
                }
            }
        }
        host.settle();
    }

    // Each expected event is compared on the keys it lists; null means absent or null.
    let want = expected["events"].as_array().cloned().unwrap_or_default();
    let got: Vec<Json> = host
        .events
        .iter()
        .map(|e| serde_json::from_str(e).unwrap())
        .collect();
    let events_ok = want.len() == got.len()
        && want.iter().zip(&got).all(|(w, g)| {
            w.as_object()
                .unwrap()
                .iter()
                .all(|(key, v)| *v == g.get(key).cloned().unwrap_or(Json::Null))
        });
    if !events_ok {
        diffs.push(format!(
            "events: expected {}, got [{}]",
            stringify(&Json::Array(want)),
            host.events.join(",")
        ));
    }
    if let Some(Json::Object(state)) = expected.get("state") {
        for (key, v) in state {
            let got = host.session.get(&host.refs, key.clone()).unwrap();
            let same = match &got {
                Some(text) => serde_json::from_str::<Json>(text).unwrap() == *v,
                None => v.is_null(),
            };
            if !same {
                let got = got.unwrap_or_else(|| "undefined".into());
                diffs.push(format!("state {key}: expected {}, got {got}", stringify(v)));
            }
        }
    }
    // Consecutive identical calls count once.
    let mut calls: Vec<Json> = Vec::new();
    for call in host.calls {
        if calls.last() != Some(&call) {
            calls.push(call);
        }
    }
    if let Some(want) = expected.get("toolCalls")
        && *want != Json::Array(calls.clone())
    {
        diffs.push(format!(
            "toolCalls: expected {}, got {}",
            stringify(want),
            stringify(&Json::Array(calls))
        ));
    }
    diffs
}

#[test]
fn upstream_interaction_fixtures_replay_against_the_session_as_recorded() {
    let manifest = load("imported/interactions.json");
    let record = load("interaction-states.json");
    let states = record["fixtures"].as_object().unwrap();
    let cases = manifest["cases"].as_array().unwrap();
    assert_eq!(cases.len(), 12, "upstream's interaction fixtures");

    let mut failures = Vec::new();
    for case in cases {
        let name = case["name"].as_str().unwrap();
        let spec = text(case["library"].as_str().unwrap());
        let schema = serde_json::from_str::<Json>(&spec).unwrap()["library"]["schema"].clone();
        let library = Arc::new(ComponentLibrary {
            inner: Arc::new(Library::from_json_schema(&schema)),
            schema: Arc::new(schema),
            defined: None,
        });
        let program = text(case["program"].as_str().unwrap());
        let fixture = load(case["interactions"].as_str().unwrap());
        let diffs = replay(&program, &fixture, &library, &spec);
        if let Some(problem) = check(name, states.get(name), &diffs) {
            failures.push(problem);
        }
    }
    for name in states.keys() {
        if !cases.iter().any(|c| c["name"] == *name) {
            failures.push(format!("{name}: recorded, but not an imported fixture"));
        }
    }
    assert!(failures.is_empty(), "{}", failures.join("\n\n"));
}

/// Hold a replay's differences to its recorded state.
fn check(name: &str, recorded: Option<&Json>, diffs: &[String]) -> Option<String> {
    let actual = || format!("  {}", diffs.join("\n  "));
    let Some(recorded) = recorded else {
        return Some(format!("{name}: no recorded state\n{}", actual()));
    };
    let listed = || -> Vec<String> {
        recorded["differences"]
            .as_array()
            .map(|d| d.iter().map(|l| l.as_str().unwrap().to_owned()).collect())
            .unwrap_or_default()
    };
    match recorded["state"].as_str() {
        Some("passing") if diffs.is_empty() => None,
        Some("passing") => Some(format!(
            "{name}: recorded as passing, differs\n{}",
            actual()
        )),
        Some(state @ ("decision" | "host-surface")) => {
            if state == "decision" && recorded["upstream"].as_str().is_none_or(str::is_empty) {
                return Some(format!(
                    "{name}: a decision without upstream's expectation written out"
                ));
            }
            if state == "decision" && recorded["core"].as_str().is_none_or(str::is_empty) {
                return Some(format!(
                    "{name}: a decision without the core's behaviour written out"
                ));
            }
            if state == "host-surface" && recorded["callback"].as_str().is_none_or(str::is_empty) {
                return Some(format!(
                    "{name}: waiting for the host-surface spec without a callback named"
                ));
            }
            if diffs.is_empty() {
                Some(format!(
                    "{name}: recorded as {state}, now passes: record it as passing"
                ))
            } else if listed() != diffs {
                Some(format!(
                    "{name}: recorded as {state}, differs otherwise\n{}",
                    actual()
                ))
            } else {
                None
            }
        }
        _ => Some(format!(
            "{name}: unknown recorded state {}",
            recorded["state"]
        )),
    }
}

#[test]
fn a_fixture_without_a_record_or_with_a_stale_one_fails() {
    let differs = ["state $n: expected 5, got 1".to_owned()];
    let decision =
        json!({"state": "decision", "upstream": "u", "core": "c", "differences": differs});
    let waiting =
        json!({"state": "host-surface", "callback": "onStateUpdate", "differences": differs});
    // Held to its record.
    assert!(check("f", Some(&json!({"state": "passing"})), &[]).is_none());
    assert!(check("f", Some(&decision), &differs).is_none());
    assert!(check("f", Some(&waiting), &differs).is_none());
    // No record, passing or not.
    assert!(check("f", None, &[]).is_some());
    assert!(check("f", None, &differs).is_some());
    // A record that no longer says what happens.
    assert!(check("f", Some(&json!({"state": "passing"})), &differs).is_some());
    assert!(check("f", Some(&decision), &[]).is_some());
    assert!(check("f", Some(&waiting), &[]).is_some());
    assert!(check("f", Some(&decision), &["other".to_owned()]).is_some());
    // A record that does not say enough, or names no state.
    let mut bare = decision.clone();
    bare["core"] = json!("");
    assert!(check("f", Some(&bare), &differs).is_some());
    let mut unnamed = waiting.clone();
    unnamed.as_object_mut().unwrap().remove("callback");
    assert!(check("f", Some(&unnamed), &differs).is_some());
    assert!(check("f", Some(&json!({"state": "skipped"})), &[]).is_some());
}
