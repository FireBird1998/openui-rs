//! A component library built from a [`LibraryDefinition`]: upstream's
//! `createLibrary` (its `library.ts`), with its `toJSONSchema()` and
//! `toSpec()`. Upstream asks zod 4 for the JSON Schema; this writes what zod
//! 4.6.7 (the version in the reference harness) writes for the equivalent
//! declaration, byte for byte, and builds the signatures as upstream's
//! `signature.ts` does ([`crate::signature`]).
//!
//! The parser never sees the definition: [`DefinedLibrary::library`] compiles
//! the JSON Schema with [`Library::from_json_schema`], the parser's one way
//! in, so a defined library parses exactly as its JSON would.
//!
//! What upstream does with JavaScript objects is copied too. The components
//! are a record keyed by name, so two of one name keep the first one's place
//! with the later one's declaration, and a component named `__proto__` is lost
//! (assigning it sets the record's prototype). The root check,
//! `!record[root]`, is a truthiness test: it accepts a name every object
//! inherits (`toString`), and, when there is a `__proto__` component, a field
//! of the last one, as `defineComponent` returns it: `name`, `props` and
//! `ref` always, `description` only when it isn't empty, and `component`, its
//! renderer. The plain-data form has no renderer; every real library has a
//! function there, so `component` is taken as present (the reference harness
//! gives its samples a function renderer so they compare like with like).
//! Names that are array indices come first, ascending, for components and
//! props alike.
//!
//! The kinds that link a library together follow upstream's registry: every
//! component's props are registered under its name, and the action shapes
//! (`ActionExpression`, `OpenUrl`, `ToAssistant`) under theirs unless the
//! record has a component of that name. zod writes a registered schema as a
//! `$ref` wherever it is used and gives it a `$defs` entry when it is met,
//! so the `$defs` come in the order a depth-first walk from the record's
//! components first meets each one. That walk visits each component once,
//! with a loop and a stack of its own, so a reference chain as long as the
//! library or a cycle costs nothing more; writing a component's schema stops
//! at each reference. Named prop types participate in this same walk, and
//! structurally equal uses share the first definition.
//!
//! Functions and actions follow upstream's `createLibrary` too: their names
//! are claimed in order, functions first, each against the built-ins, the
//! reserved calls, the record's components and the names claimed before it;
//! a library action's ref is registered under its name, so it is written as
//! a `$ref` with a `$defs` entry when a component refers to it; and a call's
//! params and return type are written with the same registry, their own
//! `$defs` left out (`toCallJSONSchema`).

use std::collections::{HashMap, HashSet};

use serde_json::{Map, Value as Json, json};

use crate::js::{JsObject, OBJECT_PROTOTYPE_KEYS};
use crate::library::SchemaWork;
use crate::library_definition::{
    ActionDefinition, ComponentDefinition, FieldDefinition, FunctionDefinition, LibraryDefinition,
    LibraryDefinitionError, PropDefinition, TypeDescription, check_references, in_property_order,
};
use crate::named_definition::{ActionNames, SchemaComparison, SchemaShapes};
use crate::signature::{Entry, call_signature, enum_words};
use crate::{
    CallKind, Library, Limits, PromptError, generate_prompt_with_limits,
    generate_system_prompt_with_limits, is_builtin, is_reserved_call,
};

/// The `$schema` zod 4 writes.
const DRAFT_2020_12: &str = "https://json-schema.org/draft/2020-12/schema";

/// The fields of the object upstream's `defineComponent` returns that are
/// always truthy, which a component named `__proto__` puts on the component
/// record's prototype. Its `description` is truthy only when it isn't empty;
/// `component`, the renderer, is taken as present (see the module docs).
const TRUTHY_DEFINED_COMPONENT_FIELDS: [&str; 4] = ["name", "props", "component", "ref"];

/// A component library made from a [`LibraryDefinition`] by
/// [`create_library`]: its JSON Schema, its prompt spec and the [`Library`]
/// the parser compiles from that JSON Schema.
#[derive(Clone, Debug, PartialEq)]
pub struct DefinedLibrary {
    definition: LibraryDefinition,
    /// Indices into `definition.components` of the components the record
    /// keeps, in JavaScript property order.
    components: Vec<usize>,
}

/// Upstream's `createLibrary`: checks the root and the names of the
/// functions and actions, and makes the library.
///
/// Refuses a root that names no component with
/// [`LibraryDefinitionError::RootNotFound`], whose message is upstream's.
/// An empty root isn't checked, as upstream doesn't check it. Then refuses a
/// function or action name that is a built-in, a reserved call, a
/// component's or an earlier function's or action's with
/// [`LibraryDefinitionError::NameCollision`], whose message is upstream's,
/// checking the functions first, each in order. Then refuses a
/// component reference to a name no component has with
/// [`LibraryDefinitionError::UnknownComponent`], an action slot naming an
/// action a slot can't name with [`LibraryDefinitionError::UnknownAction`],
/// and, as invalid, a reference to the component with the empty name and a
/// named type whose type is a reference, a slot or another named type, a
/// reference to the library action with the empty name, and a library
/// action named `ActionExpression`. Finally, refuses different types with
/// one name or a type with a component's name using the Swift port's messages.
/// The schema definition walk uses the default work allowance.
pub fn create_library(
    definition: LibraryDefinition,
) -> Result<DefinedLibrary, LibraryDefinitionError> {
    create_library_with_limits(definition, Limits::DEFAULT)
}

