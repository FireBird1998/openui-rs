//! Lowering expression trees to elements and plain values: resolving
//! references, mapping positional args to named props, applying defaults and
//! reporting invalid props, as the reference parser's `materializeValue` and
//! `materializeExpr`.

use std::collections::HashSet;
use std::sync::Arc;

use crate::Limits;
use crate::ast::{Ast, ComponentId, RefType};
use crate::builtins::is_reserved_call;
use crate::js::{JsObject, OBJECT_PROTOTYPE_KEYS, json_string_len};
use crate::library::{Call, CallKind, Library, Param};
use crate::result::{Element, ValidationError, Value, json_shaped};
use crate::table::{Cache, Entry, Output, Reach, Slot, Table};
use crate::validation::{
    Issue, element_parts, is_ast_node, params_signature, resolve_invalid_value,
    validate_schema_value,
};

mod aliases;

pub(crate) struct Ctx<'a> {
    pub table: &'a Table,
    pub cache: &'a mut Cache,
    pub library: &'a Library,
    pub partial: bool,
    /// Statements being materialized right now, to break reference cycles.
    pub visited: Visiting,
    pub aliases: Option<Box<aliases::Aliases>>,
    /// The statement errors are attributed to.
    pub current_statement_id: Option<String>,
    /// Open materialize calls, across references too: a chain of references
    /// nests as deeply as one big expression.
    pub depth: usize,
    /// A grown-stack cut stops later sibling descents through this context.
    pub stack_cut: bool,
    /// About how many bytes of JSON the result has grown to so far, counting
    /// every place a statement is inlined. See [`Limits::result_size`].
    pub size: usize,
    /// The parse's limits.
    pub limits: Limits,
    pub schema_work: Option<&'a crate::library::SchemaWork>,
    /// How many times something was cut so far, at the result-size limit or
    /// the depth limit: what tells a value the limits made null from one the
    /// program wrote as null.
    pub cuts: usize,
    /// A limit cut something inside the value being checked: a required
    /// field found null or missing in it isn't reported as the program's.
    /// Anywhere in it, since a value doesn't say which of its nulls a limit
    /// made: one the program did write there goes unreported too, in a
    /// result that says it was cut.
    pub cut_inside: bool,
    /// What the materialization in progress has done on the side.
    pub frame: Frame,
}

/// Dense statement slots make cycle membership a constant-time bit lookup.
/// Unlike scanning the open alias path, this stays linear at raised depth.
#[derive(Default)]
pub(crate) struct Visiting {
    bits: Vec<u64>,
    count: usize,
}
impl Visiting {
    fn contains(&self, slot: &Slot) -> bool {
        #[cfg(test)]
        cost_tests::visit();
        self.bits
            .get(*slot as usize / 64)
            .is_some_and(|word| word & (1 << (*slot % 64)) != 0)
    }
    fn is_empty(&self) -> bool {
        self.count == 0
    }
    fn insert(&mut self, slot: Slot) {
        self.count += 1;
        let index = slot as usize / 64;
        if self.bits.len() <= index {
            self.bits.resize(index + 1, 0);
        }
        if let Some(word) = self.bits.get_mut(index) {
            *word |= 1 << (slot % 64);
        }
    }
    fn remove(&mut self, slot: &Slot) {
        self.count -= 1;
        if let Some(word) = self.bits.get_mut(*slot as usize / 64) {
            *word &= !(1 << (*slot % 64));
        }
    }
}

/// An error, or the errors of a statement reached, in the order met. The
/// reference memoizes each statement per pass (as a value and as an
/// expression), so one reached again reports nothing, unless it met an
/// unresolved or cyclic reference: then it wasn't memoized, and is
/// materialized, errors and all, every time. Kept apart, a statement's errors
/// don't depend on what the pass reported before it, so they can be cached
/// across passes; [`flatten_errors`] applies the memo for each.
#[derive(Clone, Debug)]
pub(crate) enum ErrorPart {
    Own(ValidationError),
    Reached {
        key: (Slot, bool),
        memoized: bool,
        parts: Arc<Vec<ErrorPart>>,
    },
}

/// A pass's errors as the reference reports them: a memoized statement's only
/// where it's first reached.
pub(crate) fn flatten_errors(parts: &[ErrorPart]) -> Vec<ValidationError> {
    fn walk(
        parts: &[ErrorPart],
        seen: &mut HashSet<(Slot, bool)>,
        out: &mut Vec<ValidationError>,
    ) -> bool {
        crate::stack::grow_stack!(walk(parts, seen, out), budget else false);
        for part in parts {
            #[cfg(test)]
            cost_tests::visit();
            match part {
                ErrorPart::Own(error) => out.push(error.clone()),
                ErrorPart::Reached {
                    key,
                    memoized,
                    parts,
                } => {
                    if *memoized && !seen.insert(*key) {
                        continue;
                    }
                    if !walk(parts, seen, out) {
                        return false;
                    }
                }
            }
        }
        true
    }
    if crate::progress::stalled_so_far() {
        return Vec::new();
    }
    let mut out = Vec::new();
    walk(parts, &mut HashSet::new(), &mut out);
    out
}

/// An unresolved name, or those of a statement reached, in the order met.
/// A statement's are shared with whatever reaches it, never copied: under a
/// chain of references each level would otherwise hold them all again, a
/// thousand times the program between them. A statement with none adds no
/// part, so a list is empty exactly when it holds no names.
#[derive(Clone, Debug)]
pub(crate) enum UnresolvedPart {
    Own(String),
    Reached(Arc<Vec<UnresolvedPart>>),
}

/// A pass's unresolved names as the reference lists them: each where it was
/// met, a reached statement's every time it's reached. Each was counted
/// against the result-size limit where it was met or replayed, so the list
/// is within it.
pub(crate) fn flatten_unresolved(parts: &[UnresolvedPart]) -> Vec<String> {
    fn walk(parts: &[UnresolvedPart], out: &mut Vec<String>) -> bool {
        crate::stack::grow_stack!(walk(parts, out), budget else false);
        for part in parts {
            #[cfg(test)]
            cost_tests::visit();
            match part {
                UnresolvedPart::Own(name) => out.push(name.clone()),
                UnresolvedPart::Reached(parts) => {
                    if !walk(parts, out) {
                        return false;
                    }
                }
            }
        }
        true
    }
    if crate::progress::stalled_so_far() {
        return Vec::new();
    }
    let mut out = Vec::new();
    walk(parts, &mut out);
    out
}

/// The side effects of materializing one statement (or the entry): errors
/// and unresolved references in the order they were met, the statements
/// reached, and how deep it went. A fresh frame is opened for each statement
/// so its effects can be cached and replayed with it.
#[derive(Default)]
pub(crate) struct Frame {
    /// Charges outside the retained AST: diagnostics, reference walks, and
    /// construction costs kept when a call discards its arguments.
    side_size: usize,
    /// Defaults copied from the library in this frame.
    defaults_used: usize,
    /// Absolute size before releasing temporary call arguments or defaults.
    peak: usize,
    pub errors: Vec<ErrorPart>,
    pub unresolved: Vec<UnresolvedPart>,
    /// Every defined statement looked up here, sorted and deduplicated when
    /// the frame closes.
    pub reached: Vec<Slot>,
    /// The reached trees of the cached statements taken as they were, and of
    /// the statements materialized afresh inside this one.
    pub children: Vec<Arc<Reach>>,
    /// The deepest `depth` a materialize call started at.
    pub max_depth: usize,
    /// A reference hit a statement already being materialized.
    pub cycle: bool,
    /// Went past the depth limit; the deeper parts became null.
    pub limited: bool,
    /// Grew past the result-size limit; the rest became null or was left
    /// out.
    pub size_limited: bool,
    /// Checked a library component, function or action against the library,
    /// which a stream's still-arriving text changes (`Ctx::partial`). Only
    /// this frame's own checks matter: a state default reaching another
    /// statement already forbids sharing modes, whatever that statement reads.
    pub partial_read: bool,
    alias_marks: Option<Box<aliases::Marked>>,
}

/// What each piece adds to [`Ctx::size`]: about the bytes of JSON it writes,
/// erring high, so the result's JSON stays under the limit.
const ELEMENT_SIZE: usize = 100;
/// An error's keys and punctuation, with the longest code and a severity.
const ERROR_SIZE: usize = 106;

/// What a cut node writes in an expression, `{"k":"Null"}` and a comma, and
/// as a value, no more than `false` and one.
const NULL_EXPR: usize = 13;
const NULL_VALUE: usize = 6;
/// What following a reference into its statement adds, whatever the
/// statement writes. An alias writes nothing of its own, so a chain of them
/// the depth limit cuts and cannot reuse here would otherwise be walked again
/// for every reference to it at no count: time and memory with no bound but
/// the program's size (35 s and some 20 GB at the default limits). Counted,
/// the walks end where the result-size limit does. A statement followed
/// holds several hundred bytes while the result lives, so this is a small
/// part of that: more would cut small programs that reuse a statement
/// hundreds of times.
const REFERENCE_SIZE: usize = 32;

