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
  no blank or spaces-only line, no heading (a "#" line, or a line of "=" or
  "-" that would make the line above a heading), ending in one newline, and no
  line break but "\\n" (no CR, U+2028 and the like). It mentions `#<ticket>`.
  A ticket's second and later entries are `changes/<ticket>-2.md`,
  `changes/<ticket>-3.md`, and so on, with no gap.

Order
  `changes/order.txt` lists the fragments CHANGELOG.md's Unreleased list holds,
  in its order, and a blank line in it is a blank line there. It must exist;
  after a release it holds its comment only. A fragment it doesn't list is
  waiting: `--check` accepts it once it is well formed, and `--write` puts the
  waiting fragments above the others, the highest ticket first (the list reads
  newest first) and a ticket's entries in their numbered order, each followed
  by a blank line, then lists them in `changes/order.txt`. So a `12-2.md` added
  after `12.md` was assembled lands at the top, above `12.md`, like any new entry.

`--check` fails, naming the file, on a malformed fragment, a duplicate entry or
a bad `changes/order.txt` line, and fails when CHANGELOG.md's Unreleased list
is not the listed fragments, assembled. Everything above "## Unreleased", and
from the next "## " heading on (the released sections), is kept byte for byte.

Safety
  CHANGELOG.md, `changes/`, `changes/order.txt` and every fragment must be a
  regular file (a folder for `changes/`), never a symbolic link; the script
  opens nothing else. `--write` checks everything first, writes each new file
  next to the old one and renames it into place, so on any failure neither
  file changes and it exits 1.
"""
import difflib
import os
import re
import stat
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CHANGES = "changes"
ORDER = "order.txt"
LOG = "CHANGELOG.md"
UNRELEASED = "## Unreleased"
ORDER_HEADER = (
    "# The fragments CHANGELOG.md's Unreleased list holds, in its order. A blank\n"
    "# line here is a blank line there. scripts/changelog.py --write keeps this\n"
    "# file: a ticket's pull request adds its fragment and leaves this file and\n"
    "# CHANGELOG.md alone (docs/agents/changelog.md).\n"
)

# A fragment's name is short; a longer one is refused before int() sees it.
MAX_NAME = 32
NAME = re.compile(r"([1-9][0-9]*)(?:-([1-9][0-9]*))?\.md")
HEADING = re.compile(r"\s*#{1,6}(\s|$)")
# A line of "=" or "-" under a paragraph line makes it a Setext heading.
SETEXT = re.compile(r"\s*(=+|-+)\s*")
# Every character str.splitlines() breaks a line at, apart from "\n".
LINE_BREAKS = "\r\v\f\x1c\x1d\x1e\x85\u2028\u2029"


class ChangelogError(Exception):
    """One or more problems, each a line naming its file."""

    def __init__(self, problems):
        self.problems = sorted(problems)
        super().__init__("\n".join(self.problems))


def show(name):
    """A file name or order.txt line, cut short for a message."""
    return name if len(name) <= 40 else name[:40] + f"... ({len(name)} characters)"


def lines_of(text):
    """`text`'s lines, each with its "\\n", split at "\\n" only."""
    parts = text.split("\n")
    return [p + "\n" for p in parts[:-1]] + ([parts[-1]] if parts[-1] else [])


def parse_name(name):
    """(ticket, n) for a fragment's file name, or None if it is not one."""
    if len(name) > MAX_NAME:
        return None
    m = NAME.fullmatch(name)
    if not m:
        return None
    n = int(m.group(2)) if m.group(2) else 1
    if m.group(2) and n < 2:
        return None
    return int(m.group(1)), n


