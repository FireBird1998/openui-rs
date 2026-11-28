//! #270: replacing a program applies a declaration whose default is
//! `undefined`, as upstream's `store.initialize` receives the key with
//! `undefined`. A pristine value is cleared; user-set and persisted values,
//! and the pristine flag itself, are kept (upstream `store.ts` initialize).
use openui_lang::{JsObject, Library, StreamParser};
use openui_runtime::PreparedReferenceValues;
use openui_session::*;
use std::sync::Arc;
#[global_allocator]
static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(test_alloc::LIMITS);

const STEP1: &str = "root = Text($pick)\n$items = [\"a\", \"b\"]\n$pick = $items";
const STEP2: &str = "root = Text($pick)\n$items = [\"a\", \"b\"]\n$pick = $items[5]";
const STEP3: &str = "root = Text($pick)\n$items = [\"a\", \"b\"]\n$pick = $items[0]";
const CLEARED: &str = r#"{"$items":["a","b"]}"#;

fn library() -> Arc<ComponentLibrary> {
    let schema = serde_json::json!({"$defs":{"Text":{"properties":{"value":{}}}}});
    Arc::new(ComponentLibrary {
        inner: Arc::new(Library::from_json_schema(&schema)),
        schema: Arc::new(schema),
        defined: None,
    })
}
fn wrap(inner: openui_lang::ParseResult) -> Arc<ParsedProgram> {
    let inner = Arc::new(inner);
    Arc::new(ParsedProgram {
        json_bytes: inner.to_json().len() as u64,
        inner,
    })
}
fn settled(library: &ComponentLibrary, source: &str) -> Arc<ParsedProgram> {
    wrap(openui_lang::parse(source, &library.inner, None))
}
/// The text as a stream that hasn't ended: pushed, not finished.
fn streamed(library: &ComponentLibrary, source: &str) -> Arc<ParsedProgram> {
    let mut parser = StreamParser::new(library.inner.clone(), None);
    wrap(parser.push(source))
}
fn session(library: &Arc<ComponentLibrary>) -> SessionCore {
    SessionCore::new(library.clone(), None, RuntimeLimits::default()).unwrap()
}

#[derive(Clone, Copy, Debug)]
enum Entry {
    /// `replace_program_with_response`, the response-driven draw.
    WithResponse,
    /// Parse, then `replace_program` (the JavaScript `parseProgram` plus
    /// `replaceProgram`).
    ParseThenReplace,
}
fn replace(
    session: &mut SessionCore,
    refs: &PreparedReferenceValues<'_>,
    entry: Entry,
    program: Arc<ParsedProgram>,
    streaming: bool,
    persisted: Option<&str>,
) -> ReplacementOutput {
    let persisted = persisted.map(str::to_owned);
    match entry {
        Entry::WithResponse => session
            .replace_program_with_response(
                refs,
                program,
                persisted,
                None,
                false,
                ResponseState::from(streaming),
            )
            .unwrap(),
        Entry::ParseThenReplace => session
            .replace_program(refs, program, persisted, None, false)
            .unwrap(),
    }
}
fn first(library: &ComponentLibrary, streaming: bool) -> Arc<ParsedProgram> {
    if streaming {
        streamed(library, STEP1)
    } else {
        settled(library, STEP1)
    }
}

/// What a fresh session shown only the second program draws.
fn fresh(library: &Arc<ComponentLibrary>, entry: Entry) -> ReplacementOutput {
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    replace(
        &mut session(library),
        &refs,
        entry,
        settled(library, STEP2),
        false,
        None,
    )
}

