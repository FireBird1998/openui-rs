//! The counted matcher's measurement cases (#272) as a WebAssembly module,
//! for timing in a JavaScript engine: `run.mjs` next to it runs it under Bun
//! or Node. Plain exports, no bindings: a host
//! picks a case, sizes it, loads it into a fresh instance, and times `run`.

#[path = "../../../crates/openui-lang/examples/pattern_steps/cases.rs"]
mod cases;

use std::cell::RefCell;

use openui_lang::form_rules::{PatternOutcome, PatternUsage};

struct Loaded {
    pattern: String,
    value: String,
    used: PatternUsage,
}

thread_local! {
    static LOADED: RefCell<Option<Loaded>> = const { RefCell::new(None) };
}

/// How many cases there are.
#[unsafe(no_mangle)]
pub extern "C" fn case_count() -> u32 {
    cases::cases().len() as u32
}

/// The size `case` takes at `target` steps (see `cases::size`).
#[unsafe(no_mangle)]
pub extern "C" fn size(case: u32, target: f64) -> f64 {
    let all = cases::cases();
    cases::size(&all[case as usize], target as u64) as f64
}

/// Build `case`'s pattern and its value of `n` units, for `run`.
#[unsafe(no_mangle)]
pub extern "C" fn load(case: u32, n: f64) -> f64 {
    let all = cases::cases();
    let case = &all[case as usize];
    let value = (case.value)(n as usize);
    let units = value.encode_utf16().count();
    LOADED.with(|loaded| {
        *loaded.borrow_mut() = Some(Loaded {
            pattern: case.pattern.clone(),
            value,
            used: PatternUsage::default(),
        })
    });
    units as f64
}

/// Run the loaded case at `target` steps: 1 matches, 0 doesn't, 2 over budget.
#[unsafe(no_mangle)]
pub extern "C" fn run(target: f64) -> u32 {
    LOADED.with(|loaded| {
        let mut loaded = loaded.borrow_mut();
        let Some(loaded) = loaded.as_mut() else {
            return u32::MAX;
        };
        let (outcome, used) = cases::run(&loaded.pattern, &loaded.value, target as u64);
        loaded.used = used;
        match outcome {
            PatternOutcome::Matches => 1,
            PatternOutcome::NoMatch => 0,
            PatternOutcome::OverBudget => 2,
            PatternOutcome::InvalidPattern => 3,
        }
    })
}

/// The last run's steps.
#[unsafe(no_mangle)]
pub extern "C" fn steps() -> f64 {
    LOADED.with(|loaded| {
        loaded
            .borrow()
            .as_ref()
            .map_or(0.0, |l| l.used.steps as f64)
    })
}

/// The last run's most entries held at once.
#[unsafe(no_mangle)]
pub extern "C" fn pushes() -> f64 {
    LOADED.with(|loaded| {
        loaded
            .borrow()
            .as_ref()
            .map_or(0.0, |l| l.used.pushes as f64)
    })
}

/// Where `case`'s label is in memory, and how long it is.
#[unsafe(no_mangle)]
pub extern "C" fn label_ptr(case: u32) -> u32 {
    cases::cases()[case as usize].label.as_ptr() as usize as u32
}

#[unsafe(no_mangle)]
pub extern "C" fn label_len(case: u32) -> u32 {
    cases::cases()[case as usize].label.len() as u32
}
