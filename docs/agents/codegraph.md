# CodeGraph

CodeGraph is an index of this repository's symbols and the calls between them, across Rust, Swift, Kotlin and TypeScript. One query returns what a grep-then-read loop returns in ten: the current, line-numbered source of the symbols you named, who calls them, and what depends on them. Source it prints is read from disk on that call, so treat it as a file you have read.

## Start of work

Run `scripts/codegraph.sh` once in a checkout before reading code, and again after a rebase or a pull. It takes about five seconds. In a fresh clone it builds the index; otherwise it brings it up to date. Each checkout has its own index.

## Which query

| You want | Run |
| --- | --- |
| How an area works, or where something lives | `codegraph explore "<symbol names or a question>"` |
| One symbol's source with its callers and callees | `codegraph node <symbol>` |
| Every caller, before changing a signature | `codegraph callers <symbol>` |
| Everything a change to a symbol reaches | `codegraph impact <symbol>` (add `--file <path>` when several definitions share the name) |
| Every type behind a trait, protocol or interface | `codegraph implementations <name>` |
| The test files your edits can reach | `git diff --name-only main \| codegraph affected --stdin --quiet` |

Name real symbols in `explore`: `explore "replace_program_with_response StateEntries"` beats a sentence about them.

## What the answers are worth

- **Calls across the binding boundary are missing.** A Swift or Kotlin call into the generated UniFFI binding does not link to the Rust function behind it. Follow that hop by name: query the Rust symbol separately.
- **`affected` and `impact` are a floor, never the list.** Use them to pick the first tests to run and the call sites to read. The ticket's gate still runs in full, and a public symbol is still checked with a text search across `crates/`, `swift/`, `kotlin/`, `tools/` and `examples/` before it changes.
- **Text that is not a symbol is not indexed**: golden files, recorded streams, issue text, CONFORMANCE and QUIRKS wording, shell scripts. Search those with `grep`.
- **After your own edits** the printed source is current, but call links are as of the last `scripts/codegraph.sh`. Rerun it when you have added or renamed symbols and want their callers.
- **A report cites what you read.** Give `file:line` from the source itself, as always.