/// Build a library under the supplied work limit. For typed input the
/// allowance is `limits.work_for(limits.program_size())`. A caller with
/// original JSON text can pass its scaled allowance with [`Limits::with_work`].
pub fn create_library_with_limits(
    definition: LibraryDefinition,
    limits: Limits,
) -> Result<DefinedLibrary, LibraryDefinitionError> {
    // `componentsRecord[comp.name] = comp`
    let mut record: JsObject<usize> = JsObject::with_capacity(definition.components.len());
    for (i, component) in definition.components.iter().enumerate() {
        record.set(component.name.as_str(), i);
    }
    // The record's prototype: the last component named `__proto__`.
    let prototype = definition
        .components
        .iter()
        .rev()
        .find(|c| c.name == "__proto__");
    if let Some(root) = definition.root.as_deref().filter(|root| !root.is_empty()) {
        // `!componentsRecord[input.root]`
        let found = record.has_own(root)
            || OBJECT_PROTOTYPE_KEYS.contains(&root)
            || prototype.is_some_and(|proto| {
                TRUTHY_DEFINED_COMPONENT_FIELDS.contains(&root)
                    || (root == "description" && !proto.description.is_empty())
            });
        if !found {
            return Err(LibraryDefinitionError::RootNotFound {
                root: root.to_owned(),
                available: record.iter().map(|(name, _)| name.clone()).collect(),
            });
        }
    }
    // `claim`: the record's component names, then each function's and
    // action's in turn.
    let mut names: HashSet<&str> = record.iter().map(|(name, _)| name.as_str()).collect();
    let calls = (definition.functions.iter())
        .map(|f| (CallKind::Function, f.name.as_str()))
        .chain((definition.actions.iter()).map(|a| (CallKind::Action, a.name.as_str())));
    for (kind, name) in calls {
        if is_builtin(name) || is_reserved_call(name) || !names.insert(name) {
            return Err(LibraryDefinitionError::NameCollision {
                kind,
                name: name.to_owned(),
            });
        }
    }
    check_references(&definition)?;
    let components = record.values().copied().collect();
    let library = DefinedLibrary {
        definition,
        components,
    };
    let work = SchemaWork::new(limits.work_for(limits.program_size()));
    library.definition_order(&mut library.registry(), Some(&work))?;
    Ok(library)
}

impl DefinedLibrary {
    /// The definition it was made from.
    pub fn definition(&self) -> &LibraryDefinition {
        &self.definition
    }

    fn components(&self) -> impl Iterator<Item = &ComponentDefinition> {
        self.components
            .iter()
            .filter_map(|&i| self.definition.components.get(i))
    }

    /// Upstream's `toJSONSchema()`: the library's JSON Schema, keys in the
    /// order zod writes them.
    pub fn to_json_schema(&self) -> Json {
        let mut registry = self.registry();
        // Construction admitted these walks on the same immutable definition.
        let order = self
            .definition_order(&mut registry, None)
            .expect("the definition order was checked when the library was built");
        let mut properties = Map::new();
        let mut required = Vec::new();
        for component in self.components() {
            required.push(Json::String(component.name.clone()));
            if component.name.is_empty() {
                // zod skips an empty id: the schema is written in place with
                // its `id`, it gets no `$defs` entry, and so upstream finds no
                // entry to merge the description into.
                let mut body = props_schema(component, &registry);
                body.insert("id".to_owned(), "".into());
                properties.insert(String::new(), Json::Object(body));
                continue;
            }
            properties.insert(component.name.clone(), reference(&component.name));
        }
        let mut defs = Map::new();
        for node in order {
            match node {
                Node::Component(i) => {
                    let Some(component) = self.definition.components.get(i) else {
                        continue;
                    };
                    if component.name.is_empty() {
                        continue;
                    }
                    let mut body = props_schema(component, &registry);
                    // Upstream merges a non-empty description in after zod's
                    // keys, for the components of its record.
                    if !component.description.is_empty()
                        && registry.record.contains(component.name.as_str())
                    {
                        body.insert(
                            "description".to_owned(),
                            component.description.as_str().into(),
                        );
                    }
                    defs.insert(component.name.clone(), Json::Object(body));
                }
                Node::Named(name, inner, _) => {
                    defs.insert(name.to_owned(), type_schema(inner, &registry, true));
                }
                Node::Action(action) => {
                    defs.insert(action.name().to_owned(), action.schema());
                }
                Node::CustomAction(i) => {
                    if let Some(action) = self.definition.actions.get(i) {
                        defs.insert(action.name.clone(), custom_action_schema(action, &registry));
                    }
                }
            }
        }
        let mut schema = Map::new();
        schema.insert("$schema".to_owned(), DRAFT_2020_12.into());
        schema.insert("type".to_owned(), "object".into());
        schema.insert("properties".to_owned(), Json::Object(properties));
        if !required.is_empty() {
            schema.insert("required".to_owned(), Json::Array(required));
        }
        schema.insert("additionalProperties".to_owned(), false.into());
        if !defs.is_empty() {
            schema.insert("$defs".to_owned(), Json::Object(defs));
        }
        // `callSchemas`: each call's description, params and return type,
        // keyed by name; left out when there are none.
        let registry = Registry {
            named: false,
            ..registry
        };
        let functions = self
            .functions()
            .map(|function| {
                let mut entry = Map::new();
                entry.insert(
                    "description".to_owned(),
                    function.description.as_str().into(),
                );
                entry.insert(
                    "params".to_owned(),
                    Json::Object(params_schema(&function.params, &registry)),
                );
                if let Some(returns) = &function.returns {
                    entry.insert("returns".to_owned(), type_schema(returns, &registry, false));
                }
                (function.name.clone(), Json::Object(entry))
            })
            .collect::<Map<_, _>>();
        if !functions.is_empty() {
            schema.insert("functions".to_owned(), Json::Object(functions));
        }
        let actions = self
            .actions()
            .map(|action| {
                let entry = object([
                    ("description", action.description.as_str().into()),
                    (
                        "params",
                        Json::Object(params_schema(&action.params, &registry)),
                    ),
                ]);
                (action.name.clone(), entry)
            })
            .collect::<Map<_, _>>();
        if !actions.is_empty() {
            schema.insert("actions".to_owned(), Json::Object(actions));
        }
        Json::Object(schema)
    }

