//! The binding hands a host exactly what the core produces, for every case.

#[path = "../../openui-lang/tests/common/mod.rs"]
mod common;

use std::fmt::Write;
use std::sync::Arc;

use openui_ffi::{
    ComponentLibrary, OpenUiError, ParseLimits, ParseOutput, StreamSession, generate_system_prompt,
    generate_system_prompt_with_limits, merge_statements, merge_statements_with_limits, parse,
    parse_with_limits,
};
use openui_lang::{Limits, ParseResult, StreamParser};

/// Whether the binding's output is the core's result: the same JSON and flags.
fn same(output: &ParseOutput, result: &ParseResult) -> bool {
    output.json == result.to_json()
        && output.depth_limited == result.depth_limited
        && output.size_limited == result.size_limited
}

/// Consecutive chunks of `size` chars (code points), as the corpus chunkings cut.
fn chunks_of(text: &str, size: usize) -> Vec<String> {
    let chars: Vec<char> = text.chars().collect();
    chars.chunks(size).map(|c| c.iter().collect()).collect()
}

fn library(case: &common::Case) -> Arc<ComponentLibrary> {
    ComponentLibrary::new(case.schema.to_string()).unwrap()
}

#[test]
fn one_shot_parse_matches_the_core_on_every_case() {
    let corpus = common::load_corpus();
    let mut report = String::new();
    for case in &corpus.cases {
        let got = parse(case.input.clone(), library(case), case.root.clone());
        let want = openui_lang::parse(&case.input, &case.library, case.root.as_deref());
        if !same(&got, &want) {
            let _ = write!(report, "\n✗ {}", case.name);
        }
    }
    assert!(
        report.is_empty(),
        "the binding differs from the core:{report}"
    );
}

#[test]
fn named_defs_match_the_reference_through_the_binding() {
    let corpus = common::load_corpus();
    let cases = corpus
        .cases
        .iter()
        .filter(|case| case.name.contains("-named-def-"));
    let mut checked = 0;
    for case in cases {
        let expected =
            common::read(&common::golden_dir().join(format!("{}.oneshot.json", case.name)));
        let library = library(case);
        let result = parse(case.input.clone(), library.clone(), case.root.clone());
        assert_eq!(result.json, expected, "{}", case.name);
        let session = StreamSession::new(library, case.root.clone());
        for chunk in chunks_of(&case.input, 1) {
            session.push(chunk);
        }
        assert_eq!(session.finish().json, expected, "{}", case.name);
        checked += 1;
    }
    assert_eq!(checked, 10);
}

/// Every step of every case, under several chunk sizes: one character at a
/// time where the corpus streams the case that way (large cases don't).
#[test]
fn streaming_matches_the_core_at_every_step() {
    let corpus = common::load_corpus();
    let mut report = String::new();
    for case in &corpus.cases {
        let one_char = case
            .chunkings
            .as_ref()
            .is_none_or(|c| c.iter().any(|c| c == "1"));
        let sizes: &[usize] = if one_char { &[1, 3, 16] } else { &[3, 16] };
        for &size in sizes {
            let session = StreamSession::new(library(case), case.root.clone());
            let mut core = StreamParser::new(case.library.clone(), case.root.as_deref());
            for (i, chunk) in chunks_of(&case.input, size).into_iter().enumerate() {
                let want = core.push(&chunk);
                if !same(&session.push(chunk), &want) {
                    let _ = write!(
                        report,
                        "\n✗ {} at chunk size {size}, step {}",
                        case.name,
                        i + 1
                    );
                    break;
                }
            }
            if !same(&session.result(), &core.result()) {
                let _ = write!(
                    report,
                    "\n✗ {} at chunk size {size}, final result",
                    case.name
                );
            }
            if !same(&session.finish(), &core.finish()) {
                let _ = write!(
                    report,
                    "\n✗ {} at chunk size {size}, the stream's end",
                    case.name
                );
            }
        }
    }
    assert!(
        report.is_empty(),
        "the binding's stream differs from the core's:{report}"
    );
}

#[test]
fn pushing_many_chunks_at_once_ends_where_pushing_them_one_by_one_does() {
    let corpus = common::load_corpus();
    let mut report = String::new();
    for case in &corpus.cases {
        let chunks = chunks_of(&case.input, 2);
        let mut core = StreamParser::new(case.library.clone(), case.root.as_deref());
        let want = chunks
            .iter()
            .map(|c| core.push(c))
            .last()
            .unwrap_or_else(|| core.result());
        let session = StreamSession::new(library(case), case.root.clone());
        let (first, rest) = chunks.split_at(chunks.len() / 2);
        session.push_all(first.to_vec());
        if !same(&session.push_all(rest.to_vec()), &want) {
            let _ = write!(report, "\n✗ {}", case.name);
        }
    }
    assert!(
        report.is_empty(),
        "push_all differs from pushing one by one:{report}"
    );
}