/// What an error adds to [`Ctx::size`]: `message_len` is its message's
/// length as JSON, `statement_len` its statement name's.
fn issue_size(component: &str, path: &str, message_len: usize, statement_len: usize) -> usize {
    ERROR_SIZE + message_len + json_string_len(component) + json_string_len(path) + statement_len
}

/// The JSON a node writes besides its children (counted when they are
/// materialized) and inlined statements (counted when inlined). In value
/// mode, runtime expressions are counted in expression mode instead, and a
/// component becoming an element adds the rest of `ELEMENT_SIZE` later.
fn json_size(node: &Ast, expr: bool) -> usize {
    let size = match node {
        Ast::Ref(_) => 0,
        Ast::Str(v) => 20 + json_string_len(v),
        Ast::Num(_) => 41,
        Ast::Bool(_) => 23,
        Ast::Null => NULL_EXPR,
        Ast::Ph(n) | Ast::StateRef(n) => 24 + n.len(),
        Ast::RuntimeRef { n, .. } => runtime_ref_size(n),
        Ast::Arr(_) => 22,
        Ast::Obj(_) => 26,
        // A function call also writes `,"fn":true`.
        Ast::Comp {
            name,
            function,
            component_id,
            ..
        } => {
            34 + name.len()
                + if *function { 10 } else { 0 }
                + component_id.as_ref().map_or(0, ComponentId::member_size)
        }
        Ast::BinOp { .. } | Ast::Ternary { .. } => 42,
        Ast::UnaryOp { .. } => 36,
        Ast::Index { .. } => 34,
        Ast::Member { field, .. } => 36 + json_string_len(field),
        Ast::Assign { target, .. } => 38 + target.len(),
    };
    match node {
        _ if expr => size,
        // Plain values write less than their AST would.
        Ast::Str(v) => 3 + json_string_len(v),
        Ast::Num(_) => 25,
        Ast::Bool(_) | Ast::Null | Ast::Ph(_) => 6,
        Ast::Arr(_) | Ast::Obj(_) => 3,
        Ast::Ref(_) | Ast::Comp { .. } => size,
        _ => 0,
    }
}

/// A reference kept as written, `{"k":"Ref","n":…}`, if it fits: an `@Each`
/// iterator and the references to it in its template. [`json_size`] counts
/// a reference as nothing, since it's priced as what it resolves to.
fn kept_ref(node: &Ast, name: &str, ctx: &mut Ctx) -> Ast {
    if ctx.grow(20 + json_string_len(name)) {
        node.clone()
    } else {
        ctx.cut(NULL_EXPR);
        Ast::Null
    }
}

/// What a reference to a query or mutation statement writes, as the longer
/// of the two: `{"k":"RuntimeRef","n":…,"refType":"mutation"}` and a comma.
fn runtime_ref_size(name: &str) -> usize {
    47 + json_string_len(name)
}

/// The size charged for a default is its compact serde_json length. Serde
/// spells some numbers and strings differently from the JS result writer.
/// Grow the stack at each container and let serde format only scalar values.
pub(crate) fn default_json_len(value: &serde_json::Value) -> usize {
    crate::stack::grow_stack!(default_json_len(value));
    use serde_json::Value as Json;
    match value {
        Json::Array(items) => {
            let brackets_and_commas = 2 + items.len().saturating_sub(1);
            items
                .iter()
                .map(default_json_len)
                .fold(brackets_and_commas, usize::saturating_add)
        }
        Json::Object(fields) => {
            let braces_and_commas = 2 + fields.len().saturating_sub(1);
            fields.iter().fold(braces_and_commas, |len, (key, child)| {
                let quoted = serde_json::to_string(key).map_or(usize::MAX, |s| s.len());
                len.saturating_add(quoted)
                    .saturating_add(1) // colon
                    .saturating_add(default_json_len(child))
            })
        }
        scalar => scalar.to_string().len(),
    }
}

impl Ctx<'_> {
    /// Record a validation error. Its JSON counts against the result-size
    /// limit like the rest of the result, so past the limit it's cut and the
    /// result flagged: an item costing a few bytes of program can cost a
    /// hundred of error message, which would otherwise amplify without bound.
    pub(crate) fn push_issue(&mut self, component: &str, path: &str, issue: Issue) {
        if self.schema_work_cut() {
            return;
        }
        let message = issue.message(component, path);
        let statement_len = self
            .current_statement_id
            .as_deref()
            .map_or(0, json_string_len);
        let size = issue_size(component, path, json_string_len(&message), statement_len);
        if !self.grow(size) {
            return;
        }
        self.frame.side_size += size;
        self.frame.errors.push(ErrorPart::Own(ValidationError {
            code: issue.code(),
            component: component.to_owned(),
            path: path.to_owned(),
            message,
            statement_id: self.current_statement_id.clone(),
            severity: issue.severity(),
        }));
    }

    /// Whether [`Ctx::push_issue`] would record an error whose message is
    /// `message_len` bytes, in a statement whose name is no longer than
    /// `statement_len`; if not, the result is cut here as it would be there.
    /// For an error that costs as much to word as it writes: asked first, one
    /// that doesn't fit is never built.
    pub(crate) fn issue_fits(
        &mut self,
        component: &str,
        path: &str,
        message_len: usize,
        statement_len: usize,
    ) -> bool {
        self.fits(issue_size(component, path, message_len, statement_len))
    }

    /// Record an unresolved reference, within the result-size limit as
    /// [`Ctx::push_issue`] records an error.
    fn unresolved(&mut self, name: &str) {
        if !self.grow(name.len() + 3) {
            return;
        }
        self.frame.side_size += name.len() + 3;
        self.frame
            .unresolved
            .push(UnresolvedPart::Own(name.to_owned()));
    }

    /// Differences within one frame price the AST built between two points,
    /// excluding side effects that a second occurrence would not write.
    fn ast_size(&self) -> usize {
        self.size.saturating_sub(self.frame.side_size)
    }

    /// Release AST bytes discarded by call validation. Remember the high-water
    /// mark so cache reuse requires the same room as walking the call afresh.
    fn discard_call_args(&mut self, start: &CallStart) {
        let bytes = self.ast_size() - start.ast_size;
        if self.frame.children.len() != start.statements
            || self.frame.defaults_used != start.defaults_used
            || self.cuts != start.cuts
        {
            // A reference can leave the value in the statement cache. A
            // library default can cost much more to copy than the call's
            // source. Keep their construction bounded even for invalid calls,
            // and never reopen room a limit already cut.
            self.frame.side_size += bytes;
        } else {
            self.frame.peak = self.frame.peak.max(self.size);
            self.size -= bytes;
        }
    }

    /// Exhaust the existing size state on the cold ceiling path. Raising
    /// the depth bound here prevents sibling recovery from setting a depth
    /// flag: the stall, rather than input nesting, stopped this walk.
    #[cold]
    #[inline(never)]
    pub(crate) fn stack_stalled(&mut self) {
        self.stack_cut = true;
        self.size = self.size.max(1);
        self.limits = self.limits.with_result_size(0).with_depth(usize::MAX);
        self.frame.size_limited = true;
    }

    /// Whether the result could grow by `more` and stay within the
    /// result-size limit. Asking cuts nothing.
    fn would_fit(&self, more: usize) -> bool {
        self.size
            .checked_add(more)
            .is_some_and(|size| size <= self.limits.result_size())
    }

    /// Whether the result can still grow by `more`; if not, it's cut here.
    fn fits(&mut self, more: usize) -> bool {
        if !self.would_fit(more) {
            self.frame.size_limited = true;
            self.cuts += 1;
            return false;
        }
        true
    }

    /// Grow the result by `more` if it fits ([`Ctx::fits`]), and say whether
    /// it did.
    pub(crate) fn grow(&mut self, more: usize) -> bool {
        if !self.fits(more) {
            return false;
        }
        self.size += more;
        true
    }

    /// Count the `placeholder` bytes written where something was cut. They
    /// count even past the limit: a cut list writes one for each item, and
    /// nested calls write the list again at every level, so uncounted they
    /// multiply without end. Past the limit the result is [`Ctx::full`].
    pub(crate) fn cut(&mut self, placeholder: usize) {
        self.size = self.size.saturating_add(placeholder);
        self.full();
    }

    /// Whether the result has passed the result-size limit, which what's
    /// charged without asking can do: placeholders for what was cut, keys,
    /// an element's own JSON. A list stops here, its remaining items left
    /// out and the result flagged, so no more than that is written past the
    /// limit for each list still open.
    pub(crate) fn full(&mut self) -> bool {
        self.schema_work_cut();
        let full = self.size > self.limits.result_size();
        self.frame.size_limited |= full;
        self.cuts += usize::from(full);
        full
    }

    /// Space for the current expansion. Every copy also pays the parse-wide
    /// schema work allowance, including copies discarded before they reach the result.
    pub(crate) fn schema_room(&self) -> usize {
        self.limits.result_size().saturating_sub(self.size)
    }

    fn schema_expansion_cut(&mut self) {
        self.cut(self.schema_room().saturating_add(1));
    }

    fn schema_work_left(&self) -> usize {
        self.schema_work
            .map_or(0, crate::library::SchemaWork::remaining)
    }

    fn replay_schema_work(&self, steps: usize) -> bool {
        steps == 0
            || self
                .schema_work
                .is_some_and(|work| work.remaining() >= steps && work.charge(steps))
    }

    pub(crate) fn schema_work_cut(&mut self) -> bool {
        let cut = self
            .schema_work
            .is_some_and(crate::library::SchemaWork::exhausted);
        if cut && self.size <= self.limits.result_size() {
            self.size = self.limits.result_size().saturating_add(1);
            self.frame.size_limited = true;
            self.cuts += 1;
        }
        cut
    }

    pub(crate) fn schema_data<'s>(
        &mut self,
        schema: &crate::library::SchemaNode<'s>,
    ) -> Option<crate::library::SchemaData<'s>> {
        if self.schema_work_cut() {
            return None;
        }
        self.schema_data_in(schema, &mut self.schema_room())
    }

    pub(crate) fn schema_data_in<'s>(
        &mut self,
        schema: &crate::library::SchemaNode<'s>,
        room: &mut usize,
    ) -> Option<crate::library::SchemaData<'s>> {
        let data = schema.data(room);
        if data.is_none() {
            self.schema_expansion_cut();
        } else {
            // A cached statement must have room for the temporary expansion
            // at the same point in its walk, even when it later discards it.
            let used = self.schema_room().saturating_sub(*room);
            self.frame.peak = self.frame.peak.max(self.size.saturating_add(used));
        }
        data
    }

    /// Count a library default written in place of what the program gave,
    /// as [`Ctx::cut`] counts a placeholder; `each` is how many bytes a byte
    /// of it becomes where it's written.
    pub(crate) fn default_used(&mut self, default: &serde_json::Value, each: usize) {
        self.frame.defaults_used += 1;
        self.cut(
            default_json_len(default)
                .saturating_mul(each)
                .saturating_add(1),
        );
    }

    fn unknown_component(&mut self, name: &str) {
        let library = self.library;
        let available = library.component_names().map(str::to_owned).collect();
        self.push_issue(name, "", Issue::UnknownComponent { available });
    }

    /// Note a materialize call starting at the current depth, writing about
    /// `size` bytes; `None` past either limit, and the `placeholder` bytes
    /// written in the node's place grow the result instead ([`Ctx::cut`]).
    fn enter(&mut self, size: usize, placeholder: usize) -> Option<()> {
        self.frame.max_depth = self.frame.max_depth.max(self.depth);
        if self.depth >= self.limits.depth() {
            self.frame.limited = true;
            self.cuts += 1;
            self.cut(placeholder);
            return None;
        }
        if !self.grow(size) {
            self.cut(placeholder);
            return None;
        }
        self.depth += 1;
        Some(())
    }
}