    /// The functions, keyed by name: in JavaScript property order. Names
    /// are unique, as `create_library` checked.
    fn functions(&self) -> impl Iterator<Item = &FunctionDefinition> {
        in_property_order(&self.definition.functions, |f| &f.name).into_iter()
    }

    /// The library's own actions, keyed by name: in JavaScript property
    /// order.
    fn actions(&self) -> impl Iterator<Item = &ActionDefinition> {
        in_property_order(&self.definition.actions, |a| &a.name).into_iter()
    }

    /// Upstream's `toSpec()`: the prompt spec, with each component's
    /// signature built here, and the JSON Schema as its `schema`.
    pub fn to_spec(&self) -> Json {
        let mut spec = self.prompt_fields();
        spec.insert("schema".to_owned(), self.to_json_schema());
        if let Some(id) = &self.definition.id {
            spec.insert("id".to_owned(), id.as_str().into());
        }
        Json::Object(spec)
    }

    /// Upstream's `library.prompt(options)`: the system prompt for the
    /// library, with `options` (upstream's `PromptOptions`, such as
    /// `{"bindings": true}` or `{"tools": [...]}`) spread over the library's
    /// root, components, component groups, functions and actions, as
    /// `generatePrompt` takes them. Options that are not an object add
    /// nothing, as spreading them adds nothing `generatePrompt` reads.
    ///
    /// It generates under the default [`Limits`](crate::Limits): see
    /// [`DefinedLibrary::prompt_with_limits`].
    pub fn prompt(&self, options: Option<Json>) -> Result<String, PromptError> {
        self.prompt_with_limits(options, crate::Limits::DEFAULT)
    }

    /// [`DefinedLibrary::prompt`] under `limits`, through
    /// [`generate_prompt_with_limits`]: a spec nesting past the JSON depth
    /// limit, which only `options` can make it do, is refused, and so are
    /// options that set `components` to null. The options are moved into
    /// the spec, never copied, and freed with it without recursion, so
    /// options as deep as the reader allows cost no stack here.
    pub fn prompt_with_limits(
        &self,
        options: Option<Json>,
        limits: crate::Limits,
    ) -> Result<String, PromptError> {
        let mut spec = self.prompt_fields();
        match options {
            Some(Json::Object(options)) => {
                for (key, value) in options {
                    spec.insert(key, value);
                }
            }
            Some(other) => crate::free_json(other),
            None => {}
        }
        let spec = Json::Object(spec);
        let prompt = generate_prompt_with_limits(&spec, limits);
        crate::free_json(spec);
        prompt
    }

    /// The OpenUI Cloud config block upstream's
    /// `generateSystemPrompt({cloud: true, library: library.toSpec(),
    /// promptOptions, instructions})` writes for the library: `options` are
    /// upstream's `CloudPromptOptions` (only `examples`, `preamble` and
    /// `additionalRules` are sent), and non-empty `instructions` follow the
    /// block. Refused, with upstream's message, when the library is not one
    /// Cloud accepts (no component, or a root its JSON Schema has no entry
    /// for).
    ///
    /// It generates under the default [`Limits`](crate::Limits): see
    /// [`DefinedLibrary::cloud_config_with_limits`].
    pub fn cloud_config(
        &self,
        options: Option<Json>,
        instructions: Option<&str>,
    ) -> Result<String, PromptError> {
        self.cloud_config_with_limits(options, instructions, crate::Limits::DEFAULT)
    }

