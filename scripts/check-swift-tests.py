#!/usr/bin/env python3
"""Run a complete Swift Testing package; exit zero only with a complete passing run.

Usage: python3 scripts/check-swift-tests.py PACKAGE [SwiftPM build options...]
Expected tests are discovered with `swift test list` on every invocation.
OpenUINative runs as one `swift test` per test target, plus one per suite that
runs on its own (see NATIVE_RUNS); other packages run in one.
"""
import collections
from contextlib import nullcontext
import atexit
import ctypes
import json
import os
from pathlib import Path
import re
import select
import selectors
import shutil
import signal
import subprocess
import sys
import tempfile
import time


NATIVE_PACKAGE = Path(__file__).resolve().parents[1] / "swift/OpenUINative"
CHAT_PACKAGE = Path(__file__).resolve().parents[1] / "tools/chat"
GALLERY_PACKAGE = Path(__file__).resolve().parents[1] / "tools/gallery"
# MCPFixture mints these synthetic access and refresh tokens. Check both
# child streams before relaying them, including output from successful tests.
MCP_TEST_TOKEN = re.compile(rb"synthetic-(?:access|refresh)-[0-9]+")
MCP_TEST_PREFIXES = (b"synthetic-access-", b"synthetic-refresh-")
MCP_TEST_PARTIALS = {prefix[:length] for prefix in MCP_TEST_PREFIXES for length in range(1, len(prefix) + 1)}
MCP_TEST_PREFIX_BYTES = max(map(len, MCP_TEST_PREFIXES))
MCP_TEST_DIGITS = b"0123456789"
DISPLAY_SKIP_REASON = "No macOS display is available"
# OpenUIIntelligentUI's display tests also need frames: SwiftUI animation and
# NSScrollView's continuous scrolling only advance on display-link ticks.
ASLEEP_SKIP_REASON = "display asleep, no frames"
# Some test hosts leave every minimise pending. The tests that minimise a
# window then skip, naming that (WindowMinimise in
# OpenUIIntelligentUITests/CollectionWindow.swift). GitHub's runner minimises.
MINIMISE_SKIP_REASON = "AppKit refused to minimise a window in this process (unbundled test host)"
NATIVE_MINIMISE_TESTS = ("aPhotoLoadedWhileItsWindowIsMinimisedDrawsWhenItShows()",)
# The component gallery's window tests (tools/gallery/Tests/GalleryKitTests/
# WindowTests.swift): the real gallery window on the display, captured from
# its own content view. Same traits and skip reasons as the library's.
GALLERY_FRAME_TESTS = (
    "theGalleryWindowShowsAChartAPictureBothModesAStreamAndTheProgram()",
    "theGalleryWindowStillDrawsAfterHidingClosingAndReopening()",
)
GALLERY_MINIMISE_TESTS = ("theGalleryWindowStillDrawsAfterMinimising()",)
MINIMISE_TESTS = NATIVE_MINIMISE_TESTS + GALLERY_MINIMISE_TESTS
# Some test hosts keep a new window of the test process occluded, and WebKit
# then reports its page hidden and gives it no transient activation, which
# requestFullscreen needs. The fullscreen test then cancels itself naming
# which of the two it measured (YouTubePlayerTests.swift). The probe's fourth
# fact says whether a probe window shows. GitHub's runner shows its windows.
OCCLUDED_WINDOW_REASON = "the test window is occluded, so WebKit gives its page no transient activation"
HIDDEN_PAGE_REASON = "WebKit reports the page hidden, so it gives it no transient activation"
OCCLUSION_SKIP_REASONS = frozenset({OCCLUDED_WINDOW_REASON, HIDDEN_PAGE_REASON})
OCCLUSION_TESTS = ("closingTheWindowDuringFullscreenReleasesThePlayer()",)
# GitHub's macOS runner keeps the test window occluded too (run 46211296549).
# There the gate still allows no skip, except exactly these tests with exactly
# these reasons, and only when the same run's probe says "occluded". If the
# probe window shows, they must run and pass.
GITHUB_OCCLUSION_ALLOWANCE = (("closingTheWindowDuringFullscreenReleasesThePlayer()", OCCLUDED_WINDOW_REASON),)
MENU_TESTS = (
    "pickingFromItsMenuWritesItsBinding()", "pickingInAFormWritesItsField()",
    "aSelectsRulesAreChecked()", "selectingTheAlreadySelectedValueDoesNotApplyItsTransform()",
    "everyOptionOfALongSelectIsInItsMenuAndTheLastCanBePicked()",
)
NATIVE_FRAME_TESTS = (
    "markdownTableSelectedTextCanBeCopied()",
    "codeCopyWritesToTheSystemPasteboard()",
    "codeHorizontalSwipeScrollsOnlyTheBody()",
    "codeWheelScrollThroughTheWindowScrollsOnlyTheBody()",
    "horizontalSwipeMovesTheCarouselToAnotherItem(attempt:)",
    "animatedArrowClicksLandOnItemStartsAndQuickClicksAdvanceOneItemEach()",
    "arrowClicksDuringAnAnimationWorkFromTheCurrentOffset()",
    "popoverOpensAtItsTriggerAndDismissesOnKeysOutsideClickAndScroll()",
    "aMouseClickOnSendClosesAnOpenPopoverFirstAndSends()",
    "inlineScriptRunsAndRequestsOutsidePolicyAreBlocked()",
    "storageIsUnavailableInTwoViewsAndAFreshSession()",
    "reportedHeightFollowsContentAndClampsBothEnds()",
    "fixedHeightClampsAndIgnoresPageReports()",
    "streamingShowsPlaceholderAtInitialHeightUntilCompletion()",
    "anOverflowingPageControlOnlyReceivesClicksInsideTheViewport()",
    "navigationAndNewWindowsStayInTheAdmittedPage()",
    "onlyFiniteHeightFromThePageReachesSwift()",
    "httpCacheIsSeparateAcrossViewsAndAppProcesses()",
    "fixedPageThenFixedEmptyPageReturnsToInitialAutoHeight()",
    "spinningPageKeepsHostResponsiveReleasesViewAndExitsWhenHostExits()",
    "allocatingPageLeavesHostResponsiveAndExitsWhenDismissed()",
    "terminatedPageStaysStoppedUntilExplicitReload()",
    "largeDocumentPreparationKeepsHostControlResponsive()",
    # ImageWindowTests: hiding, showing and covering a photo's window.
    "aPhotoLoadedWhileItsWindowIsHiddenDrawsWhenItShows(_:)",
    "aDrawnPhotoStaysDrawnWithoutARequestWhenItsWindowHidesAndShows(_:)",
    "loadingAndQueuedPhotosOfAHiddenWindowAllDrawWhenItShows(_:)",
    "aPhotoLoadedWhileAnotherWindowIsInFrontDrawsWithoutAnotherRequest()",
    # MathDrawingTests: inline Copy (runs only when opted in; returns otherwise).
    "mathInlineCopyWritesEverySourceByte()",
    # PlayDrawingTests: Flashcard, Celebration and Timer in a window (#186).
    "flashcardFlipsBetweenItsFacesWhenClicked()",
    "flashcardHintDefaultsToTapToFlip()",
    "flashcardFacesOfComponentsShareTheLargerSizeAndFlipOnAClickOnTheirText()",
    "flashcardOverflowCannotBeClickedOutsideTheCard()",
    "celebrationBurstsSeventyPiecesOverTheWindowWhenItsConditionTurnsTrue()",
    "withReducedMotionTheCelebrationDoesNotAnimate()",
    "celebrationNeedsAnActionAChangeToTrueAndASettledAnswer()",
    "celebrationAlreadyTrueWhenItAppearsDoesNotBurst()",
    "timerDrawsItsLabelTimeAndButtonsAndCountsDownWhenStarted()",
    "timerStartIsDisabledAtZeroAndWhileStreaming()",
    # YouTubePlayerTests: the mounted player against its loopback fixture.
    "onlyTheBuiltEmbedAddressLoadsWithNoReferrerOrSharedCookie()",
    "navigationFramesAndPopupsOutsideTheEmbedAreRefusedAndClickedLinksGoToTheBrowser()",
    "aRedirectedEmbedIsRefusedBeforeItsTargetIsRequested()",
    "theVideoLoadsOnlyOnceItsBoxComesIntoView()",
    "aStreamedVideoWaitsForItsFullStatement()",
    "aPlayingVideoKeepsItsPageWhenItsWindowHidesAndShows(_:)",
    "closingTheWindowStopsTheVideoAndReopeningLoadsItAfresh()",
    "removingTheVideoClosesItsPage()",
    "onlyClicksInsideTheVideoReachIt()",
    "aCrossOriginRedirectIsRefusedAndTheOtherOriginGetsNoRequest()",
    "aRedirectPastTheRequestPolicyIsRefusedByTheResponsePolicy()",
    "aServiceWorkerDoesNotOutliveItsClosedWindow()",
    "aSourcelessFrameNavigatedByScriptIsRefused()",
    "newWindowLinksWithOtherSchemesOpenNothing()",
    "anEmbedServedAsADownloadIsRefusedAndNothingIsWritten()",
    "aBasicChallengeShowsNoSheetAndIsNotRetriedWithCredentials()",
    "javaScriptPanelsAndTheFilePickerOpenNothing()",
    "aScriptClickOnANewWindowLinkIsNotHandedOff()",
    "closingTheWindowDuringFullscreenReleasesThePlayer()",
    "oneRealClickHandsOffAtMostOnce()",
    "anEndedPageIsReopenedOnceWhileItsWindowShows()",
    "anEndedPageInAHiddenWindowIsNotReopened()",
    "mountedCartesianChartsKeepTheirRecordedFrameHeights()",
)
FRAME_TESTS = NATIVE_FRAME_TESTS + GALLERY_FRAME_TESTS
DISPLAY_TESTS = MENU_TESTS + FRAME_TESTS
# The reduced halves of the Carousel motion tests. They pin Reduce Motion on
# through the library's internal seam and need no frames, so they run on every
# machine, GitHub's included, and never skip. Their animated halves are in
# FRAME_TESTS.
REDUCED_MOTION_TESTS = (
    "reducedMotionArrowClicksLandOnItemStartsAndQuickClicksAdvanceOneItemEach()",
    "reducedMotionArrowClicksMoveOneItemFromWhereTheClipRests()",
)
# Each package with display tests: (its display tests, the frame tests among
# them, its minimise tests, its tests that must run everywhere). Each must be
# declared exactly once in that package's inventory.
PACKAGE_DISPLAY_TESTS = {
    NATIVE_PACKAGE: (MENU_TESTS + NATIVE_FRAME_TESTS, NATIVE_FRAME_TESTS, NATIVE_MINIMISE_TESTS,
                     REDUCED_MOTION_TESTS),
    GALLERY_PACKAGE: (GALLERY_FRAME_TESTS, GALLERY_FRAME_TESTS, GALLERY_MINIMISE_TESTS, ()),
}
# The packages whose tests may cancel when the window server keeps a window
# occluded; only the library's fullscreen test.
PACKAGE_OCCLUSION_TESTS = {NATIVE_PACKAGE: OCCLUSION_TESTS}
# Prints four words. The first matches DisplayFrames in
# OpenUIIntelligentUITests/CollectionWindow.swift: a screen whose main display
# is asleep, or whose display link gives no tick in 150 ms, has no frames. The
# second says whether the session's screen is locked, for the log only. The
# third matches WindowMinimise: whether AppKit minimises a small probe window
# once the window server shows it. The fourth says whether that probe window
# was shown unoccluded within a second ("shows") or stayed occluded.
# The probe is compiled once per gate run and then run as a program, and it
# names each stage on standard error with its time, so a slow or stuck stage
# shows in the log (run 46214604486: `swift -e` gave no answer in 30 s on
# GitHub's runner, which had never run it before).
DISPLAY_PROBE = """
import AppKit
final class Counter: NSObject { var ticks = 0; @objc func tick(_ link: CADisplayLink) { ticks += 1 } }
let probeStart = Date()
func stage(_ name: String) {
    let seconds = String(format: "%.2f", Date().timeIntervalSince(probeStart))
    FileHandle.standardError.write(Data("display probe: \\(name) at \\(seconds)s\\n".utf8))
}
stage("started")
MainActor.assumeIsolated {
    _ = NSApplication.shared
    stage("application created")
    let session = CGSessionCopyCurrentDictionary() as? [String: Any]
    let lock = (session?["CGSSessionScreenIsLocked"] as? Bool) == true ? "locked" : "unlocked"
    var screen = "present"
    if let main = NSScreen.screens.first {
        if CGDisplayIsAsleep(CGMainDisplayID()) != 0 {
            screen = "asleep"
        } else {
            let counter = Counter()
            let link = main.displayLink(target: counter, selector: #selector(Counter.tick(_:)))
            let mode = RunLoop.Mode("org.openui.tests.display-frames")
            link.add(to: .main, forMode: mode)
            let deadline = Date(timeIntervalSinceNow: 0.15)
            while Date() < deadline, counter.ticks == 0 { RunLoop.main.run(mode: mode, before: deadline) }
            link.invalidate()
            if counter.ticks == 0 { screen = "asleep" }
        }
    } else {
        screen = "absent"
    }
    stage("screen \\(screen)")
    let window = NSWindow(contentRect: CGRect(x: 0, y: 0, width: 48, height: 48),
                          styleMask: [.titled, .miniaturizable], backing: .buffered, defer: false)
    window.isReleasedWhenClosed = false
    window.orderFrontRegardless()
    let shown = Date(timeIntervalSinceNow: 1)
    while !window.occlusionState.contains(.visible), Date() < shown { RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.02)) }
    let occlusion = window.occlusionState.contains(.visible) ? "shows" : "occluded"
    stage("probe window \\(occlusion)")
    RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.1))
    window.miniaturize(nil)
    let deadline = Date(timeIntervalSinceNow: 3)
    while !window.isMiniaturized, Date() < deadline { RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.02)) }
    let minimise = window.isMiniaturized ? "minimises" : "refuses"
    stage("probe window \\(minimise) a minimise")
    if window.isMiniaturized { window.deminiaturize(nil) }
    window.close()
    print(screen, lock, minimise, occlusion)
    stage("answered")
}
"""
# OpenUINative runs one `swift test` per test target, each filtered to its
# target. OpenUIIntelligentUITests runs serially: its suites share one main
# actor, so in parallel a test's reported time is mostly queueing behind other
# tests (runs 46073653498 and 46073658039: parallel 111.8 s with bodies up to
# 52.8 s, serial 128.7 s with none over 11.2 s).
# An entry naming a suite runs only that suite, and its target's whole-target
# entry skips it. MainThreadStallTests runs alone: its exit test reads the
# child's back channel, standard output and standard error with blocking
# reads on three Swift concurrency threads for as long as the child runs.
# GitHub's runner has 3 cores, so its pool has 3 threads, and in the parallel
# run no other test could start (the watchdog's backtraces of all 127
# threads, viewer job of #256: main thread idle, every core thread idle, the
# only pool threads those three reads). Every test target the package declares
# must be listed here; the audit proves each declared test ran exactly once,
# in its own invocation.
# NativeTestWatchdogTests runs alone for the same reason: each of its eight
# exit tests holds one or two pool threads in blocking reads of its child's
# output (and back channel) for 3-18 s while the child runs, so two that
# overlap could block the parallel run's whole pool on that runner (#254).
NATIVE_RUNS = (
    ("OpenUINativeTests", None, ()),
    ("OpenUINativeTests", "MainThreadStallTests", ("--no-parallel",)),
    ("OpenUINativeTests", "NativeTestWatchdogTests", ("--no-parallel",)),
    ("OpenUIIntelligentUITests", None, ("--no-parallel",)),
)
DISCOVERY_TIMEOUT = 15 * 60
DISPLAY_PROBE_TIMEOUT = 30
# Building the probe is a separate step with its own budget, inside the gate's
# deadline. Locally it takes 0.4 s, or 3.2 s with an empty module cache.
DISPLAY_PROBE_BUILD_TIMEOUT = 180
# Each `swift test` invocation's own deadline. While it equals GATE_TIMEOUT,
# the gate deadline, which starts earlier, always fires first.
RUN_TIMEOUT = 10 * 60
# The whole gate, discovery, every invocation and cleanup included: one budget
# for the package, not one per invocation. It is kept apart from RUN_TIMEOUT
# so a test can shorten one without the other.
#
# Derived from GitHub's runners, not chosen: the slowest green swift/OpenUINative
# gate on main took 567 s from discovery to its last summary (run 46250649907,
# 711e396e), plus 22 s for the display probe before it, so about 590 s. Run
# 46262285951 (fe30d550, red at the old 600 s budget) ran the same tests 1.2 to
# 1.65 times slower on another runner; 1.5 times 590 s is about 885 s, so 900 s.
# The other green runs it was measured against: 46215583386 (491 s),
# 46219488218 (470 s) and 46252058544 (485 s). Redo the sum from the gate's own
# per-invocation lines (below) when the package grows. RUN_TIMEOUT, each
# invocation's own limit, is unchanged: no invocation has come near it.
GATE_TIMEOUT = 15 * 60
# The gate warns in its log, without failing, once a package uses this share of
# GATE_TIMEOUT, so drift shows before a run goes red.
BUDGET_WARNING_SHARE = 0.8
CLEANUP_RESERVE = 1