/// Iterator variables in scope inside `@Each` templates.
type Scope = HashSet<String>;

/// Lower a node to what ends up in the tree: elements, plain values, and AST
/// for builtins and runtime expressions; `Null` for placeholders and for
/// components that had to be dropped. Past the depth limit, `Null`.
pub(crate) fn materialize_value(node: &Ast, ctx: &mut Ctx) -> Value {
    crate::stack::grow_stack!(materialize_value(node, ctx), budget else { ctx.stack_stalled(); Value::Null });
    if ctx.enter(json_size(node, false), NULL_VALUE).is_none() {
        return Value::Null;
    }
    let value = materialize_value_at_depth(node, ctx);
    ctx.depth -= 1;
    value
}

// The functions on the recursive path stay small, and the heavier
// non-recursive work lives in `#[inline(never)]` helpers. In unoptimized
// builds a frame holds every temporary its function could need, so this is
// what keeps a walk to the default depth limit inside one stack segment.
fn materialize_value_at_depth(node: &Ast, ctx: &mut Ctx) -> Value {
    match node {
        Ast::Ref(name) => match resolve_ref(name, ctx, Mode::Value) {
            Resolved::Value(v) => v,
            Resolved::Ast(a) => Value::Ast(Arc::new(a)),
        },
        Ast::Str(v) => Value::Str(v.clone()),
        Ast::Num(n) => Value::Num(*n),
        Ast::Bool(b) => Value::Bool(*b),
        Ast::Null | Ast::Ph(_) => Value::Null,
        Ast::Arr(els) => materialize_array(els, ctx),
        Ast::Obj(entries) => materialize_object(entries, ctx),
        Ast::Comp {
            name,
            args,
            function,
            mapped_props,
            component_id,
        } => materialize_comp(name, args, *function, mapped_props, component_id, ctx),
        // Runtime expressions stay AST, with their insides normalized.
        _ => Value::Ast(Arc::new(materialize_expr(node, ctx, &Scope::new()))),
    }
}

fn materialize_array(els: &[Ast], ctx: &mut Ctx) -> Value {
    let mut items = Vec::new();
    for el in els {
        if ctx.full() {
            break;
        }
        if matches!(el, Ast::Ph(_)) {
            continue; // unresolved placeholders drop out of arrays
        }
        let value = materialize_value(el, ctx);
        // So do components and refs that came out null (dropped, unresolved, unknown).
        if matches!(value, Value::Null) && matches!(el, Ast::Comp { .. } | Ast::Ref(_)) {
            continue;
        }
        items.push(value);
    }
    Value::Arr(Arc::new(items))
}

fn materialize_object(entries: &[(String, Ast)], ctx: &mut Ctx) -> Value {
    let mut obj = JsObject::new();
    for (key, value) in entries {
        if ctx.full() || !ctx.grow(json_string_len(key) + 4) {
            break;
        }
        let value = materialize_value(value, ctx);
        set_object_literal(&mut obj, key, value);
    }
    Value::Obj(Arc::new(obj))
}

/// The inert equivalent of assignment while constructing a literal object.
#[inline]
fn set_object_literal(obj: &mut JsObject<Value>, key: &str, value: Value) {
    // A null assignment removes inheritance without making an own key.
    // A later assignment then creates an ordinary own __proto__ field.
    if key == "__proto__" && matches!(value, Value::Null) && obj.has(key) && !obj.has_own(key) {
        obj.drop_prototype();
    } else {
        if key == "__proto__"
            && !obj.has_own(key)
            && obj.has(key)
            && matches!(
                value,
                Value::Obj(_) | Value::Arr(_) | Value::Element(_) | Value::Ast(_)
            )
        {
            obj.note_unrepresented_prototype();
        }
        obj.set(key, value);
    }
}

#[derive(Clone, Copy)]
enum Mode {
    Value,
    Expr,
}

enum Resolved {
    Value(Value),
    Ast(Ast),
}

