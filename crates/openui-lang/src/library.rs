//! The component library, compiled from JSON Schema as the reference parser's
//! `compileSchema` does: its components, and the calls programs may make with
//! `@`, built-in and the library's own.
//!
//! A data definition is held once, shared by every param referring to it.
//! [`SchemaNode`] reads the same schema as the reference's `inlineDataRefs`
//! without building its potentially exponential copy. It follows a reference
//! in the target's scope, then reads any sibling keys as written. An unknown
//! reference or one already on the current path stays as written.
//!
//! The library frees and clones its JSON with loops (ADR 0002), so dropping
//! or cloning it needs no stack however deep its schemas nest.

use std::borrow::Cow;
use std::cell::Cell;
use std::collections::HashSet;
use std::rc::Rc;
use std::sync::Arc;

use indexmap::IndexMap;
use serde_json::{Map, Value as Json};

use crate::builtins::{ACTION_SHAPES, builtin_calls};
use crate::js::{json_entries, object_entries, truthy};

/// One parameter of a component, function or action, in positional order.
#[derive(Debug, PartialEq)]
pub struct Param {
    /// The prop name.
    pub name: String,
    /// Listed in the component's `required`.
    pub required: bool,
    /// The default written directly on this param. Defaults reached through
    /// data definitions are read from the shared schema during validation.
    /// `None` here therefore does not imply that validation has no default.
    pub default: Option<Json>,
    /// The raw JSON Schema fragment for this param, as the library wrote it;
    /// `null` for a built-in's. A `$ref` in it to one of the library's
    /// data definitions stands for that shape, which the library holds once:
    /// validation follows it where the reference parser would have copied
    /// the shape in (see the module docs).
    pub schema: Json,
}

impl Clone for Param {
    /// Copies the schema and default with a loop, whatever their depth.
    fn clone(&self) -> Param {
        Param {
            name: self.name.clone(),
            required: self.required,
            default: self.default.as_ref().map(clone_json),
            schema: clone_json(&self.schema),
        }
    }
}

impl Drop for Param {
    /// Frees the schema and default with a loop, whatever their depth.
    fn drop(&mut self) {
        free(std::mem::take(&mut self.schema));
        if let Some(default) = self.default.take() {
            free(default);
        }
    }
}

/// A component's parameters, in positional order.
#[derive(Clone, Debug, PartialEq)]
pub struct Component {
    /// Params in positional order: the order of the schema's `properties`.
    pub params: Vec<Param>,
}

/// Whether a call computes a value or is an action step.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CallKind {
    /// `@Count(...)`, or a library function from the schema's `functions`.
    Function,
    /// `@ToAssistant(...)`, `Action([...])`, or a library action from the
    /// schema's `actions`.
    Action,
}

/// A function or action step, called with `@` (except `Action`).
#[derive(Clone, Debug, PartialEq)]
pub struct Call {
    /// A function or an action step.
    pub kind: CallKind,
    /// Params in positional order: for a library call, the order of its
    /// `params` schema's `properties`.
    pub params: Vec<Param>,
    /// One of the reference's own; their args aren't validated.
    pub builtin: bool,
    /// Takes its args unevaluated (`@Each`, `@Run`, `@Set`, `@Reset`, `Action`).
    pub lazy: bool,
}

/// The components a program may use, and the calls it may make.
#[derive(Clone, Debug, PartialEq)]
pub struct Library {
    components: IndexMap<String, Component>,
    calls: IndexMap<String, Call>,
    /// The data shapes params refer to, each held once.
    shapes: Arc<DataShapes>,
}

impl Default for Library {
    /// No components, and the built-in calls.
    fn default() -> Library {
        Library {
            components: IndexMap::new(),
            calls: builtin_calls(),
            shapes: Arc::default(),
        }
    }
}