#[test]
fn replacing_clears_a_pristine_value_whose_declaration_became_undefined() {
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    for entry in [Entry::WithResponse, Entry::ParseThenReplace] {
        let fresh = fresh(&library, entry);
        assert_eq!(fresh.snapshot, CLEARED, "{entry:?}: fresh session");
        assert!(!fresh.evaluation.json.contains("\"a\""), "{entry:?}");
        for streaming in [true, false] {
            let context = format!("{entry:?}, first program streaming: {streaming}");
            let mut session = session(&library);
            let before = replace(
                &mut session,
                &refs,
                entry,
                first(&library, streaming),
                streaming,
                None,
            );
            assert_eq!(
                before.snapshot, r#"{"$items":["a","b"],"$pick":["a","b"]}"#,
                "{context}"
            );
            let after = replace(
                &mut session,
                &refs,
                entry,
                settled(&library, STEP2),
                false,
                None,
            );
            assert_eq!(after.snapshot, CLEARED, "{context}");
            assert_eq!(after.evaluation.json, fresh.evaluation.json, "{context}");
            assert_eq!(session.snapshot(&refs).unwrap(), CLEARED, "{context}");
            assert_eq!(session.get(&refs, "$pick".into()).unwrap(), None);
            assert!(after.initialization.changed, "{context}");
            // Upstream keeps the key pristine: a later default replaces it.
            assert!(
                session.is_pristine(&refs, "$pick".into()).unwrap(),
                "{context}"
            );
            let later = replace(
                &mut session,
                &refs,
                entry,
                settled(&library, STEP3),
                false,
                None,
            );
            assert_eq!(
                later.snapshot, r#"{"$items":["a","b"],"$pick":"a"}"#,
                "{context}"
            );
        }
    }
}

#[test]
fn a_streaming_replacement_clears_it_too() {
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    for entry in [Entry::WithResponse, Entry::ParseThenReplace] {
        let mut session = session(&library);
        replace(
            &mut session,
            &refs,
            entry,
            settled(&library, STEP1),
            false,
            None,
        );
        // Still streaming: the last statement is complete text, not yet ended.
        let after = replace(
            &mut session,
            &refs,
            entry,
            streamed(&library, &format!("{STEP2}\n")),
            true,
            None,
        );
        assert_eq!(after.snapshot, CLEARED, "{entry:?}");
    }
}

#[test]
fn the_driver_draw_clears_it() {
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    let mut session = session(&library);
    session
        .draw_response_at(&refs, Some(streamed(&library, STEP1)), true.into(), None)
        .unwrap();
    assert!(session.snapshot(&refs).unwrap().contains("$pick"));
    session
        .draw_response_at(
            &refs,
            Some(settled(&library, STEP2)),
            ResponseState::default(),
            None,
        )
        .unwrap();
    assert_eq!(session.snapshot(&refs).unwrap(), CLEARED);
}

#[test]
fn replacing_keeps_a_user_set_value() {
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    for entry in [Entry::WithResponse, Entry::ParseThenReplace] {
        let mut session = session(&library);
        replace(
            &mut session,
            &refs,
            entry,
            settled(&library, STEP1),
            false,
            None,
        );
        session
            .set(&refs, "$pick".into(), Some("7".into()))
            .unwrap();
        let after = replace(
            &mut session,
            &refs,
            entry,
            settled(&library, STEP2),
            false,
            None,
        );
        assert_eq!(
            after.snapshot, r#"{"$items":["a","b"],"$pick":7}"#,
            "{entry:?}"
        );
        assert!(!session.is_pristine(&refs, "$pick".into()).unwrap());
    }
}