/// Inline the referenced statement. Unknown or cyclic refs are recorded as
/// unresolved; refs to Query/Mutation statements become `RuntimeRef`s.
///
/// A statement materialized before is taken from the cache when it's still
/// there (a change to anything it references drops it) and it fits under the
/// depth limit from here. A cached statement can't reach a statement being
/// materialized right now: that would be a cycle, and a materialization that
/// met a cycle is never cached.
fn resolve_ref(name: &str, ctx: &mut Ctx, mode: Mode) -> Resolved {
    // In an expression the placeholder is written (`{"k":"Ph","n":name}`),
    // so it grows the result like any node: a component's `mappedProps`
    // writes it again, so nested calls would otherwise multiply what's
    // written past what's counted. As a value it's null, which an array
    // leaves out.
    let placeholder = |ctx: &mut Ctx, mode: Mode| match mode {
        Mode::Expr => {
            let node = Ast::Ph(name.to_owned());
            if ctx.grow(json_size(&node, true)) {
                Resolved::Ast(node)
            } else {
                ctx.cut(NULL_EXPR);
                Resolved::Ast(Ast::Null)
            }
        }
        Mode::Value => {
            ctx.cut(NULL_VALUE);
            Resolved::Value(Value::Null)
        }
    };
    let table = ctx.table;
    let Some(slot) = table.slot(name) else {
        ctx.unresolved(name);
        return placeholder(ctx, mode);
    };
    let target = match table.get(slot) {
        Some(stmt) if !ctx.visited.contains(&slot) => stmt.expr(),
        found => {
            ctx.frame.cycle |= found.is_some();
            ctx.unresolved(name);
            return placeholder(ctx, mode);
        }
    };
    ctx.frame.reached.push(slot);
    if let Ast::Comp { name: callee, .. } = target
        && is_reserved_call(callee)
    {
        let ref_type = if callee.as_ref() == "Mutation" {
            RefType::Mutation
        } else {
            RefType::Query
        };
        // Written wherever it's referenced, so it grows the result like any
        // node: a list of them inside nested calls would otherwise multiply
        // what's written far past what's counted.
        if !ctx.grow(runtime_ref_size(name)) {
            return cut_reference(ctx, mode);
        }
        let node = Ast::RuntimeRef {
            n: name.to_owned(),
            ref_type,
        };
        return match mode {
            Mode::Expr => Resolved::Ast(node),
            Mode::Value => Resolved::Value(Value::Ast(Arc::new(node))),
        };
    }

    // Raised-depth cuts can span thousands of aliases per reference. Keep
    // the default path unchanged and jump only proven, missing-name tails.
    if ctx.limits.depth() > crate::MAX_DEPTH
        && matches!(target, Ast::Ref(_))
        && let Some(resolved) = aliases::resolve(slot, mode, ctx)
    {
        return resolved;
    }

    let expr = matches!(mode, Mode::Expr);
    if let Some(entry) = ctx.cache.get(slot, ctx.partial, expr)
        && match entry.depth_cut {
            Some((depth, _)) => ctx.depth == depth && ctx.visited.is_empty(),
            None => ctx.depth + entry.r_max < ctx.limits.depth(),
        }
        && ctx.would_fit(entry.peak)
        && ctx.replay_schema_work(entry.schema_work)
    {
        // Replay only a whole subtree that fits. Otherwise walk it afresh:
        // the remaining room may hold a prefix, and keys, errors and element
        // overhead are charged after their children's fit checks. Rejecting
        // the total here would cut differently depending on cache history.
        ctx.frame.peak = ctx.frame.peak.max(ctx.size + entry.peak);
        ctx.size += entry.size;
        if !replay(entry, (slot, expr), true, &mut ctx.frame, ctx.depth) {
            ctx.stack_stalled();
            return match mode {
                Mode::Value => Resolved::Value(Value::Null),
                Mode::Expr => Resolved::Ast(Ast::Null),
            };
        }
        if let Some((_, cuts)) = entry.depth_cut {
            ctx.cuts += cuts;
        }
        return match &entry.output {
            Output::Value(v) => Resolved::Value(v.clone()),
            Output::Ast(a) => Resolved::Ast(a.clone()),
        };
    }

    // Part of what the statement adds, so a cached one counts it again on
    // each reuse, as a walk afresh does.
    let start_size = ctx.size;
    let start_cuts = ctx.cuts;
    let start_work = ctx.schema_work_left();
    if !ctx.grow(REFERENCE_SIZE) {
        return cut_reference(ctx, mode);
    }
    ctx.visited.insert(slot);
    let previous = ctx.current_statement_id.replace(name.to_owned());
    let outer = std::mem::take(&mut ctx.frame);
    ctx.frame.side_size = REFERENCE_SIZE;
    let start_depth = ctx.depth;
    let output = match mode {
        Mode::Value => {
            let mut value = materialize_value(target, ctx);
            if tag_statement(&mut value, name) {
                ctx.size += name.len() + 18; // `,"statementId":"name"`
            }
            Output::Value(value)
        }
        Mode::Expr => Output::Ast(materialize_expr(target, ctx, &Scope::new())),
    };
    let frame = std::mem::replace(&mut ctx.frame, outer);
    ctx.current_statement_id = previous;
    ctx.visited.remove(&slot);
    let resolved = match &output {
        Output::Value(v) => Resolved::Value(v.clone()),
        Output::Ast(a) => Resolved::Ast(a.clone()),
    };
    finish(
        frame,
        output,
        slot,
        expr,
        (start_depth, start_size, ctx.cuts - start_cuts, start_work),
        ctx,
    );
    resolved
}

/// A reference the result has no room to follow: null, and counted as cut.
fn cut_reference(ctx: &mut Ctx, mode: Mode) -> Resolved {
    match mode {
        Mode::Expr => {
            ctx.cut(NULL_EXPR);
            Resolved::Ast(Ast::Null)
        }
        Mode::Value => {
            ctx.cut(NULL_VALUE);
            Resolved::Value(Value::Null)
        }
    }
}

/// Account for a cached statement as if it had been materialized here. Its
/// errors are reported once per pass where `memoize` allows it (see
/// [`ErrorPart`]).
#[inline(never)]
fn replay(
    entry: &Entry,
    key: (Slot, bool),
    memoize: bool,
    frame: &mut Frame,
    depth: usize,
) -> bool {
    crate::stack::grow_stack!(replay(entry, key, memoize, frame, depth), budget else false);
    let memoized = memoize && entry.unresolved.is_empty();
    // A depth cut can hide diagnostics that a shallower reach would report.
    // Replaying it must mark the statement as reported, just as fold does.
    // Complete empty entries need no marker: their cached empty diagnostics
    // cannot reveal new errors on a later reach that fits.
    if !entry.errors.is_empty() || (memoized && entry.depth_cut.is_some()) {
        frame.errors.push(ErrorPart::Reached {
            key,
            memoized,
            parts: entry.errors.clone(),
        });
    }
    if !entry.unresolved.is_empty() {
        frame
            .unresolved
            .push(UnresolvedPart::Reached(entry.unresolved.clone()));
    }
    frame.side_size += entry.side_size;
    frame.limited |= entry.depth_cut.is_some();
    frame.children.push(entry.reach.clone());
    frame.max_depth = frame.max_depth.max(depth + entry.r_max);
    true
}

/// A statement's own frame, folded into the one around it.
struct Folded {
    reach: Arc<Reach>,
    errors: Arc<Vec<ErrorPart>>,
    unresolved: Arc<Vec<UnresolvedPart>>,
    max_depth: usize,
    /// It met a cycle or a limit. Only a depth-only cut with an empty open
    /// path can be cached, under an exact starting-depth condition.
    cut: bool,
    depth_cut_only: bool,
    reached_nothing: bool,
    partial_read: bool,
}

/// Fold `frame`, a statement's own, into the frame around it (`ctx.frame`),
/// its errors kept apart under `key`, reported once per pass where `memoize`
/// allows it (see [`ErrorPart`]).
fn fold(frame: Frame, key: (Slot, bool), memoize: bool, ctx: &mut Ctx) -> Folded {
    let Frame {
        side_size,
        peak,
        errors,
        unresolved,
        mut reached,
        children,
        max_depth,
        cycle,
        limited,
        size_limited,
        partial_read,
        alias_marks: _,
        defaults_used: _,
    } = frame;
    ctx.frame.side_size += side_size;
    ctx.frame.peak = ctx.frame.peak.max(peak);
    let reached_nothing = reached.is_empty();
    reached.sort_unstable();
    reached.dedup();
    let reach = Arc::new(Reach {
        active: Default::default(),
        direct: reached,
        children,
    });
    let reach = ctx.cache.share_reach(key.0, reach);
    let errors = Arc::new(errors);
    // A statement whose only names are one reached statement's shares that
    // statement's list as it is: a chain of aliases adds no nesting, so
    // listing the names costs a step per name, not per name and level.
    let unresolved = match unresolved.as_slice() {
        [UnresolvedPart::Reached(only)] => only.clone(),
        _ => Arc::new(unresolved),
    };
    // Even an empty memoized record marks the statement as reported. A cut
    // may have hidden errors that a later, shallower reach would otherwise
    // report. Non-memoized empty records have no such effect.
    let memoized = memoize && !cycle && unresolved.is_empty();
    if !errors.is_empty() || memoized {
        ctx.frame.errors.push(ErrorPart::Reached {
            key,
            memoized,
            parts: errors.clone(),
        });
    }
    if !unresolved.is_empty() {
        ctx.frame
            .unresolved
            .push(UnresolvedPart::Reached(unresolved.clone()));
    }
    ctx.frame.children.push(reach.clone());
    ctx.frame.max_depth = ctx.frame.max_depth.max(max_depth);
    ctx.frame.cycle |= cycle;
    ctx.frame.limited |= limited;
    ctx.frame.size_limited |= size_limited;
    Folded {
        reach,
        errors,
        unresolved,
        max_depth,
        cut: cycle || limited || size_limited,
        depth_cut_only: limited && !cycle && !size_limited,
        reached_nothing,
        partial_read,
    }
}

