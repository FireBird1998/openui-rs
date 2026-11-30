#!/usr/bin/env python3
"""CHANGELOG.md's "## Unreleased" list, assembled from one fragment per entry (#455).

    scripts/changelog.py --check       # exit 1 if CHANGELOG.md is not what changes/ says
    scripts/changelog.py --write       # take every fragment into CHANGELOG.md
    scripts/changelog.py --self-test   # the script's own tests, in a temporary tree
    scripts/changelog.py --root DIR --check|--write   # another checkout

A ticket's pull request adds a fragment under `changes/` and touches neither
CHANGELOG.md nor `changes/order.txt`, so two pull requests never conflict
there. `--write` is run on its own, in a pull request that only takes the
waiting fragments in, or at a release (docs/agents/changelog.md).

Fragments
  `changes/<ticket>.md` holds one list entry, as it reads in CHANGELOG.md: a
  first line starting with "- ", then lines indented by at least two spaces,
  no blank line, no heading, ending in one newline. It mentions `#<ticket>`.
  A ticket's second and later entries are `changes/<ticket>-2.md`,
  `changes/<ticket>-3.md`, and so on, with no gap.

Order
  `changes/order.txt` lists the fragments CHANGELOG.md's Unreleased list holds,
  in its order, and a blank line in it is a blank line there. A fragment it
  doesn't list is waiting: `--check` accepts it once it is well formed, and
  `--write` puts the waiting fragments above the others, the highest ticket
  first (the list reads newest first) and a ticket's entries in their numbered
  order, each followed by a blank line, then lists them in `changes/order.txt`.

`--check` fails, naming the file, on a malformed fragment, a duplicate entry or
a bad `changes/order.txt` line, and fails when CHANGELOG.md's Unreleased list
is not the listed fragments, assembled. Everything above "## Unreleased", and
from the next "## " heading on (the released sections), is kept byte for byte.
"""
import difflib
import os
import re
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CHANGES = "changes"
ORDER = "order.txt"
UNRELEASED = "## Unreleased"
ORDER_HEADER = (
    "# The fragments CHANGELOG.md's Unreleased list holds, in its order. A blank\n"
    "# line here is a blank line there. scripts/changelog.py --write keeps this\n"
    "# file: a ticket's pull request adds its fragment and leaves this file and\n"
    "# CHANGELOG.md alone (docs/agents/changelog.md).\n"
)

NAME = re.compile(r"([1-9][0-9]*)(?:-([1-9][0-9]*))?\.md")
HEADING = re.compile(r"\s*#{1,6}(\s|$)")


class ChangelogError(Exception):
    """One or more problems, each a line naming its file."""

    def __init__(self, problems):
        self.problems = sorted(problems)
        super().__init__("\n".join(self.problems))


def parse_name(name):
    """(ticket, n) for a fragment's file name, or None if it is not one."""
    m = NAME.fullmatch(name)
    if not m:
        return None
    n = int(m.group(2)) if m.group(2) else 1
    if m.group(2) and n < 2:
        return None
    return int(m.group(1)), n


def fragment_problems(path, ticket, text):
    """What is wrong with one fragment's text, as messages naming `path`."""
    if text.strip() == "":
        return [f"{path}: empty"]
    if "\r" in text:
        return [f"{path}: carriage return in the text; use LF line endings"]
    problems = []
    lines = text.split("\n")
    if not text.endswith("\n"):
        problems.append(f"{path}: does not end with a newline")
    else:
        lines.pop()
        if lines and lines[-1] == "":
            problems.append(f"{path}: ends with a blank line")
            while lines and lines[-1] == "":
                lines.pop()
    for i, line in enumerate(lines, 1):
        if HEADING.match(line):
            problems.append(f"{path}: unexpected heading on line {i}: {line.strip()!r}")
        elif i == 1:
            if not line.startswith("- "):
                problems.append(f"{path}: line 1 does not start a list entry with '- '")
        elif line == "":
            problems.append(f"{path}: blank line {i} inside the entry")
        elif line.startswith("- "):
            problems.append(
                f"{path}: a second entry starts on line {i}; "
                f"give it a fragment of its own, {ticket}-<n>.md"
            )
        elif not line.startswith("  "):
            problems.append(f"{path}: line {i} is not indented under the entry")
    if not re.search(rf"#{ticket}(?![0-9])", text):
        problems.append(f"{path}: no ticket number; the entry never mentions #{ticket}")
    return problems


