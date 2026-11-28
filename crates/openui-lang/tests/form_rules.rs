//! The pattern rule's limits (#271): work counted in steps, never in time.
//! The classic freezing patterns cost exactly their NFA's weight times the
//! value's bytes plus one, so their work grows linearly with the value; the
//! step budget and the NFA size limit are each exact at their edge.

use openui_lang::form_rules::{
    INVALID_FORMAT, NeedsFallback, PatternLimits, PatternOutcome, pattern_cost, pattern_rule,
    test_pattern,
};

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(test_alloc::LIMITS);

/// A size limit no pattern here comes near, for the tests about steps.
const ROOMY: usize = 16 << 20;

/// The freezing patterns, the unit their values repeat, and the result on
/// `unit × n` followed by `!` (a non-matching end) and without it.
const FREEZING: &[(&str, char, PatternOutcome, PatternOutcome)] = &[
    (
        "(a+)+$",
        'a',
        PatternOutcome::NoMatch,
        PatternOutcome::Matches,
    ),
    (
        "(a|aa)+$",
        'a',
        PatternOutcome::NoMatch,
        PatternOutcome::Matches,
    ),
    (
        "(a*)*b",
        'a',
        PatternOutcome::NoMatch,
        PatternOutcome::NoMatch,
    ),
    (
        "(x+x+)+y",
        'x',
        PatternOutcome::NoMatch,
        PatternOutcome::NoMatch,
    ),
    (
        "^(a+)+$",
        'a',
        PatternOutcome::NoMatch,
        PatternOutcome::Matches,
    ),
];

#[test]
fn freezing_patterns_cost_their_weight_per_byte_of_value() {
    for &(pattern, unit, with_bang, without) in FREEZING {
        // An empty value is 0 bytes, so its cost is the NFA's weight alone.
        let weight = pattern_cost(pattern, "", ROOMY).unwrap();
        for n in [1usize, 10, 1_000, 30_000, 100_000] {
            for (value, want) in [
                (format!("{}!", unit.to_string().repeat(n)), with_bang),
                (unit.to_string().repeat(n), without),
            ] {
                let bytes = value.len() as u64;
                let cost = pattern_cost(pattern, &value, ROOMY).unwrap();
                assert_eq!(cost, weight * (bytes + 1), "{pattern} at n={n}");
                assert_eq!(
                    test_pattern(pattern, &value, PatternLimits::new(cost, ROOMY)),
                    want,
                    "{pattern} at n={n}"
                );
            }
        }
    }
}

#[test]
fn the_step_budget_is_exact_at_its_edge() {
    let cases = [
        (
            "(a+)+$",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa!",
            PatternOutcome::NoMatch,
        ),
        (
            "(x+x+)+y",
            "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxy",
            PatternOutcome::Matches,
        ),
        (
            "^\\+?[0-9\\s()\\-]{7,20}$",
            "+1 (555) 123-4567",
            PatternOutcome::Matches,
        ),
        ("^.$", "\u{1F600}", PatternOutcome::NoMatch),
        ("(?i:[^a])", "A", PatternOutcome::NoMatch),
    ];
    for (pattern, value, want) in cases {
        let cost = pattern_cost(pattern, value, ROOMY).unwrap();
        assert_eq!(
            test_pattern(pattern, value, PatternLimits::new(cost, ROOMY)),
            want,
            "{pattern} at its cost"
        );
        assert_eq!(
            test_pattern(pattern, value, PatternLimits::new(cost + 1, ROOMY)),
            want,
            "{pattern} one under"
        );
        assert_eq!(
            test_pattern(pattern, value, PatternLimits::new(cost - 1, ROOMY)),
            PatternOutcome::OverBudget,
            "{pattern} one over"
        );
    }
}

/// The smallest NFA size limit `pattern` compiles under, found by bisection.
fn smallest_size_limit(pattern: &str) -> usize {
    let (mut refused, mut fits) = (0usize, ROOMY);
    assert!(pattern_cost(pattern, "", fits).is_ok());
    while fits - refused > 1 {
        let mid = refused + (fits - refused) / 2;
        match pattern_cost(pattern, "", mid) {
            Ok(_) => fits = mid,
            Err(PatternOutcome::OverBudget) => refused = mid,
            Err(other) => panic!("{pattern}: {other:?}"),
        }
    }
    fits
}