/// Fold a finished statement's frame into the outer one. Cache whole results
/// and depth-only cuts from an empty open path; the latter retain their exact
/// starting depth and cuts, and never reuse under an open reference path.
#[inline(never)]
fn finish(
    frame: Frame,
    output: Output,
    slot: Slot,
    expr: bool,
    (start_depth, start_size, cuts, start_work): (usize, usize, usize, usize),
    ctx: &mut Ctx,
) {
    let side_size = frame.side_size;
    let peak = frame.peak.max(ctx.size) - start_size;
    let folded = fold(frame, (slot, expr), true, ctx);
    // Cut containers previously had fresh identities at each reach. Only
    // identity-free null outputs can reuse a depth cut without changing that.
    let null_output = matches!(&output, Output::Value(Value::Null) | Output::Ast(Ast::Null));
    let depth_cut = (folded.depth_cut_only && null_output && ctx.visited.is_empty())
        .then_some((start_depth, cuts));
    if folded.cut && depth_cut.is_none() {
        return;
    }
    let entry = Entry {
        output,
        reach: folded.reach,
        unresolved: folded.unresolved,
        errors: folded.errors,
        r_max: folded.max_depth.saturating_sub(start_depth),
        size: ctx.size - start_size,
        side_size,
        peak,
        schema_work: start_work - ctx.schema_work_left(),
        context: None,
        depth_cut,
    };
    ctx.cache.put(slot, ctx.partial, expr, entry);
}

/// A state default's value, `init` materialized as the statement in `slot`
/// declares it: as inline, its errors attributed to the statement being
/// reported on, but kept in the cache like a referenced statement, so a
/// stream's later results take the same value (the same shared tree) while
/// nothing under it changes.
///
/// State statements are never referenced by name (`$name` is a runtime read),
/// so their slots' value-mode entries are free for this.
pub(crate) fn materialize_state(slot: Slot, init: &Ast, ctx: &mut Ctx) -> Value {
    // State defaults start at depth zero under the same fixed depth limit;
    // only uncut entries are stored, so their depth always fits again.
    if let Some(entry) = ctx.cache.get(slot, ctx.partial, false)
        && entry.context == ctx.current_statement_id
        && ctx.would_fit(entry.peak)
        && let Output::Value(value) = &entry.output
        && ctx.replay_schema_work(entry.schema_work)
    {
        // Its errors stand where they were met, in order: not memoized, so
        // they're reported here every time, as inline ones are.
        ctx.frame.peak = ctx.frame.peak.max(ctx.size + entry.peak);
        ctx.size += entry.size;
        if !replay(entry, (slot, false), false, &mut ctx.frame, ctx.depth) {
            ctx.stack_stalled();
            return Value::Null;
        }
        return value.clone();
    }

    let outer = std::mem::take(&mut ctx.frame);
    let (start_depth, start_size) = (ctx.depth, ctx.size);
    let start_work = ctx.schema_work_left();
    let value = materialize_value(init, ctx);
    let frame = std::mem::replace(&mut ctx.frame, outer);
    let side_size = frame.side_size;
    let peak = frame.peak.max(ctx.size) - start_size;
    let folded = fold(frame, (slot, false), false, ctx);
    if folded.cut {
        return value;
    }
    // Nothing here depends on whether the text is still arriving: no
    // statement reached (whose own entry is kept per `partial`), no library
    // check. Elements always set partial_read when constructed. Keep it for
    // both, so a stream whose pending text is closed at one push and not the
    // next still takes the same value (see `evaluate::Reuse`).
    let either_way = folded.reached_nothing && !folded.partial_read;
    let schema_work = start_work - ctx.schema_work_left();
    let entry = |value: &Value| Entry {
        output: Output::Value(value.clone()),
        reach: folded.reach.clone(),
        unresolved: folded.unresolved.clone(),
        errors: folded.errors.clone(),
        r_max: folded.max_depth.saturating_sub(start_depth),
        size: ctx.size - start_size,
        side_size,
        peak,
        schema_work,
        context: ctx.current_statement_id.clone(),
        depth_cut: None,
    };
    if either_way {
        let other = entry(&value);
        ctx.cache.put(slot, !ctx.partial, false, other);
    }
    let this = entry(&value);
    ctx.cache.put(slot, ctx.partial, false, this);
    value
}

/// `result.statementId = name` on an element (or anything shaped like one).
/// Whether it was one.
pub(crate) fn tag_statement(value: &mut Value, name: &str) -> bool {
    if element_parts(value).is_none() {
        return false;
    }
    match value {
        Value::Element(e) => Arc::make_mut(e).statement_id = Some(name.to_owned()),
        Value::Obj(o) => Arc::make_mut(o).set("statementId", Value::Str(name.to_owned())),
        _ => {}
    }
    true
}

fn materialize_comp(
    name: &str,
    args: &[Ast],
    function: bool,
    mapped_props: &Option<Arc<JsObject<Ast>>>,
    component_id: &Option<ComponentId>,
    ctx: &mut Ctx,
) -> Value {
    if function && !is_runtime_call(name, ctx) {
        return report(ctx, name, Issue::UnknownFunction);
    }
    if is_reserved_call(name) {
        return report(ctx, name, Issue::InlineReserved);
    }
    if is_runtime_call(name, ctx) {
        let call = runtime_call(
            name,
            args,
            function,
            mapped_props,
            component_id,
            ctx,
            &Scope::new(),
        );
        return Value::Ast(Arc::new(call));
    }
    let library = ctx.library;
    let Some(def) = library.component(name) else {
        return unknown_component(ctx, name);
    };
    ctx.frame.partial_read = true;
    let mut props = JsObject::new();
    // Set when a required prop is invalid with no default to fall back on.
    let mut drop_component = false;
    // The props a limit cut: null or absent, but not as the program wrote.
    let mut cut = Vec::new();
    for (i, (param, arg)) in def.params.iter().zip(args).enumerate() {
        // Each prop's key, before its value.
        if ctx.full() || !ctx.grow(param.name.len() + 4) {
            cut.extend(def.params.iter().take(args.len()).skip(i));
            break;
        }
        let cuts = ctx.cuts;
        let value = materialize_value(arg, ctx);
        let cut_inside = ctx.cuts > cuts;
        if cut_inside && matches!(value, Value::Null) {
            cut.push(param);
        }
        let outer = std::mem::replace(&mut ctx.cut_inside, cut_inside);
        drop_component |= add_prop(&mut props, param, value, name, ctx);
        ctx.cut_inside = outer;
    }
    finish_component(
        name,
        &def.params,
        args.len(),
        props,
        (drop_component, &cut),
        component_id,
        ctx,
    )
}

/// A builtin, one of the library's functions or actions, or a reserved
/// call: these stay AST for the runtime.
fn is_runtime_call(name: &str, ctx: &Ctx) -> bool {
    ctx.library.call(name).is_some() || is_reserved_call(name)
}

/// Snapshot before materializing positional arguments. A rejected call can
/// give back its inline AST, while the diagnostics remain in the result.
struct CallStart {
    ast_size: usize,
    statements: usize,
    defaults_used: usize,
    cuts: usize,
}

/// A runtime call, kept as AST: `@Each` with its iterator in scope, anything
/// else with its args normalized and, for a function or step, by param name.
fn runtime_call(
    name: &str,
    args: &[Ast],
    function: bool,
    mapped_props: &Option<Arc<JsObject<Ast>>>,
    component_id: &Option<ComponentId>,
    ctx: &mut Ctx,
    scope: &Scope,
) -> Ast {
    if let Some(lazy) = materialize_lazy_builtin(name, args, function, mapped_props, ctx, scope) {
        return lazy;
    }
    let start = CallStart {
        ast_size: ctx.ast_size(),
        statements: ctx.frame.children.len(),
        defaults_used: ctx.frame.defaults_used,
        cuts: ctx.cuts,
    };
    let args = expr_list(args, ctx, scope);
    let outer = std::mem::replace(&mut ctx.cut_inside, ctx.cuts > start.cuts);
    let call = mapped_call(
        name,
        args,
        &start,
        function,
        mapped_props,
        component_id,
        ctx,
    );
    ctx.cut_inside = outer;
    call
}

/// `materializeCall`: a builtin's args by param name; a library function's
/// or action's checked like props first. An invalid function call is null,
/// and an invalid action an empty plan, `Action([])`. Lazy calls and reserved
/// ones keep their args as they are.
#[inline(never)]
fn mapped_call(
    name: &str,
    args: Arc<Vec<Ast>>,
    start: &CallStart,
    function: bool,
    mapped_props: &Option<Arc<JsObject<Ast>>>,
    component_id: &Option<ComponentId>,
    ctx: &mut Ctx,
) -> Ast {
    let library = ctx.library;
    let Some(def) = library.call(name).filter(|def| !def.lazy) else {
        return Ast::Comp {
            name: name.into(),
            args,
            function,
            mapped_props: mapped_props.clone(),
            component_id: component_id.clone(),
        };
    };
    let args_size = ctx.ast_size() - start.ast_size;
    let mapped = if def.builtin {
        Some(name_args(&args, &def.params))
    } else {
        map_call_args(name, &args, def, ctx)
    };
    let Some(by_name) = mapped else {
        // Validation errors stay in meta. The positional arguments and any
        // provisional defaults disappear with the invalid call.
        ctx.discard_call_args(start);
        return match def.kind {
            CallKind::Action => {
                // Written in the call's place: its name and its empty list.
                ctx.cut("Action".len() + json_size(&Ast::Arr(Arc::default()), true));
                Ast::Comp {
                    name: "Action".into(),
                    args: Arc::new(vec![Ast::Arr(Arc::new(Vec::new()))]),
                    function: false,
                    mapped_props: None,
                    component_id: None,
                }
            }
            CallKind::Function => Ast::Null,
        };
    };
    // `mappedProps` holds the args again: as much again in the result.
    let keys: usize = by_name.iter().map(|(k, _)| k.len() + 4).sum();
    let size = args_size + 16 + keys;
    if !ctx.fits(size) {
        ctx.discard_call_args(start);
        return Ast::Null;
    }
    ctx.size += size;
    Ast::Comp {
        name: name.into(),
        args,
        function,
        mapped_props: Some(Arc::new(by_name)),
        component_id: component_id.clone(),
    }
}

