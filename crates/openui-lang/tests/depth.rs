//! Absurdly deep input can't crash the process. The core stops at
//! `MAX_DEPTH` levels and says so in `depth_limited`. (The reference copes
//! until its engine-dependent recursion limit; regeneration does not probe
//! that limit.) Each runs on a
//! thread with a 64 KB stack, because a stack overflow aborts the process
//! rather than panicking. Kept in their own test binary so an overflow can't
//! hide other results.
//!
//! The core grows its stack on demand (ADR 0002), so no caller needs a
//! minimum thread stack: before that, parsing at the limit needed 256 KB and
//! serializing a tree at the JSON nesting limit 448 KB in a test build.
//! `DEPTH_STACK_KB=<n>` overrides the stack size.
//!
//! The same goes for the rest of the language layer on the deepest results:
//! reading the result's JSON back, serializing its tree to source, and merging
//! the program into itself.

use std::sync::Arc;

use openui_lang::{
    Library, MAX_DEPTH, StreamParser, json_to_openui, merge_statements, parse, parse_json,
};

// Ordinary programs must stay well inside the limit.
const _: () = assert!(MAX_DEPTH >= 256);

const STACK: usize = 64 * 1024;
fn stack() -> usize {
    std::env::var("DEPTH_STACK_KB")
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .map_or(STACK, |kb| kb * 1024)
}

fn library() -> Arc<Library> {
    let schema = serde_json::json!({"$defs": {
        "Text": {"properties": {"value": {}}, "required": ["value"]},
        "Stack": {"properties": {"children": {"type": "array"}}}
    }});
    Arc::new(Library::from_json_schema(&schema))
}

/// Parse one-shot and streamed (in 16 chunks) on a small stack. Streaming in
/// small chunks would only add time: re-parsing one huge pending line per
/// push is the quadratic cost ticket 10 is about, not a crash risk.
fn survives(program: String, max_mib: usize) -> (bool, bool) {
    std::thread::Builder::new()
        .name(format!(
            "{}::worker",
            std::thread::current().name().unwrap_or("test")
        ))
        .stack_size(stack())
        .spawn(move || {
            let lib = library();
            let one = parse(&program, &lib, None);
            one.to_json();
            let mut stream = StreamParser::new(lib.clone(), None);
            let chars: Vec<char> = program.chars().collect();
            let mut last = None;
            for chunk in chars.chunks(chars.len().div_ceil(16)) {
                last = Some(stream.push(&chunk.iter().collect::<String>()));
            }
            let last = last.unwrap();
            last.to_json();
            // Back to source: every parse result's JSON reads back and serializes.
            let json = parse_json(&one.to_json()).expect("a parse result reads back");
            if !json["root"].is_null() {
                json_to_openui(&json["root"], &lib, Some(&json["stateDeclarations"]))
                    .expect("a parse result serializes");
            }
            merge_statements(&program, &program, None);
            merge_statements("", &program, None);
            let flags = (one.depth_limited, last.depth_limited);
            openui_lang::free_json(json);
            drop((one, last, stream, chars));
            let peak = test_alloc::peak();
            assert!(
                peak < max_mib * 1024 * 1024,
                "depth shape exceeded its pinned {max_mib} MiB peak: {peak} bytes"
            );
            flags
        })
        .unwrap()
        .join()
        .expect("parsing panicked")
}

fn assert_limited(program: String, max_mib: usize) {
    assert_eq!(survives(program, max_mib), (true, true));
}

#[test]
fn nested_parentheses() {
    assert_limited(
        format!("root = {}1{}", "(".repeat(10_000), ")".repeat(10_000)),
        5,
    );
}

#[test]
fn nested_arrays() {
    assert_limited(
        format!(
            "root = Stack({}1{})",
            "[".repeat(10_000),
            "]".repeat(10_000)
        ),
        12,
    );
}

#[test]
fn nested_objects() {
    assert_limited(
        format!(
            "root = Text({}1{})",
            "{a: ".repeat(10_000),
            "}".repeat(10_000)
        ),
        16,
    );
}

#[test]
fn nested_component_calls() {
    assert_limited(
        format!(
            "root = {}\"x\"{}",
            "Text(".repeat(10_000),
            ")".repeat(10_000)
        ),
        12,
    );
}