    /// [`DefinedLibrary::cloud_config`] under `limits`, through
    /// [`generate_system_prompt_with_limits`]: the request, the library's
    /// spec with its JSON Schema included, is refused when it nests past the
    /// JSON depth limit. The options are moved into the request, never
    /// copied, and freed with it without recursion.
    pub fn cloud_config_with_limits(
        &self,
        options: Option<Json>,
        instructions: Option<&str>,
        limits: crate::Limits,
    ) -> Result<String, PromptError> {
        let mut request = Map::new();
        request.insert("cloud".to_owned(), Json::Bool(true));
        request.insert("library".to_owned(), self.to_spec());
        if let Some(options) = options {
            request.insert("promptOptions".to_owned(), options);
        }
        if let Some(instructions) = instructions {
            request.insert("instructions".to_owned(), instructions.into());
        }
        let request = Json::Object(request);
        // `generateSystemPrompt` copies the library and the options into the
        // config with serde_json on a segment sized for the request's depth
        // (#203), so the request needs nothing of the caller's stack.
        let config = generate_system_prompt_with_limits(&request, limits);
        crate::free_json(request);
        config
    }

    /// The props the definition marks as bindings, as (component, prop)
    /// pairs: every `"binding": true` prop of the components the library
    /// keeps, in the order the prompt spec lists them. A runtime session
    /// reads these instead of the `$binding<...>` marks in the prompt spec's
    /// signatures.
    pub fn binding_props(&self) -> impl Iterator<Item = (&str, &str)> {
        self.components().flat_map(|component| {
            ordered_props(&component.props)
                .into_iter()
                .filter(|p| p.binding)
                .map(move |p| (component.name.as_str(), p.name.as_str()))
        })
    }

    /// What `toSpec()` and `prompt()` share: the root, the components with
    /// their signatures, the component groups, and the functions and
    /// actions, each left out as upstream leaves it out.
    fn prompt_fields(&self) -> Map<String, Json> {
        let mut spec = Map::new();
        if let Some(root) = &self.definition.root {
            spec.insert("root".to_owned(), root.as_str().into());
        }
        let components = self
            .components()
            .map(|component| {
                let entries = ordered_props(&component.props).into_iter().map(|p| Entry {
                    name: &p.name,
                    ty: &p.ty,
                    optional: p.optional,
                    binding: p.binding,
                });
                let entry = object([
                    (
                        "signature",
                        call_signature(&component.name, entries, None).into(),
                    ),
                    ("description", component.description.as_str().into()),
                ]);
                (component.name.clone(), entry)
            })
            .collect();
        spec.insert("components".to_owned(), Json::Object(components));
        if let Some(groups) = &self.definition.component_groups {
            let groups = groups
                .iter()
                .map(|group| {
                    let mut entry = Map::new();
                    entry.insert("name".to_owned(), group.name.as_str().into());
                    entry.insert("components".to_owned(), strings(&group.components));
                    if let Some(notes) = &group.notes {
                        entry.insert("notes".to_owned(), strings(notes));
                    }
                    Json::Object(entry)
                })
                .collect();
            spec.insert("componentGroups".to_owned(), Json::Array(groups));
        }
        // `buildCallSpecs`, left out when there are none.
        let call_spec = |name: &str, description: &str, params, returns| {
            object([
                (
                    "signature",
                    call_signature(name, param_entries(params), returns).into(),
                ),
                ("description", description.into()),
            ])
        };
        let functions: Map<String, Json> = self
            .functions()
            .map(|f| {
                let entry = call_spec(&f.name, &f.description, &f.params, f.returns.as_ref());
                (f.name.clone(), entry)
            })
            .collect();
        if !functions.is_empty() {
            spec.insert("functions".to_owned(), Json::Object(functions));
        }
        let actions: Map<String, Json> = self
            .actions()
            .map(|a| {
                (
                    a.name.clone(),
                    call_spec(&a.name, &a.description, &a.params, None),
                )
            })
            .collect();
        if !actions.is_empty() {
            spec.insert("actions".to_owned(), Json::Object(actions));
        }
        spec
    }

    /// The library the parser uses: [`Library::from_json_schema`] of
    /// [`DefinedLibrary::to_json_schema`].
    ///
    /// Writing the schema grows the stack as deep as the types go, and
    /// compiling it and freeing it use loops, so this needs no stack of its
    /// own at any depth, and costs time and memory in step with the
    /// definition's size: library actions that refer to each other share
    /// their shapes in the compiled library ([`Library::from_json_schema`]).
    pub fn library(&self) -> Library {
        let schema = self.to_json_schema();
        let library = Library::from_json_schema(&schema);
        crate::free_json(schema);
        library
    }

