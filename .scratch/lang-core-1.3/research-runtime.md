# Research: lang-core 1.1.0 → 1.3.0, the runtime side

Range: `47b9cae0` (our pin, 1.1.0) → `4999a65e` (upstream main, 1.3.0). Source: `target/upstream.git` (read-only) and `gh pr view` (read-only). "U:" cites upstream as `sha:path:line`; "O:" cites our repository as `path:line`. Anything marked *inferred* was reasoned from the code but not run.

## Summary

1. The "lot of state" is one new object, `createRendererRuntime` (PR #1800, `560f24dd`). It **moves react-lang 1.2's hooks into lang-core**: the store's lifecycle with `initialState` and `onStateUpdate`, the query manager's lifetime, the streaming parser, the Cloud bundle gate, action plans, form fields, error collection and the tool-provider adapter. The PR text says so: "It holds what react-lang's `Renderer` and hooks do outside React" (`gh pr view 1800`).
2. It is a port, not a redesign. Every new file says "Ported from react-lang 1.2.0 …" (U:4999a65e:packages/lang-core/src/runtime/renderer/actions.ts:1-3, state.ts:1-3, errors.ts:1-3, response.ts:1, tools.ts:1). `triggerAction` is line for line react-lang 1.1's (U:47b9cae0:packages/react-lang/src/hooks/useOpenUIState.ts:318-430).
3. The pre-existing runtime files changed in only three places: `getCall` on the query manager and a kept `componentId` in the evaluator (both #1544), and a new `reactive()` helper (#1800). `store.ts`, `evaluate-tree.ts`, `evaluate-prop.ts`, `state-field.ts`, `toolProvider.ts` and `mcp.ts` are byte-identical across the range.
4. The one behaviour fix is #1846 (`fd88769b`): restoring a new `initialState` on a mounted renderer no longer fires `onStateUpdate`. **react-lang 1.3 still has the old behaviour** (U:4999a65e:packages/react-lang/src/hooks/useOpenUIState.ts:170-182).
5. Who uses it: svelte-lang (#1801), vue-lang (#1802) and angular-lang (#1803) now call the shared runtime. react-lang is unchanged and keeps its own hooks: two TypeScript copies now live upstream. swift-lang (#1798) and kotlin-lang (#1799) are separate native ports.
6. Our split: upstream's one object maps onto `openui-runtime` (Store, QueryManager, tree, actions, forms), `openui-session` (the per-message `Session`: program, response gate, registrations, continuations) and the wasm JavaScript driver (tool-provider adapter, `onChange`/`onAction`/`onError`). Ours does more in some places: work limits, a query manager with no I/O, a manager that owns its call per key, and action identity scoped to a session (ADRs 0001, 0004, 0013, 0014).
7. **What we lack:** an `onStateUpdate` signal (we have only `version()`, `changed` and `saveRequested`); `initialState` as an input to `setResponse`; an aggregated `onError` list (the pieces exist, but `enrich_errors` is not exported to wasm and `setResponse` returns no parse meta errors); the parse result from `setResponse`; `getCall` and dataSources; `componentId`; a field validator.
8. Nothing in our query manager, store or action runner is behind on behaviour. All of 1.3's runtime behaviour except #1846 already existed in react-lang 1.1, which we conformed to.
9. Tests: 46 unit tests in `runtime.test.ts`, 18 in `response.test.ts` (react-lang's bundle tests, moved, minus `metadata`), 12 `interactions.json` spec fixtures (unchanged since the pin) run through a new headless driver, and about 15 new `validation.test.ts` cases. The 12 interaction fixtures are the obvious thing to replay against our session; no harness does that today.
10. Possible upstream bugs (noted, not filed): react-lang misses the #1846 fix; `setFieldValue(…, save=true)` fires `onStateUpdate` twice (*inferred*); `initialState` is re-applied whenever the declarations change, which overwrites user edits (*inferred*).

| # | Item | Upstream PR | Our status | Size |
|---|---|---|---|---|
| 1 | `createRendererRuntime` as one per-message object | #1800 | SAME duties, split across `Session` + JS driver | — |
| 2 | `onStateUpdate` callback (store listener, after the first commit, not on initialization) | #1800 (from react-lang) | ABSENT as a signal; `version()`/`saveRequested` only | M |
| 3 | `initialState` getter, re-applied when its content or the declarations change; `$`/form split | #1800 | DIFFERENT: `initialize(persisted)` is a separate call; `setResponse` takes none | S–M |
| 4 | #1846: a new `initialState` fires no `onStateUpdate` | #1846 | N/A (no callback); document that a host's save rule must skip `initialize` | S (doc) |
| 5 | Error collection → `onError` (order, dedupe, `[]` while streaming, `console.error`) | #1800 (+#1613 text) | ABSENT in wasm; pieces exist | M |
| 6 | `onParseResult` / `getParseResult` | #1800 | ABSENT for `setResponse`; present for `parseProgram`/`StreamSession` | S |
| 7 | `triggerAction` (plans, legacy, default) | #1800 (port) | SAME (`run`/`runLegacy`/`resume`; continuations instead of `await`, ADR 0013/0014) | — |
| 8 | Field access: `getFieldValue`/`setFieldValue`/`applyDefault` | #1800 (port) | SAME (`getField`/`setField`/`initializeField`) | — |
| 9 | Tool provider adapter (function map or MCP, read live, null means a new manager) | #1800 (port) | SAME (`setToolProvider`); refuses lossy results (ADR 0014) | — |
| 10 | Cloud bundle gate and script revision | #1800 (port) | SAME (`setResponse`, `ResponseState`) | — |
| 11 | `retry` | #1800 | SAME (`retryFailedQueries`) | — |
| 12 | `setRenderError`, `reportOnServer`, `mount`/`commit`/`unmount`, `subscribe` | #1800 | N/A (framework/renderer glue); `subscribe` ≈ driver `onChange` | — |
| 13 | `createFieldValidator` | #1800 (from react-lang `useFormValidation`) | ABSENT (only the `pattern` rule, no binding) | M |
| 14 | `rendersSame` | #1800 (from react-lang Renderer) | ABSENT (host diffs JSON) | S |
| 15 | `reactive()` | #1800 | SAME role: `markBinding`, binding props from the prompt spec or definition | — |
| 16 | `QueryManager.getCall` | #1544 | ABSENT | S |
| 17 | Evaluator keeps `componentId` | #1544 | ABSENT (parser side owns `componentId`) | S |
| 18 | `dataSources` + live query values (react-lang `useDataSources`) | #1544 | ABSENT (parser agent's area; runtime half needs #16) | M |

---

## A. The runtime at `4999a65e`: inventory

### A.1 The entry

`@openuidev/lang-core/runtime` is `src/runtime/runtime.ts` (U:4999a65e:packages/lang-core/src/runtime/runtime.ts:1-21). It is built as a separate tsdown entry (U:4999a65e:packages/lang-core/tsdown.config.ts:9) and exported through `exports["./runtime"]` and `typesVersions` (U:4999a65e:packages/lang-core/package.json:15-17, 47-56). Store, query manager, evaluator, `evaluateRoot`, `resolveStateField`, MCP helpers and `ToolNotFoundError` are **not** re-exported here. They stay on the main entry through `runtime/index.ts`, which did not change in the range. Ports reach them through `RendererView.store`, `.queryManager` and `.evaluationContext`.

| Export | Kind | Defined at | Before 1.3 |
|---|---|---|---|
| `createRendererRuntime` | function | renderer/runtime.ts:94 | react-lang only (`useOpenUIState` + `Renderer.tsx`) |
| `RendererOptions`, `RendererCallbacks`, `RendererView`, `RendererTree`, `RendererRuntime` | types | renderer/types.ts:13-87 | new (react-lang had props/context shapes) |
| `ActionConfig`, `TriggerAction` | types | renderer/actions.ts:16-31 | react-lang only |
| `RenderFailure` | type | renderer/errors.ts:29-32 | new |
| `DefaultValueRequest` | type | renderer/state.ts:78-86 | react-lang only (`useSetDefaultValue`) |
| `ToolProviderInput` | type | renderer/tools.ts:12-13 | react-lang only (`Renderer.tsx` prop type) |
| `reactive` | function | reactive.ts:27 | new (`markReactive` existed) |
| `createFieldValidator`, `FieldErrors`, `FieldErrorsCell`, `FieldValidator` | function, types | runtime/field-validator.ts:5-82 | react-lang only (`useFormValidation.ts`) |
| `rendersSame` | function | runtime/renders-same.ts:9 | react-lang only (U:4999a65e:packages/react-lang/src/Renderer.tsx:174, still there) |

Internal (not exported) modules: `memo.ts` (React `useMemo`/effect-key semantics, `slot`/`step`, memo.ts:12-34), `functions.ts` (`libraryFunctions`, functions.ts:6-17), `response.ts` (`parseResponseBundle`, response.ts:68-120), `tools.ts` (`createToolProvider`, tools.ts:20-40), `state.ts` (`createFieldAccess`, `createApplyDefault`, `createStoreLifecycle`), `errors.ts` (`createErrorReporter`), `actions.ts` (`createTriggerAction`). Test-only: `__tests__/headless.ts`, the "reference driver" for ports (headless.ts:1-105).

### A.2 What one runtime owns, and for how long

Everything below lives in the closure of one `createRendererRuntime` call (U:4999a65e:packages/lang-core/src/runtime/renderer/runtime.ts:94-485). Its life is one message for one library. A new library needs a new runtime (types.ts:14; headless.ts:54-68; vue `useRendererRuntime.ts:10`).

| State | Where | Lifetime | Notes |
|---|---|---|---|
| JSON schema, streaming parser, library functions | runtime.ts:100-102 | whole runtime | parser `set(program, !isStreaming)` per render (runtime.ts:45) |
| `Store` | runtime.ts:103 | whole runtime | never re-created, even when the provider changes |
| Field access (`getFieldValue`, `setFieldValue`, `getFormPayload`) | state.ts:36-75 | whole runtime | `setFieldValue(…, save=true)` calls `onStateUpdate` directly (state.ts:60-62) |
| Tool-provider adapter | tools.ts:20-40, runtime.ts:107 | whole runtime | reads `options.toolProvider()` on every call; a new provider object keeps the cache |
| Query manager | runtime.ts:211-212 | per "provider is null or not" | `memo.queryManager([provider])`: switching to or from null builds a new manager (runtime.test.ts:578, 718) |
| Evaluation context (`getState` unwraps fields, `resolveRef` mutation then query) | runtime.ts:213-222 | per query manager | |
| Store lifecycle (`initKey`, `initializing`, `lastInitSnapshot`) | state.ts:126-165 | whole runtime | initialization is keyed on `JSON(decls)::JSON(initialState)` (state.ts:134) |
| Settled Cloud scripts `{revision, names}` | runtime.ts:113, 200-206 | whole runtime | updated only when not blocked |
| Error reporter (`lastErrorKey`, render errors per boundary, `failedWhileStreaming`, `afterStream`) | errors.ts:69-161 | whole runtime; render errors are cleared on unmount | |
| Memo slots and commit steps | runtime.ts:121-134, 282-288 | whole runtime; `syncQueries`/`syncMutations` reset on unmount | |
| `attached` query manager and its subscription | runtime.ts:279-302 | mount → unmount | `activate()` on attach, `dispose()` on release |
| Store subscription (`notify`) and `onStateUpdate` listener | runtime.ts:424, 315 | mount → unmount | the listener attaches after the **first commit** (runtime.ts:311-316) |

Lifecycle (runtime.ts:191-484; the contract in types.ts:62-87):
- `render(response, isStreaming)`: pure and memoized. It parses the bundle, works out the gates (`blocked = isStreaming || !bundle.complete || !!bundle.error`, runtime.ts:197; `bundleBlocked = isBundle && blocked`, :199), evaluates the root and returns `{view, tree}`.
- `mount()`: subscribes to the store, notifies if a write slipped in between render and mount (:427-434), then commits.
- `commit()` (:319-373), keyed steps in order:
  1. reconcile the query manager;
  2. `initState`;
  3. `syncQueries` (`evaluateStatements`, unless blocked);
  4. `syncMutations` (`registerMutations`);
  5. error report;
  6. `onParseResult`.
- `unmount()` releases the query manager, the listeners and the render errors (:439-456).
- `retry()` invalidates the failed queries, unless the bundle is blocked (:469-473).
- `setRenderError(owner, failure)` re-reports in a microtask (:407-419, 475-478).
- `reportOnServer()` is for server rendering only (:479-483).

### A.3 Changes to files that existed at the pin

| File | Change | Commit |
|---|---|---|
| runtime/queryManager.ts | optional `getCall?(id)` in the interface (:66), implemented (:480-483), exported (:658) | `cebe02b1` #1544 |
| runtime/evaluator.ts | an element evaluated at runtime keeps `componentId` (:162) | `cebe02b1` #1544 |
| reactive.ts | new `reactive(schema)` that marks and retypes (:27) | `560f24dd` #1800 |
| runtime/store.ts, evaluate-tree.ts, evaluate-prop.ts, state-field.ts, toolProvider.ts, mcp.ts, index.ts | unchanged | — |
| utils/validation.ts | unchanged; only a new test file | `560f24dd` |
| telemetry/* | `ci-info` inlined (not runtime behaviour) | `026b3d6e` #1856 |

## B. Where each item lives in our code

Ownership in one sentence: upstream puts store, manager, parser, gates, errors and callbacks in **one** closure. We put the data machines in `openui-runtime` (`Store`, `QueryManager`, tree, actions and forms; no callbacks, no I/O; O:crates/openui-runtime/src/tree/form.rs:1-14 "This crate invokes no callbacks"). We put the per-message session in `openui-session` (`Session`: program, store, manager, response gate, registrations, continuations, limits; O:crates/openui-session/src/lib.rs). We put the callbacks and the I/O in the wasm JavaScript driver (O:crates/openui-wasm/js/tool-provider.js).

| Upstream | Ours | Status |
|---|---|---|
| `createRendererRuntime` (one closure) | `RuntimeSession` (O:crates/openui-wasm/src/runtime.rs:246-581) over `Session` (O:crates/openui-session/src/lib.rs) + driver (`setResponse`, `setToolProvider`, O:crates/openui-wasm/js/tool-provider.js:842, 885) | SAME duties, different shape. We have no render/commit split: `setResponse` parses, registers queries and draws in one call (O:crates/openui-session/src/lib.rs:1242-1255). Deliberate: one owner per session, ADR 0014. |
| Store (unchanged) | `openui_runtime::Store` (O:crates/openui-runtime/src/store.rs:479 `initialize`, :262 `version`) | SAME semantics; adds byte caps (ADR 0005) and per-session action identity instead of a process-wide WeakSet (ADR 0004). |
| Query manager + `getCall` | `openui_runtime::QueryManager` (O:crates/openui-runtime/src/query.rs:585 `apply`) | SAME, except `getCall` is ABSENT. Deliberately different: no I/O, a call belongs to its key (ADR 0013). `getCall` maps naturally onto a query's current key (tool, args), which the manager already holds; it is simply not exposed. |
| Evaluation context `getState` unwraps `{value}` fields | `form::unwrap_field` (O:crates/openui-runtime/src/tree.rs:635-637, form.rs:16-32) | SAME |
| `componentId` on runtime-evaluated elements | none (no `componentId` anywhere in `crates/`) | ABSENT. Example: a component written inside a statement and reached through a runtime expression, such as a ternary root. Upstream's element carries `componentId` (`"lead.2"` style, per CHANGELOG 1.2.0); ours carries none. The exact id is the parser agent's call (*inferred*). |
| `onStateUpdate` | none. Hosts get `InitializationOutput.changed`, `FieldWriteOutput{changed, saveRequested}` (O:crates/openui-runtime/src/tree/form.rs:4-14) and `version()` (O:crates/openui-wasm/src/runtime.rs:485) | ABSENT as a callback. Example: clicking `Button("Add", @Set($count, $count + 1))`. Upstream calls `onStateUpdate({$count:1})` once (runtime.test.ts:200-211). Ours returns an `ActionOutput` with no events; the host has to compare `version()` before and after. |
| `initialState` (live getter) | `initialize(persisted)` (O:crates/openui-session/src/lib.rs:1191-1220), `replaceProgram(…, persisted, …)` | DIFFERENT. (1) `setResponse` takes no persisted state and initializes a changed parse with none (O:crates/openui-session/src/lib.rs:1249-1252), so the host must call `initialize` itself. (2) Upstream re-applies `initialState` whenever the declarations change (state.ts:134 key; runtime.ts:322-324); we re-apply only when the host calls. (3) Upstream writes non-`$` keys with `store.set` before `store.initialize(decls, $keys)` (state.ts:141-151); we pass the whole object as persisted. On a fresh store the snapshot's key order differs (*inferred*): `initialState {"$count":3,"form":{…}}` with `$count` declared gives `{"form":…,"$count":3}` upstream and `{"$count":3,"form":…}` ours. That order shows in `snapshot()` and in an action event's `formState` when there is no form name. The behaviour is the same as react-lang 1.1, so this is old, not new in 1.3. |
| Error reporter → `onError` | Pieces only: `evaluation.json.errors` (runtime errors), `parserErrorJson` (bundle error as `parser/parse-failed`, O:crates/openui-session/src/response.rs:195-206), `querySnapshotJson.__openui_errors`, `enrich_errors` (Rust only, O:crates/openui-lang/src/lib.rs:449). The driver's `onError` is for query and binding errors only. | ABSENT. Not built: the synthetic `parse-failed` "Response could not be parsed as valid openui-lang" (errors.ts:101-108), the enriched parse meta errors for `setResponse` users, ordering, dedupe by JSON, `[]` while streaming (errors.ts:83-91), and the `console.error` text with the reliability link (errors.ts:44-53, #1613). |
| `onParseResult` / `getParseResult` | `parseProgram`/`StreamSession.program()` give a `ParsedProgram` JSON; `setResponse`'s `ResponseDraw` has `evaluation, name, context, attributes, error` only (O:crates/openui-wasm/js/tool-provider.d.ts) | ABSENT on the `setResponse` path |
| `triggerAction` | `run(actionHandle, message, form)`, `runLegacy(json, message, form)`, `resume(continuation, ok)` (O:crates/openui-session/src/lib.rs:1541, 1563, 1587); runner in O:crates/openui-runtime/src/tree/runner.rs | SAME results (react-lang 1.1 conformance). Deliberately different mechanics: a mutation suspends into a continuation instead of `await fireMutation` (ADR 0013/0014); work limits (ADR 0001). |
| `getFieldValue`, `setFieldValue`, `getFormPayload` | `getField`/`setField` (O:crates/openui-wasm/src/runtime.rs:497, 501), `get_field_value`/`set_field_value`/`form_payload` (O:crates/openui-runtime/src/tree/form.rs:38, 64, 202) | SAME |
| `applyDefault` (gate = `blocked`, caller's `existingValue`) | `initializeField(form, type, name, json, streaming)` (O:crates/openui-wasm/src/runtime.rs:520; O:crates/openui-runtime/src/tree/form.rs:87-130) | SAME rule. Differences: the host must pass `blocked` (not the raw streaming flag) as `streaming`, and we read the existing value from the store instead of taking it from the caller. They differ only when a component reports an `existingValue` the store does not hold (*inferred*). |
| Tool-provider adapter | driver lookup (O:crates/openui-wasm/js/tool-provider.js:458-473), MCP extraction (O:crates/openui-runtime/src/mcp.rs), detach drops the manager (O:crates/openui-session/src/queries.rs:335-345) | SAME: `current[name]` includes prototype methods, as upstream does (runtime.test.ts:321-348); null and back gives a fresh manager. Deliberately different: lossy results are refused (ADR 0014). |
| `libraryFunctions` | `registerFunction` (O:crates/openui-wasm/src/runtime.rs:272) | SAME role (synchronous host callbacks, ADR 0009) |
| `parseResponseBundle` | O:crates/openui-lang/src/response_bundle.rs; gate O:crates/openui-session/src/response.rs | SAME. Upstream's runtime copy drops `metadata.name`; we still return `name` (a superset). |
| Script revision → `extraDeps` | `ResponseState.scripts/scriptRevision`, `setQueryExtraValues` (O:crates/openui-wasm/src/runtime.rs:340) | SAME |
| `view.isStreaming` (= blocked), `tree.isQueryLoading`, `tree.queryErrors` | `evaluation.blocked`, `isQueryLoading`, `querySnapshotJson` (O:crates/openui-wasm/src/runtime.rs:96-100) | SAME |
| `retry` | `retryFailedQueries` (O:crates/openui-wasm/src/runtime.rs:395) | SAME, including "no-op while the bundle is blocked" |
| `createFieldValidator` | `openui_lang::form_rules`: the `pattern` rule only, behind a feature, "No binding calls it yet" (CONFORMANCE.md:672-685) | ABSENT (validators other than `pattern`, and the per-form registry, are missing) |
| `rendersSame` | none | ABSENT. We hand out JSON, and a host that wants element reuse diffs it itself. |
| `reactive` | `markBinding`/`undecidedBindings`, binding props from the prompt spec or definition (O:docs/runtime-binding.md:5-11) | SAME role |
| `setRenderError`, `reportOnServer`, `mount`/`commit`/`unmount`, `subscribe` | `subscribe` ≈ driver `onChange`; `unmount` ≈ `dispose`/`free` | N/A: framework glue for a renderer we don't ship |

## C. Behaviour changes inside pre-existing runtime files

| Commit / PR | File | Change | Minimal example | Ours |
|---|---|---|---|---|
| `cebe02b1` #1544 | queryManager.ts:66, 480-483 | `getCall(id)` returns `{toolName, args}` of the last evaluation, or null for an unknown id | `q = Query("sales", {region: $r})`, with `$r="EU"` → `getCall("q")` = `{toolName:"sales", args:{region:"EU"}}` | ABSENT. The data is held; it needs a session getter or a field in the query snapshot. S. |
| `cebe02b1` #1544 | evaluator.ts:162 | an `ElementNode` evaluated from an AST keeps `componentId` | a component built inside a ternary keeps its parse-time `componentId` | ABSENT, tied to the parser's `componentId` (other agent). S. |
| `560f24dd` #1800 | reactive.ts:27 | `reactive(schema)` = `markReactive` plus a `StateField<T>` return type | TypeScript typing only | N/A for Rust; `markBinding` is the equivalent mark |
| `fd88769b` #1846 | renderer/state.ts:138 (new file in the range, so listed here as the only behaviour fix) | the `initializing` flag now covers the form-entry writes | mounted with `{ $count: 3, form: {f:{value:1}} }`, updated to `{ $count: 7, form:{f:{value:2}} }`. Before the fix: one `onStateUpdate` with `{ $count: 3, form:{…2} }`. After: none (runtime.test.ts:636-646). | N/A (no callback). Our `initialize` is one call returning `changed: true`; a host that saves on any `version()` change would save here, which upstream no longer does. Document it. |

No change in the range touches `store.ts`, query scheduling, `evaluateStatements`, mutations or action plans. Everything else 1.3 does at runtime was already react-lang 1.1 behaviour, which `reference/` and our conformance cover (`reference/runtime.ts`, `reference/session-*.ts`, CONFORMANCE.md).

## D. The contract renderers rely on

Upstream order (headless.ts:70-82; vue `useRendererRuntime.ts:58-97`; angular `renderer-runtime.ts:51-99`, all at U:4999a65e):
1. `createRendererRuntime({library, initialState: getter, toolProvider: getter, callbacks: getter})`;
2. `subscribe(rerender)`;
3. `render(response, isStreaming)`;
4. `mount()` the first time, `commit()` after every later render;
5. `render` again;
6. `unmount()`.

| Upstream call | Our wasm/Rust call | Gap |
|---|---|---|
| `createRendererRuntime({library})` | `new RuntimeSession(library, promptSpec?)` / `withLimits` | none |
| `options.initialState()` (live) | `initialize(persisted)` before or after `setResponse`; `replaceProgram(program, persisted, …)` | **no `initialState` on `setResponse`**; re-application is up to the host |
| `options.toolProvider()` (live) | `setToolProvider(provider, options)` | none; null detaches (= new manager) |
| `options.callbacks().onAction` | `run(...)` returns `ActionOutput.events`; resumed plans go to the driver's `onAction(output)` | shape differs (pull, then push for resumes) |
| `callbacks().onStateUpdate` | — | **missing**; compare `version()`, honour `saveRequested` |
| `callbacks().onError` | driver `onError` (query and binding errors only) + `parserErrorJson` + `evaluation.json.errors` + `querySnapshotJson` | **no aggregated list**; no enriched parse meta errors from `setResponse` |
| `callbacks().onParseResult` | — (`setResponse`); `ParsedProgram` from `parseProgram`/`StreamSession` | **missing on `setResponse`** |
| `render(response, isStreaming)` → `{view, tree}` | `setResponse(text, streaming)` → `ResponseDraw.evaluation` (`json`, `blocked`, `isQueryLoading`, `querySnapshotJson`) | none (we also return `name`, `context`, `attributes`) |
| `mount()` / `commit()` | implicit in `setResponse`/`evaluate()` | none needed |
| `subscribe(listener)` | driver `onChange` → host calls `evaluate()` | none |
| `unmount()` | `dispose()` / `free()` | no remount; a remount is a new session |
| `retry()` | `retryFailedQueries()` | none |
| `getParseResult()` | — | see `onParseResult` |
| `setRenderError(owner, failure)` | — | renderer-only; N/A |
| `reportOnServer()` | — | N/A |
| `view.triggerAction(label, form, plan)` | `actionAt(evaluation, path)` + `run(handle, label, form)`; `runLegacy(json, label, form)` | none (handles instead of objects, ADR 0004) |
| `view.getFieldValue` / `setFieldValue` | `getField` / `setField` | none |
| `view.applyDefault(req)` | `initializeField(form, type, name, json, blocked)` | the host passes `blocked` |
| `view.store` / `.evaluationContext` + `resolveStateField` | `get`/`set`/`isPristine`/`writeBinding(marker, json)` | none (markers instead of live objects) |
| `view.queryManager.getCall` (dataSources) | — | **missing** |
| `createFieldValidator(cell)` | — | **missing** (a host does it in JavaScript today) |
| `rendersSame(a, b)` | — | missing (host-side helper) |

## E. Upstream runtime tests and fixtures in the range

| File (U:4999a65e) | Tests | Asserts | Replayable against our session? |
|---|---|---|---|
| packages/lang-core/src/runtime/renderer/__tests__/conformance.interactions.test.ts | 12 cases + 1 | Runs each `spec/fixtures/1.0/*/*/interactions.json` through the headless driver. It walks the tree like react-lang's test renderers: Form sets a form name, Input registers a typing handler, Button registers a click. It compares `expected.events` on the keys listed, `expected.state` per store key, and `expected.toolCalls` with consecutive repeats dropped (:131-195). | **Yes, best candidate.** The 12 fixtures existed at the pin (unchanged in the range) and react-lang ran them; we import only their `input.oui` as parse cases (O:reference/import-corpus.ts:148-196), not their interactions. List: actions/001, 002, 003, 004, 006, 007, 008, 009, 010; state/002, 003, 004. Format: `{interactions:[{tool,result}\|{click:id}\|{type:[id,text]}], expected:{events?, state?, toolCalls?}}`. A harness needs: the spec-1.0 library (we already have its schema as `spec-1.0`), a walk over `evaluation.json` building `actionAt` paths for Buttons and `setField`/`writeBinding` for Inputs (a bound `$var` takes the plain value, a form field takes `componentType` "input"), `setToolProvider` with a recording map, a settle loop, then compare `ActionOutput.events`, `get(key)` and the recorded calls. It fits a `bun --no-install` test next to `crates/openui-wasm/js/*.test.ts`. S–M. |
| …/renderer/__tests__/runtime.test.ts | 46 | lifecycle, memo identity, keyed commit, live callbacks, render-error timing, provider identity, `applyDefault`, `initialState` and `onStateUpdate` (#1846), Cloud script refetch, blocked-bundle gating, `retry` | Partly. Replayable as session scenarios: `applyDefault` (:260-287), the Cloud script revision refetch (:859), clicks and retry ignored while blocked (:890), provider null and back (:578, :718), `initialState` echoed back (:737). The rest (`mount`/`commit`, render errors, Vue `nextTick`) is renderer timing with no equivalent here. |
| …/renderer/__tests__/response.test.ts | 18 | `parseResponseBundle` | Already covered: it is react-lang's `responseBundle.test.ts` (present at the pin) minus `metadata`, and we have `reference/responseBundle.ts` plus `crates/openui-wasm/js/response-bundles.test.ts`. |
| packages/lang-core/src/utils/__tests__/validation.test.ts | ~15 | `builtInValidators`, `parseRules`, `validate`, `parseStructuredRules` | Only if we port the validators (item 13). The `pattern` rule has its own corpus. |
| …/renderer/__tests__/headless.ts | — | the reference port driver | A model for our harness's settle loop |
| angular-lang `*.spec.ts` (~20 files, #1803), vue/svelte tests (#1801, #1802) | many | framework glue | No |

## F. Open questions for the maintainer

1. **Should the session report state changes (`onStateUpdate`)?**
   - (a) Leave it to the host: document "save when `version()` changed after `run`/`resume`/`setField`/`writeBinding`, never after `initialize`/`replaceProgram`".
   - (b) Add a `stateChanged` flag to `ActionOutput`, `FieldWriteOutput` and query effects, with initialization never setting it.
   - (c) Add a driver callback `onStateUpdate(snapshot)` with upstream's rules.

   **Recommend (b)**: it is pull-style like the rest, and the #1846 rule becomes testable.
2. **`initialState` on `setResponse`?**
   - (a) Keep `initialize` separate and document the order (initialize before the first `setResponse`).
   - (b) Add an optional `persisted` argument to `setResponse`, re-applied when its content or the declarations change, as upstream does.

   **Recommend (a) now, plus a decision on whether we want upstream's re-application** (see bug 3 below). It overwrites user edits.
3. **An aggregated error list.**
   - (a) Expose `enrich_errors` and the parse meta errors on `ResponseDraw`, and let hosts assemble.
   - (b) Build upstream's whole `onError` list, with ordering, dedupe and `[]` while streaming, in the session.

   **Recommend (a)**: data, not policy, and the same choice we made for queries.
4. **`getCall` / dataSources.**
   - (a) Add `queryCall(id)` to the session.
   - (b) Put `{toolName, args}` per query in the query snapshot JSON.
   - (c) Skip until the parser's `componentId`/`dataSources` lands.

   **Recommend (c) then (a)**: (b) changes snapshot bytes that match upstream today.
5. **Replay the 12 interaction fixtures?**
   - (a) Yes, as a wasm `bun` test.
   - (b) Not until the runtime is in scope again.

   **Recommend (a)**: cheap, and the first conformance of our session against spec fixtures.
6. **Field validator / `rendersSame`:** out of scope (renderer helpers) unless a host asks. **Recommend: out of scope.**

### Possible upstream bugs (not filed)

1. react-lang 1.3 still fires `onStateUpdate` with a mixed snapshot when a mounted Renderer gets a new `initialState`: `initializingRef.current = true` comes after the form writes (U:4999a65e:packages/react-lang/src/hooks/useOpenUIState.ts:170-182). #1846 fixed only the runtime, so react-lang and the Vue/Svelte/Angular renderers now differ on it.
2. `setFieldValue(…, save=true)` triggers `onStateUpdate` twice: once from the store listener (state.ts:157-162, or react-lang's equivalent) and once explicitly (state.ts:60-62), with the same snapshot. *Inferred*; untested upstream. The `false` case is pinned at one call (runtime.test.ts:283-285).
3. `initialState` is re-applied whenever `stateDeclarations` changes, because the key includes both (state.ts:134). A `$count` the user moved from 3 to 5 snaps back to 3 when an edit adds a declaration, unless the app echoes state back into `initialState`. *Inferred*; this was react-lang 1.1 behaviour too.
4. The runtime's `retry()` reads the manager's current errors (runtime.ts:472); react-lang's reads the errors memoized at render (U:47b9cae0:packages/react-lang/src/hooks/useOpenUIState.ts `retryQueries`). The outcome is the same unless errors change between render and click. Cosmetic.

### Renderer adoption (who carries a copy)

| Renderer | Runtime | Evidence |
|---|---|---|
| react-lang 1.3 | own hooks (`useOpenUIState`, `useOpenUIErrors`, `useFormValidation`, `rendersSame` in `Renderer.tsx`) | PR #1800: "react-lang is unchanged … keeps its own hooks"; U:4999a65e:packages/react-lang/src/Renderer.tsx:174 |
| vue-lang 1.3 | shared `createRendererRuntime` | `b96b22f3` #1802; U:4999a65e:packages/vue-lang/src/useRendererRuntime.ts:58-97 |
| svelte-lang 1.3 | shared | `3413fae9` #1801; README:21 |
| angular-lang 1.3 | shared | `85304b63` #1803; U:4999a65e:packages/angular-lang/src/lib/renderer-runtime.ts:51-99 |
| swift-lang 1.3.0 | own Swift port ("`OpenUILang` (the parser and headless runtime, a port of `@openuidev/lang-core` 1.3)") | `b4ad01d3` #1798; README |
| kotlin-lang 1.3.0 | own Kotlin port (*inferred* from the Swift README: "The API matches the Android SDK's") | `5a6401d9` #1799 |
