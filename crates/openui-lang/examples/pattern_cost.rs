//! Time per counted transition·byte of the pattern rule's linear engine
//! (#271), for choosing its step budget and NFA size limit. Not a test: it
//! prints a table. Run it in a release build (the workspace's release
//! profile has LTO):
//!
//!   cargo run --release -p openui-lang --features form-rules --example pattern_cost
//!
//! Each row is one adversarial pattern and value, sized so its cost is about
//! `TARGET` steps, timed as a whole `test_pattern` call (translate, compile,
//! transcode, match) with the budget set to exactly its cost. It times only
//! while the 1-minute load average is under 8 where `sysctl` can read it,
//! waiting for it to fall, and prints the load next to each row.

use std::time::{Duration, Instant};

use openui_lang::form_rules::{PatternLimits, PatternOutcome, pattern_cost, test_pattern};

const TARGET: u64 = 20_000_000;
const NFA_BYTES: usize = 64 << 20;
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

/// A JavaScript class of every other unit from `first` to `last`.
fn every_other(first: u32, last: u32) -> String {
    let mut class = String::from("[");
    for unit in (first..=last).step_by(2) {
        class.push_str(&format!("\\u{unit:04x}"));
    }
    class.push(']');
    class
}

fn main() {
    let lone = |unit: u32| char::from_u32(0x10_F800 + unit - 0xD800).unwrap();
    let rows: Vec<(String, String, char)> = vec![
        ("(?:~?){200}$".into(), "1-byte units".into(), 'a'),
        (
            format!("(?:{}?){{200}}$", every_other(0x20, 0x7E)),
            "1-byte units".into(),
            'a',
        ),
        (
            format!("(?:{}?){{200}}$", every_other(0x80, 0x7FF)),
            "2-byte units".into(),
            '\u{7FE}',
        ),
        (
            format!("(?:{}?){{100}}$", every_other(0x800, 0xFFF)),
            "3-byte units".into(),
            '\u{FFE}',
        ),
        (
            format!("(?:{}?){{100}}$", every_other(0xD800, 0xDBFF)),
            "4-byte stand-ins".into(),
            lone(0xDBFE),
        ),
        (
            "^(?:[\\u0000-\\uFFFF]{0,100}){30}$".into(),
            "3-byte units".into(),
            '\u{FFFF}',
        ),
        (
            "^(?:[\\s\\S]{0,100}){30}$".into(),
            "4-byte stand-ins".into(),
            lone(0xDE00),
        ),
        ("^(a+)+$".into(), "1-byte units, then !".into(), 'a'),
        ("(a|aa)+$".into(), "1-byte units, then !".into(), 'a'),
        ("(a*)*b".into(), "1-byte units, then !".into(), 'a'),
        ("(x+x+)+y".into(), "1-byte units, then !".into(), 'x'),
        (
            "^\\+?[0-9\\s()\\-]{7,20}$".into(),
            "1-byte units".into(),
            '5',
        ),
        (
            "(?i:[^\\u00e0-\\u024f])+$".into(),
            "2-byte units".into(),
            '\u{E9}',
        ),
        (".*.*.*=.*".into(), "4-byte stand-ins".into(), lone(0xD800)),
        ("\\B".into(), "1-byte units, then aéa".into(), '-'),
        ("x|\\B".into(), "1-byte units, then aéa".into(), '-'),
        ("$".into(), "1-byte units".into(), 'a'),
        ("z".into(), "1-byte units".into(), 'a'),
        ("(?:(?:\\b|~)?){200}$".into(), "1-byte units".into(), 'a'),
        ("(?:(?:^|~)?){200}$".into(), "1-byte units".into(), 'a'),
    ];
    println!(
        "| Pattern | Value | Weight | Bytes | Cost | Best | Median | ns per transition·byte (best / median) | 1-min load |"
    );
    println!("|---|---|---:|---:|---:|---:|---:|---:|---:|");
    for (pattern, kind, unit) in rows {
        let weight = pattern_cost(&pattern, "", NFA_BYTES).expect("a linear pattern");
        let per_unit = unit.len_utf8() as u64;
        let n = (TARGET / weight.max(1) / per_unit).max(1) as usize;
        let mut value: String = std::iter::repeat_n(unit, n).collect();
        if kind.ends_with("then !") {
            value.push('!');
        }
        if kind.ends_with("then aéa") {
            // `a-a-…a-aéa`: \B holds nowhere outside the é.
            value = "a-".repeat(n / 2) + "a\u{e9}a";
        }
        let cost = pattern_cost(&pattern, &value, NFA_BYTES).unwrap();
        let limits = PatternLimits::new(cost, NFA_BYTES, u64::MAX);
        let load = quiet();
        let mut times: Vec<f64> = (0..RUNS)
            .map(|_| {
                let start = Instant::now();
                let outcome = test_pattern(&pattern, &value, limits);
                let elapsed = start.elapsed().as_secs_f64();
                assert!(
                    matches!(outcome, PatternOutcome::Matches | PatternOutcome::NoMatch),
                    "{pattern}: {outcome:?}"
                );
                elapsed
            })
            .collect();
        times.sort_by(f64::total_cmp);
        let (best, median) = (times[0], times[RUNS / 2]);
        let shown = if pattern.len() > 40 {
            format!("{}… ({} chars)", &pattern[..30], pattern.len())
        } else {
            pattern.clone()
        };
        println!(
            "| `{}` | {kind} | {weight} | {} | {cost} | {:.2} ms | {:.2} ms | {:.2} / {:.2} | {} |",
            shown.replace('|', "\\|"),
            cost / weight - 1,
            best * 1e3,
            median * 1e3,
            best * 1e9 / cost as f64,
            median * 1e9 / cost as f64,
            load.map_or("n/a".into(), |l| format!("{l:.2}")),
        );
    }
    compile_table();
    typical_table();
}

