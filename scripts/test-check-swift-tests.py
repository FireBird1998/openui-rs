#!/usr/bin/env python3
"""Exercise the Swift completeness gate, including successful-but-truncated runners."""
import json
import os
import re
import runpy
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

SCRIPT = Path(__file__).with_name("check-swift-tests.py")
CHAT_PACKAGE = SCRIPT.resolve().parents[1] / "tools/chat"
TOKEN_WARNING = "synthetic MCP credentials reached test output"
REDACTION = "[redacted MCP test token]"
ONE = "Example.Parent/Child/one()"
TWO = "Example.Parent/Child/two(_:)"
THREE = "Other.Suite/three()"
TWO_TARGETS = f"{ONE}\n{TWO}\n{THREE}\n"
NATIVE_PACKAGE = SCRIPT.resolve().parents[1] / "swift/OpenUINative"
NATIVE = "OpenUINativeTests"
# The suite the gate runs on its own, and the run's name in the gate's output.
STALL_RUN = f"{NATIVE}.MainThreadStallTests"
STALL_NAME = "largeToolResultDelivery()"
STALL = f"{STALL_RUN}/{STALL_NAME}"
# The watchdog's own suite, which also runs on its own: its exit tests hold
# pool threads in blocking reads of their children, as the stall test does.
WATCHDOG_RUN = f"{NATIVE}.NativeTestWatchdogTests"
WATCHDOG_NAME = "aBodyThatRunsPastTheBoundFiresAndIsNamed()"
WATCHDOG = f"{WATCHDOG_RUN}/{WATCHDOG_NAME}"
# The test names whose suites run on their own, and their test IDs.
ALONE = {STALL_NAME: STALL, WATCHDOG_NAME: WATCHDOG}
# The native invocations in the gate's order.
NATIVE_ORDER = [NATIVE, STALL_RUN, WATCHDOG_RUN]
# A test ID each native invocation selects, by run name.
PROBES = {NATIVE: f"{NATIVE}.Suite/x()", STALL_RUN: STALL, WATCHDOG_RUN: WATCHDOG}


def selected_by(argv, key):
    """Whether a `swift test` invocation's --filter and --skip select key."""
    skips = [argv[i + 1] for i, arg in enumerate(argv) if arg == "--skip"]
    return (re.search(argv[argv.index("--filter") + 1], key) is not None
            and not any(re.search(skip, key) for skip in skips))
# Shared by the fake `swift` commands. Like SwiftPM (run 46083290042,
# reproduced with Xcode 27.2), a --filter run reports only the matching tests
# and its target's summary, and each filtered-out target still writes a
# passing zero-test summary to the event stream. A summary's fixture-only
# "target" names its target. also maps a target to extra event lines its own
# filtered invocation reports regardless of the filter. mode changes the
# filtered invocation: "count" and "result" rewrite its own summary, "empty"
# is how many zero-test summaries each filtered-out target writes (default 1)
# and "empty_result" their result. Each invocation's arguments are appended
# to invocations.jsonl.
FAKE_RUN = """
import json, re
with Path(__file__).with_name('invocations.jsonl').open('a') as invocations:
    invocations.write(json.dumps(sys.argv[1:]) + '\\n')

def selects(key):
    # Like Swift Testing: a test runs when --filter matches its ID and no
    # --skip does.
    if '--filter' not in sys.argv:
        return True
    skips = [sys.argv[i + 1] for i, arg in enumerate(sys.argv) if arg == '--skip']
    return (re.search(sys.argv[sys.argv.index('--filter') + 1], key) is not None
            and not any(re.search(skip, key) for skip in skips))

def run_log(log, also, mode=None):
    mode = mode or {}
    if '--filter' not in sys.argv:
        return log
    payloads = [json.loads(line)['payload'] for line in log.splitlines()]
    tests = {payload['testID'].rsplit('/', 1)[0] for payload in payloads if 'testID' in payload}
    kept = []
    for line, payload in zip(log.splitlines(keepends=True), payloads):
        if payload['kind'] == 'runEnded' and 'target' in payload:
            target = payload['target']
            own = [test for test in tests if test.startswith(target + '.')]
            ran = [test for test in own if selects(test)]
            if ran:
                # A filter that selects only part of the target reports the
                # tests it ran.
                if len(ran) != len(own) or not selects(target + '.'):
                    line = re.sub(r'with [0-9]+ tests', f"with {len(ran)} tests", line)
                if 'count' in mode:
                    line = re.sub(r'with [0-9]+ tests', f"with {mode['count']} tests", line)
                if 'result' in mode:
                    line = line.replace(' passed after', ' ' + mode['result'] + ' after')
                kept.append(line)
            else:
                text = f"Test run with 0 tests in 0 suites {mode.get('empty_result', 'passed')} after 0.001 seconds."
                empty = {'kind': 'event', 'payload': {'kind': 'runEnded', 'messages': [{'text': text}]}}
                kept += [json.dumps(empty) + '\\n'] * mode.get('empty', 1)
            continue
        key = payload['testID'] if 'testID' in payload else payload.get('target', '') + '.'
        if selects(key):
            kept.append(line)
    kept += [extra for target, extra in also.items() if selects(target + '.')]
    return ''.join(kept)
"""
RUN_WITH_SHORT_DEADLINE = """
import runpy
import sys

script, runner = sys.argv[1:]
gate = runpy.run_path(script)
try:
    gate['run_swift']([sys.executable, '-c', runner], 'test summaries', 2, stream=True)
except gate['IncompleteRun'] as error:
    sys.exit(str(error))
"""
RUN_GATE_WITH_GLOBALS = """
import json
import runpy
import sys

script, package, overrides, *options = sys.argv[1:]
gate = runpy.run_path(script)
gate['check_package'].__globals__.update(json.loads(overrides))
sys.exit(gate['main']([package, *options]))
"""
RUN_GATE_WITH_CONTROLLED_READS = """
import os
import runpy
import sys

script, package, read_size = sys.argv[1:]
gate = runpy.run_path(script)
original_read = os.read

def read(fd, size):
    return original_read(fd, min(size, int(read_size)) if size == 65536 else size)

os.read = read
gate['check_package'].__globals__['RUN_TIMEOUT'] = 2
sys.exit(gate['main']([package]))
"""


def event(kind, test=None, text=None):
    payload = {"kind": kind, "messages": [{"text": text}] if text else []}
    if test is not None:
        payload["testID"] = f"{test}/Fixture.swift:1:1"
    return {"kind": "event", "payload": payload}


