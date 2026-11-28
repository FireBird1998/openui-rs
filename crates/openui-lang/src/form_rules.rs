//! lang-core's form rules (`src/utils/validation.ts`), starting with the
//! `pattern` rule: `new RegExp(arg).test(value)` with no flags and no
//! anchoring, where a pattern that throws makes the rule pass.
//!
//! Matching can never be made to run long by a pattern or a value. A pattern
//! is parsed as JavaScript parses it (Annex B, ES2025 modifiers) over UTF-16
//! units, translated into a small grammar (`pattern.rs`), compiled into a
//! Thompson NFA and run on a PikeVM built directly from it. Before the
//! PikeVM runs, its work is bounded by a cost counted in steps:
//!
//! cost = Σ over the NFA's states of w(state) × (UTF-8 bytes of the value as the engine reads it + 1)
//!
//! where w is the number of transitions a state can try: a sparse state's
//! ranges, a union's alternates (2 for a binary union), 256 for a dense
//! state, and 1 for every other state. The PikeVM enters each state at most
//! once per byte and tries each of its transitions at most once there, so
//! the cost bounds its work. A cost over [`PatternLimits::steps`] gives
//! [`PatternOutcome::OverBudget`] without running anything. So does a
//! pattern over the size limit, [`PatternLimits::nfa_bytes`], which bounds
//! the compile: the translated pattern's bytes plus its case-folding work
//! may not exceed it, nor may the heap the NFA's builder needs. Neither limit
//! has a default: the caller chooses both. Outside both, every compile
//! allocates about 320 KB for regex-automata's UTF-8 suffix cache, and
//! regex-syntax refuses a translation nested more than 250 deep.
//!
//! The PikeVM searches once, anchored, behind a prefix that consumes whole
//! characters, so no match starts or ends inside a multi-byte character. With
//! regex-automata's own byte-wise unanchored start, an empty match there
//! (such as `\B`) makes it search again from the next byte, which the cost
//! would not count.
//!
//! The engine reads the value one UTF-16 unit per scalar, with surrogates as
//! the core's stand-ins (U+10F800 + unit − U+D800, see `js.rs`), so `.`,
//! classes and counts mean what JavaScript means. A genuine U+10F800–U+10FFFF
//! character in a value or pattern reads as the lone surrogate it collides with.
//!
//! Patterns that need lookaround, a backreference, or `^`/`$` inside
//! `(?m:…)` give [`PatternOutcome::NeedsFallback`]: the core's own counted
//! matcher (#272) answers them.

mod id_tables;
mod pattern;
mod units;

use regex_automata::nfa::thompson::{self, NFA, State, WhichCaptures, pikevm::PikeVM};
use regex_automata::util::syntax;
use regex_automata::{Anchored, Input};
use regex_syntax::hir::{Class, ClassUnicode, ClassUnicodeRange, Hir, Repetition};

use crate::js::utf16_units;
use pattern::{Translation, translate};
use units::unit_scalar;

/// The two limits of one pattern match, both chosen by the caller.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PatternLimits {
    steps: u64,
    nfa_bytes: usize,
}

impl PatternLimits {
    /// At most `steps` of counted cost, from a pattern within the size limit
    /// `nfa_bytes` (see the module docs).
    pub fn new(steps: u64, nfa_bytes: usize) -> Self {
        PatternLimits { steps, nfa_bytes }
    }

    /// The step budget: the most cost a match may take.
    pub fn steps(&self) -> u64 {
        self.steps
    }

    /// The size limit: the most bytes of translated pattern plus
    /// case-folding work, and separately the most heap the NFA's builder may
    /// need as regex-automata counts it (its `nfa_size_limit`). Not counted
    /// by either: every compile also allocates regex-automata's UTF-8 suffix
    /// cache (`Utf8BoundedMap`, 10,000 entries of 32 bytes on a 64-bit
    /// target: 320,000 bytes), whatever the pattern, since the search's
    /// prefix is a class of every character. That cache also keeps a copy of
    /// each compiled state's transitions as its key (`Vec<Transition>`),
    /// which is bounded by the NFA's own transition memory, and so by this
    /// limit, but is not counted against it.
    pub fn nfa_bytes(&self) -> usize {
        self.nfa_bytes
    }
}

