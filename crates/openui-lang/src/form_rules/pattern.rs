//! JavaScript's pattern syntax with no flags (Annex B, ES2025 modifiers),
//! parsed over UTF-16 units, decided valid or not as `new RegExp(p)` decides
//! it, and translated into the small grammar the linear engine reads.
//!
//! The parser is iterative, with its own stack of open groups, so no pattern
//! can make it recurse. It runs twice: once to decide validity and whether
//! the pattern needs the fallback, reading each unit a bounded number of
//! times; then, for a pattern the linear engine runs, to write the
//! translation. That second pass is bounded by an allowance: the translated
//! bytes plus the case-folding work (see [`UnitSet::case_closed`]) may not
//! exceed it, or the translation is refused before it is finished. A
//! case-folded class can be many times longer written out than in the
//! pattern, so without it a long pattern could cost far more than its size.
//!
//! A pattern the linear engine can't run is parsed a third time, by
//! [`build`], into the counted matcher's tree (`backtrack.rs`), bounded the
//! same way: the tree's bytes (its nodes, the terms that list them and its
//! sets' ranges) plus the case-folding work may not exceed the allowance.
//!
//! The output grammar ([`Translation::Linear`]) is only:
//! - `\x{H}` literals (H in upper-case hex) and classes `[…]` of them and of
//!   `\x{H}-\x{H}` ranges, plus `[^\x{0}-\x{10FFFF}]` for the empty set;
//! - `(?:` … `)` groups and `|`;
//! - `{n}`, `{n,}` and `{n,m}` after an atom or a group (`*`, `+` and `?`
//!   are written as counts);
//! - `^`, `$`, `(?-u:\b)` and `(?-u:\B)`.
//!
//! None of it needs regex-syntax's Unicode tables, and nothing in it means
//! something different in the engine than the JavaScript it came from:
//! classes are spelled out, case folding is expanded, and `.` is a class.

use std::collections::HashMap;

use super::backtrack::{Assertion, Charge, GroupKind as TreeGroup, Node, Reference, Tree};
use super::id_tables::{ID_CONTINUE, ID_START};
use super::units::UnitSet;

/// What the translator makes of a pattern.
#[derive(Debug, PartialEq, Eq)]
pub(super) enum Translation {
    /// `new RegExp(pattern)` throws.
    Invalid,
    /// Valid, but it needs lookaround, a backreference, or `^`/`$` inside
    /// `(?m:…)`, which the linear engine can't answer.
    NeedsFallback,
    /// Valid and linear, but its translation is over the allowance.
    OverBudget,
    /// The pattern in the output grammar.
    Linear(String),
}

/// What [`build`] makes of a pattern.
#[derive(Debug)]
pub(super) enum Built {
    /// `new RegExp(pattern)` throws.
    Invalid,
    /// Valid, but its tree is over the allowance.
    OverBudget,
    /// The counted matcher's tree.
    Tree(Tree),
}

/// Translate `pattern`, with at most `allowance` translated bytes plus
/// case-folding work.
pub(super) fn translate(pattern: &[u16], allowance: usize) -> Translation {
    let mut check = parser(pattern, allowance, Mode::Check);
    match check.run() {
        Err(_) => return Translation::Invalid,
        Ok(()) if check.fallback => return Translation::NeedsFallback,
        Ok(()) => {}
    }
    drop(check);
    let mut write = parser(pattern, allowance, Mode::Write);
    match write.run() {
        Ok(()) => Translation::Linear(write.out),
        Err(Stop::OverBudget) => Translation::OverBudget,
        // The first pass found the pattern valid, and the passes differ only
        // in writing, so this can't happen; refusing is the safe answer.
        Err(Stop::Invalid) => Translation::OverBudget,
    }
}

/// Parse `pattern` into the counted matcher's tree, with at most `allowance`
/// bytes of tree plus case-folding work.
pub(super) fn build(pattern: &[u16], allowance: usize) -> Built {
    let mut check = parser(pattern, allowance, Mode::Check);
    if check.run().is_err() {
        return Built::Invalid;
    }
    drop(check);
    let mut build = parser(pattern, allowance, Mode::Build);
    build.builder = Some(Builder::new());
    match build.run() {
        Ok(()) => {}
        Err(Stop::OverBudget) => return Built::OverBudget,
        // As in `translate`: the passes differ only in what they make.
        Err(Stop::Invalid) => return Built::OverBudget,
    }
    match build.builder.take() {
        Some(builder) => Built::Tree(builder.finish(&build.names)),
        None => Built::OverBudget,
    }
}

fn parser(pattern: &[u16], allowance: usize, mode: Mode) -> Parser<'_> {
    let (captures, named) = prescan(pattern);
    Parser {
        src: pattern,
        pos: 0,
        mode,
        builder: None,
        allowance,
        work: 0,
        out: String::new(),
        captures,
        named,
        fallback: false,
        flags: Flags::default(),
        last: Last::Nothing,
        frames: Vec::new(),
        names: HashMap::new(),
        references: Vec::new(),
        alternative: NameCounts::default(),
        finished: NameCounts::default(),
    }
}

/// What a pass of the parser makes.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Mode {
    /// Nothing: it decides validity and whether the fallback is needed.
    Check,
    /// The translation into the output grammar.
    Write,
    /// The counted matcher's tree.
    Build,
}

/// Why a pass stopped early.
#[derive(Debug)]
enum Stop {
    /// `new RegExp` would throw.
    Invalid,
    /// The translation is over its allowance.
    OverBudget,
}

