//! Prints the core's compact JSON for each of a set of pie props objects,
//! with its byte length: the oracle for OpenUINative's pie input size, a lower
//! bound on these lengths. Run from the repository root:
//!
//!   cargo run -q -p openui-runtime --example pie_input_oracle > swift/OpenUINative/Tests/Fixtures/pie-input-oracle.json
use openui_lang::parse_json;
use openui_runtime::{Value, value_to_json};

fn main() {
    let backspaces = "\\b".repeat(1024);
    // (class, props as JSON text, whether the measure must equal the core's length)
    let cases: Vec<(&str, String, bool)> = vec![
        ("plain ASCII", r#"{"labels":["Peach","Plum"],"values":[7,3],"variant":"donut"}"#.into(), true),
        ("true, false and null", r#"{"labels":[true,false,null],"values":[1,2,3]}"#.into(), true),
        ("nested empty containers", r#"{"labels":[[],{},[[]],[{}]],"values":[]}"#.into(), true),
        ("shared string", r#"{"labels":["same","same","same"],"values":[1,1,1]}"#.into(), true),
        ("escape \\\"", r#"{"labels":["a\"b"]}"#.into(), false),
        ("escape \\\\", r#"{"labels":["a\\b"]}"#.into(), false),
        ("solidus /", r#"{"labels":["a\/b"]}"#.into(), true),
        ("escape \\b", r#"{"labels":["a\bb"]}"#.into(), false),
        ("escape \\f", r#"{"labels":["a\fb"]}"#.into(), false),
        ("escape \\n", r#"{"labels":["a\nb"]}"#.into(), false),
        ("escape \\r", r#"{"labels":["a\rb"]}"#.into(), false),
        ("escape \\t", r#"{"labels":["a\tb"]}"#.into(), false),
        ("control \\u0001", r#"{"labels":["a\u0001b"]}"#.into(), false),
        ("control \\u001f", r#"{"labels":["a\u001fb"]}"#.into(), false),
        ("DEL \\u007f", r#"{"labels":["a\u007fb"]}"#.into(), true),
        ("non-ASCII, 2 bytes", r#"{"labels":["é"]}"#.into(), true),
        ("non-ASCII, 3 bytes", r#"{"labels":["€"]}"#.into(), true),
        ("non-ASCII, 4 bytes", r#"{"labels":["😀"]}"#.into(), true),
        ("long number", r#"{"values":[123456.789]}"#.into(), false),
        ("exponent, large", r#"{"values":[1e300]}"#.into(), false),
        ("exponent, small", r#"{"values":[1.5e-7]}"#.into(), false),
        ("negative zero", r#"{"values":[-0]}"#.into(), false),
        ("integer past 2^53", r#"{"values":[9007199254740993]}"#.into(), false),
        ("element in labels", r#"{"labels":[{"type":"element","typeName":"Slice","props":{"category":"A","value":1},"partial":false,"hasDynamicProps":false,"statementId":"s1"}]}"#.into(), false),
        ("finding 1: 1,024 backspaces", format!(r#"{{"labels":["{backspaces}"],"values":[1]}}"#), false),
    ];
    // The output is written with the core's own string writer too.
    let text = |s: &str| value_to_json(&Value::Str(s.to_owned())).expect("string");
    let mut rows = Vec::new();
    for (class, props, exact) in cases {
        let value = Value::from_json(&parse_json(&props).expect(class));
        let core = value_to_json(&value).expect(class);
        rows.push(format!(
            "  {{\"class\": {}, \"core\": {}, \"coreBytes\": {}, \"exact\": {}}}",
            text(class),
            text(&core),
            core.len(),
            exact
        ));
    }
    println!("[\n{}\n]", rows.join(",\n"));
}
