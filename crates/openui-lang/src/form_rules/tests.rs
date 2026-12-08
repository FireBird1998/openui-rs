use super::*;

fn limits() -> PatternLimits {
    PatternLimits::new(u64::MAX, 64 << 20, u64::MAX)
}

fn translated(pattern: &str) -> Translation {
    translate(&utf16_units(pattern).collect::<Vec<u16>>(), usize::MAX)
}

fn linear(pattern: &str) -> String {
    match translated(pattern) {
        Translation::Linear(out) => out,
        other => panic!("{pattern:?}: {other:?}"),
    }
}

/// Whether `out` stays inside the translator's output grammar (see
/// `pattern.rs`): `\x{H}` literals and classes of them, `(?:`…`)`, `|`,
/// counts after an atom or group, `^`, `$`, `(?-u:\b)` and `(?-u:\B)`.
/// Nothing that needs regex-syntax's Unicode tables, and no flag groups.
fn in_output_grammar(out: &str) -> Result<(), String> {
    let s = out.as_bytes();
    let mut i = 0;
    let mut depth = 0usize;
    // Whether the previous token was an atom or a group's close, so a count may follow.
    let mut countable = false;
    let scalar = |i: &mut usize| -> Result<(), String> {
        let rest = &out[*i..];
        let body = rest
            .strip_prefix("\\x{")
            .ok_or_else(|| format!("expected \\x{{ at {i} in {out:?}"))?;
        let end = body.find('}').ok_or("unclosed \\x{")?;
        let hex = &body[..end];
        if hex.is_empty() || hex.chars().any(|c| !matches!(c, '0'..='9' | 'A'..='F')) {
            return Err(format!("bad hex {hex:?} in {out:?}"));
        }
        let value = u32::from_str_radix(hex, 16).map_err(|e| e.to_string())?;
        if char::from_u32(value).is_none() {
            return Err(format!("{value:#x} is not a scalar in {out:?}"));
        }
        *i += 3 + end + 1;
        Ok(())
    };
    while i < s.len() {
        let rest = &out[i..];
        if rest.starts_with("\\x{") {
            scalar(&mut i)?;
            countable = true;
        } else if rest.starts_with("[^\\x{0}-\\x{10FFFF}]") {
            i += "[^\\x{0}-\\x{10FFFF}]".len();
            countable = true;
        } else if rest.starts_with('[') {
            i += 1;
            let mut items = 0;
            while !out[i..].starts_with(']') {
                scalar(&mut i)?;
                if out[i..].starts_with('-') {
                    i += 1;
                    scalar(&mut i)?;
                }
                items += 1;
            }
            if items == 0 {
                return Err(format!("empty class in {out:?}"));
            }
            i += 1;
            countable = true;
        } else if rest.starts_with("(?:") {
            i += 3;
            depth += 1;
            countable = false;
        } else if rest.starts_with("(?-u:\\b)") || rest.starts_with("(?-u:\\B)") {
            i += "(?-u:\\b)".len();
            countable = false;
        } else if rest.starts_with(')') {
            depth = depth
                .checked_sub(1)
                .ok_or_else(|| format!("unbalanced ) in {out:?}"))?;
            i += 1;
            countable = true;
        } else if rest.starts_with('{') {
            if !countable {
                return Err(format!("count after nothing countable in {out:?}"));
            }
            let end = rest.find('}').ok_or("unclosed count")?;
            let body = &rest[1..end];
            let (min, max) = body
                .split_once(',')
                .map_or((body, Some(body)), |(a, b)| (a, Some(b)));
            let digits = |d: &str| {
                !d.is_empty() && d.bytes().all(|b| b.is_ascii_digit()) && d.parse::<u32>().is_ok()
            };
            if !digits(min) || max.is_some_and(|m| !m.is_empty() && !digits(m)) {
                return Err(format!("bad count {body:?} in {out:?}"));
            }
            i += end + 1;
            countable = false;
        } else if rest.starts_with('|') || rest.starts_with('^') || rest.starts_with('$') {
            i += 1;
            countable = false;
        } else {
            return Err(format!("{rest:?} is outside the grammar in {out:?}"));
        }
    }
    if depth != 0 {
        return Err(format!("unclosed group in {out:?}"));
    }
    Ok(())
}

/// Every pattern the golden records, in the core's string representation.
fn golden_patterns() -> Vec<String> {
    let text =
        std::fs::read_to_string(crate::conformance_dir().join("pattern-golden.tsv")).unwrap();
    let mut patterns: Vec<String> = text
        .lines()
        .filter(|line| !line.starts_with('#'))
        .filter_map(|line| line.split('\t').nth(3))
        // The golden's literals are ASCII JSON strings with `\u` escapes.
        .map(|literal| crate::js::json_parse_string(literal).expect("a JSON string"))
        .collect();
    patterns.sort();
    patterns.dedup();
    patterns
}

