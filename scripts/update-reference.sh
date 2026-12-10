#!/usr/bin/env bash
# Vendor the reference parser (@openuidev/lang-core source) at an upstream commit.
#
#   scripts/update-reference.sh <commit> [<local thesysdev/openui checkout>]
#
# With a local checkout any commit name works; from GitHub it must be the full
# 40-character hash. Afterwards run scripts/import-corpus.sh and
# scripts/regen-golden.sh.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/upstream.sh"
PKG="packages/lang-core"
DEST="$ROOT/reference/lang-core"

commit="${1:?usage: update-reference.sh <commit> [<local openui checkout>]}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
full="$(fetch_upstream "$commit" "$tmp" "${2:-}" "$PKG" LICENSE pnpm-workspace.yaml)"

rm -rf "$DEST"
mkdir -p "$DEST"
cp -R "$tmp/$PKG/src" "$DEST/src"
# Upstream's MIT notice travels with its code.
cp "$tmp/LICENSE" "$DEST/LICENSE"
cp "$tmp/$PKG/package.json" "$DEST/package.json.upstream"
version="$(sed -n 's/^  "version": "\(.*\)",$/\1/p' "$DEST/package.json.upstream")"

# The record's first block is lang-core's pin and is rewritten. The blocks after
# it (the renderer's and the library's pins) are kept as they are. The date is
# when the pin moved to this commit, so vendoring the same commit again keeps it.
record="$ROOT/reference/UPSTREAM"
first="" rest=""
if [[ -f "$record" ]]; then
  first="$(awk '/^$/ { exit } { print }' "$record")"
  rest="$(awk 'kept { print } /^$/ { kept = 1 }' "$record")"
fi
vendored="$(date +%Y-%m-%d)"
if [[ "$(sed -n 's/^commit: //p' <<< "$first")" == "$full" ]]; then
  vendored="$(sed -n 's/^vendored: //p' <<< "$first")"
  vendored="${vendored:-$(date +%Y-%m-%d)}"
fi
{
  cat <<META
repository: $UPSTREAM_URL
commit: $full
package: @openuidev/lang-core $version
path: $PKG/src
vendored: $vendored
META
  if [[ -n "$rest" ]]; then
    printf '\n%s\n' "$rest"
  fi
} > "$record"
echo "Vendored @openuidev/lang-core $version at ${full:0:12} into reference/lang-core"

# Packages the new source imports that reference/package.json doesn't list.
python3 -I "$ROOT/scripts/hunt.py" packages "$DEST" "$tmp/pnpm-workspace.yaml" "$ROOT/reference/package.json" |
  python3 -I -c '
import json, sys
wanted = json.load(sys.stdin)["dependencies"]
have = json.load(open(sys.argv[1])).get("dependencies", {})
for name, version in wanted.items():
    if name not in have:
        print(f"reference/package.json lacks {name}, which lang-core imports: (cd reference && bun add \"{name}@{version}\")")
' "$ROOT/reference/package.json"
