//! The pattern rule's limits (#271): work counted in steps, never in time.
//! The classic freezing patterns cost exactly their NFA's weight times the
//! value's bytes plus one, so their work grows linearly with the value; the
//! step budget and the NFA size limit are each exact at their edge.

use openui_lang::form_rules::{
    INVALID_FORMAT, NoCost, PATTERN_ENTRY_BYTES, PatternLimits, PatternOutcome, pattern_cost,
    pattern_rule, pattern_usage, test_pattern,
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
                    test_pattern(pattern, &value, PatternLimits::new(cost, ROOMY, u64::MAX)),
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
            test_pattern(pattern, value, PatternLimits::new(cost, ROOMY, u64::MAX)),
            want,
            "{pattern} at its cost"
        );
        assert_eq!(
            test_pattern(
                pattern,
                value,
                PatternLimits::new(cost + 1, ROOMY, u64::MAX)
            ),
            want,
            "{pattern} one under"
        );
        assert_eq!(
            test_pattern(
                pattern,
                value,
                PatternLimits::new(cost - 1, ROOMY, u64::MAX)
            ),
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
            Err(NoCost::OverBudget) => refused = mid,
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
        let at = PatternLimits::new(u64::MAX, limit, u64::MAX);
        assert_eq!(
            test_pattern(pattern, value, at),
            want,
            "{pattern} at {limit} bytes"
        );
        let under = PatternLimits::new(u64::MAX, limit - 1, u64::MAX);
        assert_eq!(
            test_pattern(pattern, value, under),
            PatternOutcome::OverBudget,
            "{pattern} at {} bytes",
            limit - 1
        );
        // Monotone on both sides, not only at the edge.
        for limit in [limit / 2, limit - 2] {
            assert_eq!(pattern_cost(pattern, value, limit), Err(NoCost::OverBudget));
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
        test_pattern(folded, "a", PatternLimits::new(u64::MAX, limit, u64::MAX)),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern(
            folded,
            "a",
            PatternLimits::new(u64::MAX, limit - 1, u64::MAX)
        ),
        PatternOutcome::OverBudget
    );
    // So a long pattern of them is refused while it is being translated,
    // before it costs more than the limit.
    let long = "(?i:[^\\u00e0-\\u024f])".repeat(100_000);
    assert_eq!(
        test_pattern(&long, "a", PatternLimits::new(u64::MAX, 1 << 20, u64::MAX)),
        PatternOutcome::OverBudget
    );
    // A pattern that expands past any modest limit is refused before matching.
    assert_eq!(
        test_pattern(
            "(?:a{1000}){1000}",
            "a",
            PatternLimits::new(u64::MAX, 1 << 20, u64::MAX)
        ),
        PatternOutcome::OverBudget
    );
    assert_eq!(
        test_pattern(
            "a{99999999999}",
            "a",
            PatternLimits::new(u64::MAX, ROOMY, u64::MAX)
        ),
        PatternOutcome::OverBudget
    );
}

#[test]
fn the_rule_gives_upstreams_message() {
    let limits = PatternLimits::new(1_000_000, ROOMY, u64::MAX);
    assert_eq!(
        pattern_rule("", "^a$", limits),
        None,
        "an empty value passes"
    );
    assert_eq!(pattern_rule("a", "^a$", limits), None);
    assert_eq!(pattern_rule("b", "^a$", limits), Some(INVALID_FORMAT));
    assert_eq!(
        pattern_rule("b", "(?i)a", limits),
        None,
        "an invalid pattern passes"
    );
    // The recorded password pattern, on the counted matcher.
    assert_eq!(pattern_rule("a1", PASSWORD, limits), None);
    assert_eq!(pattern_rule("ab", PASSWORD, limits), Some(INVALID_FORMAT));
    let tight = PatternLimits::new(1, ROOMY, u64::MAX);
    assert_eq!(test_pattern("^a$", "a", tight), PatternOutcome::OverBudget);
    assert_eq!(
        pattern_rule("a", "^a$", tight),
        Some(INVALID_FORMAT),
        "over budget shows Invalid format"
    );
    assert_eq!(
        pattern_rule("a1", PASSWORD, tight),
        Some(INVALID_FORMAT),
        "over budget on the counted matcher too"
    );
    let no_pushes = PatternLimits::new(u64::MAX, ROOMY, 1);
    assert_eq!(
        pattern_rule("a1", PASSWORD, no_pushes),
        Some(INVALID_FORMAT),
        "and over the push cap"
    );
}

