//! Compare the schema fields that Swift's LibrarySpec.namedTypes writes for
//! a named type. The name (the common trailing id) is already known. Compare
//! the fields directly so a repeated type needs neither a JSON tree nor text
//! in memory, and a reference never expands its target.

use std::collections::HashMap;

use indexmap::IndexMap;
use serde_json::Value as Json;

use crate::js::{array_index, json_number};
use crate::library::SchemaWork;
use crate::library_definition::{FieldDefinition, LibraryDefinitionError, TypeDescription as Type};

enum Pair<'a> {
    Types(&'a Type, &'a Type),
    Defaults(&'a Json, &'a Json),
}

/// Cache the owner's object fields. Direct Rust declarations can repeat a
/// field many times while writing a single property, so comparing many small
/// aliases must reuse the already projected fields.
#[derive(Default)]
pub(crate) struct SchemaComparison<'a> {
    objects: HashMap<(*const FieldDefinition, usize), ObjectFields<'a>>,
}

impl<'a> SchemaComparison<'a> {
    /// A nested name is a reference in the parent's schema, and Swift validates
    /// its own body separately. Report the later occurrence to the caller.
    pub(crate) fn same_schema(
        &mut self,
        first: &'a Type,
        later: &'a Type,
        budget: &SchemaWork,
        mut nested: impl FnMut(&'a str, &'a Type),
    ) -> Result<bool, LibraryDefinitionError> {
        let mut pairs = vec![Pair::Types(first, later)];
        let charge = |steps| budget.charge(steps);
        while let Some(pair) = pairs.pop() {
            if !charge(1) {
                return Err(LibraryDefinitionError::WorkLimited);
            }
            let equal = match pair {
                Pair::Types(a, b) => self.types_equal(a, b, &mut pairs, charge, &mut nested),
                Pair::Defaults(a, b) => defaults_equal(a, b, &mut pairs, charge),
            };
            if !equal {
                return if budget.exhausted() {
                    Err(LibraryDefinitionError::WorkLimited)
                } else {
                    Ok(false)
                };
            }
        }
        Ok(true)
    }

    fn types_equal(
        &mut self,
        a: &'a Type,
        b: &'a Type,
        pairs: &mut Vec<Pair<'a>>,
        charge: impl Fn(usize) -> bool + Copy,
        nested: &mut impl FnMut(&'a str, &'a Type),
    ) -> bool {
        // A prompt-only tag does not add any schema keywords.
        if let Type::PromptNamed(_, inner) = a {
            pairs.push(Pair::Types(inner, b));
            return true;
        }
        if let Type::PromptNamed(_, inner) = b {
            pairs.push(Pair::Types(a, inner));
            return true;
        }
        if let (Some(a), Some(name)) = (reference(a), reference(b)) {
            if !charged_eq(a, name, charge) {
                return false;
            }
            if let Type::Named(_, inner) = b {
                nested(name, inner);
            }
            return true;
        }

        match (a, b) {
            (Type::String, Type::String)
            | (Type::Number, Type::Number)
            | (Type::Boolean, Type::Boolean)
            | (Type::Any | Type::Unknown, Type::Any | Type::Unknown) => true,
            (Type::Enum(a), Type::Enum(b)) => {
                // LibrarySpec.schema's .choice arm maps the array as given.
                a.len() == b.len()
                    && charge(a.len())
                    && a.iter().zip(b).all(|(a, b)| charged_eq(a, b, charge))
            }
            (Type::Array(a), Type::Array(b))
            | (Type::Record(a), Type::Record(b))
            | (Type::Nullable(a), Type::Nullable(b)) => {
                pairs.push(Pair::Types(a, b));
                true
            }
            (Type::ArrayWithMinimum(a, min_a), Type::ArrayWithMinimum(b, min_b)) => {
                pairs.push(Pair::Types(a, b));
                json_number(min_a) == json_number(min_b)
            }
            (Type::Default(a, val_a), Type::Default(b, val_b)) => {
                pairs.push(Pair::Types(a, b));
                pairs.push(Pair::Defaults(val_a.as_ref(), val_b.as_ref()));
                true
            }
            (Type::Union(a), Type::Union(b)) => {
                if a.len() != b.len() || !charge(a.len()) {
                    return false;
                }
                pairs.extend(a.iter().zip(b).rev().map(|(a, b)| Pair::Types(a, b)));
                true
            }
            (Type::Object(a), Type::Object(b)) => self.fields_equal(a, b, pairs, charge),
            _ => false,
        }
    }