def read_regular(root, rel):
    """(text, lstat) of the regular file `rel`; refuses a link, a folder, a FIFO."""
    full = os.path.join(root, rel)
    try:
        st = os.lstat(full)
    except FileNotFoundError:
        raise ChangelogError([f"{rel}: missing"])
    except OSError as e:
        raise ChangelogError([f"{rel}: cannot read it: {e.strerror}"])
    if stat.S_ISLNK(st.st_mode):
        raise ChangelogError([f"{rel}: a symbolic link; it must be a regular file"])
    if not stat.S_ISREG(st.st_mode):
        raise ChangelogError([f"{rel}: not a regular file"])
    try:
        fd = os.open(full, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as f:
            if not stat.S_ISREG(os.fstat(f.fileno()).st_mode):
                raise ChangelogError([f"{rel}: not a regular file"])
            data = f.read()
    except OSError as e:
        raise ChangelogError([f"{rel}: cannot read it: {e.strerror}"])
    try:
        return data.decode("utf-8"), st
    except UnicodeDecodeError:
        raise ChangelogError([f"{rel}: not UTF-8"])


def fragment_problems(path, ticket, text):
    """What is wrong with one fragment's text, as messages naming `path`."""
    if text.strip() == "":
        return [f"{path}: empty"]
    if "\r" in text:
        return [f"{path}: carriage return in the text; use LF line endings"]
    breaks = sorted({c for c in text if c in LINE_BREAKS})
    if breaks:
        named = ", ".join(f"U+{ord(c):04X}" for c in breaks)
        return [f"{path}: a line break other than \\n in the text ({named})"]
    problems = []
    lines = text.split("\n")
    if not text.endswith("\n"):
        problems.append(f"{path}: does not end with a newline")
    else:
        lines.pop()
        if lines and lines[-1].strip() == "":
            problems.append(f"{path}: ends with a blank line")
            while lines and lines[-1].strip() == "":
                lines.pop()
    for i, line in enumerate(lines, 1):
        if HEADING.match(line):
            problems.append(f"{path}: unexpected heading on line {i}: {line.strip()!r}")
        elif i == 1:
            if not line.startswith("- "):
                problems.append(f"{path}: line 1 does not start a list entry with '- '")
        elif line.strip() == "":
            problems.append(f"{path}: blank line {i} inside the entry")
        elif SETEXT.fullmatch(line):
            problems.append(
                f"{path}: unexpected heading: line {i}, {line.strip()!r}, "
                f"underlines line {i - 1}"
            )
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
            problems.append(f"{path}: line {i}, {show(line)!r}, is not a fragment name")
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
    """(fragments {name: (ticket, n, text)}, listed [(name, blank_before)], waiting [name],
    order.txt's text)."""
    folder = os.path.join(root, CHANGES)
    try:
        st = os.lstat(folder)
    except FileNotFoundError:
        raise ChangelogError([f"{CHANGES}/: missing; it holds {ORDER} and the fragments"])
    except OSError as e:
        raise ChangelogError([f"{CHANGES}/: cannot read it: {e.strerror}"])
    if stat.S_ISLNK(st.st_mode):
        raise ChangelogError([f"{CHANGES}/: a symbolic link; it must be a folder"])
    if not stat.S_ISDIR(st.st_mode):
        raise ChangelogError([f"{CHANGES}/: not a folder"])
    try:
        files = sorted(os.listdir(folder))
    except OSError as e:
        raise ChangelogError([f"{CHANGES}/: cannot list it: {e.strerror}"])
    problems = []
    fragments = {}
    order_text = None
    for name in files:
        path = f"{CHANGES}/{show(name)}"
        if name == ORDER:
            try:
                order_text, _ = read_regular(root, f"{CHANGES}/{ORDER}")
            except ChangelogError as e:
                problems += e.problems
            continue
        parsed = parse_name(name)
        if parsed is None:
            problems.append(
                f"{path}: wrong name; a fragment is <ticket>.md, or <ticket>-<n>.md "
                f"for a ticket's n-th entry (n from 2), with no leading zero"
            )
            continue
        try:
            text, _ = read_regular(root, path)
        except ChangelogError as e:
            problems += e.problems
            continue
        ticket, n = parsed
        problems += fragment_problems(path, ticket, text)
        fragments[name] = (ticket, n, text)
    if ORDER not in files:
        problems.append(
            f"{CHANGES}/{ORDER}: missing; without it the assembled entries would lose "
            f"their order. Restore it (after a release it holds its comment only)"
        )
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
    return fragments, listed, waiting, order_text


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
    """(through the Unreleased heading line, the released sections or "").

    Lines end at "\\n" only, so no other line break can make a heading."""
    lines = lines_of(text)
    for i, line in enumerate(lines):
        if line.rstrip("\n") == UNRELEASED:
            head = "".join(lines[: i + 1])
            if not head.endswith("\n"):
                head += "\n"
            for j in range(i + 1, len(lines)):
                if lines[j].startswith("## "):
                    return head, "".join(lines[j:])
            return head, ""
    raise ChangelogError([f"{LOG}: no {UNRELEASED!r} heading line"])


def assemble(changelog, unreleased):
    head, tail = split_changelog(changelog)
    return head + ("\n" + unreleased if unreleased else "") + ("\n" + tail if tail else "")


def writable(root, rel, folder=False):
    """Refuse `rel` unless --write may replace it (or, for a folder, write in it)."""
    if not os.access(os.path.join(root, rel), os.W_OK | (os.X_OK if folder else 0)):
        what = "folder" if folder else "file"
        raise ChangelogError([f"{rel}: the {what} is not writable"])


def staged(full, text, mode):
    """A temporary file beside `full` holding `text`, with `full`'s permissions."""
    folder, name = os.path.split(full)
    fd, tmp = tempfile.mkstemp(dir=folder, prefix=f".{name}.", suffix=".tmp")
    try:
        with os.fdopen(fd, "wb") as f:
            f.write(text.encode("utf-8"))
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp, stat.S_IMODE(mode))
    except BaseException:
        os.unlink(tmp)
        raise
    return tmp