def read_order(text, names):
    """`changes/order.txt` as [(name, blank_line_before)]."""
    path = f"{CHANGES}/{ORDER}"
    problems = []
    order = []
    seen = set()
    blank = False
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    for i, raw in enumerate(lines, 1):
        line = raw.strip()
        if line.startswith("#"):
            if order:
                problems.append(f"{path}: comment on line {i} after the first fragment")
            continue
        if line == "":
            if order and blank:
                problems.append(f"{path}: two blank lines in a row at line {i}")
            blank = bool(order)
            continue
        if parse_name(line) is None:
            problems.append(f"{path}: line {i}, {line!r}, is not a fragment name")
        elif line in seen:
            problems.append(f"{path}: duplicate: {line} is listed twice")
        elif line not in names:
            problems.append(f"{path}: line {i} lists {line}, which is not in {CHANGES}/")
        else:
            order.append((line, blank))
            seen.add(line)
        blank = False
    if blank:
        problems.append(f"{path}: ends with a blank line")
    if problems:
        raise ChangelogError(problems)
    return order


def load(root):
    """(fragments {name: (ticket, n, text)}, listed [(name, blank_before)], waiting [name])."""
    folder = os.path.join(root, CHANGES)
    files = sorted(os.listdir(folder)) if os.path.isdir(folder) else []
    problems = []
    fragments = {}
    order_text = ""
    for name in files:
        path = f"{CHANGES}/{name}"
        full = os.path.join(folder, name)
        if name == ORDER:
            with open(full, encoding="utf-8") as f:
                order_text = f.read()
            continue
        parsed = parse_name(name)
        if parsed is None:
            problems.append(
                f"{path}: wrong name; a fragment is <ticket>.md, or <ticket>-<n>.md "
                f"for a ticket's n-th entry (n from 2), with no leading zero"
            )
            continue
        if not os.path.isfile(full):
            problems.append(f"{path}: not a file")
            continue
        with open(full, "rb") as f:
            data = f.read()
        try:
            text = data.decode("utf-8")
        except UnicodeDecodeError:
            problems.append(f"{path}: not UTF-8")
            continue
        ticket, n = parsed
        problems += fragment_problems(path, ticket, text)
        fragments[name] = (ticket, n, text)
    for name, (ticket, n, _) in fragments.items():
        if n > 1:
            before = f"{ticket}.md" if n == 2 else f"{ticket}-{n - 1}.md"
            if before not in fragments:
                problems.append(f"{CHANGES}/{name}: no {before} before it")
    by_text = {}
    for name in sorted(fragments, key=lambda k: fragments[k][:2]):
        text = fragments[name][2]
        if text in by_text:
            problems.append(
                f"{CHANGES}/{name}: duplicate: the same entry as {CHANGES}/{by_text[text]}"
            )
        else:
            by_text[text] = name
    if problems:
        raise ChangelogError(problems)
    listed = read_order(order_text, set(fragments))
    names = {name for name, _ in listed}
    waiting = sorted(
        (name for name in fragments if name not in names),
        key=lambda k: (-fragments[k][0], fragments[k][1]),
    )
    return fragments, listed, waiting


def take_in(listed, waiting):
    """The order after --write: the waiting fragments above the listed ones."""
    out = [(name, True) for name in waiting]
    if listed:
        out.append((listed[0][0], True))
        out += listed[1:]
    if out:
        out[0] = (out[0][0], False)
    return out


def body(fragments, order):
    """The Unreleased list's text for `order`."""
    return "".join(("\n" if blank else "") + fragments[name][2] for name, blank in order)


def order_file(order):
    """`changes/order.txt`'s text for `order`."""
    names = "".join(("\n" if blank else "") + name + "\n" for name, blank in order)
    return ORDER_HEADER + ("\n" + names if names else "")


def split_changelog(text):
    """(through the Unreleased heading line, the released sections or "")."""
    lines = text.splitlines(keepends=True)
    for i, line in enumerate(lines):
        if line.rstrip("\n") == UNRELEASED:
            head = "".join(lines[: i + 1])
            if not head.endswith("\n"):
                head += "\n"
            for j in range(i + 1, len(lines)):
                if lines[j].startswith("## "):
                    return head, "".join(lines[j:])
            return head, ""
    raise ChangelogError([f"CHANGELOG.md: no {UNRELEASED!r} heading line"])


def assemble(changelog, unreleased):
    head, tail = split_changelog(changelog)
    return head + ("\n" + unreleased if unreleased else "") + ("\n" + tail if tail else "")


