# Changelog: one fragment per entry

CHANGELOG.md's "## Unreleased" list is assembled from `changes/` by `scripts/changelog.py` (#455). Every pull request used to edit that list, so each merge made the next one rebase and rerun its gate. Now a pull request adds a file and edits nothing shared.

## In a ticket's pull request

- **Add `changes/<ticket>.md`** holding the entry, written as it should read in CHANGELOG.md: a first line starting with `- `, the rest indented by two spaces, no blank or spaces-only line, no heading (a `#` line, or a line of `=` or `-` under another), one newline at the end and no other line break (no CR, U+2028 or the like). Mention the ticket, as `(#455)`.
- **A second entry for the same ticket** goes in `changes/<ticket>-2.md`, a third in `<ticket>-3.md`, with no gap. One file, one entry.
- **Never edit CHANGELOG.md's Unreleased list or `changes/order.txt`**, and don't run `--write`: that edits both and brings the conflicts back. To change an entry already in CHANGELOG.md, edit its fragment, then run `--write` (those few pull requests do touch CHANGELOG.md).
- **Check before pushing**: `python3 scripts/changelog.py --check`. It fails, naming the file, on an empty fragment, a wrong name, an entry that never mentions its ticket, a heading, a second entry in one file, a gap in a ticket's numbering, a duplicate entry, a symbolic link, or a missing `changes/order.txt`. Your new fragment shows as waiting; that passes.

## Assembling

- **`python3 scripts/changelog.py --write`** takes the waiting fragments in: it puts them at the top of the Unreleased list, the highest ticket first (the list reads newest first) and a ticket's entries in their numbered order, a blank line after each, and adds them to `changes/order.txt`. A later entry for a ticket already assembled, say `12-2.md` after `12.md`, is a new entry: it lands at the top, above `12.md`. Run it only at a release, or when the maintainer asks to read the changelog, in a pull request of its own (PM, 2026-11-30): a regular assembling pull request would be one more thing to conflict and watch. Until then CHANGELOG.md is not complete; its first line says so, and `--check` prints how many fragments are waiting.
- **`changes/order.txt`** lists the fragments CHANGELOG.md holds, in its order; a blank line there is a blank line in CHANGELOG.md. The 106 entries the list held on 2026-11-30 keep their order and spacing at its bottom.
- **`--write` changes both files or neither.** It checks everything first (CHANGELOG.md, `changes/` and `changes/order.txt` are a regular file, folder and file, writable, none a symbolic link), writes each new file beside the old one and renames it into place; on any failure it puts back what it renamed and exits 1 with one line. A missing `changes/` or `changes/order.txt` is an error, never an empty list.
- **`--check`**, in CI's `changes` job and `scripts/check.sh`, fails when CHANGELOG.md's Unreleased list is not exactly the listed fragments: a hand edit, an entry added by hand, or a fragment edited without `--write`.
- **`--self-test`** runs the script's own cases in a temporary folder, also in CI.
- **A release** runs `--write`, moves the list under its version heading, deletes the fragments it holds and leaves `changes/order.txt` with its comment only. Released sections are never touched by the script.

## How the first entries were named

Each entry moved on 2026-11-30 is named by its first parenthesised ticket, `(#N`; an entry with none takes its first `#N`. So an entry ending `(#144, #212)` is `144.md`, and one that names "the #169 text components" with no parentheses is `169.md` (its ticket's other entry is `169-2.md`). Entries that share a ticket are numbered top to bottom.