def replace_all(writes):
    """Rename each staged file into place; on a failure put back what was renamed.

    `writes` is [(full path, new text, old text, mode)]. Raises OSError, with
    every file as it was, when any step fails."""
    tmps = []
    done = []
    try:
        for full, new, _, mode in writes:
            tmps.append((full, staged(full, new, mode)))
        for full, tmp in tmps:
            os.replace(tmp, full)
            done.append(full)
    except OSError:
        for full, tmp in tmps:
            if full not in done and os.path.lexists(tmp):
                os.unlink(tmp)
        olds = {full: (old, mode) for full, _, old, mode in writes}
        for full in reversed(done):
            old, mode = olds[full]
            os.replace(staged(full, old, mode), full)
        raise


def run(root, mode):
    """--check or --write against `root`; returns the exit status."""
    try:
        current, log_st = read_regular(root, LOG)
        fragments, listed, waiting, order_text = load(root)
        order = take_in(listed, waiting) if mode == "--write" else listed
        wanted = assemble(current, body(fragments, order))
        if mode == "--write":
            writable(root, ".", folder=True)
            writable(root, LOG)
            writable(root, CHANGES, folder=True)
            writable(root, f"{CHANGES}/{ORDER}")
    except ChangelogError as e:
        for p in e.problems:
            print(f"changelog: {p}", file=sys.stderr)
        return 1
    if mode == "--write":
        order_path = os.path.join(root, CHANGES, ORDER)
        new_order = order_file(order) if waiting else order_text
        writes = []
        if new_order != order_text:
            mode_bits = os.lstat(order_path).st_mode
            writes.append((order_path, new_order, order_text, mode_bits))
        if wanted != current:
            writes.append((os.path.join(root, LOG), wanted, current, log_st.st_mode))
        try:
            replace_all(writes)
        except OSError as e:
            where = e.filename2 or e.filename
            where = os.path.relpath(where, root) if where else "a file"
            print(f"changelog: --write changed nothing: {where}: {e.strerror or e}",
                  file=sys.stderr)
            return 1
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
            lines_of(current),
            lines_of(wanted),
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


class TestFailure(Exception):
    """A self-test check that failed; raised explicitly, so `python3 -O` keeps it."""


def expect(condition, message):
    if not condition:
        raise TestFailure(message)