/// `nameArgs`: args by param name, in param order; extra args are left out.
fn name_args(args: &[Ast], params: &[Param]) -> JsObject<Ast> {
    let mut by_name = JsObject::new();
    for (param, arg) in params.iter().zip(args) {
        if crate::progress::stalled_so_far() {
            break;
        }
        by_name.set(param.name.clone(), arg.clone());
    }
    by_name
}

/// `mapCallArgs`: a library function's or action's args by param name, each
/// literal one checked against its param's schema as a prop is. Excess args
/// are reported and left out; a missing or null required arg without a
/// default, or an invalid one, makes the call invalid (`None`); an invalid
/// optional one is left out, or replaced by its default. An action with any
/// error at all is invalid: it never runs with a value the model didn't write.
#[inline(never)]
fn map_call_args(name: &str, args: &[Ast], def: &Call, ctx: &mut Ctx) -> Option<JsObject<Ast>> {
    ctx.frame.partial_read = true;
    let params = &def.params;
    if args.len() > params.len() {
        let issue = Issue::ExcessArgs {
            declared: params.len(),
            got: args.len(),
        };
        ctx.push_issue(name, "", issue);
    }
    let mut mapped = name_args(args, params);
    let errors_before = ctx.frame.errors.len();
    let mut invalid = false;
    for param in params {
        if ctx.stack_cut || ctx.schema_work_cut() {
            break;
        }
        let arg = mapped.get(&param.name);
        // `mapped[name]` reads an inherited method for `toString` and the
        // like, which isn't a literal: checked at runtime.
        if arg.is_none() && OBJECT_PROTOTYPE_KEYS.contains(&param.name.as_str()) {
            continue;
        }
        let literal = match arg {
            Some(arg) => match literal_value(arg) {
                Some(value) => Some(value),
                None => {
                    if crate::progress::stalled_so_far() {
                        ctx.stack_stalled();
                    }
                    continue; // not a literal: checked at runtime
                }
            },
            None => None,
        };
        let path = format!("/{}", param.name);
        let value = match literal {
            Some(value) if !matches!(value, Value::Null) => value,
            _ => {
                if !param.required || ctx.library.param_default(param, ctx.schema_work).is_some() {
                    continue;
                }
                // Not the program's mistake where a limit cut the args.
                if !ctx.cut_inside && !ctx.schema_work_cut() {
                    let signature = params_signature(ctx, name, params);
                    let issue = if arg.is_some() {
                        Issue::NullRequired { signature }
                    } else {
                        Issue::MissingRequired { signature }
                    };
                    ctx.push_issue(name, &path, issue);
                }
                invalid = true;
                continue;
            }
        };
        let mut next = value.clone();
        let rejected = validate_schema_value(&mut next, &param.schema, name, &path, ctx);
        if def.kind == CallKind::Action && ctx.frame.errors.len() > errors_before {
            // The whole step will become Action([]). Continue checking the
            // remaining params, but no mapped value or default will be used.
            continue;
        }
        if rejected {
            let default = ctx
                .library
                .param_default(param, ctx.schema_work)
                .and_then(|node| ctx.schema_data(&node));
            match (default.as_deref(), param.required) {
                (Some(default), _) => {
                    // Written as literal nodes, each no longer than this.
                    ctx.default_used(default, json_size(&Ast::Num(0.0), true));
                    next = Value::from_json(default);
                }
                (None, true) => {
                    invalid = true;
                    continue;
                }
                (None, false) => {
                    mapped.remove(&param.name);
                    continue;
                }
            }
        }
        if !js_strict_eq(&next, &value) {
            mapped.set(param.name.clone(), to_literal_ast(&next));
            if crate::progress::stalled_so_far() {
                ctx.stack_stalled();
            }
        }
    }
    if def.kind == CallKind::Action && ctx.frame.errors.len() > errors_before {
        invalid = true;
    }
    (!invalid).then_some(mapped)
}

/// JavaScript `===` for materialized values (`next !== lit.v` in mapCallArgs).
/// Containers compare by identity; NaN differs from itself and signed zeros
/// compare equal, as Rust's floating-point equality already does.
pub(crate) fn js_strict_eq(a: &Value, b: &Value) -> bool {
    match (a, b) {
        (Value::Arr(x), Value::Arr(y)) => Arc::ptr_eq(x, y),
        (Value::Obj(x), Value::Obj(y)) => Arc::ptr_eq(x, y),
        (Value::Element(x), Value::Element(y)) => Arc::ptr_eq(x, y),
        (Value::Ast(x), Value::Ast(y)) => Arc::ptr_eq(x, y),
        _ => a == b,
    }
}

/// `literalValue`: the value a literal node stands for; `None` for anything
/// that needs evaluating (a reference, a call, an operator).
fn literal_value(node: &Ast) -> Option<Value> {
    crate::stack::grow_stack!(literal_value(node), budget else None);
    Some(match node {
        Ast::Str(v) => Value::Str(v.clone()),
        Ast::Num(n) => Value::Num(*n),
        Ast::Bool(b) => Value::Bool(*b),
        Ast::Null => Value::Null,
        Ast::Arr(els) => Value::Arr(Arc::new(
            els.iter()
                .take_while(|_| !crate::progress::stalled_so_far())
                .map(literal_value)
                .collect::<Option<Vec<_>>>()?,
        )),
        Ast::Obj(entries) => {
            let mut obj = JsObject::new();
            for (key, value) in entries.iter() {
                if crate::progress::stalled_so_far() {
                    break;
                }
                set_object_literal(&mut obj, key, literal_value(value)?);
            }
            Value::Obj(Arc::new(obj))
        }
        _ => return None,
    })
}

/// `toLiteralAST`: a plain value as the literal node that writes it.
///
/// The value may be or hold a library default, which a library built in
/// Rust can nest past any limit the program is held to. So this is a
/// finished-tree walk (ADR 0002): it grows the stack without the ceiling, as
/// [`Value::from_json`] does making the default, and writes it whole, as
/// upstream does (#219).
fn to_literal_ast(value: &Value) -> Ast {
    crate::stack::grow_stack!(to_literal_ast(value));
    match value {
        Value::Str(v) => Ast::Str(v.clone()),
        Value::Num(n) => Ast::Num(*n),
        Value::Bool(b) => Ast::Bool(*b),
        Value::Arr(items) => Ast::Arr(Arc::new(items.iter().map(to_literal_ast).collect())),
        Value::Obj(obj) => Ast::Obj(Arc::new(
            obj.iter()
                .map(|(k, v)| (k.clone(), to_literal_ast(v)))
                .collect(),
        )),
        // Null; elements and AST don't come out of literals.
        _ => Ast::Null,
    }
}

/// A Query's or Mutation's args, materialized as expressions: references
/// inlined, calls named and checked as anywhere else. Errors are the
/// statement's.
pub(crate) fn materialize_call_args(args: &[Ast], ctx: &mut Ctx, statement_id: &str) -> Vec<Ast> {
    let outer = ctx.current_statement_id.replace(statement_id.to_owned());
    let materialized = args
        .iter()
        .take_while(|_| !crate::progress::stalled_so_far())
        .map(|arg| materialize_expr(arg, ctx, &Scope::new()))
        .collect();
    ctx.current_statement_id = outer;
    materialized
}

fn report(ctx: &mut Ctx, name: &str, issue: Issue) -> Value {
    ctx.push_issue(name, "", issue);
    Value::Null
}

#[inline(never)]
fn unknown_component(ctx: &mut Ctx, name: &str) -> Value {
    ctx.unknown_component(name);
    Value::Null
}

/// Validate one prop and store it. True if it's required, invalid, and has no
/// default, which drops the component.
#[inline(never)]
fn add_prop(
    props: &mut JsObject<Value>,
    param: &Param,
    mut value: Value,
    component: &str,
    ctx: &mut Ctx,
) -> bool {
    // The reference assigns the raw value before validating, then the
    // validated one: a null `__proto__` drops the prototype, so the second
    // assignment makes `__proto__` an own prop.
    if param.name == "__proto__" && matches!(value, Value::Null) {
        props.drop_prototype();
    }
    let path = format!("/{}", param.name);
    let invalid = validate_schema_value(&mut value, &param.schema, component, &path, ctx);
    props.set(param.name.clone(), value);
    if !invalid {
        return false;
    }
    let default = ctx
        .library
        .param_default(param, ctx.schema_work)
        .and_then(|node| ctx.schema_data(&node));
    resolve_invalid_value(props, &param.name, param.required, default.as_deref(), ctx)
}