def finished(*tests):
    return [event("testEnded", test) for test in tests]


def cancelled(test, name, reason):
    """The records of a test cancelled as it starts, naming reason. Swift
    Testing gives a cancelled case of a parameterized test no message, so the
    trait records a known issue naming the reason first (Swift 6.4)."""
    if name.endswith(":)"):
        issue = event("issueRecorded", test)
        issue["payload"]["messages"] = [{"text": "Issue recorded"}, {"text": reason}, {"text": reason}]
        issue["payload"]["issue"] = {"isKnown": True}
        return [issue, event("testCaseCancelled", test),
                event("testEnded", test, f"Test {name} with 1 test case passed after 0.004 seconds with 1 known issue.")]
    return [event("testCancelled", test),
            event("testEnded", test, f'Test {name} was cancelled after 0.009 seconds: "{reason}"')]


def summary(count, result="passed", target=None):
    record = event("runEnded", text=f"Test run with {count} tests in 1 suite {result} after 0.1 seconds.")
    if target is not None:
        record["payload"]["target"] = target
    return record


def native_ids(names):
    """Test IDs for names: each in its own suite of OpenUINativeTests, the
    stall and watchdog tests in theirs."""
    return [ALONE.get(name, f"{NATIVE}.Suite{i}/{name}") for i, name in enumerate(names)]


def target_summaries(tests, result="passed"):
    counts = {}
    for test in tests:
        counts[test.split(".", 1)[0]] = counts.get(test.split(".", 1)[0], 0) + 1
    return [summary(count, result, target) for target, count in counts.items()]


def event_log(events):
    return "".join(json.dumps(record) + "\n" for record in events)