/// The capturing groups in the whole pattern (saturating), and whether any
/// is named. Both are needed before the parse reaches them: `\2` is a
/// backreference only if the pattern has two groups anywhere, and `\k` is a
/// named reference only if any group is named.
fn prescan(src: &[u16]) -> (u64, bool) {
    let mut captures: u64 = 0;
    let mut named = false;
    let mut in_class = false;
    let mut i = 0;
    while i < src.len() {
        match src[i] {
            BACKSLASH => i += 1,
            OPEN_BRACKET if !in_class => in_class = true,
            CLOSE_BRACKET if in_class => in_class = false,
            OPEN_PAREN if !in_class => {
                if src.get(i + 1) != Some(&QUESTION) {
                    captures = captures.saturating_add(1);
                } else if src.get(i + 2) == Some(&LESS)
                    && !matches!(src.get(i + 3), Some(&EQUALS) | Some(&BANG))
                {
                    captures = captures.saturating_add(1);
                    named = true;
                }
            }
            _ => {}
        }
        i += 1;
    }
    (captures, named)
}

const BACKSLASH: u16 = b'\\' as u16;
const OPEN_BRACKET: u16 = b'[' as u16;
const CLOSE_BRACKET: u16 = b']' as u16;
const OPEN_PAREN: u16 = b'(' as u16;
const CLOSE_PAREN: u16 = b')' as u16;
const OPEN_BRACE: u16 = b'{' as u16;
const CLOSE_BRACE: u16 = b'}' as u16;
const QUESTION: u16 = b'?' as u16;
const LESS: u16 = b'<' as u16;
const GREATER: u16 = b'>' as u16;
const EQUALS: u16 = b'=' as u16;
const BANG: u16 = b'!' as u16;
const COLON: u16 = b':' as u16;
const DASH: u16 = b'-' as u16;
const CARET: u16 = b'^' as u16;
const COMMA: u16 = b',' as u16;

fn unit(c: u8) -> u16 {
    u16::from(c)
}

fn is_digit(u: u16) -> bool {
    (unit(b'0')..=unit(b'9')).contains(&u)
}

fn is_octal(u: u16) -> bool {
    (unit(b'0')..=unit(b'7')).contains(&u)
}

fn is_ascii_letter(u: u16) -> bool {
    (unit(b'a')..=unit(b'z')).contains(&u) || (unit(b'A')..=unit(b'Z')).contains(&u)
}

fn hex_value(u: u16) -> Option<u32> {
    char::from_u32(u32::from(u))?.to_digit(16)
}

/// The flags `(?ims-ims:…)` can set. With no flags on the pattern, all start off.
#[derive(Clone, Copy, Debug, Default)]
struct Flags {
    ignore_case: bool,
    multiline: bool,
    dot_all: bool,
}

/// What the previous term was, for deciding whether a quantifier may follow.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Last {
    /// Start of an alternative, or a term already quantified.
    Nothing,
    /// An atom: a quantifier may follow.
    Atom,
    /// `(?=…)` or `(?!…)`: Annex B lets a quantifier follow.
    Lookahead,
    /// `^`, `$`, `\b`, `\B` or a lookbehind: no quantifier may follow.
    Assertion,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum GroupKind {
    /// `(?:…)` or a modifier group.
    Plain,
    /// `(…)`.
    Capture,
    Named(u32),
    Lookahead {
        negate: bool,
    },
    Lookbehind {
        negate: bool,
    },
}

struct Frame {
    kind: GroupKind,
    flags: Flags,
    /// The enclosing disjunction's counts, saved while this group's own run.
    alternative: NameCounts,
    finished: NameCounts,
}

/// How many groups of each name (by id) can take part in one match, for
/// ES2025's rule that a name may repeat only in different alternatives.
#[derive(Default)]
struct NameCounts(HashMap<u32, u32>);

impl NameCounts {
    /// Add `other` term by term (the two follow each other in a sequence).
    /// Iterates the smaller map, so the merges of a whole parse cost
    /// O(n log n) in the number of named groups.
    fn add(&mut self, mut other: NameCounts) -> Result<(), Stop> {
        if other.0.len() > self.0.len() {
            std::mem::swap(self, &mut other);
        }
        for (name, count) in other.0 {
            let entry = self.0.entry(name).or_insert(0);
            *entry = entry.saturating_add(count);
            if *entry > 1 {
                return Err(Stop::Invalid);
            }
        }
        Ok(())
    }

    /// The larger of the two term by term (they are alternatives).
    fn max(&mut self, mut other: NameCounts) {
        if other.0.len() > self.0.len() {
            std::mem::swap(self, &mut other);
        }
        for (name, count) in other.0 {
            let entry = self.0.entry(name).or_insert(0);
            *entry = (*entry).max(count);
        }
    }
}

struct Parser<'a> {
    src: &'a [u16],
    pos: usize,
    /// What this pass makes.
    mode: Mode,
    /// The tree, in the build pass.
    builder: Option<Builder>,
    /// The most translated bytes, or bytes of tree, plus case-folding work
    /// the writing or building pass may spend.
    allowance: usize,
    /// Case-folding work spent so far.
    work: usize,
    out: String,
    captures: u64,
    named: bool,
    fallback: bool,
    flags: Flags,
    last: Last,
    frames: Vec<Frame>,
    /// Group names (as code points) to their ids.
    names: HashMap<Vec<u32>, u32>,
    /// Names `\k<…>` refers to; each must name a group somewhere.
    references: Vec<Vec<u32>>,
    /// Named groups in the current alternative of the innermost disjunction.
    alternative: NameCounts,
    /// The most of each name any earlier alternative of that disjunction holds.
    finished: NameCounts,
}

/// The text at a `{`.
enum Braced {
    Quantifier {
        min: String,
        max: Option<String>,
        /// The bounds as the counted matcher takes them (see [`Count`]).
        counts: Count,
        end: usize,
    },
    OutOfOrder,
    NotOne,
}