/// What ordinary patterns need: their weight (the cost of an empty value;
/// each byte of value adds as much again) and the smallest size limit they
/// compile under.
fn typical_table() {
    println!();
    println!("| Pattern | Weight | Smallest size limit | Longest value at 1M / 4M steps (bytes) |");
    println!("|---|---:|---:|---:|");
    for pattern in [
        "^\\+?[0-9\\s()\\-]{7,20}$",
        "^[a-z]+$",
        "^\\d{5}(-\\d{4})?$",
        "^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$",
        "^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$",
        "^.{8,64}$",
        "^\\w{3,16}$",
        "(?i:^[a-z0-9-]{1,63}$)",
        "^(?:[01]?\\d|2[0-3]):[0-5]\\d$",
        "^#?(?:[0-9a-fA-F]{3}){1,2}$",
    ] {
        let weight = pattern_cost(pattern, "", NFA_BYTES).unwrap();
        let (mut refused, mut fits) = (0usize, NFA_BYTES);
        while fits - refused > 1 {
            let mid = refused + (fits - refused) / 2;
            if pattern_cost(pattern, "", mid).is_ok() {
                fits = mid
            } else {
                refused = mid
            }
        }
        println!(
            "| `{}` | {weight} | {fits} B | {} / {} |",
            pattern.replace('|', "\\|"),
            1_000_000 / weight - 1,
            4_000_000 / weight - 1,
        );
    }
}

/// The compile's worst case at each size limit: patterns far over it, timed
/// until they are refused (the builder or the translation reaching it), and
/// the largest of a family that fits, timed to a compiled NFA.
fn compile_table() {
    println!();
    println!("| Size limit | Pattern | Outcome | Best | Median | 1-min load |");
    println!("|---:|---|---|---:|---:|---:|");
    let class = every_other(0x80, 0x7FF);
    for limit in [256usize << 10, 1 << 20, 4 << 20, 16 << 20] {
        // The largest count of the 2-byte class that fits under this limit.
        let fits = |k: usize| pattern_cost(&format!("(?:{class}){{{k}}}"), "", limit).is_ok();
        let (mut lo, mut hi) = (1usize, 1usize);
        while fits(hi) {
            lo = hi;
            hi *= 2;
        }
        while hi - lo > 1 {
            let mid = lo + (hi - lo) / 2;
            if fits(mid) { lo = mid } else { hi = mid }
        }
        let cases = [
            (
                format!("(?:{class}){{{lo}}}"),
                format!("2-byte class × {lo} (largest that fits)"),
            ),
            (
                format!("(?:{class}){{1000000}}"),
                "2-byte class × 1,000,000".to_string(),
            ),
            (
                "(?:a{1000}){1000}".to_string(),
                "`(?:a{1000}){1000}`".to_string(),
            ),
            (
                "(?i:[^\\u00e0-\\u024f])".repeat(1_000_000),
                "`(?i:[^\\u00e0-\\u024f])` × 1,000,000".to_string(),
            ),
        ];
        for (pattern, label) in cases {
            let load = quiet();
            let mut outcome = Ok(0);
            let mut times: Vec<f64> = (0..RUNS)
                .map(|_| {
                    let start = Instant::now();
                    outcome = pattern_cost(&pattern, "", limit);
                    start.elapsed().as_secs_f64()
                })
                .collect();
            times.sort_by(f64::total_cmp);
            let shown = match outcome {
                Ok(weight) => format!("compiled, weight {weight}"),
                Err(e) => format!("{e:?}"),
            };
            println!(
                "| {} KiB | {label} | {shown} | {:.2} ms | {:.2} ms | {} |",
                limit >> 10,
                times[0] * 1e3,
                times[RUNS / 2] * 1e3,
                load.map_or("n/a".into(), |l| format!("{l:.2}")),
            );
        }
    }
}
