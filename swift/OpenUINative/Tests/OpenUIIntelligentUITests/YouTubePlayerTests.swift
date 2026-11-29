// The mounted YouTube player (#184) against a loopback stand-in for
// youtube-nocookie.com (YouTubeLoopback): what it loads, what it refuses,
// what it hands to the browser, and how it follows its window. Every test
// here needs a display; none loads the real YouTube.
import AppKit
import Foundation
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing
import WebKit

extension CollectionDrawingTests {
@Suite(NativeTestWatchdog()) @MainActor struct YouTubePlayerTests {
    @MainActor final class HandoffLog {
        var opened: [URL] = []
    }

    @Test(.requiresDisplay) func onlyTheBuiltEmbedAddressLoadsWithNoReferrerOrSharedCookie() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        // The model's URL points elsewhere on the fixture; only its id is used.
        let model = server.base.appending(path: "elsewhere").absoluteString + "?v=dQw4w9WgXcQ&next=/evil"
        let handoff = HandoffLog()
        let mounted = try await mount("root = Col([YouTube(\(try literal(model)), \"Launch talk\")], 0)",
                                      server: server, handoff: handoff)
        defer { mounted.window.closeForTest() }
        let first = try await webView(in: mounted)
        try await requireText("player page", in: first, mounted: mounted)
        #expect(first.url == server.base.appending(path: "embed/dQw4w9WgXcQ"))
        #expect(first.accessibilityLabel() == "Launch talk")

        try await mounted.live.show(response: """
        root = Col([YouTube(\(try literal(model)), "Launch talk"), YouTube("AAAAAAAAAAA")], 0)
        """, streaming: false)
        try await waitFor("the second player", in: mounted) { webViews(in: mounted.host).count == 2 }
        let second = try #require(webViews(in: mounted.host).first { $0 !== first })
        try await requireText("player page", in: second, mounted: mounted)
        #expect(second.url == server.base.appending(path: "embed/AAAAAAAAAAA"))
        #expect(second.accessibilityLabel() == "YouTube video")

        // The first player's own store keeps its cookie; no other store sees it.
        first.reload()
        try await waitFor("the first player's reload", in: mounted) {
            server.requests.contains { $0.cookie == "player=dQw4w9WgXcQ" }
        }
        let requests = server.requests
        #expect(requests.map(\.path).sorted() == ["/embed/AAAAAAAAAAA", "/embed/dQw4w9WgXcQ", "/embed/dQw4w9WgXcQ"])
        #expect(requests.allSatisfy { $0.referer == nil })
        #expect(requests.filter { $0.cookie != nil }.map(\.cookie) == ["player=dQw4w9WgXcQ"])
        #expect(requests.first { $0.path == "/embed/AAAAAAAAAAA" }?.cookie == nil)
        #expect(handoff.opened.isEmpty)
    }

