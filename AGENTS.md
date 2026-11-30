# openui-rs

## Agent skills

### Issue tracker

Issues live in GitHub Issues on FireBird1998/openui-rs, driven with `gh` as FireBird1998. Older specs and tickets stay in `.scratch/` as history. See `docs/agents/issue-tracker.md`.

### Triage labels

The five default roles, with the same label names. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: `GLOSSARY.md` and `docs/adr/` at the root. See `docs/agents/domain.md`.

### Code search

CodeGraph first: run `scripts/codegraph.sh` once per checkout, then `codegraph explore "<symbols>"` before any grep or file read to find or understand code: one query returns the current source, its callers and what depends on it; `callers`, `impact` and `affected` before changing a symbol or choosing tests. The maintainer has decided every checkout of this repository is indexed. See `docs/agents/codegraph.md`.

### Changelog

A pull request adds its entry as `changes/<ticket>.md` and never edits CHANGELOG.md or `changes/order.txt`; `python3 scripts/changelog.py --check` checks it. A release assembles the Unreleased list by hand from `changes/` in `order.txt` order, and `--check` verifies the result; an automated assembler is a separate future ticket (ticket to follow). See `docs/agents/changelog.md`.
