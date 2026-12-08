//! The pattern rule's differential goldens: every row of
//! `conformance/pattern-golden.tsv` (#271) and of
//! `conformance/pattern-golden-counted.tsv` (#272, lookaround, backreferences
//! and multiline anchors) must equal `new RegExp(pattern).test(value)` as
//! JavaScript recorded it, whichever of the core's engines answers it.
//!
//! It lives in this crate because no proptest is in its test graph, so
//! regex-syntax builds without its Unicode tables, as in a release build: a
//! translator that leaned on them would fail here. `cargo test --all` unifies
//! features across the workspace and turns the tables back on, so
//! scripts/check.sh also runs this file alone with
//! `OPENUI_REQUIRE_NO_UNICODE_TABLES=1`, which makes the test prove they are off.
//!
//! Where the two engines differ, Node 22's V8 throws on ES2025 syntax
//! (`(?ims-ims:…)` modifiers, a group name repeated in different
//! alternatives) that JavaScriptCore and current browsers accept; the core
//! follows ES2025, so JavaScriptCore's result is expected. On a few group
//! names it is the other way round: JavaScriptCore departs from V8 and the
//! specification, throwing on some they accept and accepting one they
//! refuse, and V8 is expected (`JSC_ID_DEPARTURES`). Each
//! golden's header lists every differing row by name.

use openui_lang::form_rules::{
    PatternLimits, PatternOutcome, counted_pattern_usage, pattern_usage,
};
use openui_lang::{normalize_surrogate_pairs, utf16_unit_string};

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(test_alloc::LIMITS);

/// Rows whose NFA no size limit could hold: the engine refuses them.
const OVER_BUDGET: &[&str] = &["U huge exact#0"];

/// Rows where a genuine U+10F800–U+10FFFF character reads as the lone
/// surrogate it collides with (the core's stand-in convention, `js.rs`).
const STAND_IN_COLLISION: &[&str] = &["B stand-in collision#0", "B stand-in collision literal#0"];

/// Group names where JavaScriptCore departs from V8 and the specification,
/// and V8 is expected: four it refuses that they accept (Other_ID_Start,
/// Other_ID_Continue, a letter number), with JavaScriptCore's and V8's
/// outcomes.
const JSC_ID_DEPARTURES: &[(&str, &str, &str)] = &[
    ("N other id start script p#0", "throw", "true"),
    ("N other id start voiced mark#0", "throw", "true"),
    ("N other id continue middle dot#0", "throw", "true"),
    ("N letter number#0", "throw", "true"),
    // U+2E2F is Lm but Pattern_Syntax, so not ID_Start: JavaScriptCore
    // accepts it, V8 and the specification refuse it.
    ("N pattern syntax letter#0", "true", "throw"),
];

/// Case pairs added in Unicode 16: the core (Rust's case data, Unicode 17)
/// folds them, as V8 does with the `i` flag (`new RegExp('ɤ','i')` matches
/// `Ɤ` in Node) and the specification's Canonicalize does; JavaScriptCore
/// doesn't. V8's column throws only because V8 12.4 lacks modifier syntax,
/// so JavaScriptCore's false is what the core is compared with, and differs.
const UNICODE_CASE_DATA: &[&str] = &[
    "U16 fold ram horn#0",
    "U16 fold lambda stroke#0",
    "U16 fold tje#0",
    "U16 fold s diagonal#0",
];

fn conformance_dir() -> std::path::PathBuf {
    match std::env::var_os("OPENUI_CONFORMANCE_DIR") {
        Some(dir) if !dir.is_empty() => dir.into(),
        _ => std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../conformance"),
    }
}

/// A JSON string literal as the golden writes it (ASCII, `\uXXXX` for
/// everything else) back to the core's string representation, lone
/// surrogates as stand-ins.
fn decode(literal: &str) -> String {
    let inner = literal
        .strip_prefix('"')
        .and_then(|s| s.strip_suffix('"'))
        .expect("a JSON string");
    let mut units: Vec<u16> = Vec::new();
    let mut chars = inner.chars();
    while let Some(c) = chars.next() {
        if c != '\\' {
            units.push(c as u16);
            continue;
        }
        let escaped = chars.next().expect("an escape");
        units.push(match escaped {
            'n' => 0x0A,
            'r' => 0x0D,
            't' => 0x09,
            'b' => 0x08,
            'f' => 0x0C,
            '"' | '\\' | '/' => escaped as u16,
            'u' => {
                let hex: String = chars.by_ref().take(4).collect();
                u16::from_str_radix(&hex, 16).expect("four hex digits")
            }
            other => panic!("unexpected escape \\{other}"),
        });
    }
    let text: String = units.into_iter().map(utf16_unit_string).collect();
    normalize_surrogate_pairs(text).into_owned()
}

fn expected(outcome: &str) -> PatternOutcome {
    match outcome {
        "true" => PatternOutcome::Matches,
        "false" => PatternOutcome::NoMatch,
        "throw" => PatternOutcome::InvalidPattern,
        other => panic!("unknown outcome {other}"),
    }
}