/// One class atom: a unit, or a set from an escape such as `\d`; or, once
/// two units are joined by `-`, their range.
enum ClassAtom {
    Unit(u16),
    Range(u16, u16),
    Set(UnitSet),
}

/// A quantifier's bounds for the counted matcher: its minimum, and its
/// maximum with `u64::MAX` for none. Bounds past `u64::MAX` saturate: no
/// budget counts that many repetitions, so they can't be told apart.
type Count = (u64, u64);

impl Parser<'_> {
    /// Append to the translation, in the writing pass only.
    fn write(&mut self, text: &str) {
        if self.mode == Mode::Write {
            self.out.push_str(text);
        }
    }

    fn write_char(&mut self, c: char) {
        if self.mode == Mode::Write {
            self.out.push(c);
        }
    }

    /// Add a term to the tree, in the build pass only.
    fn term(&mut self, node: Node) {
        if let Some(builder) = &mut self.builder {
            builder.term(node);
        }
    }

    /// What this pass has spent of its allowance.
    fn spent(&self) -> usize {
        let made = match (&self.builder, self.mode) {
            (Some(builder), _) => builder.bytes,
            (None, Mode::Write) => self.out.len(),
            (None, _) => 0,
        };
        made.saturating_add(self.work)
    }

    fn peek(&self) -> Option<u16> {
        self.src.get(self.pos).copied()
    }

    fn peek_at(&self, offset: usize) -> Option<u16> {
        self.src.get(self.pos + offset).copied()
    }

    fn eat(&mut self, u: u16) -> bool {
        if self.peek() == Some(u) {
            self.pos += 1;
            true
        } else {
            false
        }
    }

    fn run(&mut self) -> Result<(), Stop> {
        while let Some(u) = self.peek() {
            match u {
                0x7C => {
                    // `|`
                    self.pos += 1;
                    self.write_char('|');
                    if let Some(builder) = &mut self.builder {
                        builder.alternative();
                    }
                    self.end_alternative();
                    self.last = Last::Nothing;
                }
                OPEN_PAREN => self.open_group()?,
                CLOSE_PAREN => self.close_group()?,
                0x2A | 0x2B | QUESTION => {
                    // `*`, `+`, `?`
                    self.pos += 1;
                    let (min, max, counts) = match u {
                        0x2A => ("0", None, (0, u64::MAX)),
                        0x2B => ("1", None, (1, u64::MAX)),
                        _ => ("0", Some("1"), (0, 1)),
                    };
                    self.quantify(min, max, counts)?;
                }
                OPEN_BRACE => match self.braced_quantifier() {
                    Braced::Quantifier {
                        min,
                        max,
                        counts,
                        end,
                    } => {
                        self.pos = end;
                        self.quantify(&min, max.as_deref(), counts)?;
                    }
                    Braced::OutOfOrder => return Err(Stop::Invalid),
                    Braced::NotOne => {
                        self.pos += 1;
                        self.literal(u);
                    }
                },
                CARET | 0x24 => {
                    // `^`, `$`
                    self.pos += 1;
                    if self.flags.multiline {
                        self.fallback = true;
                    }
                    self.write_char(if u == CARET { '^' } else { '$' });
                    self.term(Node::Assert(match (u == CARET, self.flags.multiline) {
                        (true, false) => Assertion::Start,
                        (true, true) => Assertion::LineStart,
                        (false, false) => Assertion::End,
                        (false, true) => Assertion::LineEnd,
                    }));
                    self.last = Last::Assertion;
                }
                BACKSLASH => self.atom_escape()?,
                OPEN_BRACKET => self.class()?,
                0x2E => {
                    // `.`
                    self.pos += 1;
                    let set = if self.flags.dot_all {
                        UnitSet::all()
                    } else {
                        line_terminators().complement()
                    };
                    self.set(set);
                }
                _ => {
                    self.pos += 1;
                    self.literal(u);
                }
            }
            // The spend only grows, so stopping as soon as it is over the
            // allowance decides exactly what checking at the end would.
            if self.mode != Mode::Check && self.spent() > self.allowance {
                return Err(Stop::OverBudget);
            }
        }
        if !self.frames.is_empty() {
            return Err(Stop::Invalid);
        }
        self.end_alternative();
        if self.named {
            for name in &self.references {
                if !self.names.contains_key(name) {
                    return Err(Stop::Invalid);
                }
            }
        }
        Ok(())
    }

    /// Fold the current alternative's named groups into the disjunction's.
    fn end_alternative(&mut self) {
        let alternative = std::mem::take(&mut self.alternative);
        self.finished.max(alternative);
    }

    fn open_group(&mut self) -> Result<(), Stop> {
        self.pos += 1;
        let mut flags = self.flags;
        let kind = if self.eat(QUESTION) {
            match self.peek() {
                Some(COLON) => {
                    self.pos += 1;
                    GroupKind::Plain
                }
                Some(EQUALS) | Some(BANG) => {
                    let negate = self.peek() == Some(BANG);
                    self.pos += 1;
                    GroupKind::Lookahead { negate }
                }
                Some(LESS) if matches!(self.peek_at(1), Some(EQUALS) | Some(BANG)) => {
                    let negate = self.peek_at(1) == Some(BANG);
                    self.pos += 2;
                    GroupKind::Lookbehind { negate }
                }
                Some(LESS) => {
                    self.pos += 1;
                    let name = self.group_name()?;
                    let next = u32::try_from(self.names.len()).map_err(|_| Stop::Invalid)?;
                    let id = *self.names.entry(name).or_insert(next);
                    GroupKind::Named(id)
                }
                _ => {
                    flags = self.modifiers(flags)?;
                    GroupKind::Plain
                }
            }
        } else {
            GroupKind::Capture
        };
        if matches!(
            kind,
            GroupKind::Lookahead { .. } | GroupKind::Lookbehind { .. }
        ) {
            self.fallback = true;
        }
        if let Some(builder) = &mut self.builder {
            builder.open(kind);
        }
        self.frames.push(Frame {
            kind,
            flags: self.flags,
            alternative: std::mem::take(&mut self.alternative),
            finished: std::mem::take(&mut self.finished),
        });
        self.flags = flags;
        self.write("(?:");
        self.last = Last::Nothing;
        Ok(())
    }

    /// `(?ims-ims:` after the `(?`: ES2025's modifiers. Neither side may
    /// repeat a flag or name one the other names, and `(?-:` is an error.
    fn modifiers(&mut self, mut flags: Flags) -> Result<Flags, Stop> {
        let mut seen = [false; 3];
        let mut adding = true;
        loop {
            let u = self.peek().ok_or(Stop::Invalid)?;
            self.pos += 1;
            let index = match u {
                COLON => break,
                DASH if adding => {
                    adding = false;
                    continue;
                }
                0x69 => 0, // i
                0x6D => 1, // m
                0x73 => 2, // s
                _ => return Err(Stop::Invalid),
            };
            if std::mem::replace(&mut seen[index], true) {
                return Err(Stop::Invalid);
            }
            let on = adding;
            match index {
                0 => flags.ignore_case = on,
                1 => flags.multiline = on,
                _ => flags.dot_all = on,
            }
        }
        if !adding && !seen.iter().any(|&s| s) {
            return Err(Stop::Invalid);
        }
        Ok(flags)
    }

    fn close_group(&mut self) -> Result<(), Stop> {
        self.pos += 1;
        let frame = self.frames.pop().ok_or(Stop::Invalid)?;
        self.end_alternative();
        let mut inner = std::mem::take(&mut self.finished);
        if let GroupKind::Named(id) = frame.kind {
            inner.add(NameCounts(HashMap::from([(id, 1)])))?;
        }
        self.alternative = frame.alternative;
        self.finished = frame.finished;
        self.alternative.add(inner)?;
        self.flags = frame.flags;
        self.write_char(')');
        if let Some(builder) = &mut self.builder {
            builder.close();
        }
        self.last = match frame.kind {
            GroupKind::Plain | GroupKind::Capture | GroupKind::Named(_) => Last::Atom,
            GroupKind::Lookahead { .. } => Last::Lookahead,
            GroupKind::Lookbehind { .. } => Last::Assertion,
        };
        Ok(())
    }

    /// A quantifier after the previous term, then an optional lazy `?`. The
    /// linear engine drops it (it can't change whether there is a match
    /// there); the counted matcher keeps it, as a lookaround or a
    /// backreference can see which repetition was tried first.
    fn quantify(&mut self, min: &str, max: Option<&str>, counts: Count) -> Result<(), Stop> {
        match self.last {
            Last::Atom | Last::Lookahead => {}
            Last::Nothing | Last::Assertion => return Err(Stop::Invalid),
        }
        let lazy = self.eat(QUESTION);
        if let Some(builder) = &mut self.builder {
            builder.quantify(counts, !lazy);
        }
        self.write_char('{');
        self.write(min);
        match max {
            Some(max) if max == min => {}
            Some(max) => {
                self.write_char(',');
                self.write(max);
            }
            None => self.write_char(','),
        }
        self.write_char('}');
        self.last = Last::Nothing;
        Ok(())
    }

    /// What the text at the current `{` is: a `{n}`, `{n,}` or `{n,m}`
    /// quantifier (bounds as the engine takes them, and where it ends), one
    /// with `n` above `m`, or not a quantifier at all, so the `{` is a literal.
    fn braced_quantifier(&self) -> Braced {
        let src = self.src;
        let mut i = self.pos + 1;
        let start = i;
        while src.get(i).is_some_and(|&u| is_digit(u)) {
            i += 1;
        }
        if i == start {
            return Braced::NotOne;
        }
        let min = &src[start..i];
        let max = if src.get(i) == Some(&COMMA) {
            i += 1;
            let max_start = i;
            while src.get(i).is_some_and(|&u| is_digit(u)) {
                i += 1;
            }
            (i > max_start).then(|| &src[max_start..i])
        } else {
            Some(min)
        };
        if src.get(i) != Some(&CLOSE_BRACE) {
            return Braced::NotOne;
        }
        if max.is_some_and(|max| digits_less(max, min)) {
            return Braced::OutOfOrder;
        }
        let counts = (
            saturating_count(min),
            max.map_or(u64::MAX, saturating_count),
        );
        // A minimum above u32::MAX is clamped: no NFA that size can be built,
        // so the size limit refuses it either way.
        let min = engine_count(min).unwrap_or_else(|| u32::MAX.to_string());
        Braced::Quantifier {
            min,
            max: max.and_then(engine_count),
            counts,
            end: i + 1,
        }
    }

    fn set(&mut self, set: UnitSet) {
        if self.mode != Mode::Check {
            let set = if self.flags.ignore_case {
                set.case_closed(&mut self.work)
            } else {
                set
            };
            self.emit_set(set);
        }
        self.last = Last::Atom;
    }

    /// Write a finished set, or add it to the tree.
    fn emit_set(&mut self, set: UnitSet) {
        match self.mode {
            Mode::Check => {}
            Mode::Write => set.write(&mut self.out),
            Mode::Build => self.term(Node::Set(set)),
        }
    }

    fn literal(&mut self, u: u16) {
        self.set(UnitSet::single(u));
    }

    /// After a `\` outside a class.
    fn atom_escape(&mut self) -> Result<(), Stop> {
        let u = self.peek_at(1).ok_or(Stop::Invalid)?;
        match u {
            0x62 | 0x42 => {
                // `\b`, `\B`: ASCII word boundaries; `(?i:…)` doesn't change them.
                self.pos += 2;
                self.write(if u == 0x62 { "(?-u:\\b)" } else { "(?-u:\\B)" });
                self.term(Node::Assert(if u == 0x62 {
                    Assertion::Boundary
                } else {
                    Assertion::NotBoundary
                }));
                self.last = Last::Assertion;
            }
            0x31..=0x39 => {
                // `\1`–`\9…`: a backreference if the pattern has that many
                // groups; otherwise octal, or `8`/`9` themselves (Annex B).
                let start = self.pos + 1;
                let mut end = start;
                while self.src.get(end).is_some_and(|&d| is_digit(d)) {
                    end += 1;
                }
                if !digits_less(&decimal(self.captures), &self.src[start..end]) {
                    // At most the group count, so no larger than the pattern.
                    let group = usize::try_from(saturating_count(&self.src[start..end]))
                        .unwrap_or(usize::MAX);
                    self.pos = end;
                    self.fallback = true;
                    self.term(Node::Backref {
                        reference: Reference::Number(group),
                        ignore_case: self.flags.ignore_case,
                    });
                    self.last = Last::Atom;
                } else if is_octal(u) {
                    self.pos += 1;
                    let value = self.octal();
                    self.literal(value);
                } else {
                    self.pos += 2;
                    self.literal(u);
                }
            }
            0x6B if self.named => {
                // `\k<name>`, a reference by name, once any group is named.
                self.pos += 2;
                if !self.eat(LESS) {
                    return Err(Stop::Invalid);
                }
                let name = self.group_name()?;
                if let Some(builder) = &mut self.builder {
                    builder.named_reference(name.clone(), self.flags.ignore_case);
                }
                self.references.push(name);
                self.fallback = true;
                self.last = Last::Atom;
            }
            0x63 => {
                // `\cX` with a letter; otherwise `\` is itself and `c` follows.
                if let Some(letter) = self.peek_at(2).filter(|&l| is_ascii_letter(l)) {
                    self.pos += 3;
                    self.literal(letter % 32);
                } else {
                    self.pos += 1;
                    self.literal(BACKSLASH);
                }
            }
            _ => {
                self.pos += 1;
                match self.character_escape(false)? {
                    ClassAtom::Unit(unit) => self.literal(unit),
                    ClassAtom::Range(first, last) => self.set(UnitSet::of(&[(first, last)])),
                    ClassAtom::Set(set) => self.set(set),
                }
            }
        }
        Ok(())
    }

    /// The escapes shared by atoms and classes, at the unit after `\`
    /// (which isn't `c`, `b`, `B`, `k` with named groups, or `1`–`9` outside
    /// a class). Consumes it.
    fn character_escape(&mut self, in_class: bool) -> Result<ClassAtom, Stop> {
        let u = self.peek().ok_or(Stop::Invalid)?;
        let atom = match u {
            0x64 => ClassAtom::Set(digits()),
            0x44 => ClassAtom::Set(digits().complement()),
            0x73 => ClassAtom::Set(white_space()),
            0x53 => ClassAtom::Set(white_space().complement()),
            0x77 => ClassAtom::Set(word()),
            0x57 => ClassAtom::Set(word().complement()),
            0x66 => ClassAtom::Unit(0x0C),
            0x6E => ClassAtom::Unit(0x0A),
            0x72 => ClassAtom::Unit(0x0D),
            0x74 => ClassAtom::Unit(0x09),
            0x76 => ClassAtom::Unit(0x0B),
            0x30..=0x37 => return Ok(ClassAtom::Unit(self.octal())),
            0x6B if self.named && in_class => return Err(Stop::Invalid),
            0x78 => match (
                self.peek_at(1).and_then(hex_value),
                self.peek_at(2).and_then(hex_value),
            ) {
                (Some(high), Some(low)) => {
                    self.pos += 3;
                    return Ok(ClassAtom::Unit((high * 16 + low) as u16));
                }
                _ => ClassAtom::Unit(u),
            },
            0x75 => {
                let digits: Option<Vec<u32>> = (1..=4)
                    .map(|offset| self.peek_at(offset).and_then(hex_value))
                    .collect();
                match digits {
                    Some(digits) => {
                        self.pos += 5;
                        let value = digits.iter().fold(0u32, |acc, d| acc * 16 + d);
                        return Ok(ClassAtom::Unit(value as u16));
                    }
                    None => ClassAtom::Unit(u),
                }
            }
            // Every other unit escapes itself (Annex B's identity escapes).
            _ => ClassAtom::Unit(u),
        };
        self.pos += 1;
        Ok(atom)
    }

    /// A legacy octal escape at the current digit (0–7): up to three digits,
    /// at most `\377`.
    fn octal(&mut self) -> u16 {
        let first = self.peek().unwrap_or(unit(b'0')) - unit(b'0');
        self.pos += 1;
        let mut value = first;
        if let Some(d) = self.peek().filter(|&d| is_octal(d)) {
            self.pos += 1;
            value = value * 8 + (d - unit(b'0'));
            if first <= 3
                && let Some(d) = self.peek().filter(|&d| is_octal(d))
            {
                self.pos += 1;
                value = value * 8 + (d - unit(b'0'));
            }
        }
        value
    }

    fn class(&mut self) -> Result<(), Stop> {
        self.pos += 1;
        let negated = self.eat(CARET);
        // The class's ranges as parsed; only the writing pass keeps them.
        let mut ranges: Vec<(u16, u16)> = Vec::new();
        loop {
            match self.peek() {
                None => return Err(Stop::Invalid),
                Some(CLOSE_BRACKET) => {
                    self.pos += 1;
                    break;
                }
                Some(_) => {}
            }
            let first = self.class_atom()?;
            let range =
                self.peek() == Some(DASH) && self.peek_at(1).is_some_and(|u| u != CLOSE_BRACKET);
            if !range {
                self.add_atom(&mut ranges, first);
                continue;
            }
            self.pos += 1;
            let second = self.class_atom()?;
            match (first, second) {
                (ClassAtom::Unit(a), ClassAtom::Unit(b)) => {
                    if a > b {
                        return Err(Stop::Invalid);
                    }
                    self.add_atom(&mut ranges, ClassAtom::Range(a, b));
                }
                // Annex B: a range with a class escape at either end is the
                // two ends and a literal `-`.
                (first, second) => {
                    self.add_atom(&mut ranges, first);
                    self.add_atom(&mut ranges, second);
                    self.add_atom(&mut ranges, ClassAtom::Unit(DASH));
                }
            }
        }
        if self.mode != Mode::Check {
            let mut set = UnitSet::of(&ranges);
            if self.flags.ignore_case {
                set = set.case_closed(&mut self.work);
            }
            if negated {
                set = set.complement();
            }
            self.emit_set(set);
        }
        self.last = Last::Atom;
        Ok(())
    }

    fn add_atom(&self, ranges: &mut Vec<(u16, u16)>, atom: ClassAtom) {
        if self.mode == Mode::Check {
            return;
        }
        match atom {
            ClassAtom::Unit(u) => ranges.push((u, u)),
            ClassAtom::Range(a, b) => ranges.push((a, b)),
            ClassAtom::Set(set) => ranges.extend_from_slice(set.ranges()),
        }
    }

    fn class_atom(&mut self) -> Result<ClassAtom, Stop> {
        let u = self.peek().ok_or(Stop::Invalid)?;
        self.pos += 1;
        if u != BACKSLASH {
            return Ok(ClassAtom::Unit(u));
        }
        let escaped = self.peek().ok_or(Stop::Invalid)?;
        match escaped {
            0x62 => {
                self.pos += 1;
                Ok(ClassAtom::Unit(0x08))
            }
            0x63 => {
                // `\cX` with a letter, a digit or `_` (Annex B in a class);
                // otherwise `\` is itself and `c` follows.
                match self.peek_at(1) {
                    Some(l) if is_ascii_letter(l) || is_digit(l) || l == unit(b'_') => {
                        self.pos += 2;
                        Ok(ClassAtom::Unit(l % 32))
                    }
                    _ => Ok(ClassAtom::Unit(BACKSLASH)),
                }
            }
            _ => self.character_escape(true),
        }
    }

    /// A group name after `<`, through `>`, as code points: ECMAScript's
    /// RegExpIdentifierName, with `\u` escapes and surrogate pairs joined.
    fn group_name(&mut self) -> Result<Vec<u32>, Stop> {
        let mut name = Vec::new();
        loop {
            let c = match self.peek().ok_or(Stop::Invalid)? {
                GREATER => {
                    self.pos += 1;
                    break;
                }
                BACKSLASH => {
                    self.pos += 1;
                    if !self.eat(unit(b'u')) {
                        return Err(Stop::Invalid);
                    }
                    self.name_escape()?
                }
                lead @ 0xD800..=0xDBFF => {
                    self.pos += 1;
                    match self.peek() {
                        Some(trail @ 0xDC00..=0xDFFF) => {
                            self.pos += 1;
                            pair(lead, trail)
                        }
                        _ => u32::from(lead),
                    }
                }
                u => {
                    self.pos += 1;
                    u32::from(u)
                }
            };
            let ok = if name.is_empty() {
                is_id_start(c)
            } else {
                is_id_part(c)
            };
            if !ok {
                return Err(Stop::Invalid);
            }
            name.push(c);
        }
        if name.is_empty() {
            return Err(Stop::Invalid);
        }
        Ok(name)
    }

    /// After `\u` in a group name: `XXXX` (a lead surrogate may take a
    /// following `\uXXXX` trail) or `{X…}` up to U+10FFFF.
    fn name_escape(&mut self) -> Result<u32, Stop> {
        if self.eat(OPEN_BRACE) {
            let mut value: u32 = 0;
            let mut any = false;
            while let Some(d) = self.peek().and_then(hex_value) {
                self.pos += 1;
                any = true;
                value = value.saturating_mul(16).saturating_add(d);
            }
            if !any || value > 0x10_FFFF || !self.eat(CLOSE_BRACE) {
                return Err(Stop::Invalid);
            }
            return Ok(value);
        }
        let value = self.hex4().ok_or(Stop::Invalid)?;
        if (0xD800..=0xDBFF).contains(&value)
            && self.peek() == Some(BACKSLASH)
            && self.peek_at(1) == Some(unit(b'u'))
        {
            let save = self.pos;
            self.pos += 2;
            match self.hex4() {
                Some(trail @ 0xDC00..=0xDFFF) => return Ok(pair(value as u16, trail as u16)),
                _ => self.pos = save,
            }
        }
        Ok(value)
    }

    fn hex4(&mut self) -> Option<u32> {
        let mut value = 0;
        for offset in 0..4 {
            value = value * 16 + self.peek_at(offset).and_then(hex_value)?;
        }
        self.pos += 4;
        Some(value)
    }
}

