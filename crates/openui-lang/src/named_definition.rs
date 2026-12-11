//! Compare the schema fields that Swift's LibrarySpec.namedTypes writes for
//! a named type. The name (the common trailing id) is already known. Compare
//! the fields directly so a repeated type needs neither a JSON tree nor text
//! in memory, and a reference never expands its target.

use std::collections::{HashMap, HashSet};

use indexmap::IndexMap;
use serde_json::Value as Json;

use crate::defined_library::{ActionShape, Registry, admit_definition_work, admit_fields};
use crate::js::{array_index, json_number};
use crate::library::SchemaWork;
use crate::library_definition::{
    FieldDefinition, LibraryDefinitionError, TypeDescription as Type, in_property_order,
};

enum Pair<'a> {
    Types(&'a Type, &'a Type),
    Defaults(&'a Json, &'a Json),
    EndInline,
}

/// Cache the owner's object fields. Direct Rust declarations can repeat a
/// field many times while writing a single property, so comparing many small
/// aliases must reuse the already projected fields.
#[derive(Default)]
pub(crate) struct SchemaComparison<'a> {
    objects: HashMap<(*const FieldDefinition, usize), ObjectFields<'a>>,
    named_refs: HashMap<*const Type, Option<&'a str>>,
}

impl<'a> SchemaComparison<'a> {
    /// Compare a repeated component tag's body. A nested reference can
    /// leave its body to the definition walk only if it uses the same target.
    pub(crate) fn compare(
        &mut self,
        (name, first): (&'a str, &'a Type),
        later: &'a Type,
        registry: &Registry<'_>,
        budget: &SchemaWork,
        mut nested: impl FnMut(&'a str, &'a Type),
    ) -> Result<(), LibraryDefinitionError> {
        let mut pairs = vec![Pair::Types(first, later)];
        let mut inline = Vec::new();
        let charge = |steps| budget.charge(steps);
        while let Some(pair) = pairs.pop() {
            admit_definition_work(Some(budget), 1)?;
            let equal = match pair {
                Pair::EndInline => {
                    inline.pop();
                    true
                }
                Pair::Types(Type::PromptNamed(_, inner), b) => {
                    pairs.push(Pair::Types(inner, b));
                    true
                }
                Pair::Types(a, Type::PromptNamed(_, inner)) => {
                    pairs.push(Pair::Types(a, inner));
                    true
                }
                Pair::Types(a, b) => {
                    let a_ref = self.reference(a, registry, budget)?;
                    let b_ref = self.reference(b, registry, budget)?;
                    if let (Type::Named(a_name, a), Type::Named(b_name, b)) = (a, b)
                        && a_ref.is_none()
                        && b_ref.is_none()
                        && charged_eq(a_name, b_name, charge)
                    {
                        // Use the inline tag in the diagnostic, after walking
                        // and comparing its body just like an untagged type.
                        inline.push(b_name.as_str());
                        pairs.push(Pair::EndInline);
                        pairs.push(Pair::Types(a, b));
                        continue;
                    }
                    match (a, b, a_ref, b_ref) {
                        (_, Type::Named(_, b), _, None) => {
                            pairs.push(Pair::Types(a, b));
                            true
                        }
                        (Type::Named(_, a), _, None, _) => {
                            pairs.push(Pair::Types(a, b));
                            true
                        }
                        (_, _, Some(a), Some(b_ref)) if charged_eq(a, b_ref, charge) => {
                            if let Type::Named(name, inner) = b {
                                nested(name, inner);
                            }
                            true
                        }
                        (_, _, None, None) => self.types_equal(a, b, &mut pairs, charge),
                        _ => false,
                    }
                }
                Pair::Defaults(a, b) => defaults_equal(a, b, &mut pairs, charge),
            };
            if !equal || budget.exhausted() {
                if budget.exhausted() {
                    return Err(LibraryDefinitionError::WorkLimited);
                }
                return Err(LibraryDefinitionError::NamedTypeCollision {
                    name: inline.last().copied().unwrap_or(name).to_owned(),
                });
            }
        }
        Ok(())
    }

