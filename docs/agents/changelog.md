# Changelog: one fragment per entry

CHANGELOG.md's "## Unreleased" list is kept as one fragment per entry in `changes/`, and `python3 -B scripts/changelog.py` checks it (#455). Every pull request used to edit that list, so each merge made the next one rebase and rerun its gate. Now a pull request adds a file and edits nothing shared. The script only reads: it writes, renames and deletes nothing, and it runs only with `-B` (or `PYTHONDONTWRITEBYTECODE=1`) so Python writes no bytecode either.

## In a ticket's pull request

- **Add `changes/<ticket>.md`** holding the entry, written as it should read in CHANGELOG.md: a first line starting with `- `, the rest indented by two spaces, no blank or spaces-only line, no heading (a `#` line, or a line of `=` or `-` under another), one newline at the end and no other line break (no CR, U+2028 or the like). Mention the ticket, as `(#455)`.
- **A second entry for the same ticket** goes in `changes/<ticket>-2.md`, a third in `<ticket>-3.md`, with no gap. One file, one entry.
- **Never edit CHANGELOG.md's Unreleased list or `changes/order.txt`** for a new entry: that brings the conflicts back. To change an entry already in CHANGELOG.md, edit its fragment and the same entry in CHANGELOG.md together (those few pull requests do touch CHANGELOG.md).
- **Check before pushing**: `python3 -B scripts/changelog.py --check` (without `-B` it refuses to run, since Python would write `.pyc` files). It checks every file in full on every run, the line-break scan first, and reports every problem, not only the first. It fails, naming the file, on an empty fragment, a wrong name, an entry that never mentions its ticket, a heading, a second entry in one file, a gap in a ticket's numbering, a duplicate entry, a symbolic link, a missing `changes/order.txt`, or a CR, U+2028, U+2029 or other line break but `\n` in CHANGELOG.md, `changes/order.txt` or a fragment (naming the character and its line). Your new fragment shows as waiting, counted as "N fragment(s) waiting"; that passes.

## Assembling

- **A release assembles the Unreleased list by hand from `changes/` in `order.txt` order, and `--check` verifies the result.** It adds the waiting fragments to `changes/order.txt`, copies each listed fragment into the list in that order, with a blank line wherever `order.txt` has one, moves the list under its version heading, deletes the fragments it holds and leaves `changes/order.txt` with its comment only. An automated assembler is a separate future ticket (#464).
- **Until a release CHANGELOG.md is not complete**; its first line says so, and `--check` prints how many fragments are waiting.
- **`changes/order.txt`** lists the fragments CHANGELOG.md holds, in its order; a blank line there is a blank line in CHANGELOG.md. The 106 entries the list held on 2026-11-30 keep their order and spacing at its bottom. A missing `changes/` or `changes/order.txt` is an error, never an empty list.
- **`--check`**, in CI's `changes` job and `scripts/check.sh`, fails when CHANGELOG.md's Unreleased list is not exactly the listed fragments: a hand edit, an entry added by hand, or a listed fragment edited without the same edit in CHANGELOG.md. It never compares the text above "## Unreleased" or the released sections.
- **`--self-test`** runs the script's own cases in memory, also in CI; it touches no file.

## How the first entries were named

Each entry moved on 2026-11-30 is named by its first parenthesised ticket, `(#N`; an entry with none takes its first `#N`. So an entry ending `(#144, #212)` is `144.md`, and one that names "the #169 text components" with no parentheses is `169.md` (its ticket's other entry is `169-2.md`). Entries that share a ticket are numbered top to bottom.