#[test]
fn a_refused_call_changes_nothing() {
    let limits = PatternLimits::new(200, ROOMY, u64::MAX);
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
fn the_counted_matcher_runs_only_what_the_linear_engine_cannot() {
    let limits = PatternLimits::new(u64::MAX, ROOMY, u64::MAX);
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
            pattern_cost(pattern, "ab", ROOMY),
            Err(NoCost::Counted),
            "{pattern}"
        );
        let (_, used) = pattern_usage(pattern, "ab", limits);
        assert!(used.pushes > 0, "{pattern} ran on the linear engine");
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
            let limits = PatternLimits::new(u64::MAX, ROOMY, u64::MAX);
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
                let limits = PatternLimits::new(u64::MAX, ROOMY, u64::MAX);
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
    let limits = PatternLimits::new(u64::MAX, ROOMY, u64::MAX);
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
            test_pattern(pattern, &value, PatternLimits::new(cost, ROOMY, u64::MAX)),
            PatternOutcome::NoMatch
        );
        assert_eq!(
            test_pattern(
                pattern,
                &value,
                PatternLimits::new(cost - 1, ROOMY, u64::MAX)
            ),
            PatternOutcome::OverBudget
        );
    }
}

// The counted matcher (#272): lookaround, backreferences and multiline
// anchors, every instruction a step, memory bounded by the push cap.

/// Limits no case below comes near, for the tests about results.
fn unbounded() -> PatternLimits {
    PatternLimits::new(u64::MAX, ROOMY, u64::MAX)
}

/// The recorded model pattern that needs the counted matcher.
const PASSWORD: &str = "^(?=.*[A-Za-z])(?=.*\\d).+$";

#[test]
fn the_counted_matcher_answers_what_the_linear_engine_cannot() {
    use PatternOutcome::{Matches, NoMatch};
    let cases = [
        (PASSWORD, "abc1", Matches),
        (PASSWORD, "1a", Matches),
        (PASSWORD, "abc", NoMatch),
        (PASSWORD, "123", NoMatch),
        (PASSWORD, "a\n1", NoMatch),
        (PASSWORD, "\u{e9}1", NoMatch),
        (PASSWORD, "\u{1F600}1a", Matches),
        // A capture is forgotten at the start of each repetition.
        ("^(?:(a)|b\\1)+$", "ab", Matches),
        ("^(?:(a)|b)+\\1$", "aba", NoMatch),
        // A backreference to a group that isn't set matches empty.
        ("(a)?b\\1", "b", Matches),
        ("\\1(a)", "a", Matches),
        ("(a\\1)", "a", Matches),
        ("(?:(?<n>x)|y)\\k<n>z", "yz", Matches),
        // A lookbehind is matched right to left.
        ("(?<=\\1(a))b", "ab", NoMatch),
        ("(?<=(a)\\1)b", "ab", Matches),
        ("(?<=^(\\d+)(\\d+))x\\1$", "1053x1", Matches),
        ("(?<=^(\\d+)(\\d+))x\\1$", "1053x105", NoMatch),
        ("(?<=\\ud83d)\\ude00", "\u{1F600}", Matches),
        ("(?<!a)b", "ab", NoMatch),
        ("(?<!a)b", "cb", Matches),
        // Case-insensitive backreferences use non-Unicode Canonicalize.
        ("(?i:(\u{e9})\\1)", "\u{e9}\u{c9}", Matches),
        ("(?i:(\u{17f})\\1)", "\u{17f}S", NoMatch),
        ("(a)(?i:\\1)", "aA", Matches),
        ("(?i:(a))\\1", "aA", NoMatch),
        // Quantified lookahead (Annex B).
        ("(?=a)*b", "b", Matches),
        ("^(?:(?=a)a)+$", "aaa", Matches),
        ("(?!a)+b", "ab", Matches),
        // Multiline anchors, named and duplicate-named references.
        ("(?m:^b)", "a\nb", Matches),
        ("(?m:a$)", "a\nb", Matches),
        ("(?m:^b)", "ab", NoMatch),
        ("(?<n>a)\\k<n>", "aa", Matches),
        ("(?:(?<a>x)|(?<a>y))\\k<a>", "yy", Matches),
        ("(?:(?<a>x)|(?<a>y))\\k<a>", "xy", NoMatch),
        // A lazy count is kept: the lookahead sees the shortest capture first.
        ("^(?=(a+?))\\1b", "aab", NoMatch),
        ("^(?=(a+))\\1b", "aab", Matches),
    ];
    for (pattern, value, want) in cases {
        assert_eq!(
            test_pattern(pattern, value, unbounded()),
            want,
            "{pattern:?} on {value:?}"
        );
    }
}