class IncompleteRun(ValueError):
    pass


class MCPTokenCheck:
    found = False

    def replace(self, match):
        self.found = True
        return b"[redacted MCP test token]"

    def inspect_event(self, record):
        # Re-encode decoded strings so JSON escapes cannot hide ASCII tokens.
        if MCP_TEST_TOKEN.search(json.dumps(record).encode()):
            self.found = True


class MCPTokenStream:
    def __init__(self, check):
        self.check = check
        self.prefix = b""
        self.in_digits = False

    def feed(self, chunk, *, final=False):
        if self.in_digits:
            chunk = chunk.lstrip(MCP_TEST_DIGITS)
            if not chunk:
                return b""
            self.in_digits = False
        chunk = self.prefix + chunk
        self.prefix = b""
        if not final:
            # Hold only a possible prefix. Once the first digit matches, emit
            # the marker immediately and discard any further digits in place.
            for length in range(min(len(chunk), MCP_TEST_PREFIX_BYTES), 0, -1):
                if chunk[-length:] in MCP_TEST_PARTIALS:
                    self.prefix = chunk[-length:]
                    chunk = chunk[:-length]
                    break

        def replace(match):
            self.in_digits = match.end() == len(chunk) and not self.prefix
            return self.check.replace(match)

        return MCP_TEST_TOKEN.sub(replace, chunk)