/// Builds the counted matcher's tree as the build pass reads the pattern.
struct Builder {
    nodes: Vec<Node>,
    /// The open groups, innermost last; the first is the whole pattern.
    open: Vec<OpenGroup>,
    /// Capturing groups opened so far.
    groups: usize,
    /// For each name id, the groups bearing that name.
    named: Vec<Vec<usize>>,
    /// `\k<name>` nodes, with their names, to resolve once every group is known.
    pending: Vec<(usize, Vec<u32>)>,
    /// The tree's bytes so far: its nodes, the terms listing them, its sets'
    /// ranges, its pending names, and what its parts charge the compile.
    bytes: usize,
    /// The compile's sizes so far (see [`Charge`]).
    charge: Charge,
}

struct OpenGroup {
    kind: TreeGroup,
    alternatives: Vec<Vec<usize>>,
    current: Vec<usize>,
    /// The number the next capturing group inside it takes, or its own.
    first: usize,
}

impl Builder {
    fn new() -> Self {
        Builder {
            nodes: Vec::new(),
            open: vec![OpenGroup {
                kind: TreeGroup::Plain,
                alternatives: Vec::new(),
                current: Vec::new(),
                first: 1,
            }],
            groups: 0,
            named: Vec::new(),
            pending: Vec::new(),
            bytes: Charge::ROOT.bytes()
                + Charge::group(TreeGroup::Plain).bytes()
                + std::mem::size_of::<Node>(),
            charge: {
                let mut charge = Charge::ROOT;
                charge.add(Charge::group(TreeGroup::Plain));
                charge
            },
        }
    }