    /// Upstream's sandbox has `allow-popups` but no `allow-top-navigation`
    /// or `allow-forms`: "Watch on YouTube" (a `target="_blank"` link) opens
    /// youtube.com in a new tab, and nothing navigates the player itself.
    /// Here the clicked link and a clicked `window.open` go to the default
    /// browser, for https on YouTube's own hosts only; everything else is
    /// refused and never reaches the server. The hand-off is recorded, not
    /// opened, and WebKit never loads it.
    @Test(.requiresDisplay) func navigationFramesAndPopupsOutsideTheEmbedAreRefusedAndClickedLinksGoToTheBrowser() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><meta charset="utf-8">
        <style>html,body{margin:0;background:#000;color:#fff;font:12px sans-serif}
        a,button{position:absolute;left:8px;height:18px;margin:0;display:block}</style>
        <body><div id="status">player page</div>
        <a style="top:20px" href="https://www.youtube.com/watch?v=dQw4w9WgXcQ" target="_blank" onclick="show('watch clicked')">Watch on YouTube</a>
        <a style="top:40px" href="/clicked-blank-http" target="_blank" onclick="show('http blank clicked')">Plain link</a>
        <a style="top:60px" href="/clicked-self" onclick="show('self clicked')">Self link</a>
        <a style="top:80px" href="/clicked-top" target="_top" onclick="show('top clicked')">Top link</a>
        <button style="top:100px" onclick="show(window.open('https://youtu.be/dQw4w9WgXcQ') === null ? 'popup handed off' : 'popup window returned')">Popup</button>
        <form method="post" action="/form" style="position:absolute;top:120px;left:8px;margin:0">
        <button style="position:static" onclick="show('form clicked')">Submit</button></form>
        <a style="top:150px" href="https://example.com/" target="_blank" onclick="show('other host clicked')">Other host</a>
        <script>
        function show(text) { document.getElementById('status').textContent = text; }
        const popup = window.open('https://www.youtube.com/script-popup');
        const frame = document.createElement('iframe');
        frame.style.display = 'none';
        frame.src = '/nested-frame';
        document.body.append(frame);
        try { top.location = '/script-top'; } catch {}
        setTimeout(() => { location.href = '/script-self'; }, 0);
        show(popup === null ? 'script popup blocked' : 'script popup opened');
        </script>
        """)
        defer { server.stop() }
        let handoff = HandoffLog()
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: handoff)
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let address = server.base.appending(path: "embed/dQw4w9WgXcQ")
        try await requireText("script popup blocked", in: web, mounted: mounted)
        for (y, marker) in [(29, "watch clicked"), (49, "http blank clicked"), (69, "self clicked"),
                            (89, "top clicked"), (109, "popup handed off"), (129, "form clicked"),
                            (159, "other host clicked")] {
            try await clickPage(at: CGPoint(x: 20, y: y), in: web, mounted: mounted)
            try await requireText(marker, in: web, mounted: mounted)
        }
        let coordinator = try #require(web.navigationDelegate as? YouTubePlayerBrowser.Coordinator)
        // A load the host itself starts is held to the same rule.
        let host = server.base.appending(path: "host-navigation")
        web.load(URLRequest(url: host))
        try await waitFor("the host navigation's refusal", in: mounted) {
            coordinator.records.contains { $0.url == host && $0.decision == .refuse }
        }
        try await requireText("other host clicked", in: web, mounted: mounted)
        let watch = try #require(URL(string: "https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        let popupAddress = try #require(URL(string: "https://youtu.be/dQw4w9WgXcQ"))
        #expect(handoff.opened == [watch, popupAddress])
        #expect(web.url == address)
        #expect(webViews(in: mounted.host) == [web])
        #expect(server.paths == ["/embed/dQw4w9WgXcQ"])
        let refused = Set(coordinator.records.filter { $0.decision == .refuse }.compactMap { $0.url?.path() })
        #expect(refused.isSuperset(of: ["/nested-frame", "/clicked-blank-http", "/clicked-self", "/clicked-top",
                                        "/form", "/host-navigation"]), "\(refused)")
        #expect(coordinator.records.contains { $0.url?.host() == "example.com" && $0.decision == .refuse })
        #expect(coordinator.loads == 1)
    }

    @Test(.requiresDisplay) func aRedirectedEmbedIsRefusedBeforeItsTargetIsRequested() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        try server.redirectEmbed(to: "/landing")
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try #require(web.navigationDelegate as? YouTubePlayerBrowser.Coordinator)
        try await waitFor("the redirect's refusal", in: mounted) {
            coordinator.records.contains { $0.url?.path() == "/landing" && $0.decision == .refuse }
        }
        try await requireQuiet("no request to the redirect's target", in: mounted) {
            server.paths == ["/embed/dQw4w9WgXcQ"]
        }
        #expect(web.url?.path() != "/landing")
    }

    /// Upstream's iframe is `loading="lazy"`.
    @Test(.requiresDisplay) func theVideoLoadsOnlyOnceItsBoxComesIntoView() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        let mounted = try await mount("root = Text(\"Viewport\")", server: server, handoff: HandoffLog(), height: 200,
                                      observeProgramDrawing: true)
        defer { mounted.window.closeForTest() }
        // As ImageWindowTests: keep the window its size, then scroll the
        // program in an AppKit scroll view.
        mounted.host.sizingOptions = []
        let scroll = NSScrollView(frame: mounted.host.frame)
        mounted.window.contentView = scroll
        mounted.host.autoresizingMask = [.width]
        mounted.host.setFrameSize(CGSize(width: scroll.contentSize.width, height: 800))
        scroll.documentView = mounted.host
        scrollTo(scroll, y: 0)
        try await mounted.live.show(response: """
        root = Col([Box([], null, null, null, null, null, null, null, 500), YouTube("dQw4w9WgXcQ")], 0)
        """, streaming: false)
        try await mounted.waitForProgramDrawing()
        #expect(try mounted.rect("/children/1").minY == 500)
        try await requireQuiet("no player or request while the video is below the viewport", in: mounted) {
            server.paths.isEmpty && webViews(in: mounted.host).isEmpty
        }
        scrollTo(scroll, y: 450)
        let web = try await webView(in: mounted)
        try await requireText("player page", in: web, mounted: mounted)
        scrollTo(scroll, y: 0)
        try await requireQuiet("the player staying loaded once scrolled away", in: mounted) {
            server.paths == ["/embed/dQw4w9WgXcQ"] && webViews(in: mounted.host) == [web]
        }
    }

    @Test(.requiresDisplay) func aStreamedVideoWaitsForItsFullStatement() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        let mounted = try await mount("root = Text(\"Waiting\")", server: server, handoff: HandoffLog(),
                                      observeProgramDrawing: true)
        defer { mounted.window.closeForTest() }
        for partial in ["root = Col([YouTube(\"dQw4w9WgXcQ\"", "root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)"] {
            try await mounted.live.show(response: partial, streaming: true)
            try await mounted.waitForProgramDrawing()
            #expect(mounted.live.hasUnfinishedStatements)
            try await requireQuiet("no player while the statement is unfinished", in: mounted) {
                server.paths.isEmpty && webViews(in: mounted.host).isEmpty
            }
        }
        try await mounted.live.show(response: "root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)\n", streaming: true)
        let web = try await webView(in: mounted)
        try await requireText("player page", in: web, mounted: mounted)
        #expect(server.paths == ["/embed/dQw4w9WgXcQ"])
    }

    /// A playing video keeps playing behind a hidden window and is the same
    /// page when it shows, as in a browser tab that is out of sight.
    @Test(.requiresDisplay, arguments: ["orderOut", "app-hide"])
    func aPlayingVideoKeepsItsPageWhenItsWindowHidesAndShows(_ how: String) async throws {
        let server = try await YouTubeLoopback.start(page: Self.playingPage)
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let before = try await playback(in: web, mounted: mounted, after: nil)
        switch how {
        case "app-hide": NSApp.hide(nil)
        default: mounted.window.orderOut(nil)
        }
        try await waitFor("the window to hide by \(how)", in: mounted) { !mounted.window.isVisible }
        try await requireQuiet("the hidden player keeping its page", in: mounted) {
            webViews(in: mounted.host) == [web] && server.paths.count == 1
        }
        switch how {
        case "app-hide": NSApp.unhide(nil)
        default: mounted.window.orderFrontRegardless()
        }
        try await waitFor("the window to show after \(how)", in: mounted) { mounted.window.isVisible }
        let after = try await playback(in: web, mounted: mounted, after: before)
        #expect(after.token == before.token)
        #expect(webViews(in: mounted.host) == [web])
        #expect(server.paths == ["/embed/dQw4w9WgXcQ"])
        #expect((web.navigationDelegate as? YouTubePlayerBrowser.Coordinator)?.loads == 1)
    }

    /// Closing the window closes the page and stops the video; showing the
    /// window again loads the embed afresh, as reopening a page does.
    @Test(.requiresDisplay) func closingTheWindowStopsTheVideoAndReopeningLoadsItAfresh() async throws {
        let server = try await YouTubeLoopback.start(page: Self.playingPage)
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        weak let closed = try await webView(in: mounted)
        let before = try await playback(in: try #require(closed), mounted: mounted, after: nil)
        mounted.window.close()
        try await waitFor("the closed window's page to be released", in: mounted) {
            closed == nil && webViews(in: mounted.host).isEmpty
        }
        try await requireQuiet("no load while the window is closed", in: mounted) {
            server.paths.count == 1 && webViews(in: mounted.host).isEmpty
        }
        mounted.window.makeKeyAndOrderFront(nil)
        let reopened = try await webView(in: mounted)
        let after = try await playback(in: reopened, mounted: mounted, after: nil)
        #expect(after.token != before.token)
        #expect(server.paths == ["/embed/dQw4w9WgXcQ", "/embed/dQw4w9WgXcQ"])
    }

    @Test(.requiresDisplay) func removingTheVideoClosesItsPage() async throws {
        let server = try await YouTubeLoopback.start(page: Self.playingPage)
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        weak let removed = try await webView(in: mounted)
        _ = try await playback(in: try #require(removed), mounted: mounted, after: nil)
        try await mounted.live.show(response: "root = Col([Text(\"No video\")], 0)", streaming: false)
        try await waitFor("the removed player's page to be released", in: mounted) {
            removed == nil && webViews(in: mounted.host).isEmpty
        }
        #expect(server.paths == ["/embed/dQw4w9WgXcQ"])
    }

    @Test(.requiresDisplay) func onlyClicksInsideTheVideoReachIt() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><body style="margin:0;overflow:hidden"><span id="result">waiting for click</span>
        <button style="position:absolute;top:120px;left:10px;width:120px;height:120px"
            onclick="document.getElementById('result').textContent = 'inside click received'">Play</button>
        """)
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\"), Text(\"Below\")], 0)",
                                      server: server, handoff: HandoffLog(), height: 240)
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        try await requireText("waiting for click", in: web, mounted: mounted)
        #expect(try mounted.rect("/children/0").size == CGSize(width: 320, height: 180))
        // The button overflows the 180-point box; its part below is outside.
        try await clickPage(at: CGPoint(x: 49, y: 200), in: web, mounted: mounted, inside: false)
        try await requireQuiet("300 ms for a late click outside to arrive", in: mounted) { true }
        try await requireText("waiting for click", in: web, mounted: mounted)
        try await clickPage(at: CGPoint(x: 49, y: 150), in: web, mounted: mounted)
        try await requireText("inside click received", in: web, mounted: mounted)
    }

    // MARK: - Fix round 1: refused or inert, each on the loopback fixture

    @Test(.requiresDisplay) func aCrossOriginRedirectIsRefusedAndTheOtherOriginGetsNoRequest() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        let other = try await YouTubeLoopback.start(page: "<!doctype html><body>other origin</body>")
        defer { other.stop() }
        let landing = other.base.appending(path: "landing")
        try server.redirectEmbed(to: landing.absoluteString)
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        try await waitFor("the cross-origin redirect's refusal", in: mounted) {
            coordinator.records.contains { $0.url == landing && $0.target == .topFrame && $0.decision == .refuse }
        }
        try await requireQuiet("no request at the other origin", in: mounted) {
            other.requests.isEmpty && server.paths == ["/embed/dQw4w9WgXcQ"]
        }
        #expect(web.url?.port != other.origin.port)
    }

    /// The test-only seam lets one redirect past the request policy; the
    /// response policy still refuses its page, so it never draws.
    @Test(.requiresDisplay) func aRedirectPastTheRequestPolicyIsRefusedByTheResponsePolicy() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        try server.redirectEmbed(to: "/landing")
        let landing = server.base.appending(path: "landing")
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog(),
                                      admitOnce: landing)
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        try await waitFor("the response policy's refusal of the redirect's page", in: mounted) {
            coordinator.refusedResponses.contains(landing)
        }
        #expect(coordinator.records.contains { $0.url == landing && $0.decision == .allow })
        try await requireQuiet("the refused page never drawing", in: mounted) {
            web.url != landing && !web.isLoading
        }
        #expect(await pageText(web)?.contains("loopback target reached") != true)
        #expect(server.paths == ["/embed/dQw4w9WgXcQ", "/landing"])
    }

    @Test(.requiresDisplay) func aServiceWorkerDoesNotOutliveItsClosedWindow() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><body><div id="status">starting</div><script>
        const show = text => { document.getElementById('status').textContent = text; };
        (async () => {
          if (!('serviceWorker' in navigator)) { show('before 0; no service workers'); return; }
          const before = (await navigator.serviceWorker.getRegistrations()).length;
          try {
            await navigator.serviceWorker.register('/sw.js');
            await navigator.serviceWorker.ready;
            show('before ' + before + '; registered');
          } catch (error) { show('before ' + before + '; refused ' + error.name); }
        })();
        </script>
        """)
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        weak let closed = try await webView(in: mounted)
        try await requireText("before 0;", in: try #require(closed), mounted: mounted)
        let first = await pageText(try #require(closed)) ?? ""
        let outcome = ["registered", "refused ", "no service workers"].filter { first.contains($0) }
        try #require(outcome.count == 1, "First load's service-worker outcome: \(String(reflecting: first))")
        print("[youtube-service-worker] first load: \(first)")
        if outcome == ["registered"] {
            #expect(server.paths.contains("/sw.js"), "\(server.paths)")
        }
        mounted.window.close()
        try await waitFor("the closed window's page to be released", in: mounted) {
            closed == nil && webViews(in: mounted.host).isEmpty
        }
        mounted.window.makeKeyAndOrderFront(nil)
        let reopened = try await webView(in: mounted)
        // A fresh store: no registration survives, and the embed comes from
        // the network, not the old worker's cache.
        try await requireText("before 0;", in: reopened, mounted: mounted)
        #expect(await pageText(reopened)?.contains("served by the service worker") != true)
        let paths = server.paths
        #expect(paths.filter { $0 == "/embed/dQw4w9WgXcQ" }.count == 2)
        #expect(paths.allSatisfy { $0 == "/embed/dQw4w9WgXcQ" || $0 == "/sw.js" }, "\(paths)")
    }

    @Test(.requiresDisplay) func aSourcelessFrameNavigatedByScriptIsRefused() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><body><div id="status">starting</div><script>
        const frame = document.createElement('iframe');
        document.body.append(frame);
        frame.contentWindow.location = '/frame-nav';
        document.getElementById('status').textContent = 'frame navigated';
        </script>
        """)
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        try await requireText("frame navigated", in: web, mounted: mounted)
        try await waitFor("the frame navigation's refusal", in: mounted) {
            coordinator.records.contains { $0.url?.path() == "/frame-nav" && $0.target == .childFrame && $0.decision == .refuse }
        }
        try await requireQuiet("no request for the frame", in: mounted) { server.paths == ["/embed/dQw4w9WgXcQ"] }
    }

    @Test(.requiresDisplay) func newWindowLinksWithOtherSchemesOpenNothing() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><style>html,body{margin:0;font:12px sans-serif}a{position:absolute;left:8px;height:18px;display:block}</style>
        <body><div id="status">player page</div>
        <a style="top:20px" href="mailto:x@y" target="_blank" onclick="show('mail clicked')">Mail</a>
        <a style="top:40px" href="itms-apps://x" target="_blank" onclick="show('store clicked')">Store</a>
        <a style="top:60px" href="openui-test://x" target="_blank" onclick="show('custom clicked')">Custom</a>
        <script>function show(text) { document.getElementById('status').textContent = text; }</script>
        """)
        defer { server.stop() }
        let handoff = HandoffLog()
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: handoff)
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        let windows = visibleWindows
        try await requireText("player page", in: web, mounted: mounted)
        for (y, marker) in [(29, "mail clicked"), (49, "store clicked"), (69, "custom clicked")] {
            try await clickPage(at: CGPoint(x: 20, y: y), in: web, mounted: mounted)
            try await requireText(marker, in: web, mounted: mounted)
        }
        try await waitFor("each scheme's refusal", in: mounted) {
            Set(coordinator.records.filter { $0.decision == .refuse }.compactMap { $0.url?.scheme })
                .isSuperset(of: ["mailto", "itms-apps", "openui-test"])
        }
        try await requireQuiet("nothing opened", in: mounted) {
            handoff.opened.isEmpty && visibleWindows == windows && webViews(in: mounted.host) == [web]
        }
        #expect(server.paths == ["/embed/dQw4w9WgXcQ"])
    }

    @Test(.requiresDisplay) func anEmbedServedAsADownloadIsRefusedAndNothingIsWritten() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        try server.answerEmbed(as: .download)
        let downloads = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask).first?
            .appending(path: "video.bin")
        let existedBefore = downloads.map { FileManager.default.fileExists(atPath: $0.path) } ?? false
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        let address = server.base.appending(path: "embed/dQw4w9WgXcQ")
        try await waitFor("the download response's refusal", in: mounted) { coordinator.refusedResponses.contains(address) }
        try await requireQuiet("no download", in: mounted) { !web.isLoading && server.paths == ["/embed/dQw4w9WgXcQ"] }
        let existsAfter = downloads.map { FileManager.default.fileExists(atPath: $0.path) } ?? false
        #expect(existsAfter == existedBefore)
    }

    /// Client certificates are a manual check: the fixture has no TLS client
    /// authentication. The disposition rule is unit-tested in YouTubeTests.
    @Test(.requiresDisplay) func aBasicChallengeShowsNoSheetAndIsNotRetriedWithCredentials() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        try server.answerEmbed(as: .auth)
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let windows = visibleWindows
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        try await waitFor("the Basic challenge's cancellation", in: mounted) {
            coordinator.cancelledChallenges.contains(NSURLAuthenticationMethodHTTPBasic)
        }
        try await requireQuiet("no sheet and no retry", in: mounted) {
            mounted.window.attachedSheet == nil && visibleWindows == windows
                && server.requests.allSatisfy { $0.authorization == nil } && server.paths == ["/embed/dQw4w9WgXcQ"]
        }
    }

    @Test(.requiresDisplay) func javaScriptPanelsAndTheFilePickerOpenNothing() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><body style="margin:0"><div id="status">starting</div>
        <input id="file" type="file" style="position:absolute;top:40px;left:10px;width:200px;height:40px">
        <script>
        alert('hello');
        const confirmed = confirm('Sure?');
        const answer = prompt('Name?', 'default');
        document.getElementById('status').textContent = confirmed + ' ' + answer;
        document.getElementById('file').addEventListener('click', () => {
          document.getElementById('status').textContent += ' picker';
        });
        </script>
        """)
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        try await requireText("false null", in: web, mounted: mounted)
        let windows = visibleWindows
        try await clickPage(at: CGPoint(x: 50, y: 60), in: web, mounted: mounted)
        try await requireText("false null picker", in: web, mounted: mounted)
        try await waitFor("the file picker's refusal", in: mounted) {
            coordinator.refusedPanels == ["alert", "confirm", "prompt", "open"]
        }
        try await requireQuiet("no sheet, panel or window", in: mounted) {
            mounted.window.attachedSheet == nil && visibleWindows == windows
        }
    }

    /// No hand-off without a real mouse-down in the player within the last
    /// second:
    /// - A script's `a.click()` on a `target="_blank"` link with no user
    ///   gesture is dropped by WebKit's popup blocker before any policy call
    ///   (javaScriptCanOpenWindowsAutomatically is off), so nothing is handed off.
    /// - A keyboard activation (Return on the focused link) is a user gesture
    ///   to WebKit and reaches the policy as a link activation, but has no
    ///   mouse-down: the player refuses it.
    /// - A real click on the same link is handed off.
    @Test(.requiresDisplay) func aScriptClickOnANewWindowLinkIsNotHandedOff() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><style>html,body{margin:0;font:12px sans-serif}</style>
        <body><div id="status">player page</div>
        <a id="watch" style="position:absolute;top:20px;left:8px;height:18px;display:block"
            href="https://www.youtube.com/watch?v=dQw4w9WgXcQ" target="_blank">Watch on YouTube</a>
        <script>
        document.getElementById('watch').click();
        document.getElementById('status').textContent = 'script clicked';
        </script>
        """)
        defer { server.stop() }
        let handoff = HandoffLog()
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: handoff)
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        let watch = try #require(URL(string: "https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        try await requireText("script clicked", in: web, mounted: mounted)
        try await requireQuiet("no hand-off for the script click", in: mounted) {
            handoff.opened.isEmpty && !coordinator.records.contains { $0.url == watch && $0.decision != .refuse }
        }
        _ = await evaluate("document.getElementById('watch').focus()", in: web)
        mounted.window.makeFirstResponder(web)
        for type in [NSEvent.EventType.keyDown, .keyUp] {
            let key = try #require(NSEvent.keyEvent(with: type, location: .zero, modifierFlags: [],
                timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: mounted.window.windowNumber, context: nil,
                characters: "\r", charactersIgnoringModifiers: "\r", isARepeat: false, keyCode: 36))
            if type == .keyDown { web.keyDown(with: key) } else { web.keyUp(with: key) }
        }
        try await waitFor("the keyboard activation's refusal", in: mounted, state: { "\(coordinator.records)" }) {
            coordinator.records.contains { $0.url == watch && $0.target == .newWindow(userActivated: false) && $0.decision == .refuse }
        }
        try await requireQuiet("no hand-off without a real click", in: mounted) { handoff.opened.isEmpty }
        try await clickPage(at: CGPoint(x: 20, y: 29), in: web, mounted: mounted)
        try await waitFor("the real click's hand-off", in: mounted) { handoff.opened == [watch] }
    }

    /// Element fullscreen (upstream's `allow="fullscreen"`), entered on a
    /// click; closing the window then closes the page and leaves no
    /// fullscreen window behind.
    @Test(.requiresDisplay) func closingTheWindowDuringFullscreenReleasesThePlayer() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><body style="margin:0"><div id="status">starting</div>
        <button style="position:absolute;top:40px;left:10px;width:120px;height:40px" onclick="
          document.documentElement.requestFullscreen().then(
            () => { document.getElementById('status').textContent = 'fullscreen on'; },
            error => { document.getElementById('status').textContent = 'fullscreen refused ' + error.name + ' ' + error.message + ' visibility=' + document.visibilityState + ' enabled=' + document.fullscreenEnabled ; });
        ">Fullscreen</button>
        """)
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        weak let player = try await webView(in: mounted)
        let coordinator = try coordinator(of: try #require(player))
        try await requireText("starting", in: try #require(player), mounted: mounted)
        mounted.window.level = .floating
        mounted.window.orderFrontRegardless()
        let unoccluded = try await mounted.waitForLayout("the window to be unoccluded", for: .seconds(3)) {
            mounted.window.occlusionState.contains(.visible)
        }
        // WebKit gives transient activation, which requestFullscreen needs,
        // only to a page it sees as visible. Where this host keeps the window
        // occluded, or WebKit reports the page hidden, the test cancels itself
        // naming which; the gate requires that cancel exactly when its probe
        // window stays occluded (OCCLUSION_TESTS, and on GitHub
        // GITHUB_OCCLUSION_ALLOWANCE, in scripts/check-swift-tests.py).
        // Any other refusal to enter fullscreen still fails below.
        if !unoccluded { try WindowOcclusion.cancel(WindowOcclusion.occludedReason) }
        if await evaluateString("document.visibilityState", in: try #require(player)) == "hidden" {
            try WindowOcclusion.cancel(WindowOcclusion.hiddenPageReason)
        }
        try await clickPage(at: CGPoint(x: 50, y: 60), in: try #require(player), mounted: mounted)
        try await requireText("fullscreen on", in: try #require(player), mounted: mounted)
        mounted.window.close()
        try await waitFor("the fullscreen player's release", in: mounted, timeout: .seconds(10)) {
            player == nil && coordinator.webView == nil
        }
        #expect(coordinator.closes == 1)
        try await waitFor("no fullscreen window left", in: mounted, timeout: .seconds(10)) {
            !NSApp.windows.contains { $0.isVisible && String(describing: type(of: $0)).contains("FullScreen") }
        }
        #expect(server.paths == ["/embed/dQw4w9WgXcQ"])
    }

    /// One real click opens at most one tab: a loop of `a.click()` inside
    /// the click's handler hands off once.
    @Test(.requiresDisplay) func oneRealClickHandsOffAtMostOnce() async throws {
        let server = try await YouTubeLoopback.start(page: """
        <!doctype html><body style="margin:0"><div id="status">player page</div>
        <a id="watch" href="https://www.youtube.com/watch?v=dQw4w9WgXcQ" target="_blank">Watch on YouTube</a>
        <button style="position:absolute;top:40px;left:10px;width:120px;height:40px" onclick="
          for (let i = 0; i < 5; i++) document.getElementById('watch').click();
          document.getElementById('status').textContent = 'looped';
        ">Loop</button>
        """)
        defer { server.stop() }
        let handoff = HandoffLog()
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: handoff)
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        let watch = try #require(URL(string: "https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        try await requireText("player page", in: web, mounted: mounted)
        try await clickPage(at: CGPoint(x: 50, y: 60), in: web, mounted: mounted)
        try await requireText("looped", in: web, mounted: mounted)
        try await waitFor("the loop's five decisions", in: mounted) {
            coordinator.records.filter { $0.url == watch }.count == 5
        }
        try await requireQuiet("a single hand-off", in: mounted) { handoff.opened == [watch] }
        #expect(coordinator.records.filter { $0.url == watch && $0.decision == .refuse }.count == 4)
    }

    /// A WebContent process that ends is reopened once, and only while its
    /// window shows.
    @Test(.requiresDisplay) func anEndedPageIsReopenedOnceWhileItsWindowShows() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let first = try await webView(in: mounted)
        let coordinator = try coordinator(of: first)
        try await requireText("player page", in: first, mounted: mounted)
        coordinator.webViewWebContentProcessDidTerminate(first)
        let second = try await webView(in: mounted)
        #expect(second !== first)
        #expect(coordinator.restarts == 1 && coordinator.loads == 2)
        try await requireText("player page", in: second, mounted: mounted)
        coordinator.webViewWebContentProcessDidTerminate(second)
        try await requireQuiet("no second restart", in: mounted) {
            coordinator.webView == nil && webViews(in: mounted.host).isEmpty
        }
        #expect(coordinator.restarts == 1 && coordinator.loads == 2)
        #expect(server.paths == ["/embed/dQw4w9WgXcQ", "/embed/dQw4w9WgXcQ"])
    }

    @Test(.requiresDisplay) func anEndedPageInAHiddenWindowIsNotReopened() async throws {
        let server = try await YouTubeLoopback.start(page: "<!doctype html><body>player page</body>")
        defer { server.stop() }
        let mounted = try await mount("root = Col([YouTube(\"dQw4w9WgXcQ\")], 0)", server: server, handoff: HandoffLog())
        defer { mounted.window.closeForTest() }
        let web = try await webView(in: mounted)
        let coordinator = try coordinator(of: web)
        try await requireText("player page", in: web, mounted: mounted)
        mounted.window.orderOut(nil)
        try await waitFor("the window to hide", in: mounted) { !mounted.window.isVisible }
        coordinator.webViewWebContentProcessDidTerminate(web)
        try await requireQuiet("no reopen while hidden", in: mounted) {
            coordinator.webView == nil && webViews(in: mounted.host).isEmpty
        }
        #expect(coordinator.restarts == 0 && coordinator.loads == 1)
        #expect(server.paths == ["/embed/dQw4w9WgXcQ"])
    }

    // MARK: - Helpers

    /// A page that stands in for a playing video: a ticking count and a
    /// token that changes on every load. No sound plays.
    private static let playingPage = """
    <!doctype html><body><div id="status">starting</div><script>
    const token = Math.random().toString(36).slice(2);
    let ticks = 0;
    setInterval(() => { ticks += 1; document.getElementById('status').textContent = token + ' ' + ticks; }, 50);
    </script>
    """

    private struct Playback {
        let token: String
        let ticks: Int
    }

    /// Waits until the page has ticked at least three times, or past `after`.
    private func playback(in web: WKWebView, mounted: CollectionWindow, after earlier: Playback?) async throws -> Playback {
        NativeTestWatchdog.beginWaiting("the stand-in video to play")
        defer { NativeTestWatchdog.finishedWaiting() }
        let clock = ContinuousClock()
        let deadline = clock.now + .seconds(5)
        var last: String?
        while clock.now < deadline {
            last = await pageText(web)
            let words = last?.split(separator: " ") ?? []
            if words.count == 2, let ticks = Int(words[1]) {
                let playback = Playback(token: String(words[0]), ticks: ticks)
                if let earlier, playback.token == earlier.token ? ticks > earlier.ticks : true { return playback }
                if earlier == nil, ticks >= 3 { return playback }
            }
            try await clock.sleep(for: .milliseconds(50))
            await mounted.settle()
        }
        throw CollectionInputFailure(description: "The stand-in video did not play; last text \(String(describing: last)).")
    }

    private func mount(_ program: String, server: YouTubeLoopback, handoff: HandoffLog, height: CGFloat = 240,
                       observeProgramDrawing: Bool = false, admitOnce: URL? = nil) async throws -> CollectionWindow {
        let origin = server.origin
        return try await CollectionWindow(program, width: 320, height: height,
                                          observeProgramDrawing: observeProgramDrawing) { element, _ in
            guard element.typeName == "YouTube" else { return nil }
            return AnyView(YouTubeView(element: element)
                .environment(\.youTubeEmbedOrigin, origin)
                .environment(\.youTubeBrowserHandoff, YouTubeBrowserHandoff { handoff.opened.append($0) })
                .environment(\.youTubeAdmitOnceForTesting, admitOnce))
        }
    }

    private func literal(_ string: String) throws -> String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .withoutEscapingSlashes
        return String(decoding: try encoder.encode(string), as: UTF8.self)
    }

    private func webViews(in host: NSView) -> [WKWebView] {
        var views: [WKWebView] = []
        var pending = [host]
        while let view = pending.popLast() {
            if let web = view as? WKWebView { views.append(web) }
            else { pending.append(contentsOf: view.subviews.reversed()) }
        }
        return views
    }

    private func webView(in mounted: CollectionWindow) async throws -> WKWebView {
        try await waitFor("the player's WebKit view to mount", in: mounted) { !webViews(in: mounted.host).isEmpty }
        return try #require(webViews(in: mounted.host).first)
    }

    private func waitFor(_ description: String, in mounted: CollectionWindow, timeout: Duration = .seconds(5),
                         state: () -> String = { "" }, _ condition: () -> Bool) async throws {
        guard try await mounted.waitForLayout(description, for: timeout, until: condition) else {
            throw CollectionInputFailure(description: "Timed out waiting for \(description). \(state())")
        }
    }

    /// The skip reasons of the fullscreen test, matching the gate's
    /// OCCLUDED_WINDOW_REASON and HIDDEN_PAGE_REASON.
    enum WindowOcclusion {
        static let occludedReason: Comment = "the test window is occluded, so WebKit gives its page no transient activation"
        static let hiddenPageReason: Comment = "WebKit reports the page hidden, so it gives it no transient activation"

        /// Names the reason in a known issue first, as RequiresDisplayFrames
        /// does for a cancelled case, so the gate reads it from the event
        /// stream even where a testEnded message carries no reason.
        static func cancel(_ reason: Comment) throws -> Never {
            withKnownIssue(reason) { Issue.record(reason) }
            try Test.cancel(reason)
        }
    }

    private func evaluateString(_ script: String, in web: WKWebView) async -> String? {
        await withCheckedContinuation { (done: CheckedContinuation<String?, Never>) in
            web.evaluateJavaScript(script, in: nil, in: .defaultClient) { result in
                if case let .success(text as String) = result { done.resume(returning: text) } else { done.resume(returning: nil) }
            }
        }
    }

    private func evaluate(_ script: String, in web: WKWebView) async -> String? {
        await withCheckedContinuation { (done: CheckedContinuation<String?, Never>) in
            web.evaluateJavaScript(script, in: nil, in: .defaultClient) { result in
                if case let .failure(error) = result { done.resume(returning: "\(error)") } else { done.resume(returning: nil) }
            }
        }
    }

    /// Holds for 300 ms after it first holds; fails on any change.
    private func requireQuiet(_ description: String, in mounted: CollectionWindow, _ condition: () -> Bool) async throws {
        try await waitFor(description, in: mounted, condition)
        let changed = try await mounted.waitForLayout("changes while checking \(description)", for: .milliseconds(300)) { !condition() }
        if changed { throw CollectionInputFailure(description: "State changed while checking \(description).") }
    }

    private func coordinator(of web: WKWebView) throws -> YouTubePlayerBrowser.Coordinator {
        try #require(web.navigationDelegate as? YouTubePlayerBrowser.Coordinator)
    }

    private var visibleWindows: [NSWindow] { NSApp.windows.filter(\.isVisible) }

    private func pageText(_ web: WKWebView) async -> String? {
        await withCheckedContinuation { (read: CheckedContinuation<String?, Never>) in
            web.evaluateJavaScript("document.body ? document.body.innerText : ''", in: nil, in: .defaultClient) { result in
                if case let .success(text as String) = result { read.resume(returning: text) }
                else { read.resume(returning: nil) }
            }
        }
    }

    private func requireText(_ text: String, in web: WKWebView, mounted: CollectionWindow) async throws {
        NativeTestWatchdog.beginWaiting("WebKit to return text \(String(reflecting: text))")
        defer { NativeTestWatchdog.finishedWaiting() }
        let clock = ContinuousClock()
        let deadline = clock.now + .seconds(5)
        var last: String?
        while clock.now < deadline {
            last = await pageText(web)
            if last?.contains(text) == true { return }
            try await clock.sleep(for: .milliseconds(100))
            await mounted.settle()
        }
        throw CollectionInputFailure(description: "Timed out waiting for page text \(String(reflecting: text)); last \(String(describing: last)), URL \(web.url?.absoluteString ?? "none").")
    }

    // As HtmlViewTests' clickPage: resolve AppKit's hit target first, then
    // deliver the click to the web view. Page CSS pixels are the view's points.
    private func clickPage(at point: CGPoint, in web: WKWebView, mounted: CollectionWindow, inside: Bool = true) async throws {
        NativeTestWatchdog.waitingFor("AppKit to dispatch the player click at \(point)")
        mounted.host.layoutSubtreeIfNeeded()
        let bounds = web.bounds
        let local = CGPoint(x: bounds.minX + point.x, y: web.isFlipped ? bounds.minY + point.y : bounds.maxY - point.y)
        let location = web.convert(local, to: nil)
        let host = mounted.host
        let target = host.hitTest(host.superview?.convert(location, from: nil) ?? location)
        let hitsWeb = target === web || target?.isDescendant(of: web) == true
        guard hitsWeb == inside else {
            throw CollectionInputFailure(description: "Player click at \(point) in \(bounds) hit \(String(describing: target)); expected inside=\(inside).")
        }
        if inside { mounted.window.makeFirstResponder(web) }
        for type in [NSEvent.EventType.leftMouseDown, .leftMouseUp] {
            let event = try #require(NSEvent.mouseEvent(with: type, location: location, modifierFlags: [],
                timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: mounted.window.windowNumber,
                context: nil, eventNumber: 0, clickCount: 1, pressure: type == .leftMouseDown ? 1 : 0))
            if !inside { mounted.window.sendEvent(event) }
            else if type == .leftMouseDown { web.mouseDown(with: event) }
            else { web.mouseUp(with: event) }
        }
    }

    private func scrollTo(_ view: NSScrollView, y: CGFloat) {
        let clip = view.contentView
        clip.scroll(to: CGPoint(x: 0, y: y))
        view.reflectScrolledClipView(clip)
    }
}
}