/// The addendum's pattern that did work fancy-regex never counted: one
/// lookahead per repetition, each scanning to the end of the value.
const QUADRATIC: &str = "^(?:a(?=[a-z]*$))*$";

#[test]
fn every_instruction_counts_inside_a_lookaround_too() {
    let steps = |n: usize| {
        let (outcome, used) = pattern_usage(QUADRATIC, &"a".repeat(n), unbounded());
        assert_eq!(outcome, PatternOutcome::Matches, "n={n}");
        used.steps
    };
    // The lookahead's scans are counted, so the steps grow as n².
    let (small, large) = (steps(100), steps(1_000));
    assert!(
        large > 90 * small,
        "{small} steps at 100 units, {large} at 1,000"
    );
    // At its edge: the steps it used give the answer, one fewer refuses.
    for n in [1, 10, 300] {
        let value = "a".repeat(n);
        let used = steps(n);
        let at = PatternLimits::new(used, ROOMY, u64::MAX);
        assert_eq!(test_pattern(QUADRATIC, &value, at), PatternOutcome::Matches);
        let under = PatternLimits::new(used - 1, ROOMY, u64::MAX);
        assert_eq!(
            test_pattern(QUADRATIC, &value, under),
            PatternOutcome::OverBudget
        );
    }
    // 10,000 units can't hide inside a million steps; the step that went
    // over is counted.
    let million = PatternLimits::new(1_000_000, ROOMY, u64::MAX);
    let (outcome, used) = pattern_usage(QUADRATIC, &"a".repeat(10_000), million);
    assert_eq!(outcome, PatternOutcome::OverBudget);
    assert_eq!(used.steps, 1_000_001);
}

/// Counted-matcher cases for the edge tests: pattern, value, outcome.
const COUNTED: &[(&str, &str, PatternOutcome)] = &[
    (PASSWORD, "pass word 9", PatternOutcome::Matches),
    (PASSWORD, "password", PatternOutcome::NoMatch),
    ("^(a+)+\\1?$", "aaaaaaaaaaaa!", PatternOutcome::NoMatch),
    ("^(?:(a)|b\\1)+$", "abababab", PatternOutcome::Matches),
    ("(?<=(a)\\1)b", "xxab", PatternOutcome::Matches),
    ("(?=(a+))a*b\\1", "baaabac", PatternOutcome::Matches),
    (
        "(?!x)(?i:(\u{e9})\\1)",
        "e\u{e9}\u{c9}",
        PatternOutcome::Matches,
    ),
    (QUADRATIC, "aaaaaaaaaa", PatternOutcome::Matches),
];

#[test]
fn the_counted_step_budget_is_exact_at_its_edge() {
    for &(pattern, value, want) in COUNTED {
        let (outcome, used) = pattern_usage(pattern, value, unbounded());
        assert_eq!(outcome, want, "{pattern:?} on {value:?}");
        let at = PatternLimits::new(used.steps, ROOMY, u64::MAX);
        assert_eq!(
            pattern_usage(pattern, value, at),
            (want, used),
            "{pattern:?}"
        );
        let under = PatternLimits::new(used.steps - 1, ROOMY, u64::MAX);
        assert_eq!(
            test_pattern(pattern, value, under),
            PatternOutcome::OverBudget,
            "{pattern:?} one step under"
        );
    }
}

#[test]
fn the_push_cap_is_exact_at_its_edge() {
    for &(pattern, value, want) in COUNTED {
        let (_, used) = pattern_usage(pattern, value, unbounded());
        assert!(used.pushes > 0, "{pattern:?} pushed nothing");
        let at = PatternLimits::new(u64::MAX, ROOMY, used.pushes);
        assert_eq!(
            pattern_usage(pattern, value, at),
            (want, used),
            "{pattern:?}"
        );
        let under = PatternLimits::new(u64::MAX, ROOMY, used.pushes - 1);
        assert_eq!(
            test_pattern(pattern, value, under),
            PatternOutcome::OverBudget,
            "{pattern:?} one push under"
        );
    }
    // The two limits are separate: a roomy budget doesn't lift the cap.
    let value = "a".repeat(10_000) + "1";
    let (_, used) = pattern_usage(PASSWORD, &value, unbounded());
    assert!(used.pushes > 10_000, "{} pushes", used.pushes);
    let capped = PatternLimits::new(u64::MAX, ROOMY, 1_000);
    assert_eq!(
        test_pattern(PASSWORD, &value, capped),
        PatternOutcome::OverBudget
    );
}