    /// Add what a part of the tree charges the compile.
    fn charge(&mut self, charge: Charge) {
        self.charge.add(charge);
        self.bytes = self.bytes.saturating_add(charge.bytes());
    }

    fn term(&mut self, node: Node) {
        let extra = match &node {
            Node::Set(set) => std::mem::size_of_val(set.ranges()),
            _ => 0,
        };
        let charge = match &node {
            Node::Set(_) => {
                let mut charge = Charge::ATOM;
                charge.add(Charge::SET);
                charge
            }
            Node::Assert(_) | Node::Backref { .. } => Charge::ATOM,
            Node::Group { kind, .. } => Charge::group(*kind),
            Node::Repeat { .. } => Charge::REPEAT,
        };
        self.charge(charge);
        self.bytes = self
            .bytes
            .saturating_add(std::mem::size_of::<Node>() + std::mem::size_of::<usize>() + extra);
        let id = self.nodes.len();
        self.nodes.push(node);
        if let Some(group) = self.open.last_mut() {
            group.current.push(id);
        }
    }

    fn alternative(&mut self) {
        self.bytes = self.bytes.saturating_add(std::mem::size_of::<Vec<usize>>());
        self.charge(Charge::ALTERNATIVE);
        if let Some(group) = self.open.last_mut() {
            let current = std::mem::take(&mut group.current);
            group.alternatives.push(current);
        }
    }