def run(root, mode):
    """--check or --write against `root`; returns the exit status."""
    path = os.path.join(root, "CHANGELOG.md")
    try:
        with open(path, encoding="utf-8", newline="") as f:
            current = f.read()
        fragments, listed, waiting = load(root)
        order = take_in(listed, waiting) if mode == "--write" else listed
        wanted = assemble(current, body(fragments, order))
    except ChangelogError as e:
        for p in e.problems:
            print(f"changelog: {p}", file=sys.stderr)
        return 1
    if mode == "--write":
        if wanted != current:
            with open(path, "w", encoding="utf-8", newline="") as f:
                f.write(wanted)
        if waiting or not os.path.exists(os.path.join(root, CHANGES, ORDER)):
            os.makedirs(os.path.join(root, CHANGES), exist_ok=True)
            with open(os.path.join(root, CHANGES, ORDER), "w", encoding="utf-8", newline="") as f:
                f.write(order_file(order))
        took = ", ".join(waiting) if waiting else "nothing waiting"
        print(f"changelog: CHANGELOG.md holds every fragment ({took} taken in)")
        return 0
    if wanted == current:
        note = f": {', '.join(waiting)}" if waiting else ""
        print(f"changelog: CHANGELOG.md matches {CHANGES}/{ORDER}; "
              f"{len(waiting)} fragment(s) waiting for --write, not yet in CHANGELOG.md{note}")
        return 0
    diff = list(
        difflib.unified_diff(
            current.splitlines(keepends=True),
            wanted.splitlines(keepends=True),
            "CHANGELOG.md (as committed)",
            f"CHANGELOG.md (from {CHANGES}/{ORDER})",
        )
    )
    sys.stderr.writelines(diff[:80])
    if len(diff) > 80:
        print(f"... {len(diff) - 80} more diff lines", file=sys.stderr)
    print(
        f"changelog: CHANGELOG.md's Unreleased list is not the fragments {CHANGES}/{ORDER} "
        f"lists. Change an entry in its fragment, never in CHANGELOG.md, then run "
        f"scripts/changelog.py --write (docs/agents/changelog.md)",
        file=sys.stderr,
    )
    return 1


# ---------------------------------------------------------------------------
# Self-test