#[test]
fn pushing_no_chunks_returns_the_current_result() {
    let corpus = common::load_corpus();
    let case = &corpus.cases[0];
    let session = StreamSession::new(library(case), case.root.clone());
    session.push(case.input.clone());
    assert_eq!(session.push_all(Vec::new()).json, session.result().json);
}

#[test]
fn set_matches_the_core() {
    let corpus = common::load_corpus();
    let mut report = String::new();
    for case in &corpus.cases {
        let half: String = case
            .input
            .chars()
            .take(case.input.chars().count() / 2)
            .collect();
        let session = StreamSession::new(library(case), case.root.clone());
        let mut core = StreamParser::new(case.library.clone(), case.root.as_deref());
        for text in [&half, &case.input, &half] {
            if !same(&session.set(text.clone()), &core.set(text)) {
                let _ = write!(report, "\n✗ {}", case.name);
                break;
            }
        }
    }
    assert!(report.is_empty(), "set differs from the core:{report}");
}

/// Every spec in the prompt corpus gives the core's prompt, or the core's error.
#[test]
fn system_prompts_match_the_core() {
    let dir = common::conformance_dir().join("prompts");
    let mut specs: Vec<_> = std::fs::read_dir(&dir)
        .unwrap()
        .map(|e| e.unwrap().path())
        .collect();
    specs.retain(|p| p.extension().is_some_and(|e| e == "json"));
    assert!(specs.len() > 40, "found only {} prompt specs", specs.len());
    let mut report = String::new();
    for path in specs {
        let text = common::read(&path);
        let want = openui_lang::generate_system_prompt(&serde_json::from_str(&text).unwrap());
        let same = match (generate_system_prompt(text), want) {
            (Ok(got), Ok(want)) => got == want,
            (Err(OpenUiError::Prompt { reason }), Err(want)) => reason == want.to_string(),
            _ => false,
        };
        if !same {
            let _ = write!(report, "\n✗ {}", path.display());
        }
    }
    assert!(
        report.is_empty(),
        "the binding's prompts differ from the core's:{report}"
    );
}

/// Every case in the merge corpus merges as the core merges it.
#[test]
fn merging_matches_the_core() {
    let programs: std::collections::HashMap<String, String> = common::load_corpus()
        .cases
        .into_iter()
        .map(|c| (c.name, c.input))
        .collect();
    let text = |c: &serde_json::Value, inline: &str, by_case: &str| -> String {
        match (c.get(inline), c.get(by_case)) {
            (Some(serde_json::Value::String(t)), _) => t.clone(),
            (_, Some(serde_json::Value::String(name))) => programs[name].clone(),
            _ => panic!("{}: no {inline} or {by_case}", c["name"]),
        }
    };
    let mut report = String::new();
    let mut checked = 0;
    for file in [
        "imported/merge.json",
        "merge.json",
        "merge-generated.json",
        "merge-fuzz.json",
    ] {
        let path = common::conformance_dir().join(file);
        if !path.exists() {
            continue;
        }
        let manifest: serde_json::Value = serde_json::from_str(&common::read(&path)).unwrap();
        for c in manifest["cases"].as_array().unwrap() {
            let (existing, patch) = (
                text(c, "existing", "existingCase"),
                text(c, "patch", "patchCase"),
            );
            let root = c.get("rootId").and_then(serde_json::Value::as_str);
            let want = openui_lang::merge_statements(&existing, &patch, root);
            if merge_statements(existing, patch, root.map(str::to_owned)) != want {
                let _ = write!(report, "\n✗ {}", c["name"]);
            }
            checked += 1;
        }
    }
    assert!(checked > 1000, "only {checked} merge cases");
    assert!(
        report.is_empty(),
        "the binding merges differently from the core:{report}"
    );
}

#[test]
fn errors_explain_themselves() {
    let message = || "m".to_owned();
    assert_eq!(
        OpenUiError::InvalidSchema { reason: message() }.to_string(),
        "invalid JSON Schema: m"
    );
    assert_eq!(
        OpenUiError::InvalidPromptSpec { reason: message() }.to_string(),
        "invalid prompt spec: m"
    );
    assert_eq!(OpenUiError::Prompt { reason: message() }.to_string(), "m");
}

#[test]
fn a_prompt_spec_that_is_not_json_is_an_error() {
    assert!(matches!(
        generate_system_prompt("{".to_owned()),
        Err(OpenUiError::InvalidPromptSpec { .. })
    ));
}

#[test]
fn a_schema_that_is_not_json_is_an_error() {
    let Err(error) = ComponentLibrary::new("{\"$defs\":".to_owned()) else {
        panic!("loaded a truncated schema");
    };
    assert!(matches!(error, OpenUiError::InvalidSchema { .. }));
}