impl Library {
    /// Compile the JSON Schema produced by `library.toJSONSchema()`.
    ///
    /// - **Components:** the `$defs` entries that `properties` names, or
    ///   every `$defs` entry when there's no `properties`, except the action
    ///   shapes. Params come in `properties` order.
    /// - **Data shapes:** with `properties`, the definitions it does not name.
    ///   Without it, only built-in and library action definitions are data.
    ///   The reference leaves generated `__schemaN` definitions as references.
    ///   Each data shape is held once and read through the references to it.
    /// - **Calls:** the built-ins, then `functions`, then `actions`.
    ///
    /// Everything is read with `Object.entries` and `Object.keys`, as the
    /// reference does: object keys in JavaScript's order (array-index keys
    /// like "0" and "12" first), and an array or string by index.
    ///
    /// Compiling copies the parts it keeps with a loop, so it needs no stack
    /// however deep the schema nests.
    pub fn from_json_schema(schema: &Json) -> Library {
        let keys =
            |value: &Json| -> Vec<String> { entries(value).into_iter().map(|(k, _)| k).collect() };
        // `schema.properties && new Set(Object.keys(schema.properties))`
        let components: Option<HashSet<String>> = schema
            .get("properties")
            .filter(|p| truthy(Some(p)))
            .map(|p| keys(p).into_iter().collect());
        let action_names: HashSet<_> = ACTION_SHAPES
            .iter()
            .map(|&name| name.to_owned())
            .chain(schema.get("actions").map(keys).unwrap_or_default())
            .collect();

        let mut library = Library::default();
        let mut shapes = IndexMap::new();
        for (name, def) in schema.get("$defs").map(entries).unwrap_or_default() {
            let generated = name.strip_prefix("__schema").is_some_and(|suffix| {
                !suffix.is_empty() && suffix.bytes().all(|b| b.is_ascii_digit())
            });
            let is_data = !generated
                && components.as_ref().map_or_else(
                    || action_names.contains(&name),
                    |components| !components.contains(&name),
                );
            if is_data {
                // A followed target is object-spread even if its body is
                // false, an array or a string.
                let body = match def.as_ref() {
                    Json::Object(_) => clone_json(&def),
                    other => Json::Object(
                        entries(other)
                            .into_iter()
                            .map(|(key, value)| (key, clone_json(&value)))
                            .collect(),
                    ),
                };
                shapes.insert(format!("#/$defs/{name}"), body);
            } else if components
                .as_ref()
                .is_none_or(|names| names.contains(&name))
            {
                let params = compile_params(&def);
                library.components.insert(name, Component { params });
            }
        }
        for (key, kind) in [
            ("functions", CallKind::Function),
            ("actions", CallKind::Action),
        ] {
            for (name, def) in schema.get(key).map(entries).unwrap_or_default() {
                // A call without `params` makes the reference throw; it has none here.
                let params = compile_params(def.get("params").unwrap_or(&Json::Null));
                let call = Call {
                    kind,
                    params,
                    builtin: false,
                    lazy: false,
                };
                library.calls.insert(name, call);
            }
        }
        library.shapes = Arc::new(DataShapes { bodies: shapes });
        library
    }

    /// A component by name.
    pub fn component(&self, name: &str) -> Option<&Component> {
        self.components.get(name)
    }

    /// Component names in library order.
    pub fn component_names(&self) -> impl Iterator<Item = &str> {
        self.components.keys().map(String::as_str)
    }

    /// A built-in or library function or action by name.
    pub fn call(&self, name: &str) -> Option<&Call> {
        self.calls.get(name)
    }

    /// Every call, built-ins first, then the library's functions and actions.
    pub fn calls(&self) -> impl Iterator<Item = (&str, &Call)> {
        self.calls.iter().map(|(name, call)| (name.as_str(), call))
    }

    pub(crate) fn has_data_shapes(&self) -> bool {
        !self.shapes.bodies.is_empty()
    }

    pub(crate) fn param_default<'a>(
        &'a self,
        param: &'a Param,
        work: Option<&'a SchemaWork>,
    ) -> Option<SchemaNode<'a>> {
        if self.shapes.bodies.is_empty() {
            return param.default.as_ref().map(SchemaNode::verbatim);
        }
        self.schema_root(&param.schema, work).get("default")
    }

    /// A param's schema, `schema` (one of this library's [`Param::schema`]),
    /// as the reference's expanded copy has it: its root, with the data
    /// shapes it refers to followed (see the module docs).
    pub(crate) fn schema_root<'a>(
        &'a self,
        schema: &'a Json,
        work: Option<&'a SchemaWork>,
    ) -> SchemaNode<'a> {
        if self.shapes.bodies.is_empty() {
            return SchemaNode::verbatim(schema);
        }
        Scope::Inlining {
            shapes: &self.shapes,
            entered: None,
        }
        .at(schema, work)
    }
}

/// The action shapes a library's params refer to: each one's `$ref` target
/// (`#/$defs/<name>`) and body, in the order the reference collects them.
#[derive(Debug, Default, PartialEq)]
struct DataShapes {
    bodies: IndexMap<String, Json>,
}