def self_test():
    import contextlib
    import io

    failures = []

    def tree(root, fragments, order=None, changelog=None):
        """Write fragments; order.txt is its comment alone unless given or present."""
        os.makedirs(os.path.join(root, CHANGES), exist_ok=True)
        for name, text in fragments.items():
            with open(os.path.join(root, CHANGES, name), "w", encoding="utf-8", newline="") as f:
                f.write(text)
        order_path = os.path.join(root, CHANGES, ORDER)
        if order is not None or not os.path.lexists(order_path):
            with open(order_path, "w", encoding="utf-8") as f:
                f.write(ORDER_HEADER if order is None else order)
        if changelog is not None:
            with open(os.path.join(root, "CHANGELOG.md"), "w", encoding="utf-8", newline="") as f:
                f.write(changelog)

    def read(root, *path):
        with open(os.path.join(root, *path), encoding="utf-8", newline="") as f:
            return f.read()

    def snapshot(*paths):
        """Each path's bytes, or None when it is missing; links are not followed."""
        out = []
        for p in paths:
            if os.path.islink(p) or not os.path.isfile(p):
                out.append(None if not os.path.lexists(p) else ("not a file", os.path.islink(p)))
            else:
                with open(p, "rb") as f:
                    out.append(f.read())
        return out

    def refused(root, *needles):
        """load(root) must fail with a problem naming every needle."""
        try:
            load(root)
        except ChangelogError as e:
            text = "\n".join(e.problems)
            for needle in needles:
                expect(needle in text, f"wanted {needle!r} among the problems, got:\n{text}")
            return
        raise TestFailure(f"accepted; wanted a refusal naming {needles}")

    def script(root, mode):
        try:
            r = subprocess.run(
                [sys.executable, "-I", os.path.abspath(__file__), "--root", root, mode],
                capture_output=True,
                text=True,
                timeout=30,
            )
        except subprocess.TimeoutExpired:
            raise TestFailure(f"{mode} on {root} hung for 30 s")
        out = r.stdout + r.stderr
        expect("Traceback" not in out, f"{mode} raised an uncaught exception:\n{out}")
        return r.returncode, out

    def stray_temps(root):
        found = []
        for folder in (root, os.path.join(root, CHANGES)):
            if os.path.isdir(folder):
                found += [n for n in os.listdir(folder) if n.endswith(".tmp")]
        return found

    head = "# Changelog\n\nSome words.\n\n## Unreleased\n"
    released = "## 0.1.0\n\n- Released, kept as is (#1).\n\n\n- Odd spacing kept (#2).\n"
    a = "- Entry a (#40).\n  More of a.\n"
    b = "- Entry b, two lines (#7).\n  Continued, with #40 named.\n"
    c = "- Entry c (#12).\n"
    c2 = "- Entry c again (#12).\n"
    low = "- New, lower ticket (#300).\n"
    high = "- New, higher ticket (#455).\n"
    high2 = "- Second entry of the higher ticket (#455).\n"
    listed_log = head + "\n" + a + "\n" + b + "\n" + released
    listed_order = "40.md\n\n7.md\n"

    def listed_tree(root):
        """40.md and 7.md assembled, 455.md waiting."""
        tree(root, {"40.md": a, "7.md": b, "455.md": high}, order=listed_order,
             changelog=listed_log)
        return os.path.join(root, "CHANGELOG.md"), os.path.join(root, CHANGES, ORDER)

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
        expect(status == 0, f"--write failed:\n{out}")
        got = read(root, "CHANGELOG.md")
        want_log = head + "\n" + high + "\n" + high2 + "\n" + low + "\n" + a + b + "\n" + released
        expect(got == want_log, f"--write wrote\n{got!r}\nwanted\n{want_log!r}")
        got = read(root, CHANGES, ORDER)
        want_order = ORDER_HEADER + "\n455.md\n\n455-2.md\n\n300.md\n\n40.md\n7.md\n"
        expect(got == want_order, f"--write wrote order.txt\n{got!r}\nwanted\n{want_order!r}")
        status, out = script(root, "--check")
        expect(status == 0, f"--check failed after --write:\n{out}")
        # A second --write changes neither file.
        status, out = script(root, "--write")
        expect(status == 0, f"a second --write failed:\n{out}")
        expect(read(root, "CHANGELOG.md") == want_log, f"a second --write changed CHANGELOG.md:\n{out}")
        expect(read(root, CHANGES, ORDER) == want_order, f"a second --write changed order.txt:\n{out}")
        status, out = script(root, "--check")
        expect(status == 0, f"--check failed after a second --write:\n{out}")
        # No fragments at all: an empty Unreleased list, the rest kept.
        empty = os.path.join(root, "empty")
        tree(empty, {}, changelog=head + "\n- stale (#9).\n\n" + released)
        status, out = script(empty, "--write")
        expect(status == 0 and read(empty, "CHANGELOG.md") == head + "\n" + released,
               f"with no fragments:\n{out}")
        tree(empty, {}, changelog=head)
        status, out = script(empty, "--check")
        expect(status == 0, f"an empty list with no fragments failed --check:\n{out}")

    def order_kept(root):
        # The listed order and its blank lines are kept, though they follow no
        # ticket order, and stay so when waiting fragments are taken in above.
        tree(
            root,
            {"40.md": a, "7.md": b, "12.md": c, "12-2.md": c2},
            order="12-2.md\n40.md\n\n7.md\n12.md\n",
        )
        fragments, listed, waiting = load(root)[:3]
        got = body(fragments, listed)
        want = c2 + a + "\n" + b + c
        expect(got == want, f"assembled\n{got!r}\nwanted\n{want!r}")
        expect(waiting == [], f"waiting: {waiting}")
        tree(root, {"300.md": low, "455.md": high})
        fragments, listed, waiting = load(root)[:3]
        got = body(fragments, take_in(listed, waiting))
        want = high + "\n" + low + "\n" + c2 + a + "\n" + b + c
        expect(got == want, f"taken in\n{got!r}\nwanted\n{want!r}")
        # A ticket's later entry, added after its first was assembled, is new:
        # it lands at the top, above the assembled one (documented).
        sub = os.path.join(root, "later")
        tree(sub, {"12.md": c, "40.md": a}, order="40.md\n\n12.md\n")
        tree(sub, {"12-2.md": c2})
        fragments, listed, waiting = load(sub)[:3]
        got = body(fragments, take_in(listed, waiting))
        want = c2 + "\n" + a + "\n" + c
        expect(got == want, f"12-2.md taken in\n{got!r}\nwanted\n{want!r}")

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
                # Setext: a line of "=" or "-" under a line makes it a heading.
                ("12.md", "- Entry (#12).\n  Title\n  ===\n"),
                ("12.md", "- Entry (#12).\n  Title\n  ---\n"),
            ],
            "no ticket number": [("12.md", "- Entry about #120 (#13).\n")],
            "second entry": [("12.md", "- One (#12).\n- Two (#12).\n")],
            "not indented": [("12.md", "- One (#12).\nflush left\n")],
            "inside the entry": [
                ("12.md", "- One (#12).\n\n  Two.\n"),
                ("12.md", "- One (#12).\n   \n  Two.\n"),  # spaces only
            ],
            "ends with a blank line": [("12.md", "- One (#12).\n\n"), ("12.md", "- One (#12).\n  \n")],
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
        refused(sub, f"{CHANGES}/41.md", "not a regular file")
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
        listed = listed_log
        tree(root, {"40.md": a, "7.md": b}, order=listed_order, changelog=listed)
        status, out = script(root, "--check")
        expect(status == 0, f"--check failed on a matching tree:\n{out}")
        # A hand edit to the list is drift.
        tree(root, {}, changelog=listed.replace("Entry a", "Entry A"))
        status, out = script(root, "--check")
        expect(status == 1 and "Entry A" in out, f"--check missed a hand edit:\n{out}")
        # An entry added by hand is drift.
        tree(root, {}, changelog=listed.replace("## Unreleased\n\n", "## Unreleased\n\n" + high + "\n"))
        status, out = script(root, "--check")
        expect(status == 1, f"--check missed an entry added by hand:\n{out}")
        # A listed fragment edited without --write is drift.
        tree(root, {"7.md": b.replace("two lines", "2 lines")}, changelog=listed)
        status, out = script(root, "--check")
        expect(status == 1 and "2 lines" in out, f"--check missed an edited fragment:\n{out}")
        tree(root, {"7.md": b})
        # A lost blank line is drift.
        tree(root, {}, changelog=listed.replace(a + "\n" + b, a + b))
        status, out = script(root, "--check")
        expect(status == 1, f"--check missed a lost blank line:\n{out}")
        # A waiting fragment is not drift: a ticket's pull request adds only it.
        tree(root, {"455.md": high}, changelog=listed)
        status, out = script(root, "--check")
        expect(status == 0 and "455.md" in out, f"--check refused a waiting fragment:\n{out}")
        expect("1 fragment(s) waiting" in out, f"--check did not count the waiting fragment:\n{out}")
        # A malformed fragment fails --check and --write, naming the file,
        # and --write then leaves both files alone.
        tree(root, {"456.md": ""})
        for mode in ("--check", "--write"):
            status, out = script(root, mode)
            expect(status == 1 and f"{CHANGES}/456.md: empty" in out,
                   f"{mode} with an empty fragment:\n{out}")
        expect(read(root, "CHANGELOG.md") == listed,
               "--write changed CHANGELOG.md despite a malformed fragment")
        expect(read(root, CHANGES, ORDER) == listed_order,
               "--write changed order.txt despite a malformed fragment")

    def write_all_or_nothing(root):
        # Blocking 1: --write changes nothing unless it can complete.
        def refuses_write(sub, needle, *paths):
            before = snapshot(*paths)
            status, out = script(sub, "--write")
            expect(status == 1 and needle in out, f"--write: wanted exit 1 naming {needle!r}:\n{out}")
            expect(len(out.strip().splitlines()) == 1, f"--write: wanted a one-line message:\n{out}")
            expect(snapshot(*paths) == before, f"--write changed a file though it failed:\n{out}")
            expect(stray_temps(sub) == [], f"--write left temporary files: {stray_temps(sub)}")

        # `changes` is a file, or missing: an error, not an erase.
        sub = os.path.join(root, "changes-file")
        log, _ = listed_tree(sub)
        os.rename(os.path.join(sub, CHANGES), os.path.join(sub, "moved"))
        with open(os.path.join(sub, CHANGES), "w") as f:
            f.write("not a folder\n")
        refuses_write(sub, f"{CHANGES}/: not a folder", log, os.path.join(sub, CHANGES))
        sub = os.path.join(root, "changes-missing")
        log, _ = listed_tree(sub)
        os.rename(os.path.join(sub, CHANGES), os.path.join(sub, "moved"))
        refuses_write(sub, f"{CHANGES}/: missing", log)
        status, out = script(sub, "--check")
        expect(status == 1 and f"{CHANGES}/: missing" in out, f"--check with no changes/:\n{out}")
        # A file --write may not replace.
        if os.geteuid() != 0:
            for target in ("order", "log"):
                sub = os.path.join(root, f"read-only-{target}")
                log, order = listed_tree(sub)
                os.chmod(order if target == "order" else log, 0o444)
                refuses_write(sub, "not writable", log, order)
        # A rename that fails part way: every file as it was, no temporary
        # file left, one line. Run in this process, with os.replace failing.
        for fail_at in (1, 2):
            sub = os.path.join(root, f"rename-fails-{fail_at}")
            log, order = listed_tree(sub)
            before = snapshot(log, order)
            real_replace = os.replace
            calls = []

            def failing_replace(src, dst, *args, **kwargs):
                calls.append(dst)
                if len(calls) == fail_at:
                    raise OSError(28, "No space left on device (planted)", src, None, dst)
                return real_replace(src, dst, *args, **kwargs)

            err = io.StringIO()
            os.replace = failing_replace
            try:
                with contextlib.redirect_stderr(err), contextlib.redirect_stdout(io.StringIO()):
                    status = run(sub, "--write")
            finally:
                os.replace = real_replace
            msg = err.getvalue()
            expect(status == 1, f"--write with rename {fail_at} failing exited {status}:\n{msg}")
            expect(len(msg.strip().splitlines()) == 1 and "changed nothing" in msg,
                   f"--write with rename {fail_at} failing, wanted one line:\n{msg}")
            expect(snapshot(log, order) == before,
                   f"--write with rename {fail_at} failing changed a file")
            expect(stray_temps(sub) == [], f"temporary files left: {stray_temps(sub)}")
        # And the same tree, unhindered, writes both.
        status, out = script(sub, "--write")
        expect(status == 0 and snapshot(log, order) != before, f"a clean --write failed:\n{out}")

    def no_symlinks(root):
        # Blocking 2: a link at CHANGELOG.md, changes/, order.txt or a
        # fragment is refused by name, and its target is left alone.
        outside = os.path.join(root, "outside")
        os.makedirs(outside)
        for target in ("CHANGELOG.md", CHANGES, f"{CHANGES}/{ORDER}", f"{CHANGES}/455.md"):
            sub = os.path.join(root, target.replace("/", "-"))
            listed_tree(sub)
            here = os.path.join(sub, target)
            there = os.path.join(outside, target.replace("/", "-"))
            os.rename(here, there)
            os.symlink(there, here)
            files = [os.path.join(dp, n) for dp, _, ns in os.walk(there) for n in ns] or [there]
            before = snapshot(*files)
            for mode in ("--check", "--write"):
                status, out = script(sub, mode)
                expect(status == 1 and f"{target.rstrip('/')}" in out and "symbolic link" in out,
                       f"{mode} with {target} a link:\n{out}")
                expect(snapshot(*files) == before, f"{mode} changed the target of {target}")

    def odd_inputs_refused(root):
        # Blocking 3: no uncaught exception and no hang on a folder, a FIFO or
        # invalid UTF-8 at order.txt or CHANGELOG.md, or an absurdly long name.
        def both_refuse(sub, needle):
            log = os.path.join(sub, "CHANGELOG.md")
            before = snapshot(log)
            for mode in ("--check", "--write"):
                status, out = script(sub, mode)
                expect(status == 1 and needle in out, f"{mode}: wanted exit 1 naming {needle!r}:\n{out}")
                expect(max(len(line) for line in out.splitlines()) < 300,
                       f"{mode}: a message line over 300 characters")
            expect(snapshot(log) == before, "--write changed CHANGELOG.md though it failed")

        order_rel = f"{CHANGES}/{ORDER}"
        sub = os.path.join(root, "order-folder")
        listed_tree(sub)
        os.remove(os.path.join(sub, order_rel))
        os.makedirs(os.path.join(sub, order_rel))
        both_refuse(sub, f"{order_rel}: not a regular file")
        if hasattr(os, "mkfifo"):
            sub = os.path.join(root, "order-fifo")
            listed_tree(sub)
            os.remove(os.path.join(sub, order_rel))
            os.mkfifo(os.path.join(sub, order_rel))
            both_refuse(sub, f"{order_rel}: not a regular file")
        sub = os.path.join(root, "order-utf8")
        listed_tree(sub)
        with open(os.path.join(sub, order_rel), "wb") as f:
            f.write(b"40.md\n\xff\xfe\n7.md\n")
        both_refuse(sub, f"{order_rel}: not UTF-8")
        sub = os.path.join(root, "log-utf8")
        listed_tree(sub)
        with open(os.path.join(sub, "CHANGELOG.md"), "ab") as f:
            f.write(b"\xc3\x28\n")
        both_refuse(sub, "CHANGELOG.md: not UTF-8")
        sub = os.path.join(root, "long-order-line")
        listed_tree(sub)
        with open(os.path.join(sub, order_rel), "a") as f:
            f.write("1" * 5000 + ".md\n")
        both_refuse(sub, "is not a fragment name")
        sub = os.path.join(root, "long-file-name")
        listed_tree(sub)
        tree(sub, {"9" * 200 + ".md": "- Long (#9).\n"})
        both_refuse(sub, "wrong name")

    def line_breaks_refused(root):
        # Blocking 4: no line break but "\n" in a fragment, and CHANGELOG.md is
        # split at "\n" only, so no fragment can make a release heading.
        breaks = [chr(i) for i in range(0x3000)
                  if chr(i) != "\n" and len(("a" + chr(i) + "b").splitlines()) > 1]
        expect(len(breaks) >= 9, f"found only {breaks!r}")
        for k, ch in enumerate(breaks):
            sub = os.path.join(root, f"break-{k}")
            listed_tree(sub)
            tree(sub, {"456.md": f"- Entry (#456).{ch}## Fake release\n"})
            log = os.path.join(sub, "CHANGELOG.md")
            before = snapshot(log)
            for mode in ("--check", "--write"):
                status, out = script(sub, mode)
                expect(status == 1 and f"{CHANGES}/456.md" in out,
                       f"{mode} accepted a fragment holding U+{ord(ch):04X}:\n{out}")
            expect(snapshot(log) == before, f"--write changed CHANGELOG.md (U+{ord(ch):04X})")
        # The splitter itself: such a character inside the list is no heading.
        tail_text = head + "\n- a (#1).\u2028## Fake\n\n" + released
        got = split_changelog(tail_text)[1]
        expect(got == released, f"split at U+2028: the released part is\n{got!r}")
        # Elsewhere in CHANGELOG.md such characters are kept byte for byte, and
        # repeated writes change nothing.
        sub = os.path.join(root, "kept")
        odd_head = "# Changelog\n\nSome\u2028## words\x85 here.\n\n## Unreleased\n"
        odd_released = "## 0.1.0\n\n- Old\u2029## 0.0.9 (#1).\n"
        tree(sub, {"40.md": a, "7.md": b}, order=listed_order,
             changelog=odd_head + "\n" + a + "\n" + b + "\n" + odd_released)
        want = read(sub, "CHANGELOG.md")
        for _ in range(3):
            status, out = script(sub, "--write")
            expect(status == 0 and read(sub, "CHANGELOG.md") == want, f"--write changed it:\n{out}")
        status, out = script(sub, "--check")
        expect(status == 0, f"--check failed:\n{out}")

    def order_missing_refused(root):
        # A missing order.txt would put the assembled entries in ticket order:
        # refused, and --write changes nothing.
        log, order = listed_tree(root)
        os.remove(order)
        before = snapshot(log, order)
        for mode in ("--check", "--write"):
            status, out = script(root, mode)
            expect(status == 1 and f"{CHANGES}/{ORDER}: missing" in out,
                   f"{mode} with no order.txt:\n{out}")
        expect(snapshot(log, order) == before, "--write changed a file with no order.txt")

    cases = [
        ("assembly", assembling),
        ("order kept", order_kept),
        ("malformed fragment refused", malformed_refused),
        ("duplicate refused", duplicate_refused),
        ("--check detects drift", check_detects_drift),
        ("--write all or nothing", write_all_or_nothing),
        ("symbolic links refused", no_symlinks),
        ("folder, FIFO, bad UTF-8, long names refused", odd_inputs_refused),
        ("line breaks other than \\n refused", line_breaks_refused),
        ("missing order.txt refused", order_missing_refused),
    ]
    for name, fn in cases:
        with tempfile.TemporaryDirectory(prefix="changelog-self-test-") as root:
            try:
                fn(root)
            except TestFailure as e:
                failures.append(f"{name}: {e}")
            except Exception as e:  # a crash in the script or the test is a failure too
                failures.append(f"{name}: {type(e).__name__}: {e}")
            finally:
                for dp, dns, _ in os.walk(root):
                    for d in dns:
                        os.chmod(os.path.join(dp, d), 0o755)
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