class GateTimeout(Exception):
    pass


def stop_swift(process):
    if sys.platform == "darwin":
        # SwiftPM gives its test helper a separate process group in the same
        # session. Find it even if SwiftPM has already exited.
        list_pids = ctypes.CDLL("/usr/lib/libproc.dylib").proc_listallpids
        pids = (ctypes.c_int * (2 * list_pids(None, 0) + 128))()
        for pid in pids[:list_pids(pids, ctypes.sizeof(pids))]:
            try:
                if pid > 0 and pid != process.pid and os.getsid(pid) == process.pid:
                    os.kill(pid, signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                pass
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        # The leader may have already exited and left an adopted helper.
        pass
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        pass


def write_output(fd, data, deadline=None):
    """Forward output within the run deadline, or best effort for gate messages."""
    blocking = os.get_blocking(fd)
    os.set_blocking(fd, False)
    try:
        pending = memoryview(data)
        while pending:
            if deadline is not None and time.monotonic() >= deadline:
                raise TimeoutError
            try:
                pending = pending[os.write(fd, pending):]
            except BlockingIOError:
                if deadline is None:
                    return
                remaining = max(0, deadline - time.monotonic())
                if not select.select([], [fd], [], remaining)[1]:
                    raise TimeoutError
    finally:
        os.set_blocking(fd, blocking)


def report(message, file, token_check=None):
    data = (message + "\n").encode()
    if token_check:
        data = MCP_TEST_TOKEN.sub(token_check.replace, data)
    write_output(file.fileno(), data)


def run_swift(command, waiting_for, timeout, *, stream=False, token_check=None):
    stderr = subprocess.STDOUT if stream else subprocess.PIPE if token_check else None
    process = subprocess.Popen(command, stdout=subprocess.PIPE,
                               stderr=stderr, start_new_session=True)
    deadline = time.monotonic() + timeout
    chunks = []
    tail = b""
    try:
        with process.stdout as output, process.stderr or nullcontext() as errors, selectors.DefaultSelector() as selector:
            selector.register(output, selectors.EVENT_READ, sys.stdout.fileno() if stream else None)
            if errors is not None:
                selector.register(errors, selectors.EVENT_READ, sys.stderr.fileno())
            redactors = {fd: MCPTokenStream(token_check) for fd in selector.get_map()} if token_check else None
            while selector.get_map():
                remaining = deadline - time.monotonic()
                ready = selector.select(remaining) if remaining > 0 else []
                if not ready:
                    raise subprocess.TimeoutExpired(command, timeout)
                for key, _ in ready:
                    chunk = os.read(key.fd, 65536)
                    if not chunk:
                        selector.unregister(key.fd)
                    if redactors:
                        chunk = redactors[key.fd].feed(chunk, final=not chunk)
                    if not chunk:
                        continue
                    if key.data is None:
                        chunks.append(chunk)
                    else:
                        if stream:
                            tail = (tail + chunk)[-4096:]
                        write_output(key.data, chunk, deadline)
        status = process.wait(timeout=max(0, deadline - time.monotonic()))
    except (subprocess.TimeoutExpired, TimeoutError):
        stop_swift(process)
        lines = tail.decode(errors="replace").splitlines()
        detail = f"; last output: {lines[-1][-500:]}" if lines else ""
        raise IncompleteRun(f"timed out after {timeout:g}s waiting for {waiting_for}{detail}") from None
    except BaseException:
        stop_swift(process)
        raise
    return status, b"".join(chunks).decode()


def declared_tests(output):
    tests = [line.strip() for line in output.splitlines() if line.strip()]
    if not tests or any(not re.fullmatch(r"\w+\.[^\s]+\([^\n]*\)", name) for name in tests):
        raise IncompleteRun("swift test list did not produce a nonempty test inventory")
    if len(set(tests)) != len(tests):
        raise IncompleteRun("swift test list returned duplicate test IDs")
    return tests


def runner_names(tests):
    # The display policy names functions even in nested suites.
    return collections.Counter(test.split(".", 1)[1].rsplit("/", 1)[-1] for test in tests)


_display_probe = []


def display_probe():
    """Build DISPLAY_PROBE once per gate run; return the program's path."""
    if _display_probe:
        return _display_probe[0]
    directory = Path(tempfile.mkdtemp(prefix="swift-test-gate-probe-"))
    atexit.register(shutil.rmtree, directory, True)
    source = directory / "main.swift"
    source.write_text(DISPLAY_PROBE)
    program = directory / "display-probe"
    started = time.monotonic()
    status, _ = run_swift(["swift", "--driver-mode=swiftc", str(source), "-o", str(program)],
                          "the macOS display probe to build", DISPLAY_PROBE_BUILD_TIMEOUT)
    if status or not program.exists():
        raise IncompleteRun(f"could not build the macOS display probe (exit {status})")
    report(f"Swift test gate: display probe built in {time.monotonic() - started:.1f}s", sys.stdout)
    _display_probe.append(program)
    return program


def display_facts(when=""):
    """Run DISPLAY_PROBE: (screen, lock, minimise, occlusion), reported on one line."""
    started = time.monotonic()
    status, output = run_swift([str(display_probe())], "the macOS display probe", DISPLAY_PROBE_TIMEOUT)
    report(f"Swift test gate: display probe answered in {time.monotonic() - started:.1f}s", sys.stdout)
    facts = output.split()
    if (status or len(facts) != 4 or facts[0] not in {"absent", "asleep", "present"}
            or facts[1] not in {"locked", "unlocked"} or facts[2] not in {"minimises", "refuses"}
            or facts[3] not in {"shows", "occluded"}):
        raise IncompleteRun("could not determine whether a macOS display is available")
    screen, lock, minimise, occlusion = facts
    shown = "shows" if occlusion == "shows" else "keeps occluded"
    report(f"Swift test gate: macOS display {screen}{when}; session {lock}; AppKit {minimise} a probe window; "
           f"the window server {shown} a probe window", sys.stdout)
    return screen, lock, minimise, occlusion


def expected_skips(package, tests):
    """Map each test that must skip to its skip reason; also return the display probed (None if not probed,
    or on GitHub Actions, where the probe is used only for the occlusion allowance)."""
    lists = PACKAGE_DISPLAY_TESTS.get(Path(package).resolve())
    if lists is None:
        return {}, None
    display, frame, minimise_tests, always = lists
    names = runner_names(tests)
    occlusion_tests = PACKAGE_OCCLUSION_TESTS.get(Path(package).resolve(), ())
    for name in display + always + minimise_tests + occlusion_tests:
        if names[name] != 1:
            raise IncompleteRun(f"expected {name} exactly once in the test inventory, found {names[name]}")
    if os.environ.get("GITHUB_ACTIONS") == "true":
        # Probe only a package with an occlusion allowance to decide.
        if not occlusion_tests:
            return {}, None
        _, _, _, occlusion = display_facts(" (GitHub Actions: only the occlusion fact is used)")
        allowance = {name: reason for name, reason in GITHUB_OCCLUSION_ALLOWANCE if name in occlusion_tests}
        return (allowance if occlusion == "occluded" else {}), None
    screen, _, minimise, occlusion = display_facts()
    skips = {name: MINIMISE_SKIP_REASON for name in minimise_tests} if minimise == "refuses" else {}
    if occlusion == "occluded":
        skips.update({name: OCCLUSION_SKIP_REASONS for name in occlusion_tests})
    if screen == "absent":
        skips.update({name: DISPLAY_SKIP_REASON for name in display})
    if screen == "asleep":
        skips.update({name: ASLEEP_SKIP_REASON for name in frame})
    return skips, screen


def frame_skips_after_run(before, names):
    """Re-probe the display after an invocation that runs frame tests.

    The frame tests sample the display as each starts (DisplayFrames in
    OpenUIIntelligentUITests/CollectionWindow.swift), so a display that falls
    asleep, or wakes, during the invocation leaves some of them run and the
    rest skipped or cancelled, naming the sleep. Return the frame tests that
    may then do either, mapped to that reason; none when the display is the
    same before and after.
    """
    if before is None or not any(names[name] for name in FRAME_TESTS):
        return {}
    after, _, _, _ = display_facts(" after the run")
    if after == before:
        return {}
    if {before, after} != {"present", "asleep"}:
        raise IncompleteRun(f"the macOS display was {before} before the run and {after} after it")
    return {name: ASLEEP_SKIP_REASON for name in FRAME_TESTS if names[name]}


def test_target(test):
    return test.split(".", 1)[0]


def test_suite(test):
    return test.split(".", 1)[1].split("/", 1)[0]


def suite_pattern(target, suite):
    # Swift Testing matches --filter and --skip against the test ID,
    # "Target.Suite/test()", so this selects every test in the suite.
    return re.escape(f"{target}.{suite}") + "/"


def test_runs(package, tests):
    """Split the inventory into invocations: a list of (name, options, tests).

    Every declared test lands in exactly one invocation. name is the target,
    or "Target.Suite" for a suite that runs on its own, and None for a package
    that runs in one unfiltered invocation.
    """
    if Path(package).resolve() != NATIVE_PACKAGE:
        return [(None, (), tests)]
    planned = [target for target, _, _ in NATIVE_RUNS]
    unplanned = sorted({test_target(test) for test in tests} - set(planned))
    if unplanned:
        raise IncompleteRun(f"no invocation runs the test targets {unplanned}; add them to NATIVE_RUNS")
    alone = collections.defaultdict(list)
    for target, suite, _ in NATIVE_RUNS:
        if suite is not None:
            alone[target].append(suite)
    runs = []
    for target, suite, options in NATIVE_RUNS:
        if suite is None:
            subset = [test for test in tests if test_target(test) == target and test_suite(test) not in alone[target]]
            skips = [option for other in alone[target] for option in ("--skip", suite_pattern(target, other))]
            runs.append((target, ("--filter", re.escape(target) + r"\.", *skips, *options), subset))
        else:
            subset = [test for test in tests if test_target(test) == target and test_suite(test) == suite]
            runs.append((f"{target}.{suite}", ("--filter", suite_pattern(target, suite), *options), subset))
        if not subset:
            raise IncompleteRun(f"{runs[-1][0]} declares no tests; update NATIVE_RUNS")
    if collections.Counter(test for _, _, subset in runs for test in subset) != collections.Counter(tests):
        raise IncompleteRun("the invocations do not cover each declared test exactly once")
    return runs


# A test cancelled as it starts (RequiresDisplayFrames, when the display fell
# asleep after the run was planned) posts testCancelled, or testCaseCancelled
# for a case of a parameterized test, before its testEnded. Those events are
# what marks a cancel; the reason is read from testEnded's text
# (`Test X was cancelled after N seconds: "reason"`, Swift 6.4.2) or, for a
# cancelled case, which has no message, from the known issue the trait
# records first. A cancel whose reason the gate can't read fails it.
CANCELLED = re.compile(r'Test (.+) was cancelled after [0-9.]+ seconds?: "(.*)"$')
CANCEL_REASONS = {DISPLAY_SKIP_REASON, ASLEEP_SKIP_REASON, *OCCLUSION_SKIP_REASONS}


def audit(tests, events, required_skips, token_check=None, filtered_out_targets=0, optional_skips=None,
          display=None):
    """Check completed tests, named skips and final summaries from Swift Testing.

    required_skips maps each test that must skip to its skip reason, or to a
    frozenset of the reasons it may give.
    optional_skips maps each test that may skip, or finish, to the reason a
    skip must give. A test cancelled as it starts, naming its reason, counts
    as a skip with that reason. display is the display probed before and
    after the run, for the message when frame tests skip although it was
    awake both times.
    filtered_out_targets is the number of the package's test targets that a
    --filter run excludes. SwiftPM still starts each of them, and each writes
    a passing zero-test summary to the event stream, though not the console
    (run 46083290042, reproduced with Xcode 27.2). Exactly that many such
    summaries are set aside; anything else counts as a summary of this run.
    """
    expected = collections.Counter(tests)
    finished = collections.Counter()
    summaries = []
    problems = []
    optional_skips = optional_skips or {}
    required = collections.Counter(required_skips.keys())
    skipped = collections.Counter()
    reasons = {}
    known = collections.defaultdict(list)
    cancels = set()
    cancel_texts = collections.defaultdict(list)
    for line in events:
        record = json.loads(line)
        if token_check:
            token_check.inspect_event(record)
        if record["kind"] != "event":
            continue
        event = record["payload"]
        kind = event["kind"]
        if kind == "runEnded":
            for message in event["messages"]:
                summary = re.match(r"Test run with (\d+) tests?(?: in \d+ suites?)? (passed|failed)\b",
                                   message["text"])
                if summary:
                    summaries.append(summary.groups())
        elif kind in {"issueRecorded", "testCancelled", "testCaseCancelled"} and "testID" in event:
            test = event["testID"].rsplit("/", 1)[0]
            if kind != "issueRecorded":
                cancels.add(test)
                cancel_texts[test] += [message["text"] for message in event.get("messages", [])]
            elif event.get("issue", {}).get("isKnown"):
                known[test] += [message["text"] for message in event["messages"]]
        elif kind in {"testEnded", "testSkipped"}:
            # Function IDs have a source-location suffix after the listed ID.
            # Suites also emit these events, with IDs that lack a signature.
            test = event["testID"].rsplit("/", 1)[0]
            if not test.endswith(")"):
                continue
            finished[test] += 1
            name = test.split(".", 1)[1].rsplit("/", 1)[-1]
            if kind == "testEnded":
                # The reason is read from testEnded's text, from a testCancelled
                # event's own messages, or from a known issue the test recorded
                # naming it before it cancelled.
                texts = [m["text"] for m in event["messages"]] + cancel_texts[test]
                stated = [match.group(2) for match in map(CANCELLED.search, texts)
                          if match and match.group(1) == name]
                if test in cancels or stated:
                    skipped[name] += 1
                    reason = next((text for text in stated + cancel_texts[test] + known[test]
                                   if text in CANCEL_REASONS), None)
                    reasons[name] = reason
                    if reason is None:
                        problems.append(f"{name} was cancelled without a recognised reason "
                                        f"(expected one of {sorted(CANCEL_REASONS)}; "
                                        f"saw {texts + known[test]!r})")
                continue
            skipped[name] += 1
            prefix = f"Test {name} skipped: "
            reasons[name] = next((message["text"][len(prefix) + 1:-1] for message in event["messages"]
                                  if message["text"].startswith(prefix + '"') and message["text"].endswith('"')),
                                 None)
    for name in skipped:
        reason = required_skips.get(name, optional_skips.get(name))
        allowed = reason if isinstance(reason, frozenset) else {reason}
        if reason is not None and reasons.get(name) not in allowed:
            named = " or ".join(f'"{text}"' for text in sorted(allowed))
            problems.append(f'{name} must skip with reason {named}')
    optional = collections.Counter({name: count for name, count in skipped.items() if name in optional_skips})
    unexpected = skipped - required - optional
    slept = sorted(name for name in unexpected if name in FRAME_TESTS and reasons.get(name) == ASLEEP_SKIP_REASON)
    if slept:
        where = (f"although the macOS display was {display} before and after the run" if display
                 else "in a run that does not probe the display (GitHub Actions), where none may skip")
        problems.append(f"display slept during run: {slept} skipped \"{ASLEEP_SKIP_REASON}\" {where}")
        unexpected -= collections.Counter(slept)
    missing = required - skipped
    if missing or unexpected:
        problems.append(f"skips: missing={list(missing.elements())}, unexpected={list(unexpected.elements())}")
    if finished != expected:
        missing = list((expected - finished).elements())
        extra = list((finished - expected).elements())
        problems.append(f"finished {sum(finished.values())}/{len(tests)} declared tests; missing={missing}, unexpected={extra}")
    if filtered_out_targets:
        empty = [summary for summary in summaries if summary == ("0", "passed")]
        if len(empty) != filtered_out_targets:
            problems.append(f"expected {filtered_out_targets} passing zero-test summaries from filtered-out test "
                            f"targets, found {len(empty)}")
        for summary in empty[:filtered_out_targets]:
            summaries.remove(summary)
    # SwiftPM runs each test target on its own, each ending with its own summary.
    targets = collections.Counter(name.split(".", 1)[0] for name in tests)
    if len(targets) == 1 and len(summaries) != 1:
        problems.append(f"expected one final test summary, found {len(summaries)}")
    elif len(summaries) != len(targets):
        problems.append(f"expected {len(targets)} final test summaries (one per test target), found {len(summaries)}")
    elif len(targets) == 1 and int(summaries[0][0]) != len(tests):
        problems.append(f"summary reports {summaries[0][0]}/{len(tests)} declared tests")
    elif sorted(int(count) for count, _ in summaries) != sorted(targets.values()):
        problems.append(f"summaries report {sorted(int(count) for count, _ in summaries)} tests; "
                        f"the test targets declare {sorted(targets.values())}")
    if problems:
        raise IncompleteRun("; ".join(problems))
    return "passed" if all(result == "passed" for _, result in summaries) else "failed"


def main(argv):
    if not argv:
        print(__doc__, file=sys.stderr)
        return 2
    package, *options = argv
    # This is a whole-package gate. Filters/repetitions cannot weaken its inventory.
    # The gate filters OpenUINative internally (NATIVE_RUNS); callers cannot,
    # and cannot change which invocations run in parallel.
    forbidden = {"--filter", "--skip", "--specifier", "-s", "--list-tests", "-l",
                 "--maximum-repetitions", "--repeat-until", "--disable-swift-testing",
                 "--event-stream-output-path", "--package-path", "--debugger", "list", "last",
                 "--parallel", "--no-parallel", "--num-workers"}
    if any(option.split("=", 1)[0] in forbidden for option in options):
        print("Swift test gate: filtering, repetition, parallelism and alternate test commands are not allowed",
              file=sys.stderr)
        return 2
    if "OPENUI_TEST_DISPLAY_SAMPLES" in os.environ:
        print("Swift test gate: OPENUI_TEST_DISPLAY_SAMPLES is set; it scripts the display samples of the "
              "Intelligent UI tests and is for local demonstrations only. Unset it to run the gate.",
              file=sys.stderr)
        return 2
    token_check = MCPTokenCheck() if Path(package).resolve() == CHAT_PACKAGE else None
    result = check_package(package, options, token_check)
    if token_check and token_check.found:
        report("Swift test gate: synthetic MCP credentials reached test output", sys.stderr)
        return 1
    return result


def check_package(package, options, token_check):
    command = ["swift", "test", "--package-path", package, *options]
    deadline = time.monotonic() + GATE_TIMEOUT
    # run_gate records what it is running, so the deadline message can say.
    running = {}

    def exit_at_deadline(_signum, _frame):
        try:
            report("Swift test gate: INCOMPLETE: total gate deadline reached during cleanup", sys.stderr, token_check)
        finally:
            os._exit(1)

    def stop_at_deadline(_signum, _frame):
        # Leave the hard deadline armed while exception unwinding stops Swift
        # and removes the event directory, even if that cleanup blocks.
        signal.signal(signal.SIGALRM, exit_at_deadline)
        signal.setitimer(signal.ITIMER_REAL, max(1e-6, deadline - time.monotonic()))
        raise GateTimeout

    handler = signal.signal(signal.SIGALRM, stop_at_deadline)
    reserve = min(CLEANUP_RESERVE, GATE_TIMEOUT / 10)
    signal.setitimer(signal.ITIMER_REAL, max(1e-6, deadline - reserve - time.monotonic()))
    try:
        return run_gate(package, command, token_check, running)
    except GateTimeout:
        during = (f" while running {running['label']} for {time.monotonic() - running['started']:.0f}s"
                  if running else "")
        report(f"Swift test gate: INCOMPLETE: total gate deadline reached{during} "
               f"({GATE_TIMEOUT:g}s shared by the whole package)", sys.stderr, token_check)
        return 1
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        signal.signal(signal.SIGALRM, handler)


def budget_report(package, started, stream=sys.stdout, token_check=None):
    """Warns, without failing, when a package has used most of GATE_TIMEOUT."""
    used = time.monotonic() - started
    if used >= BUDGET_WARNING_SHARE * GATE_TIMEOUT:
        report(f"Swift test gate: WARNING: {package} used {used:.0f}s, {used / GATE_TIMEOUT:.0%} of its "
               f"{GATE_TIMEOUT:g}s budget (the warning starts at {BUDGET_WARNING_SHARE:.0%}); see GATE_TIMEOUT "
               f"in scripts/check-swift-tests.py", stream, token_check)


def invocation_report(label, started, gate_started, token_check=None):
    """Logs one invocation's time and the package's share of GATE_TIMEOUT so far."""
    now = time.monotonic()
    elapsed, used = now - started, now - gate_started
    report(f"Swift test gate: {label} took {elapsed:.0f}s, {elapsed / GATE_TIMEOUT:.0%} of the "
           f"{GATE_TIMEOUT:g}s package budget ({used:.0f}s, {used / GATE_TIMEOUT:.0%}, used so far)",
           sys.stdout, token_check)


def run_gate(package, command, token_check, running=None):
    if running is None:
        running = {}
    gate_started = time.monotonic()
    try:
        running.update(label=f"{package} test discovery", started=time.monotonic())
        status, output = run_swift([*command, "list"], f"{package} test discovery", DISCOVERY_TIMEOUT,
                                   token_check=token_check)
        if status:
            return status
        tests = declared_tests(output)
        required_skips, display = expected_skips(package, tests)
        runs = test_runs(package, tests)
    except IncompleteRun as error:
        report(f"Swift test gate: {error}", sys.stderr, token_check)
        return 1
    report(f"Swift test gate: {package} declares {len(tests)} tests", sys.stdout, token_check)
    outcomes = []
    incomplete = False
    with tempfile.TemporaryDirectory(prefix="swift-test-gate-") as directory:
        # Every invocation runs, even after an earlier one fails, so one log
        # shows each target's result. The gate deadline bounds them together.
        # A filtered invocation still starts every test target; each one its
        # filter selects nothing from writes a zero-test summary (see audit).
        targets = {test_target(test) for test in tests}
        for index, (target, run_options, subset) in enumerate(runs):
            label = package if target is None else f"{package} {target}"
            if target is not None:
                report(f"Swift test gate: {label}: {len(subset)} tests, {' '.join(run_options)}", sys.stdout)
            names = runner_names(subset)
            run_skips = {name: reason for name, reason in required_skips.items() if names[name]}
            # SwiftPM can lose console reads split inside a UTF-8 character. Swift
            # Testing writes this invocation's records directly to its own file.
            event_path = Path(directory) / f"events-{index}.jsonl"
            running.update(label=label, started=time.monotonic())
            try:
                status, _ = run_swift([*command, *run_options, "--event-stream-output-path", str(event_path)],
                                      f"{label} test summaries", RUN_TIMEOUT, stream=True, token_check=token_check)
            except IncompleteRun as error:
                report(f"Swift test gate: INCOMPLETE: {error}", sys.stderr, token_check)
                incomplete = True
                invocation_report(label, running["started"], gate_started, token_check)
                continue
            invocation_report(label, running["started"], gate_started, token_check)
            try:
                optional = frame_skips_after_run(display, names)
                run_skips = {name: reason for name, reason in run_skips.items() if name not in optional}
                with event_path.open(encoding="utf-8") as events:
                    outcomes.append((target, status, audit(subset, events, run_skips, token_check,
                                                                 0 if target is None else
                                                                 len(targets - {test_target(t) for t in subset}),
                                                                 optional, display)))
            except (OSError, UnicodeError, json.JSONDecodeError) as error:
                report(f"Swift test gate: INCOMPLETE: could not read Swift Testing events for {label}: {error} "
                       f"(runner exit {status})", sys.stderr, token_check)
                incomplete = True
            except IncompleteRun as error:
                where = "" if target is None else f"{target}: "
                report(f"Swift test gate: INCOMPLETE: {where}{error} (runner exit {status})", sys.stderr, token_check)
                incomplete = True
        running.clear()
    budget_report(package, gate_started, sys.stdout, token_check)
    if incomplete:
        return 1
    status = next((status for _, status, _ in outcomes if status), 0)
    result = "passed" if all(result == "passed" for _, _, result in outcomes) else "failed"
    failing = [f"{target}: summary {result}, runner exit {status}" for target, status, result in outcomes
               if target is not None and (status or result != "passed")]
    detail = f" ({'; '.join(failing)})" if failing else ""
    report(f"Swift test gate: complete {len(tests)}/{len(tests)}; summary {result}; runner exit {status}{detail}",
           sys.stdout)
    return 0 if status == 0 and result == "passed" else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