impl Drop for DataShapes {
    /// Frees each body with a loop, whatever its depth.
    fn drop(&mut self) {
        for (_, body) in std::mem::take(&mut self.bodies) {
            free(body);
        }
    }
}

/// A node of the reference's expanded schema. A resolved reference can
/// overlay sibling keys on its target's object. Each layer borrows the
/// original object and excludes the reference that introduced it.
#[derive(Clone)]
pub(crate) struct SchemaNode<'a> {
    pub(crate) json: &'a Json,
    scope: Scope<'a>,
    fields: Option<Rc<Fields<'a>>>,
    work: Option<&'a SchemaWork>,
    inlined: bool,
}

/// How to read a node's children.
#[derive(Clone)]
enum Scope<'a> {
    /// Used below unresolved references and for siblings of a followed ref.
    Verbatim,
    Inlining {
        shapes: &'a DataShapes,
        entered: Option<Rc<Entered>>,
    },
}

/// The shapes entered on the way from a param's root to a node, innermost
/// first: the reference's `inlining` stack at that node.
struct Entered {
    /// The shape's index in [`DataShapes::bodies`].
    shape: usize,
    outer: Option<Rc<Entered>>,
}

impl Drop for Entered {
    /// A path can be as long as the library has shapes: let go of it with a
    /// loop, stopping at the first part someone else still holds.
    fn drop(&mut self) {
        let mut outer = self.outer.take();
        while let Some(part) = outer {
            match Rc::try_unwrap(part) {
                Ok(mut part) => outer = part.outer.take(),
                Err(_) => break,
            }
        }
    }
}

/// Temporary schema work shares one allowance across the parse. The result
/// allowance still applies independently to any expanded data we build.
pub(crate) struct SchemaWork(Cell<Option<usize>>);

impl SchemaWork {
    pub(crate) fn new(steps: usize) -> Self {
        Self(Cell::new(Some(steps)))
    }

    pub(crate) fn charge(&self, steps: usize) -> bool {
        let left = self.0.get().and_then(|room| room.checked_sub(steps));
        self.0.set(left);
        left.is_some()
    }

    pub(crate) fn remaining(&self) -> usize {
        self.0.get().unwrap_or(0)
    }

    pub(crate) fn exhausted(&self) -> bool {
        self.0.get().is_none()
    }
}

impl<'a> Scope<'a> {
    fn at(&self, json: &'a Json, work: Option<&'a SchemaWork>) -> SchemaNode<'a> {
        let Scope::Inlining { shapes, entered } = self else {
            return SchemaNode::verbatim(json).with_work(work);
        };
        // A failed admission leaves an inert node. The parse reports the
        // work cut, and no child walk can reopen the allowance.
        Self::follow(json, shapes, entered.clone(), work)
            .unwrap_or_else(|| SchemaNode::verbatim(&Json::Null).with_work(work))
    }

    fn follow(
        mut json: &'a Json,
        shapes: &'a DataShapes,
        mut entered: Option<Rc<Entered>>,
        work: Option<&'a SchemaWork>,
    ) -> Option<SchemaNode<'a>> {
        let mut visited = None;
        let mut siblings = Vec::new();
        let scope = loop {
            let Some((map, target)) = json
                .as_object()
                .and_then(|map| Some((map, map.get("$ref")?.as_str()?)))
            else {
                break Scope::Inlining {
                    shapes,
                    entered: entered.clone(),
                };
            };
            if !charge(work, target.len().saturating_add(1)) {
                return None;
            }
            let Some((shape, _, body)) = shapes.bodies.get_full(target) else {
                break Scope::Verbatim;
            };
            if visited.is_none() {
                let mut seen = HashSet::new();
                let mut part = entered.as_deref();
                while let Some(p) = part {
                    if !charge(work, 1) {
                        return None;
                    }
                    seen.insert(p.shape);
                    part = p.outer.as_deref();
                }
                visited = Some(seen);
            }
            if !visited
                .as_mut()
                .expect("started following refs")
                .insert(shape)
            {
                break Scope::Verbatim;
            }
            if map.len() > 1 {
                siblings.push(map);
            }
            entered = Some(Rc::new(Entered {
                shape,
                outer: entered,
            }));
            json = body;
        };
        let fields = if siblings.is_empty() {
            None
        } else {
            let map = json
                .as_object()
                .expect("data definitions are stored as objects");
            let mut fields = Fields::new();
            for (layer, sibling) in std::iter::once((map, false))
                .chain(siblings.into_iter().rev().map(|layer| (layer, true)))
            {
                for (key, value) in layer {
                    if !charge(work, key.len().saturating_add(1)) {
                        return None;
                    }
                    if !sibling || key != "$ref" {
                        fields.insert(key.as_str(), (value, sibling));
                    }
                }
            }
            Some(Rc::new(fields))
        };
        Some(SchemaNode {
            json,
            scope,
            fields,
            work,
            inlined: entered.is_some(),
        })
    }
}