#[test]
fn component_numbering_reaches_the_sibling_after_a_deep_subtree() {
    std::thread::Builder::new()
        .name("component_numbering_reaches_the_sibling_after_a_deep_subtree::worker".into())
        .stack_size(stack())
        .spawn(|| {
            let library = library();
            let depth = MAX_DEPTH / 4;
            let source = format!(
                r#"root=Stack([{}"deep"{},Text("sibling")])"#,
                "Text(".repeat(depth),
                ")".repeat(depth),
            );
            let expected = format!("root.{depth}");
            let mut stream = StreamParser::new(library.clone(), None);
            let streamed = stream.push(&source);
            for result in [parse(&source, &library, None), streamed, stream.finish()] {
                assert!(!result.size_limited && !result.depth_limited);
                let root = result.root.unwrap();
                let Some(openui_lang::Value::Arr(children)) = root.props.get("children") else {
                    panic!("expected the two component children");
                };
                assert_eq!(children.len(), 2);
                let openui_lang::Value::Element(sibling) = &children[1] else {
                    panic!("expected the sibling component");
                };
                assert_eq!(sibling.component_id.as_ref().unwrap().to_string(), expected);
            }
        })
        .unwrap()
        .join()
        .unwrap();
}

#[test]
fn long_unary_chain() {
    assert_limited(format!("root = Text({}$x)", "!".repeat(50_000)), 18);
}

#[test]
fn long_member_chain() {
    assert_limited(format!("root = Text($x{})", ".b".repeat(50_000)), 30);
}

#[test]
fn long_addition_chain() {
    assert_limited(format!("root = Text(1{})", " + 1".repeat(50_000)), 36);
}

#[test]
fn long_ternary_chain() {
    assert_limited(format!("root = Text({}0)", "$a ? 1 : ".repeat(10_000)), 17);
}

#[test]
fn long_reference_chain() {
    let mut program = String::from("root = Stack([s0])\n");
    for i in 0..10_000 {
        program.push_str(&format!("s{i} = s{}\n", i + 1));
    }
    program.push_str("s10000 = Text(\"end\")");
    assert_limited(program, 26);
}

/// State defaults, evaluated, read the ones above them, so a chain of them
/// nests without bound however shallow each line is: as a value, copied by
/// `@Each`, and joined into a string.
#[test]
fn long_chain_of_state_defaults() {
    let wrap = |inner: &str| format!("{}{inner}{}", "[".repeat(200), "]".repeat(200));
    let chain = |lines: usize, each: &dyn Fn(&str) -> String| {
        let mut program = String::from("root = Text(\"x\")\n$v0 = [1, \"x\"]\n");
        for i in 1..=lines {
            program.push_str(&format!("$v{i} = {}\n", each(&format!("$v{}", i - 1))));
        }
        program
    };
    assert_limited(chain(30, &|previous| wrap(previous)), 18);
    assert_limited(
        chain(30, &|previous| {
            format!("@Each({}, \"x\", {})", wrap(previous), wrap("x"))
        }),
        18,
    );
    // Three levels of 200 are as deep as a default may be; joined inside a
    // fourth, it's deeper.
    let mut program = chain(3, &|previous| wrap(previous));
    program.push_str(&format!("$s = \"\" + {}", wrap("$v3")));
    assert_limited(program, 18);
}

#[test]
fn ordinary_nesting_is_not_limited() {
    let program = format!(
        "root = Stack([{}Text(\"x\"){}])",
        "Stack([".repeat(40),
        "])".repeat(40)
    );
    assert_eq!(survives(program, 1), (false, false));
}

