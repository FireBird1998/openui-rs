//! Sets of UTF-16 units, JavaScript's non-Unicode case folding over them, and
//! how a set is written for the linear engine.
//!
//! A JavaScript pattern without the `u` flag matches UTF-16 units, so every
//! class, escape and literal is a set of units here. The engine reads the
//! value one unit per scalar: a surrogate becomes the core's stand-in
//! (U+10F800 + unit − U+D800, see `js.rs`), every other unit its own scalar.

use std::collections::{BTreeMap, HashSet};
use std::fmt::Write as _;
use std::sync::OnceLock;

/// The first stand-in scalar: a surrogate `u` reads as `STAND_IN + u - 0xD800`.
const STAND_IN: u32 = 0x10_F800;

/// The scalar the engine reads for one UTF-16 unit.
pub(super) fn unit_scalar(unit: u16) -> u32 {
    if (0xD800..=0xDFFF).contains(&unit) {
        STAND_IN + u32::from(unit - 0xD800)
    } else {
        u32::from(unit)
    }
}

/// A set of UTF-16 units: sorted, disjoint, non-adjacent inclusive ranges.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(super) struct UnitSet {
    ranges: Vec<(u16, u16)>,
}

impl UnitSet {
    pub(super) fn single(unit: u16) -> Self {
        UnitSet {
            ranges: vec![(unit, unit)],
        }
    }

    pub(super) fn all() -> Self {
        UnitSet {
            ranges: vec![(0, u16::MAX)],
        }
    }

    /// The set of the given ranges, in any order, overlapping or not.
    pub(super) fn of(ranges: &[(u16, u16)]) -> Self {
        let mut set = UnitSet {
            ranges: ranges.to_vec(),
        };
        set.normalize();
        set
    }

    /// The set's ranges, sorted and disjoint.
    pub(super) fn ranges(&self) -> &[(u16, u16)] {
        &self.ranges
    }

    /// Every unit not in the set.
    pub(super) fn complement(&self) -> Self {
        let mut ranges = Vec::with_capacity(self.ranges.len() + 1);
        let mut next: u32 = 0;
        for &(first, last) in &self.ranges {
            if u32::from(first) > next {
                ranges.push((next as u16, first - 1));
            }
            next = u32::from(last) + 1;
        }
        if next <= u32::from(u16::MAX) {
            ranges.push((next as u16, u16::MAX));
        }
        UnitSet { ranges }
    }

    /// Whether `unit` is in the set: a binary search, at most 15 halvings
    /// (a set holds at most 32,768 disjoint, non-adjacent ranges).
    pub(super) fn contains(&self, unit: u16) -> bool {
        self.ranges
            .binary_search_by(|&(first, last)| {
                if last < unit {
                    std::cmp::Ordering::Less
                } else if first > unit {
                    std::cmp::Ordering::Greater
                } else {
                    std::cmp::Ordering::Equal
                }
            })
            .is_ok()
    }

    /// The set closed under JavaScript's non-Unicode `Canonicalize`: every
    /// unit whose canonical form is the canonical form of a member. This is
    /// what a class (before any `^`), an escape or a literal matches inside
    /// `(?i:…)`. Adds one to `work` for each member that has another case,
    /// which is what the closure costs beyond the set's own ranges.
    pub(super) fn case_closed(&self, work: &mut usize) -> Self {
        let table = case_table();
        let mut ranges = self.ranges.clone();
        let mut seen: HashSet<u16> = HashSet::new();
        for &(first, last) in &self.ranges {
            let start = table.cased.partition_point(|&unit| unit < first);
            for &unit in table.cased[start..]
                .iter()
                .take_while(|&&unit| unit <= last)
            {
                *work = work.saturating_add(1);
                let class = table.class_of[usize::from(unit)];
                if seen.insert(class) {
                    let members = table
                        .classes
                        .get(usize::from(class))
                        .map_or(&[][..], |m| &m[..]);
                    ranges.extend(members.iter().map(|&member| (member, member)));
                }
            }
        }
        UnitSet::of(&ranges)
    }

    /// Write the set as one atom of the translator's output grammar: a
    /// `\x{…}` literal for one unit, else a class of `\x{…}` literals and
    /// ranges over the scalars the engine reads. A range of units across the
    /// surrogate block splits so its middle covers the stand-ins. The empty
    /// set is `[^\x{0}-\x{10FFFF}]`, which matches nothing.
    pub(super) fn write(&self, out: &mut String) {
        if let [(first, last)] = self.ranges[..]
            && first == last
        {
            write_scalar(out, unit_scalar(first));
            return;
        }
        if self.ranges.is_empty() {
            out.push_str("[^\\x{0}-\\x{10FFFF}]");
            return;
        }
        out.push('[');
        for &(first, last) in &self.ranges {
            for (first, last) in split_surrogates(first, last) {
                write_scalar(out, first);
                if last != first {
                    out.push('-');
                    write_scalar(out, last);
                }
            }
        }
        out.push(']');
    }

    fn normalize(&mut self) {
        self.ranges.sort_unstable();
        let mut merged: Vec<(u16, u16)> = Vec::with_capacity(self.ranges.len());
        for &(first, last) in &self.ranges {
            match merged.last_mut() {
                Some(prev) if u32::from(first) <= u32::from(prev.1) + 1 => {
                    prev.1 = prev.1.max(last);
                }
                _ => merged.push((first, last)),
            }
        }
        self.ranges = merged;
    }
}