#[test]
fn the_push_cap_bounds_the_counted_matchers_memory() {
    let value = "a".repeat(100_000) + "1";
    let cap = 1_000u64;
    let limits = PatternLimits::new(u64::MAX, ROOMY, cap);
    let _ = test_pattern(PASSWORD, "a1", limits);
    // This thread's live bytes: the peak starts from them.
    test_alloc::reset_peak();
    let before = test_alloc::peak();
    assert_eq!(
        test_pattern(PASSWORD, &value, limits),
        PatternOutcome::OverBudget
    );
    let peak = test_alloc::peak().saturating_sub(before);
    // The value's units, the program, and at most `cap` entries.
    let bound = 2 * value.len() + cap as usize * PATTERN_ENTRY_BYTES + (64 << 10);
    assert!(peak <= bound, "{peak} bytes at the peak, bound {bound}");
    // Uncapped, the same match holds far more.
    test_alloc::reset_peak();
    assert_eq!(
        test_pattern(PASSWORD, &value, unbounded()),
        PatternOutcome::Matches
    );
    let uncapped = test_alloc::peak().saturating_sub(before);
    assert!(uncapped > 4 * bound, "{uncapped} bytes uncapped");
}

#[test]
fn backtracking_on_a_backreference_stops_at_the_budget() {
    // `^(a+)+\1?$` backtracks exponentially, in JavaScript too.
    let limits = PatternLimits::new(1_000_000, ROOMY, u64::MAX);
    let value = "a".repeat(30) + "!";
    let (outcome, used) = pattern_usage("^(a+)+\\1?$", &value, limits);
    assert_eq!(outcome, PatternOutcome::OverBudget);
    assert_eq!(used.steps, 1_000_001);
}

#[test]
fn deep_patterns_need_no_native_stack_in_the_counted_matcher() {
    // Parsing, building, compiling and matching all keep their own stacks,
    // so a pattern nested far deeper than the linear engine's 250 levels
    // runs on a 64 KiB thread. check.sh runs it at opt-level 0 too.
    std::thread::Builder::new()
        .stack_size(64 * 1024)
        .spawn(|| {
            let n = 100_000;
            // Room for 100,000 nodes: the size limit charges each its program.
            let deep = PatternLimits::new(u64::MAX, 1 << 30, u64::MAX);
            let looks = format!("{}a{}", "(?=".repeat(n), ")".repeat(n));
            assert_eq!(test_pattern(&looks, "a", deep), PatternOutcome::Matches);
            let groups = format!("{}a{}\\1", "(".repeat(n), ")".repeat(n));
            assert_eq!(test_pattern(&groups, "aa", deep), PatternOutcome::Matches);
            let behind = format!("{}a{}b", "(?<=".repeat(n), ")".repeat(n));
            assert_eq!(test_pattern(&behind, "ab", deep), PatternOutcome::Matches);
            let repeats = format!("{}(?=a)a{}", "(?:".repeat(n), ")?".repeat(n));
            assert_eq!(test_pattern(&repeats, "a", deep), PatternOutcome::Matches);
        })
        .unwrap()
        .join()
        .expect("the counted matcher panicked");
}

#[test]
fn the_counted_matchers_tree_is_held_to_the_size_limit() {
    // Each case-folded class is a large set: past the size limit the tree
    // is refused while it is being built.
    let long = format!("(?=a){}", "(?i:[^\\u00e0-\\u024f])".repeat(100_000));
    assert_eq!(
        test_pattern(&long, "a", PatternLimits::new(u64::MAX, 1 << 20, u64::MAX)),
        PatternOutcome::OverBudget
    );
    // And exactly at its edge, found by bisection.
    let pattern = "(?=a)(?i:[^\\u00e0-\\u024f])\\w";
    let fits = |limit: usize| {
        test_pattern(pattern, "a!", PatternLimits::new(u64::MAX, limit, u64::MAX))
            != PatternOutcome::OverBudget
    };
    let (mut refused, mut fit) = (0usize, ROOMY);
    while fit - refused > 1 {
        let mid = refused + (fit - refused) / 2;
        if fits(mid) { fit = mid } else { refused = mid }
    }
    assert_eq!(
        test_pattern(pattern, "a!", PatternLimits::new(u64::MAX, fit, u64::MAX)),
        PatternOutcome::NoMatch
    );
    assert_eq!(
        test_pattern(
            pattern,
            "a!",
            PatternLimits::new(u64::MAX, fit - 1, u64::MAX)
        ),
        PatternOutcome::OverBudget
    );
}

/// `(?:(?<a>…)|(?<a>…)|…)??(?:\k<a>x)*$`: a reference to a name `groups`
/// groups bear (ES2025 lets a name repeat in different alternatives).
fn repeated_name(groups: usize, body: &str) -> String {
    let names = vec![format!("(?<a>{body})"); groups].join("|");
    format!("(?:{names})??(?:\\k<a>x)*$")
}