fn charge(work: Option<&SchemaWork>, steps: usize) -> bool {
    work.is_none_or(|work| work.charge(steps))
}

type Fields<'a> = IndexMap<&'a str, (&'a Json, bool)>;

impl<'a> SchemaNode<'a> {
    pub(crate) fn verbatim(json: &'a Json) -> SchemaNode<'a> {
        SchemaNode {
            json,
            scope: Scope::Verbatim,
            fields: None,
            work: None,
            inlined: false,
        }
    }

    pub(crate) fn as_str(&self) -> Option<&'a str> {
        self.json.as_str()
    }

    fn with_work(mut self, work: Option<&'a SchemaWork>) -> Self {
        self.work = work;
        self
    }

    pub(crate) fn charge(&self, steps: usize) -> bool {
        charge(self.work, steps)
    }

    fn field(&self, key: &str) -> Option<(&'a Json, bool)> {
        match &self.fields {
            Some(fields) => fields.get(key).copied(),
            None => Some((self.json.as_object()?.get(key)?, false)),
        }
    }

    pub(crate) fn contains(&self, key: &str) -> bool {
        self.field(key).is_some()
    }

    pub(crate) fn get(&self, key: &str) -> Option<SchemaNode<'a>> {
        let (child, sibling) = self.field(key)?;
        Some(self.property(child, sibling))
    }

    pub(crate) fn property(&self, child: &'a Json, sibling: bool) -> SchemaNode<'a> {
        let mut node = if sibling {
            Self::verbatim(child).with_work(self.work)
        } else {
            self.scope.at(child, self.work)
        };
        node.inlined |= self.inlined;
        node
    }

    pub(crate) fn child(&self, child: &'a Json) -> SchemaNode<'a> {
        self.property(child, false)
    }

    /// Enumerate a properties map in JavaScript key order. Keep the field's
    /// scope so validation can resolve only the fields it actually uses.
    pub(crate) fn properties(&self) -> Vec<(String, &'a Json, bool)> {
        if let Some(fields) = &self.fields {
            if !self.charge_order(fields.keys().copied()) {
                return Vec::new();
            }
            let mut fields: Vec<_> = fields
                .iter()
                .map(|(&k, &(v, sibling))| (k.to_owned(), v, sibling))
                .collect();
            fields.sort_by_key(|(k, _, _)| crate::js::array_index(k).unwrap_or(u32::MAX));
            return fields;
        }
        match self.json {
            Json::Object(map) if self.charge_order(map.keys().map(String::as_str)) => {
                json_entries(map)
                    .into_iter()
                    .map(|(k, v)| (k.clone(), v, false))
                    .collect()
            }
            Json::Array(items) if self.charge(items.len()) => items
                .iter()
                .enumerate()
                .map(|(i, v)| (i.to_string(), v, false))
                .collect(),
            _ => Vec::new(),
        }
    }

    fn charge_order(&self, mut keys: impl ExactSizeIterator<Item = &'a str>) -> bool {
        if self.work.is_none() {
            return true;
        }
        let sort = keys.len().checked_ilog2().unwrap_or(0) as usize + 1;
        keys.all(|key| self.charge(key.len().saturating_add(sort)))
    }

    /// Read data such as a default or enum member. Only expanded data
    /// consumes room here. Unexpanded JSON keeps its existing accounting.
    pub(crate) fn data(&self, room: &mut usize) -> Option<SchemaData<'a>> {
        let scalar = !self.json.is_object() && !self.json.is_array();
        if scalar
            || self.work.is_none() && self.fields.is_none() && matches!(self.scope, Scope::Verbatim)
        {
            if (self.inlined || self.work.is_some()) && !self.spend_scalar(room, self.json) {
                return None;
            }
            return Some(SchemaData(Cow::Borrowed(self.json)));
        }
        copy_tree(self.clone(), room).map(|json| SchemaData(Cow::Owned(json)))
    }

    fn spend_scalar(&self, room: &mut usize, value: &Json) -> bool {
        let raw = value.as_str().map_or(0, str::len);
        self.charge(raw) && self.spend_data(room, crate::materialize::default_json_len(value))
    }

    fn spend_data(&self, room: &mut usize, bytes: usize) -> bool {
        self.charge(bytes) && (!self.inlined || spend_room(room, bytes).is_some())
    }
}

/// Expanded data can be deeper than the schema's own JSON.
pub(crate) struct SchemaData<'a>(Cow<'a, Json>);

