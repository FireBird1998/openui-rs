#!/usr/bin/env python3
"""Check CHANGELOG.md's "## Unreleased" list against one fragment per entry (#455).

    python3 -B scripts/changelog.py --check       # exit 1 if CHANGELOG.md is not what changes/ says
    python3 -B scripts/changelog.py --self-test   # the script's own tests, in memory
    python3 -B scripts/changelog.py --root DIR --check   # another checkout

The script only reads. It writes, renames and deletes nothing, and it refuses
to run without -B (or PYTHONDONTWRITEBYTECODE=1) so Python writes no bytecode.
Every file it reads is checked in full on every run, the line-break scan
first, and every problem is reported, not only the first. A ticket's pull
request adds a fragment under `changes/` and touches neither CHANGELOG.md nor
`changes/order.txt`, so two pull requests never conflict there. A release
assembles the Unreleased list by hand from `changes/` in `order.txt` order and
`--check` verifies the result; an automated assembler is a separate future
ticket, #464 (docs/agents/changelog.md).

Fragments
  `changes/<ticket>.md` holds one list entry, as it reads in CHANGELOG.md: a
  first line starting with "- ", then lines indented by at least two spaces,
  no blank or spaces-only line, no heading (a "#" line, or a line of "=" or
  "-" that would make the line above a heading), ending in one newline. It
  mentions `#<ticket>`. A ticket's second and later entries are
  `changes/<ticket>-2.md`, `changes/<ticket>-3.md`, and so on, with no gap.

Order
  `changes/order.txt` lists the fragments CHANGELOG.md's Unreleased list holds,
  in its order, and a blank line in it is a blank line there. It must exist;
  after a release it holds its comment only. A well-formed fragment it doesn't
  list is waiting: `--check` passes and counts it.

Line breaks
  Lines end at "\\n" only. A CR, U+2028, U+2029 or any other character Python's
  str.splitlines() would break a line at is refused by name, with its file and
  line, in CHANGELOG.md, `changes/order.txt` and every fragment.

`--check` fails, naming the file, on a malformed fragment, a duplicate entry or
a bad `changes/order.txt` line, and fails when CHANGELOG.md's Unreleased list
is not the listed fragments, assembled. Everything above "## Unreleased", and
from the next "## " heading on (the released sections), is not compared.
CHANGELOG.md, `changes/`, `changes/order.txt` and every fragment must be a
regular file (a folder for `changes/`), never a symbolic link.
"""
import sys

# Read-only includes Python's own bytecode cache: the imports below would
# write .pyc files without -B (or PYTHONDONTWRITEBYTECODE=1), so refuse first.
if not sys.dont_write_bytecode:
    sys.exit(
        "changelog: run it as `python3 -B scripts/changelog.py --check` (or --self-test); "
        "without -B Python may write .pyc files, and this check writes nothing"
    )

import difflib  # noqa: E402
import os  # noqa: E402
import re  # noqa: E402
import stat  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CHANGES = "changes"
ORDER = "order.txt"
LOG = "CHANGELOG.md"
UNRELEASED = "## Unreleased"

# A fragment's name is short; a longer one is refused before int() sees it.
MAX_NAME = 32
NAME = re.compile(r"([1-9][0-9]*)(?:-([1-9][0-9]*))?\.md")
HEADING = re.compile(r"\s*#{1,6}(\s|$)")
# A line of "=" or "-" under a paragraph line makes it a Setext heading.
SETEXT = re.compile(r"\s*(=+|-+)\s*")
# Every character str.splitlines() breaks a line at, apart from "\n", by name.
LINE_BREAKS = {
    "\r": "CARRIAGE RETURN (CR)",
    "\v": "LINE TABULATION (VT)",
    "\f": "FORM FEED (FF)",
    "\x1c": "FILE SEPARATOR",
    "\x1d": "GROUP SEPARATOR",
    "\x1e": "RECORD SEPARATOR",
    "\x85": "NEXT LINE (NEL)",
    "\u2028": "LINE SEPARATOR",
    "\u2029": "PARAGRAPH SEPARATOR",
}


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