def self_test():
    failures = []

    def tree(root, fragments, order=None, changelog=None):
        os.makedirs(os.path.join(root, CHANGES), exist_ok=True)
        for name, text in fragments.items():
            with open(os.path.join(root, CHANGES, name), "w", encoding="utf-8", newline="") as f:
                f.write(text)
        if order is not None:
            with open(os.path.join(root, CHANGES, ORDER), "w", encoding="utf-8") as f:
                f.write(order)
        if changelog is not None:
            with open(os.path.join(root, "CHANGELOG.md"), "w", encoding="utf-8", newline="") as f:
                f.write(changelog)

    def read(root, *path):
        with open(os.path.join(root, *path), encoding="utf-8", newline="") as f:
            return f.read()

    def refused(root, *needles):
        """load(root) must fail with a problem naming every needle."""
        try:
            load(root)
        except ChangelogError as e:
            text = "\n".join(e.problems)
            for needle in needles:
                assert needle in text, f"wanted {needle!r} among the problems, got:\n{text}"
            return
        raise AssertionError(f"accepted; wanted a refusal naming {needles}")

    def script(root, mode):
        r = subprocess.run(
            [sys.executable, "-I", os.path.abspath(__file__), "--root", root, mode],
            capture_output=True,
            text=True,
        )
        return r.returncode, r.stdout + r.stderr

    head = "# Changelog\n\nSome words.\n\n## Unreleased\n"
    released = "## 0.1.0\n\n- Released, kept as is (#1).\n\n\n- Odd spacing kept (#2).\n"
    a = "- Entry a (#40).\n  More of a.\n"
    b = "- Entry b, two lines (#7).\n  Continued, with #40 named.\n"
    c = "- Entry c (#12).\n"
    c2 = "- Entry c again (#12).\n"
    low = "- New, lower ticket (#300).\n"
    high = "- New, higher ticket (#455).\n"
    high2 = "- Second entry of the higher ticket (#455).\n"

    def assembling(root):
        # --write puts the waiting fragments above the listed ones, highest
        # ticket first and a ticket's entries in order, lists them in
        # order.txt, and keeps the head and the released section.
        tree(
            root,
            {"40.md": a, "7.md": b, "300.md": low, "455.md": high, "455-2.md": high2},
            order=ORDER_HEADER + "\n40.md\n7.md\n",
            changelog=head + "\n" + a + b + "\n" + released,
        )
        status, out = script(root, "--write")
        assert status == 0, f"--write failed:\n{out}"
        got = read(root, "CHANGELOG.md")
        want_log = head + "\n" + high + "\n" + high2 + "\n" + low + "\n" + a + b + "\n" + released
        assert got == want_log, f"--write wrote\n{got!r}\nwanted\n{want_log!r}"
        got = read(root, CHANGES, ORDER)
        want = ORDER_HEADER + "\n455.md\n\n455-2.md\n\n300.md\n\n40.md\n7.md\n"
        assert got == want, f"--write wrote order.txt\n{got!r}\nwanted\n{want!r}"
        status, out = script(root, "--check")
        assert status == 0, f"--check failed after --write:\n{out}"
        status, out = script(root, "--write")
        assert status == 0 and read(root, "CHANGELOG.md") == want_log, f"a second --write changed it:\n{out}"
        # No fragments at all: an empty Unreleased list, the rest kept.
        empty = os.path.join(root, "empty")
        tree(empty, {}, changelog=head + "\n- stale (#9).\n\n" + released)
        status, out = script(empty, "--write")
        assert status == 0 and read(empty, "CHANGELOG.md") == head + "\n" + released, f"with no fragments:\n{out}"
        tree(empty, {}, changelog=head)
        status, out = script(empty, "--check")
        assert status == 0, f"an empty list with no fragments failed --check:\n{out}"

    def order_kept(root):
        # The listed order and its blank lines are kept, though they follow no
        # ticket order, and stay so when waiting fragments are taken in above.
        tree(
            root,
            {"40.md": a, "7.md": b, "12.md": c, "12-2.md": c2},
            order="12-2.md\n40.md\n\n7.md\n12.md\n",
        )
        fragments, listed, waiting = load(root)
        got = body(fragments, listed)
        want = c2 + a + "\n" + b + c
        assert got == want, f"assembled\n{got!r}\nwanted\n{want!r}"
        assert waiting == [], f"waiting: {waiting}"
        tree(root, {"300.md": low, "455.md": high})
        fragments, listed, waiting = load(root)
        got = body(fragments, take_in(listed, waiting))
        want = high + "\n" + low + "\n" + c2 + a + "\n" + b + c
        assert got == want, f"taken in\n{got!r}\nwanted\n{want!r}"

    def malformed_refused(root):
        bad = {
            "empty": [("12.md", ""), ("13.md", "\n  \n")],
            "wrong name": [
                ("abc.md", c), ("012.md", c), ("12-1.md", c), ("12.txt", c),
                ("12-02.md", c), ("12.md.orig", c),
            ],
            "unexpected heading": [
                ("12.md", "## Heading (#12)\n"),
                ("12.md", "- Entry (#12).\n  ### Sub\n"),
            ],
            "no ticket number": [("12.md", "- Entry about #120 (#13).\n")],
            "second entry": [("12.md", "- One (#12).\n- Two (#12).\n")],
            "not indented": [("12.md", "- One (#12).\nflush left\n")],
            "inside the entry": [("12.md", "- One (#12).\n\n  Two.\n")],
            "ends with a blank line": [("12.md", "- One (#12).\n\n")],
            "does not end with a newline": [("12.md", "- One (#12).")],
            "line 1 does not start": [("12.md", "Entry (#12).\n")],
            "carriage return": [("12.md", "- One (#12).\r\n")],
        }
        for i, (needle, files) in enumerate(bad.items()):
            for j, (name, text) in enumerate(files):
                sub = os.path.join(root, f"{i}-{j}")
                tree(sub, {name: text, "40.md": a})
                refused(sub, f"{CHANGES}/{name}", needle)
        # A ticket's later entries need the ones before them.
        sub = os.path.join(root, "gap")
        tree(sub, {"12.md": c, "12-3.md": c2})
        refused(sub, f"{CHANGES}/12-3.md", "no 12-2.md before it")
        sub = os.path.join(root, "no-first")
        tree(sub, {"12-2.md": c2})
        refused(sub, f"{CHANGES}/12-2.md", "no 12.md before it")
        # A fragment that is a folder, and an order.txt naming a missing or
        # mistyped fragment.
        sub = os.path.join(root, "folder")
        tree(sub, {"40.md": a})
        os.makedirs(os.path.join(sub, CHANGES, "41.md"))
        refused(sub, f"{CHANGES}/41.md", "not a file")
        sub = os.path.join(root, "missing")
        tree(sub, {"40.md": a}, order="40.md\n7.md\n")
        refused(sub, f"{CHANGES}/{ORDER}", "7.md, which is not in")
        sub = os.path.join(root, "notname")
        tree(sub, {"40.md": a}, order="40.md\nforty.md\n")
        refused(sub, f"{CHANGES}/{ORDER}", "is not a fragment name")
        sub = os.path.join(root, "twoblank")
        tree(sub, {"40.md": a, "7.md": b}, order="40.md\n\n\n7.md\n")
        refused(sub, f"{CHANGES}/{ORDER}", "two blank lines")
        # And a good tree loads, so the refusals above are the faults'.
        sub = os.path.join(root, "good")
        tree(sub, {"40.md": a, "12.md": c, "12-2.md": c2})
        load(sub)

    def duplicate_refused(root):
        sub = os.path.join(root, "same-entry")
        tree(sub, {"40.md": a, "41.md": a.replace("#40", "#41") + "  Named #40.\n"})
        load(sub)  # different text: fine
        tree(sub, {"40-2.md": a})
        refused(sub, f"{CHANGES}/40-2.md", "duplicate", f"{CHANGES}/40.md")
        sub = os.path.join(root, "listed-twice")
        tree(sub, {"40.md": a, "7.md": b}, order="40.md\n7.md\n40.md\n")
        refused(sub, f"{CHANGES}/{ORDER}", "duplicate", "40.md is listed twice")

    def check_detects_drift(root):
        listed = head + "\n" + a + "\n" + b + "\n" + released
        tree(root, {"40.md": a, "7.md": b}, order="40.md\n\n7.md\n", changelog=listed)
        status, out = script(root, "--check")
        assert status == 0, f"--check failed on a matching tree:\n{out}"
        # A hand edit to the list is drift.
        tree(root, {}, changelog=listed.replace("Entry a", "Entry A"))
        status, out = script(root, "--check")
        assert status == 1 and "Entry A" in out, f"--check missed a hand edit:\n{out}"
        # An entry added by hand is drift.
        tree(root, {}, changelog=listed.replace("## Unreleased\n\n", "## Unreleased\n\n" + high + "\n"))
        status, out = script(root, "--check")
        assert status == 1, f"--check missed an entry added by hand:\n{out}"
        # A listed fragment edited without --write is drift.
        tree(root, {"7.md": b.replace("two lines", "2 lines")}, changelog=listed)
        status, out = script(root, "--check")
        assert status == 1 and "2 lines" in out, f"--check missed an edited fragment:\n{out}"
        tree(root, {"7.md": b})
        # A lost blank line is drift.
        tree(root, {}, changelog=listed.replace(a + "\n" + b, a + b))
        status, out = script(root, "--check")
        assert status == 1, f"--check missed a lost blank line:\n{out}"
        # A waiting fragment is not drift: a ticket's pull request adds only it.
        tree(root, {"455.md": high}, changelog=listed)
        status, out = script(root, "--check")
        assert status == 0 and "455.md" in out, f"--check refused a waiting fragment:\n{out}"
        assert "1 fragment(s) waiting" in out, f"--check did not count the waiting fragment:\n{out}"
        # A malformed fragment fails --check and --write, naming the file,
        # and --write then leaves both files alone.
        tree(root, {"456.md": ""})
        for mode in ("--check", "--write"):
            status, out = script(root, mode)
            assert status == 1 and f"{CHANGES}/456.md: empty" in out, f"{mode} with an empty fragment:\n{out}"
        assert read(root, "CHANGELOG.md") == listed, "--write changed CHANGELOG.md despite a malformed fragment"
        assert read(root, CHANGES, ORDER) == "40.md\n\n7.md\n", "--write changed order.txt despite a malformed fragment"

    cases = [
        ("assembly", assembling),
        ("order kept", order_kept),
        ("malformed fragment refused", malformed_refused),
        ("duplicate refused", duplicate_refused),
        ("--check detects drift", check_detects_drift),
    ]
    for name, fn in cases:
        with tempfile.TemporaryDirectory(prefix="changelog-self-test-") as root:
            try:
                fn(root)
            except AssertionError as e:
                failures.append(f"{name}: {e}")
    if failures:
        for f in failures:
            print(f"changelog self-test FAILED: {f}", file=sys.stderr)
        return 1
    print(f"changelog self-test: {len(cases)} cases pass")
    return 0


def main():
    args = sys.argv[1:]
    root = ROOT
    if len(args) == 3 and args[0] == "--root":
        root, args = args[1], args[2:]
    if args == ["--self-test"]:
        return self_test()
    if args in (["--check"], ["--write"]):
        return run(root, args[0])
    sys.exit(__doc__)


if __name__ == "__main__":
    sys.exit(main())