impl std::ops::Deref for SchemaData<'_> {
    type Target = Json;

    fn deref(&self) -> &Json {
        &self.0
    }
}

impl Drop for SchemaData<'_> {
    fn drop(&mut self) {
        if let Cow::Owned(json) = std::mem::replace(&mut self.0, Cow::Borrowed(&Json::Null)) {
            free(json);
        }
    }
}

fn spend_room(room: &mut usize, bytes: usize) -> Option<()> {
    *room = room.checked_sub(bytes)?;
    Some(())
}

/// Copy with an explicit stack. The result allowance stops materializing
/// large expansions, even when their reference graph is small.
fn copy_tree(root: SchemaNode<'_>, room: &mut usize) -> Option<Json> {
    enum ObjectFields<'a> {
        Plain(serde_json::map::Iter<'a>),
        Merged(std::vec::IntoIter<(&'a str, &'a Json, bool)>),
    }

    impl<'a> Iterator for ObjectFields<'a> {
        type Item = (&'a str, &'a Json, bool);

        fn next(&mut self) -> Option<Self::Item> {
            match self {
                Self::Plain(iter) => iter.next().map(|(key, value)| (key.as_str(), value, false)),
                Self::Merged(iter) => iter.next(),
            }
        }
    }

    enum Open<'a> {
        Object(ObjectFields<'a>, SchemaNode<'a>, Map<String, Json>, String),
        Array(std::slice::Iter<'a, Json>, SchemaNode<'a>, Vec<Json>),
    }

    let mut open: Vec<Open<'_>> = Vec::new();
    let result = (|| {
        let mut next = root;
        loop {
            let mut done = match next.json {
                Json::Object(map) => {
                    if !next.spend_data(room, 2) {
                        return None;
                    }
                    let (fields, len) = if let Some(merged) = &next.fields {
                        if !next.charge_order(merged.keys().copied()) {
                            return None;
                        }
                        let mut fields: Vec<_> = merged
                            .iter()
                            .map(|(&key, &(value, sibling))| (key, value, sibling))
                            .collect();
                        fields.sort_by_key(|(key, _, _)| {
                            crate::js::array_index(key).unwrap_or(u32::MAX)
                        });
                        let len = fields.len();
                        (ObjectFields::Merged(fields.into_iter()), len)
                    } else {
                        if !next.charge_order(map.keys().map(String::as_str)) {
                            return None;
                        }
                        (ObjectFields::Plain(map.iter()), map.len())
                    };
                    let capacity = if next.inlined || next.work.is_some() {
                        0
                    } else {
                        len
                    };
                    open.push(Open::Object(
                        fields,
                        next,
                        Map::with_capacity(capacity),
                        String::new(),
                    ));
                    None
                }
                Json::Array(items) => {
                    if !next.spend_data(room, 2 + items.len().saturating_sub(1)) {
                        return None;
                    }
                    open.push(Open::Array(
                        items.iter(),
                        next,
                        Vec::with_capacity(items.len()),
                    ));
                    None
                }
                scalar => {
                    if (next.inlined || next.work.is_some()) && !next.spend_scalar(room, scalar) {
                        return None;
                    }
                    Some(scalar.clone())
                }
            };
            loop {
                if let Some(value) = done.take() {
                    match open.last_mut() {
                        None => return Some(value),
                        Some(Open::Object(_, _, out, key)) => {
                            out.insert(std::mem::take(key), value);
                        }
                        Some(Open::Array(_, _, out)) => out.push(value),
                    }
                }
                match open.last_mut() {
                    Some(Open::Object(entries, node, out, key)) => {
                        if let Some((k, v, sibling)) = entries.next() {
                            if (node.inlined || node.work.is_some())
                                && !(node.charge(k.len())
                                    && node.spend_data(
                                        room,
                                        crate::js::json_string_len(k)
                                            .saturating_add(1 + usize::from(!out.is_empty())),
                                    ))
                            {
                                return None;
                            }
                            key.push_str(k);
                            next = node.property(v, sibling);
                            break;
                        }
                    }
                    Some(Open::Array(items, node, _)) => {
                        if let Some(v) = items.next() {
                            next = node.child(v);
                            break;
                        }
                    }
                    None => unreachable!("the root has either a value or an open container"),
                }
                done = match open.pop() {
                    Some(Open::Object(_, _, out, _)) => Some(Json::Object(out)),
                    Some(Open::Array(_, _, out)) => Some(Json::Array(out)),
                    None => unreachable!("an open container just finished"),
                };
            }
        }
    })();
    for container in open {
        match container {
            Open::Object(_, _, out, _) => free(Json::Object(out)),
            Open::Array(_, _, out) => free(Json::Array(out)),
        }
    }
    result
}