    /// LibrarySpec.schema(.object) builds properties through PropObject, but
    /// builds required from the declaration list before any reordering.
    fn fields_equal(
        &mut self,
        a: &'a [FieldDefinition],
        b: &'a [FieldDefinition],
        pairs: &mut Vec<Pair<'a>>,
        charge: impl Fn(usize) -> bool + Copy,
    ) -> bool {
        let required = |field: &&FieldDefinition| !field.optional || field.has_default();
        if let ([a], [b]) = (a, b) {
            if !charge(1) || required(&a) != required(&b) || !charged_eq(&a.name, &b.name, charge) {
                return false;
            }
            pairs.push(Pair::Types(&a.ty, &b.ty));
            return true;
        }
        let a = match self.objects.entry((a.as_ptr(), a.len())) {
            // Empty slices can share an address; they all project to the same fields.
            std::collections::hash_map::Entry::Occupied(entry) => entry.into_mut(),
            std::collections::hash_map::Entry::Vacant(entry) => {
                let Some(fields) = ObjectFields::new(a, charge) else {
                    return false;
                };
                entry.insert(fields)
            }
        };
        let Some(b) = ObjectFields::new(b, charge) else {
            return false;
        };
        if a.required != b.required || a.properties.len() != b.properties.len() {
            return false;
        }
        // Compare index keys by lookup: their order is determined by the keys.
        let a = &a.properties;
        let b = &b.properties;
        let mut other = b.iter().rev().filter(|(k, _)| array_index(k).is_none());
        for (&key, &a) in a.iter().rev() {
            let b = if array_index(key).is_some() {
                b.get(key).copied()
            } else {
                other.next().filter(|(k, _)| **k == key).map(|(_, b)| *b)
            };
            let Some(b) = b else { return false };
            pairs.push(Pair::Types(a, b));
        }
        true
    }
}

struct ObjectFields<'a> {
    properties: IndexMap<&'a str, &'a Type>,
    required: Vec<&'a str>,
}

impl<'a> ObjectFields<'a> {
    fn new(fields: &'a [FieldDefinition], charge: impl Fn(usize) -> bool) -> Option<Self> {
        if !charge(fields.len())
            || !charge(
                fields
                    .iter()
                    .map(|f| f.name.len())
                    .fold(0usize, usize::saturating_add),
            )
        {
            return None;
        }
        Some(Self {
            // ObjectBuilder updates a duplicate in its first position.
            properties: fields.iter().map(|f| (f.name.as_str(), &f.ty)).collect(),
            required: fields
                .iter()
                .filter(|f| !f.optional || f.has_default())
                .map(|f| f.name.as_str())
                .collect(),
        })
    }
}

fn charged_eq(a: &str, b: &str, charge: impl Fn(usize) -> bool) -> bool {
    a.len() == b.len() && charge(a.len()) && a == b
}

fn reference(ty: &Type) -> Option<&str> {
    match ty {
        Type::Named(name, _) | Type::Component(name) => Some(name),
        Type::Action(name) => Some(name.as_deref().unwrap_or("ActionExpression")),
        _ => None,
    }
}

fn defaults_equal<'a>(
    a: &'a Json,
    b: &'a Json,
    pairs: &mut Vec<Pair<'a>>,
    charge: impl Fn(usize) -> bool + Copy,
) -> bool {
    match (a, b) {
        // Swift's PropValue uses Double. For finite values the serialized
        // number round-trips, with both signed zeroes written as "0".
        (Json::Number(a), Json::Number(b)) => json_number(a) == json_number(b),
        (Json::String(a), Json::String(b)) => charged_eq(a, b, charge),
        (Json::Array(a), Json::Array(b)) => {
            if a.len() != b.len() || !charge(a.len()) {
                return false;
            }
            pairs.extend(a.iter().zip(b).rev().map(|(a, b)| Pair::Defaults(a, b)));
            true
        }
        (Json::Object(a), Json::Object(b)) => {
            if a.len() != b.len() || !charge(a.len().saturating_add(b.len())) {
                return false;
            }
            let mut other = b.iter().filter(|(k, _)| array_index(k).is_none());
            for (key, a) in a {
                if !charge(key.len()) {
                    return false;
                }
                let b = if array_index(key).is_some() {
                    b.get(key)
                } else if let Some((k, b)) = other.next() {
                    charged_eq(key, k, charge).then_some(b)
                } else {
                    None
                };
                let Some(b) = b else { return false };
                pairs.push(Pair::Defaults(a, b));
            }
            true
        }
        // Different JSON kinds compare unequal without visiting their children.
        (a, b) => a == b,
    }
}