/// What `new RegExp(pattern).test(value)` is, as far as the linear engine
/// can tell within its limits.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum PatternOutcome {
    /// `test` is true.
    Matches,
    /// `test` is false.
    NoMatch,
    /// `new RegExp` throws, so upstream's rule passes.
    InvalidPattern,
    /// The cost is over the step budget, or the pattern over the size limit.
    /// It also covers regex-syntax's nesting limit: a translated pattern
    /// nested more than 250 levels deep (each group, count and class is a
    /// level, so 251 plain groups, or 126 quantified ones, trip it) is
    /// refused whatever the limits are, where JavaScript answers. Nothing
    /// was matched.
    OverBudget,
    /// The pattern is valid but needs lookaround, a backreference or a
    /// multiline anchor, which the core's counted matcher answers (#272).
    NeedsFallback,
}

/// The `pattern` rule can't be answered by the linear engine: the pattern
/// needs the core's counted matcher (#272).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct NeedsFallback;

/// lang-core's message when a value doesn't match its pattern.
pub const INVALID_FORMAT: &str = "Invalid format";

/// `new RegExp(pattern).test(value)`, bounded by `limits`.
pub fn test_pattern(pattern: &str, value: &str, limits: PatternLimits) -> PatternOutcome {
    match prepare(pattern, value, limits.nfa_bytes) {
        Err(outcome) => outcome,
        Ok(prepared) if prepared.cost > limits.steps => PatternOutcome::OverBudget,
        Ok(prepared) => prepared.run(),
    }
}

/// The cost [`test_pattern`] would count for `pattern` and `value` (see the
/// module docs), or the outcome it gives before counting: `InvalidPattern`,
/// `NeedsFallback`, or `OverBudget` when the NFA is over `nfa_bytes`.
pub fn pattern_cost(pattern: &str, value: &str, nfa_bytes: usize) -> Result<u64, PatternOutcome> {
    prepare(pattern, value, nfa_bytes).map(|prepared| prepared.cost)
}

/// lang-core's `pattern` validator: `None` when the value is empty, matches,
/// or the pattern is invalid (upstream catches the throw); "Invalid format"
/// when it doesn't match or the match is over its limits, as Safari shows
/// for a pattern its engine gives up on.
pub fn pattern_rule(
    value: &str,
    pattern: &str,
    limits: PatternLimits,
) -> Result<Option<&'static str>, NeedsFallback> {
    if value.is_empty() {
        return Ok(None);
    }
    match test_pattern(pattern, value, limits) {
        PatternOutcome::Matches | PatternOutcome::InvalidPattern => Ok(None),
        PatternOutcome::NoMatch | PatternOutcome::OverBudget => Ok(Some(INVALID_FORMAT)),
        PatternOutcome::NeedsFallback => Err(NeedsFallback),
    }
}

/// A compiled pattern, the value as the engine reads it, and their cost.
struct Prepared {
    nfa: NFA,
    haystack: String,
    cost: u64,
}

impl Prepared {
    fn run(self) -> PatternOutcome {
        // Building a PikeVM from an NFA the translator's grammar produced
        // can't fail; if it ever did, refusing is the safe answer.
        let Ok(vm) = PikeVM::new_from_nfa(self.nfa) else {
            return PatternOutcome::OverBudget;
        };
        if search(&vm, &self.haystack) {
            PatternOutcome::Matches
        } else {
            PatternOutcome::NoMatch
        }
    }
}

/// Whether the PikeVM finds a match anywhere in `haystack`: one anchored
/// search of the compiled pattern, whose scalar prefix stands in for the
/// unanchored start (see [`compile_with`]).
fn search(vm: &PikeVM, haystack: &str) -> bool {
    let mut cache = vm.create_cache();
    vm.is_match(&mut cache, Input::new(haystack).anchored(Anchored::Yes))
}

