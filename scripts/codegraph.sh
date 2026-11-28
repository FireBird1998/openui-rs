#!/bin/sh
# Makes this checkout's CodeGraph index current: builds it in a fresh clone,
# brings it up to date otherwise. The index lives in .codegraph/, which
# ignores itself, so git stays clean. See docs/agents/codegraph.md.
#
# Exits 0 without an index where CodeGraph is not installed: the index is a
# help for reading code, never a requirement of a build or a test.
set -eu

cd "$(git -C "$(dirname "$0")" rev-parse --show-toplevel)"

if ! command -v codegraph >/dev/null 2>&1; then
    echo "codegraph.sh: CodeGraph is not installed here; use grep and file reads instead." >&2
    exit 0
fi

if [ -f .codegraph/codegraph.db ]; then
    codegraph sync >/dev/null
else
    codegraph init --yes --local-only >/dev/null
fi
codegraph status | grep -E 'Files:|Index is'
