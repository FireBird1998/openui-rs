# lang-core 1.1.0 → 1.3.0: parser, library and schema (everything outside `runtime/`)

Range: `47b9cae0` (1.1.0, our pin) → `4999a65e` (upstream main, 1.3.0). Researched 2026-12-09 from the bare cache `target/upstream.git`.
Scope: `packages/lang-core/src` except `src/runtime/`, plus `package.json`, `CHANGELOG.md`, `tsdown.config.ts`.
"Probe" below means: I ran the upstream source at each commit (`git archive` into the session scratch folder, `bun --no-install`, `reference/node_modules` for zod 4.6.7) and read what it printed. Those outputs are **derived by running**, not from upstream tests. Anything marked **inferred** comes from reading code only.

## Summary (10 lines)

1. Eleven lang-core commits are in the range. Six change behaviour in this area: #1544 (1.2.0), #1691 (1.2.0), #1800 (an error message), #1841 (zod compatibility), plus the type-only fixes #1804 and #1806. #1856 (telemetry) and the runtime commits are outside the core.
2. **Parser output changes almost everywhere.** Every component call written in a statement gets a `componentId`: the statement's own call gets its name, an inline call gets `name.n`. It shows on elements and on `Comp` nodes inside runtime expressions and `queryStatements` (#1544). We have none of it.
3. **New public function `dataSources(parseResult)`** (#1544). For each component and prop it lists the queries read, the statements in between (`via`), their text, `$variables` and child components. We have no equivalent.
4. **Converting trees back to source now adds parentheses** where an operand needs them, and quotes non-identifier keys in AST `Obj` nodes (#1544). This fixes our quirk 9, most of quirk 13 and part of quirk 10. Our serializer still matches 1.1.
5. **`toJSONSchema()` writes each `tagSchemaId` named type once in `$defs`** and points to it with `$ref` (#1691). A name already taken stays inline. Our library definition writes named types inline.
6. **`compileSchema` now inlines every non-component `$defs` entry** when it compiles a schema, and merges the keys written beside a `$ref` (#1691). We inline only action shapes. On a 1.2+ schema, our core loses enum checks, loses defaults kept inside a `$defs` body, and prints different error hints.
7. Prompts, merging, enriched errors, the lexer, fences and statements do not change. Nothing in `prompt.ts`, `merge.ts`, `enrich-errors.ts`, `lexer.ts`, `preprocess.ts` or `validation.ts` changed.
8. Upstream added **no lang-core tests** for componentId, dataSources, the serializer or `$defs` naming. Its PR #1544 says "Checked by local tests (not committed)". We would generate our own goldens from the reference.
9. Two new upstream test files: `library-spec-type.test.ts` (6 tests; our importer pulls it automatically) and `utils/__tests__/validation.test.ts` (15 tests on unchanged form rules; not pulled, and it parses nothing).
10. One dependency left (`ci-info`; its MIT code is now inlined in telemetry, which we don't port). `exports` gained `./runtime`. The licence is still MIT.

| # | Change | Upstream PR | Our status | Size |
|---|---|---|---|---|
| 1 | `componentId` on elements and on `Comp` AST nodes in parse results | #1544 | ABSENT | M |
| 2 | `dataSources(parseResult)` and its types | #1544 | ABSENT | L |
| 3 | Serializer: an operand gets parentheses whenever it binds looser than its position allows (BinOp right side, unary, member/index object, ternary parts) | #1544 | DIFFERENT (1.1 rule) | S–M |
| 4 | Serializer: an AST `Obj` key that isn't an identifier is quoted with `JSON.stringify` | #1544 | DIFFERENT | S |
| 5 | `toJSONSchema`: named types (`tagSchemaId`) go into `$defs` once and are referenced with `$ref`; collision rules | #1691 | DIFFERENT (inline) | M |
| 6 | `compileSchema`: inlines all non-component data `$defs` (not `__schemaN`), merges keys beside a `$ref`, reads the default from the merged schema, no longer drops falsy bodies | #1691 | DIFFERENT (action shapes only) | M |
| 7 | `tagSchemaId` / `tagPromptName` split; built-in prompt-only names moved to `tagPromptName` | #1691 | SAME in effect (prompts unchanged) | none |
| 8 | `JSONSchemaDef.type: string \| string[]`; `[keyword: string]: unknown` | #1804, #1806 | TS-only; runtime already generic | none (+ importer picks up 6 tests) |
| 9 | `library.extend` content-slot error text; `cloneSchema` without `z.util.mergeDefs` | #1800, #1841 | not ported (ADR 0017, CONFORMANCE.md:850) | none |
| 10 | `serializeASTNode` exported; `parsedStatements` WeakMap | #1544 | internal | none |
| 11 | New test for `utils/validation.ts` (unchanged code) | #1800 | we port only `pattern` | none |
| 12 | `ci-info` dependency dropped, inlined as `telemetry/ci.ts` | #1856 | telemetry not ported | none |
| 13 | `package.json` `exports["./runtime"]`, `typesVersions`, `reactive()` export | #1800 | TS-only (runtime agent) | none |

Commits in range touching `packages/lang-core` (`git log 47b9cae0..4999a65e -- packages/lang-core`):
`39a4e3f6` #1615 1.1.1 (no changes) · `681d0aae` #1691 · `cebe02b1` #1544 · `bb01b38f` #1708 1.2.0 · `c7d45b69` #1804 · `7802a6b2` #1805 1.2.1 · `560f24dd` #1800 · `026b3d6e` #1856 · `fd88769b` #1846 (runtime only) · `4cabaf6e` #1806 · `41b0cbf6` #1841 · `fa0fc413` #1818 1.3.0.
`spec/` did not change in the range (`git diff --stat 47b9cae0 4999a65e -- spec` is empty).

---

## 1. `componentId` on elements and AST nodes (#1544, `cebe02b1`)

**What changed.** In `buildResult`, every statement's expression is walked once. Each component call gets `componentId`: the statement's own top call gets the statement name, and every other component call inside it gets `name.n`, numbered in pre-order from 0 (`4999a65e:packages/lang-core/src/parser/parser.ts:293-299, 315-328`). Here "component call" means `isComponentCall`: a `Comp` that is not `fn`, not a built-in and not reserved (`parser.ts:256-258`). The walk visits args and `mappedProps` (`ast.ts:118-158`). A `WeakSet` (`stampedStatements`) keeps a statement that the streaming parser reuses from being stamped twice. The mutation lands on the AST, so:
- `materializeValue` copies the id into the element, after `hasDynamicProps` and before `statementId`, which is added later (`materialize.ts:435-442`);
- `Comp` nodes kept inside runtime expressions carry it, because materializing spreads `...node` (`materialize.ts:203-239`);
- `queryStatements[].argsAST` carries it too.

Types: `ast.ts:39` and `types.ts:80` (`ElementNode.componentId?: string`).

**Example (probe, 1.3 vs 1.1).** `root = Stack([kpi, Text("hi"), Text(@Each(rows, "r", r.name))])` plus `kpi = Kpi(...)`:
- 1.3: `{"type":"element","typeName":"Kpi",…,"hasDynamicProps":true,"componentId":"kpi","statementId":"kpi"}`, then `Text("hi")` → `…"hasDynamicProps":false,"componentId":"root.0"}`, then the next `Text` → `"componentId":"root.1"`. The root is `…,"componentId":"root","statementId":"root"}`.
- 1.1: the same without any `componentId`.
- A runtime-expression `Comp` (`$show ? Text("a") : Text("b")`): `{"k":"Comp","name":"Text","args":[…],"componentId":"root.0","mappedProps":{…}}`. The key goes between `args`/`fn` and `mappedProps`.
- `q = Query("t", {c: Text("a")}, null)`: `argsAST` has `{"k":"Comp","name":"Text",…,"componentId":"q.0","mappedProps":…}`.
- Streaming (two pushes): the same ids as one-shot.

**Kind of change:** parser output (parse result JSON: elements, dynamic props, `queryStatements`). Errors, prompt and serialized text are unchanged; `jsonToOpenUI` ignores the field.

**Our code.** ABSENT.
- `Element` (`crates/openui-lang/src/result.rs:107-121`) has `statement_id` and no `component_id`.
- `write_element` (`result.rs:487-501`) and `json_shaped` (`result.rs:513-524`) write five keys plus `statementId`.
- `Ast::Comp` (`crates/openui-lang/src/ast.rs:23-33`) has `name, args, function, mapped_props`; its writer is `ast.rs:371-397`.
- Stamping would sit in `build_result` (`crates/openui-lang/src/parser.rs:423`), with `is_component_call` at `parser.rs:343`.
- Other places that assume the element's exact keys or byte size (inferred to need updating):
  - `crates/openui-session/src/lib.rs:835-857` (`check_native_view` accepts only the 5-key and 6-key shapes);
  - `crates/openui-lang/src/evaluate.rs:1288` and `1497`;
  - the size accounting in `crates/openui-lang/src/evaluate/expression/reference_input.rs:214` and `inputs.rs:247`;
  - `crates/openui-lang/src/stack.rs:799`;
  - the fuzz rules in `crates/openui-lang/examples/fuzz/rules.rs:165-176`.

**Surfaces.**
- Rust API: `Element` has pub fields and isn't `#[non_exhaustive]`, so a new field is a breaking change. `Ast::Comp` gains a field.
- wasm `parse` / `StreamSession` / `parseProgram` JSON (`crates/openui-wasm/src/lib.rs:143-214`).
- The FFI parse result JSON (`crates/openui-ffi/src/lib.rs:295`).
- No `docs/*.md` file describes the element's keys (`grep hasDynamicProps docs/` is empty).

**Upstream tests:** none added for it. Every parse golden with a component changes when the reference is regenerated, which is the third agent's area.

**Upstream oddity (derived by running).** A library function called without `@` (our quirk 12) is not `fn`, so it gets a `componentId` and shifts the numbering after it. `root = Btn(Twice(2), …)` gives `{"k":"Comp","name":"Twice",…,"componentId":"root.0",…}`, yet `dataSources` excludes it (its `isComponent` also checks `calls.has(name)`, `data-sources.ts:62-63`). An unknown component name gets an id too.

## 2. `dataSources(parseResult)` (#1544, `cebe02b1`)

**What changed.** New file `4999a65e:packages/lang-core/src/parser/data-sources.ts` (251 lines), exported with the types `ComponentSources`, `ProgramSources` and `PropSources` (`index.ts:37-38`). It reads the raw statement ASTs that `buildResult` now keeps in an internal `WeakMap` (`parser.ts:297-299, 398`). It returns `{components, formulas}`, or null when the result didn't come from the parser, or when a walk hits `RangeError` (too deep) (`data-sources.ts:50-53, 180-185, 225-228`). Its rules:
- A `Query` contributes itself plus what its tool and args read (args 0–1 only) (`:93-96`).
- A Mutation or action is not a source (`:64-65, 97, 113`).
- `@Each` binds its name, which shadows statements (`:118-124, 173-178`).
- An alias `card = other` reuses `other`'s entry (`:198-204`).
- A parent takes the union of its children's sources (`:206-219`).
- Orphaned statements, `Query` and `Mutation` statements aren't visited (`:190-196`).
- `formulas` are the `via` statements' text through `serializeASTNode` (`:220-223`).

**Example (probe).** The program from section 1, with `now = @First(totals.rows)`, `totals = Query("get_totals", {period: $period}, {rows: []})`, `$period = "q1"`, `rows = Query("list", {}, [])`:
`{"components":{"root":{"queries":["totals","rows"],"via":["now"],"state":["$period"],"props":{"children":{…,"components":["kpi","root.0","root.1"],"expr":"[kpi, Text(\"hi\"), Text(@Each(rows, \"r\", r.name))]"}}},"root.0":{…},"root.1":{"queries":["rows"],…,"props":{"text":{…,"expr":"@Each(rows, \"r\", r.name)"}}},"kpi":{"queries":["totals"],"via":["now"],"state":["$period"],"props":{"label":{…,"expr":"\"Revenue\""},"value":{…,"expr":"now.revenue"}}}},"formulas":{"now":"@First(totals.rows)"}}`.
Props are listed only for arguments actually given: `kpi` has no `format` entry, though its default fills it.

**Kind of change:** new TypeScript API returning plain JSON. It doesn't touch parse results.

**Our code.** ABSENT. Our parse doesn't keep the raw statement ASTs on `ParseResult`. The statements stage is `crates/openui-lang/src/statements.rs` (`split`, `RawStatement`). It would also need item 1 and the item 3 serializer.

**Surfaces:** a new Rust function, probably a new wasm and FFI entry point, and a binding doc entry.

**Upstream tests:** none in lang-core. react-lang has UI tests (`packages/react-lang/src/cloud/SourcesContents/__tests__/*.test.tsx`), which our importer doesn't run and which aren't parse tests.

**Possible upstream issue (inferred, low).** `follow` caches a statement's result even when it was computed while one of its readers was still being walked (`reached` is set to `undefined`, `data-sources.ts:88-103`). So inside a reference cycle, what a statement reports depends on where the walk entered the cycle. Cyclic programs already report errors (probe: `a = b; b = a` gives `via: ["b","a"]` and `null-required`).

## 3. Serializer: parentheses (#1544, `cebe02b1`)

**What changed.** `serializeBinOpChild` is replaced by `operand(node, min)` (`4999a65e:packages/lang-core/src/parser/serialize.ts:124-135`):
- Precedence is: Ternary 1, BinOp from `PRECEDENCE` (2–7, `serialize.ts:14-28`), UnaryOp 8, anything else 10. An operand is parenthesized when its precedence is below `min`.
- BinOp: left needs `prec`, right needs `prec + 1` (`:90-94`). UnaryOp operand needs 8 (`:95-96`). Each ternary part needs 2 (`:97-99`). A Member or Index object needs 9 (`:100-103`).
- The CHANGELOG states the intent (1.2.0): "Printed expressions keep the parentheses that change their meaning".

**Examples (probe; 1.3 ⇒ 1.1).**
- `"x" + ($c ? "y" : "z")` ⇒ 1.1 printed `"x" + $c ? "y" : "z"`, which changes the meaning.
- `a - (b - c)` → `$n - ($n - $n)` (1.1: `$n - $n - $n`).
- `-(a + b)` → `-($n + $n)`.
- `(a + b).x` → `($n + $n).x`.
- `!($x && $y)` → `!($x && $y)` (1.1: `!$x && $y`).
- `($x + 1)[0]` → `($x + 1)[0]`.
- `$x * (2 % 3)` → `$x * (2 % 3)`.
- `$x ? 1 : $y ? 2 : 3` → `$x ? 1 : ($y ? 2 : 3)`: new parentheses even where the meaning is the same.
- `(… == …) == (… == …)` → `$x == 1 == ($y == 2)`.

**Still not parenthesized in 1.3 (probe).** `-(3)` → `-3`, `(5).x` → `5.x`, `-(-$x)` → `--$x` (which does read back as two unary minuses). So quirk 13's number cases remain.

**Kind of change:** serialized text (`jsonToOpenUI`, and `dataSources` `expr`/`formulas`).

**Our code.** DIFFERENT: the 1.1 rule.
- `crates/openui-lang/src/serialize.rs:596-604` (`ast_binop`) parenthesizes a BinOp child only when its precedence is lower (`binop_child`, `:688-708`).
- `ast_compound` (`:607-638`) never parenthesizes UnaryOp, Ternary, Member or Index.
- JS-shaped precedence emulation lives in `precedence`/`less` (`:362-388`). The new code computes `prec + 1`, which for a prototype-key operator (`constructor` → a function) becomes string concatenation. Only hand-mangled trees from the edit fuzzer reach this, but they do reach it (inferred).

The quirks this settles, in `conformance/QUIRKS.md`:
- **9** (`:125`): fixed.
- **13** (`:201`): fixed except `-(3)`, `(5).x` and `5. 1`.
- **10** (`:140`): fixed for AST `Obj` only, see item 4.

**Surfaces:** Rust `json_to_openui` (`crates/openui-lang/src/lib.rs:490`). Not exposed in wasm or FFI (`grep json_to_openui crates/openui-wasm crates/openui-ffi` is empty).

**Upstream tests:** none. `serialize.test.ts` is unchanged in the range. Our pins `hand/precedence` and `hand/107-operands-that-need-parentheses` will change on regeneration.

## 4. Serializer: quoted keys in AST `Obj` (#1544, `cebe02b1`)

**What changed.** `serialize.ts:79-88`: a key that doesn't match `/^[A-Za-z_$][\w$]*$/` is written with `JSON.stringify(k)`. Plain-object values (`serializeValue`, `serialize.ts:160-167`) are not changed.

**Examples (probe).**
- `$x ? {"a b": 1, ok: 2, "3": 3, "$y": 4} : null` → `{"a b": 1, ok: 2, "3": 3, $y: 4}` (1.1: `{a b: 1, ok: 2, 3: 3, $y: 4}`).
- A literal prop `{"a b": 1}` (a plain value, not AST) is still `{a b: 1}` in 1.3.

**Upstream bug (derived by running).** `$` passes the identifier regex, so key `"$y"` prints as `{$y: 4}`, and 1.3's own parser reads that back as key `y`: `{"k":"Obj","entries":[["y",…]]}`. This would be a new quirk.

**Spec conflict:** `spec/language.md` section 9.2 still says keys are written unquoted (quirk 10's "by design" note). The spec is unchanged in the range.

**Kind of change:** serialized text. **Our code:** DIFFERENT, `obj_entry` at `crates/openui-lang/src/serialize.rs:667-686` writes `{key}: …`. **Surfaces:** Rust `json_to_openui`. **Tests:** none upstream.

## 5. JSON Schema: named types in `$defs` (#1691, `681d0aae`)

**What changed.**
- `tagSchemaId` now writes both a prompt name and a JSON Schema name (`4999a65e:packages/lang-core/src/signature.ts:14-31`). Components, `$variable` and `ActionExpression` use the new prompt-only `tagPromptName` (`library.ts:90`, `parser/builtins.ts:229-245`).
- `buildJSONSchema` passes zod a metadata registry wrapper (`library.ts:367-391`):
  - a component or action keeps its registry id;
  - otherwise a `tagSchemaId` name becomes `{id: name}`, unless a component, a built-in action (`ActionExpression`, `OpenUrl`, `ToAssistant`) or a library action already has that name;
  - the first schema to claim a name owns it, and a different schema with the same name stays inline.
- Function and action params (`toCallJSONSchema`, `library.ts:344-345`) still use the plain registry, so they stay inline.
- A clone from `extend` keeps its prompt name but not its `$defs` name (`signature.ts:42-49`).
- The PR text promises the same meaning ("replacing each `$ref` with its `$defs` body gives back the previous schema") and an unchanged prompt.

**Examples (probe, zod 4.6.7).**
- `Format = z.enum(["number","percent"])` tagged `Format`, used as `Kpi.format: Format.default("number")` and `Text.format: Format.optional()`:
  - 1.3: `$defs` order `Stack, Kpi, Format, Text`. Kpi's prop is `{"default":"number","$ref":"#/$defs/Format"}`, Text's is `{"$ref":"#/$defs/Format"}`, and the entry is `"Format":{"type":"string","enum":["number","percent"]}` (no `id` key under zod 4.6.7).
  - 1.1: `{"default":"number","type":"string","enum":[…]}` inline.
- Edge cases (probe):
  - two different schemas both tagged `Length`: the first is `$ref`, the second is inline `{"type":["number","string"]}`;
  - `Len.nullable()` → `{"anyOf":[{"$ref":"#/$defs/Length"},{"type":"null"}]}`, so a `$ref` is never folded into a type list;
  - `z.union([Len, z.boolean()])` → `anyOf` of a `$ref` and `boolean`;
  - a type named like a component (`Card`) stays inline;
  - a recursive named type `Tree` gets a `$defs` entry that refers to itself;
  - a function param `Pad(w: Length)` stays inline;
  - the signature is unchanged: `Box(w: Length, h: Length, n?: Length, o: Length | boolean, c: Card, arr?: (Length)[], t?: Tree)`.
- `packages/kotlin-lang/openui-fixture-it/src/test/resources/named-types/expected-spec.json` (in the range, #1799) shows the same layout with `"id": "Color"` keys inside entries. That suggests it was written under an older zod (inferred), so it isn't a byte reference for us.

**Kind of change:** JSON Schema (`toJSONSchema`, `toSpec().schema`). The prompt is unchanged.

**Our code.** DIFFERENT.
- `crates/openui-lang/src/defined_library.rs:868` writes `TypeDescription::Named(_, inner) => schema(inner)` (inline).
- Ordering is done by `definition_order` (`defined_library.rs:504`) and references by `references` (`:675-700`).
- `bare_types`/`any_of` folding (`:885-924`) must not fold a `$ref`.
- The module docs say a named type "is written as its `type` in the schema" (`crates/openui-lang/src/library_definition.rs:84, 125-131`), and so does `docs/library-definition.md:247`.
- The plain-data form has no object identity (`library_definition.rs` docs, "The form has no object identity"), which matters for the first-owner rule (open question Q3).
- Libraries affected: Intelligent UI (`packages/libraries/intelligent-ui/src/lib/schemas.ts` tags `Node`, `Color`, `Length`, `Radius`, `Rules`) and the dashboard library (`Format`, `Width`, `GoodWhen`). react-ui uses no `tagSchemaId` (`git grep tagSchemaId 4999a65e -- packages/react-ui` is empty), so its schema golden is unaffected by this item.

**Surfaces:**
- Rust `DefinedLibrary::to_json_schema`/`to_spec`;
- wasm `ComponentLibrary.jsonSchema()`/`promptSpec()` (`crates/openui-wasm/src/lib.rs:74-90`);
- the FFI library schema;
- `docs/library-definition.md`.

**Upstream tests:** none in lang-core for #1691. The Kotlin fixture isn't imported.

## 6. Compiling a schema: data `$defs` inlined (#1691, `681d0aae`)

**What changed.** `compileSchema` (`4999a65e:packages/lang-core/src/parser/parser.ts:789-817`):
- **Which `$defs` are data.** With `properties`, every `$defs` entry that isn't a component is data, except `__schemaN`. Without `properties`, only `ActionExpression`, `OpenUrl`, `ToAssistant` and the library's actions are data, as before (`:796-802`).
- **Falsy bodies.** 1.1 skipped a falsy body (`if (body && …)`, `47b9cae0:…/parser.ts:762-763`); 1.3 doesn't.
- **Merging beside a `$ref`.** `inlineDataRefs` (`:758-773`) replaces `{$ref, …beside}` with `{...body, ...beside}`. 1.1 replaced it with the body alone. A `$ref` already being inlined on the current path stays as it is.
- **Defaults.** `compileParams` reads `defaultValue` from the inlined schema (`:775-787`).

**Examples (probe: the 1.3-written schema from item 5, parsed by each version).**
- `root = Stack([Kpi("x", 1, "bogus")])`:
  - 1.3: format falls back to `"number"`, with `type-mismatch` `field "/format" expects one of ["number", "percent"] but got "bogus"`;
  - 1.1: `format: "bogus"` and no error.
- `Text("a", "bogus")`: the same pattern.
- `$defs:{Box:{properties:{w:{$ref:Length}, f:{$ref:Format}}, required:["w"]}, …}` with `root = Box(null, "a")`, error text:
  - 1.3: `signature: Box(w*, f: "a"|"b")`;
  - 1.1: `signature: Box(w*: Length, f: Format)`.

  `buildParamsSignature` → `getTypeFromSchema` prints a `$ref`'s name (`validation.ts:66-89`), and inlining removes the `$ref`.
- Inferred: a default kept inside a `$defs` body, as in `tagSchemaId(z.string().default("x"), "D")`, now applies; under 1.1 it didn't.

**Kind of change:** materialized output, errors and their messages, but only for schemas that hold data `$defs` beyond action shapes: anything 1.2+ `toJSONSchema` writes with named types, or a generated `spec.json`. A schema written by 1.1 parses the same.

**Our code.** DIFFERENT.
- `Library::from_json_schema` (`crates/openui-lang/src/library.rs:159-209`) collects only `ACTION_SHAPES` and `actions` into `shapes`, and still drops falsy bodies (`truthy(Some(body))`, `:171`).
- `Scope::at` (`library.rs:340-380`) swaps the whole `$ref` node for the body and drops beside keys.
- `compile_params` (`library.rs:537-567`) reads `default` from the raw prop, so `{"default":…, "$ref":…}` still works, but a default inside the body is missed.
- The test-only oracle `inline_action_shapes` (`library.rs:622-655`) encodes the 1.1 rule.

The shared-shape design (module docs, `library.rs:5-29`) still fits. It needs the wider shape set and a way to overlay the beside keys.

**Surfaces:** wasm `new ComponentLibrary(schema)`, FFI library from schema, Rust `Library::from_json_schema`.

**Upstream tests:** `library-spec-type.test.ts` (item 8) parses with such schemas.

## 7. `tagSchemaId` / `tagPromptName` (#1691)

Internal rename: `schemaIdTags` becomes `promptNames` plus `jsonSchemaNames`. `schemaIdTags` was never exported from `index.ts` (`git grep schemaIdTags 47b9cae0` finds only `signature.ts`). Prompt signatures read `promptNames` exactly as they read `schemaIdTags` (`signature.ts:119-123`). Our prompt side (`crates/openui-lang/src/signature.rs:43, 93-94`) is SAME. No surface changes. TypeScript-only.

## 8. `JSONSchemaDef` widening (#1804 `c7d45b69`, #1806 `4cabaf6e`)

`types.ts:5-14`: `type?: string | string[]` and `[keyword: string]: unknown`. Both PRs say "no runtime change" and are type-only. The new `packages/lang-core/src/parser/__tests__/library-spec-type.test.ts` has 6 tests:
- type-level checks;
- `generateSystemPrompt` contains `Box(width?: Length)` and `Box(shape: Shape`;
- `createParser(spec.schema,"Box").parse('root = Box("50%")')` gives `{width:"50%"}`;
- `parse('root = Box({kind: "circle"}, "auto")')` gives `{shape:{kind:"circle"}, size:"auto"}`.

Our compile reads schemas as generic JSON, so type arrays and `oneOf`/`enum`/`allOf`/`id`-only entries already load. Validation of a `type` array is SAME: no scalar check, as upstream (`crates/openui-lang/src/validation.rs:182`). The expected output is SAME apart from item 1's `componentId` (inferred: these schemas have `properties`, so under 1.3 their data `$defs` are inlined; with these inputs that removes no prop).

**Importer:** `reference/import-corpus.ts:64-70` runs every `*.test.ts` in `src/parser/__tests__`, so this file is pulled automatically. I ran it under `bun --no-install test` and it passes (its `vitest` and `expectTypeOf` imports work under bun 1.4.0). `capture-tests.ts` rebuilds the schema from compiled params (`paramMapToSchema`), so the captured schema is the inlined one.

## 9. `library.extend` (#1800 `560f24dd`, #1841 `41b0cbf6`)

- The error message for a slot with no content slot is longer (`extend.ts:134`). Upstream test: one new `toThrow` in `src/__tests__/extend.test.ts:111-115`.
- `cloneSchema` merges defs by property descriptors instead of `z.util.mergeDefs`, so zod 3.25 to 4.0.7 work (`extend.ts:279-292`).
- We don't port `extend` (`CONFORMANCE.md:848-852`, ADR 0017). Nothing to do. The importer would capture any parse in `extend.test.ts`; the new lines parse nothing (inferred).

## 10–13. TypeScript-only, nothing for us

- **`serializeASTNode` export** (`serialize.ts:61`) and **`parsedStatements`** (`parser.ts:297`): internal plumbing for `dataSources`.
- **`utils/__tests__/validation.test.ts`** (new in #1800, 15 tests): tests `builtInValidators`, `parseRules`, `validate` and `parseStructuredRules` in `utils/validation.ts`, which hasn't changed since `7c4e68e8`. We port only the `pattern` rule (`crates/openui-lang/src/form_rules.rs:1-3`, feature `form-rules`), so the other messages ("This field is required", …) are renderer work, not core. The importer doesn't scan `src/utils` and the file parses nothing. No behaviour change.
- **`reactive()`** (`reactive.ts:22-30`), **`./runtime` entry**, **`createFieldValidator`** and **`rendersSame`**: all live in or for `src/runtime/` (`runtime/runtime.ts:18-21`), so the runtime agent covers them.
- **Telemetry**: `ci-info` is replaced by `telemetry/ci.ts`, which carries a one-line notice naming ci-info, its MIT licence and its copyright holder. We don't port telemetry (`CONFORMANCE.md:851`).
- **`tsdown.config.ts`**: build entries only.
- **README**: describes the renderer runtime. Docs only.

## Dependencies and licence (`packages/lang-core/package.json`)

- `"license": "MIT"` is unchanged.
- `"dependencies": {"ci-info": "^4.4.0"}` is **removed**. There are no new runtime dependencies. MIT code from ci-info is now vendored in `src/telemetry/ci.ts`; that's MIT, on the approved list, and not part of what we port.
- `exports` gains `"./runtime"` (import/require, types/default) and `typesVersions` gains `runtime`.
- `peerDependencies.zod` is still `catalog:`. The CHANGELOG states the range as `^3.25.0 || ^4.0.0`.
- Version 1.3.0.

## Open questions for the maintainer

- **Q1. `componentId` in the Rust API.** It is required for byte conformance of every parse result. Options:
  - (a) add `component_id: Option<String>` to `Element` and to `Ast::Comp`, accepting a breaking change to the public struct, and mark both `#[non_exhaustive]` in the same release;
  - (b) the same, keeping the structs exhaustive.

  Recommend (a).
- **Q2. Port `dataSources`?** It is lang-core parser code, so by the "copy upstream ownership" rule it belongs in the core. Upstream has no tests for it, so we'd write a reference script that records its output over the parse corpus. Options:
  - (a) port it as `data_sources(&ParseResult)`, exposed through wasm and FFI, after items 1 and 3;
  - (b) defer it as a renderer feature;
  - (c) port it to the Rust API only.

  Recommend (a) as its own ticket, last. It returns null on JavaScript `RangeError`, and our depth limits differ, so that difference would be a recorded divergence.
- **Q3. Named types without object identity.** Upstream gives `$defs` to the first schema object with a name and writes the others inline. Our plain-data form can't tell two objects apart. Options:
  - (a) one `$defs` entry per name for the first use, with later uses of an equal type sharing it and a different type under the same name written inline;
  - (b) refuse two different types under one name;
  - (c) add an explicit identity field.

  Recommend (a). It matches upstream whenever the author reuses one schema, which is the documented pattern. The reference converter would refuse the rare case that (a) can't match (two equal but separate objects).
- **Q4. Quirks.** Record that quirk 9 is fixed. Shrink quirk 13 to `-(3)`, `(5).x` and `5. 1`. Shrink quirk 10 to plain-object values. Add new quirks for the `"$y"` key that reads back as `y`, and for `componentId` on a library function called without `@`. Recommend yes, as usual, with draft reports kept unfiled.
- **Q5. Falsy `$defs` bodies and keys beside a `$ref`.** Follow 1.3 exactly, which also changes what `createParser` throws on (inferred: 1.1 threw on a falsy action body without `properties`; 1.3 doesn't). Recommend yes, per the byte contract, and add fuzz shapes for both.

## Things that look like upstream bugs (not filed)

1. The AST `Obj` key `"$y"` is printed unquoted as `$y:` and reads back as key `y` (probe). (`serialize.ts:85`)
2. A library function called without `@` gets a `componentId`, which shifts the numbering after it, while `dataSources` doesn't count it as a component (probe). (`parser.ts:256-258, 325` vs `data-sources.ts:62-63`)
3. Remaining unparenthesized forms: `-(3)` → `-3` and `(5).x` → `5.x` (probe).
4. Plain-object keys are still unquoted while AST keys are quoted (probe), and `spec/language.md` 9.2 still says keys are unquoted.
5. `dataSources` caches a statement's result computed inside a cycle (inferred, low impact).