    fn reference(
        &mut self,
        ty: &'a Type,
        registry: &Registry<'_>,
        budget: &SchemaWork,
    ) -> Result<Option<&'a str>, LibraryDefinitionError> {
        let Type::Named(name, _) = ty else {
            return Ok(registry.type_reference(ty));
        };
        // Peeling successive inline tags off one side can leave the same
        // large name on the other. Hash each declaration's name once.
        use std::collections::hash_map::Entry;
        match self.named_refs.entry(std::ptr::from_ref(ty)) {
            Entry::Occupied(entry) => Ok(*entry.get()),
            Entry::Vacant(entry) => {
                admit_definition_work(Some(budget), name.len())?;
                if registry.named_component_collision(name) {
                    return Err(LibraryDefinitionError::NamedTypeComponentCollision {
                        name: name.to_owned(),
                    });
                }
                Ok(*entry.insert(registry.type_reference(ty)))
            }
        }
    }

    fn types_equal(
        &mut self,
        a: &'a Type,
        b: &'a Type,
        pairs: &mut Vec<Pair<'a>>,
        charge: impl Fn(usize) -> bool + Copy,
    ) -> bool {
        match (a, b) {
            (Type::String, Type::String)
            | (Type::Number, Type::Number)
            | (Type::Boolean, Type::Boolean)
            | (Type::Any | Type::Unknown, Type::Any | Type::Unknown) => true,
            (Type::Action(a), Type::Action(b)) => {
                ActionShape::of(a.as_deref()) == ActionShape::of(b.as_deref())
            }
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

type ShapeId = usize;

// Intern only the immediate shape: child ids make equality and hashing
// independent of the depth and fan-out of any referenced definition.
#[derive(PartialEq, Eq, Hash)]
enum Shape<'a> {
    String,
    Number,
    Boolean,
    Any,
    Enum(&'a [String]),
    Array(ShapeId),
    Minimum(ShapeId, u64),
    Union(Vec<ShapeId>),
    Object(Vec<(&'a str, ShapeId)>, Vec<&'a str>),
    Record(ShapeId),
    Default(ShapeId, ShapeId),
    Nullable(ShapeId),
    Ref(&'a str),
    Action(ActionShape),
    JsonNull,
    JsonBool(bool),
    JsonNumber(u64),
    JsonString(&'a str),
    JsonArray(Vec<ShapeId>),
    JsonObject(Vec<(&'a str, ShapeId)>),
}

#[derive(Default)]
pub(crate) struct SchemaShapes<'a> {
    shapes: HashMap<Shape<'a>, ShapeId>,
    types: HashMap<*const Type, ShapeId>,
}

pub(crate) struct ActionNames<'a> {
    components: HashMap<&'a str, &'a Type>,
    owners: HashMap<&'a str, ShapeId>,
    pub(crate) inline: HashSet<*const Type>,
}

impl<'a> ActionNames<'a> {
    pub(crate) fn new(components: HashMap<&'a str, &'a Type>) -> Self {
        Self {
            components,
            owners: HashMap::new(),
            inline: HashSet::new(),
        }
    }
}

impl<'a> SchemaShapes<'a> {
    pub(crate) fn type_shape(
        &mut self,
        ty: &'a Type,
        registry: &Registry<'_>,
        work: &SchemaWork,
        mut actions: Option<&mut ActionNames<'a>>,
    ) -> Result<ShapeId, LibraryDefinitionError> {
        crate::stack::grow_stack!(self.type_shape(ty, registry, work, actions));
        let pay = |n| admit_definition_work(Some(work), n);
        pay(1)?;
        let ptr = std::ptr::from_ref(ty);
        if let Some(&id) = self.types.get(&ptr) {
            return Ok(id);
        }
        let planning = actions.is_some();
        let mut child =
            |self_: &mut Self, ty| self_.type_shape(ty, registry, work, actions.as_deref_mut());
        let key = match ty {
            Type::String => Shape::String,
            Type::Number => Shape::Number,
            Type::Boolean => Shape::Boolean,
            Type::Any | Type::Unknown => Shape::Any,
            Type::Enum(values) => {
                admit_fields(Some(work), values.iter().map(String::as_str))?;
                Shape::Enum(values)
            }
            Type::Array(inner) => Shape::Array(child(self, inner)?),
            Type::ArrayWithMinimum(inner, min) => {
                Shape::Minimum(child(self, inner)?, number_key(min))
            }
            Type::Record(inner) => Shape::Record(child(self, inner)?),
            Type::Nullable(inner) => Shape::Nullable(child(self, inner)?),
            Type::Union(options) => {
                pay(options.len())?;
                Shape::Union(
                    options
                        .iter()
                        .map(|ty| child(self, ty))
                        .collect::<Result<_, _>>()?,
                )
            }
            Type::Object(fields) => {
                admit_fields(Some(work), fields.iter().map(|f| f.name.as_str()))?;
                let properties = in_property_order(fields, |f| &f.name)
                    .into_iter()
                    .map(|f| Ok((f.name.as_str(), child(self, &f.ty)?)))
                    .collect::<Result<_, LibraryDefinitionError>>()?;
                let required = fields
                    .iter()
                    .filter(|f| !f.optional || f.has_default())
                    .map(|f| f.name.as_str())
                    .collect();
                Shape::Object(properties, required)
            }
            Type::Default(inner, value) => Shape::Default(
                child(self, inner)?,
                self.default_shape(value.as_ref(), work)?,
            ),
            Type::Component(name) => {
                pay(name.len())?;
                Shape::Ref(name)
            }
            Type::Action(name) => {
                pay(name.as_ref().map_or(0, String::len))?;
                match registry.type_reference(ty) {
                    Some(name) => Shape::Ref(name),
                    None => Shape::Action(ActionShape::of(name.as_deref()).expect("inline action")),
                }
            }
            Type::PromptNamed(_, inner) => {
                let id = child(self, inner)?;
                self.types.insert(ptr, id);
                return Ok(id);
            }
            Type::Named(name, inner) => {
                pay(name.len())?;
                let registered = registry.named_reference(name, inner);
                if registered && !planning {
                    Shape::Ref(name)
                } else {
                    let id = child(self, inner)?;
                    if registered {
                        let names = actions.expect("planning action types");
                        let owner = match names.owners.entry(name) {
                            std::collections::hash_map::Entry::Occupied(entry) => *entry.get(),
                            std::collections::hash_map::Entry::Vacant(entry) => {
                                let owner = match names.components.get(name.as_str()) {
                                    Some(first) => self.type_shape(first, registry, work, None)?,
                                    None => id,
                                };
                                *entry.insert(owner)
                            }
                        };
                        if owner == id {
                            let id = self.intern(Shape::Ref(name));
                            self.types.insert(ptr, id);
                            return Ok(id);
                        }
                        names.inline.insert(std::ptr::from_ref(inner.as_ref()));
                    }
                    self.types.insert(ptr, id);
                    return Ok(id);
                }
            }
        };
        let id = self.intern(key);
        self.types.insert(ptr, id);
        Ok(id)
    }

    fn default_shape(
        &mut self,
        value: &'a Json,
        work: &SchemaWork,
    ) -> Result<ShapeId, LibraryDefinitionError> {
        crate::stack::grow_stack!(self.default_shape(value, work));
        let pay = |n| admit_definition_work(Some(work), n);
        pay(1)?;
        let key = match value {
            Json::Null => Shape::JsonNull,
            Json::Bool(b) => Shape::JsonBool(*b),
            Json::Number(n) => Shape::JsonNumber(number_key(n)),
            Json::String(s) => {
                pay(s.len())?;
                Shape::JsonString(s)
            }
            Json::Array(items) => {
                pay(items.len())?;
                Shape::JsonArray(
                    items
                        .iter()
                        .map(|v| self.default_shape(v, work))
                        .collect::<Result<_, _>>()?,
                )
            }
            Json::Object(map) => {
                admit_fields(Some(work), map.keys().map(String::as_str))?;
                let entries: Vec<_> = map.iter().collect();
                Shape::JsonObject(
                    in_property_order(&entries, |(k, _)| k)
                        .into_iter()
                        .map(|(k, v)| Ok((k.as_str(), self.default_shape(v, work)?)))
                        .collect::<Result<_, LibraryDefinitionError>>()?,
                )
            }
        };
        Ok(self.intern(key))
    }

    fn intern(&mut self, key: Shape<'a>) -> ShapeId {
        let next = self.shapes.len();
        *self.shapes.entry(key).or_insert(next)
    }
}

fn number_key(number: &serde_json::Number) -> u64 {
    let number = json_number(number);
    if number == 0.0 { 0 } else { number.to_bits() }
}