/// Review #478 B1: the reference looked at every group bearing the name in
/// one step. It now reads one register, the last of them to close, so the
/// steps are the same however many groups bear the name, and the step budget
/// stops it after as much work.
#[test]
fn a_reference_to_a_repeated_name_costs_what_a_single_name_costs() {
    let value = "x".repeat(1_000);
    let (_, one) = pattern_usage(&repeated_name(1, ""), &value, unbounded());
    for groups in [2, 700] {
        let (outcome, used) = pattern_usage(&repeated_name(groups, ""), &value, unbounded());
        assert_eq!(outcome, PatternOutcome::Matches);
        assert_eq!(used.steps, one.steps, "{groups} groups named a");
    }
    // The review's first reproducer: at 64 KiB its 700 groups are now over
    // the size limit before any step; with room, the budget stops it.
    let value = "x".repeat(200_000);
    let small = PatternLimits::new(1_000_000, 64 << 10, 1_000_000);
    assert_eq!(
        pattern_usage(&repeated_name(700, ""), &value, small),
        (PatternOutcome::OverBudget, Default::default())
    );
    let limits = PatternLimits::new(1_000_000, 16 << 20, 1_000_000);
    let (outcome, used) = pattern_usage(&repeated_name(700, ""), &value, limits);
    assert_eq!(outcome, PatternOutcome::OverBudget);
    assert_eq!(used.steps, 1_000_001);
    // Which group the reference reads: the one of that name that matched.
    use PatternOutcome::{Matches, NoMatch};
    for (pattern, value, want) in [
        ("^(?:(?:(?<a>x)|(?<a>y))\\k<a>)+$", "xxyy", Matches),
        ("^(?:(?:(?<a>x)|(?<a>y))\\k<a>)+$", "xxyx", NoMatch),
        ("^(?:(?<a>x)|(?<a>y))+\\k<a>$", "xyy", Matches),
        ("^(?:(?<a>x)|(?<a>y))+\\k<a>$", "xyx", NoMatch),
        ("^(?:(?<a>x)|y(?<a>z)?)\\k<a>$", "y", Matches),
    ] {
        assert_eq!(
            test_pattern(pattern, value, unbounded()),
            want,
            "{pattern:?} on {value:?}"
        );
    }
}

/// Review #478 B1 and F1: the size limit holds what the compile builds as
/// well as the tree, so these are refused before compiling or matching.
#[test]
fn the_size_limit_holds_the_compiled_program() {
    // 10,000 groups named a and 10,000 references to a: each reference used
    // to copy the whole list of groups (400 MB).
    let names = vec!["(?<a>x)"; 10_000].join("|");
    let pattern = format!("(?:{names}){}", "\\k<a>".repeat(10_000));
    let limits = PatternLimits::new(1_000, 4 << 20, u64::MAX);
    assert_eq!(
        pattern_usage(&pattern, "x", limits),
        (PatternOutcome::OverBudget, Default::default()),
        "refused by the size limit, before any step"
    );
    // Many small terms: their instructions, registers and compile tasks count.
    let stars = format!("(?=){}", "a*".repeat(200_000));
    let limits = PatternLimits::new(u64::MAX, 30 << 20, u64::MAX);
    assert_eq!(
        pattern_usage(&stars, "a", limits),
        (PatternOutcome::OverBudget, Default::default())
    );
    // The recorded password pattern still fits well inside 64 KiB.
    let fits = |limit: usize| {
        test_pattern(
            PASSWORD,
            "a1",
            PatternLimits::new(u64::MAX, limit, u64::MAX),
        ) == PatternOutcome::Matches
    };
    let (mut refused, mut fit) = (0usize, 64 << 10);
    assert!(fits(fit));
    while fit - refused > 1 {
        let mid = refused + (fit - refused) / 2;
        if fits(mid) { fit = mid } else { refused = mid }
    }
    eprintln!("the password pattern needs a size limit of {fit} bytes");
    assert!(fit < 16 << 10, "{fit} bytes for the password pattern");
}

/// Review #478 F4, recorded in CONFORMANCE.md: 2^64 − 1 empty repetitions
/// are past any budget here, where V8 says true and JavaScriptCore throws.
#[test]
fn a_count_past_any_budget_is_over_budget() {
    let limits = PatternLimits::new(1_000_000, ROOMY, u64::MAX);
    assert_eq!(
        test_pattern("(?=)(?:){18446744073709551615}", "", limits),
        PatternOutcome::OverBudget
    );
}
