#!/usr/bin/env python3
"""Which test suites a set of changed files needs (TESTING.md, "On GitHub").

    git diff --name-only origin/main...HEAD | scripts/ci-areas.py
    scripts/ci-areas.py --all          # every suite: what main runs
    scripts/ci-areas.py --self-test

Prints three lines, `rust=`, `swift=` and `kotlin=`, each true or false:

  rust    scripts/check.sh: the Rust workspace, conformance and WebAssembly
  swift   scripts/check-viewer.sh: the Swift packages, the viewer, the chat app and the gallery
  kotlin  scripts/kotlin-check.sh: the Kotlin library, on the JVM and on a device

The core is under everything, so a change to it runs all three. A path this
script doesn't know also runs all three: a new folder is tested in full until
someone says here which suite covers it.
"""
import sys

ALL = frozenset({"rust", "swift", "kotlin"})

# The Rust core and what its tests read. Both bindings build on it.
CORE = ("crates/", "conformance/", "fuzz/", "reference/", ".cargo/", "Cargo.toml", "Cargo.lock")

SWIFT = (
    "swift/", "tools/",
    "scripts/check-viewer.sh", "scripts/check-swift-tests.py", "scripts/test-check-swift-tests.py",
    "scripts/viewer.sh", "scripts/viewer-timing.sh", "scripts/swift-binding.sh",
    "scripts/check-chat-linkage.py", "scripts/chat.sh", "scripts/gallery.sh", "scripts/lucide-artwork.mjs",
)

KOTLIN = (
    "kotlin/", "android-demo/",
    "scripts/kotlin-check.sh", "scripts/kotlin-binding.py",
    "scripts/android-demo.sh", "scripts/android-test.sh",
)

# Rust tests assert that these two say what the code does, so a change to
# either runs the Rust suite, and nothing else.
RUST_READS = ("CONFORMANCE.md", "README.md")

# Read by no suite. (The changes job checks changes/ on every run.)
NONE = (
    "docs/", ".scratch/", ".claude/", ".gitignore", "LICENSE", "AGENTS.md", "BENCHMARKS.md",
    "CHANGELOG.md", "changes/", "GLOSSARY.md", "TESTING.md", "scripts/codegraph.sh",
)


def under(path, entries):
    return any(path.startswith(e) if e.endswith("/") else path == e for e in entries)


def suites(path):
    if under(path, SWIFT):
        return {"swift"}
    if under(path, KOTLIN):
        return {"kotlin"}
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
        (["swift/OpenUINative/Sources/OpenUINative/Live.swift", "CHANGELOG.md"], {"swift"}),
        (["changes/455.md", "changes/order.txt", "CHANGELOG.md"], set()),
        (["swift/x.swift", "changes/455.md"], {"swift"}),
        (["scripts/changelog.py"], set(ALL)),
        (["changesx/file"], set(ALL)),
        (["tools/chat/Package.swift"], {"swift"}),
        (["scripts/gallery.sh", "TESTING.md"], {"swift"}),
        (["kotlin/OpenUICompose/build.gradle.kts", "TESTING.md"], {"kotlin"}),
        (["android-demo/app/build.gradle.kts"], {"kotlin"}),
        (["swift/x.swift", "kotlin/y.kt"], {"swift", "kotlin"}),
        (["swift/x.swift", "CONFORMANCE.md"], {"swift", "rust"}),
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
        (["swiftly"], set(ALL)),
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
    for suite in ("rust", "swift", "kotlin"):
        print(f"{suite}={'true' if suite in chosen else 'false'}")


if __name__ == "__main__":
    main()
