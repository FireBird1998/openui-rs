//! A very wide malformed host JSON text, refused by the reader: the values
//! read so far are freed in auxiliary memory bounded independently of their
//! width (#234, #285). Each reader is held to what reading the whole text
//! took, so a pending list in proportion to the width fails either way.

/// The array test's thread peaks at 80,347,536 bytes (76.6 MiB, 55% of this
/// cap) reading the whole text through `parse_json`, the text itself
/// included. A pending list holding every child (72 bytes each, 72 MiB at
/// this width), as `free_json` built before #285, takes that past the cap.
#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(140 * 1024 * 1024);

#[test]
fn refusing_a_wide_malformed_array_frees_what_was_read_in_bounded_memory() {
    let whole = wide_text(1 << 20, '[', ']', |_| String::new());
    check_both_readers("array", ']', &whole);
}

#[test]
fn refusing_a_wide_malformed_object_frees_what_was_read_in_bounded_memory() {
    let whole = wide_text(1 << 18, '{', '}', |index| format!("\"{index}\":"));
    check_both_readers("object", '}', &whole);
}

/// Reads `whole` without its closing bracket, then `whole`, through the
/// reader that frees with `free_json` and the host-value reader, whose values
/// free themselves. The refusal is read first, so a freeing fault breaks the
/// cap while it is measured, not while the whole text is freed.
fn check_both_readers(shape: &str, close: char, whole: &str) {
    let malformed = &whole[..whole.len() - 1];

    let (refused, malformed_peak) = measure(|| openui_lang::parse_json(malformed));
    refused_at_the_end(shape, "parse_json", close, malformed, refused);
    let (read, whole_peak) = measure(|| openui_lang::parse_json(whole));
    openui_lang::free_json(read.expect("the whole text reads"));
    check(shape, "parse_json", whole_peak, malformed_peak);

    let (refused, malformed_peak) = measure(|| openui_lang::parse_json_value(malformed, 800));
    refused_at_the_end(shape, "parse_json_value", close, malformed, refused);
    let (read, whole_peak) = measure(|| openui_lang::parse_json_value(whole, 800));
    drop(read.expect("the whole text reads"));
    check(shape, "parse_json_value", whole_peak, malformed_peak);
}

/// The reader refused with a syntax error, not its depth limit, exactly where
/// the closing bracket is missing: the byte just past the last child, which
/// it reaches only after reading every child into the wide collection.
fn refused_at_the_end<T>(
    shape: &str,
    reader: &str,
    close: char,
    malformed: &str,
    refused: Result<T, openui_lang::JsonError>,
) {
    let Err(error) = refused else {
        panic!("{shape}, {reader}: the text without its closing bracket was read");
    };
    assert!(!error.depth_limited(), "{shape}, {reader}: {error}");
    let expected = format!("expected , or {close} at byte {}", malformed.len());
    assert_eq!(error.to_string(), expected, "{shape}, {reader}");
}

/// Refusing peaks within 16 KiB of what reading the whole text peaked at,
/// either way. Above that, freeing took memory in proportion to the width.
/// Below it, the reader refused before it had built the wide collection,
/// whatever its error says.
fn check(shape: &str, reader: &str, whole_peak: usize, malformed_peak: usize) {
    let sample = format!(
        "{shape}, {reader}: {whole_peak} bytes peak reading the whole text, \
         {malformed_peak} refusing it without its closing bracket"
    );
    eprintln!("{sample}");
    assert!(malformed_peak <= whole_peak + 16 * 1024, "{sample}");
    assert!(malformed_peak + 16 * 1024 >= whole_peak, "{sample}");
}

/// `[[0],0,0,…]` or `{"0":[0],"1":0,…}`: one child in 64 is an array, so
/// freeing has collections to visit beside the leaves it drops in place.
fn wide_text(width: usize, open: char, close: char, key: impl Fn(usize) -> String) -> String {
    let mut text = String::new();
    text.push(open);
    for index in 0..width {
        if index > 0 {
            text.push(',');
        }
        text.push_str(&key(index));
        text.push_str(if index.is_multiple_of(64) { "[0]" } else { "0" });
    }
    text.push(close);
    text
}

/// What `read` returns, and the peak live bytes above those live before it.
/// The result is still live at the peak; the caller frees it afterwards.
fn measure<T>(read: impl FnOnce() -> T) -> (T, usize) {
    test_alloc::reset_peak();
    let before = test_alloc::peak();
    let outcome = read();
    (outcome, test_alloc::peak() - before)
}
