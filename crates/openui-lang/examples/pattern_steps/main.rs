//! Time and memory per counted step of the pattern rule's counted matcher
//! (#272), for choosing its step budget and push cap. Not a test: it prints
//! tables. Run it in a release build (the workspace's release profile has
//! LTO):
//!
//!   cargo run --release -p openui-lang --features form-rules --example pattern_steps
//!
//! The same cases run in WebAssembly through scripts/pattern-steps-web/.
//! Each row is one adversarial pattern on a
//! value sized so the match takes close to `TARGET` steps (see `cases.rs`),
//! timed as a whole `test_pattern` call with the budget at `TARGET` and no
//! push cap. Memory is the most entries the backtracking stack held (16 bytes
//! each on a 64-bit target) and the call's heap peak above what was live
//! before it. It times only while the 1-minute load average is under 8 where
//! `sysctl` can read it, and prints the load next to each row.

mod cases;

use std::time::{Duration, Instant};

use cases::{NFA_BYTES, cases, run, size};
use openui_lang::form_rules::{
    PATTERN_ENTRY_BYTES, PatternLimits, PatternOutcome, pattern_usage, test_pattern,
};

#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(4 << 30);

const RUNS: usize = 7;

/// One load reading, if this platform can give it (`sysctl -n vm.loadavg`).
fn load() -> Option<f64> {
    let out = std::process::Command::new("sysctl")
        .args(["-n", "vm.loadavg"])
        .output()
        .ok()?;
    let text = String::from_utf8(out.stdout).ok()?;
    text.trim_matches(|c: char| c == '{' || c == '}' || c.is_whitespace())
        .split_whitespace()
        .next()?
        .parse()
        .ok()
}

/// Wait (up to ten minutes) for the load to fall under 8; give the reading.
fn quiet() -> Option<f64> {
    let deadline = Instant::now() + Duration::from_secs(600);
    loop {
        match load() {
            Some(l) if l >= 8.0 && Instant::now() < deadline => {
                std::thread::sleep(Duration::from_secs(10))
            }
            other => return other,
        }
    }
}

fn main() {
    for target in [1_000_000u64, 10_000_000] {
        println!();
        println!("Budget {target} steps, size limit {NFA_BYTES} bytes, no push cap:");
        println!();
        println!(
            "| Case | Units | Outcome | Steps | Best | Median | ns per step (best / median) | Most entries | Entry bytes per step | Heap peak | 1-min load |"
        );
        println!("|---|---:|---|---:|---:|---:|---:|---:|---:|---:|---:|");
        for case in cases() {
            let n = size(&case, target);
            let value = (case.value)(n);
            let units = value.encode_utf16().count();
            let load = quiet();
            let mut last = None;
            let mut peak = 0;
            let mut times: Vec<f64> = (0..RUNS)
                .map(|_| {
                    test_alloc::reset_peak();
                    let before = test_alloc::peak();
                    let start = Instant::now();
                    let result = run(&case.pattern, &value, target);
                    let elapsed = start.elapsed().as_secs_f64();
                    peak = peak.max(test_alloc::peak() - before);
                    last = Some(result);
                    elapsed
                })
                .collect();
            times.sort_by(f64::total_cmp);
            let (outcome, used) = last.unwrap();
            let (best, median) = (times[0], times[RUNS / 2]);
            let entries = used.pushes as f64 * PATTERN_ENTRY_BYTES as f64;
            println!(
                "| {} | {units} | {outcome:?} | {} | {:.2} ms | {:.2} ms | {:.2} / {:.2} | {} | {:.2} | {} KiB | {} |",
                case.label,
                used.steps,
                best * 1e3,
                median * 1e3,
                best * 1e9 / used.steps as f64,
                median * 1e9 / used.steps as f64,
                used.pushes,
                entries / used.steps as f64,
                peak >> 10,
                load.map_or("n/a".into(), |l| format!("{l:.2}")),
            );
        }
    }
    password_table();
    compile_table();
}