    fn open(&mut self, kind: GroupKind) {
        let kind = match kind {
            GroupKind::Plain => TreeGroup::Plain,
            GroupKind::Capture => {
                self.groups += 1;
                TreeGroup::Capture(self.groups)
            }
            GroupKind::Named(id) => {
                self.groups += 1;
                let id = id as usize;
                if self.named.len() <= id {
                    self.named.resize_with(id + 1, Vec::new);
                }
                self.named[id].push(self.groups);
                // Its place in the name's list, and (at most) its name's register.
                self.bytes = self.bytes.saturating_add(std::mem::size_of::<usize>());
                self.charge(Charge::NAME);
                TreeGroup::Capture(self.groups)
            }
            GroupKind::Lookahead { negate } => TreeGroup::Look {
                behind: false,
                negate,
            },
            GroupKind::Lookbehind { negate } => TreeGroup::Look {
                behind: true,
                negate,
            },
        };
        let first = match kind {
            TreeGroup::Capture(group) => group,
            _ => self.groups + 1,
        };
        self.open.push(OpenGroup {
            kind,
            alternatives: Vec::new(),
            current: Vec::new(),
            first,
        });
    }

    fn close(&mut self) {
        // The parser closes only groups it opened, never the whole pattern.
        if self.open.len() < 2 {
            return;
        }
        let Some(mut group) = self.open.pop() else {
            return;
        };
        group.alternatives.push(group.current);
        self.term(Node::Group {
            kind: group.kind,
            alternatives: group.alternatives,
            captures: (group.first, self.groups + 1),
        });
    }