/// JSON deeper than any parse result is refused, not recursed into.
#[test]
fn json_deeper_than_any_parse_result_is_refused() {
    std::thread::Builder::new()
        .name(format!(
            "{}::worker",
            std::thread::current().name().unwrap_or("test")
        ))
        .stack_size(stack())
        .spawn(|| {
            let deep = format!("{}1{}", "[".repeat(100_000), "]".repeat(100_000));
            assert!(parse_json(&deep).is_err());
            // Trees built in code: at the limit, serialized; just past it, refused.
            // (Built by hand: `json!` deep-copies its argument recursively.)
            let element = |levels: usize| {
                use serde_json::Value;
                let mut value = Value::String("leaf".into());
                for _ in 0..levels {
                    value = Value::Array(vec![value]);
                }
                let mut props = serde_json::Map::new();
                props.insert("children".into(), value);
                let mut element = serde_json::Map::new();
                element.insert("type".into(), Value::String("element".into()));
                element.insert("typeName".into(), Value::String("Stack".into()));
                element.insert("props".into(), Value::Object(props));
                element.insert("partial".into(), Value::Bool(false));
                Value::Object(element)
            };
            // serde_json drops a value by recursing: free each with a loop,
            // so this runs on a 64 KiB thread unoptimised too.
            for (levels, accepted) in [(797, true), (900, false)] {
                let tree = element(levels);
                assert_eq!(json_to_openui(&tree, &library(), None).is_ok(), accepted);
                openui_lang::free_json(tree);
            }
            // And JSON text at the limit reads back.
            let at_limit = format!("{}1{}", "[".repeat(800), "]".repeat(800));
            openui_lang::free_json(parse_json(&at_limit).unwrap());
            assert!(
                test_alloc::peak() < 2 * 1024 * 1024,
                "deep JSON exceeded its pinned 2 MiB peak: {} bytes",
                test_alloc::peak()
            );
        })
        .unwrap()
        .join()
        .expect("deep JSON panicked");
}

/// State declarations nested deeper than the stack could follow are refused
/// without being copied: copying or dropping such a tree recurses.
#[test]
fn deep_state_declarations_are_refused_without_being_copied() {
    std::thread::Builder::new()
        .name(format!(
            "{}::worker",
            std::thread::current().name().unwrap_or("test")
        ))
        .stack_size(stack())
        .spawn(|| {
            use serde_json::Value;
            let deep = || {
                let mut value = Value::from(1);
                for _ in 0..100_000 {
                    value = Value::Array(vec![value]);
                }
                value
            };
            let root: Value = serde_json::from_str(
                r#"{"type":"element","typeName":"Stack","props":{},"partial":false}"#,
            )
            .unwrap();
            let mut by_name = serde_json::Map::new();
            by_name.insert("$a".into(), deep());
            // Leaked, not dropped: dropping them recurses too.
            for declarations in [Value::Object(by_name), Value::Array(vec![deep()])] {
                let declarations = std::mem::ManuallyDrop::new(declarations);
                assert!(json_to_openui(&root, &library(), Some(&declarations)).is_err());
            }
        })
        .unwrap()
        .join()
        .expect("deep state declarations panicked");
}

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(test_alloc::LIMITS);

/// Joining sibling arrays must release each sibling's evaluator depth.
#[test]
fn stringifying_sibling_arrays_releases_each_depth_level() {
    let program = format!(
        "root = Stack([])\n$a = [{}] + \"\"",
        vec!["[1]"; 30].join(", ")
    );
    let result = openui_lang::parse_with_limits(
        &program,
        &library(),
        None,
        openui_lang::Limits::default().with_depth(10),
    );
    assert!(!result.depth_limited && !result.size_limited);
    let json: serde_json::Value = serde_json::from_str(&result.to_json()).unwrap();
    assert_eq!(json["stateDeclarations"]["$a"], vec!["1"; 30].join(","));
}

/// Reaching a shallowly parsed call through an alias puts its materialization
/// at the limit without cutting the iterator string during parsing.
#[test]
fn an_each_iterator_string_is_kept_at_the_depth_limit() {
    let result = openui_lang::parse_with_limits(
        "root = Stack([a])\na = @Each($xs, \"item\", item)",
        &library(),
        None,
        openui_lang::Limits::default().with_depth(4),
    );
    assert!(result.depth_limited && !result.size_limited);
    let json: serde_json::Value = serde_json::from_str(&result.to_json()).unwrap();
    assert_eq!(
        json["root"]["props"]["children"][0]["args"],
        serde_json::json!([
            {"k": "Null"}, {"k": "Str", "v": "item"}, {"k": "Null"}
        ])
    );
}
