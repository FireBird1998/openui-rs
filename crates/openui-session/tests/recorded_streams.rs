//! #270: the recorded upstream streams that showed a state variable kept after
//! its declaration became undefined, driven through the session (not the
//! store) and compared with upstream's recorded output at every step.
//!
//! The observation is the corpus test's (`openui-runtime/tests/tree_conformance.rs`):
//! the drawn tree's JSON with the store snapshot appended, fingerprinted the
//! same way, against `conformance/golden/runtime/<case>.steps.json`, chunked
//! by the core plans in `conformance/golden/<case>.steps.json`.
use openui_lang::{JsObject, Library, StreamParser};
use openui_runtime::PreparedReferenceValues;
use openui_session::*;
use serde_json::Value;
use std::{path::PathBuf, sync::Arc};
#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(test_alloc::LIMITS);

/// The streams the review of #260 found differing, all in the defaults
/// scenario: (case, chunking).
const DIFFERING: [(&str, &str); 8] = [
    ("hand/137-state-defaults-in-lists-and-objects", "random-1"),
    ("hand/146-state-defaults-reading-an-assignment", "16"),
    ("hand/146-state-defaults-reading-an-assignment", "random-1"),
    ("hand/147-runtime-property-identity", "16"),
    ("hand/190-state-defaults-each-shadowing-a-query", "16"),
    ("hand/190-state-defaults-each-shadowing-a-query", "random-1"),
    ("hand/209-stream-reuse-expression-owner-3", "random-1"),
    ("fuzz/834f501b", "random-1"),
];
const MANIFESTS: [&str; 6] = [
    "manifest",
    "imported",
    "fuzz",
    "synthetic",
    "recorded",
    "runtime",
];

fn conformance() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../conformance")
}
fn load(path: &str) -> Value {
    let path = conformance().join(path);
    // The core's reader: the manifests hold lone surrogate escapes.
    openui_lang::parse_json(&std::fs::read_to_string(&path).unwrap())
        .unwrap_or_else(|e| panic!("{}: {e:?}", path.display()))
}
fn fp(s: &str) -> String {
    let mut h = 0x811c9dc5u32;
    for b in s.bytes() {
        h = (h ^ u32::from(b)).wrapping_mul(0x01000193);
    }
    format!("{h:08x}")
}
/// The recorded fingerprints, run-length decoded.
fn fingerprints(v: &Value) -> Vec<String> {
    let mut out = Vec::new();
    for run in v.as_array().unwrap() {
        match run {
            Value::String(s) => out.push(s.clone()),
            Value::Array(pair) => {
                let n = pair[1].as_u64().unwrap() as usize;
                out.extend(std::iter::repeat_n(pair[0].as_str().unwrap().to_owned(), n));
            }
            _ => panic!("invalid fingerprint run"),
        }
    }
    out
}

/// One step of a core chunk plan, as the corpus test drives it.
enum Op {
    /// Push this many more characters.
    Push(usize),
    /// Set the whole text to this many characters of the input (`true`) or of
    /// the input with its middle character changed (`false`).
    Set(bool, usize),
    /// Read the current result again.
    Result,
    /// Finish the stream.
    Finish,
}
fn ops(plan: &Value, chunking: &str, chars: usize) -> Vec<Op> {
    if let Some(ops) = plan.get("ops") {
        return ops
            .as_array()
            .unwrap()
            .iter()
            .map(|op| {
                let n = op[1].as_u64().unwrap_or(0) as usize;
                match op[0].as_str().unwrap() {
                    "e" => Op::Finish,
                    "r" => Op::Result,
                    kind => Op::Set(kind == "p", n),
                }
            })
            .collect();
    }
    let sizes: Vec<usize> = match plan.get("sizes") {
        Some(sizes) => sizes
            .as_array()
            .unwrap()
            .iter()
            .map(|n| n.as_u64().unwrap() as usize)
            .collect(),
        None => {
            let n: usize = chunking.parse().unwrap();
            (0..chars).step_by(n).map(|p| n.min(chars - p)).collect()
        }
    };
    sizes
        .into_iter()
        .map(Op::Push)
        .chain(std::iter::once(Op::Finish))
        .collect()
}

/// The manifest entry, with its schema's path under `schemaPath`.
fn case(name: &str) -> Value {
    let manifests: Vec<_> = MANIFESTS
        .iter()
        .map(|m| load(&format!("{m}.json")))
        .collect();
    let case = manifests
        .iter()
        .flat_map(|m| m["cases"].as_array().unwrap())
        .find(|c| c["name"] == name)
        .unwrap_or_else(|| panic!("{name}: not in the manifests"));
    let key = case["schema"].as_str().unwrap();
    let path = manifests
        .iter()
        .find_map(|m| m["schemas"].get(key))
        .unwrap_or_else(|| panic!("{name}: schema {key}"));
    let mut case = case.clone();
    case["schemaPath"] = path.clone();
    case
}

