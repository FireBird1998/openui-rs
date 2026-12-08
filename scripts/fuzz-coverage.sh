#!/usr/bin/env bash
# Coverage-guided fuzzing (cargo-fuzz, on the nightly toolchain): runs the
# targets in fuzz/fuzz_targets/ from seeds taken out of the conformance corpus,
# with the dictionary in fuzz/openui.dict. A crash, a panic or an input over the
# time limit stops a target and leaves the input in its artifacts folder.
#
#   scripts/fuzz-coverage.sh [--seconds N] [--findings DIR] [target...]
#
# With no targets it runs them all, in parallel. --seconds bounds each target
# (default 60); a full night is about 28800. --findings puts the artifacts and
# logs in DIR, as hunts do, instead of fuzz/artifacts/<target>/.
#
# Inputs stay under 8 KB, the size of a long model response: smaller inputs
# run faster, so the fuzzer explores more.
#
# The caps make slowness and memory a finding, not a pass (openui-rs #10): an
# input over 2 s, a single allocation over 512 MB or a process over 1 GB stops
# the target and leaves the input. Every limit the core has (ADR 0001) bounds
# an input's work and memory well under them, even in a fuzz build with debug
# assertions; the slow inputs of the lang-core 1.1 long runs (18.5 s and 12.5
# s then) now replay in milliseconds. The targets also check that a result
# past a limit is flagged and stays bounded (fuzz/fuzz_targets/checks.rs).
#
# Built without AddressSanitizer (`-s none`): the core forbids unsafe code, so
# the sanitizer has nothing to catch, and over a long run its bookkeeping grows
# without bound. GitHub's 5-hour runs of parse and merge stopped at the 4 GB
# limit that way. Without it memory stays flat (35 MB over 2.3 million merge
# inputs) and inputs run twice as fast.
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

seconds=60
findings=""
targets=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --seconds) seconds="$2"; shift 2 ;;
    --findings) findings="$2"; shift 2 ;;
    -*) echo "usage: scripts/fuzz-coverage.sh [--seconds N] [--findings DIR] [target...]" >&2; exit 2 ;;
    *) targets+=("$1"); shift ;;
  esac
done
[[ ${#targets[@]} -gt 0 ]] || targets=(parse stream merge serialize json query pattern)

cargo +nightly fuzz build -s none > /dev/null 2>&1 || { cargo +nightly fuzz build -s none; exit 1; }

# Seeds: corpus programs for parsing and streaming (a stream's first byte is
# its chunk plan), program-and-patch pairs for merging, parse results for
# converting back to source and for JSON, and the committed query manager
# scenarios, one file each, for the query target.
seed() {
  local target="$1" dir="fuzz/corpus/$1" fresh=""
  mkdir -p "$dir"
  [[ -n "$(ls -A "$dir")" ]] || fresh=1
  # The slow inputs of the lang-core 1.1 long runs, shrunk, join every corpus,
  # new or kept, so each run replays them within the caps.
  case "$target" in
    parse) cp crates/openui-lang/tests/slow/*.oui "$dir/" ;;
    stream)
      for f in crates/openui-lang/tests/slow/*.oui; do
        { printf '\000'; cat "$f"; } > "$dir/slow-$(basename "$f")"
      done ;;
    query)
      # Copied in on every run, like the slow inputs, so a grown corpus keeps them.
      python3 -I - "$dir" conformance/{query-scenarios,query-runs,query-refresh,query-readers,query-reader-fixes,mutation-scenarios}.json <<'PY'
import hashlib, json, sys
from pathlib import Path

out = Path(sys.argv[1])
for source in map(Path, sys.argv[2:]):
    for scenario in json.loads(source.read_text(encoding="utf-8")):
        data = json.dumps(scenario, separators=(",", ":"), ensure_ascii=True).encode("ascii")
        if len(data) > 8192 or len(scenario["steps"]) > 64:
            raise ValueError(f"{source}: {scenario['name']} exceeds the query fuzz bounds")
        name = hashlib.sha256(scenario["name"].encode("utf-8")).hexdigest()[:16]
        (out / f"{source.stem}-{name}.json").write_bytes(data)
PY
      return $? ;;
  esac
  [[ -n "$fresh" ]] || return 0
  case "$target" in
    parse) find conformance/cases conformance/imported/cases -name '*.oui' -size -8k -exec cp {} "$dir/" \; ;;
    stream)
      find conformance/cases conformance/imported/cases -name '*.oui' -size -8k | while read -r f; do
        { printf '\007'; cat "$f"; } > "$dir/$(basename "$f")"
      done ;;
    merge)
      python3 -I - "$dir" conformance/merge.json conformance/imported/merge.json <<'PY'
import hashlib, json, sys
out = sys.argv[1]
for path in sys.argv[2:]:
    for case in json.load(open(path))["cases"]:
        if "existing" in case and "patch" in case:
            data = (case["existing"] + "\0" + case["patch"]).encode()
            open(f"{out}/{hashlib.sha1(data).hexdigest()[:12]}", "wb").write(data)
PY
      ;;
    serialize | json) find conformance/golden -name '*.oneshot.json' -size -64k -exec cp {} "$dir/" \; ;;
    pattern)
      # Each golden row as pattern, zero byte, value, in the core's strings:
      # a lone surrogate is its stand-in, U+10F800 + unit - U+D800.
      python3 -I - "$dir" conformance/pattern-golden.tsv conformance/pattern-golden-counted.tsv <<'PY'
import hashlib, json, sys
out = sys.argv[1]
core = lambda s: "".join(chr(0x10F800 + ord(c) - 0xD800) if 0xD800 <= ord(c) <= 0xDFFF else c for c in s)
for path in sys.argv[2:]:
    for line in open(path, encoding="ascii"):
        if line.startswith("#"):
            continue
        _, _, _, pattern, value = line.rstrip("\n").split("\t")
        data = (core(json.loads(pattern)) + "\0" + core(json.loads(value))).encode()
        open(f"{out}/{hashlib.sha1(data).hexdigest()[:12]}", "wb").write(data)
PY
      ;;
  esac
}

pids=()
for target in "${targets[@]}"; do
  seed "$target" || exit 1
  out="${findings:-fuzz/artifacts/$target}"
  mkdir -p "$out"
  prefix="$out/"
  [[ -z "$findings" ]] || prefix="$out/coverage-$target-"
  echo "Fuzzing $target for $seconds s"
  cargo +nightly fuzz run -s none "$target" "fuzz/corpus/$target" -- \
    -dict=fuzz/openui.dict -timeout=2 -malloc_limit_mb=512 -rss_limit_mb=1024 -max_len=8192 -max_total_time="$seconds" \
    -print_final_stats=1 -artifact_prefix="$prefix" > "$out/coverage-$target.log" 2>&1 &
  pids+=($!)
done
status=0
for i in "${!pids[@]}"; do
  target="${targets[$i]}"
  log="${findings:-fuzz/artifacts/$target}/coverage-$target.log"
  if wait "${pids[$i]}"; then
    result="clean"
  else
    result="FOUND SOMETHING (see $log)"
    status=1
  fi
  runs="$(grep -o 'stat::number_of_executed_units: *[0-9]*' "$log" | grep -o '[0-9]*$' || echo '?')"
  cov="$(grep -o 'cov: [0-9]*' "$log" | tail -1 | grep -o '[0-9]*' || echo '?')"
  echo "$target: $runs inputs, coverage $cov, $result"
done
exit $status