    /// Repeat the last term, which the parser has checked can be repeated.
    fn quantify(&mut self, (min, max): (u64, u64), greedy: bool) {
        let Some(body) = self.open.last_mut().and_then(|group| group.current.pop()) else {
            return;
        };
        let captures = match &self.nodes[body] {
            Node::Group { captures, .. } => *captures,
            _ => (0, 0),
        };
        self.term(Node::Repeat {
            min,
            max,
            greedy,
            body,
            captures,
        });
    }

    fn named_reference(&mut self, name: Vec<u32>, ignore_case: bool) {
        self.bytes = self
            .bytes
            .saturating_add(std::mem::size_of_val(name.as_slice()));
        self.term(Node::Backref {
            reference: Reference::Name(usize::MAX),
            ignore_case,
        });
        self.pending.push((self.nodes.len() - 1, name));
    }

    /// The finished tree; `names` gives each group name's id.
    fn finish(mut self, names: &HashMap<Vec<u32>, u32>) -> Tree {
        for (node, name) in std::mem::take(&mut self.pending) {
            if let (Some(&id), Node::Backref { reference, .. }) =
                (names.get(&name), &mut self.nodes[node])
            {
                *reference = Reference::Name(id as usize);
            }
        }
        let mut alternatives = Vec::new();
        for mut group in self.open.drain(..) {
            group.alternatives.push(group.current);
            alternatives = group.alternatives;
        }
        let root = self.nodes.len();
        self.nodes.push(Node::Group {
            kind: TreeGroup::Plain,
            alternatives,
            captures: (1, self.groups + 1),
        });
        Tree {
            nodes: self.nodes,
            root,
            groups: self.groups,
            named: self.named,
            #[cfg(test)]
            bytes: self.bytes,
            charge: self.charge,
        }
    }
}