#[test]
fn the_translator_emits_only_its_own_small_grammar() {
    let mut patterns = golden_patterns();
    patterns.extend(
        [
            "(?i:\\W\\w\\s\\S\\d\\D.)",
            "(?s:[^])",
            "(?i:[\\u0000-\\uFFFF])",
            "[\\ud800-\\udfff]",
            "a{4294967296}",
            "a{1,4294967296}",
            "\\b\\B^$",
            "(?:)",
            "",
        ]
        .map(String::from),
    );
    let mut linear_count = 0;
    for pattern in &patterns {
        if let Translation::Linear(out) = translated(pattern) {
            linear_count += 1;
            if let Err(why) = in_output_grammar(&out) {
                panic!("{pattern:?}: {why}");
            }
            for forbidden in [
                "\\d", "\\w", "\\s", "\\p", "\\P", "(?i", "(?m", "(?s", "(?u", ".",
            ] {
                assert!(
                    !out.contains(forbidden),
                    "{pattern:?} gave {out:?}, which holds {forbidden:?}"
                );
            }
            // And regex-syntax takes it. This build has the Unicode tables
            // (proptest turns them on); the grammar check above is what
            // shows none are needed, and the golden runs without them.
            regex_automata::util::syntax::parse(&out)
                .unwrap_or_else(|e| panic!("{pattern:?} → {out:?}: {e}"));
        }
    }
    assert!(
        linear_count > 500,
        "only {linear_count} patterns translated"
    );
}

