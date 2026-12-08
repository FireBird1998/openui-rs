//! The pattern rule (#271, #272): any pattern on any value goes through the
//! parser, the translator and the linear engine, or the parser and the
//! counted matcher, and through the counted matcher alone. The input is the
//! pattern, a zero byte, and the value.
//!
//! Besides not panicking and finishing under the caps:
//! - **No budget overrun.** A match counts at most one step past its budget
//!   (the one that went over) and holds no more entries than its push cap.
//! - **Exact edges.** With the budget, or the push cap, set to exactly what a
//!   match used, it gives the same answer; one less gives `OverBudget`.
//! - **The engines agree.** Where both answer, the counted matcher alone
//!   gives what the core gives, and a pattern is invalid for both or neither.
//!
//!   cargo +nightly fuzz run -s none pattern
#![no_main]

use libfuzzer_sys::fuzz_target;
use openui_lang::form_rules::{
    counted_pattern_usage, pattern_usage, PatternLimits, PatternOutcome, PatternUsage,
};

/// Small limits, so the target reaches them often: a little work, a small
/// pattern and a short stack.
const STEPS: u64 = 200_000;
const BYTES: usize = 64 << 10;
const PUSHES: u64 = 10_000;

fn within(used: PatternUsage) {
    assert!(
        used.steps <= STEPS + 1 && used.pushes <= PUSHES,
        "past its limits: {used:?}"
    );
}

fn answered(outcome: PatternOutcome) -> bool {
    matches!(outcome, PatternOutcome::Matches | PatternOutcome::NoMatch)
}

/// Run `run` at exactly what it used, then one step and one push under.
fn edges(
    run: impl Fn(PatternLimits) -> (PatternOutcome, PatternUsage),
    outcome: PatternOutcome,
    used: PatternUsage,
) {
    if !answered(outcome) {
        return;
    }
    let exact = PatternLimits::new(used.steps, BYTES, used.pushes.max(1));
    assert_eq!(run(exact), (outcome, used), "at exactly what it used");
    let fewer_steps = PatternLimits::new(used.steps - 1, BYTES, PUSHES);
    assert_eq!(
        run(fewer_steps).0,
        PatternOutcome::OverBudget,
        "one step under"
    );
    if used.pushes > 0 {
        let fewer_pushes = PatternLimits::new(STEPS, BYTES, used.pushes - 1);
        assert_eq!(
            run(fewer_pushes).0,
            PatternOutcome::OverBudget,
            "one push under"
        );
    }
}

fuzz_target!(|data: &[u8]| {
    let Ok(text) = std::str::from_utf8(data) else {
        return;
    };
    let (pattern, value) = text.split_once('\0').unwrap_or((text, ""));
    let limits = PatternLimits::new(STEPS, BYTES, PUSHES);

    let (outcome, used) = pattern_usage(pattern, value, limits);
    within(used);
    edges(
        |limits| pattern_usage(pattern, value, limits),
        outcome,
        used,
    );

    let (alone, alone_used) = counted_pattern_usage(pattern, value, limits);
    within(alone_used);
    edges(
        |limits| counted_pattern_usage(pattern, value, limits),
        alone,
        alone_used,
    );

    if answered(outcome) && answered(alone) {
        assert_eq!(outcome, alone, "the engines disagree");
    }
    assert_eq!(
        outcome == PatternOutcome::InvalidPattern,
        alone == PatternOutcome::InvalidPattern,
        "the engines disagree on validity"
    );
});