    /// Upstream's registry, for this library: which component each name
    /// refers to, and which names the record has.
    fn registry(&self) -> Registry<'_> {
        let mut last = HashMap::with_capacity(self.definition.components.len());
        for (i, component) in self.definition.components.iter().enumerate() {
            last.insert(component.name.as_str(), i);
        }
        Registry {
            last,
            named: true,
            inline_action_types: HashSet::new(),
            record: self.components().map(|c| c.name.as_str()).collect(),
            actions: (self.definition.actions.iter().enumerate())
                .map(|(i, a)| (a.name.as_str(), i))
                .collect(),
        }
    }

    fn definition_order<'a>(
        &'a self,
        registry: &mut Registry<'a>,
        work: Option<&SchemaWork>,
    ) -> Result<Vec<Node<'a>>, LibraryDefinitionError> {
        if self.definition.actions.is_empty() {
            return self.walk_definitions(registry, work, work.is_some(), None);
        }

        // The standalone call schemas use the plain registry. Inside a
        // reached action's $defs entry, a tag can share a definition only
        // when its projected body agrees with that definition.
        let unlimited = SchemaWork::new(usize::MAX);
        let budget = work.unwrap_or(&unlimited);
        let mut component_types = HashMap::new();
        let reachable =
            self.walk_definitions(registry, Some(budget), true, Some(&mut component_types))?;
        let mut shapes = SchemaShapes::default();
        let mut action_names = ActionNames::new(component_types);
        admit_definition_work(Some(budget), reachable.len())?;
        for node in reachable {
            if let Node::CustomAction(i) = node {
                let params = &self.definition.actions[i].params;
                admit_fields(Some(budget), params.iter().map(|p| p.name.as_str()))?;
                for param in in_property_order(params, |p| &p.name) {
                    shapes.type_shape(&param.ty, registry, budget, Some(&mut action_names))?;
                }
            }
        }
        registry.inline_action_types = action_names.inline;
        self.walk_definitions(registry, work, false, None)
    }

    /// The registered schemas in the order zod first meets them: depth first
    /// from the record's components in order, each one's references in the
    /// order its props hold them. Each node's references are listed once,
    /// when it is first met, and the walk keeps its own stack, so this is
    /// linear in the library's size whatever its references' shape.
    fn walk_definitions<'a>(
        &'a self,
        registry: &Registry<'_>,
        work: Option<&SchemaWork>,
        validate: bool,
        mut component_types: Option<&mut HashMap<&'a str, &'a TypeDescription>>,
    ) -> Result<Vec<Node<'a>>, LibraryDefinitionError> {
        let count = self.definition.components.len();
        let actions = self.definition.actions.len();
        admit_definition_work(work, count.saturating_add(actions))?;
        let mut seen_components = vec![false; count];
        let mut seen_actions = [false; 3];
        let mut seen_custom = vec![false; actions];
        let planning = component_types.is_some();
        let mut named = HashSet::new();
        let mut component_named = HashMap::<&str, &TypeDescription>::new();
        let mut comparison = SchemaComparison::default();
        let mut order = Vec::new();
        let mut stack = Vec::<std::vec::IntoIter<Node<'a>>>::new();
        let mut visit = |node: Node<'a>, order: &mut Vec<Node<'a>>| {
            let seen = match node {
                Node::Component(i) => &mut seen_components[i],
                Node::Action(action) => &mut seen_actions[action as usize],
                Node::CustomAction(i) => &mut seen_custom[i],
                Node::Named(name, inner, from_component) => {
                    // Pay before consulting the tables. Swift validates only
                    // types found in component props, including nested names.
                    admit_definition_work(work, name.len().saturating_add(1))?;
                    let mut edges = Vec::new();
                    let registered =
                        registry.named_reference(name, inner) && (!planning || from_component);
                    let first_use = registered && named.insert(name);
                    if validate && from_component {
                        let work = work.expect("validation has a work allowance");
                        if registry.named_component_collision(name) {
                            return Err(LibraryDefinitionError::NamedTypeComponentCollision {
                                name: name.to_owned(),
                            });
                        }
                        if registered {
                            if let Some(&first) = component_named.get(name) {
                                comparison.compare(
                                    (name, first),
                                    inner,
                                    registry,
                                    work,
                                    |name, inner| {
                                        edges.push(Node::Named(name, inner, true));
                                    },
                                )?;
                            } else {
                                component_named.insert(name, inner);
                                if let Some(types) = &mut component_types {
                                    types.insert(name, inner);
                                }
                            }
                        }
                    }
                    if first_use {
                        order.push(node);
                    }
                    if first_use || !registered {
                        references(inner, registry, work, from_component, &mut edges)?;
                    }
                    return Ok(edges);
                }
            };
            if *seen {
                return Ok(Vec::new());
            }
            *seen = true;
            order.push(node);
            let mut edges = Vec::new();
            match node {
                Node::Component(i) => {
                    let props = &self.definition.components[i].props;
                    admit_fields(work, props.iter().map(|p| p.name.as_str()))?;
                    for prop in ordered_props(props) {
                        references(&prop.ty, registry, work, true, &mut edges)?;
                    }
                }
                // The action's data: `type` (a literal), then its params.
                Node::CustomAction(i) => {
                    let params = &self.definition.actions[i].params;
                    admit_fields(work, params.iter().map(|p| p.name.as_str()))?;
                    for param in in_property_order(params, |p| &p.name) {
                        references(&param.ty, registry, work, false, &mut edges)?;
                    }
                }
                Node::Action(_) | Node::Named(..) => {}
            }
            Ok(edges)
        };
        for &root in &self.components {
            stack.push(visit(Node::Component(root), &mut order)?.into_iter());
            while let Some(edges) = stack.last_mut() {
                if let Some(node) = edges.next() {
                    let edges = visit(node, &mut order)?;
                    if !edges.is_empty() {
                        stack.push(edges.into_iter());
                    }
                } else {
                    stack.pop();
                }
            }
        }
        Ok(order)
    }
}