fn pair(lead: u16, trail: u16) -> u32 {
    0x1_0000 + ((u32::from(lead) - 0xD800) << 10) + (u32::from(trail) - 0xDC00)
}

/// IdentifierStartChar: ID_Start, `$` or `_` (ECMAScript, as V8 reads it).
fn is_id_start(c: u32) -> bool {
    c == u32::from(b'$') || c == u32::from(b'_') || in_table(ID_START, c)
}

/// IdentifierPartChar: ID_Continue, `$`, ZWNJ or ZWJ. (ID_Continue holds `_`.)
fn is_id_part(c: u32) -> bool {
    matches!(c, 0x24 | 0x200C | 0x200D) || in_table(ID_CONTINUE, c)
}

fn in_table(table: &[(u32, u32)], c: u32) -> bool {
    table
        .binary_search_by(|&(first, last)| {
            if last < c {
                std::cmp::Ordering::Less
            } else if first > c {
                std::cmp::Ordering::Greater
            } else {
                std::cmp::Ordering::Equal
            }
        })
        .is_ok()
}

/// `n` as decimal digits, for comparing with a pattern's digits.
fn decimal(n: u64) -> Vec<u16> {
    n.to_string().bytes().map(u16::from).collect()
}

/// Whether the decimal digits `a` are a smaller number than `b`, at any length.
fn digits_less(a: &[u16], b: &[u16]) -> bool {
    let trim = |d: &[u16]| -> usize { d.iter().take_while(|&&u| u == unit(b'0')).count() };
    let (a, b) = (&a[trim(a)..], &b[trim(b)..]);
    (a.len(), a) < (b.len(), b)
}

/// Decimal digits as a number, saturating at `u64::MAX`.
fn saturating_count(digits: &[u16]) -> u64 {
    digits.iter().fold(0u64, |value, &d| {
        value
            .saturating_mul(10)
            .saturating_add(u64::from(d - unit(b'0')))
    })
}

/// A repetition count for the engine: the count itself up to `u32::MAX`.
/// Above that, `None`: as a maximum it means "no maximum" (no value within
/// any budget is long enough to tell them apart).
fn engine_count(digits: &[u16]) -> Option<String> {
    let mut value: u64 = 0;
    for &d in digits {
        value = value
            .saturating_mul(10)
            .saturating_add(u64::from(d - unit(b'0')));
    }
    if value > u64::from(u32::MAX) {
        None
    } else {
        Some(value.to_string())
    }
}

fn line_terminators() -> UnitSet {
    UnitSet::of(&[(0x0A, 0x0A), (0x0D, 0x0D), (0x2028, 0x2029)])
}

fn digits() -> UnitSet {
    UnitSet::of(&[(0x30, 0x39)])
}

fn word() -> UnitSet {
    UnitSet::of(&[(0x30, 0x39), (0x41, 0x5A), (0x5F, 0x5F), (0x61, 0x7A)])
}

/// `\s`: ECMAScript's WhiteSpace and LineTerminator, the set
/// `String.prototype.trim` removes (U+FEFF in, U+0085 and U+180E out).
fn white_space() -> UnitSet {
    UnitSet::of(&[
        (0x09, 0x0D),
        (0x20, 0x20),
        (0xA0, 0xA0),
        (0x1680, 0x1680),
        (0x2000, 0x200A),
        (0x2028, 0x2029),
        (0x202F, 0x202F),
        (0x205F, 0x205F),
        (0x3000, 0x3000),
        (0xFEFF, 0xFEFF),
    ])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn white_space_is_what_trim_removes() {
        let set = white_space();
        for unit in 0..=u16::MAX {
            let trims = char::from_u32(u32::from(unit)).is_some_and(crate::js::is_js_whitespace);
            assert_eq!(set.contains(unit), trims, "{unit:#06x}");
        }
    }

    fn validity(pattern: &str) -> bool {
        let units: Vec<u16> = pattern.encode_utf16().collect();
        translate(&units, usize::MAX) != Translation::Invalid
    }

    /// #271 review B2: group names follow ID_Start and ID_Continue, as V8
    /// does, not Rust's Alphabetic and Alphanumeric.
    #[test]
    fn group_names_follow_id_start_and_id_continue() {
        // U+0345 is Other_Alphabetic but not ID_Start; ² is Numeric but not ID_Continue.
        assert!(!validity("(?<\u{345}>x)"));
        assert!(!validity("(?<a\u{B2}>x)"));
        // A combining mark (Mn) and a connector (Pc) continue a name.
        assert!(validity("(?<a\u{300}>x)"));
        assert!(validity("(?<a\u{203F}>x)"));
        // Other_ID_Start, Other_ID_Continue and a letter number (V8 accepts;
        // JavaScriptCore throws on them).
        assert!(validity("(?<\u{2118}>x)"));
        assert!(validity("(?<\u{309B}>x)"));
        assert!(validity("(?<a\u{B7}>x)"));
        assert!(validity("(?<\u{2160}>x)"));
        // ASCII, `$`, `_`, ZWNJ and ZWJ as before; a digit can't start a name.
        assert!(validity("(?<$_a1\u{200C}\u{200D}>x)"));
        assert!(!validity("(?<1a>x)"));
        // U+2E2F is Lm but Pattern_Syntax, so not ID_Start (V8 throws;
        // JavaScriptCore accepts it).
        assert!(!validity("(?<\u{2E2F}>x)"));
        assert!(!validity("(?<\u{1F600}>x)"));
        assert!(validity("(?<\u{1D49C}>x)"));
    }
}