/// ES2025 syntax V8 12.4 doesn't take: a modifier group, or a group name
/// that appears twice.
fn es2025_syntax(pattern: &str) -> bool {
    let modifier = pattern.match_indices("(?").any(|(i, _)| {
        let rest = &pattern[i + 2..];
        let flags: String = rest
            .chars()
            .take_while(|c| matches!(c, 'i' | 'm' | 's' | '-'))
            .collect();
        !flags.is_empty() && rest[flags.len()..].starts_with(':')
    });
    let names: Vec<&str> = pattern
        .match_indices("(?<")
        .filter_map(|(i, _)| {
            let rest = &pattern[i + 3..];
            let end = rest.find('>')?;
            (!rest.starts_with('=') && !rest.starts_with('!')).then(|| &rest[..end])
        })
        .collect();
    let repeated = names
        .iter()
        .enumerate()
        .any(|(i, a)| names[..i].contains(a));
    modifier || repeated
}

/// One golden's rows: name, JavaScriptCore's and V8's outcomes, pattern and
/// value, as the file writes them.
fn rows(file: &str) -> Vec<[String; 5]> {
    let text = std::fs::read_to_string(conformance_dir().join(file)).unwrap();
    text.lines()
        .filter(|line| !line.starts_with('#'))
        .map(|line| {
            let fields: Vec<&str> = line.split('\t').collect();
            let [name, jsc, v8, pattern, value] = fields[..] else {
                panic!("malformed row in {file}: {line}");
            };
            [name, jsc, v8, pattern, value].map(String::from)
        })
        .collect()
}

#[test]
fn every_row_equals_javascript() {
    if std::env::var_os("OPENUI_REQUIRE_NO_UNICODE_TABLES").is_some_and(|v| v == "1") {
        assert!(
            regex_automata::util::syntax::parse(r"\w").is_err(),
            "regex-syntax has its Unicode tables in this build, so it can't show a translator that leans on them"
        );
    }
    // Limits no row comes near: this test is about results.
    let limits = PatternLimits::new(u64::MAX, 32 << 20, u64::MAX);
    let (mut linear, mut counted, mut differ) = (0, 0, 0);
    let mut failures = Vec::new();
    let mut seen_over_budget = Vec::new();
    let mut seen_collisions = Vec::new();
    let mut seen_departures = Vec::new();
    let mut seen_case_data = Vec::new();
    let mut all = rows("pattern-golden.tsv");
    let first = all.len();
    all.extend(rows("pattern-golden-counted.tsv"));
    assert!(
        all.len() > first + 3_000,
        "the counted golden is missing rows"
    );
    for [name, jsc, v8, pattern, value] in &all {
        let (name, jsc, v8) = (name.as_str(), jsc.as_str(), v8.as_str());
        let (pattern, value) = (decode(pattern), decode(value));
        let want = if jsc == v8 {
            expected(jsc)
        } else if let Some(&(_, want_jsc, want_v8)) = JSC_ID_DEPARTURES.iter().find(|d| d.0 == name)
        {
            differ += 1;
            seen_departures.push(name);
            assert_eq!((jsc, v8), (want_jsc, want_v8), "{name}");
            expected(v8)
        } else {
            differ += 1;
            assert!(
                v8 == "throw" && es2025_syntax(&pattern),
                "{name}: the engines differ ({jsc} / {v8}) on something other than ES2025 syntax V8 12.4 lacks"
            );
            expected(jsc)
        };
        let (got, used) = pattern_usage(&pattern, &value, limits);
        if used.pushes > 0 {
            counted += 1;
        } else {
            linear += 1;
        }
        match got {
            PatternOutcome::OverBudget if OVER_BUDGET.contains(&name) => {
                seen_over_budget.push(name)
            }
            got if UNICODE_CASE_DATA.contains(&name) => {
                assert_eq!(
                    got,
                    PatternOutcome::Matches,
                    "{name}: the core's Unicode case data folds this pair"
                );
                assert_ne!(
                    got, want,
                    "{name} no longer differs: the engines' case data has the pair"
                );
                seen_case_data.push(name);
            }
            got if STAND_IN_COLLISION.contains(&name) => {
                assert_ne!(got, want, "{name} no longer shows the stand-in collision");
                seen_collisions.push(name);
            }
            got => {
                if got != want {
                    failures.push(format!(
                        "{name}: {pattern:?} on {value:?}: core {got:?}, JavaScript {want:?}"
                    ));
                }
            }
        }
        // The counted matcher alone runs every pattern, the linear engine's
        // too, and gives what the core gives (it has no NFA to refuse, so
        // where the linear engine refuses, it gives JavaScript's answer).
        let (alone, _) = counted_pattern_usage(&pattern, &value, limits);
        let agrees = alone == got || (OVER_BUDGET.contains(&name) && alone == want);
        if !agrees {
            failures.push(format!(
                "{name}: {pattern:?} on {value:?}: the counted matcher alone {alone:?}, the core {got:?}"
            ));
        }
    }
    eprintln!(
        "{} rows: {linear} on the linear engine or refused before matching, {counted} on the counted matcher, {differ} where the engines differ",
        all.len()
    );
    assert!(
        failures.is_empty(),
        "{} rows differ from JavaScript:\n{}",
        failures.len(),
        failures.join("\n")
    );
    assert_eq!(seen_over_budget, OVER_BUDGET);
    assert_eq!(seen_collisions, STAND_IN_COLLISION);
    let departures: Vec<&str> = JSC_ID_DEPARTURES.iter().map(|d| d.0).collect();
    assert_eq!(seen_departures, departures);
    assert_eq!(seen_case_data, UNICODE_CASE_DATA);
    assert!(linear > 2_500, "only {linear} rows on the linear engine");
    assert!(
        counted > 1_000,
        "only {counted} rows on the counted matcher"
    );
}