/// What a name refers to, as upstream's registry and component record say.
pub(crate) struct Registry<'a> {
    /// Each component name's last component, the one a reference means.
    last: HashMap<&'a str, usize>,
    /// The names the component record has (all but `__proto__`).
    record: HashSet<&'a str>,
    /// The library's own actions by name, each registered under its name.
    actions: HashMap<&'a str, usize>,
    /// Standalone call schemas use the plain metadata registry.
    named: bool,
    inline_action_types: HashSet<*const TypeDescription>,
}

impl Registry<'_> {
    /// Whether an action's shape is registered: unless the record has a
    /// component of its name (`if (!componentsRecord[id]) reg.add(...)`).
    fn registers(&self, action: ActionShape) -> bool {
        !self.record.contains(action.name())
    }

    pub(crate) fn named_component_collision(&self, name: &str) -> bool {
        // Both the component and the tag with an empty name are inline.
        !name.is_empty() && self.last.contains_key(name)
    }

    pub(crate) fn registers_named(&self, name: &str) -> bool {
        self.named
            && !name.is_empty()
            && !self.last.contains_key(name)
            && !self.actions.contains_key(name)
            && !matches!(name, "ActionExpression" | "OpenUrl" | "ToAssistant")
    }

    pub(crate) fn named_reference(&self, name: &str, inner: &TypeDescription) -> bool {
        self.registers_named(name)
            && !self
                .inline_action_types
                .contains(&std::ptr::from_ref(inner))
    }

    pub(crate) fn type_reference<'a>(&self, ty: &'a TypeDescription) -> Option<&'a str> {
        match ty {
            TypeDescription::Named(name, inner) if self.named_reference(name, inner) => Some(name),
            TypeDescription::Component(name) => Some(name),
            TypeDescription::Action(name) => match ActionShape::of(name.as_deref()) {
                Some(action) => self.registers(action).then(|| action.name()),
                None => name.as_deref(),
            },
            _ => None,
        }
    }
}

/// A registered schema: a component's props, a built-in action shape, or a
/// library action's data.
#[derive(Clone, Copy)]
enum Node<'a> {
    /// An index into the definition's components.
    Component(usize),
    Action(ActionShape),
    /// An index into the definition's actions.
    CustomAction(usize),
    Named(&'a str, &'a TypeDescription, bool),
}

/// The built-in action shapes, upstream's `ACTION_DEFS`.
#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub(crate) enum ActionShape {
    Expression = 0,
    OpenUrl = 1,
    ToAssistant = 2,
}

impl ActionShape {
    pub(crate) fn of(name: Option<&str>) -> Option<ActionShape> {
        match name {
            None => Some(ActionShape::Expression),
            Some("OpenUrl") => Some(ActionShape::OpenUrl),
            Some("ToAssistant") => Some(ActionShape::ToAssistant),
            Some(_) => None,
        }
    }

    fn name(self) -> &'static str {
        match self {
            ActionShape::Expression => "ActionExpression",
            ActionShape::OpenUrl => "OpenUrl",
            ActionShape::ToAssistant => "ToAssistant",
        }
    }

    /// What zod writes for the shape, from lang-core's built-ins:
    /// `actionSchema` is a union of the open-url data, the to-assistant data
    /// and a generic `{type, params?}`; a named step's is its data.
    fn schema(self) -> Json {
        match self {
            ActionShape::Expression => json!({"anyOf": [
                open_url_data(),
                to_assistant_data(),
                {
                    "type": "object",
                    "properties": {
                        "type": {"type": "string"},
                        "params": {
                            "type": "object",
                            "propertyNames": {"type": "string"},
                            "additionalProperties": {}
                        }
                    },
                    "required": ["type"],
                    "additionalProperties": false
                }
            ]}),
            ActionShape::OpenUrl => open_url_data(),
            ActionShape::ToAssistant => to_assistant_data(),
        }
    }
}

/// `z.object({ type: z.literal("open_url"), url: z.string() })`.
fn open_url_data() -> Json {
    json!({
        "type": "object",
        "properties": {
            "type": {"type": "string", "const": "open_url"},
            "url": {"type": "string"}
        },
        "required": ["type", "url"],
        "additionalProperties": false
    })
}

/// `z.object({ type: z.literal("continue_conversation"), context:
/// z.string().optional() })`.
fn to_assistant_data() -> Json {
    json!({
        "type": "object",
        "properties": {
            "type": {"type": "string", "const": "continue_conversation"},
            "context": {"type": "string"}
        },
        "required": ["type"],
        "additionalProperties": false
    })
}

/// Pay before ordering a shape or hashing its keys.
pub(crate) fn admit_fields<'a>(
    work: Option<&SchemaWork>,
    fields: impl Iterator<Item = &'a str>,
) -> Result<(), LibraryDefinitionError> {
    if work.is_some() {
        for field in fields {
            admit_definition_work(work, field.len().saturating_add(1))?;
        }
    }
    Ok(())
}

pub(crate) fn admit_definition_work(
    work: Option<&SchemaWork>,
    steps: usize,
) -> Result<(), LibraryDefinitionError> {
    if work.is_none_or(|work| work.charge(steps)) {
        Ok(())
    } else {
        Err(LibraryDefinitionError::WorkLimited)
    }
}