#[test]
fn the_nfa_size_limit_is_exact_at_its_edge() {
    let cases = [
        (
            "^\\+?[0-9\\s()\\-]{7,20}$",
            "5551234",
            PatternOutcome::Matches,
        ),
        ("(?:a{100}){10}", "aaaa", PatternOutcome::NoMatch),
        ("(a+)+$", "aaa!", PatternOutcome::NoMatch),
        ("[\\ud000-\\ue000]", "\u{10F800}", PatternOutcome::Matches),
    ];
    for (pattern, value, want) in cases {
        let limit = smallest_size_limit(pattern);
        let at = PatternLimits::new(u64::MAX, limit);
        assert_eq!(
            test_pattern(pattern, value, at),
            want,
            "{pattern} at {limit} bytes"
        );
        let under = PatternLimits::new(u64::MAX, limit - 1);
        assert_eq!(
            test_pattern(pattern, value, under),
            PatternOutcome::OverBudget,
            "{pattern} at {} bytes",
            limit - 1
        );
        // Monotone on both sides, not only at the edge.
        for limit in [limit / 2, limit - 2] {
            assert_eq!(
                pattern_cost(pattern, value, limit),
                Err(PatternOutcome::OverBudget)
            );
        }
        for limit in [limit + 1, limit * 2] {
            assert!(pattern_cost(pattern, value, limit).is_ok());
        }
    }
    // A pattern whose translation is the larger: `{0}` compiles to nothing,
    // but a case-folded, negated class is long written out.
    let folded = "(?i:[^\\u00e0-\\u024f]){0}a";
    let limit = smallest_size_limit(folded);
    let plain = smallest_size_limit("(?:[\\u00e0-\\u024f]){0}a");
    assert!(
        limit > plain,
        "{limit} for the folded class, {plain} without folding"
    );
    assert_eq!(
        test_pattern(folded, "a", PatternLimits::new(u64::MAX, limit)),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern(folded, "a", PatternLimits::new(u64::MAX, limit - 1)),
        PatternOutcome::OverBudget
    );
    // So a long pattern of them is refused while it is being translated,
    // before it costs more than the limit.
    let long = "(?i:[^\\u00e0-\\u024f])".repeat(100_000);
    assert_eq!(
        test_pattern(&long, "a", PatternLimits::new(u64::MAX, 1 << 20)),
        PatternOutcome::OverBudget
    );
    // A pattern that expands past any modest limit is refused before matching.
    assert_eq!(
        test_pattern(
            "(?:a{1000}){1000}",
            "a",
            PatternLimits::new(u64::MAX, 1 << 20)
        ),
        PatternOutcome::OverBudget
    );
    assert_eq!(
        test_pattern("a{99999999999}", "a", PatternLimits::new(u64::MAX, ROOMY)),
        PatternOutcome::OverBudget
    );
}

#[test]
fn the_rule_gives_upstreams_message() {
    let limits = PatternLimits::new(1_000_000, ROOMY);
    assert_eq!(
        pattern_rule("", "^a$", limits),
        Ok(None),
        "an empty value passes"
    );
    assert_eq!(pattern_rule("a", "^a$", limits), Ok(None));
    assert_eq!(pattern_rule("b", "^a$", limits), Ok(Some(INVALID_FORMAT)));
    assert_eq!(
        pattern_rule("b", "(?i)a", limits),
        Ok(None),
        "an invalid pattern passes"
    );
    assert_eq!(
        pattern_rule("a1", "^(?=.*[A-Za-z])(?=.*\\d).+$", limits),
        Err(NeedsFallback)
    );
    let tight = PatternLimits::new(1, ROOMY);
    assert_eq!(test_pattern("^a$", "a", tight), PatternOutcome::OverBudget);
    assert_eq!(
        pattern_rule("a", "^a$", tight),
        Ok(Some(INVALID_FORMAT)),
        "over budget shows Invalid format"
    );
}

#[test]
fn a_refused_call_changes_nothing() {
    let limits = PatternLimits::new(200, ROOMY);
    let value = "a".repeat(1_000);
    for _ in 0..3 {
        assert_eq!(
            test_pattern("(a+)+$", &value, limits),
            PatternOutcome::OverBudget
        );
        assert_eq!(test_pattern("^a", "a", limits), PatternOutcome::Matches);
    }
}

#[test]
fn needs_the_fallback_only_for_what_the_linear_engine_cannot_run() {
    let limits = PatternLimits::new(u64::MAX, ROOMY);
    for pattern in [
        "(?=a)",
        "(?!a)",
        "(?<=a)b",
        "(?<!a)b",
        "(a)\\1",
        "\\1(a)",
        "(?<n>a)\\k<n>",
        "(?m:^a)",
        "(?m:a$)",
        "(?=a)*",
    ] {
        assert_eq!(
            test_pattern(pattern, "ab", limits),
            PatternOutcome::NeedsFallback,
            "{pattern}"
        );
    }
    // A multiline group without anchors, and `\2` with one group, need nothing.
    assert_eq!(test_pattern("(?m:a)", "a", limits), PatternOutcome::Matches);
    assert_eq!(
        test_pattern("(a)\\2", "a\u{2}", limits),
        PatternOutcome::Matches
    );
    // Validity comes first: an invalid pattern with lookahead is invalid.
    assert_eq!(
        test_pattern("(?=a", "a", limits),
        PatternOutcome::InvalidPattern
    );
}