/// A deep copy of `json`, made with a loop: serde_json's own clone recurses.
pub(crate) fn clone_json(json: &Json) -> Json {
    match json {
        Json::Array(_) | Json::Object(_) => {
            let mut room = usize::MAX;
            copy_tree(SchemaNode::verbatim(json), &mut room)
                .expect("verbatim copy spends no expansion room")
        }
        scalar => scalar.clone(),
    }
}

/// Frees `json` with a loop when it has children: serde_json's own drop
/// recurses.
fn free(json: Json) {
    if matches!(json, Json::Array(_) | Json::Object(_)) {
        crate::free_json(json);
    }
}

/// `Object.entries(value)`, borrowing what it can: an object's or array's
/// values as they are (no deep copy), a string's UTF-16 units as new
/// one-unit strings.
fn entries(value: &Json) -> Vec<(String, Cow<'_, Json>)> {
    match value {
        Json::Object(map) => json_entries(map)
            .into_iter()
            .map(|(k, v)| (k.clone(), Cow::Borrowed(v)))
            .collect(),
        Json::Array(items) => items
            .iter()
            .enumerate()
            .map(|(i, v)| (i.to_string(), Cow::Borrowed(v)))
            .collect(),
        Json::String(_) => object_entries(value)
            .into_iter()
            .map(|(k, v)| (k, Cow::Owned(v)))
            .collect(),
        _ => Vec::new(),
    }
}

/// `compileParams`: params in `properties` order, each with whether it's
/// required, its default, and its schema as written.
fn compile_params(def: &Json) -> Vec<Param> {
    let required = def.get("required");
    // `required.includes(key)`: array membership, or a substring of a string.
    // The array's strings are gathered once, so each prop's lookup is one
    // set lookup, not a scan of the list.
    let listed: HashSet<&str> = match required {
        Some(Json::Array(items)) => items.iter().filter_map(Json::as_str).collect(),
        _ => HashSet::new(),
    };
    let is_required = |key: &str| match required {
        Some(Json::Array(_)) => listed.contains(key),
        Some(Json::String(s)) => s.contains(key),
        _ => false,
    };
    def.get("properties")
        .map(entries)
        .unwrap_or_default()
        .into_iter()
        .map(|(key, prop)| Param {
            required: is_required(&key),
            default: prop
                .as_object()
                .and_then(|p| p.get("default"))
                .map(clone_json),
            schema: match prop {
                Cow::Borrowed(prop) => clone_json(prop),
                Cow::Owned(prop) => prop,
            },
            name: key,
        })
        .collect()
}

/// How deep serde_json reads before it refuses: its recursion limit, 128
/// levels counted from 128 down, so 127 nested arrays or objects are read
/// and the 128th is refused.
const SERDE_JSON_LEVELS: usize = 128;

/// The most stack serde_json's reader takes per level, rounded up: measured
/// (2026-11-22, serde_json 1.0.151, Apple silicon) at opt-level 0, 2.3 KiB
/// for nested arrays and 2.8 KiB for nested objects (369 KiB to read and
/// drop 127 nested objects, 17 KiB to read one), and less optimized.
const SERDE_JSON_STACK_PER_LEVEL: usize = 3 * 1024;

/// The segment [`read_host_json`] reads on: four times the reader's need at
/// its level bound, plus room for the reader's own entry frames, so text
/// nested to the limit, or one level past it, fits on any thread at any
/// optimization level. 1,664 KiB, reserved rather than touched.
const HOST_JSON_SEGMENT: usize = SERDE_JSON_LEVELS * SERDE_JSON_STACK_PER_LEVEL * 4 + 128 * 1024;