#[test]
fn replacing_keeps_a_persisted_value() {
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    for entry in [Entry::WithResponse, Entry::ParseThenReplace] {
        // Persisted with this replacement: persisted entries apply first, and
        // the undefined default doesn't replace a value that isn't pristine.
        let mut session = session(&library);
        replace(
            &mut session,
            &refs,
            entry,
            settled(&library, STEP1),
            false,
            None,
        );
        let now = replace(
            &mut session,
            &refs,
            entry,
            settled(&library, STEP2),
            false,
            Some(r#"{"$pick":7}"#),
        );
        assert_eq!(
            now.snapshot, r#"{"$items":["a","b"],"$pick":7}"#,
            "{entry:?}"
        );
        // Persisted with an earlier program: still not pristine, so kept.
        let mut session = self::session(&library);
        replace(
            &mut session,
            &refs,
            entry,
            settled(&library, STEP1),
            false,
            Some(r#"{"$pick":8}"#),
        );
        let later = replace(
            &mut session,
            &refs,
            entry,
            settled(&library, STEP2),
            false,
            None,
        );
        // Persisted entries apply before declarations, as upstream's do.
        assert_eq!(
            later.snapshot, r#"{"$pick":8,"$items":["a","b"]}"#,
            "{entry:?}"
        );
        assert!(!session.is_pristine(&refs, "$pick".into()).unwrap());
    }
}

#[test]
fn replacing_keeps_a_value_whose_declaration_is_removed() {
    // Upstream never deletes keys: a declaration that is gone (rather than
    // undefined) passes no key, and the value stays.
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    let mut session = session(&library);
    replace(
        &mut session,
        &refs,
        Entry::WithResponse,
        settled(&library, STEP1),
        false,
        None,
    );
    let after = replace(
        &mut session,
        &refs,
        Entry::WithResponse,
        settled(&library, "root = Text(\"x\")\n$items = [\"a\", \"b\"]"),
        false,
        None,
    );
    assert_eq!(after.snapshot, r#"{"$items":["a","b"],"$pick":["a","b"]}"#);
}

#[test]
fn replacing_keeps_form_fields() {
    // Renderer form fields live under their form's key, never a declaration.
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    let mut session = session(&library);
    replace(
        &mut session,
        &refs,
        Entry::WithResponse,
        settled(&library, STEP1),
        false,
        None,
    );
    session
        .set_field(
            &refs,
            Some("f".into()),
            None,
            "name".into(),
            Some("\"n\"".into()),
            false,
        )
        .unwrap();
    let field = session
        .get_field(&refs, Some("f".into()), "name".into())
        .unwrap();
    assert!(field.is_some());
    replace(
        &mut session,
        &refs,
        Entry::WithResponse,
        settled(&library, STEP2),
        false,
        None,
    );
    assert_eq!(
        session
            .get_field(&refs, Some("f".into()), "name".into())
            .unwrap(),
        field
    );
    assert!(!session.snapshot(&refs).unwrap().contains("$pick"));
}

#[test]
fn a_new_undefined_declaration_keeps_its_place_in_program_order() {
    // Upstream's store inserts `$a` (undefined) before `$b`; once `$a` is
    // defined it is written in that first place.
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    let mut session = session(&library);
    let first = replace(
        &mut session,
        &refs,
        Entry::WithResponse,
        settled(&library, "root = Text($a)\n$l = [1]\n$a = $l[9]\n$b = 2"),
        false,
        None,
    );
    assert_eq!(first.snapshot, r#"{"$l":[1],"$b":2}"#);
    let second = replace(
        &mut session,
        &refs,
        Entry::WithResponse,
        settled(&library, "root = Text($a)\n$l = [1]\n$a = 1\n$b = 2"),
        false,
        None,
    );
    assert_eq!(second.snapshot, r#"{"$l":[1],"$a":1,"$b":2}"#);
}

#[test]
fn initialize_applies_undefined_declarations_too() {
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    let mut session = session(&library);
    replace(
        &mut session,
        &refs,
        Entry::WithResponse,
        settled(&library, STEP1),
        false,
        None,
    );
    session
        .set_program(&refs, settled(&library, STEP2))
        .unwrap();
    let initialized = session.initialize(&refs, None).unwrap();
    assert!(initialized.changed);
    assert_eq!(session.snapshot(&refs).unwrap(), CLEARED);
}

#[test]
fn a_refused_replacement_leaves_the_value_in_place() {
    // ADR 0012: nothing of a refused replacement is committed, the clearing
    // included.
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    let mut session = session(&library);
    let before = replace(
        &mut session,
        &refs,
        Entry::WithResponse,
        settled(&library, STEP1),
        false,
        None,
    );
    let version = session.version(&refs).unwrap();
    for persisted in ["[]", "{"] {
        assert!(
            session
                .replace_program(
                    &refs,
                    settled(&library, STEP2),
                    Some(persisted.into()),
                    None,
                    false,
                )
                .is_err()
        );
        assert_eq!(session.snapshot(&refs).unwrap(), before.snapshot);
        assert_eq!(session.version(&refs).unwrap(), version);
        assert!(session.is_pristine(&refs, "$pick".into()).unwrap());
    }
    // Refused after initialization and evaluation ran: native view admission.
    let shape = settled(
        &library,
        "$items = [\"a\", \"b\"]\n$pick = $items[5]\n\
         $shape={type:\"element\",typeName:\"Text\",props:{},partial:false,hasDynamicProps:false,extra:1}\n\
         root=true ? $shape : Text()",
    );
    assert!(
        session
            .replace_program(&refs, shape, None, None, true)
            .is_err()
    );
    assert_eq!(session.snapshot(&refs).unwrap(), before.snapshot);
    assert_eq!(session.version(&refs).unwrap(), version);
}

#[test]
fn a_derived_default_reads_an_undefined_declaration_as_null() {
    // `$pick` is derived from `$items`, and the replacement makes `$items`
    // undefined. A state default reads the defaults declared above it, never
    // the store, and reads an undefined one as null (upstream's
    // `declared[name] ?? null`); indexing null is null. So `$pick` becomes
    // null, a defined value, while `$items` is cleared and keeps its key and
    // its place. Upstream's store, given these declarations, gives the same
    // snapshots.
    const DERIVED: &str =
        "root = Text($pick)\n$base = [\"a\", \"b\"]\n$items = $base\n$pick = $items[0]";
    const SOURCE_UNDEFINED: &str =
        "root = Text($pick)\n$base = [\"a\", \"b\"]\n$items = $base[5]\n$pick = $items[0]";
    const BEFORE: &str = r#"{"$base":["a","b"],"$items":["a","b"],"$pick":"a"}"#;
    let library = library();
    let values = JsObject::new();
    let refs = PreparedReferenceValues::new(&values);
    for entry in [Entry::WithResponse, Entry::ParseThenReplace] {
        let mut session = session(&library);
        let before = replace(
            &mut session,
            &refs,
            entry,
            settled(&library, DERIVED),
            false,
            None,
        );
        assert_eq!(before.snapshot, BEFORE, "{entry:?}");
        let after = replace(
            &mut session,
            &refs,
            entry,
            settled(&library, SOURCE_UNDEFINED),
            false,
            None,
        );
        assert_eq!(
            after.snapshot, r#"{"$base":["a","b"],"$pick":null}"#,
            "{entry:?}"
        );
        assert!(after.initialization.changed, "{entry:?}");
        assert_eq!(session.get(&refs, "$items".into()).unwrap(), None);
        assert_eq!(
            session.get(&refs, "$pick".into()).unwrap().as_deref(),
            Some("null"),
            "{entry:?}"
        );
        for name in ["$base", "$items", "$pick"] {
            assert!(
                session.is_pristine(&refs, name.into()).unwrap(),
                "{entry:?}: {name}"
            );
        }
        // Back again: both defaults apply, `$items` in its first place.
        let again = replace(
            &mut session,
            &refs,
            entry,
            settled(&library, DERIVED),
            false,
            None,
        );
        assert_eq!(again.snapshot, BEFORE, "{entry:?}");

        // An edited `$items` projected onto the replacement is not pristine,
        // so the undefined default keeps it. `$pick` still comes from the
        // declarations, not from the projected value: null, not "x".
        let mut session = self::session(&library);
        replace(
            &mut session,
            &refs,
            entry,
            settled(&library, DERIVED),
            false,
            None,
        );
        let projected = Some(r#"{"$items":["x"]}"#.to_owned());
        let program = settled(&library, SOURCE_UNDEFINED);
        let after = match entry {
            Entry::WithResponse => session.replace_program_with_response(
                &refs,
                program,
                None,
                projected,
                false,
                ResponseState::default(),
            ),
            Entry::ParseThenReplace => {
                session.replace_program(&refs, program, None, projected, false)
            }
        }
        .unwrap();
        assert_eq!(
            after.snapshot, r#"{"$base":["a","b"],"$items":["x"],"$pick":null}"#,
            "{entry:?}"
        );
        assert!(!session.is_pristine(&refs, "$items".into()).unwrap());
        assert!(session.is_pristine(&refs, "$pick".into()).unwrap());
    }
}
