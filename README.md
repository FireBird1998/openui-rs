# openui-rs

`openui-lang` is the OpenUI Lang language layer in Rust: parsing (one-shot and streaming), prop validation, system prompt generation, edit-mode merging, and turning element trees back into source. It's a port of `@openuidev/lang-core`, the TypeScript reference, and its output is the same byte for byte, after every streamed chunk, so a screen looks the same on every platform. It's written to run on phones, with configurable limits on program size, result room, depth and work, plus opt-in accounted evaluation memory.

The repository also holds the crate's native binding (UniFFI) and its WebAssembly package (both below). Dynamic News, an Android app whose story screens are written by an LLM and drawn natively with this crate, is still being designed ([map](.scratch/dynamic-news/map.md)); the Kotlin and Swift drawing libraries and the Mac apps this repository used to hold were removed (the last on 2026-12-09), to be planned again later.

**Status:** conforms to lang-core 1.3.0, at commit [`fa0fc4132318cb869f4bca0d3193188f71f60fd4`](https://github.com/thesysdev/openui/tree/fa0fc4132318cb869f4bca0d3193188f71f60fd4/packages/lang-core): 1,005 parse cases at every streaming step and at each stream's end, 66 prompts, 3,293 merges, 949 serializations and 536 enriched error lists, and upstream's 12 interaction fixtures replayed through the session and the WebAssembly package. Nothing is pending. The 100,000 fuzzed programs with every difference a documented divergence were run against 1.1.0 and not yet against 1.3.0. The local tags `lang-core-1.1.0`, `lang-core-1.0.1` and `lang-core-0.3.0` are the last states that conformed to those versions, which aren't kept up.

- [CHANGELOG.md](CHANGELOG.md): Rust API and behavior changes before release
- [CONFORMANCE.md](CONFORMANCE.md): what's checked and how, fuzzing, what it found, and the few deliberate divergences
- [conformance/QUIRKS.md](conformance/QUIRKS.md): reference behaviour that looks wrong but is reproduced, with draft upstream reports
- [BENCHMARKS.md](BENCHMARKS.md): streaming speed against the reference, and why it grows linearly

## Using it

```rust
# #[global_allocator]
# static ALLOCATOR: test_alloc::Allocator = test_alloc::Allocator::with_cap(test_alloc::DEFAULT);
use std::sync::Arc;
use openui_lang::{Library, StreamParser, parse};

// The JSON Schema that `library.toJSONSchema()` produces on the web side.
let schema = serde_json::json!({"$defs": {
    "Stack": {"properties": {"children": {"type": "array"}}},
    "Text": {"properties": {"value": {"type": "string"}}, "required": ["value"]}
}});
let library = Arc::new(Library::from_json_schema(&schema));

// One-shot.
let result = parse("root = Stack([title])\ntitle = Text(\"Hello\")", &library, None);
assert_eq!(result.root.unwrap().type_name, "Stack");

// Streaming: a full result after every chunk, the unfinished parts marked partial.
// A push re-reads the statement still arriving, so push once a frame, not once a token.
let mut stream = StreamParser::new(library, None);
for chunk in ["root = Stack([ti", "tle])\ntitle = Te", "xt(\"Hello\")"] {
    let result = stream.push(chunk);
    println!("{}", result.to_json()); // the reference's JSON, byte for byte
}
```

`cargo doc -p openui-lang --open` has the rest, with examples for prompts, merging and serializing. The core grows its stack on demand and its results free their trees without recursion, so it runs, and its results drop, on any thread. Its limits on program size, result size, depth and the work evaluating state defaults may take are one `Limits` value with documented defaults, which an embedder may raise or lower. The result-size limit scales with the program (by default the larger of 64 KiB and 64 times its size, never above 8 MiB), so a result's amplification is bounded and serializing every push of a stream has a known cost. So does the work limit (by default the larger of a million steps and 1,000 per byte, never above 64 million), so a small program can't keep it busy. Every entry point takes it: parsing and streaming, merging, converting back to source, reading JSON and generating prompts.

Evaluation also has an optional portable memory allowance. It is **off by
default**: `Limits::DEFAULT.with_peak_memory(bytes)` enables it; session/native
`ParseLimits.peak_memory` and wasm `ParseLimits.peakMemory` carry the same optional
setting. These are conservative reservation bytes, retained for the whole
allowance, rather than process heap bytes. A cut sets `size_limited` and a cut
write changes no state. See [ADR 0011](docs/adr/0011-opt-in-portable-evaluation-memory.md)
for the weights and excluded paths. To size an allowance, profile the same
inputs and callbacks with `with_peak_memory(usize::MAX)` and read the reported
`EvaluationMemory.accounted_peak` from `evaluate_tree_with_memory`,
`EvaluationSession::memory`, or `ActionRun::memory`. Use at least that value,
including every resumed segment, from an uncut profile. The account is conservative and cumulative;
it is **not a heap multiplier**. Binding result records expose cut flags rather
than the account: profile through Rust, or bisect the smallest uncut allowance
for a fixed input. Reference preparation does not evaluate; setting
`referencePreparation.peakMemory` now refuses session creation with the typed
`LimitExceeded` error (since #74); earlier bindings silently ignored this setting.
Remove it from reference preparation and set it on evaluation instead.

| Limit | Default | Configuration |
| --- | --- | --- |
| Program text | 1 MiB | `with_program_size` |
| Result room | max(64 KiB, 64 × program), at most 8 MiB | `with_result_size`, or floor/amplification/ceiling |
| Evaluation work | max(1,000,000, 1,000 × input), at most 64,000,000 | `with_work` |
| Logical depth | 256 | `with_depth` |
| Accounted evaluation memory | **Unset** | `with_peak_memory` |

Parser conformance includes element-shaped dynamic flags, library names that shadow built-in calls, and inherited schema property names. Late-arriving aliases preserve diagnostic suppression when depth cuts are replayed. Object-valued prototype assignments remain a pinned divergence with main-compatible completed results. Alias-chain cost regressions count traversal steps and allocations at raised limits; see [TESTING.md](TESTING.md#parser-materialisation-regressions).

The command-line tool runs each part on files:

```bash
cargo run -p openui-lang -- parse conformance/schemas/text.json conformance/cases/hello-text.oui
cargo run -p openui-lang -- stream conformance/schemas/hand.json conformance/cases/hand/71-expression-forms.oui 7
cargo run -p openui-lang -- tokens conformance/cases/hand/67-lexer-number-forms.oui
cargo run -p openui-lang -- prompt conformance/prompts/library-tools-specs.json
cargo run --release -p openui-lang -- bench conformance/imported/schemas/bench.json conformance/imported/cases/bench/*.oui
```

## Live queries and mutations

The runtime's query manager evaluates a settled program against the Store,
caches query results, and runs readers when their query inputs arrive. In a
native or WebAssembly session, attach a tool provider to use these live results
in the evaluated tree. Supply `streaming` and any response bundle metadata on
draws so the session knows when to register new statements. During an edit,
the last settled registrations can continue to receive outcomes and refresh.
Without a provider, the evaluated tree uses the program's defaults and the
embedder's supplied reference values.

A session driver drains wanted calls with `takeQueryUpdate()`, performs them
with its tool provider, and reports their outcomes with `completeToolCall`.
The driver schedules the next refresh from the update's deadline and supplies
the clock with `advanceQueryClock`. Sessions can retry failed queries, pause
and resume queries, and detach the provider. A query `@Run` runs the query
again. A mutation `@Run` suspends its action plan, and the session returns the
successful continuation's host events in the next update. The JavaScript
package provides a driver for these operations.
[Session operations and driver APIs](docs/runtime-binding.md#driving-queries)

When passing a response bundle, include its flags, Cloud script names, and
revision. A blocked bundle ignores clicks and Retry. A streaming bare program
still accepts both. Draws expose `isQueryLoading` and a separate
`parserErrorJson` diagnostic for an invalid scripts section.

## Checking it

```bash
scripts/check.sh
```

That's formatting, clippy, the docs, and every test, doc examples included (this README's example too) and the binding's, then a build on Rust 1.88.0 when that toolchain is installed. It needs only Rust 1.88 or later: no Bun, no network. The reference's outputs are committed as goldens, so the tests compare against them directly. [TESTING.md](TESTING.md) explains what each test catches, how to add a case and how to read a failure.

## Working on it

These need [Bun](https://bun.sh) 1.4, which runs the vendored reference in `reference/`:

```bash
scripts/regen-golden.sh                  # recompute every golden from the reference
scripts/import-corpus.sh [<checkout>]    # re-import upstream programs and test calls, then regenerate
scripts/update-reference.sh <commit>     # vendor another upstream commit (full hash), then import
scripts/fuzz.sh --seed 1 --count 10000   # differential fuzzing; saves shrunk mismatches as cases
scripts/fuzz.sh --edits --seed 1 --count 10000   # the same for merging and serializing
scripts/bench.sh                         # streaming benchmarks, core against reference
scripts/hunt.sh --minutes 60             # fuzzing with a fresh seed and an upstream check; report in findings/
```

When a test fails, it prints the case, the streaming step and a diff against the reference (fetched live when Bun is there). Two switches rewrite generated files: `UPDATE_PENDING=1 cargo test -p openui-lang` rewrites the pending lists in `conformance/pending/` to the cases that fail now, and `UPDATE_REPORT=1 cargo test --test report` refreshes the counts in CONFORMANCE.md. Coverage-guided fuzz targets live in `fuzz/` and need nightly Rust and `cargo-fuzz`. `scripts/coverage.sh` measures line coverage over the offline suite and fails if a line no test runs isn't explained in [UNREACHED.md](crates/openui-lang/UNREACHED.md); it needs `cargo-llvm-cov`.

Runtime differential fuzzing (`scripts/fuzz.sh --runtime`) generates programs,
state and interactions, independently saves/reloads Rust state, and checks
small-limit cuts and evaluator boundaries with upstream byte controls. Children
run under a process-tree memory/deadline supervisor with parent-death cleanup,
detached pipe-holder failure detection, and one reference deadline retry. See
[TESTING.md](TESTING.md#runtime-differential-fuzzing) for replay and flag rules.

The Rust runtime uses one run-wide work allowance across action resumptions.
The core measures supplied program/action/reference input; resupply can raise
only the largest combined input floor. Prepared inputs cache setup work; `PreparedReferenceInput` and `SuppliedInput`
replace the removed `PreparedInput` API (see [CHANGELOG.md](CHANGELOG.md)).
Shared programs retain only a weak cache identity. Snapshot JSON omits undefined
state entries like the bindings. Serialized room is not a general peak-memory
bound; see [CONFORMANCE.md](CONFORMANCE.md) and [ADR 0008](docs/adr/0008-share-runtime-substitution-bodies.md).

## The native binding

`crates/openui-ffi` is a UniFFI binding of the core and its [runtime sessions](docs/runtime-binding.md): state, evaluated trees, binding markers, forms, action handles and mutation continuations. The session owns a worker thread; tree and event JSON come directly from the Rust runtime. The runtime Store enforces the session's result-size ceiling on individual values and total state. Its bindings generator runs from the workspace, so nothing is installed globally:

```bash
cargo run -p openui-ffi --features bindgen --bin uniffi-bindgen -- generate …
```

The Swift package that drew programs natively (OpenUINative), and the viewer and the chat app built on it, were removed on 2026-12-09, as the Kotlin library was before them; native drawing will be planned again later. The binding and its Rust tests stay.

## In the browser

`examples/next-compare/` is a Next.js page that streams one program into two copies of upstream's React renderer and react-ui library: one parses with upstream's lang-core, the other with this core compiled to WebAssembly (`crates/openui-wasm`). Only the parser differs. Under each pane it shows parser time, React commit time and long tasks. `npm run compare` there checks without a browser that both give the same result at every update. See [its README](examples/next-compare/README.md).

```sh
scripts/wasm.sh
cd examples/next-compare && npm ci && npm run compare && npm run build && npm start
```

## Layout

| Path | What's there |
|---|---|
| `crates/openui-lang/` | the crate: `src/` (one module per stage), `tests/`, the CLI in `src/bin/`, the differential fuzzer in `examples/fuzz/` |
| `crates/openui-ffi/` | the UniFFI binding for native apps, with the bindings generator |
| `conformance/` | the corpus (`manifest.json` and friends list every case), the goldens, quirks, and the hand-written and generated edit and prompt cases |
| `reference/` | the vendored reference (`lang-core/`, untouched) and the Bun scripts that run it: goldens, fuzz server, benchmarks, corpus import |
| `crates/openui-wasm/` | the WebAssembly binding (`scripts/wasm.sh` builds it into `target/wasm-pkg/`) |
| `examples/next-compare/` | the side-by-side page above |
| `scripts/` | the commands above |
| `fuzz/` | cargo-fuzz targets |
| `.scratch/` | the earlier specs, their tickets with notes on every decision, and the Dynamic News map; new work is tracked in [GitHub Issues](https://github.com/FireBird1998/openui-rs/issues). The glossary is [GLOSSARY.md](GLOSSARY.md) |
| `docs/` | decision records (`adr/`) and how agents use this repository (`agents/`) |

## License

MIT, see [LICENSE](LICENSE). The binding depends on UniFFI, which is under MPL-2.0. The vendored reference in `reference/lang-core/` and the programs imported from upstream in `conformance/imported/` are Thesys Inc.'s, also under MIT; their notice is kept beside them. lang-core's telemetry file carries code from ci-info (MIT); its notice is `reference/ci-info-LICENSE`.

Runtime sessions support declared host library functions through
`registerFunction`: a UniFFI `LibraryFunction` callback in a native host, or a
JavaScript function in the guarded wasm package. Arguments/results cross as
bounded JSON text; the Rust runtime owns validation, defaults and diagnostics.
Same-session callback reentry refuses without effects. Native callbacks run on
one ordinary-stack callback thread per session without a timeout; other threads
queue. The first registration queries live session admission before starting the thread; a failed
start returns `Worker` without changing the session and registration may retry.
Refused or failed handoffs release implementations on the fenced registering
caller. Callback transport failure revokes the session with a sticky typed `Worker` error;
disposal and final drop join both native threads. Hosts must return
without waiting for a thread that needs the same session. JavaScript callbacks
are synchronous too. See the [callback contract](docs/runtime-binding.md#host-library-functions)
for reentry, host responsibilities and action failure semantics.

Reference data is prepared once and reused in both bindings. An optional
`maxActionPathBytes` limit permits smaller retained handle paths without changing
default behavior. Element-shaped data can run built-in state writes; finished
custom-step JSON never grants custom authority (ADR 0004).

Runtime state and raw/prepared query receivers check depth only for the parts
consumed; shallow member and length reads do not walk a deep sibling. Whole-value
output still checks depth. Changed state values earn their own action-run input
credit across mutation resumes; unchanged consecutive scalar reads earn it once.
`Store::snapshot_json` omits undefined entries, matching the bindings. On persisted
re-initialization an omitted declared name takes its default (previous Rust
exports wrote null), and an undeclared undefined name disappears. See
[CONFORMANCE.md](CONFORMANCE.md) for the pinned compatibility changes.

Typed and data `@Each` templates share one substitution traversal and retain
existing work and room prices. Object keys matching the loop variable stay
literal in both forms. Explicit `BindingProps` limits recover the full escaped
name charge when a pair is removed; repeated insert/remove cycles retain no
charge for removed names. Same-session core `with_scope` re-entry shares
the suspended owner's work and cut flags; `reentry_accounting` pins its charges.

Runtime differential fuzzing is part of the existing fuzzer:
`scripts/fuzz.sh --runtime --seconds 60 --seed 40 --findings target/runtime-hunt --no-save`.
It compares generated state and interaction sequences with the pinned reference
runtime, in children bounded for time, memory and output. Cached Bun dependencies
are required; nothing is installed. See [TESTING.md](TESTING.md#runtime-differential-fuzzing)
for replay, triage and coverage, and the maintainer-started
`scripts/mutants.sh runtime --jobs 2` mutation run.
