// YouTube (#184): upstream's id pattern and embed address, the player's
// navigation rules and WebKit configuration, and its drawn box. Nothing here
// opens a window or loads a page; the mounted player is in
// YouTubePlayerTests.
import AppKit
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing
import WebKit

/// Each input with the embed address upstream builds for it, or nil where
/// upstream's component returns null. The answers were computed by running
/// the regex read from the pinned YouTube.tsx (7b7a519) under Bun.
let youTubeAddressCases: [(video: String, address: String?)] = [
    // A bare id, trimmed by JavaScript's `trim` (U+FEFF, U+3000, U+00A0 and U+2028 included).
    ("dQw4w9WgXcQ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("  dQw4w9WgXcQ \n", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("\u{FEFF}dQw4w9WgXcQ\u{3000}", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("\u{A0}dQw4w9WgXcQ\u{2028}", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("_-_-_-_-_-_", "https://www.youtube-nocookie.com/embed/_-_-_-_-_-_"),
    // Each prefix, wherever it is, on any host.
    ("https://youtu.be/dQw4w9WgXcQ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("youtu.be/dQw4w9WgXcQ?t=42", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("https://www.youtube.com/watch?v=dQw4w9WgXcQ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("https://www.youtube.com/watch?feature=share&v=dQw4w9WgXcQ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("https://www.youtube.com/embed/dQw4w9WgXcQ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ?start=5", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("https://www.youtube.com/shorts/abcDEF_-123", "https://www.youtube-nocookie.com/embed/abcDEF_-123"),
    ("https://m.youtube.com/watch?v=dQw4w9WgXcQ&list=PL1", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("https://example.com/page?v=dQw4w9WgXcQ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    // Eleven characters after the prefix, whatever follows; the leftmost match wins.
    ("?v=dQw4w9WgXcQXYZ", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    ("https://youtu.be/AAAAAAAAAAA?v=BBBBBBBBBBB", "https://www.youtube-nocookie.com/embed/AAAAAAAAAAA"),
    ("x/embed/BBBBBBBBBBB youtu.be/AAAAAAAAAAA", "https://www.youtube-nocookie.com/embed/BBBBBBBBBBB"),
    ("/shorts/dQw4w9WgXcQ/embed/AAAAAAAAAAA", "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
    // No match: upstream returns null.
    ("", nil),
    ("   ", nil),
    ("dQw4w9WgXc", nil),
    ("dQw4w9WgXcQQ", nil),
    ("dQw4w9WgXc!", nil),
    ("dQw4w9 WgXcQ", nil),
    ("https://youtu.be/short", nil),
    ("https://www.youtube.com/watch?v=dQw4w9WgXc", nil),
    ("https://vimeo.com/123456789", nil),
    ("dQw4w9WgXcQ\u{85}", nil),
    ("dQw4w9WgXc\u{E9}", nil),
    ("#v=dQw4w9WgXcQ", nil),
    ("YOUTU.BE/dQw4w9WgXcQ", nil),
    ("youtu.be/ dQw4w9WgXcQ", nil),
    ("embed/dQw4w9WgXcQ", nil),
    ("https://www.youtube.com/watch?V=dQw4w9WgXcQ", nil),
    ("https://youtu.be/dQw4w9WgXc\u{661}", nil),
]

@Suite(NativeTestWatchdog()) @MainActor struct YouTubeTests {
    @Test func eachAcceptedFormOfIdOrURLYieldsTheNoCookieEmbedAddress() {
        for (video, address) in youTubeAddressCases {
            #expect(YouTubeEmbed(video: video)?.address(on: .noCookie)?.absoluteString == address,
                    "\(String(reflecting: video))")
        }
    }

    @Test func theAddressTakesOnlyTheParsedIdOnTheOriginItIsGiven() throws {
        let embed = try #require(YouTubeEmbed(video: "http://127.0.0.1:9/elsewhere?v=dQw4w9WgXcQ&next=/evil"))
        #expect(embed.id == "dQw4w9WgXcQ")
        #expect(YouTubeEmbedOrigin.noCookie == YouTubeEmbedOrigin(scheme: "https", host: "www.youtube-nocookie.com", port: nil))
        #expect(embed.address(on: .noCookie)?.absoluteString == "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ")
        let loopback = YouTubeEmbedOrigin(scheme: "http", host: "127.0.0.1", port: 8123)
        #expect(embed.address(on: loopback)?.absoluteString == "http://127.0.0.1:8123/embed/dQw4w9WgXcQ")
    }

    @Test func aLongInputIsScannedOnceAndMatchesAtItsEnd() {
        let long = String(repeating: "/embed/short?", count: 20_000) + "youtu.be/dQw4w9WgXcQ"
        #expect(YouTubeEmbed(video: long)?.id == "dQw4w9WgXcQ")
        #expect(YouTubeEmbed(video: String(repeating: "?v=", count: 20_000)) == nil)
    }

    @Test func titleDefaultsToUpstreamsWording() {
        #expect(YouTubeView.title(from: nil) == "YouTube video")
        #expect(YouTubeView.title(from: .scalar(.string(""))) == "YouTube video")
        #expect(YouTubeView.title(from: .scalar(.null)) == "YouTube video")
        #expect(YouTubeView.title(from: .scalar(.string("Launch talk"))) == "Launch talk")
    }

    /// The top frame admits the one embed address; everything else is
    /// refused, except a link the person clicks to open a new window, which
    /// upstream's `allow-popups` opens in a new tab and the player hands to
    /// the default browser, for https addresses only.
    @Test func navigationRulesAdmitOnlyTheEmbedAndHandClickedNewWindowsToTheBrowser() throws {
        let address = try #require(URL(string: "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"))
        let watch = try #require(URL(string: "https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        func url(_ text: String) throws -> URL { try #require(URL(string: text)) }
        let cases: [(URL?, YouTubePlayerPolicy.Target, YouTubePlayerPolicy.Decision)] = [
            (address, .topFrame, .allow),
            (try url("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ?autoplay=1"), .topFrame, .refuse),
            (try url("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ#t=1"), .topFrame, .refuse),
            (try url("http://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"), .topFrame, .refuse),
            (try url("https://www.youtube-nocookie.com/embed/AAAAAAAAAAA"), .topFrame, .refuse),
            (watch, .topFrame, .refuse),
            (try url("about:blank"), .topFrame, .refuse),
            (nil, .topFrame, .refuse),
            (address, .childFrame, .refuse),
            (try url("about:blank"), .childFrame, .refuse),
            (try url("https://www.google.com/recaptcha"), .childFrame, .refuse),
            (watch, .newWindow(userActivated: true), .openInBrowser(watch)),
            (try url("HTTPS://www.youtube.com/channel/x"), .newWindow(userActivated: true),
             .openInBrowser(try url("HTTPS://www.youtube.com/channel/x"))),
            (watch, .newWindow(userActivated: false), .refuse),
            (try url("http://www.youtube.com/watch?v=dQw4w9WgXcQ"), .newWindow(userActivated: true), .refuse),
            (try url("javascript:alert(1)"), .newWindow(userActivated: true), .refuse),
            (try url("vnd.youtube://dQw4w9WgXcQ"), .newWindow(userActivated: true), .refuse),
            (try url("mailto:x@y.example"), .newWindow(userActivated: true), .refuse),
            (try url("itms-apps://apps.apple.com/app/id1"), .newWindow(userActivated: true), .refuse),
            (try url("openui-test://x"), .newWindow(userActivated: true), .refuse),
            (try url("file:///etc/hosts"), .newWindow(userActivated: true), .refuse),
            (try url("https:relative"), .newWindow(userActivated: true), .refuse),
            (try url("about:blank"), .newWindow(userActivated: true), .refuse),
            (nil, .newWindow(userActivated: true), .refuse),
        ]
        for (target, kind, expected) in cases {
            #expect(YouTubePlayerPolicy.decide(target, in: kind, admitting: address) == expected,
                    "\(target?.absoluteString ?? "nil") in \(kind)")
        }
    }

    /// The maintainer's ruling: hand-off only for https on youtube.com, its
    /// subdomains and youtu.be, matched label by label on the parsed host.
    @Test func handOffIsOnlyForYouTubesOwnHttpsHosts() {
        let handedOff = [
            "https://www.youtube.com/watch?v=x", "https://youtu.be/x",
            "https://www.youtube.com/redirect?q=https%3A%2F%2Fexample.com", "https://youtube.com/",
            "https://m.youtube.com/watch?v=x", "https://a.b.youtube.com/", "https://WWW.YouTube.COM/",
            "https://www.youtube.com:443/watch?v=x",
        ]
        let refused = [
            "https://notyoutube.com/", "https://youtube.com.evil.example/", "https://xn--yutube-wqf.com/",
            "https://y\u{43E}utube.com/", "https://youtube.com@evil.example/", "https://youtube.com./",
            "https://www.youtube.com./watch?v=x", "http://youtube.com/", "https://youtube.com:8443/",
            "https://www.youtube.com:80/", "https://youtu.be.evil.example/", "https://evil.youtu.be/",
            "https://.youtube.com/", "https://youtube.co/", "https://youtube.com%2eevil.example/",
            "https:///youtube.com", "https://x..youtube.com/",
        ]
        let address = URL(string: "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ")!
        for text in handedOff {
            let url = URL(string: text)
            #expect(url != nil && YouTubePlayerPolicy.decide(url, in: .newWindow(userActivated: true), admitting: address)
                == url.map { .openInBrowser($0) }, "\(text)")
            #expect(YouTubePlayerPolicy.decide(url, in: .newWindow(userActivated: false), admitting: address) == .refuse, "\(text)")
        }
        for text in refused {
            #expect(YouTubePlayerPolicy.decide(URL(string: text), in: .newWindow(userActivated: true), admitting: address)
                == .refuse, "\(text) host \(URL(string: text)?.host(percentEncoded: true) ?? "nil")")
        }
        #expect(!YouTubePlayerPolicy.isYouTubeHost(nil))
        #expect(!YouTubePlayerPolicy.isYouTubeHost(""))
        #expect(!YouTubePlayerPolicy.isYouTubeHost("youtube.com."))
        #expect(!YouTubePlayerPolicy.isYouTubeHost("y\u{43E}utube.com"))
        #expect(YouTubePlayerPolicy.isYouTubeHost("youtu.be"))
    }

    /// Hand-off needs a real mouse-down in the player within the last
    /// second; with none, a script's `a.click()` is refused.
    @Test func onlyARecentRealClickCounts() {
        #expect(!YouTubePlayerPolicy.isRecentClick(at: nil, now: 100))
        #expect(YouTubePlayerPolicy.isRecentClick(at: 100, now: 100))
        #expect(YouTubePlayerPolicy.isRecentClick(at: 99, now: 100))
        #expect(!YouTubePlayerPolicy.isRecentClick(at: 98.9, now: 100))
        #expect(!YouTubePlayerPolicy.isRecentClick(at: 101, now: 100))
        #expect(YouTubePlayerPolicy.clickWindow == 1)
    }

    @Test func onlyServerTrustTakesDefaultHandlingAndEveryOtherChallengeIsCancelled() {
        #expect(YouTubePlayerPolicy.disposition(forChallenge: NSURLAuthenticationMethodServerTrust) == .performDefaultHandling)
        for method in [NSURLAuthenticationMethodHTTPBasic, NSURLAuthenticationMethodHTTPDigest, NSURLAuthenticationMethodNTLM,
                       NSURLAuthenticationMethodNegotiate, NSURLAuthenticationMethodClientCertificate,
                       NSURLAuthenticationMethodHTMLForm, NSURLAuthenticationMethodDefault, "unknown"] {
            #expect(YouTubePlayerPolicy.disposition(forChallenge: method) == .cancelAuthenticationChallenge, "\(method)")
        }
    }

    @Test func theContextMenuIsEmptied() {
        let menu = NSMenu()
        for title in ["Open Link in New Window", "Download Linked File", "Copy Link", "Reload"] {
            menu.addItem(withTitle: title, action: nil, keyEquivalent: "")
        }
        YouTubePlayerBrowser.PlayerWebView.scrub(menu)
        #expect(menu.items.isEmpty)
    }

    @Test func aResponseIsAdmittedOnlyForTheEmbedAddressInTheTopFrame() throws {
        let address = try #require(URL(string: "https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"))
        let redirected = try #require(URL(string: "https://www.youtube.com/watch?v=dQw4w9WgXcQ"))
        #expect(YouTubePlayerPolicy.admitsResponse(from: address, topFrame: true, admitting: address))
        #expect(!YouTubePlayerPolicy.admitsResponse(from: redirected, topFrame: true, admitting: address))
        #expect(!YouTubePlayerPolicy.admitsResponse(from: address, topFrame: false, admitting: address))
        #expect(!YouTubePlayerPolicy.admitsResponse(from: nil, topFrame: true, admitting: address))
        // Never a download: not a showable type, or sent as an attachment.
        #expect(!YouTubePlayerPolicy.admitsResponse(from: address, topFrame: true, canShow: false, admitting: address))
        #expect(!YouTubePlayerPolicy.admitsResponse(from: address, topFrame: true, attachment: true, admitting: address))
    }

    /// A fresh non-persistent store per player, so no cookie is shared with
    /// another player, with HtmlView or with the person's browser; scripts
    /// only from the page itself, no injected script or message handler, no
    /// window opened without a click, and no playback before one.
    @Test func eachPlayerHasItsOwnEphemeralStoreAndNoInjectedScripts() {
        let first = YouTubePlayerBrowser.configuration()
        let second = YouTubePlayerBrowser.configuration()
        for configuration in [first, second] {
            #expect(!configuration.websiteDataStore.isPersistent)
            #expect(configuration.websiteDataStore !== WKWebsiteDataStore.default())
            #expect(configuration.defaultWebpagePreferences.allowsContentJavaScript)
            #expect(!configuration.preferences.javaScriptCanOpenWindowsAutomatically)
            #expect(configuration.preferences.isElementFullscreenEnabled)
            #expect(configuration.mediaTypesRequiringUserActionForPlayback == .all)
            #expect(configuration.userContentController.userScripts.isEmpty)
        }
        #expect(first.websiteDataStore !== second.websiteDataStore)
        #expect(first.userContentController !== second.userContentController)
        #expect(!(YouTubePlayerBrowser.Coordinator.self is any WKScriptMessageHandler.Type))
    }

    /// The load request carries the built address and nothing else: no
    /// Referer (an app page has no origin for upstream's
    /// strict-origin-when-cross-origin to send) and no other header.
    @Test func theLoadRequestIsTheBuiltAddressWithNoReferrer() throws {
        let address = try #require(YouTubeEmbed(video: "dQw4w9WgXcQ")?.address(on: .noCookie))
        let request = YouTubePlayerBrowser.request(for: address)
        #expect(request.url == address)
        #expect(request.httpMethod == "GET")
        #expect(request.value(forHTTPHeaderField: "Referer") == nil)
        #expect(request.allHTTPHeaderFields?.isEmpty != false)
        #expect(request.httpBody == nil)
    }

    @Test func videoFillsTheWidthAtSixteenByNineOnBlackWithTheLargeRadius() async throws {
        for mode in [IntelligentUIMode.light, .dark] {
            let picture = try await youTubePicture("""
            root = Col([YouTube("dQw4w9WgXcQ"), Text("After")], 0, "start")
            """, width: 320, height: 240, mode: mode)
            let frame = try picture.rect("/children/0")
            #expect(frame == CGRect(x: 0, y: 0, width: 320, height: 180))
            #expect(try picture.rect("/children/1").minY == 180)
            let middle = try picture.pixel(Int(frame.midX), Int(frame.midY))
            #expect(middle.redComponent <= 1.0 / 255 && middle.greenComponent <= 1.0 / 255 && middle.blueComponent <= 1.0 / 255)
            #expect(middle.alphaComponent >= 254.0 / 255)
            // The large radius (12) leaves the corner pixel clear and paints
            // the edge 12 points in.
            #expect(try picture.pixel(Int(frame.minX), Int(frame.minY)).alphaComponent <= 1.0 / 255)
            #expect(try picture.pixel(Int(frame.maxX) - 1, Int(frame.maxY) - 1).alphaComponent <= 1.0 / 255)
            #expect(try picture.pixel(Int(frame.minX) + 12, Int(frame.minY)).alphaComponent >= 254.0 / 255)
            #expect(try picture.pixel(Int(frame.minX), Int(frame.minY) + 12).alphaComponent >= 254.0 / 255)
        }
    }

    @Test func videoTakesItsRowCellsWidth() async throws {
        let picture = try await youTubePicture("""
        root = Row([YouTube("https://youtu.be/dQw4w9WgXcQ"), YouTube("AAAAAAAAAAA")], 0)
        """, width: 320, height: 240)
        let first = try picture.rect("/children/0")
        let second = try picture.rect("/children/1")
        #expect(first.width + second.width == 320)
        #expect(abs(first.height - first.width * 9 / 16) <= 0.5)
        #expect(abs(second.height - second.width * 9 / 16) <= 0.5)
    }

    @Test(arguments: ["\"\"", "\"not a video\"", "\"https://vimeo.com/123456789\"", "\"dQw4w9WgXcQQ\""])
    func noMatchDrawsNothingAndTakesNoGap(_ video: String) async throws {
        let picture = try await youTubePicture("""
        root = Col([Text("Before"), YouTube(\(video), "Title"), Text("After")], 4)
        """, width: 320, height: 240)
        let reference = try await youTubePicture("""
        root = Col([Text("Before"), Text("After")], 4)
        """, width: 320, height: 240)
        #expect(try picture.rect("/children/2") == reference.rect("/children/1"))
        #expect(try picture.renderedPixels() == reference.renderedPixels())
        #expect((picture.frame(at: "/children/1")?.height ?? 0) == 0)
    }

    /// The pictures render a valid id without a window, so no player loads;
    /// they still point the player at an unreachable loopback port.
    private func youTubePicture(_ source: String, width: CGFloat, height: CGFloat,
                                mode: IntelligentUIMode = .light) async throws -> LayoutPicture {
        try await LayoutPicture(source, width: width, height: height, mode: mode) { element, _ in
            guard element.typeName == "YouTube" else { return nil }
            return AnyView(YouTubeView(element: element)
                .environment(\.youTubeEmbedOrigin, YouTubeEmbedOrigin(scheme: "http", host: "127.0.0.1", port: 9)))
        }
    }
}