#[test]
fn ranges_across_the_surrogate_block_cover_the_stand_ins() {
    assert_eq!(
        linear("[\u{D000}-\u{E000}]"),
        "[\\x{D000}-\\x{D7FF}\\x{10F800}-\\x{10FFFF}\\x{E000}]"
    );
    assert_eq!(
        linear("[\\ud000-\\ue000]"),
        "[\\x{D000}-\\x{D7FF}\\x{10F800}-\\x{10FFFF}\\x{E000}]"
    );
    for (value, want) in [
        ("\u{10F800}", PatternOutcome::Matches), // a lone U+D800
        ("\u{10FFFF}", PatternOutcome::Matches), // a lone U+DFFF
        ("\u{D7FF}", PatternOutcome::Matches),
        ("\u{E001}", PatternOutcome::NoMatch),
    ] {
        assert_eq!(
            test_pattern("[\u{D000}-\u{E000}]", value, limits()),
            want,
            "{value:?}"
        );
    }
    // A complement over units keeps the stand-ins too.
    assert_eq!(
        test_pattern("^[^a]$", "\u{10F800}", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern("^\\D$", "\u{10FC00}", limits()),
        PatternOutcome::Matches
    );
}

#[test]
fn astral_range_endpoints_split_into_units_before_ranges_form() {
    assert_eq!(translated("[\u{1F600}-\u{1F602}]"), Translation::Invalid);
    // `[a-😀]` is the range a–U+D83D plus U+DE00.
    assert_eq!(
        linear("[a-\u{1F600}]"),
        "[\\x{61}-\\x{D7FF}\\x{10F800}-\\x{10F83D}\\x{10FE00}]"
    );
    assert_eq!(
        test_pattern("^[a-\u{1F600}]$", "\u{10FE00}", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern("^[a-\u{1F600}]$", "b", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern("^[a-\u{1F600}]$", "\u{10FE01}", limits()),
        PatternOutcome::NoMatch
    );
    // A literal astral character is two units, so a count takes the second.
    assert_eq!(
        test_pattern("^\u{1F600}{2}$", "\u{1F600}\u{10FE00}", limits()),
        PatternOutcome::Matches
    );
}

#[test]
fn case_closure_comes_before_negation() {
    assert_eq!(
        test_pattern("(?i:[^a])", "A", limits()),
        PatternOutcome::NoMatch
    );
    assert_eq!(
        test_pattern("(?i:[^a])", "a", limits()),
        PatternOutcome::NoMatch
    );
    assert_eq!(
        test_pattern("(?i:[^a])", "b", limits()),
        PatternOutcome::Matches
    );
    let out = linear("(?i:[^a])");
    assert!(
        out.starts_with("(?:[\\x{0}-\\x{40}\\x{42}-\\x{60}\\x{62}-"),
        "{out}"
    );
    // Non-Unicode Canonicalize: ſ and the Kelvin sign fold to nothing in ASCII.
    assert_eq!(
        test_pattern("(?i:s)", "\u{17F}", limits()),
        PatternOutcome::NoMatch
    );
    assert_eq!(
        test_pattern("(?i:k)", "\u{212A}", limits()),
        PatternOutcome::NoMatch
    );
    assert_eq!(
        test_pattern("(?i:\u{E9})", "\u{C9}", limits()),
        PatternOutcome::Matches
    );
}

#[test]
fn a_genuine_plane_16_character_reads_as_the_lone_surrogate_it_collides_with() {
    // JavaScript sees U+10F800 as two units; the core reads it as a lone U+D800.
    assert_eq!(
        test_pattern("^\\ud800$", "\u{10F800}", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern("^..$", "\u{10F800}", limits()),
        PatternOutcome::NoMatch
    );
}

#[test]
fn smoke() {
    assert_eq!(
        test_pattern("^[a-z]+$", "abc", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern("^[a-z]+$", "abc1", limits()),
        PatternOutcome::NoMatch
    );
    assert_eq!(
        test_pattern("[", "abc", limits()),
        PatternOutcome::InvalidPattern
    );
    assert_eq!(
        test_pattern("(?=a)", "abc", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(test_pattern("[]", "abc", limits()), PatternOutcome::NoMatch);
    assert_eq!(
        test_pattern("[^]", "abc", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern("(?:)*", "abc", limits()),
        PatternOutcome::Matches
    );
}

#[test]
fn deep_nesting_is_refused_not_overflowed() {
    // The parser is iterative; regex-syntax refuses output nested over 250.
    let deep = format!("{}a{}", "(".repeat(10_000), ")".repeat(10_000));
    assert_eq!(
        test_pattern(&deep, "a", limits()),
        PatternOutcome::OverBudget
    );
    let unbalanced = format!("{}a{}", "(".repeat(10_000), ")".repeat(9_999));
    assert_eq!(
        test_pattern(&unbalanced, "a", limits()),
        PatternOutcome::InvalidPattern
    );
    let shallow = format!("{}a{}", "(".repeat(200), ")".repeat(200));
    assert_eq!(
        test_pattern(&shallow, "a", limits()),
        PatternOutcome::Matches
    );
}

#[test]
fn many_repeated_names_are_checked_in_near_linear_time() {
    // ES2025 lets a name repeat only in different alternatives. 20,000
    // alternatives each naming `a` is valid; the check is not quadratic.
    let alternatives = vec!["(?<a>x)"; 20_000].join("|");
    assert_eq!(
        test_pattern(&alternatives, "x", limits()),
        PatternOutcome::Matches
    );
    let sequence = "(?<a>x)(?<a>x)";
    assert_eq!(
        test_pattern(sequence, "xx", limits()),
        PatternOutcome::InvalidPattern
    );
    let nested: String =
        (0..5_000).map(|i| format!("(?<n{i}>")).collect::<String>() + &")".repeat(5_000);
    assert!(matches!(translated(&nested), Translation::Linear(_)));
}

#[test]
fn validity_and_the_fallback_never_depend_on_the_size_limit() {
    let mut patterns = golden_patterns();
    patterns.push("(?i:[^\\u00e0-\\u024f])".repeat(100_000));
    patterns.push("(?:a)".repeat(100_000) + "(");
    for pattern in &patterns {
        let units: Vec<u16> = utf16_units(pattern).collect();
        let roomy = translate(&units, usize::MAX);
        for allowance in [0, 16, 1 << 10] {
            let tight = translate(&units, allowance);
            match (&roomy, &tight) {
                (Translation::Linear(_), Translation::Linear(_) | Translation::OverBudget) => {}
                (roomy, tight) => assert_eq!(roomy, tight, "{pattern:?} at {allowance}"),
            }
        }
    }
}

/// #271 review B1: an empty match inside a multi-byte character made the
/// PikeVM search again from every later byte, so its work was quadratic
/// while the cost counted one pass. The engine now starts matches only at
/// character boundaries, so no match can end inside one and it searches
/// once: the cost bounds the work.
#[test]
fn no_match_ends_inside_a_character_so_the_engine_searches_once() {
    let value = "a-".repeat(10_000) + "a\u{e9}a";
    for pattern in ["\\B", "x|\\B", "(?:\\B)+", "\\b\\B|\\B$"] {
        assert!(
            !matches_without_utf8_filtering(pattern, &value),
            "{pattern}: a match ends inside a character, so the engine would search again"
        );
        let weight = pattern_cost(pattern, "", 64 << 20).unwrap();
        let cost = pattern_cost(pattern, &value, 64 << 20).unwrap();
        assert_eq!(cost, weight * (value.len() as u64 + 1));
        assert_eq!(
            test_pattern(
                pattern,
                &value,
                PatternLimits::new(cost, 64 << 20, u64::MAX)
            ),
            PatternOutcome::NoMatch
        );
    }
    // Still true where JavaScript says so, inside or next to non-ASCII text.
    assert_eq!(
        test_pattern("\\B", "a\u{e9}", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern("\\B", "\u{e9}\u{e9}", limits()),
        PatternOutcome::Matches
    );
    assert_eq!(
        test_pattern("a\\B", "a\u{e9}", limits()),
        PatternOutcome::NoMatch
    );
}