class SwiftTestGate(unittest.TestCase):
    def test_total_deadline_bounds_cleanup_after_a_blocked_audit(self):
        # No process starts between the gate's start and the blocked audit:
        # discovery and the summary run are replaced in-process, so the deadline
        # cannot fire before the audit blocks, however slow the host. A 3 s
        # deadline gives a 0.3 s cleanup reserve (GATE_TIMEOUT / 10) between
        # the soft and hard alarms, so a short stall while unwinding cannot let
        # the hard exit fire before cleanup starts.
        # Run 46011887659 failed when a subprocess-based discovery outlasted
        # the soft deadline. Elapsed time is measured from the gate's own
        # start, not from interpreter start-up.
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fixture = f"""
import os, runpy, sys, time
from pathlib import Path

script, root = sys.argv[1:]
gate = runpy.run_path(script)["main"]
globals_ = gate.__globals__
globals_["GATE_TIMEOUT"] = 3.0
tempfile = globals_["tempfile"]

def run_swift(command, waiting_for, timeout, **options):
    if "list" in command:
        return 0, {ONE!r} + "\\n"
    os.mkfifo(command[-1])  # The audit's open() then blocks with no writer.
    return 0, ""

class SlowCleanup(tempfile.TemporaryDirectory):
    def __exit__(self, *args):
        Path(root, "cleanup-started").touch()
        time.sleep(6)
        super().__exit__(*args)

globals_["run_swift"] = run_swift
tempfile.TemporaryDirectory = SlowCleanup
Path(root, "gate-started").write_text(repr(time.time()))
sys.exit(gate([root]))
"""
            env = {**os.environ, "TMPDIR": str(root)}
            gate = subprocess.run([sys.executable, "-c", fixture, str(SCRIPT), str(root)],
                                  env=env, capture_output=True, text=True, timeout=15)
            ended = time.time()
            self.assertEqual(gate.returncode, 1, gate.stderr)
            self.assertEqual(gate.stderr.strip().splitlines()[-1],
                             "Swift test gate: INCOMPLETE: total gate deadline reached during cleanup")
            self.assertNotIn("total gate deadline reached while running", gate.stderr)
            self.assertTrue((root / "cleanup-started").is_file(), gate.stderr)
            # Cleanup never finished: its directory and FIFO are still there.
            self.assertTrue(any(path.is_fifo() for path in root.glob("swift-test-gate-*/events*.jsonl")))
            # The hard exit comes 3 s after the gate starts; an uncut cleanup
            # would end at least 8.7 s after it (2.7 s soft alarm + 6 s sleep).
            self.assertLess(ended - float((root / "gate-started").read_text()), 4.5)

    def run_viewer_gate(self, incomplete, link_status=0):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "scripts").mkdir()
            (root / "tools/viewer/Requests").mkdir(parents=True)
            for name in ["check-viewer.sh", "check-swift-tests.py"]:
                (root / "scripts" / name).write_text(SCRIPT.with_name(name).read_text())
            (root / "tools/viewer/Requests/sync-recorded-streams.py").write_text("")
            (root / "scripts/test-check-swift-tests.py").write_text("")
            (root / "scripts/check-chat-linkage.py").write_text(f"raise SystemExit({link_status})\n")
            binding = root / "scripts/viewer.sh"
            binding.write_text("#!/bin/sh\nexit 0\n")
            binding.chmod(0o755)
            swift = root / "swift"
            packages = {}
            for package in ("swift/OpenUINative", "tools/viewer", "tools/chat"):
                if package == "swift/OpenUINative":
                    tests = [f"{NATIVE}.Suite/{name}" for name in self.NATIVE_TESTS] + list(ALONE.values())
                    summaries = target_summaries(tests)
                else:
                    tests = [f"Example.Suite/{name}" for name in ("one()", "two()")]
                    summaries = [summary(len(tests))]
                records = (finished(*tests) + summaries if package != incomplete
                           else [event("testStarted", tests[0])])
                packages[package] = ("\n".join(tests), event_log(records))
            swift.write_text(f"#!{sys.executable}\nfrom pathlib import Path\nimport sys\n"
                             "if 'build' in sys.argv: sys.exit(0)\n"
                             "if '--driver-mode=swiftc' in sys.argv:\n"
                             "    program = Path(sys.argv[sys.argv.index('-o') + 1])\n"
                             "    program.write_text('#!/bin/sh\\nexec ' + repr(str(Path(__file__).resolve())) + ' -e probe\\n')\n"
                             "    program.chmod(0o755)\n"
                             "    sys.exit(0)\n"
                             "if '-e' in sys.argv: print('present unlocked'); sys.exit(0)\n"
                             f"{FAKE_RUN}\n"
                             f"packages = {packages!r}\n"
                             "inventory, log = packages[sys.argv[sys.argv.index('--package-path') + 1]]\n"
                             "if 'list' in sys.argv:\n"
                             "    print(inventory)\n"
                             "else:\n"
                             "    Path(sys.argv[sys.argv.index('--event-stream-output-path') + 1])"
                             ".write_text(run_log(log, {}))\n")
            swift.chmod(0o755)
            return subprocess.run(["bash", str(root / "scripts/check-viewer.sh")],
                                  env={**os.environ, "PATH": str(root) + os.pathsep + os.environ["PATH"]},
                                  capture_output=True, text=True)

    def test_viewer_gate_checks_viewer_after_incomplete_native_tests(self):
        result = self.run_viewer_gate("swift/OpenUINative")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("INCOMPLETE", result.stderr)
        self.assertIn("tools/viewer declares 2 tests", result.stdout)
        self.assertIn("complete 2/2", result.stdout)

    def test_viewer_gate_rejects_incomplete_viewer_tests(self):
        result = self.run_viewer_gate("tools/viewer")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("INCOMPLETE", result.stderr)
        self.assertIn("tools/viewer declares 2 tests", result.stdout)

    def test_viewer_gate_rejects_incomplete_chat_app_tests(self):
        result = self.run_viewer_gate("tools/chat")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("INCOMPLETE", result.stderr)
        self.assertIn("tools/chat declares 2 tests", result.stdout)

    def test_viewer_gate_passes_only_when_every_package_finishes(self):
        result = self.run_viewer_gate("no-package")
        self.assertEqual(result.returncode, 0, result.stderr)
        native_count = len(self.NATIVE_TESTS) + len(ALONE)  # and the stall and watchdog tests
        self.assertIn(f"complete {native_count}/{native_count}", result.stdout)
        self.assertEqual(result.stdout.count("complete 2/2"), 2)

    def test_viewer_gate_rejects_failed_chat_linkage(self):
        result = self.run_viewer_gate("no-package", link_status=1)
        self.assertEqual(result.returncode, 1)
        self.assertIn("tools/chat declares 2 tests", result.stdout)

    def test_chat_gate_rejects_and_redacts_tokens_in_successful_test_output(self):
        for stream, token in (("stdout", "synthetic-access-1"), ("stderr", "synthetic-refresh-2")):
            with self.subTest(stream=stream):
                leak = f"OAuth reply: {token}\n"
                result = self.run_gate(
                    finished(ONE, TWO) + [summary(2)], package=CHAT_PACKAGE,
                    output=leak if stream == "stdout" else "",
                    stderr=leak if stream == "stderr" else "",
                )
                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertIn(TOKEN_WARNING, result.stderr)
                self.assertNotIn(token, result.stdout + result.stderr)
                self.assertIn(f"OAuth reply: {REDACTION}\n", result.stdout)

    def test_chat_gate_redacts_tokens_across_chunk_and_utf8_boundaries(self):
        result = self.run_gate(finished(ONE, TWO) + [summary(2)], package=CHAT_PACKAGE, read_size=1,
                               output="◇ synthetic-access-123synthetic-refresh-456✔\n")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn(TOKEN_WARNING, result.stderr)
        self.assertIn(f"◇ {REDACTION}{REDACTION}✔\n", result.stdout)

    def test_chat_gate_redacts_a_token_at_eof(self):
        events = finished(ONE, TWO) + [summary(2)]
        result = self.run_gate(events, package=CHAT_PACKAGE, output="OAuth reply: synthetic-access-123")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn(TOKEN_WARNING, result.stderr)
        # The redacted tail is flushed before the gate's next line, which is
        # now the invocation's timing line rather than the summary line.
        self.assertIn(f"OAuth reply: {REDACTION}Swift test gate: ", result.stdout)
        self.assertNotIn("synthetic-access", result.stdout)

        result = self.run_gate(events, package=CHAT_PACKAGE, output="pending: synthetic-refresh-")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("pending: synthetic-refresh-Swift test gate: ", result.stdout)
        self.assertIn("Swift test gate: complete 2/2", result.stdout)

    def test_chat_gate_redacts_timeout_tail(self):
        # A raw tail would clip the prefix and leave digits that a second
        # regex pass over the diagnostic could no longer recognize.
        result = self.run_gate([], package=CHAT_PACKAGE, read_size=65536, hang=True,
                               stderr="OAuth reply: synthetic-refresh-" + "7" * 600)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("timed out after 2s waiting for", result.stderr)
        self.assertIn(f"; last output: OAuth reply: {REDACTION}", result.stderr)
        self.assertIn(TOKEN_WARNING, result.stderr)
        self.assertIn(f"OAuth reply: {REDACTION}", result.stdout)

    def test_non_chat_gate_forwards_token_like_output_unchanged(self):
        output = "◇ synthetic-access-123synthetic-refresh-456✔\n"
        result = self.run_gate(finished(ONE, TWO) + [summary(2)], read_size=1, output=output)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stderr, "")
        self.assertIn(output, result.stdout)

    def test_chat_gate_rejects_tokens_only_in_event_messages(self):
        token = "synthetic-refresh-123"
        records = [event("issueRecorded", ONE, f"OAuth reply: {token}"), *finished(ONE, TWO), summary(2)]
        log = event_log(records).replace(token, r"synthetic-refresh-12\u0033")
        result = self.run_gate(records, package=CHAT_PACKAGE, log=log)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn(TOKEN_WARNING, result.stderr)
        self.assertIn("complete 2/2", result.stdout)
        self.assertNotIn(token, result.stdout + result.stderr)

    def test_chat_gate_redacts_event_ids_in_audit_errors(self):
        token = "synthetic-access-123"
        result = self.run_gate(finished(ONE, f"Example.Suite/{token}()") + [summary(2)], package=CHAT_PACKAGE)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn(f"unexpected=['Example.Suite/{REDACTION}()']", result.stderr)
        self.assertIn(TOKEN_WARNING, result.stderr)
        self.assertNotIn(token, result.stdout + result.stderr)

    def test_chat_gate_redacts_discovery_stderr(self):
        result = self.run_gate(finished(ONE, TWO) + [summary(2)], package=CHAT_PACKAGE,
                               discovery_stderr="Build log: synthetic-access-123\n")
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn(f"Build log: {REDACTION}\n", result.stderr)
        self.assertIn(TOKEN_WARNING, result.stderr)
        self.assertIn("complete 2/2", result.stdout)

    def run_gate(self, events, status=0, inventory=f"{ONE}\n{TWO}\n", package="example",
                 screen="present", locked=False, probe=None, github=False, output="", stderr="",
                 discovery_stderr="", read_size=None, hang=False, log=None, also=None, options=(), per_target=None,
                 overrides=None, probe_build_status=0, probe_sleep=0):
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            swift = directory / "swift"
            if log is None:
                log = event_log(events)
            also = {target: event_log(records) for target, records in (also or {}).items()}
            if probe is None:
                probe = f"{screen} {'locked' if locked else 'unlocked'}" if screen else ""
            swift.write_text(f"#!{sys.executable}\nfrom pathlib import Path\nimport sys\nimport time\n"
                             "if '--driver-mode=swiftc' in sys.argv:\n"
                             "    builds = Path(__file__).with_name('probe-builds')\n"
                             "    builds.write_text(str(int(builds.read_text()) + 1 if builds.exists() else 1))\n"
                             f"    if {probe_build_status!r}: sys.exit({probe_build_status!r})\n"
                             "    program = Path(sys.argv[sys.argv.index('-o') + 1])\n"
                             "    program.write_text('#!/bin/sh\\nexec ' + repr(str(Path(__file__).resolve())) + ' -e probe\\n')\n"
                             "    program.chmod(0o755)\n"
                             "    sys.exit(0)\n"
                             "if '-e' in sys.argv:\n"
                             "    probes = Path(__file__).with_name('probes')\n"
                             "    seen = int(probes.read_text()) if probes.exists() else 0\n"
                             "    probes.write_text(str(seen + 1))\n"
                             f"    time.sleep({probe_sleep!r})\n"
                             f"    print({probe!r})\n"
                             "    sys.exit(0)\n"
                             f"{FAKE_RUN}\n"
                             "if 'list' in sys.argv:\n"
                             f"    print({inventory!r}, end='')\n"
                             f"    print({discovery_stderr!r}, end='', file=sys.stderr)\n"
                             "    sys.exit(0)\n"
                             f"print({output!r}, end='', flush=True)\n"
                             f"print({stderr!r}, end='', file=sys.stderr, flush=True)\n"
                             # per_target gives one filtered invocation its own exit
                             # status, summary result or sleep.
                             "mode = {}\n"
                             "if '--filter' in sys.argv:\n"
                             f"    mode = next((m for t, m in {per_target or {}!r}.items()"
                             " if selects(t + '.')), {})\n"
                             f"run = run_log({log!r}, {also!r}, mode)\n"
                             "Path(sys.argv[sys.argv.index('--event-stream-output-path') + 1]).write_text(run)\n"
                             f"if {hang!r}: time.sleep(8)\n"
                             "time.sleep(mode.get('sleep', 0))\n"
                             f"sys.exit(mode.get('status', {status}))\n")
            swift.chmod(0o755)
            command = [sys.executable, str(SCRIPT), package, *options]
            if read_size is not None:
                command = [sys.executable, "-c", RUN_GATE_WITH_CONTROLLED_READS, str(SCRIPT), package, str(read_size)]
            elif overrides is not None:
                command = [sys.executable, "-c", RUN_GATE_WITH_GLOBALS, str(SCRIPT), str(package),
                           json.dumps(overrides), *options]
            result = subprocess.run(command,
                                    env={**os.environ, "GITHUB_ACTIONS": str(github).lower(),
                                         "PATH": str(directory) + os.pathsep + os.environ["PATH"]},
                                    capture_output=True, text=True, timeout=6)
            invocations = directory / "invocations.jsonl"
            result.invocations = ([json.loads(line) for line in invocations.read_text().splitlines()]
                                  if invocations.exists() else [])
            return result

    MENU_TESTS = (
        "pickingFromItsMenuWritesItsBinding()", "pickingInAFormWritesItsField()",
        "aSelectsRulesAreChecked()", "selectingTheAlreadySelectedValueDoesNotApplyItsTransform()",
        "everyOptionOfALongSelectIsInItsMenuAndTheLastCanBePicked()",
    )
    DISPLAY_TESTS = MENU_TESTS
    NATIVE_TESTS = DISPLAY_TESTS

    def menu_run(self, skips, reasons=None, names=None, drop=(), cancels=(), alone=tuple(ALONE), **options):
        """cancels are tests cancelled as they start, naming the missing
        display unless reasons says otherwise. alone adds the stall and watchdog tests, whose suites the gate runs
        on their own."""
        if names is None:
            names = (*self.NATIVE_TESTS, "ordinary()")
        names = (*names, *alone)
        if reasons is None:
            reasons = {}
        tests = native_ids(names)
        ids = dict(zip(names, tests))
        records = finished(*(test for name, test in zip(names, tests) if name not in skips + drop + cancels))
        for name in skips:
            reason = reasons.get(name, "No macOS display is available")
            records.append(event("testSkipped", ids[name], f'Test {name} skipped: "{reason}"'))
        for name in cancels:
            reason = reasons.get(name, "No macOS display is available")
            records += cancelled(ids[name], name, reason)
        return self.run_gate(records + target_summaries(tests), inventory="\n".join(tests),
                             package=NATIVE_PACKAGE, **options)

    def native_test_runs(self, result):
        """The gate's test invocations, in order, by the run (a target, or
        the stall suite) whose tests their filter and skips select."""
        runs = {}
        for argv in result.invocations:
            if "--event-stream-output-path" not in argv:
                continue
            self.assertIn("--filter", argv)
            selected = [run for run, probe in PROBES.items() if selected_by(argv, probe)]
            self.assertEqual(len(selected), 1, argv)
            self.assertNotIn(selected[0], runs)
            runs[selected[0]] = argv
        return runs

    def test_native_target_stays_parallel(self):
        result = self.menu_run(())
        self.assertEqual(result.returncode, 0, result.stderr)
        runs = self.native_test_runs(result)
        self.assertEqual(list(runs), NATIVE_ORDER)
        self.assertNotIn("--no-parallel", runs[NATIVE])
        self.assertNotIn("--parallel", runs[NATIVE])
        self.assertIn(f"{NATIVE}: ", result.stdout)
        # Discovery lists the whole package, unfiltered.
        listing = [argv for argv in result.invocations if "list" in argv]
        self.assertEqual(len(listing), 1)
        self.assertNotIn("--filter", listing[0])

    def test_the_main_thread_stall_suite_runs_alone_after_the_parallel_native_run(self):
        # Its exit test holds three Swift concurrency threads in blocking
        # reads while the child runs; on GitHub's 3-core runner that was the
        # whole pool and starved the parallel run's other tests (#256).
        result = self.menu_run(())
        self.assertEqual(result.returncode, 0, result.stderr)
        runs = self.native_test_runs(result)
        self.assertEqual(list(runs), NATIVE_ORDER)
        # The parallel run skips the suite and nothing else of its target.
        self.assertIn("--skip", runs[NATIVE])
        self.assertFalse(selected_by(runs[NATIVE], STALL))
        self.assertFalse(selected_by(runs[NATIVE], f"{STALL_RUN}/another()"))
        for test in (f"{NATIVE}.Suite0/ordinary()", f"{STALL_RUN}Too/ordinary()", f"{NATIVE}.Main/ordinary()"):
            self.assertTrue(selected_by(runs[NATIVE], test), test)
        # Its own invocation selects only the suite, one test at a time.
        self.assertIn("--no-parallel", runs[STALL_RUN])
        self.assertNotIn("--skip", runs[STALL_RUN])
        self.assertTrue(selected_by(runs[STALL_RUN], f"{STALL_RUN}/another()"))
        for test in (f"{NATIVE}.Suite0/ordinary()", f"{STALL_RUN}Too/ordinary()", WATCHDOG):
            self.assertFalse(selected_by(runs[STALL_RUN], test), test)
        self.assertIn(f"{NATIVE_PACKAGE} {STALL_RUN}: 1 tests, --filter ", result.stdout)
        count = len(self.NATIVE_TESTS) + 1 + len(ALONE)
        self.assertIn(f"complete {count}/{count}; summary passed; runner exit 0\n", result.stdout)

    def test_the_stall_suite_must_be_declared(self):
        # Renaming or removing it would otherwise put a stall measurement
        # back into the parallel run unnoticed.
        result = self.menu_run((), alone=(WATCHDOG_NAME,))
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn(f"{STALL_RUN} declares no tests; update NATIVE_RUNS", result.stderr)
        self.assertEqual([argv for argv in result.invocations if "--event-stream-output-path" in argv], [])

    def test_the_watchdog_suite_runs_alone_after_the_stall_suite(self):
        # Each of its exit tests holds one or two Swift concurrency threads in
        # blocking reads of its child for 3-18 s; on GitHub's 3-core runner
        # two overlapping ones can block the parallel run's whole pool, as
        # the stall test did (#254, follow-up of 0a38749e).
        result = self.menu_run(())
        self.assertEqual(result.returncode, 0, result.stderr)
        runs = self.native_test_runs(result)
        self.assertEqual(list(runs), NATIVE_ORDER)
        # The parallel run skips both suites and nothing else of its target.
        self.assertEqual(runs[NATIVE].count("--skip"), 2)
        for test in (WATCHDOG, f"{WATCHDOG_RUN}/another()", STALL):
            self.assertFalse(selected_by(runs[NATIVE], test), test)
        for test in (f"{NATIVE}.Suite0/ordinary()", f"{WATCHDOG_RUN}Too/ordinary()", f"{NATIVE}.Native/x()"):
            self.assertTrue(selected_by(runs[NATIVE], test), test)
        # Its own invocation selects only the suite, one test at a time.
        self.assertIn("--no-parallel", runs[WATCHDOG_RUN])
        self.assertNotIn("--skip", runs[WATCHDOG_RUN])
        self.assertTrue(selected_by(runs[WATCHDOG_RUN], f"{WATCHDOG_RUN}/another()"))
        for test in (f"{NATIVE}.Suite0/ordinary()", f"{WATCHDOG_RUN}Too/ordinary()", STALL):
            self.assertFalse(selected_by(runs[WATCHDOG_RUN], test), test)
        self.assertIn(f"{NATIVE_PACKAGE} {WATCHDOG_RUN}: 1 tests, --filter ", result.stdout)
        # The stall suite's own run does not select the watchdog suite either.
        self.assertFalse(selected_by(runs[STALL_RUN], WATCHDOG))

    def test_the_watchdog_suite_must_be_declared(self):
        result = self.menu_run((), alone=(STALL_NAME,))
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn(f"{WATCHDOG_RUN} declares no tests; update NATIVE_RUNS", result.stderr)
        self.assertEqual([argv for argv in result.invocations if "--event-stream-output-path" in argv], [])

    def test_a_watchdog_test_another_run_also_runs_fails(self):
        for invocation in (NATIVE, STALL_RUN):
            with self.subTest(also_in=invocation):
                result = self.menu_run((), also={PROBES[invocation]: finished(WATCHDOG)})
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(f"INCOMPLETE: {invocation}: finished", result.stderr)
                self.assertIn(f"unexpected=['{WATCHDOG}']", result.stderr)

    def test_the_real_native_runs_plan_each_suite_that_runs_alone(self):
        # The gate's own table, not a copy: the parallel run skips exactly the
        # suites that run alone, and those run serially.
        gate = runpy.run_path(str(SCRIPT))
        self.assertEqual([(target, suite) for target, suite, _ in gate["NATIVE_RUNS"]],
                         [(NATIVE, None), (NATIVE, "MainThreadStallTests"), (NATIVE, "NativeTestWatchdogTests")])
        for target, suite, options in gate["NATIVE_RUNS"]:
            if suite is not None:
                self.assertEqual(options, ("--no-parallel",), suite)

    def test_a_stall_test_the_parallel_run_also_runs_fails(self):
        # As when a skip stops matching the suite: the test then runs, and
        # finishes, in the parallel invocation too.
        result = self.menu_run((), also={NATIVE: finished(STALL)})
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn(f"INCOMPLETE: {NATIVE}: finished", result.stderr)
        self.assertIn(f"unexpected=['{STALL}']", result.stderr)

    def test_one_failing_invocation_fails_the_gate_whichever_it_is(self):
        # The other invocations pass, so a gate that kept only one
        # invocation's exit status, summary or completeness would pass.
        modes = {"exit": {"status": 1}, "summary": {"result": "failed"}, "timeout": {"sleep": 5}}
        for target in NATIVE_ORDER:
            for kind, mode in modes.items():
                with self.subTest(target=target, failure=kind):
                    result = self.menu_run((), per_target={PROBES[target]: mode},
                                           overrides={"RUN_TIMEOUT": 1.5})
                    self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
                    if kind == "timeout":
                        self.assertIn(f"INCOMPLETE: timed out after 1.5s waiting for {NATIVE_PACKAGE} {target}",
                                      result.stderr)
                        self.assertNotIn("complete ", result.stdout.replace("INCOMPLETE", ""))
                    else:
                        line = result.stdout.strip().splitlines()[-1]
                        status = 1 if kind == "exit" else 0
                        verdict = "failed" if kind == "summary" else "passed"
                        self.assertIn(f"({target}: summary {verdict}, runner exit {status})", line)
                        for other in set(NATIVE_ORDER) - {target}:
                            self.assertNotIn(f"({other}: summary", line)
                            self.assertNotIn(f"; {other}: summary", line)

    def test_each_filtered_run_reports_its_own_tests_in_one_summary(self):
        # OpenUINative has one test target, so each filtered invocation's event
        # stream has only that target's summary, counting the tests it ran.
        result = self.menu_run(())
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("summary passed; runner exit 0\n", result.stdout)
        for target in NATIVE_ORDER:
            count = 1 if target in (STALL_RUN, WATCHDOG_RUN) else len(self.NATIVE_TESTS) + 1
            for mode in [{"count": count - 1}, {"count": count + 1}, {"count": 0}]:
                with self.subTest(target=target, mode=mode):
                    result = self.menu_run((), per_target={PROBES[target]: mode})
                    self.assertEqual(result.returncode, 1, result.stdout)
                    self.assertIn(f"INCOMPLETE: {target}: ", result.stderr)
                    self.assertIn(f"summary reports {mode['count']}/{count} declared tests", result.stderr)
            with self.subTest(target=target, mode="a second summary"):
                result = self.menu_run((), also={PROBES[target]: [summary(0)]})
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(f"INCOMPLETE: {target}: expected one final test summary, found 2", result.stderr)

    def test_each_invocation_logs_its_time_and_share_of_the_package_budget(self):
        result = self.menu_run((), per_target={NATIVE: {"sleep": 1}})
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        for target in NATIVE_ORDER:
            self.assertRegex(result.stdout, rf"Swift test gate: \S+ {target} took [0-9]+s, [0-9]+% of the "
                                            rf"900s package budget \([0-9]+s, [0-9]+%, used so far\)\n")
        ui = re.search(rf"{NATIVE} took ([0-9]+)s", result.stdout)
        self.assertGreaterEqual(int(ui.group(1)), 1)
        self.assertNotIn("WARNING", result.stdout + result.stderr)
        self.assertTrue(result.stdout.strip().splitlines()[-1].startswith("Swift test gate: complete "))

    def test_a_package_past_eighty_percent_of_its_budget_warns_without_failing(self):
        gate = runpy.run_path(str(SCRIPT))
        budget_report = gate["budget_report"]
        budget_report.__globals__["GATE_TIMEOUT"] = 100.0
        for used, warns in [(79.0, False), (80.5, True), (99.0, True)]:
            with self.subTest(used=used), tempfile.TemporaryFile("w+") as out:
                budget_report("swift/Example", time.monotonic() - used, out)
                out.seek(0)
                text = out.read()
                if warns:
                    self.assertRegex(text, r"^Swift test gate: WARNING: swift/Example used [0-9]+s, [0-9]+% of its "
                                           r"100s budget \(the warning starts at 80%\)")
                else:
                    self.assertEqual(text, "")
        # The warning is only a log line: with the share at 0 every run
        # warns, and the gate still passes.
        result = self.menu_run((), overrides={"BUDGET_WARNING_SHARE": 0.0})
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertRegex(result.stdout, r"Swift test gate: WARNING: \S+ used [0-9]+s, [0-9]+% of its 900s budget")
        self.assertTrue(result.stdout.strip().splitlines()[-1].startswith("Swift test gate: complete "))

    def test_gate_deadline_names_the_running_invocation(self):
        # 4 s, not less: on the worker Mac discovery alone took 2 s, and the
        # deadline must fire while the native run sleeps, not before it.
        result = self.menu_run((), per_target={NATIVE: {"sleep": 5}},
                               overrides={"GATE_TIMEOUT": 4})
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertRegex(result.stderr, rf"INCOMPLETE: total gate deadline reached while running "
                                        rf"\S+ {NATIVE} for [0-9]+s \(4s shared by the whole package\)")

    def test_gate_deadline_in_select_stops_the_runner_and_its_helper(self):
        # The gate deadline fires while run_swift waits in selector.select for
        # a runner that prints nothing more. GateTimeout must unwind through
        # run_swift's stop_swift, killing the runner and the helper it moved
        # to its own process group, as SwiftPM's test helper is. Both sleep
        # for a bounded time and then leave a mark, so a helper that outlives
        # the gate is seen and nothing is left running if this test fails.
        with tempfile.TemporaryDirectory() as directory:
            directory = Path(directory)
            swift = directory / "swift"
            swift.write_text(f"""#!{sys.executable}
import os, sys, time
from pathlib import Path
here = Path(__file__).parent
if 'list' in sys.argv:
    print({ONE!r})
    sys.exit(0)
if os.fork() == 0:
    os.setpgid(0, 0)
    (here / 'helper.pid').write_text(str(os.getpid()))
    time.sleep(12)
    (here / 'helper-survived').touch()
    os._exit(0)
(here / 'runner.pid').write_text(str(os.getpid()))
print('Test one() started.', flush=True)
time.sleep(12)
(here / 'runner-survived').touch()
""")
            swift.chmod(0o755)
            started = time.monotonic()
            result = subprocess.run([sys.executable, "-c", RUN_GATE_WITH_GLOBALS, str(SCRIPT), "example",
                                     json.dumps({"GATE_TIMEOUT": 2.5})],
                                    env={**os.environ, "PATH": str(directory) + os.pathsep + os.environ["PATH"]},
                                    capture_output=True, text=True, timeout=10)
            self.assertLess(time.monotonic() - started, 8, result.stderr)
            self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
            self.assertRegex(result.stderr, r"INCOMPLETE: total gate deadline reached while running example "
                                            r"for [0-9]+s \(2.5s shared by the whole package\)")
            self.assertNotIn("during cleanup", result.stderr)
            pids = {name: int((directory / f"{name}.pid").read_text()) for name in ("runner", "helper")}
            # Killed processes are reaped by launchd once their parents are gone.
            deadline = time.monotonic() + 3
            alive = dict(pids)
            while alive and time.monotonic() < deadline:
                for name, pid in list(alive.items()):
                    try:
                        os.kill(pid, 0)
                    except ProcessLookupError:
                        del alive[name]
                time.sleep(0.05)
            self.assertEqual(alive, {}, "the gate deadline left these running")
            self.assertFalse((directory / "runner-survived").exists())
            self.assertFalse((directory / "helper-survived").exists())

    def test_a_test_missing_from_either_invocation_fails(self):
        for name in ("ordinary()", STALL_NAME, WATCHDOG_NAME, self.MENU_TESTS[0]):
            target = ALONE[name].rsplit("/", 1)[0] if name in ALONE else NATIVE
            with self.subTest(target=target):
                result = self.menu_run((), drop=(name,))
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(f"INCOMPLETE: {target}: finished", result.stderr)
                self.assertIn(name, result.stderr.split("missing=")[1].split("]")[0])

    def test_a_test_in_both_invocations_fails(self):
        names = (*self.NATIVE_TESTS, "ordinary()")
        for name, invocation in (("ordinary()", STALL_RUN), ("ordinary()", WATCHDOG_RUN),
                                 (self.MENU_TESTS[0], STALL_RUN)):
            test = f"{NATIVE}.Suite{names.index(name)}/{name}"
            with self.subTest(test=test, also_in=invocation):
                result = self.menu_run((), also={PROBES[invocation]: finished(test)})
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(f"INCOMPLETE: {invocation}: finished", result.stderr)
                self.assertIn(f"unexpected=['{test}']", result.stderr)

    def test_every_native_test_target_needs_an_invocation(self):
        result = self.menu_run((), names=(*self.NATIVE_TESTS, "ordinary()"))
        self.assertEqual(result.returncode, 0, result.stderr)
        inventory = "\n".join([f"{NATIVE}.Suite/{name}" for name in self.NATIVE_TESTS]
                              + [STALL, WATCHDOG, "OpenUINewTests.Suite/added()"])
        result = self.run_gate([], inventory=inventory, package=NATIVE_PACKAGE)
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("no invocation runs the test targets ['OpenUINewTests']", result.stderr)
        self.assertEqual([argv for argv in result.invocations if "list" not in argv], [])

    def test_a_target_listed_twice_in_native_runs_fails(self):
        tests = [f"{NATIVE}.Suite/one()", STALL, WATCHDOG]
        gate = runpy.run_path(str(SCRIPT))
        runs = gate["test_runs"](NATIVE_PACKAGE, tests)
        self.assertEqual([(name, subset) for name, _, subset in runs],
                         [(NATIVE, tests[:1]), (STALL_RUN, tests[1:2]), (WATCHDOG_RUN, tests[2:3])])
        for extra in [(NATIVE, None, ()), (NATIVE, "MainThreadStallTests", ()),
                      (NATIVE, "NativeTestWatchdogTests", ())]:
            with self.subTest(extra=extra):
                gate = runpy.run_path(str(SCRIPT))
                gate["test_runs"].__globals__["NATIVE_RUNS"] += (extra,)
                with self.assertRaisesRegex(gate["IncompleteRun"], "exactly once"):
                    gate["test_runs"](NATIVE_PACKAGE, tests)

    def test_callers_cannot_filter_or_change_parallelism(self):
        for options in (["--filter", "x"], ["--skip=x"], ["--no-parallel"], ["--parallel"], ["--num-workers", "1"]):
            with self.subTest(options=options):
                result = self.menu_run((), options=options)
                self.assertEqual(result.returncode, 2, result.stdout)
                self.assertIn("are not allowed", result.stderr)
                self.assertEqual(result.invocations, [])

    def test_headless_requires_all_named_skips(self):
        result = self.menu_run(self.DISPLAY_TESTS, screen="absent")
        self.assertEqual(result.returncode, 0, result.stderr)
        for name in self.DISPLAY_TESTS:
            with self.subTest(missing=name):
                skips = tuple(test for test in self.DISPLAY_TESTS if test != name)
                self.assertNotEqual(self.menu_run(skips, screen="absent").returncode, 0)
        for skips in [(), self.DISPLAY_TESTS + ("ordinary()",),
                      self.DISPLAY_TESTS[:-1] + ("ordinary()",), self.DISPLAY_TESTS[:-1] + self.DISPLAY_TESTS[:1]]:
            with self.subTest(skips=skips):
                self.assertNotEqual(self.menu_run(skips, screen="absent").returncode, 0)

    def test_display_and_github_require_zero_skips(self):
        for options in [{"screen": "present"}, {"screen": "absent", "github": True},
                        {"screen": "present", "github": True}, {"screen": "present", "locked": True}]:
            with self.subTest(options=options):
                self.assertEqual(self.menu_run((), **options).returncode, 0)
                for skips in [self.DISPLAY_TESTS[:1], self.DISPLAY_TESTS]:
                    self.assertNotEqual(self.menu_run(skips, **options).returncode, 0)

    def test_the_probe_is_built_once_and_its_build_and_answers_are_timed_in_the_log(self):
        result = self.menu_run((), screen="present")
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.count("display probe built in"), 1)
        self.assertEqual(result.stdout.count("display probe answered in"), 1)
        self.assertIn("macOS display present; session unlocked", result.stdout)
        self.assertFalse(any("-e" in argv for argv in result.invocations), result.invocations)
        # GitHub's runner has a display, so no test may skip there and the
        # display is not probed at all.
        result = self.menu_run((), screen="present", github=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("display probe", result.stdout)
        self.assertNotIn("macOS display", result.stdout)

    def test_a_probe_that_cannot_answer_fails_the_gate_before_any_test_runs(self):
        result = self.menu_run((), probe_build_status=1)
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("could not build the macOS display probe (exit 1)", result.stderr)
        self.assertFalse(any("--event-stream-output-path" in argv for argv in result.invocations))
        result = self.menu_run((), probe_sleep=3, overrides={"DISPLAY_PROBE_TIMEOUT": 1})
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn("timed out after 1s waiting for the macOS display probe", result.stderr)
        self.assertFalse(any("--event-stream-output-path" in argv for argv in result.invocations))

    def test_a_display_probe_without_every_fact_fails_the_gate(self):
        for probe in ["present", "unlocked", "asleep unlocked", "present maybe", "locked present",
                      "present locked extra", "present unlocked minimises shows"]:
            with self.subTest(probe=probe):
                result = self.menu_run((), probe=probe)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("determine whether a macOS display is available", result.stderr)

    def test_a_cancel_with_no_reason_fails(self):
        name = self.MENU_TESTS[0]
        names = (*self.NATIVE_TESTS, "ordinary()", *ALONE)
        tests = native_ids(names)
        test = next(t for t in tests if t.endswith("/" + name))
        # Test.cancel() with no comment.
        bare = [event("testCancelled", test), event("testEnded", test, f"Test {name} was cancelled after 0.001 seconds.")]
        records = finished(*(t for t in tests if t != test)) + bare
        for options in [{"github": True}, {"screen": "present"}, {"screen": "absent"}]:
            with self.subTest(options=options):
                result = self.run_gate(records + target_summaries(tests), inventory="\n".join(tests),
                                       package=NATIVE_PACKAGE, **options)
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(f"{name} was cancelled without a recognised reason", result.stderr)

    def test_a_cancel_naming_the_missing_display_counts_as_that_skip(self):
        # Without a display a display test may cancel instead of skipping,
        # naming the same reason; with one, the cancel is an unexpected skip.
        name = self.MENU_TESTS[0]
        others = tuple(test for test in self.DISPLAY_TESTS if test != name)
        result = self.menu_run(others, cancels=(name,), screen="absent")
        self.assertEqual(result.returncode, 0, result.stderr)
        result = self.menu_run((), cancels=(name,), screen="present")
        self.assertEqual(result.returncode, 1, result.stdout)
        self.assertIn(f"unexpected=['{name}']", result.stderr)

    def test_all_display_tests_must_be_distinguishable_in_discovery(self):
        for names in [self.DISPLAY_TESTS[:-1], self.DISPLAY_TESTS + self.DISPLAY_TESTS[:1]]:
            with self.subTest(names=names):
                result = self.menu_run((), names=names)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("exactly once", result.stderr)

    def test_headless_skips_must_name_the_missing_display(self):
        for name in self.DISPLAY_TESTS:
            reason = "No macOS display is available."
            with self.subTest(name=name):
                result = self.menu_run(self.DISPLAY_TESTS, screen="absent", reasons={name: reason})
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn(name, result.stderr)

    def test_unsuccessful_display_probe_fails_the_gate(self):
        result = self.menu_run((), screen="")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("determine whether a macOS display is available", result.stderr)

    def test_runner_deadline_includes_descendants_holding_partial_output(self):
        runner = """
import os
import sys
import time

if os.fork() == 0:
    if sys.platform == 'darwin':
        os.setpgid(0, 0)  # Like the SwiftPM test helper.
    print('Test hung() started.', end='', flush=True)
    time.sleep(8)
    print('child was still running', flush=True)
"""
        result = subprocess.run([sys.executable, "-c", RUN_WITH_SHORT_DEADLINE, str(SCRIPT), runner],
                                capture_output=True, text=True, timeout=6)
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("timed out after 2s waiting for test summaries", result.stderr)
        self.assertIn("last output: Test hung() started.", result.stderr)

    def test_runner_deadline_includes_blocked_stdout(self):
        runner = "import os; os.write(1, b'x' * 1048576)"
        with subprocess.Popen([sys.executable, "-c", RUN_WITH_SHORT_DEADLINE, str(SCRIPT), runner],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) as gate:
            try:
                # Leave stdout unread until the process has exited.
                self.assertEqual(gate.wait(timeout=4), 1)
            finally:
                if gate.poll() is None:
                    gate.kill()
                _, stderr = gate.communicate(timeout=2)
        self.assertIn("timed out after 2s waiting for test summaries", stderr)

    def test_zero_exit_without_final_summary_fails(self):
        result = self.run_gate(finished(ONE))
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("INCOMPLETE", result.stderr)
        self.assertIn(f"missing=['{TWO}']", result.stderr)
        self.assertIn("final test summary", result.stderr)

    def test_starting_every_test_without_finishing_still_fails(self):
        result = self.run_gate([event("testStarted", ONE), event("testStarted", TWO), summary(2)])
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("finished 0/2", result.stderr)

    def test_duplicate_final_summaries_cannot_pass(self):
        result = self.run_gate(finished(ONE, TWO) + [summary(2), summary(2)])
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("expected one final test summary, found 2", result.stderr)

    def test_summary_with_fewer_tests_than_discovery_fails(self):
        result = self.run_gate(finished(ONE) + [summary(1)])
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("summary reports 1/2", result.stderr)

    def test_missing_test_cannot_hide_behind_matching_summary_or_console(self):
        result = self.run_gate(finished(ONE) + [summary(2)], output="✔ Test two(_:) passed after 0.1 seconds.\n")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("finished 1/2", result.stderr)

    def test_parameter_cases_do_not_inflate_declared_test_count(self):
        result = self.run_gate(finished(ONE, TWO) + [event("testCaseEnded", TWO), summary(2)])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("complete 2/2", result.stdout)

    def test_top_level_test_ids_are_included(self):
        result = self.run_gate(finished("Example.one()") + [summary(1)],
                               inventory="Example.one()\n")
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_newly_declared_test_must_also_run(self):
        result = self.run_gate(finished(ONE, TWO) + [summary(2)], inventory=TWO_TARGETS)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("three()", result.stderr)

    def test_each_test_target_runs_with_its_own_summary(self):
        result = self.run_gate(finished(ONE, TWO) + [summary(2)] + finished(THREE) + [summary(1)],
                               inventory=TWO_TARGETS)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("complete 3/3", result.stdout)

    def test_a_missing_target_summary_fails(self):
        result = self.run_gate(finished(ONE, TWO, THREE) + [summary(3)], inventory=TWO_TARGETS)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("expected 2 final test summaries (one per test target), found 1", result.stderr)

    def test_one_failing_target_fails_the_run(self):
        result = self.run_gate(finished(ONE, TWO) + [summary(2)] + finished(THREE) + [summary(1, "failed")],
                               inventory=TWO_TARGETS)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("summary failed", result.stdout)

    def test_target_summaries_must_match_their_targets_counts(self):
        result = self.run_gate(finished(ONE, TWO, THREE) + [summary(3), summary(0)], inventory=TWO_TARGETS)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("summaries report [0, 3] tests; the test targets declare [1, 2]", result.stderr)

    def test_zero_exit_with_failed_summary_still_fails(self):
        result = self.run_gate(finished(ONE, TWO) + [summary(2, "failed")])
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("complete 2/2", result.stdout)

    def test_nonzero_exit_is_not_hidden_by_passing_summary(self):
        result = self.run_gate(finished(ONE, TWO) + [summary(2)], status=7, output="REVIEW_ASCII_CONTROL\n")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("REVIEW_ASCII_CONTROL", result.stdout)

    def test_empty_or_malformed_discovery_cannot_pass(self):
        for inventory in ["", "build failed\n"]:
            with self.subTest(inventory=inventory):
                self.assertNotEqual(self.run_gate([], inventory=inventory).returncode, 0)


if __name__ == "__main__":
    unittest.main()