/// The registered schemas a type uses, in the order zod meets them. A
/// reference or a named type leaves its body to the definition-order walk.
fn references<'a>(
    ty: &'a TypeDescription,
    registry: &Registry<'_>,
    work: Option<&SchemaWork>,
    from_component: bool,
    out: &mut Vec<Node<'a>>,
) -> Result<(), LibraryDefinitionError> {
    crate::stack::grow_stack!(references(ty, registry, work, from_component, out));
    admit_definition_work(work, 1)?;
    match ty {
        TypeDescription::Component(name) => {
            admit_definition_work(work, name.len())?;
            if let Some(&i) = registry.last.get(name.as_str()) {
                out.push(Node::Component(i));
            }
        }
        TypeDescription::Action(name) => {
            admit_definition_work(work, name.as_ref().map_or(0, String::len))?;
            match ActionShape::of(name.as_deref()) {
                Some(action) => {
                    if registry.registers(action) {
                        out.push(Node::Action(action));
                    }
                }
                None => {
                    if let Some(&i) = name.as_deref().and_then(|n| registry.actions.get(n)) {
                        out.push(Node::CustomAction(i));
                    }
                }
            }
        }
        TypeDescription::Named(name, inner) => {
            admit_definition_work(work, name.len())?;
            out.push(Node::Named(name, inner, from_component));
        }
        TypeDescription::Array(t)
        | TypeDescription::ArrayWithMinimum(t, _)
        | TypeDescription::Default(t, _)
        | TypeDescription::Record(t)
        | TypeDescription::Nullable(t)
        | TypeDescription::PromptNamed(_, t) => references(t, registry, work, from_component, out)?,
        TypeDescription::Union(options) => {
            for option in options {
                references(option, registry, work, from_component, out)?;
            }
        }
        TypeDescription::Object(fields) => {
            admit_fields(work, fields.iter().map(|f| f.name.as_str()))?;
            for field in in_property_order(fields, |f| &f.name) {
                references(&field.ty, registry, work, from_component, out)?;
            }
        }
        TypeDescription::String
        | TypeDescription::Number
        | TypeDescription::Boolean
        | TypeDescription::Any
        | TypeDescription::Unknown
        | TypeDescription::Enum(_) => {}
    }
    Ok(())
}

/// `{"$ref": "#/$defs/<name>"}`, the name escaped as a JSON Pointer token.
fn reference(name: &str) -> Json {
    let target = format!("#/$defs/{}", json_pointer_token(name));
    object([("$ref", target.into())])
}

/// What `defineAction` registers under a library action's name: `z.object({
/// type: z.literal(name), params })`.
fn custom_action_schema(action: &ActionDefinition, registry: &Registry<'_>) -> Json {
    object([
        ("type", "object".into()),
        (
            "properties",
            object([
                (
                    "type",
                    object([
                        ("type", "string".into()),
                        ("const", action.name.as_str().into()),
                    ]),
                ),
                (
                    "params",
                    Json::Object(params_schema(&action.params, registry)),
                ),
            ]),
        ),
        ("required", json!(["type", "params"])),
        ("additionalProperties", false.into()),
    ])
}

/// A call's params as zod writes its object schema, in property order.
fn params_schema(params: &[FieldDefinition], registry: &Registry<'_>) -> Map<String, Json> {
    object_schema(
        in_property_order(params, |p| &p.name)
            .into_iter()
            .map(|p| (p.name.as_str(), &p.ty, p.optional)),
        registry,
        None,
    )
}

/// A call's params as signature entries, in property order; a param is no
/// binding.
fn param_entries(params: &[FieldDefinition]) -> impl Iterator<Item = Entry<'_>> {
    in_property_order(params, |p| &p.name)
        .into_iter()
        .map(|p| Entry {
            name: &p.name,
            ty: &p.ty,
            optional: p.optional,
            binding: false,
        })
}

/// A component's props as zod writes its object schema.
fn props_schema(component: &ComponentDefinition, registry: &Registry<'_>) -> Map<String, Json> {
    object_schema(
        ordered_props(&component.props)
            .into_iter()
            .map(|p| (p.name.as_str(), &p.ty, p.optional)),
        registry,
        None,
    )
}

/// An object's entries (a component's props, or an inline object's fields,
/// already in property order) as zod writes its object schema: a nullable
/// entry stays in `required`, an optional one is left out.
fn object_schema<'a>(
    entries: impl Iterator<Item = (&'a str, &'a TypeDescription, bool)>,
    registry: &Registry<'_>,
    named_fields: Option<&[FieldDefinition]>,
) -> Map<String, Json> {
    let mut properties = Map::new();
    let mut required = Vec::new();
    for (name, ty, optional) in entries {
        properties.insert(
            name.to_owned(),
            type_schema(ty, registry, named_fields.is_some()),
        );
        if named_fields.is_none() && !optional {
            required.push(Json::String(name.to_owned()));
        }
    }
    if let Some(fields) = named_fields {
        // Swift takes required from the declarations, including defaults,
        // independently of how it orders or replaces property keys.
        required.extend(
            fields
                .iter()
                .filter(|f| !f.optional || f.has_default())
                .map(|f| Json::String(f.name.clone())),
        );
    }
    let mut schema = Map::new();
    schema.insert("type".to_owned(), "object".into());
    schema.insert("properties".to_owned(), Json::Object(properties));
    if !required.is_empty() {
        schema.insert("required".to_owned(), Json::Array(required));
    }
    schema.insert("additionalProperties".to_owned(), false.into());
    schema
}

