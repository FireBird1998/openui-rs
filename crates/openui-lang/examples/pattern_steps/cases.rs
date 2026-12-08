//! The counted matcher's measurement cases (#272), shared by the native
//! table (`main.rs`) and the WebAssembly build (scripts/pattern-steps-web/).
//!
//! Each case is a pattern the counted matcher runs and a value of `n` units.
//! [`size`] doubles `n` while the match finishes within the target steps, so
//! the timed run is as long as the target allows; a case that is over the
//! target at every size (exponential backtracking) is timed to `OverBudget`.

use openui_lang::form_rules::{PatternLimits, PatternOutcome, PatternUsage, pattern_usage};

/// The size limit the maintainer chose for the linear engine (#253), 64 KiB.
pub const NFA_BYTES: usize = 64 << 10;

/// The largest value [`size`] tries: 2^22 units.
const MOST: usize = 1 << 22;

pub struct Case {
    pub label: &'static str,
    pub pattern: String,
    pub value: fn(usize) -> String,
}

/// A class of every other unit from `first` to `last`, as JavaScript writes it.
fn every_other(first: u32, last: u32) -> String {
    let mut class = String::from("[");
    for unit in (first..=last).step_by(2) {
        class.push_str(&format!("\\u{unit:04x}"));
    }
    class.push(']');
    class
}

pub fn cases() -> Vec<Case> {
    vec![
        Case {
            label: "recorded password, matches",
            pattern: "^(?=.*[A-Za-z])(?=.*\\d).+$".into(),
            value: |n| "a".repeat(n) + "1",
        },
        Case {
            label: "recorded password, no digit",
            pattern: "^(?=.*[A-Za-z])(?=.*\\d).+$".into(),
            value: |n| "a".repeat(n),
        },
        Case {
            label: "recorded password, line break first",
            pattern: "^(?=.*[A-Za-z])(?=.*\\d).+$".into(),
            value: |n| "\n".to_string() + &"a1".repeat(n),
        },
        Case {
            label: "addendum: lookahead per repetition",
            pattern: "^(?:a(?=[a-z]*$))*$".into(),
            value: |n| "a".repeat(n),
        },
        Case {
            label: "exponential backreference",
            pattern: "^(a+)+\\1?$".into(),
            value: |n| "a".repeat(n) + "!",
        },
        Case {
            label: "capture reset per repetition",
            pattern: "^(?:(a)|b\\1)+$".into(),
            value: |n| "ab".repeat(n) + "!",
        },
        Case {
            label: "ten groups forgotten per repetition",
            pattern: "^(?:(a)(b)(c)(d)(e)(f)(g)(h)(i)(j))*$".into(),
            value: |n| "abcdefghij".repeat(n) + "!",
        },
        Case {
            label: "lookbehind per position",
            pattern: "(?<=(\\w+))\\1x".into(),
            value: |n| "a".repeat(n),
        },
        Case {
            label: "case-insensitive backreference",
            pattern: "^(?i:(\\w+)\\1)$".into(),
            value: |n| "\u{e9}".repeat(n) + &"\u{c9}".repeat(n) + "!",
        },
        Case {
            label: "backreference compare",
            pattern: "^(.*)\\1$".into(),
            value: |n| "a".repeat(2 * n) + "b",
        },
        Case {
            label: "negative lookahead per unit",
            pattern: "^(?:(?!ab).)*$".into(),
            value: |n| "a".repeat(n) + "\n",
        },
        Case {
            label: "multiline anchors",
            pattern: "(?m:^a$)".into(),
            value: |n| "b\n".repeat(n),
        },
        Case {
            label: "wide class (8,192 ranges), binary search",
            pattern: format!("(?=){}*$", every_other(0x100, 0x40FF)),
            value: |n| "\u{40FE}".repeat(n) + "!",
        },
        Case {
            label: "nested lookarounds",
            pattern: "^(?:(?=(?!(?<=b)a)\\w)(?<!c).)*$".into(),
            value: |n| "a".repeat(n) + "\n",
        },
    ]
}

/// The largest `n` whose match finishes within `target` steps (or, if none
/// does, the smallest tried), found by doubling.
pub fn size(case: &Case, target: u64) -> usize {
    let limits = PatternLimits::new(target, NFA_BYTES, u64::MAX);
    let mut n = 1;
    let mut fits = None;
    while n <= MOST {
        let (outcome, _) = pattern_usage(&case.pattern, &(case.value)(n), limits);
        if outcome == PatternOutcome::OverBudget {
            break;
        }
        fits = Some(n);
        n *= 2;
    }
    fits.unwrap_or(1)
}

/// One timed call: the whole `test_pattern` (parse, compile, transcode,
/// match) with the budget at `target` and no push cap.
pub fn run(pattern: &str, value: &str, target: u64) -> (PatternOutcome, PatternUsage) {
    pattern_usage(
        pattern,
        value,
        PatternLimits::new(target, NFA_BYTES, u64::MAX),
    )
}