#[test]
fn limits_reach_the_core_one_shot_and_streaming() {
    let schema = r#"{"$defs": {"Stack": {"properties": {"children": {"type": "array"}}}}}"#;
    let library = ComponentLibrary::new(schema.to_owned()).unwrap();
    let core_library =
        openui_lang::Library::from_json_schema(&serde_json::from_str(schema).unwrap());
    let program = format!(
        "root = Stack({}1{})\n$a = @Count([1, 2, 3])",
        "[".repeat(20),
        "]".repeat(20)
    );
    for (limits, core_limits) in [
        (
            ParseLimits {
                work: Some(2),
                ..ParseLimits::default()
            },
            Limits::default().with_work(2),
        ),
        (
            ParseLimits {
                depth: Some(10),
                ..ParseLimits::default()
            },
            Limits::default().with_depth(10),
        ),
        (
            ParseLimits {
                program_size: Some(30),
                ..ParseLimits::default()
            },
            Limits::default().with_program_size(30),
        ),
        (
            ParseLimits {
                result_size: Some(100),
                ..ParseLimits::default()
            },
            Limits::default().with_result_size(100),
        ),
        (
            ParseLimits {
                result_floor: Some(100),
                amplification: Some(0),
                result_ceiling: Some(1_000_000),
                ..ParseLimits::default()
            },
            Limits::default()
                .with_result_floor(100)
                .with_amplification(0)
                .with_result_ceiling(1_000_000),
        ),
    ] {
        let want = openui_lang::parse_with_limits(&program, &core_library, None, core_limits);
        assert!(want.depth_limited || want.size_limited);
        let got = parse_with_limits(program.clone(), library.clone(), None, limits.clone());
        assert!(same(&got, &want));
        let session = StreamSession::with_limits(library.clone(), None, limits);
        for chunk in chunks_of(&program, 9) {
            session.push(chunk);
        }
        assert!(same(&session.finish(), &want));
    }
    // No limits given are the defaults.
    let defaults = parse_with_limits(program.clone(), library, None, ParseLimits::default());
    assert!(same(
        &defaults,
        &openui_lang::parse(&program, &core_library, None)
    ));
}

#[test]
fn limits_reach_merging_and_prompts() {
    let existing = "root = Stack([a, b])\na = Text(\"A\")\nb = Text(\"B\")";
    let patch = "c = Text(\"C\")";
    let limits = ParseLimits {
        program_size: Some(34),
        ..ParseLimits::default()
    };
    let want = openui_lang::merge_statements_with_limits(
        existing,
        patch,
        None,
        Limits::default().with_program_size(34),
    );
    assert!(want.size_limited);
    let got = merge_statements_with_limits(existing.to_owned(), patch.to_owned(), None, limits);
    assert_eq!(
        (got.text, got.size_limited, got.depth_limited),
        (want.text, want.size_limited, want.depth_limited)
    );
    let whole = merge_statements_with_limits(
        existing.to_owned(),
        patch.to_owned(),
        None,
        ParseLimits::default(),
    );
    assert!(!whole.size_limited && !whole.depth_limited);
    assert_eq!(
        whole.text,
        merge_statements(existing.to_owned(), patch.to_owned(), None)
    );

    // A spec nesting past 44 JSON levels, the depth limit's at depth 4.
    let mut schema = serde_json::json!({"type": "string"});
    for _ in 0..30 {
        schema = serde_json::json!({"type": "object", "properties": {"a": schema}});
    }
    let spec =
        serde_json::json!({"components": {}, "tools": [{"name": "t", "inputSchema": schema}]})
            .to_string();
    let shallow = ParseLimits {
        depth: Some(4),
        ..ParseLimits::default()
    };
    assert!(matches!(
        generate_system_prompt_with_limits(spec.clone(), shallow),
        Err(OpenUiError::Prompt { .. })
    ));
    assert_eq!(
        generate_system_prompt_with_limits(spec.clone(), ParseLimits::default()).unwrap(),
        generate_system_prompt(spec).unwrap()
    );
}

#[test]
fn component_names_keep_the_schema_order() {
    let schema = r#"{"$defs": {"Stack": {"properties": {}}, "Card": {"properties": {}}, "Text": {"properties": {}}}}"#;
    let library = ComponentLibrary::new(schema.to_owned()).unwrap();
    assert_eq!(library.component_names(), ["Stack", "Card", "Text"]);
}

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(test_alloc::LIMITS);

#[test]
fn parsing_and_serialization_report_elapsed_nanoseconds() {
    let library = ComponentLibrary::new(
        r#"{"$defs":{"Text":{"properties":{"value":{"type":"string"}}}}}"#.to_owned(),
    )
    .unwrap();
    let result = parse(
        format!("root = Text(\"{}\")", "x".repeat(20000)),
        library,
        None,
    );
    assert!(result.parse_nanos > 1, "{}", result.parse_nanos);
    assert!(result.json_nanos > 1, "{}", result.json_nanos);
}

#[test]
fn prompts_without_components_return_the_cores_prompt_error() {
    for spec in ["{}", r#"{"library":{}}"#] {
        for result in [
            generate_system_prompt(spec.to_owned()),
            generate_system_prompt_with_limits(spec.to_owned(), ParseLimits::default()),
        ] {
            let Err(OpenUiError::Prompt { reason }) = result else {
                panic!("expected a prompt error")
            };
            assert_eq!(reason, "[generatePrompt] components is missing.");
        }
    }
}