/// `serde_json::from_str` of a host's JSON text, run on a stack segment of
/// its own sized for serde_json's level bound, so that reading text nested
/// as deep as serde_json allows, or refusing text nested deeper, needs
/// nothing of the caller's stack (ADR 0002). It accepts and refuses exactly
/// what `serde_json::from_str` does, with the same errors. The value it
/// returns nests at most as deep; serde_json drops a value by recursing, so
/// free it with [`crate::free_json`] on a small stack.
///
/// The bindings read a library schema's text through this (#140), and the
/// native binding a prompt spec (#203).
pub fn read_host_json(text: &str) -> Result<Json, serde_json::Error> {
    stacker::grow(HOST_JSON_SEGMENT, || serde_json::from_str(text))
}

#[cfg(test)]
mod fuzz_schema;

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    /// The reference's `inlineDataRefs`: the expanded copy, made eagerly.
    fn inline_data_shapes(
        node: &Json,
        shapes: &IndexMap<String, Json>,
        inlining: &mut Vec<String>,
    ) -> Json {
        match node {
            Json::Object(map) => {
                if let Some(Json::String(target)) = map.get("$ref") {
                    let Some(shape) = shapes.get(target) else {
                        return node.clone();
                    };
                    if inlining.contains(target) {
                        return node.clone();
                    }
                    inlining.push(target.clone());
                    let inlined = inline_data_shapes(shape, shapes, inlining);
                    inlining.pop();
                    let mut merged: Map<_, _> = entries(&inlined)
                        .into_iter()
                        .map(|(k, v)| (k, v.into_owned()))
                        .collect();
                    merged.extend(
                        map.iter()
                            .filter(|(k, _)| *k != "$ref")
                            .map(|(k, v)| (k.clone(), v.clone())),
                    );
                    return Json::Object(merged);
                }
                Json::Object(
                    map.iter()
                        .map(|(k, v)| (k.clone(), inline_data_shapes(v, shapes, inlining)))
                        .collect(),
                )
            }
            Json::Array(items) => Json::Array(
                items
                    .iter()
                    .map(|v| inline_data_shapes(v, shapes, inlining))
                    .collect(),
            ),
            _ => node.clone(),
        }
    }

    /// Every param's schema as read through [`SchemaNode`] equals the
    /// expanded copy the reference makes.
    fn assert_reads_as_expanded(schema: &Json) {
        let library = Library::from_json_schema(schema);
        let params = library
            .components
            .values()
            .flat_map(|c| c.params.iter())
            .chain(library.calls.values().flat_map(|c| c.params.iter()));
        for param in params {
            let expected = if library.shapes.bodies.is_empty() {
                param.schema.clone()
            } else {
                inline_data_shapes(&param.schema, &library.shapes.bodies, &mut Vec::new())
            };
            let mut room = usize::MAX;
            let read = library
                .schema_root(&param.schema, None)
                .data(&mut room)
                .unwrap();
            assert_eq!(*read, expected, "{}: {schema}", param.name);
        }
    }

    #[test]
    fn shared_shapes_read_as_the_reference_expands_them() {
        for seed in 0..3000 {
            let schema = fuzz_schema::schema(0x2545_F491_4F6C_DD1D ^ seed);
            assert_reads_as_expanded(&schema);
        }
    }

    #[test]
    fn siblings_override_target_keys_and_keep_their_values_as_written() {
        let schema: Json =
            serde_json::from_str(include_str!("../../../conformance/schemas/named-defs.json"))
                .unwrap();
        let library = Library::from_json_schema(&schema);
        let param = &library.call("Override").unwrap().params[0];
        let node = library.schema_root(&param.schema, None);
        assert_eq!(
            node.get("description").unwrap().as_str(),
            Some("overriding description")
        );
        assert_eq!(node.get("type").unwrap().as_str(), Some("string"));
        assert_eq!(node.get("default").unwrap().as_str(), Some("percent"));

        let node = json!({
            "$ref": "#/$defs/Empty",
            "default": {"$ref": "#/$defs/Format"},
        });
        let root = library.schema_root(&node, None);
        assert_eq!(
            root.get("default").unwrap().get("$ref").unwrap().as_str(),
            Some("#/$defs/Format")
        );
    }

    #[test]
    fn a_spread_data_object_copies_index_keys_first() {
        let schema: Json =
            serde_json::from_str(include_str!("../../../conformance/schemas/named-defs.json"))
                .unwrap();
        let library = Library::from_json_schema(&schema);
        let param = &library.call("Order").unwrap().params[0];
        let root = library.schema_root(&param.schema, None);
        let members = root.get("enum").unwrap();
        let mut room = usize::MAX;
        let data = members.child(&members.json[0]).data(&mut room).unwrap();
        let keys: Vec<_> = data
            .as_object()
            .unwrap()
            .keys()
            .map(String::as_str)
            .collect();
        assert_eq!(
            keys,
            ["1", "3", "4", "10", "02", "same", "tail", "4294967295"]
        );
    }

    #[test]
    fn expanded_defaults_spend_the_existing_result_room() {
        let mut defs = Map::new();
        defs.insert("Leaf".into(), json!({"value": "leaf"}));
        let mut previous = "Leaf".to_owned();
        for i in 0..60 {
            let name = format!("Pair{i}");
            let child = format!("#/$defs/{previous}");
            defs.insert(
                name.clone(),
                json!({"a": {"$ref": child}, "b": {"$ref": child}}),
            );
            previous = name;
        }
        defs.insert(
            "Box".into(),
            json!({"properties": {
            "value": {"default": {"$ref": format!("#/$defs/{previous}")}},
        }, "required": ["value"]}),
        );
        let library = Library::from_json_schema(&json!({
            "properties": {"Box": {}},
            "$defs": defs,
        }));
        let limits = crate::Limits::DEFAULT.with_result_size(512);
        let result = crate::parse_with_limits("root = Box()", &library, None, limits);
        assert!(result.size_limited);
        assert!(result.root.is_none());
        assert!(result.meta.errors.is_empty());
    }

    #[test]
    fn cycles_and_self_references_stop_where_the_reference_stops() {
        let schema = json!({
            "$defs": {
                "A": {"type": "object", "properties": {"me": {"$ref": "#/$defs/A"}, "b": {"$ref": "#/$defs/B"}}},
                "B": {"$ref": "#/$defs/C"},
                "C": {"anyOf": [{"$ref": "#/$defs/A"}, {"$ref": "#/$defs/B"}, {"$ref": "#/$defs/C"}]},
                "Box": {"properties": {"a": {"$ref": "#/$defs/A"}, "b": {"$ref": "#/$defs/B"}}}
            },
            "properties": {"Box": {}},
            "actions": {"A": {"params": {"properties": {"x": {"$ref": "#/$defs/A"}}}}, "B": {}, "C": {}}
        });
        assert_reads_as_expanded(&schema);
    }

    #[test]
    fn long_paths_stop_where_the_reference_stops() {
        let mut defs = Map::new();
        let mut actions = Map::new();
        for i in 0..300 {
            defs.insert(
                format!("A{i}"),
                json!({"type": "object", "properties": {
                    "next": {"$ref": format!("#/$defs/A{}", (i + 1) % 300)},
                    "far": {"$ref": format!("#/$defs/A{}", (i + 128) % 300)},
                }}),
            );
            actions.insert(format!("A{i}"), json!({}));
        }
        defs.insert(
            "Box".into(),
            json!({"properties": {"a": {"$ref": "#/$defs/A0"}}}),
        );
        let schema = json!({"$defs": defs, "actions": actions, "properties": {"Box": {}}});
        let library = Library::from_json_schema(&schema);
        let param = &library.component("Box").unwrap().params[0];
        // Walk `next` 300 times: the 300th returns to A0, already entered.
        let mut node = library.schema_root(&param.schema, None);
        for i in 0..300 {
            let next = node.get("properties").unwrap().get("next").unwrap();
            if i < 299 {
                assert!(next.get("$ref").is_none(), "followed at {i}");
            } else {
                assert_eq!(next.get("$ref").unwrap().as_str(), Some("#/$defs/A0"));
            }
            node = next;
        }
    }

    #[test]
    fn deep_schemas_compile_clone_and_drop_with_loops() {
        // Built by hand: `json!` copies an interpolated value by recursing.
        let mut schema = json!({"type": "string"});
        for _ in 0..100_000 {
            let mut array = Map::new();
            array.insert("type".into(), "array".into());
            array.insert("items".into(), schema);
            schema = Json::Object(array);
        }
        let mut props = Map::new();
        props.insert("a".into(), schema);
        let mut component = Map::new();
        component.insert("properties".into(), Json::Object(props));
        let mut defs = Map::new();
        defs.insert("Box".into(), Json::Object(component));
        let mut root = Map::new();
        root.insert("$defs".into(), Json::Object(defs));
        let schema = Json::Object(root);
        std::thread::Builder::new()
            .stack_size(64 * 1024)
            .spawn(move || {
                let library = Library::from_json_schema(&schema);
                let copy = library.clone();
                drop(library);
                drop(copy);
                crate::free_json(schema);
            })
            .unwrap()
            .join()
            .unwrap();
    }
}
