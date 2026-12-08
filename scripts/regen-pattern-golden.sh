#!/usr/bin/env bash
# Regenerate the pattern rule's differential goldens: `new RegExp(pattern).test(value)`
# recorded from Bun (JavaScriptCore) and Node (V8). conformance/pattern-golden.tsv
# (#271) comes from reference/pattern-golden.mjs; conformance/pattern-golden-counted.tsv
# (#272), the counted matcher's rows, from scripts/pattern-golden-counted.mjs.
# Needs both engines on PATH; installs nothing and needs no packages. The
# goldens are replaced only once both engines succeed on both.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
command -v bun > /dev/null || { echo "regen-pattern-golden.sh: Bun isn't installed" >&2; exit 1; }
command -v node > /dev/null || { echo "regen-pattern-golden.sh: Node isn't installed" >&2; exit 1; }
mkdir -p "$ROOT/target"
work="$(mktemp -d "$ROOT/target/pattern-golden.XXXXXX")"
trap 'rm -rf "$work"' EXIT
record() {
  local script="$1" name="$2"
  bun --no-install "$script" record > "$work/$name-jsc.json"
  node "$script" record > "$work/$name-v8.json"
  bun --no-install "$script" merge "$work/$name-jsc.json" "$work/$name-v8.json" > "$work/$name.tsv"
}
record "$ROOT/reference/pattern-golden.mjs" pattern-golden
record "$ROOT/scripts/pattern-golden-counted.mjs" pattern-golden-counted
for name in pattern-golden pattern-golden-counted; do
  mv "$work/$name.tsv" "$ROOT/conformance/$name.tsv"
  head -4 "$ROOT/conformance/$name.tsv" | cut -c1-400
done