/// The recorded password pattern on values of ordinary lengths: the steps
/// and entries it needs, so the budget and the cap can be read as lengths.
fn password_table() {
    const PASSWORD: &str = "^(?=.*[A-Za-z])(?=.*\\d).+$";
    let unbounded = PatternLimits::new(u64::MAX, NFA_BYTES, u64::MAX);
    println!();
    println!("The recorded password pattern `{PASSWORD}`:");
    println!();
    println!("| Value | Units | Outcome | Steps | Most entries |");
    println!("|---|---:|---|---:|---:|");
    for n in [8usize, 64, 1_000, 10_000, 100_000] {
        for (label, value) in [
            ("letters then a digit", "a".repeat(n - 1) + "1"),
            ("a digit then letters", "1".to_string() + &"a".repeat(n - 1)),
            ("letters only", "a".repeat(n)),
        ] {
            let (outcome, used) = pattern_usage(PASSWORD, &value, unbounded);
            println!(
                "| {label} | {n} | {outcome:?} | {} | {} |",
                used.steps, used.pushes
            );
        }
    }
    // The longest value within each budget and cap, letters then a digit.
    println!();
    println!("| Budget (steps) | Push cap | Longest `a…a1` that answers |");
    println!("|---:|---:|---:|");
    for (steps, pushes) in [
        (1_000_000u64, u64::MAX),
        (4_000_000, u64::MAX),
        (u64::MAX, 10_000),
        (u64::MAX, 100_000),
    ] {
        let limits = PatternLimits::new(steps, NFA_BYTES, pushes);
        let answers = |n: usize| {
            test_pattern(PASSWORD, &("a".repeat(n) + "1"), limits) != PatternOutcome::OverBudget
        };
        let (mut lo, mut hi) = (0usize, 1usize);
        while answers(hi) {
            lo = hi;
            hi *= 2;
        }
        while hi - lo > 1 {
            let mid = lo + (hi - lo) / 2;
            if answers(mid) { lo = mid } else { hi = mid }
        }
        let show = |v: u64| {
            if v == u64::MAX {
                "none".to_string()
            } else {
                v.to_string()
            }
        };
        println!("| {} | {} | {} units |", show(steps), show(pushes), lo + 1);
    }
}

/// What the counted matcher's compile costs at the size limit: the largest
/// pattern of a family that fits, and one far over it, timed until compiled
/// or refused. The compile isn't counted in steps; the size limit bounds it.
fn compile_table() {
    println!();
    println!("| Size limit | Pattern | Outcome | Best | Median |");
    println!("|---:|---|---|---:|---:|");
    let folded = "(?i:[^\\u00e0-\\u024f])";
    for limit in [NFA_BYTES, 1 << 20] {
        let limits = PatternLimits::new(u64::MAX, limit, u64::MAX);
        let fits = |k: usize| {
            test_pattern(&format!("(?=a){}", folded.repeat(k)), "a", limits)
                != PatternOutcome::OverBudget
        };
        let (mut lo, mut hi) = (0usize, 1usize);
        while fits(hi) {
            lo = hi;
            hi *= 2;
        }
        while hi - lo > 1 {
            let mid = lo + (hi - lo) / 2;
            if fits(mid) { lo = mid } else { hi = mid }
        }
        for (k, label) in [(lo, "largest that fits"), (1_000_000, "1,000,000")] {
            let pattern = format!("(?=a){}", folded.repeat(k));
            let mut outcome = PatternOutcome::OverBudget;
            let mut times: Vec<f64> = (0..RUNS)
                .map(|_| {
                    let start = Instant::now();
                    outcome = test_pattern(&pattern, "a", limits);
                    start.elapsed().as_secs_f64()
                })
                .collect();
            times.sort_by(f64::total_cmp);
            println!(
                "| {} KiB | `(?=a)` + `{folded}` × {k} ({label}) | {outcome:?} | {:.2} ms | {:.2} ms |",
                limit >> 10,
                times[0] * 1e3,
                times[RUNS / 2] * 1e3,
            );
        }
    }
}