def line_break_problems(path, text):
    """One message per line-break character other than "\\n" in `text`, naming
    `path`, the character and the first line holding it."""
    problems = []
    for ch, name in LINE_BREAKS.items():
        at = text.find(ch)
        if at >= 0:
            line = text.count("\n", 0, at) + 1
            problems.append(
                f"{path}: line {line} holds U+{ord(ch):04X} {name}; "
                f"only \\n may end a line"
            )
    return problems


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


def fragment_problems(path, ticket, text):
    """Everything wrong with one fragment's text, as messages naming `path`.

    The line-break scan runs first, and the other checks still run after it."""
    problems = line_break_problems(path, text)
    if text.strip() == "":
        return problems + [f"{path}: empty"]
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


def order_problems(text, names):
    """(`changes/order.txt` as [(name, blank_line_before)], its problems).

    `names` are the fragment names in `changes/`, well formed or not, so the
    file is checked in full whatever is wrong elsewhere. The line-break scan
    runs first."""
    path = f"{CHANGES}/{ORDER}"
    problems = line_break_problems(path, text)
    order = []
    seen = set()
    blank = False
    lines = text.split("\n")
    if lines and lines[-1] == "":
        lines.pop()
    for i, raw in enumerate(lines, 1):
        line = raw.strip()
        if line.startswith("#"):
            if order or seen:
                problems.append(f"{path}: comment on line {i} after the first fragment")
            continue
        if line == "":
            if (order or seen) and blank:
                problems.append(f"{path}: two blank lines in a row at line {i}")
            blank = bool(order or seen)
            continue
        if parse_name(line) is None:
            problems.append(f"{path}: line {i}, {show(line)!r}, is not a fragment name")
        elif line in seen:
            problems.append(f"{path}: duplicate: {line} is listed twice")
        elif line not in names:
            problems.append(f"{path}: line {i} lists {line}, which is not in {CHANGES}/")
            seen.add(line)
        else:
            order.append((line, blank))
            seen.add(line)
        blank = False
    if blank:
        problems.append(f"{path}: ends with a blank line")
    return order, problems


def validate(files, reported=()):
    """(fragments {name: (ticket, n, text)}, listed [(name, blank_before)],
    waiting [name], problems): every file in `files` checked in full.

    `files` maps each name in `changes/` that was read to its text; a file
    that could not be read is absent here and its problem reported by the
    reader, in `reported`. A name that is no fragment name is refused without
    its text."""
    problems = []
    fragments = {}
    for name in sorted(files):
        if name == ORDER:
            continue
        path = f"{CHANGES}/{show(name)}"
        parsed = parse_name(name)
        if parsed is None:
            problems.append(
                f"{path}: wrong name; a fragment is <ticket>.md, or <ticket>-<n>.md "
                f"for a ticket's n-th entry (n from 2), with no leading zero"
            )
            continue
        ticket, n = parsed
        problems += fragment_problems(path, ticket, files[name])
        fragments[name] = (ticket, n, files[name])
    for name, (ticket, n, _) in sorted(fragments.items()):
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
    if ORDER in files:
        listed, order_found = order_problems(files[ORDER], set(fragments))
        problems += order_found
    else:
        listed = []
        if not any(p.startswith((f"{CHANGES}/:", f"{CHANGES}/{ORDER}:")) for p in reported):
            problems.append(
                f"{CHANGES}/{ORDER}: missing; without it the assembled entries would lose "
                f"their order. Restore it (after a release it holds its comment only)"
            )
    names = {name for name, _ in listed}
    waiting = sorted(
        (name for name in fragments if name not in names),
        key=lambda k: (-fragments[k][0], fragments[k][1]),
    )
    return fragments, listed, waiting, problems


def body(fragments, order):
    """The Unreleased list's text for `order`."""
    return "".join(("\n" if blank else "") + fragments[name][2] for name, blank in order)


