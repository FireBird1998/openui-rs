//! Structured inputs shared by the schema oracle and the coverage fuzzer.

use serde_json::{Map, Value as Json, json};

struct Rng(u64);
impl Rng {
    fn below(&mut self, n: usize) -> usize {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        (self.0 % n.max(1) as u64) as usize
    }
}

fn random_node(rng: &mut Rng, names: &[&str], depth: usize) -> Json {
    let target = |rng: &mut Rng| json!(format!("#/$defs/{}", names[rng.below(names.len())]));
    match rng.below(if depth == 0 { 6 } else { 11 }) {
        0 => json!({"type": "string"}),
        1 => json!({"$ref": target(rng)}),
        2 => json!(rng.below(3)),
        3 => json!("text"),
        4 => json!(false),
        5 => json!({}),
        6 => json!({"$ref": target(rng), "sibling": random_node(rng, names, depth - 1)}),
        7 => {
            json!({"$ref": random_node(rng, names, depth - 1), "x": random_node(rng, names, depth - 1)})
        }
        8 => json!([
            random_node(rng, names, depth - 1),
            random_node(rng, names, depth - 1)
        ]),
        9 => json!({"anyOf": [random_node(rng, names, depth - 1), {"$ref": target(rng)}]}),
        _ => json!({
            "type": "object",
            "properties": {"a": random_node(rng, names, depth - 1), "b": random_node(rng, names, depth - 1)},
            "default": random_node(rng, names, depth - 1),
        }),
    }
}

pub(crate) fn schema(seed: u64) -> Json {
    let mut rng = Rng(seed.max(1));
    let names = [
        "A",
        "B",
        "C",
        "ActionExpression",
        "OpenUrl",
        "Box",
        "Missing",
        "Empty",
        "False",
    ];
    let mut defs = Map::new();
    let mut actions = Map::new();
    for name in ["A", "B", "C", "ActionExpression", "OpenUrl"] {
        if rng.below(5) > 0 {
            defs.insert(name.into(), random_node(&mut rng, &names, 3));
        }
        if name.len() == 1 {
            actions.insert(
                name.into(),
                json!({"params": {"type": "object", "properties": {
                    "p": random_node(&mut rng, &names, 3),
                    "q": random_node(&mut rng, &names, 3),
                }}}),
            );
        }
    }
    let modern = rng.below(2) == 0;
    let (empty, falsy) = if modern {
        ("Empty", "False")
    } else {
        ("ActionExpression", "OpenUrl")
    };
    defs.insert(empty.into(), json!({}));
    defs.insert(falsy.into(), json!(false));
    defs.insert("Box".into(), json!({"properties": {
        "empty": {"$ref": format!("#/$defs/{empty}"), "type": "number", "default": rng.below(10)},
        "falsy": {"$ref": format!("#/$defs/{falsy}"), "type": "boolean", "default": rng.below(2) == 0},
        "random": random_node(&mut rng, &names, 3),
    }}));
    if modern {
        // A small shared DAG and a chain with overrides, read in array items.
        // Both follow the same paths as the larger scaling witnesses.
        defs.insert("P0".into(), json!({"value": "leaf", "4": 4}));
        defs.insert("K0".into(), json!({"enum": ["x"]}));
        let depth = 1 + rng.below(4);
        for i in 1..=depth {
            let pair = format!("#/$defs/P{}", i - 1);
            defs.insert(
                format!("P{i}"),
                json!({"a": {"$ref": pair}, "b": {"$ref": pair}}),
            );
            defs.insert(
                format!("K{i}"),
                json!({"$ref": format!("#/$defs/K{}", i - 1), format!("k{i}"): i}),
            );
        }
        let items = match rng.below(4) {
            0 => Some(json!({"enum": [{"$ref": format!("#/$defs/P{depth}"), "1": 1}, "x"]})),
            1 => Some(json!({"const": {"$ref": format!("#/$defs/P{depth}"), "1": 1}})),
            2 => Some(json!({"$ref": format!("#/$defs/K{depth}")})),
            _ => None,
        };
        if let Some(items) = items {
            defs.get_mut("Box").expect("Box defined above")["properties"]["random"] =
                json!({"type": "array", "items": items});
        }
    }
    let mut schema = json!({"$defs": defs, "actions": actions});
    if modern {
        schema["properties"] = json!({"Box": {}});
    }
    schema
}
