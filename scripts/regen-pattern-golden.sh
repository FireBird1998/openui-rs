#!/usr/bin/env bash
# Regenerate conformance/pattern-golden.tsv, the pattern rule's differential
# golden (#271): `new RegExp(pattern).test(value)` recorded from Bun
# (JavaScriptCore) and Node (V8). Needs both on PATH; installs nothing and
# needs no packages. The golden is replaced only once both engines succeed.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
command -v bun > /dev/null || { echo "regen-pattern-golden.sh: Bun isn't installed" >&2; exit 1; }
command -v node > /dev/null || { echo "regen-pattern-golden.sh: Node isn't installed" >&2; exit 1; }
mkdir -p "$ROOT/target"
work="$(mktemp -d "$ROOT/target/pattern-golden.XXXXXX")"
trap 'rm -rf "$work"' EXIT
script="$ROOT/reference/pattern-golden.mjs"
bun --no-install "$script" record > "$work/jsc.json"
node "$script" record > "$work/v8.json"
bun --no-install "$script" merge "$work/jsc.json" "$work/v8.json" > "$work/golden.tsv"
mv "$work/golden.tsv" "$ROOT/conformance/pattern-golden.tsv"
head -4 "$ROOT/conformance/pattern-golden.tsv" | cut -c1-400