/// Excess args, missing required props (defaults first), and the element.
#[inline(never)]
fn finish_component(
    name: &str,
    params: &[Param],
    arg_count: usize,
    mut props: JsObject<Value>,
    (drop_component, cut): (bool, &[&Param]),
    component_id: &Option<ComponentId>,
    ctx: &mut Ctx,
) -> Value {
    if arg_count > params.len() {
        let issue = Issue::ExcessArgs {
            declared: params.len(),
            got: arg_count,
        };
        ctx.push_issue(name, "", issue);
    }

    // Missing or null required props take their default; without one, the
    // component is dropped.
    let missing: Vec<&Param> = params
        .iter()
        .filter(|p| {
            p.required && (!props.has(&p.name) || matches!(props.get(&p.name), Some(Value::Null)))
        })
        .collect();
    let mut still_missing = Vec::new();
    for p in missing {
        if ctx.stack_cut || ctx.schema_work_cut() {
            break;
        }
        match ctx
            .library
            .param_default(p, ctx.schema_work)
            .and_then(|node| ctx.schema_data(&node))
        {
            Some(default) => {
                ctx.default_used(&default, 1);
                props.set(p.name.clone(), Value::from_json(&default));
            }
            None => still_missing.push(p),
        }
    }
    if !still_missing.is_empty() {
        let signature = params_signature(ctx, name, params);
        for p in still_missing {
            if ctx.stack_cut {
                break;
            }
            // One a limit cut isn't the program's mistake: the component is
            // dropped all the same, and the result says it was cut.
            if cut.iter().any(|c| c.name == p.name) {
                continue;
            }
            if ctx
                .schema_work
                .is_some_and(|work| !work.charge(signature.as_ref().map_or(0, String::len)))
            {
                ctx.schema_work_cut();
                break;
            }
            let signature = signature.clone();
            let issue = if props.has(&p.name) {
                Issue::NullRequired { signature }
            } else {
                Issue::MissingRequired { signature }
            };
            ctx.push_issue(name, &format!("/{}", p.name), issue);
        }
        return Value::Null;
    }
    if drop_component {
        return Value::Null;
    }

    // The rest of the element's own JSON, without asking: an element whose
    // children were cut to fit is still written around them. So each level of
    // nested elements open when the limit is reached can pass it by this
    // much, the depth limit times it at most.
    ctx.size += ELEMENT_SIZE - 34;
    let has_dynamic_props = props.values().any(contains_dynamic_value);
    if has_dynamic_props && crate::progress::stalled_so_far() {
        ctx.stack_stalled();
    }
    Value::Element(Arc::new(Element {
        type_name: name.to_owned(),
        props,
        partial: ctx.partial,
        has_dynamic_props,
        component_id: component_id.clone(),
        statement_id: None,
    }))
}

/// `@Each(items, var, template)`: the iterator variable (a ref or a string)
/// stays in scope while the other args are normalized; `var` itself is kept as
/// written. `None` if this isn't a lazy builtin with a usable variable.
fn materialize_lazy_builtin(
    name: &str,
    args: &[Ast],
    function: bool,
    mapped_props: &Option<Arc<JsObject<Ast>>>,
    ctx: &mut Ctx,
    scope: &Scope,
) -> Option<Ast> {
    if name != "Each"
        || args.len() < 3
        || !ctx
            .library
            .call(name)
            .is_some_and(|def| def.kind == CallKind::Function && def.lazy)
    {
        return None;
    }
    let var = match &args[1] {
        Ast::Ref(n) => n,
        Ast::Str(v) => v,
        _ => return None,
    };
    if var.is_empty() {
        return None;
    }
    let mut inner = scope.clone();
    inner.insert(var.clone());
    let mut list = Vec::new();
    for (i, a) in args.iter().enumerate() {
        if ctx.full() {
            break;
        }
        list.push(match a {
            // The iterator variable, kept as written.
            Ast::Ref(n) if i == 1 => kept_ref(a, n, ctx),
            _ if i == 1 => {
                if ctx.grow(json_size(a, true)) {
                    a.clone()
                } else {
                    ctx.cut(NULL_EXPR);
                    Ast::Null
                }
            }
            _ => materialize_expr(a, ctx, &inner),
        });
    }
    Some(Ast::call(
        name.to_owned(),
        Arc::new(list),
        function,
        mapped_props.clone(),
    ))
}

/// Normalize a node for runtime evaluation: resolve refs, map library
/// components' args to `mapped_props`. The structure stays AST. Past
/// the depth limit, `Null`.
pub(crate) fn materialize_expr(node: &Ast, ctx: &mut Ctx, scope: &Scope) -> Ast {
    crate::stack::grow_stack!(materialize_expr(node, ctx, scope), budget else { ctx.stack_stalled(); Ast::Null });
    if ctx.enter(json_size(node, true), NULL_EXPR).is_none() {
        return Ast::Null;
    }
    let ast = materialize_expr_at_depth(node, ctx, scope);
    ctx.depth -= 1;
    ast
}

fn materialize_expr_at_depth(node: &Ast, ctx: &mut Ctx, scope: &Scope) -> Ast {
    match node {
        Ast::Ref(name) if scope.contains(name) => kept_ref(node, name, ctx),
        Ast::Ref(name) => match resolve_ref(name, ctx, Mode::Expr) {
            Resolved::Ast(a) => a,
            Resolved::Value(_) => unreachable!("expr mode resolves to AST"),
        },
        Ast::Comp {
            name,
            args,
            function,
            mapped_props,
            component_id,
        } => expr_comp(
            name,
            args,
            *function,
            mapped_props,
            component_id,
            ctx,
            scope,
        ),
        Ast::Arr(els) => Ast::Arr(expr_list(els, ctx, scope)),
        Ast::Obj(entries) => expr_object(entries, ctx, scope),
        Ast::BinOp { op, left, right } => {
            let left = expr_boxed(left, ctx, scope);
            Ast::BinOp {
                op,
                left,
                right: expr_boxed(right, ctx, scope),
            }
        }
        Ast::UnaryOp { op, operand } => Ast::UnaryOp {
            op,
            operand: expr_boxed(operand, ctx, scope),
        },
        Ast::Ternary {
            cond,
            then,
            otherwise,
        } => expr_ternary(cond, then, otherwise, ctx, scope),
        Ast::Member { obj, field } => Ast::Member {
            obj: expr_boxed(obj, ctx, scope),
            field: field.clone(),
        },
        Ast::Index { obj, index } => {
            let obj = expr_boxed(obj, ctx, scope);
            Ast::Index {
                obj,
                index: expr_boxed(index, ctx, scope),
            }
        }
        Ast::Assign { target, value } => Ast::Assign {
            target: target.clone(),
            value: expr_boxed(value, ctx, scope),
        },
        // Literals, placeholders, state and runtime refs pass through.
        _ => node.clone(),
    }
}

fn expr_boxed(node: &Ast, ctx: &mut Ctx, scope: &Scope) -> Arc<Ast> {
    Arc::new(materialize_expr(node, ctx, scope))
}

fn expr_list(nodes: &[Ast], ctx: &mut Ctx, scope: &Scope) -> Arc<Vec<Ast>> {
    let mut list = Vec::new();
    for node in nodes {
        if ctx.full() {
            break;
        }
        list.push(materialize_expr(node, ctx, scope));
    }
    Arc::new(list)
}

fn expr_object(entries: &[(String, Ast)], ctx: &mut Ctx, scope: &Scope) -> Ast {
    let mut list = Vec::new();
    for (k, v) in entries {
        if ctx.full() || !ctx.grow(json_string_len(k) + 8) {
            break;
        }
        list.push((k.clone(), materialize_expr(v, ctx, scope)));
    }
    Ast::Obj(Arc::new(list))
}

fn expr_ternary(cond: &Ast, then: &Ast, otherwise: &Ast, ctx: &mut Ctx, scope: &Scope) -> Ast {
    let cond = expr_boxed(cond, ctx, scope);
    let then = expr_boxed(then, ctx, scope);
    Ast::Ternary {
        cond,
        then,
        otherwise: expr_boxed(otherwise, ctx, scope),
    }
}

