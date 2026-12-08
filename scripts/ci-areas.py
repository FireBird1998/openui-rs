#!/usr/bin/env python3
"""Which test suites a set of changed files needs (TESTING.md, "On GitHub").

    git diff --name-only origin/main...HEAD | scripts/ci-areas.py
    scripts/ci-areas.py --all          # every suite: what main runs
    scripts/ci-areas.py --self-test

Prints one line, `rust=`, true or false:

  rust    scripts/check.sh: the Rust workspace, conformance and WebAssembly

A path this script doesn't know runs it: a new folder is tested in full
until someone says here which suite covers it.
"""
import sys

ALL = frozenset({"rust"})

# Rust tests assert that these two say what the code does, so a change to
# either runs the Rust suite.
RUST_READS = ("CONFORMANCE.md", "README.md")

# Read by no test.
NONE = (
    "docs/", ".scratch/", ".claude/", ".gitignore", "LICENSE", "AGENTS.md", "BENCHMARKS.md",
    "CHANGELOG.md", "GLOSSARY.md", "TESTING.md", "scripts/codegraph.sh",
)


def under(path, entries):
    return any(path.startswith(e) if e.endswith("/") else path == e for e in entries)


def suites(path):
    if under(path, RUST_READS):
        return {"rust"}
    if under(path, NONE):
        return set()
    # The core, the workflows, the shared scripts, and anything unknown.
    return set(ALL)


def needed(paths):
    out = set()
    for path in paths:
        out |= suites(path)
    return out


def self_test():
    cases = [
        ([], set()),
        (["CHANGELOG.md", "TESTING.md", "docs/adr/0001.md"], set()),
        (["CONFORMANCE.md", "CHANGELOG.md"], {"rust"}),
        (["README.md"], {"rust"}),
        (["crates/openui-lang/src/lib.rs"], set(ALL)),
        (["Cargo.lock"], set(ALL)),
        (["conformance/golden/a.jsonl"], set(ALL)),
        ([".github/workflows/ci.yml"], set(ALL)),
        (["scripts/check.sh"], set(ALL)),
        (["scripts/ci-areas.py"], set(ALL)),
        (["scripts/check-runtime-binding-api.py"], set(ALL)),
        (["a-new-folder/file"], set(ALL)),
        (["docsx/file"], set(ALL)),
        (["swift/x.swift"], set(ALL)),
    ]
    for paths, want in cases:
        got = needed(paths)
        if got != want:
            sys.exit(f"ci-areas self-test: {paths} gave {sorted(got)}, wanted {sorted(want)}")
    print(f"ci-areas self-test: {len(cases)} cases pass")


def main():
    args = sys.argv[1:]
    if args == ["--self-test"]:
        return self_test()
    if args == ["--all"]:
        chosen = set(ALL)
    elif not args:
        chosen = needed(line.strip() for line in sys.stdin if line.strip())
    else:
        sys.exit(__doc__)
    for suite in ("rust",):
        print(f"{suite}={'true' if suite in chosen else 'false'}")


if __name__ == "__main__":
    main()