def split_changelog(text):
    """(through the Unreleased heading line, the released sections or ""), or
    None when there is no Unreleased heading line.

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
    return None


def log_problems(text):
    """Everything wrong with CHANGELOG.md on its own; the line-break scan first."""
    problems = line_break_problems(LOG, text)
    if split_changelog(text) is None:
        problems.append(f"{LOG}: no {UNRELEASED!r} heading line")
    return problems


def assemble(changelog, unreleased):
    """CHANGELOG.md as it should read: its own head and released sections
    around the Unreleased list `unreleased`. Compared, never written."""
    head, tail = split_changelog(changelog)
    return head + ("\n" + unreleased if unreleased else "") + ("\n" + tail if tail else "")


def check(log_text, files, problems=()):
    """--check on texts already read: (exit status, stdout lines, stderr lines).

    `log_text` is CHANGELOG.md's text, or None when it could not be read;
    `problems` are the reader's (a file missing, a link, bad UTF-8). Every
    file read is checked in full and every problem reported, in this order:
    the reader's, CHANGELOG.md, the fragments by name, then order.txt. Only
    when there is none is the Unreleased list compared."""
    problems = list(problems)
    if log_text is not None:
        problems += log_problems(log_text)
    elif not any(p.startswith(f"{LOG}:") for p in problems):
        problems.append(f"{LOG}: could not be read")
    fragments, listed, waiting, found = validate(files, problems)
    problems += found
    if problems:
        return 1, [], [f"changelog: {p}" for p in problems]
    current = log_text
    wanted = assemble(current, body(fragments, listed))
    if wanted == current:
        note = f": {', '.join(waiting)}" if waiting else ""
        return 0, [
            f"changelog: CHANGELOG.md matches {CHANGES}/{ORDER}; "
            f"{len(waiting)} fragment(s) waiting, not yet in CHANGELOG.md{note}"
        ], []
    diff = list(
        difflib.unified_diff(
            lines_of(current),
            lines_of(wanted),
            "CHANGELOG.md (as committed)",
            f"CHANGELOG.md (from {CHANGES}/{ORDER})",
        )
    )
    err = [line.rstrip("\n") for line in diff[:80]]
    if len(diff) > 80:
        err.append(f"... {len(diff) - 80} more diff lines")
    err.append(
        f"changelog: CHANGELOG.md's Unreleased list is not the fragments {CHANGES}/{ORDER} "
        f"lists, in that order. Change an entry in its fragment and in CHANGELOG.md "
        f"together (docs/agents/changelog.md)"
    )
    return 1, [], err


# ---------------------------------------------------------------------------
# Reading a checkout. Every open is read-only.


def read_regular(root, rel):
    """The text of the regular file `rel`; refuses a link, a folder, a FIFO."""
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
        return data.decode("utf-8")
    except UnicodeDecodeError:
        raise ChangelogError([f"{rel}: not UTF-8"])


def read_checkout(root):
    """(CHANGELOG.md's text or None, {name in changes/: text}, problems)."""
    problems = []
    try:
        log_text = read_regular(root, LOG)
    except ChangelogError as e:
        log_text = None
        problems += e.problems
    folder = os.path.join(root, CHANGES)
    try:
        st = os.lstat(folder)
    except FileNotFoundError:
        return log_text, {}, problems + [f"{CHANGES}/: missing; it holds {ORDER} and the fragments"]
    except OSError as e:
        return log_text, {}, problems + [f"{CHANGES}/: cannot read it: {e.strerror}"]
    if stat.S_ISLNK(st.st_mode):
        return log_text, {}, problems + [f"{CHANGES}/: a symbolic link; it must be a folder"]
    if not stat.S_ISDIR(st.st_mode):
        return log_text, {}, problems + [f"{CHANGES}/: not a folder"]
    try:
        names = sorted(os.listdir(folder))
    except OSError as e:
        return log_text, {}, problems + [f"{CHANGES}/: cannot list it: {e.strerror}"]
    files = {}
    for name in names:
        if name != ORDER and parse_name(name) is None:
            files[name] = ""  # validate() refuses the name; its content is never read
            continue
        try:
            files[name] = read_regular(root, f"{CHANGES}/{name}")
        except ChangelogError as e:
            problems += e.problems
    return log_text, files, problems


def run(root):
    """--check against the checkout at `root`; returns the exit status."""
    status, out, err = check(*read_checkout(root))
    for line in out:
        print(line)
    for line in err:
        print(line, file=sys.stderr)
    return status


# ---------------------------------------------------------------------------
# Self-test. Every case is in memory: no file is created, read or changed.


class TestFailure(Exception):
    """A self-test check that failed; raised explicitly, so `python3 -O` keeps it."""


def expect(condition, message):
    if not condition:
        raise TestFailure(message)


def self_test():
    failures = []

    head = "# Changelog\n\nSome words.\n\n## Unreleased\n"
    released = "## 0.1.0\n\n- Released, kept as is (#1).\n\n\n- Odd spacing kept (#2).\n"
    header = "# The fragments CHANGELOG.md's Unreleased list holds, in its order.\n"
    a = "- Entry a (#40).\n  More of a.\n"
    b = "- Entry b, two lines (#7).\n  Continued, with #40 named.\n"
    c = "- Entry c (#12).\n"
    c2 = "- Entry c again (#12).\n"
    high = "- New, higher ticket (#455).\n"
    low = "- New, lower ticket (#300).\n"
    listed_log = head + "\n" + a + "\n" + b + "\n" + released
    listed_order = header + "\n40.md\n\n7.md\n"

    def files(extra=None, order=listed_order, base=True):
        out = {"40.md": a, "7.md": b} if base else {}
        if order is not None:
            out[ORDER] = order
        out.update(extra or {})
        return out

    def passes(log, fs, *needles):
        status, out, err = check(log, fs)
        text = "\n".join(out + err)
        expect(status == 0, f"wanted a pass, got exit {status}:\n{text}")
        for needle in needles:
            expect(needle in text, f"wanted {needle!r} in the output, got:\n{text}")
        return text

    def fails(log, fs, *needles, problems=()):
        status, out, err = check(log, fs, problems)
        text = "\n".join(out + err)
        expect(status == 1, f"wanted exit 1, got {status}:\n{text}")
        expect(not out, f"a failure printed to stdout:\n{text}")
        expect(max(len(line) for line in err) < 300, f"a message line over 300 characters:\n{text}")
        for needle in needles:
            expect(needle in text, f"wanted {needle!r} among the problems, got:\n{text}")
        return text

    def matching():
        passes(listed_log, files(), "0 fragment(s) waiting")
        # The listed order and its blank lines are kept, though they follow no
        # ticket order.
        fs = files({"12.md": c, "12-2.md": c2}, order="12-2.md\n40.md\n\n7.md\n12.md\n")
        passes(head + "\n" + c2 + a + "\n" + b + c + "\n" + released, fs, "0 fragment(s) waiting")
        # No released section, and an empty list with no fragments.
        passes(head + "\n" + a + "\n" + b, files())
        passes(head, files(order=header, base=False), "0 fragment(s) waiting")
        passes(head + "\n" + released, files(order=header, base=False))

    def waiting_counted():
        text = passes(listed_log, files({"455.md": high, "300.md": low}),
                      "2 fragment(s) waiting", "455.md, 300.md")
        expect(text.index("455.md") < text.index("300.md"), f"highest ticket first:\n{text}")
        passes(listed_log, files({"455.md": high}), "1 fragment(s) waiting", "CHANGELOG.md: 455.md")

    def drift_detected():
        fails(listed_log.replace("Entry a", "Entry A"), files(), "Entry A", "not the fragments")
        fails(listed_log.replace("## Unreleased\n\n", "## Unreleased\n\n" + high + "\n"),
              files({"455.md": high}), "not the fragments")
        fails(listed_log, files({"7.md": b.replace("two lines", "2 lines")}), "2 lines")
        fails(listed_log.replace(a + "\n" + b, a + b), files(), "not the fragments")
        fails(listed_log, files(order=header + "\n7.md\n\n40.md\n"), "not the fragments")
        fails(head + "\n" + a + "\n" + b, files(order=header, base=True), "not the fragments")
        fails("# Changelog\n", files(), "CHANGELOG.md: no '## Unreleased' heading line")

    def malformed_refused():
        bad = {
            "empty": [("12.md", ""), ("13.md", "\n  \n")],
            "wrong name": [
                ("abc.md", c), ("012.md", c), ("12-1.md", c), ("12.txt", c),
                ("12-02.md", c), ("12.md.orig", c), ("9" * 200 + ".md", c),
            ],
            "unexpected heading": [
                ("12.md", "## Heading (#12)\n"),
                ("12.md", "- Entry (#12).\n  ### Sub\n"),
                ("12.md", "- Entry (#12).\n  Title\n  ===\n"),
                ("12.md", "- Entry (#12).\n  Title\n  ---\n"),
            ],
            "no ticket number": [("12.md", "- Entry about #120 (#13).\n")],
            "second entry": [("12.md", "- One (#12).\n- Two (#12).\n")],
            "not indented": [("12.md", "- One (#12).\nflush left\n")],
            "inside the entry": [
                ("12.md", "- One (#12).\n\n  Two.\n"),
                ("12.md", "- One (#12).\n   \n  Two.\n"),
            ],
            "ends with a blank line": [("12.md", "- One (#12).\n\n"), ("12.md", "- One (#12).\n  \n")],
            "does not end with a newline": [("12.md", "- One (#12).")],
            "line 1 does not start": [("12.md", "Entry (#12).\n")],
        }
        for needle, cases in bad.items():
            for name, text in cases:
                fails(listed_log, files({name: text}), f"{CHANGES}/{show(name)}", needle)
        fails(listed_log, files({"12.md": c, "12-3.md": c2}), f"{CHANGES}/12-3.md: no 12-2.md before it")
        fails(listed_log, files({"12-2.md": c2}), f"{CHANGES}/12-2.md: no 12.md before it")
        fails(listed_log, files(order=listed_order + "12.md\n"), f"{CHANGES}/{ORDER}: line 6 lists 12.md, which is not in")
        fails(listed_log, files(order=listed_order + "forty.md\n"), f"{CHANGES}/{ORDER}: line 6", "is not a fragment name")
        fails(listed_log, files(order=listed_order + "1" * 5000 + ".md\n"), f"{CHANGES}/{ORDER}: line 6", "is not a fragment name")
        fails(listed_log, files(order=header + "\n40.md\n\n\n7.md\n"), f"{CHANGES}/{ORDER}: two blank lines")
        fails(listed_log, files(order=listed_order + "\n"), "order.txt: ends with a blank line")
        fails(listed_log, files(order=None), f"{CHANGES}/{ORDER}: missing")
        # Problems found reading the folder are reported with the rest, by name.
        fails(listed_log, files(), f"{CHANGES}/41.md: not a regular file",
              problems=[f"{CHANGES}/41.md: not a regular file"])
        fails(None, files(), f"{LOG}: a symbolic link", problems=[f"{LOG}: a symbolic link"])
        # No text and no problem naming it: never compared, never a traceback.
        text = fails(None, files(), f"{LOG}: could not be read")
        expect(text.count(f"{LOG}:") == 1, f"wanted one CHANGELOG.md problem:\n{text}")
        text = fails(None, files(), problems=[f"{LOG}: missing"])
        expect("could not be read" not in text, f"named CHANGELOG.md twice:\n{text}")

    def duplicate_refused():
        passes(listed_log, files({"41.md": a.replace("#40", "#41") + "  Named #40.\n"}))
        fails(listed_log, files({"40-2.md": a}), f"{CHANGES}/40-2.md: duplicate", f"{CHANGES}/40.md")
        fails(listed_log, files(order=listed_order + "40.md\n"), f"{CHANGES}/{ORDER}: duplicate: 40.md is listed twice")

    def line_breaks_refused():
        # LINE_BREAKS is every character str.splitlines() breaks at but "\n".
        found = {chr(i) for i in range(0x3000)
                 if chr(i) != "\n" and len(("a" + chr(i) + "b").splitlines()) > 1}
        expect(found == set(LINE_BREAKS), f"splitlines breaks at {sorted(found)!r}")
        for ch, name in LINE_BREAKS.items():
            code = f"U+{ord(ch):04X} {name}"
            # In a fragment, even one that would fake a release heading.
            fails(listed_log, files({"456.md": f"- Entry (#456).{ch}## Fake release\n"}),
                  f"{CHANGES}/456.md: line 1 holds {code}")
            # In CHANGELOG.md, anywhere: the head, the list, a released section.
            fails(listed_log.replace("Some words.", f"Some{ch}words."), files(),
                  f"{LOG}: line 3 holds {code}")
            fails(listed_log.replace("More of a.", f"More{ch}of a."), files(),
                  f"{LOG}: line 8 holds {code}")
            fails(listed_log + f"- Old{ch}## 0.0.9 (#1).\n", files(), f"{LOG}: line ", code)
            # In order.txt.
            fails(listed_log, files(order=listed_order.replace("7.md", f"7.md{ch}")),
                  f"{CHANGES}/{ORDER}: line 5 holds {code}")
        # The two the ticket names, spelled out.
        fails(listed_log, files({"40.md": a.replace("\n", "\r\n")}),
              f"{CHANGES}/40.md: line 1 holds U+000D CARRIAGE RETURN (CR)")
        fails(listed_log.replace("\n", "\r\n"), files(),
              f"{LOG}: line 1 holds U+000D CARRIAGE RETURN (CR)")
        fails(listed_log, files({"40.md": a.replace("\n  ", "\u2028  ")}),
              f"{CHANGES}/40.md: line 1 holds U+2028 LINE SEPARATOR")
        fails(listed_log.replace("Some words.", "Some\u2028## words."), files(),
              f"{LOG}: line 3 holds U+2028 LINE SEPARATOR")

    def whitespace_only_breaks_named():
        # A fragment of whitespace and a line break: the scan runs before the
        # empty check, so the character is named with its line, and "empty" too.
        variants = [("CR alone", "\r", "\r"), ("CRLF", "\r\n", "\r")]
        variants += [(LINE_BREAKS[ch], f"  {ch} \n", ch) for ch in LINE_BREAKS if ch != "\r"]
        expect(len(variants) == 10, f"{len(variants)} variants")
        for label, text, ch in variants:
            fails(listed_log, files({"456.md": text}),
                  f"{CHANGES}/456.md: line 1 holds U+{ord(ch):04X} {LINE_BREAKS[ch]}",
                  f"{CHANGES}/456.md: empty")

    def every_file_checked():
        # One problem in each of the three kinds of file: all three named in one run.
        text = fails(listed_log.replace("Some words.", "Some\u2028words."),
                     files({"456.md": "- Entry (#456).\u2029  More.\n"},
                           order=listed_order.replace("7.md", "7.md\x85")),
                     f"{LOG}: line 3 holds U+2028 LINE SEPARATOR",
                     f"{CHANGES}/456.md: line 1 holds U+2029 PARAGRAPH SEPARATOR",
                     f"{CHANGES}/{ORDER}: line 5 holds U+0085 NEXT LINE (NEL)")
        expect(text.count("holds U+") == 3, f"wanted exactly three line-break problems:\n{text}")
        # The same character, U+0085, in all three.
        fails(listed_log.replace("Some words.", "Some\x85words."),
              files({"456.md": "- Entry (#456).\x85  More.\n"},
                    order=listed_order.replace("7.md", "7.md\x85")),
              f"{LOG}: line 3 holds U+0085 NEXT LINE (NEL)",
              f"{CHANGES}/456.md: line 1 holds U+0085 NEXT LINE (NEL)",
              f"{CHANGES}/{ORDER}: line 5 holds U+0085 NEXT LINE (NEL)")
        # Problems of other kinds do not hide each other either: no heading in
        # CHANGELOG.md, a malformed fragment, a wrong name, a gap, a duplicate
        # and a bad order.txt line, all in one run, with the reader's problems.
        fails("# Changelog\n",
              files({"456.md": "", "abc.md": c, "12-2.md": c2, "40-2.md": a},
                    order=listed_order + "forty.md\n"),
              f"{LOG}: no '## Unreleased' heading line",
              f"{CHANGES}/456.md: empty",
              f"{CHANGES}/abc.md: wrong name",
              f"{CHANGES}/12-2.md: no 12.md before it",
              f"{CHANGES}/40-2.md: duplicate",
              f"{CHANGES}/{ORDER}: line 6, 'forty.md', is not a fragment name",
              f"{CHANGES}/41.md: not a regular file",
              problems=[f"{CHANGES}/41.md: not a regular file"])
        # A line break in a file does not stop that file's other checks.
        fails(listed_log, files(order=listed_order.replace("7.md", "7.md\x85") + "9.md\n"),
              f"{CHANGES}/{ORDER}: line 5 holds U+0085", f"{CHANGES}/{ORDER}: line 6 lists 9.md")
        fails(listed_log.replace("## Unreleased", "## Unreleased\u2028"), files(),
              f"{LOG}: line 5 holds U+2028", f"{LOG}: no '## Unreleased' heading line")
        # An order.txt that lists a malformed fragment still has its other lines checked.
        fails(listed_log, files({"456.md": ""}, order=listed_order + "456.md\n\n\n9.md\n"),
              f"{CHANGES}/456.md: empty", f"{CHANGES}/{ORDER}: two blank lines",
              f"{CHANGES}/{ORDER}: line 9 lists 9.md")

    def no_mis_split():
        # The splitter breaks at "\n" only: no other character starts a heading.
        for ch in LINE_BREAKS:
            text = head + "\n- a (#1)." + ch + "## Fake\n\n" + released
            got = split_changelog(text)
            expect(got == (head, released), f"split at U+{ord(ch):04X}: {got!r}")
        # A "## " inside a line, or "##" without its space, is no heading either.
        text = head + "\n- a ## b (#1).\n##Not\n\n" + released
        expect(split_changelog(text) == (head, released), "split inside a line")
        # The heading needs its whole line; "## Unreleased stuff" is not it.
        expect(split_changelog("## Unreleased stuff\n## Unreleased\n") == ("## Unreleased stuff\n## Unreleased\n", ""),
               "matched a longer heading")
        expect(lines_of("a\u2028b\rc\n") == ["a\u2028b\rc\n"], "lines_of split at a non-\\n break")

    cases = [
        ("a matching list passes", matching),
        ("waiting fragments counted", waiting_counted),
        ("drift detected", drift_detected),
        ("malformed fragment or order.txt refused by name", malformed_refused),
        ("duplicate refused", duplicate_refused),
        ("CR, U+2028 and other line breaks refused by name", line_breaks_refused),
        ("whitespace-only fragment's line break named", whitespace_only_breaks_named),
        ("every file checked, every problem reported", every_file_checked),
        ("split at \\n only", no_mis_split),
    ]
    for name, fn in cases:
        try:
            fn()
        except TestFailure as e:
            failures.append(f"{name}: {e}")
        except Exception as e:  # a crash in the script or the test is a failure too
            failures.append(f"{name}: {type(e).__name__}: {e}")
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
    if args == ["--check"]:
        return run(root)
    sys.exit(__doc__)


if __name__ == "__main__":
    sys.exit(main())