fn expr_comp(
    name: &str,
    args: &[Ast],
    function: bool,
    mapped_props: &Option<Arc<JsObject<Ast>>>,
    component_id: &Option<ComponentId>,
    ctx: &mut Ctx,
    scope: &Scope,
) -> Ast {
    if function && !is_runtime_call(name, ctx) {
        ctx.push_issue(name, "", Issue::UnknownFunction);
        return Ast::Null;
    }
    if is_runtime_call(name, ctx) {
        return runtime_call(name, args, function, mapped_props, component_id, ctx, scope);
    }
    let start = ctx.ast_size();
    let args = expr_list(args, ctx, scope);
    let args_size = ctx.ast_size() - start;
    library_comp(name, args, args_size, mapped_props, component_id, ctx)
}

/// A component call in a runtime expression: a library component gets
/// `mapped_props` (args by param name); an unknown one is reported.
#[inline(never)]
fn library_comp(
    name: &str,
    args: Arc<Vec<Ast>>,
    args_size: usize,
    mapped_props: &Option<Arc<JsObject<Ast>>>,
    component_id: &Option<ComponentId>,
    ctx: &mut Ctx,
) -> Ast {
    let library = ctx.library;
    ctx.frame.partial_read = true;
    if let Some(def) = library.component(name) {
        // `mappedProps` holds the args again: as much again in the result.
        let keys: usize = def
            .params
            .iter()
            .take(args.len())
            .map(|p| p.name.len() + 4)
            .sum();
        let mapped = args_size + 16 + keys;
        if !ctx.fits(mapped) {
            ctx.frame.side_size += args_size;
            return Ast::Null;
        }
        ctx.size += mapped;
        let by_name = name_args(&args, &def.params);
        return Ast::Comp {
            name: name.into(),
            args,
            function: false,
            mapped_props: Some(Arc::new(by_name)),
            component_id: component_id.clone(),
        };
    }
    ctx.unknown_component(name);
    Ast::Comp {
        name: name.into(),
        args,
        function: false,
        mapped_props: mapped_props.clone(),
        component_id: component_id.clone(),
    }
}

/// `Object.values(props).some(containsDynamicValue)` for an object shaped like
/// an element whose props aren't a plain object: an array's items, or the
/// fields of an element or an AST node as they are in JSON, which is what the
/// reference walks. Only objects written to look like elements get here.
fn values_contain_dynamic(props: &Value) -> bool {
    if let Value::Arr(items) = props {
        return items.iter().any(contains_dynamic_value);
    }
    let fields = json_shaped(props, false);
    matches!(&fields, Value::Obj(fields) if fields.values().any(contains_dynamic_value))
}

/// The reference's nullish fallback followed by `.some`'s ToBoolean.
fn element_dynamic_flag(value: &Value) -> Option<bool> {
    let Value::Obj(obj) = value else { return None };
    match obj.get("hasDynamicProps")? {
        Value::Null => None,
        Value::Bool(v) => Some(*v),
        Value::Num(v) => Some(*v != 0.0 && !v.is_nan()),
        Value::Str(v) => Some(!v.is_empty()),
        _ => Some(true),
    }
}

/// Whether a prop value holds anything that needs runtime evaluation.
///
/// An element answers from its own flag: it was set from this same check over
/// its props when the element was made, and nothing changes those props
/// afterwards. That keeps a parent from walking the whole tree below it, which
/// the streaming parser shares between results.
///
/// A prop may be or hold a library default, which a library built in Rust
/// can nest past any limit the program is held to. So this is a
/// finished-tree walk (ADR 0002): it grows the stack without the ceiling, as
/// [`Value::from_json`] does making the default (#219).
fn contains_dynamic_value(value: &Value) -> bool {
    crate::stack::grow_stack!(contains_dynamic_value(value));
    if is_ast_node(value) {
        return true;
    }
    match value {
        Value::Arr(items) => items.iter().any(contains_dynamic_value),
        Value::Element(e) => e.has_dynamic_props,
        _ => match element_parts(value) {
            Some((_, Some(props))) => element_dynamic_flag(value)
                .unwrap_or_else(|| props.values().any(contains_dynamic_value)),
            Some((_, None)) => {
                element_dynamic_flag(value).unwrap_or_else(|| {
                    matches!(value, Value::Obj(o) if o.get("props").is_some_and(values_contain_dynamic))
                })
            }
            // A `{steps: [...]}` literal is evaluated too, so data can't pose as
            // custom action steps.
            None => match value {
                Value::Obj(o) => {
                    matches!(o.get("steps"), Some(Value::Arr(_)))
                        || o.values().any(contains_dynamic_value)
                }
                _ => false,
            },
        },
    }
}

#[cfg(test)]
mod stack_cut_tests {
    use super::*;

    #[test]
    fn replay_cut_leaves_the_frame_untouched() {
        let entry = Entry {
            output: Output::Value(Value::Num(1.0)),
            reach: Arc::new(Reach {
                active: Default::default(),
                direct: vec![0],
                children: vec![],
            }),
            errors: Arc::new(vec![]),
            unresolved: Arc::new(vec![UnresolvedPart::Own("missing".into())]),
            r_max: 2,
            size: 1,
            peak: 1,
            side_size: 0,
            schema_work: 0,
            context: None,
            depth_cut: None,
        };
        let mut frame = Frame::default();
        let (_, stalled) = crate::progress::testing::as_release(|| {
            crate::progress::watch(|| {
                crate::stack::testing::cutting("replay(", || {
                    assert!(!replay(&entry, (0, false), false, &mut frame, 3));
                })
            })
        });
        assert!(stalled);
        assert!(frame.errors.is_empty() && frame.unresolved.is_empty());
        assert!(frame.reached.is_empty() && frame.children.is_empty());
        assert_eq!(frame.max_depth, 0);
        assert!(!frame.cycle && !frame.limited && !frame.size_limited && !frame.partial_read);
    }
}

#[cfg(test)]
#[path = "../tests/scaling_cases/mod.rs"]
mod cost_shapes;

#[cfg(test)]
pub(crate) mod cost_tests {
    use std::cell::Cell;
    thread_local! { static VISITS: Cell<usize> = const { Cell::new(0) }; }
    pub(crate) fn visit() {
        VISITS.set(VISITS.get() + 1);
    }

    use super::cost_shapes as shapes;

    #[test]
    fn alias_metadata_walks_scale_with_statements_and_references() {
        let lib = crate::Library::from_json_schema(&serde_json::json!({"$defs":{
            "Stack":{"properties":{"children":{}}}
        }}));
        for repeated in [false, true] {
            let mut counts = Vec::new();
            for n in if repeated { [50, 200] } else { [2_000, 8_000] } {
                let text = shapes::aliases(n, repeated);
                VISITS.set(0);
                let result = crate::parse_with_limits(
                    &text,
                    &lib,
                    None,
                    crate::Limits::default()
                        .with_depth(if repeated { 256 } else { 20_000 })
                        .with_result_size(1024 * 1024 * 1024),
                );
                let visits = VISITS.get();
                assert!(!result.depth_limited && !result.size_limited);
                assert_eq!(
                    result.meta.unresolved.len(),
                    if repeated { 100 * n } else { n }
                );
                println!("alias traversal n={n} repeated={repeated}: {visits}");
                counts.push(visits);
            }
            assert!(
                counts[1] <= 5 * counts[0],
                "repeated={repeated}: {counts:?}"
            );
        }
    }
    #[test]
    fn repeated_depth_cut_aliases_walk_metadata_once_per_reach() {
        let lib = crate::Library::from_json_schema(&serde_json::json!({"$defs":{
            "Stack":{"properties":{"children":{}}}
        }}));
        for n in [50, 200] {
            let text = shapes::aliases(n, true);
            VISITS.set(0);
            let result = crate::parse_with_limits(
                &text,
                &lib,
                None,
                crate::Limits::default()
                    .with_depth(32)
                    .with_result_size(1024 * 1024 * 1024),
            );
            let visits = VISITS.get();
            assert!(result.depth_limited && !result.size_limited);
            assert!(result.meta.unresolved.is_empty());
            assert!(visits < 3 * 100 * n + 200, "n={n}: {visits}");
            println!("depth-cut alias traversal n={n}: {visits}");
        }
    }
    #[test]
    fn raised_depth_cuts_over_distinct_aliases_scale_with_the_program() {
        let lib = crate::Library::from_json_schema(&serde_json::json!({"$defs":{
            "Stack":{"properties":{"children":{}}}
        }}));
        let mut counts = Vec::new();
        for n in [600, 2400] {
            let text = shapes::aliases(n, false);
            VISITS.set(0);
            let result = crate::parse_with_limits(
                &text,
                &lib,
                None,
                crate::Limits::default()
                    .with_depth(n / 2)
                    .with_result_size(1024 * 1024 * 1024),
            );
            let count = VISITS.get();
            assert!(result.depth_limited && !result.size_limited);
            assert!(result.meta.orphaned.is_empty());
            assert_eq!(result.meta.unresolved.len(), n / 2 - 4);
            println!("raised cut aliases n={n}: {count} visits");
            counts.push(count);
        }
        assert!(counts[1] < 5 * counts[0], "{counts:?}");
    }
}
