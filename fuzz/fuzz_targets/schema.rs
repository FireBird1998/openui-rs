//! Generate host schemas with data references and parse against them.
#![no_main]

mod checks;
#[path = "../../crates/openui-lang/src/library/fuzz_schema.rs"]
mod fuzz_schema;

use libfuzzer_sys::fuzz_target;
use openui_lang::{Library, Limits, parse_with_limits};

fuzz_target!(|data: &[u8]| {
    let mut seed = [0; 8];
    let len = seed.len().min(data.len());
    seed[..len].copy_from_slice(&data[..len]);
    let schema = fuzz_schema::schema(u64::from_le_bytes(seed));
    let library = Library::from_json_schema(&schema);
    for source in [
        "root = Box(\"bad\", 1, {a: 1, b: [null, \"bad\"]})",
        "root = Box(1, false, [1, \"bad\"])",
        "root = Box(1, false, [\"x\", \"bad\", \"x\"])",
    ] {
        for limits in [Limits::DEFAULT, checks::SMALL] {
            let result = parse_with_limits(source, &library, None, limits);
            checks::check(source.len(), limits, &result);
        }
    }
});
