//! Goldens on the component-id pending list, `conformance/pending/component-id.txt`.
//!
//! lang-core 1.3 puts a component id on every element (`"componentId":"root"`,
//! `"root.1"`). Evaluated output is pending in #490. A golden file the list names
//! is read with every `,"componentId":"…"` taken out, at whatever level of
//! JSON escaping the file holds it; nothing else changes, so the rest of each
//! comparison stays exact. Once the core writes component ids, every such
//! comparison fails until the file comes off the list, and a listed file that
//! holds no component id fails as soon as it is read.
//!
//! Std only, so every crate's tests can include it with `#[path]`.
#![allow(dead_code)] // each test binary uses a different subset

use std::collections::BTreeSet;
use std::path::{Path, PathBuf};

/// The conformance folder: `OPENUI_CONFORMANCE_DIR` when set, else the
/// repository's (every crate is in `crates/<name>`).
pub fn conformance_dir() -> PathBuf {
    match std::env::var_os("OPENUI_CONFORMANCE_DIR") {
        Some(dir) if !dir.is_empty() => PathBuf::from(dir),
        _ => Path::new(env!("CARGO_MANIFEST_DIR")).join("../../conformance"),
    }
}

/// `golden/<file>` of the conformance folder as [`read_golden`] gives it,
/// kept for the test binary's life, for code written against `include_str!`.
pub fn golden(file: &str) -> &'static str {
    Box::leak(read_golden(&conformance_dir(), file).into_boxed_str())
}

/// The pending list's path in a conformance folder.
pub fn list_path(conformance: &Path) -> PathBuf {
    conformance.join("pending").join("component-id.txt")
}

/// The golden files (relative to `golden/`) the list names.
pub fn listed(conformance: &Path) -> BTreeSet<String> {
    std::fs::read_to_string(list_path(conformance))
        .unwrap_or_default()
        .lines()
        .map(str::trim)
        .filter(|l| !l.is_empty() && !l.starts_with('#'))
        .map(str::to_owned)
        .collect()
}

/// `golden/<file>` in a conformance folder, with its component ids taken out
/// when the list names it.
pub fn read_golden(conformance: &Path, file: &str) -> String {
    let path = conformance.join("golden").join(file);
    let text =
        std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("read {}: {e}", path.display()));
    if !listed(conformance).contains(file) {
        return text;
    }
    let stripped = without_component_ids(&text);
    assert_ne!(
        stripped, text,
        "golden/{file} is on pending/component-id.txt but holds no component id: remove it"
    );
    stripped
}

/// `text` without its `"componentId":"…"` members and the comma before each,
/// at any escaping level (`,\"componentId\":\"…\"` inside a JSON string too)
/// and in pretty-printed JSON (`,\n  "componentId": "…"`). A member that is
/// not after a comma is kept. A component id is a statement name and a
/// number, so its value holds no quote or backslash; one that does panics
/// rather than being cut wrongly.
pub fn without_component_ids(text: &str) -> String {
    const KEY: &str = "componentId";
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(at) = rest.find(KEY) {
        let (before, after) = (&rest[..at], &rest[at + KEY.len()..]);
        match member(before, after) {
            Some((keep, next)) => {
                out.push_str(keep);
                rest = next;
            }
            None => {
                out.push_str(&rest[..at + KEY.len()]);
                rest = after;
            }
        }
    }
    out.push_str(rest);
    out
}

/// For a `componentId` found between `before` and `after`: what to keep of
/// `before` and where to go on in `after`, when it is a member after a comma.
fn member<'a>(before: &'a str, after: &'a str) -> Option<(&'a str, &'a str)> {
    // The backslashes before the key's opening quote give the level.
    let quoted = before.strip_suffix('"')?;
    let unescaped = quoted.trim_end_matches('\\');
    let slashes = &quoted[unescaped.len()..];
    let keep = unescaped
        .trim_end_matches([' ', '\n', '\r', '\t'])
        .strip_suffix(',')?;
    let quote = format!("{slashes}\"");
    let after = after.strip_prefix(quote.as_str())?.strip_prefix(':')?;
    let after = after.strip_prefix(' ').unwrap_or(after);
    let value = after.strip_prefix(quote.as_str())?;
    let end = value
        .find(['"', '\\'])
        .unwrap_or_else(|| panic!("an unterminated component id: {value:.80}"));
    assert!(
        end > 0 && value[end..].starts_with(quote.as_str()),
        "a component id with a quote or backslash in it: {value:.80}"
    );
    Some((keep, &value[end + quote.len()..]))
}