/// Whether `pattern` matches somewhere in `value` on an NFA built without
/// UTF-8 mode, which reports a match even where it ends inside a character.
/// The engine's own NFA drops such a match and searches again from the next
/// byte, so one found here is a search the cost would not have counted.
#[cfg(test)]
fn matches_without_utf8_filtering(pattern: &str, value: &str) -> bool {
    let units: Vec<u16> = utf16_units(pattern).collect();
    let Translation::Linear(translated) = translate(&units, usize::MAX) else {
        panic!("{pattern:?} isn't linear");
    };
    let nfa = compile_with(&translated, usize::MAX, false).unwrap();
    let haystack: String = utf16_units(value)
        .filter_map(|unit| char::from_u32(unit_scalar(unit)))
        .collect();
    search(&PikeVM::new_from_nfa(nfa).unwrap(), &haystack)
}

fn prepare(pattern: &str, value: &str, nfa_bytes: usize) -> Result<Prepared, PatternOutcome> {
    let units: Vec<u16> = utf16_units(pattern).collect();
    let translated = match translate(&units, nfa_bytes) {
        Translation::Invalid => return Err(PatternOutcome::InvalidPattern),
        Translation::NeedsFallback => return Err(PatternOutcome::NeedsFallback),
        Translation::OverBudget => return Err(PatternOutcome::OverBudget),
        Translation::Linear(translated) => translated,
    };
    // regex-automata's compile recurses once per nesting level, up to 250,
    // inside code the core can't check for stack, and at opt-level 0 that
    // overflowed a thread with just over the 128 KiB `stack::low` leaves in
    // place. So it always runs on a fresh segment (ADR 0002), whose pages are
    // reserved, not touched.
    let nfa = crate::stack::on_new_segment(|| compile(&translated, nfa_bytes))?;
    let haystack: String = utf16_units(value)
        .filter_map(|unit| char::from_u32(unit_scalar(unit)))
        .collect();
    let bytes = u64::try_from(haystack.len()).unwrap_or(u64::MAX);
    let cost = weight(&nfa).saturating_mul(bytes.saturating_add(1));
    Ok(Prepared {
        nfa,
        haystack,
        cost,
    })
}

/// Compile the translated pattern into a Thompson NFA without captures.
/// Every failure is the size limit, or regex-syntax's nesting limit on a
/// pattern nested more than 250 deep, so it is `OverBudget`.
fn compile(translated: &str, nfa_bytes: usize) -> Result<NFA, PatternOutcome> {
    compile_with(translated, nfa_bytes, true)
}

/// Compile `[\x{0}-\x{10FFFF}]*?` followed by the translated pattern, to be
/// searched anchored. The prefix consumes whole characters, so every thread
/// starts, and every match ends, on a character boundary. regex-automata's own
/// unanchored start consumes single bytes instead: with it, an empty match
/// inside a multi-byte character (`\B` there) is dropped in UTF-8 mode and the
/// whole search runs again from the next byte, once per such match, which
/// the cost doesn't count (#271 review B1).
fn compile_with(translated: &str, nfa_bytes: usize, utf8: bool) -> Result<NFA, PatternOutcome> {
    let parsed = syntax::parse_with(translated, &syntax::Config::new())
        .map_err(|_| PatternOutcome::OverBudget)?;
    let any = Hir::class(Class::Unicode(ClassUnicode::new([ClassUnicodeRange::new(
        '\0',
        char::MAX,
    )])));
    let prefix = Hir::repetition(Repetition {
        min: 0,
        max: None,
        greedy: false,
        sub: Box::new(any),
    });
    let hir = Hir::concat(vec![prefix, parsed]);
    thompson::Compiler::new()
        .configure(
            thompson::Config::new()
                .nfa_size_limit(Some(nfa_bytes))
                .which_captures(WhichCaptures::None)
                .utf8(utf8),
        )
        .build_from_hir(&hir)
        .map_err(|_| PatternOutcome::OverBudget)
}

/// Σ w(state): how many transitions each state can try (see the module docs).
fn weight(nfa: &NFA) -> u64 {
    nfa.states()
        .iter()
        .map(|state| match state {
            State::Sparse(sparse) => sparse.transitions.len() as u64,
            State::Dense(_) => 256,
            State::Union { alternates } => alternates.len() as u64,
            State::BinaryUnion { .. } => 2,
            State::ByteRange { .. }
            | State::Look { .. }
            | State::Capture { .. }
            | State::Fail
            | State::Match { .. } => 1,
        })
        .fold(0u64, u64::saturating_add)
}

#[cfg(test)]
mod tests;