#[test]
fn deep_patterns_run_on_a_small_caller_stack() {
    // The compile recurses once per nesting level; the core grows the stack
    // for it (ADR 0002), so a 64 KB thread is enough. Kept in this binary of
    // its own tests, as an overflow aborts the process.
    std::thread::Builder::new()
        .stack_size(64 * 1024)
        .spawn(|| {
            let limits = PatternLimits::new(u64::MAX, ROOMY);
            let deepest = format!("{}a{}", "(?:".repeat(249), ")".repeat(249));
            assert_eq!(test_pattern(&deepest, "a", limits), PatternOutcome::Matches);
            let quantified = format!("{}a{}", "(?:".repeat(124), ")*".repeat(124));
            assert_eq!(
                test_pattern(&quantified, "aa", limits),
                PatternOutcome::Matches
            );
            let too_deep = format!("{}a{}", "(".repeat(100_000), ")".repeat(100_000));
            assert_eq!(
                test_pattern(&too_deep, "a", limits),
                PatternOutcome::OverBudget
            );
        })
        .unwrap()
        .join()
        .expect("the pattern rule panicked");
}

#[test]
fn deep_patterns_compile_on_a_stack_just_above_the_red_zone() {
    // Just above the 128 KiB `stack::low` leaves in place, the core used to
    // compile without growing the stack, and at opt-level 0 the 249-level
    // compile overflowed. The compile now always runs on a fresh segment;
    // this pins that on the threads where the in-place path would have run.
    // check.sh runs it at opt-level 0 too, where frames are largest.
    for kib in [132usize, 136, 160, 192, 256] {
        std::thread::Builder::new()
            .stack_size(kib * 1024)
            .spawn(|| {
                let limits = PatternLimits::new(u64::MAX, ROOMY);
                let deepest = format!("{}a{}", "(?:".repeat(249), ")".repeat(249));
                assert_eq!(test_pattern(&deepest, "a", limits), PatternOutcome::Matches);
                let quantified = format!("{}a{}", "(?:".repeat(124), ")*".repeat(124));
                assert_eq!(
                    test_pattern(&quantified, "aa", limits),
                    PatternOutcome::Matches
                );
                // A folded `a` is a class, one level deeper than a literal.
                let folded = format!("{}a{}", "(?i:".repeat(248), ")".repeat(248));
                assert_eq!(test_pattern(&folded, "A", limits), PatternOutcome::Matches);
            })
            .unwrap()
            .join()
            .unwrap_or_else(|_| panic!("the pattern rule panicked on a {kib} KiB stack"));
    }
}

/// Every compile allocates regex-automata's UTF-8 suffix cache (10,000
/// entries, about 320 KB) whatever the pattern, outside both limits. A shape
/// guard on the bytes this thread asks for, not a snapshot: it catches the
/// fixed cost passing 512 KiB, or the cache going away (under 256 KiB),
/// unnoticed by the docs.
#[test]
fn every_compile_allocates_the_utf8_suffix_cache() {
    let limits = PatternLimits::new(u64::MAX, ROOMY);
    let _ = test_pattern("a", "a", limits);
    let before = test_alloc::allocated_bytes();
    assert_eq!(test_pattern("a", "a", limits), PatternOutcome::Matches);
    let asked = test_alloc::allocated_bytes() - before;
    assert!(
        (256 << 10..512 << 10).contains(&asked),
        "{asked} bytes for `a`"
    );
}

/// #271 review B1's input at the budget's edge: `\B` holds only inside the
/// é, where no match may end, so JavaScript says false. The engine searches
/// once, so the cost is a true bound and the edge is exact here too.
#[test]
fn an_empty_match_inside_a_character_costs_one_pass_at_the_edge() {
    let value = "a-".repeat(10_000) + "a\u{e9}a";
    for pattern in ["\\B", "x|\\B"] {
        let weight = pattern_cost(pattern, "", ROOMY).unwrap();
        let cost = pattern_cost(pattern, &value, ROOMY).unwrap();
        assert_eq!(cost, weight * (value.len() as u64 + 1), "{pattern}");
        assert_eq!(
            test_pattern(pattern, &value, PatternLimits::new(cost, ROOMY)),
            PatternOutcome::NoMatch
        );
        assert_eq!(
            test_pattern(pattern, &value, PatternLimits::new(cost - 1, ROOMY)),
            PatternOutcome::OverBudget
        );
    }
}