fn write_scalar(out: &mut String, scalar: u32) {
    // Writing to a String can't fail.
    let _ = write!(out, "\\x{{{scalar:X}}}");
}

/// The scalar ranges a range of units reads as: up to three, because the
/// surrogates (U+D800–U+DFFF) read as the stand-ins at the top of plane 16.
fn split_surrogates(first: u16, last: u16) -> impl Iterator<Item = (u32, u32)> {
    let (first, last) = (u32::from(first), u32::from(last));
    let below = (first <= 0xD7FF).then(|| (first, last.min(0xD7FF)));
    let surrogates = (first <= 0xDFFF && last >= 0xD800).then(|| {
        (
            STAND_IN + first.max(0xD800) - 0xD800,
            STAND_IN + last.min(0xDFFF) - 0xD800,
        )
    });
    let above = (last >= 0xE000).then(|| (first.max(0xE000), last));
    below.into_iter().chain(surrogates).chain(above)
}

/// ECMAScript's `Canonicalize(rer, ch)` with neither the `u` nor the `v`
/// flag: the unit's full uppercase mapping when that is exactly one unit,
/// except that nothing outside ASCII maps into ASCII (so `ſ` stays `ſ` and
/// the Kelvin sign stays itself). A surrogate is its own canonical form.
pub(super) fn canonicalize(unit: u16) -> u16 {
    let Some(c) = char::from_u32(u32::from(unit)) else {
        return unit;
    };
    let mut upper = c.to_uppercase();
    let (Some(first), None) = (upper.next(), upper.next()) else {
        return unit;
    };
    let Ok(cu) = u16::try_from(u32::from(first)) else {
        return unit;
    };
    if unit >= 128 && cu < 128 { unit } else { cu }
}

/// The units that share their canonical form with another unit.
struct CaseTable {
    /// Each set of two or more units sharing one canonical form.
    classes: Vec<Box<[u16]>>,
    /// Every unit in one of those sets, ascending.
    cased: Vec<u16>,
    /// For each unit in `cased`, the index of its set (other units: unused).
    class_of: Box<[u16]>,
}

/// The case table, computed once from Rust's Unicode case mappings.
fn case_table() -> &'static CaseTable {
    static TABLE: OnceLock<CaseTable> = OnceLock::new();
    TABLE.get_or_init(|| {
        let mut by_canonical: BTreeMap<u16, Vec<u16>> = BTreeMap::new();
        for unit in 0..=u16::MAX {
            by_canonical
                .entry(canonicalize(unit))
                .or_default()
                .push(unit);
        }
        let classes: Vec<Box<[u16]>> = by_canonical
            .into_values()
            .filter(|class| class.len() > 1)
            .map(Vec::into_boxed_slice)
            .collect();
        let mut class_of = vec![0u16; 1 << 16].into_boxed_slice();
        let mut cased = Vec::new();
        for (index, class) in classes.iter().enumerate() {
            for &unit in class.iter() {
                class_of[usize::from(unit)] = u16::try_from(index).unwrap_or(u16::MAX);
                cased.push(unit);
            }
        }
        cased.sort_unstable();
        CaseTable {
            classes,
            cased,
            class_of,
        }
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn written(set: &UnitSet) -> String {
        let mut out = String::new();
        set.write(&mut out);
        out
    }

    #[test]
    fn complement_covers_every_unit_once() {
        let set = UnitSet::of(&[(0, 0), (10, 20), (u16::MAX, u16::MAX)]);
        let complement = set.complement();
        for unit in [0u16, 1, 9, 10, 20, 21, 0xFFFE, 0xFFFF] {
            assert_ne!(set.contains(unit), complement.contains(unit), "{unit:#x}");
        }
        assert_eq!(UnitSet::all().complement(), UnitSet::default());
        assert_eq!(UnitSet::default().complement(), UnitSet::all());
    }

    #[test]
    fn a_range_across_the_surrogate_block_covers_the_stand_ins() {
        assert_eq!(
            written(&UnitSet::of(&[(0xD000, 0xE000)])),
            "[\\x{D000}-\\x{D7FF}\\x{10F800}-\\x{10FFFF}\\x{E000}]"
        );
        assert_eq!(written(&UnitSet::single(0xDE00)), "\\x{10FE00}");
        assert_eq!(written(&UnitSet::default()), "[^\\x{0}-\\x{10FFFF}]");
    }

    #[test]
    fn canonicalize_is_non_unicode() {
        assert_eq!(canonicalize(u16::from(b'a')), u16::from(b'A'));
        // ſ uppercases to S, but nothing outside ASCII maps into ASCII.
        assert_eq!(canonicalize(0x017F), 0x017F);
        // ß uppercases to two letters, so it stays.
        assert_eq!(canonicalize(0x00DF), 0x00DF);
        assert_eq!(canonicalize(0xD800), 0xD800);
        let mut work = 0;
        let closed = UnitSet::single(u16::from(b'k')).case_closed(&mut work);
        assert_eq!(work, 1);
        assert_eq!(
            closed,
            UnitSet::of(&[
                (u16::from(b'K'), u16::from(b'K')),
                (u16::from(b'k'), u16::from(b'k'))
            ])
        );
        let e = UnitSet::single(0x00E9).case_closed(&mut work);
        assert!(e.contains(0x00C9));
    }
}