/// What zod writes for a type. The walk goes as deep as the type, which
/// reading bounded (see the `library_definition` module docs), growing the
/// stack on demand; a reference is written as a `$ref`, not followed.
fn type_schema(ty: &TypeDescription, registry: &Registry<'_>, named_body: bool) -> Json {
    crate::stack::grow_stack!(type_schema(ty, registry, named_body));
    if let Some(name) = registry.type_reference(ty) {
        return reference(name);
    }
    let schema = |ty| type_schema(ty, registry, named_body);
    match ty {
        TypeDescription::String => object([("type", "string".into())]),
        TypeDescription::Number => object([("type", "number".into())]),
        TypeDescription::Boolean => object([("type", "boolean".into())]),
        TypeDescription::Any | TypeDescription::Unknown => Json::Object(Map::new()),
        TypeDescription::Enum(values) => {
            let words = enum_words(values);
            if words.is_empty() {
                // An empty enum accepts nothing, as z.never().
                return object([("not", Json::Object(Map::new()))]);
            }
            let words = words.into_iter().map(|w| Json::String(w.to_owned()));
            object([
                ("type", "string".into()),
                ("enum", Json::Array(words.collect())),
            ])
        }
        TypeDescription::Array(items) => {
            object([("type", "array".into()), ("items", schema(items))])
        }
        TypeDescription::ArrayWithMinimum(items, min) => object([
            ("minItems", Json::Number(min.clone())),
            ("type", "array".into()),
            ("items", schema(items)),
        ]),
        TypeDescription::Union(options) => any_of(options.iter().map(schema).collect()),
        TypeDescription::Object(fields) => Json::Object(object_schema(
            in_property_order(fields, |f| &f.name)
                .into_iter()
                .map(|f| (f.name.as_str(), &f.ty, f.optional)),
            registry,
            named_body.then_some(fields),
        )),
        TypeDescription::Record(values) => object([
            ("type", "object".into()),
            ("propertyNames", object([("type", "string".into())])),
            ("additionalProperties", schema(values)),
        ]),
        TypeDescription::Default(inner, value) => {
            let mut result = Map::new();
            result.insert(
                "default".to_owned(),
                crate::library::clone_json(value.as_ref()),
            );
            if let Json::Object(body) = schema(inner) {
                result.extend(body);
            }
            Json::Object(result)
        }
        TypeDescription::Nullable(inner) => {
            any_of(vec![schema(inner), object([("type", "null".into())])])
        }
        TypeDescription::Named(_, inner) | TypeDescription::PromptNamed(_, inner) => schema(inner),
        TypeDescription::Component(_) => unreachable!("component reference"),
        TypeDescription::Action(name) => ActionShape::of(name.as_deref())
            .expect("unregistered built-in action shape")
            .schema(),
    }
}

/// `{"anyOf": options}`, compacted as zod 4.6.7's `compactTypeUnion` does:
/// when every option is a bare type assertion (an object whose only key is
/// `type`, a string or a list of strings), the options become one `type`,
/// each type once in first-seen order, a single one as a string. The options
/// were compacted when they were written, as zod compacts each one first.
fn any_of(options: Vec<Json>) -> Json {
    let mut types: Vec<&str> = Vec::new();
    let bare = !options.is_empty()
        && options.iter().all(|option| {
            bare_types(option).is_some_and(|members| {
                for member in members {
                    if !types.contains(&member) {
                        types.push(member);
                    }
                }
                true
            })
        });
    if !bare {
        return object([("anyOf", Json::Array(options))]);
    }
    let ty = match types.as_slice() {
        [single] => Json::String((*single).to_owned()),
        _ => Json::Array(
            types
                .iter()
                .map(|t| Json::String((*t).to_owned()))
                .collect(),
        ),
    };
    object([("type", ty)])
}

/// The types a bare type assertion (`{"type": "string"}` or `{"type":
/// ["string", "null"]}`, nothing else) allows; `None` for anything else.
fn bare_types(option: &Json) -> Option<Vec<&str>> {
    let map = option.as_object().filter(|m| m.len() == 1)?;
    match map.get("type")? {
        Json::String(member) => Some(vec![member.as_str()]),
        Json::Array(members) => members.iter().map(Json::as_str).collect(),
        _ => None,
    }
}

/// The props in JavaScript property order, as a zod shape iterates them.
fn ordered_props(props: &[PropDefinition]) -> Vec<&PropDefinition> {
    in_property_order(props, |p| &p.name)
}

/// A name as one JSON Pointer reference token: `~` as `~0`, `/` as `~1`.
fn json_pointer_token(name: &str) -> std::borrow::Cow<'_, str> {
    if name.contains(['~', '/']) {
        name.replace('~', "~0").replace('/', "~1").into()
    } else {
        name.into()
    }
}

fn object<const N: usize>(entries: [(&str, Json); N]) -> Json {
    Json::Object(
        entries
            .into_iter()
            .map(|(key, value)| (key.to_owned(), value))
            .collect(),
    )
}

fn strings(items: &[String]) -> Json {
    Json::Array(items.iter().map(|s| Json::String(s.clone())).collect())
}