/// Drive one recorded stream through a session; its step count, or the first
/// step that differs.
fn drive(name: &str, chunking: &str, scenario: &str) -> Result<usize, String> {
    let case = case(name);
    // Only what the observation below covers: no functions, actions,
    // bindings, reference values, roots or query completion overrides.
    for key in ["stateValues", "referenceValues", "queryComplete", "root"] {
        assert!(case.get(key).is_none(), "{name}: {key} is not driven here");
    }
    let schema = load(case["schemaPath"].as_str().unwrap());
    for key in ["functions", "actions"] {
        assert!(schema.get(key).is_none(), "{name}: schema {key}");
    }
    let bindings = load("bindings.json");
    assert!(bindings.get(case["schema"].as_str().unwrap()).is_none());
    let library = Arc::new(ComponentLibrary {
        inner: Arc::new(Library::from_json_schema(&schema)),
        schema: Arc::new(schema),
        defined: None,
    });
    let input =
        std::fs::read_to_string(conformance().join(case["file"].as_str().unwrap())).unwrap();
    let recorded = load(&format!("golden/runtime/{name}.steps.json"));
    let stream = &recorded[chunking];
    let expected = if stream[scenario] == "defaults" {
        fingerprints(&stream["defaults"])
    } else {
        fingerprints(&stream[scenario])
    };
    let persisted = (scenario == "persisted")
        .then(|| load(&format!("golden/runtime/{name}.oneshot.json"))["saved"].to_string());
    let core = load(&format!("golden/{name}.steps.json"));
    let chars: Vec<char> = input.chars().collect();
    let mut other = chars.clone();
    let mid = other.len() / 2;
    if let Some(c) = other.get_mut(mid) {
        *c = if *c == 'Z' { 'Y' } else { 'Z' };
    }
    let ops = ops(&core[chunking], chunking, chars.len());
    assert_eq!(expected.len(), ops.len(), "{name}/{chunking}: steps");

    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    let mut session = SessionCore::new(library.clone(), None, RuntimeLimits::default()).unwrap();
    let mut parser = StreamParser::new(library.inner.clone(), None);
    let mut pos = 0;
    for (step, want) in expected.iter().enumerate() {
        let (parsed, streaming) = match ops[step] {
            Op::Push(n) => {
                let chunk: String = chars[pos..pos + n].iter().collect();
                pos += n;
                (parser.push(&chunk), true)
            }
            Op::Set(input, n) => {
                let text: String = if input { &chars } else { &other }.iter().take(n).collect();
                (parser.set(&text), true)
            }
            Op::Result => (parser.result(), true),
            Op::Finish => (parser.finish(), false),
        };
        let inner = Arc::new(parsed);
        let program = Arc::new(ParsedProgram {
            json_bytes: inner.to_json().len() as u64,
            inner,
        });
        let out = session
            .replace_program_with_response(
                &refs,
                program,
                persisted.clone(),
                None,
                false,
                ResponseState::from(streaming),
            )
            .unwrap();
        assert!(!out.evaluation.size_limited && !out.evaluation.depth_limited);
        let mut observation = out.evaluation.json.clone();
        assert_eq!(observation.pop(), Some('}'));
        observation.push_str(",\"snapshot\":");
        observation.push_str(&out.snapshot);
        observation.push('}');
        if fp(&observation) != *want {
            return Err(format!(
                "{name}/{scenario}/{chunking}: step {} of {}: {} != recorded {want}\n{observation}",
                step + 1,
                expected.len(),
                fp(&observation),
            ));
        }
    }
    Ok(expected.len())
}

/// Whether the corpus test lets `name` differ for now: pending in
/// `conformance/pending/runtime.json` for the component id, which upstream
/// 1.3 writes on every element and the core doesn't yet. Its recorded
/// fingerprints are of output with component ids, so its streams must still
/// differ here; one that matches fails until it comes off the list.
fn pending_component_id(name: &str) -> bool {
    load("pending/runtime.json")
        .get(name)
        .is_some_and(|reason| reason == "component-id")
}

/// A case's stream outcomes against the pending list: `failures` gets what's
/// wrong. A pending case must still differ somewhere.
fn settle(name: &str, outcomes: Vec<Result<usize, String>>, failures: &mut Vec<String>) {
    let errors: Vec<_> = outcomes.into_iter().filter_map(Result::err).collect();
    if !pending_component_id(name) {
        failures.extend(errors);
    } else if errors.is_empty() {
        failures.push(format!(
            "{name} matches now: take its component-id entry off pending/runtime.json"
        ));
    }
}

#[test]
fn the_differing_recorded_streams_match_upstream_through_the_session() {
    let mut failures = Vec::new();
    let mut cases: Vec<_> = DIFFERING.iter().map(|(n, _)| *n).collect();
    cases.dedup();
    for name in cases {
        let outcomes = DIFFERING
            .iter()
            .filter(|(n, _)| *n == name)
            .map(|(_, chunking)| drive(name, chunking, "defaults"))
            .collect();
        settle(name, outcomes, &mut failures);
    }
    assert!(failures.is_empty(), "{}", failures.join("\n"));
}

#[test]
fn the_same_cases_match_upstream_through_the_session_at_every_chunking() {
    // Not only the differing chunkings: every chunk plan of these cases, in
    // both state scenarios.
    let mut failures = Vec::new();
    let mut streams = 0;
    let mut cases: Vec<_> = DIFFERING.iter().map(|(n, _)| *n).collect();
    cases.dedup();
    for name in cases {
        let recorded = load(&format!("golden/runtime/{name}.steps.json"));
        let mut outcomes = Vec::new();
        for chunking in recorded.as_object().unwrap().keys() {
            for scenario in ["defaults", "persisted"] {
                outcomes.push(drive(name, chunking, scenario));
                streams += 1;
            }
        }
        settle(name, outcomes, &mut failures);
    }
    assert!(failures.is_empty(), "{}", failures.join("\n"));
    assert_eq!(streams, 6 * 10 * 2);
}
