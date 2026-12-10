# Research: moving the reference pin to lang-core 1.3.0, and the golden diff

Range: our pin `47b9cae0` (lang-core 1.1.0, vendored 2026-11-06) → upstream main `4999a65e` (lang-core 1.3.0). Upstream read only from `target/upstream.git`. All runs were in a scratch export of HEAD `597287a0` (`git archive HEAD`), with Bun 1.4.0 and `--no-install`; nothing was downloaded. `$S` below is that scratch folder.

## Summary

1. **The move needs no downloads.** lang-core 1.3.0 dropped its only dependency (`ci-info`, now inlined as `src/telemetry/ci.ts`); it still needs only `zod` (`^3.25 || ^4`; ours is 4.6.7). No licence file changed; Node/TypeScript/pnpm requirements are unchanged.
2. **Two reference files break, both one-line causes.** `reference/library-definition.ts:74` imports `schemaIdTags`, which 1.3 split into a private `promptNames` and an exported `jsonSchemaNames`; and `reference/react-ui-stubs.ts` doesn't stub `export … from` lines, which 1.3's react-ui uses to re-export its theme from the new `@openuidev/react-components`. Every other of the 130 lang-core imports in `reference/` resolves at `4999a65e`.
3. With those two fixed (a 54-line patch), **every reference script runs**, and the baseline is sound: regenerating at the old pin reproduces all 7,695 goldens byte for byte.
4. **On today's corpus, 4,090 of 7,695 golden files change.** 4,087 of them come from one cause: `componentId` on every element (857 of 985 parse cases, 1,059 of 1,199 runtime cases, and 20 aggregate files). A run with `componentId` switched off leaves exactly 3 changed files, all explained.
5. **The rest is small:** 13 of 950 `jsonToOpenUI` entries (9 parentheses, 3 quoted object keys, 1 error text, all #1544); 5 of 99 library definitions and the same 5 of 88 cloud configs (named types in `$defs`, #1691). Tokens, statements, preprocessing, the 66 prompts, merges, enriched errors, messages and response bundles don't change.
6. **Re-importing the corpus at `4999a65e`** adds 55 cases and removes 7 (docs and examples moved upstream; 4 new reference-test cases from `library-spec-type.test.ts`), changes the input of 16 example cases, and changes react-ui's `Series` (values may be `null`, #1772): 3 react-ui prompts and `hand/252`, `hand/255`.
7. **New upstream tests:** 6 new test files in lang-core. Our importer already captures `library-spec-type.test.ts`; `utils/__tests__/validation.test.ts` (15 tests) and `runtime/renderer/__tests__/` (67 tests, plus the 12 unchanged `interactions.json` fixtures) need a new importer, and 11 renderer tests need `vi.waitFor`, which Bun's test runner lacks.
8. **Tooling bugs found:** `scripts/update-reference.sh` rewrites `reference/UPSTREAM` with only its first 5 lines, dropping the renderer and library sections. `reference/import-corpus.ts` names schemas by prefix, so the new `test-library-spec-type*` schemas renumber `test-library.json` to `test-library-5.json`.
9. **Leftovers to delete with the move:** `reference/intelligent-ui-function-cases.ts`, `reference/intelligent-ui-functions/`, `reference/intelligent-ui-markdown/` and three `reference/UPSTREAM` lines. Nothing reads them since `3c196a13`.
10. **Proposed order:** tooling fixes, then vendor with everything pending, then `componentId`, serializer, library `$defs`, react-ui, new-test importers, finish line. 8 slices in total, and slices 3–6 can run in parallel.

## 1. Inventory: what reads upstream code

### 1a. `reference/*.ts` → vendored lang-core (`reference/lang-core/src`)

Command: a regex over `reference/*.ts` for `import {…} from './lang-core/src/…'` and `const {…} = await import('./lang-core/src/…')` (130 import statements), then each symbol checked at `4999a65e` by loading the module in Bun (`$S/chk/check.ts`, output in `$S/chk`).

| Module (under `lang-core/src/`) | Symbols our scripts use | At `4999a65e` |
|---|---|---|
| `library` | createLibrary, defineAction, defineComponent, defineFunction | resolve |
| `message` (also `@openuidev/lang-core` via `reference/tsconfig.json`, for `responseBundle.ts`) | BuildMessageInput, buildMessage, parseMessage | resolve |
| `parser` (index) | createStreamingParser | resolve |
| `parser/builtins` | ACTION_DEFS, ACTION_STEPS, BUILTIN_CALLS, action, steps | resolve |
| `parser/enrich-errors` | enrichErrors | resolve |
| `parser/expressions` | parseExpression | resolve |
| `parser/lexer` | tokenize | resolve |
| `parser/merge` | mergeStatements | resolve |
| `parser/parser` | compileSchema, createStreamParser, createStreamingParser, parse, stripFences; `preprocess` and `stripComments` exposed by Bun plugins in `run.ts` and `runtime.ts` | resolve (both private functions still exist, `parser.ts:478`, `:512`) |
| `parser/prompt` | generateSystemPrompt | resolve |
| `parser/serialize` | jsonToOpenUI | resolve |
| `parser/statements` | autoClose, split | resolve |
| `parser/types` | ActionEvent (type), BuiltinActionType | resolve |
| `reactive` | isReactiveSchema, markReactive | resolve |
| `runtime/evaluate-tree` | evaluateRoot | resolve |
| `runtime/evaluator` | EvaluationContext (type), evaluate, ownSteps | resolve |
| `runtime/mcp` | McpToolError, extractToolResult | resolve |
| `runtime/queryManager` | createQueryManager; `query-reader-policies.ts` and `query-reader-loading.ts` also read its source text | resolve (and the source rewrites still apply: every `query-scenarios.ts` mode ran) |
| `runtime/state-field` | resolveStateField | resolve |
| `runtime/store` | createStore | resolve |
| `runtime/toolProvider` | ToolNotFoundError | resolve |
| `signature` | tagSchemaId; **`schemaIdTags`** (`library-definition.ts:74`, used at lines 279, 292–293, 353, 371) | **`schemaIdTags` removed** (#1691). Replacement: `promptNames` (all prompt names, now private) or `jsonSchemaNames` (only `tagSchemaId` names). `library-definition.ts` needs the former: it compares against `"ActionExpression"`, which 1.3 tags with `tagPromptName` (`parser/builtins.ts:245`), so `jsonSchemaNames` would break it. |
| `index` (via `library-package.ts`'s `@openuidev/react-lang` shim) | whole package | resolves |
| file paths: `capture-tests.ts` mocks `parser/parser.ts`, `parser/merge.ts`, `parser/serialize.ts` | — | all exist |

`real-library-spec.ts` also imports `library-definition.ts` statically. It isn't in `regen-golden.sh`, but it breaks the same way, so the fix must cover it too.

### 1b. Other vendored or transcribed upstream code

Commands: `git diff --no-index` over `git archive` exports of both commits (`$S/up/old`, `$S/up/new`); `cmp` against our files.

| Ours | Upstream source | Moved in range? |
|---|---|---|
| `reference/lang-core/` (src, `LICENSE`, `package.json.upstream`) | `packages/lang-core` | Yes. `src` is byte-identical to `47b9cae0` today (`diff -rq`, no output). Range: 37 files changed, +3,746/−78 in `src` (`git diff --shortstat 47b9cae0 4999a65e -- packages/lang-core/src`). Commits: 681d0aae #1691, cebe02b1 #1544, c7d45b69 #1804, 560f24dd #1800, 026b3d6e #1856, fd88769b #1846, 4cabaf6e #1806, 41b0cbf6 #1841, plus version bumps (`upstream-check` `commits.tsv`: 12 commits). |
| `reference/responseBundle.ts` | `packages/react-lang/src/responseBundle.ts` | **No.** `cmp` is identical to `4999a65e`'s, and `git diff --shortstat` is empty. |
| `reference/react-lang-LICENSE` | the repository's root `LICENSE` | No (`cmp` equal at `4999a65e`). |
| Transcriptions of react-lang at `47b9cae0`: `renderer-actions.ts` (header names a `.agent/react-lang-1.1.0-index.mjs` copy, which isn't in the checkout), `tool-provider.ts`, `mutation-registration.ts`, `session-data.ts`, `session-bundles.ts`, `session-runs.ts`, `session-queries.ts` | `packages/react-lang/src/{Renderer.tsx, hooks/useOpenUIState.ts}` | react-lang changed in 11 files (+344/−9), 9 of them in `src`. `useOpenUIState.ts` only adds `getParseResult` and `queryManager` to the context. `Renderer.tsx` adds `componentId` to `rendersSame`, `bindSource` (provenance) and `Renderer.DefaultContent`. The transcribed logic is unchanged as far as these diffs show, but the cited line numbers move: re-check the headers. |
| react-ui library → `conformance/imported/schemas/react-ui.json`, `conformance/prompts/react-ui-*.json` (via `react-ui-spec.ts` + `react-ui-stubs.ts`) | `packages/react-ui/src/genui-lib/openuiLibrary.tsx` and what it imports | Yes. react-ui src changed in 170 files (+13,351/−2,060). genui-lib in 11 files (+387/−35), including #1772 (`Series` values `number|null`). The stubs miss `export {…} from "@openuidev/react-components/theme"` (a new workspace package, MIT, 0.0.6). |
| Intelligent UI library (`conformance/real-libraries/intelligent-ui.json`, via `real-library-spec.ts` and a checkout, `TESTING.md:641`) | `packages/libraries/intelligent-ui` at `7b7a5198` (0.0.2) | It has its own pin, separate from lang-core: 9 commits since, now 0.0.6. Out of scope for this move (Rust-only focus), but the fixture is still tested (`crates/openui-lang/tests/library_definition.rs:130`). |
| `spec/fixtures/1.0` (imported), `benchmarks/` | same | No (`git diff --shortstat` empty). |
| `docs/content`, `examples` (imported as programs) | same | Yes: 127 and 606 files changed. Between `fa0fc413` (the 1.3.0 release commit) and `4999a65e`, **only** docs and examples differ (491 files). |

### 1c. Scripts that read upstream

| Script | What it reads | At 1.3 |
|---|---|---|
| `scripts/upstream.sh` (`fetch_upstream`) | any paths, from a checkout (`git archive`) or a sparse fetch | works with the bare cache as the "checkout": `git archive` on `target/upstream.git` lazily fetched blobs. |
| `scripts/update-reference.sh` | `packages/lang-core`, `LICENSE`, `pnpm-workspace.yaml` | Ran cleanly: `scripts/update-reference.sh 4999a65e… target/upstream.git` printed "Vendored @openuidev/lang-core 1.3.0" and named no missing package. **Bug:** it rewrites `reference/UPSTREAM` with 5 lines, deleting the `renderer:` and `library …` sections (the scratch diff shows −15 lines). |
| `scripts/upstream-check.sh` | as above; runs `bun install` in `<out>/packages` (outside `reference/`) | Its last run (`upcheck/`, main `3fc8310a`, same lang-core tree as `4999a65e`) stopped at `schemaIdTags`. Note that it installs packages without `--no-install`. |
| `scripts/import-corpus.sh` → `reference/import-corpus.ts` | `benchmarks docs/content examples spec packages/react-ui/src LICENSE` | `.sh` runs `bun install --silent` in `reference/` (not run here). `bun --no-install import-corpus.ts <export>` ran after the stubs fix. |
| `scripts/regen-golden.sh` | the vendored copy only | ran (below). |
| `scripts/hunt.py packages` / `hunt.sh` | lang-core's imports; the pin | fine: 1.3 imports `zod` only (`grep` of non-relative imports in `src`: zod/v4 ×14, zod/v4/core ×4, @modelcontextprotocol/sdk ×2 optional peer, node:*, vitest in tests). |
| Out-of-regen generators: `store-interface.ts` → `crates/openui-runtime/tests/store.json`; `expression-interface.ts` → `crates/openui-runtime/tests/expressions.json`; `merge-cases.ts` → `conformance/merge-generated.json`; `stream-default-identities.ts`; `real-library-spec.ts`; `bench.ts`, `serve.ts` (fuzzer) | vendored copy | With 1.3 vendored: `store.json` and `expressions.json` regenerate **byte-identical** (`cmp`). `merge-cases.ts` adds 6,240 lines (insertions only: generated merges for `hand/142` onward, which today's file lacks). That's unrelated to 1.3; the file just wasn't regenerated after those cases were added. `stream-default-identities.ts` writes a different shape from the tracked divergence fixture, so `cmp` can't compare them. |

### 1d. Leftovers to delete with the move

Command: `git grep -n -- <name> -- . ':!reference/intelligent-ui-functions' ':!reference/intelligent-ui-markdown' ':!.scratch'`.

- `reference/intelligent-ui-function-cases.ts`: the only hits are its own comments, which name `intelligent-ui-functions.ts`. That driver was deleted in `3c196a13` with `intelligent-ui-markdown.ts` and `intelligent-ui-theme.ts`. Nothing imports it.
- `reference/intelligent-ui-functions/`, `reference/intelligent-ui-markdown/`: read only by `reference/UPSTREAM:18-19`, plus history in `CHANGELOG.md:420-422`.
- `reference/UPSTREAM`: delete `library functions:` (18), `library Markdown:` (19) and `library Markdown recorder:` (20). **Keep** `library commit/package/path/license/notice` (13–17). They back `conformance/real-libraries/intelligent-ui.json` (`TESTING.md:636-647`, `library_definition.rs`, `report.rs:177`).
- `reference/package.json`: `ci-info` is no longer imported by lang-core 1.3 and can go (`bun.lock` too).

## 2. Measured golden diff

### Minimal edits (evidence only, not a deliverable)

The patch is `$S/../ref13-evidence/minimal-edits.patch` (54 lines):
- `reference/library-definitions.ts`: a Bun `plugin` appends `export { promptNames as schemaIdTags }` to `signature.ts` before the dynamic imports, keeping 1.1's semantics exactly.
- `reference/react-ui-stubs.ts`: third-party `export {…} from` lines become exported inert stubs, and `export type … from` lines are dropped.

The real fix should cover `real-library-spec.ts` too: put the plugin in a shared preload, or make `library-definition.ts` take the name map as a parameter.

### Runs

| Run | Command | Result |
|---|---|---|
| Baseline | `scripts/regen-golden.sh --node-modules reference/node_modules --into $S/golden-base` at HEAD | exit 0, 4 min 39 s; `diff -rq conformance/golden $S/golden-base` empty: **7,695 files identical** |
| 1.3 on HEAD's corpus | `scripts/update-reference.sh 4999a65e… target/upstream.git`, the patch, then `regen-golden.sh … --into $S/golden-new` | exit 0 |
| `componentId` switched off | the same, with `--lang-core` a copy whose `parser.ts:325` never stamps `componentId` (`$S/../ref13-evidence/componentId-off-experiment.patch`) → `$S/golden-noid` | exit 0 |
| 1.3 with the corpus re-imported at `4999a65e` | `bun --no-install import-corpus.ts $S/up/new`, then `regen-golden.sh … --into $S/golden-imp` | exit 0 |

Counted with `$S/../ref13-evidence/cmp.py` (file and case counts) and `classify.py` (strips `componentId` and re-compares). Steps goldens are hashes, so `componentId` there was attributed with the switched-off run: base vs `golden-noid` = 3 files; `golden-noid` vs `golden-new` = 4,087 files; the two sets don't overlap and together make up all 4,090.

### By cause (HEAD's corpus, lang-core 1.3.0)

| Cause | Upstream | Golden files | Cases |
|---|---|---:|---|
| `componentId` on every element (`"root"`, `"a"`, `"root.1"`: statement name, or `name.n` for the nth call inside it); also in evaluated trees | #1544 (`cebe02b1`) | 4,087 | parse corpus **857 / 985** (oneshot and steps: bench 7/7, docs 47/107, examples 41/46, fuzz 1/14, hand 198/222, parser 113/113, recorded 152/152, spec 55/58, synthetic 3/3, test 238/259, library-definition 1/3, hello-text 1/1); runtime corpus **1,059 / 1,199** (+201 `.actions`, 49 `.writes`); 20 aggregate files: `core-divergences.json`, `library-definition-roots.json`, `parser-call-results.jsonl`, `parser-prototype-assignments.json`, `query-scenarios.json`, `runtime-fuzz.json`, `runtime-interface.json`, `runtime/session-data.json`, `session-{blocked,bundles,mutations,queries,runs,self-wait}.jsonl`, `tool-provider{,-response}.jsonl`, `hello-text.*`, `runtime/hello-text.*`. The 128 unchanged parse cases have no component call. |
| Serializer parentheses | #1544 | (in `edits/serialize.json`) | **9 / 950**: `hand/precedence`, `corpus/hand/20-operator-precedence`, `-60-nested-multiline-ternary`, `-71-expression-forms`, `-107-operands-that-need-parentheses`, `-149-nested-ternary-colons`, three `corpus/recorded/batch-{47,109,147}-…` |
| Serializer quotes non-identifier object keys | #1544 | (same file) | **3**: `hand/every-ast-kind`, `hand/odd-ast-fields`, `corpus/spec/grammar/009-member-digits-field` |
| Error text | #1544 | (same file) | **1**: `hand/error-entries-not-array`. The reference's `TypeError` message quotes its own source line, which changed. |
| Named prop types in `$defs` (`tagSchemaId` → `$defs` + `$ref`) | #1691 (`681d0aae`) | 2 | `library-definitions.json` **5 / 99** (`schema` and `spec` only; our converter's `definition` is unchanged): `string-description`, `string-description-control`, `named-type`, `named-type-in-containers`, `named-type-collisions`; `library-definition-prompts.json` the same 5 of **88 cloud configs**; prompts 0 / 131 |
| Cause not named | — | **0** | none |
| Unchanged | | | every tokens, statements and preprocess golden; all 66 `prompts/`; `edits/merge.json`, `edits/enrich.json`; `messages.json`, `action-messages.json`, `response-bundles.json`, `validation-messages.json`, `function-*`, `action-definitions.json`, `mcp-results.jsonl`, the query and mutation scenario files other than those listed |

Snippets (pretty-printed `golden-base` → `golden-new`):

- `componentId`, `hand/01-refs-and-validation` (`root = Root([a, b])`, `a = Text("hi")`, …): `+ "componentId": "a"`, `+ "componentId": "b"`, `+ "componentId": "root"`.
- `componentId` inline, `hand/04-nested-card-mixed-args` (`root = Root([Card(Text("h"), …)])`): `"hasDynamicProps": false` → `…, "componentId": "root.1"`, then `"root.2"`.
- Parentheses, `corpus/hand/107-operands-that-need-parentheses`: `Text(!$on && $off)` → `Text(!($on && $off))`; `Text(-$x + 1)` → `Text(-($x + 1))`; `Text($on ? "a" : "b".length)` → `Text(($on ? "a" : "b").length)`.
- Parentheses, `hand/precedence`: `a - b - c` → `a - (b - c)`; `a / b % c * d` → `a / b % (c * d)`.
- Nested ternary, `corpus/hand/60-…`: `$x ? Text("a") : $y ? Text("b") : Text("c")` → `$x ? Text("a") : ($y ? Text("b") : Text("c"))`.
- Keys: `{a: 1, b c: "x"}` → `{a: 1, "b c": "x"}`; `{0: "zero"}.0` → `{"0": "zero"}.0`.
- `$defs`, `named-type`: `"color": {"type": "string"}` → `"color": {"$ref": "#/$defs/Color"}`, and `$defs` gains `Color`, `Rgb`, `List`, `Nothing`, `U`, `Length`. In `string-description`, `"tagged": {"type": "string"}` → `{"$ref": "#/$defs/Token"}` plus `"Token": {"type": "string"}`.

### Re-importing the corpus at `4999a65e` (on top of the above)

Output of `bun --no-install import-corpus.ts`: "Imported 525 cases (263 reference-test, 58 spec-fixture, 7 benchmark, 144 docs, 53 examples)" (was 477: 259 / 58 / 7 / 107 / 46).

| Change | Count | Cause |
|---|---:|---|
| New parse cases | 55 (39 docs, 12 examples, 4 `test/library-spec-type-*`) → 385 new golden files | upstream docs and examples moved; new test file |
| Removed cases | 7 (`docs/integrations-open-webui-01/02`, `examples/svelte-library-01..03`, `vue-define-library-01`, `vue-generate-prompt-01`) → 49 golden files gone | upstream removed them |
| Existing cases with new input | 16 examples (`grok-build-*` ×9, `handsontable-*` ×4, `document-comparison-*` ×2, `conversational-analytics-prompt-01`): tokens, statements, preprocess, oneshot, steps; 110 of 3,269 generated merges; 13 enrich entries | upstream example text |
| react-ui `Series` values `number \| null` | `prompts/react-ui-{schema,schema-tools,cloud}.json` (one line each: "One data series; use null for a missing value"); `hand/252-bar-chart-literal-bad-item`, `hand/255-line-chart-literal-bad-item` (oneshot, steps, serialize) | #1772. The signature still prints `values: number[]` although the schema item is `["number","null"]`: worth a look by the parser researcher. |
| Aggregates | `edits/serialize.json` 950 → 940, `edits/enrich.json` 515 → 574, `runtime/evidence.json` 1,199 → 1,247, `runtime/bindings.json` 65 → 69, `runtime/coverage.json` 6 counters | follow the cases |
| Schema renames | `imported/schemas/test-library.json` → `test-library-5.json`, `test-library-2.json` → `test-library-6.json` (identical bytes, `cmp`) | import-corpus prefix-naming bug (§ Summary 8) |

## 3. New upstream tests and fixtures in the range

Command: `find … -path '*__tests__*' -type f` in both exports (16 → 22 files); `grep -cE '^\s*(it|test)(\.each)?\('`; `bun --no-install test` on the new files in the scratch reference.

| File | Tests | Our importer | Note |
|---|---:|---|---|
| `src/parser/__tests__/library-spec-type.test.ts` (new) | 6 | **already captured** (`testDirs` includes `src/parser/__tests__`) | 4 new parse cases, 4 schemas |
| `src/__tests__/extend.test.ts` (+5 lines) | 10 | already run | no new captured parse |
| `src/__tests__/conformance.test.ts` (comment only) | — | skipped by design (`SKIPPED_TESTS`) | |
| `src/utils/__tests__/validation.test.ts` (new) | 15 | **not captured**: `src/utils/__tests__` isn't in `testDirs` | It tests `builtInValidators`, which `validation-messages.ts` already goldens. It parses nothing, so the capture preload would record nothing; it needs its own importer if wanted. |
| `src/runtime/renderer/__tests__/runtime.test.ts` (new) | 47 | **not captured** | the new `createRendererRuntime` (runtime researcher's area) |
| `src/runtime/renderer/__tests__/response.test.ts` (new) | 18 | not captured | react-lang's bundle tests moved here |
| `src/runtime/renderer/__tests__/conformance.interactions.test.ts` (new) + `headless.ts` | 2 | not captured | runs the 12 `spec/fixtures/1.0/**/interactions.json` (unchanged since the pin, and not imported by us today) headlessly |
| Spec fixtures, benchmarks | 0 new | already imported | unchanged |

Under `bun --no-install test`, the five runnable new files give **103 pass, 12 fail of 115**. 11 of the failures are `TypeError: vi.waitFor is not a function`: Bun's `vi` shim lacks it. Importing the renderer tests faithfully needs a `vi.waitFor` polyfill in the preload, or vitest, which would be a download.

react-ui and react-lang tests: our importers read no test files from either, only react-ui's library source.

## 4. Dependencies and licences

- lang-core `package.json` (`git diff --no-index`): `dependencies: { "ci-info": "^4.4.0" }` removed; a new export `./runtime`; version 1.3.0. Peers are unchanged: `zod: catalog:` = `^3.25.0 || ^4.0.0`, optional `@modelcontextprotocol/sdk >=1.0.0`.
- New source imports: none beyond `zod/v4`, `zod/v4/core`, `node:*`, and `vitest` in tests. `ci-info` (MIT) is inlined as `src/telemetry/ci.ts`, whose header is one line naming the package, its MIT licence and its copyright holder, not the full MIT notice.
- Licence files: the root `LICENSE` is unchanged (`cmp` with `reference/react-lang-LICENSE` and `conformance/imported/LICENSE`). Neither `packages/lang-core`, `react-lang` nor `react-ui` has its own licence file at either commit (`git ls-tree … | grep -i licen`, empty).
- react-ui (stubbed, never installed) gains the workspace package `@openuidev/react-components` 0.0.6 (MIT). Its third-party deps stay stubbed.
- Toolchain at `4999a65e` and at `47b9cae0` alike: `engines.node` `^20.19.0 || >=22.12.0`, `packageManager` `pnpm@10.33.0`, TypeScript `^5.9.3`, `@types/node ^22.15.32`. We ran Bun 1.4.0.
- All MIT, so all approved. Nothing to download, and `reference/node_modules` (zod 4.6.7, ci-info 4.4.0) is enough.

## 5. Proposed order of work (proposal only)

Same shape as `.scratch/lang-core-1.1/issues/`: vendor first with everything that differs pending, then one slice per cause.

0. **Reference tooling ready for 1.3.** Before or with the vendoring.
   - `update-reference.sh` keeps the `renderer:`/`library` sections of `reference/UPSTREAM` and updates `renderer commit`.
   - `react-ui-stubs.ts` stubs third-party `export … from`.
   - `import-corpus.ts` names schemas by exact stem, so `test-library` is not renumbered.
   - Blocked by: none.
1. **Vendor lang-core 1.3.0 (`4999a65e` or `fa0fc413`, see Q1) and re-import.**
   - `library-definition.ts` reads prompt names through 1.3's split. Shared with `real-library-spec.ts`.
   - Delete the Intelligent UI leftovers and drop `ci-info`.
   - Re-import the corpus; regenerate the goldens and `merge-generated.json`.
   - Fill the pending lists. Expected pending:
     - parse: about 857 + 55 new cases;
     - the runtime lists;
     - serialize: 13 + 2;
     - prompts: 3 (react-ui);
     - library-definition: 5 schema/spec + 5 cloud configs;
     - 16 changed example inputs everywhere.
   - Local tag `lang-core-1.1.0` on the last 1.1-conformant commit.
   - Blocked by: 0.
2. **`componentId`.**
   - Parser: stamp `componentId` on each component call (statement name; `name.n` counted in walk order within the statement; aliases and reuse as upstream).
   - Materialize: copy it onto elements.
   - Runtime evaluator: keep it on evaluated elements.
   - The runtime's `renders-same` compares it.
   - Clears about 4,087 golden files.
   - Blocked by: 1.
3. **Serializer (#1544):**
   - meaning-preserving parentheses (ternary in an else branch, unary over binary, right-nested same-precedence binary, member access on a ternary);
   - quoted non-identifier keys;
   - the 1 error-text case becomes a re-recorded divergence or quirk.
   - Clears 13 entries, plus 2 from slice 5.
   - Blocked by: 1.
4. **Library JSON schema (#1691, #1804, #1806):**
   - `tagSchemaId` types in `$defs` with `$ref`, in `toJSONSchema` and cloud config;
   - `type` arrays;
   - any `$defs` keyword.
   - Clears 5 + 5.
   - Blocked by: 1.
5. **react-ui 1.3:**
   - `Series` nullable values;
   - 3 prompts, `hand/252`, `hand/255`;
   - re-check `conformance/real-libraries/react-ui` via `real-library-spec.ts`.
   - Blocked by: 1 (4 if the schema path needs `$defs`).
6. **Upstream's new tests.**
   - An importer for `utils/__tests__/validation.test.ts`.
   - The renderer runtime tests and `interactions.json` (scope from the runtime researcher), with a `vi.waitFor` shim.
   - Blocked by: 1, and Q3.
7. **Finish line:**
   - nothing pending; CONFORMANCE.md, QUIRKS.md and the divergences name 1.3;
   - the upstream check reports the pin current;
   - the fuzzer generates nested ternaries, odd keys and named types;
   - the long runs on the worker.
   - Blocked by: 2–6.

`dataSources`, `QueryManager.getCall`, `field-validator.ts` and `renders-same.ts` are new in 1.3 and covered by no reference script today. Whether they get goldens is for the parser and runtime research (Q4).

## 6. Open questions

1. **Which commit to pin?**
   - (a) `4999a65e`, upstream main today;
   - (b) `fa0fc413`, the "version packages" 1.3.0 commit.

   lang-core, react-lang, react-ui, spec and benchmarks are identical in both; only docs and examples differ (491 files), which changes which doc and example programs we import. **Recommend (b)**, the release commit, as 1.1 pinned its release. (a) is fine if you prefer the newest docs.
2. **How should `library-definition.ts` read prompt names now that upstream hides them?**
   - (a) a Bun plugin exposing `promptNames`, as `run.ts` already does for parser internals;
   - (b) rebuild the map ourselves from `defineComponent` and `tagSchemaId` calls;
   - (c) use the exported `jsonSchemaNames` plus a special case for `ActionExpression`.

   **Recommend (a):** it keeps the vendored copy untouched and matches the existing pattern.
3. **Upstream's new renderer tests.**
   - (a) capture them with a small `vi.waitFor` polyfill in the preload;
   - (b) install vitest for them (a download, needs your yes);
   - (c) leave them out.

   **Recommend (a)** if the runtime research says we port `createRendererRuntime`'s behaviour; otherwise (c).
4. **New 1.3 APIs with no golden (`dataSources`, `getCall`):**
   - (a) add reference scripts and goldens with the move;
   - (b) track them as a separate spec.

   **Recommend (b)**, so the move stays a conformance move.
5. **The inlined `ci-info` notice is one line, not the full MIT text.**
   - (a) vendor verbatim, and note it in `reference/UPSTREAM`;
   - (b) also add ci-info's full MIT notice beside `reference/lang-core/LICENSE`.

   **Recommend (b):** a few lines, and it settles the attribution.
6. **`scripts/upstream-check.sh` runs `bun install` outside `reference/`.**
   - (a) keep it (its installs go to the check's own folder);
   - (b) make it use `reference/node_modules` when the package set is unchanged, as it is for 1.3.

   **Recommend (b)**, which would have made the earlier check reach the `schemaIdTags` failure without installing anything.

## Evidence kept

In the session scratch folder's `ref13-evidence/`:
- `minimal-edits.patch`;
- `componentId-off-experiment.patch`;
- `diff-summary.md` (the counting output of all three comparisons, and the re-import's file list);
- `cmp.py` and `classify.py`.

The rest of the scratch export was deleted.
