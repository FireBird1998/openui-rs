// Upstream's components/YouTube: a video by id or URL, played from
// youtube-nocookie.com. The player is its own locked-down WebKit view, not
// HtmlView: its top frame is the embed page itself, and it admits nothing
// else. HtmlView's policy is unchanged.
import AppKit
import OpenUINative
import SwiftUI
import WebKit

/// The video id upstream takes from `video` with
/// `/(?:youtu\.be\/|[?&]v=|\/embed\/|\/shorts\/)([\w-]{11})|^([\w-]{11})$/`
/// after JavaScript's `trim`: eleven of `[A-Za-z0-9_-]` (JavaScript's `\w` is
/// ASCII) after the leftmost prefix, on any host, or the whole input.
struct YouTubeEmbed: Hashable, Sendable {
    static let idLength = 11
    private static let prefixes = ["youtu.be/", "?v=", "&v=", "/embed/", "/shorts/"].map { Array($0.unicodeScalars) }

    let id: String

    init?(video: String) {
        let scalars = Array(JSWhitespace.trim(video).unicodeScalars)
        if scalars.count == Self.idLength, scalars.allSatisfy(Self.isIDScalar) {
            id = Self.string(scalars[...])
            return
        }
        // One pass over the input, trying each prefix at each position.
        var rest = scalars[...]
        while !rest.isEmpty {
            for prefix in Self.prefixes where rest.starts(with: prefix) {
                let candidate = rest.dropFirst(prefix.count).prefix(Self.idLength)
                if candidate.count == Self.idLength, candidate.allSatisfy(Self.isIDScalar) {
                    id = Self.string(candidate)
                    return
                }
            }
            rest = rest.dropFirst()
        }
        return nil
    }

    /// `https://www.youtube-nocookie.com/embed/<id>`, or the same path on
    /// a test's loopback origin. Nothing of the model's input but the id.
    func address(on origin: YouTubeEmbedOrigin) -> URL? {
        var parts = URLComponents()
        parts.scheme = origin.scheme
        parts.host = origin.host
        parts.port = origin.port
        parts.path = "/embed/" + id
        return parts.url
    }

    private static func isIDScalar(_ scalar: Unicode.Scalar) -> Bool {
        switch scalar {
        case "A"..."Z", "a"..."z", "0"..."9", "_", "-": true
        default: false
        }
    }

    private static func string(_ scalars: ArraySlice<Unicode.Scalar>) -> String {
        var text = String.UnicodeScalarView()
        text.append(contentsOf: scalars)
        return String(text)
    }
}

/// Where the player loads the embed page from. Only tests change it, to a
/// loopback fixture; no automated test loads the real YouTube.
struct YouTubeEmbedOrigin: Hashable, Sendable {
    let scheme: String
    let host: String
    let port: Int?

    static let noCookie = YouTubeEmbedOrigin(scheme: "https", host: "www.youtube-nocookie.com", port: nil)
}

/// Opens an address in the person's default browser. Tests record instead.
struct YouTubeBrowserHandoff: Sendable {
    let open: @MainActor @Sendable (URL) -> Void
}

extension EnvironmentValues {
    @Entry var youTubeEmbedOrigin = YouTubeEmbedOrigin.noCookie
    @Entry var youTubeBrowserHandoff = YouTubeBrowserHandoff { _ = NSWorkspace.shared.open($0) }
    /// Test-only: one top-frame address the request policy admits once, so a
    /// test can show the response policy refusing it. Nothing else sets it.
    @Entry var youTubeAdmitOnceForTesting: URL? = nil
}

/// What the player does with each navigation. Upstream's iframe has
/// `sandbox="allow-scripts allow-same-origin allow-presentation allow-popups"`:
/// no top navigation, and a popup opens in a new tab. Here the top frame is
/// the embed page, admitted at its exact address only; every other
/// navigation, redirect and frame is refused. A new window the person opens
/// with a real click ("Watch on YouTube", the title, the logo) goes to the
/// default browser, as upstream's popup would open a tab, but only for https
/// on YouTube's own hosts (the maintainer's ruling, stricter than upstream).
enum YouTubePlayerPolicy {
    enum Target: Hashable, CustomStringConvertible {
        case topFrame
        case childFrame
        /// A link with a new-window target, or `window.open`.
        /// `userActivated` means there was a real mouse-down in the player
        /// within the last `clickWindow` (one second) that no earlier
        /// hand-off has used up. A script's `a.click()` with no such
        /// mouse-down is refused; one within the second still counts, once.
        case newWindow(userActivated: Bool)

        var description: String {
            switch self {
            case .topFrame: "the top frame"
            case .childFrame: "a child frame"
            case let .newWindow(userActivated): "a new window (user activated: \(userActivated))"
            }
        }
    }

    enum Decision: Hashable {
        case allow
        case refuse
        case openInBrowser(URL)
    }

    static func decide(_ url: URL?, in target: Target, admitting address: URL) -> Decision {
        guard let url else { return .refuse }
        switch target {
        case .topFrame:
            return url.absoluteString == address.absoluteString ? .allow : .refuse
        case .childFrame, .newWindow(userActivated: false):
            return .refuse
        case .newWindow(userActivated: true):
            guard url.scheme?.lowercased() == "https", url.port == nil || url.port == 443,
                  isYouTubeHost(url.host(percentEncoded: true)) else { return .refuse }
            return .openInBrowser(url)
        }
    }

    /// `youtube.com`, any subdomain of it, or `youtu.be`, compared label by
    /// label on the host URL parsing gives: no empty label (so no trailing
    /// dot), only ASCII letters, digits and hyphens (so no Unicode or
    /// punycode look-alike reaches the comparison as YouTube's own name).
    static func isYouTubeHost(_ host: String?) -> Bool {
        guard let host, !host.isEmpty, host.utf8.count <= 253 else { return false }
        let labels = host.lowercased().split(separator: ".", omittingEmptySubsequences: false)
        guard labels.allSatisfy({ label in
            !label.isEmpty && label.utf8.allSatisfy { byte in
                (UInt8(ascii: "a")...UInt8(ascii: "z")).contains(byte) || (UInt8(ascii: "0")...UInt8(ascii: "9")).contains(byte)
                    || byte == UInt8(ascii: "-")
            }
        }) else { return false }
        if labels == ["youtu", "be"] { return true }
        return labels.count >= 2 && labels.suffix(2).elementsEqual(["youtube", "com"])
    }

    /// How long after a real mouse-down in the player a new window may be
    /// handed off.
    static let clickWindow: TimeInterval = 1

    /// Whether a mouse-down at `click` (an event timestamp, system uptime)
    /// is recent at `now`.
    static func isRecentClick(at click: TimeInterval?, now: TimeInterval) -> Bool {
        guard let click else { return false }
        return now >= click && now - click <= clickWindow
    }

    /// A response is shown only for the embed address in the top frame, and
    /// only as a page: a redirect the request policy did not see never draws,
    /// and nothing is ever downloaded.
    static func admitsResponse(from url: URL?, topFrame: Bool, canShow: Bool = true, attachment: Bool = false,
                               admitting address: URL) -> Bool {
        topFrame && canShow && !attachment && url?.absoluteString == address.absoluteString
    }

    /// Server trust takes WebKit's default checks; every other challenge
    /// (Basic, Digest, NTLM, Negotiate, client certificate) is cancelled, so
    /// no sheet asks the person for credentials.
    static func disposition(forChallenge method: String) -> URLSession.AuthChallengeDisposition {
        method == NSURLAuthenticationMethodServerTrust ? .performDefaultHandling : .cancelAuthenticationChallenge
    }
}

struct YouTubeView: View {
    let element: Element
    @Environment(\.intelligentTheme) private var theme
    @Environment(\.liveProgram) private var live
    @Environment(\.youTubeEmbedOrigin) private var origin
    @Environment(\.youTubeBrowserHandoff) private var handoff
    @Environment(\.youTubeAdmitOnceForTesting) private var admitOnce
    /// Upstream's iframe is `loading="lazy"`: the player loads once its box
    /// first comes into view, and stays loaded.
    @State private var reachedViewport = false

    static func title(from value: PropValue?) -> String {
        let title = jsString(value)
        return title.isEmpty ? "YouTube video" : title
    }

    var body: some View {
        if let embed = YouTubeEmbed(video: jsString(element.prop("video"))) {
            let bounds = YouTubeBounds(radius: theme.radiusLg)
            // As Image does, wait for the statement to finish, so a half-streamed
            // id never loads.
            let settled = !element.partial && live?.hasUnfinishedStatements != true
            bounds.fill(Color.black)
                .overlay {
                    if settled, reachedViewport, let address = embed.address(on: origin) {
                        YouTubePlayerBrowser(address: address, title: Self.title(from: element.prop("title")),
                                             handoff: handoff, admitOnceForTesting: admitOnce)
                            .id(address)
                    }
                }
                .background {
                    if !reachedViewport {
                        ViewportReader { reading in
                            if let reading, !reading.range.isEmpty { reachedViewport = true }
                        }
                    }
                }
                .clipContainer(to: bounds)
        }
    }
}

/// Full width at 16:9, as upstream's `width: 100%; aspect-ratio: 16 / 9`.
private struct YouTubeBounds: Shape {
    let radius: CGFloat

    func sizeThatFits(_ proposal: ProposedViewSize) -> CGSize {
        let width = layoutPoints(proposal.width ?? 240)
        return CGSize(width: width, height: layoutPoints(width * 9 / 16))
    }

    func path(in rect: CGRect) -> Path {
        Path(roundedRect: rect, cornerRadius: min(radius, min(rect.width, rect.height) / 2), style: .circular)
    }
}

/// The player's WebKit view. Its only load is the embed address it is
/// given, which YouTubeView builds from the parsed id.
///
/// Window lifecycle: hiding or minimising the window leaves the page (and a
/// playing video) as it is, as a browser does for a hidden tab. Closing the
/// window, or taking the player out of it, closes the page and stops the
/// video; showing the window again loads the embed afresh, as reopening a
/// page does.
struct YouTubePlayerBrowser: NSViewRepresentable {
    let address: URL
    let title: String
    let handoff: YouTubeBrowserHandoff
    var admitOnceForTesting: URL? = nil

    static func configuration() -> WKWebViewConfiguration {
        let configuration = WKWebViewConfiguration()
        // A new store per player: no cookie or storage is shared with another
        // player, with HtmlView, or with the person's browser, and nothing is
        // kept after the player closes.
        configuration.websiteDataStore = .nonPersistent()
        configuration.defaultWebpagePreferences.allowsContentJavaScript = true
        configuration.preferences.javaScriptCanOpenWindowsAutomatically = false
        // Upstream's `allow` grants fullscreen and picture in picture.
        configuration.preferences.isElementFullscreenEnabled = true
        // No autoplay permission upstream: a video starts only on a click.
        configuration.mediaTypesRequiringUserActionForPlayback = .all
        return configuration
    }

    /// No Referer: upstream's iframe sends its page's origin under
    /// strict-origin-when-cross-origin, and the app's view has no origin.
    static func request(for address: URL) -> URLRequest {
        URLRequest(url: address)
    }

    func makeCoordinator() -> Coordinator {
        Coordinator(address: address, title: title, handoff: handoff, admitOnceForTesting: admitOnceForTesting)
    }

    func makeNSView(context: Context) -> Surface {
        let surface = Surface()
        surface.coordinator = context.coordinator
        return surface
    }

    func updateNSView(_ surface: Surface, context: Context) {
        context.coordinator.title = title
        context.coordinator.handoff = handoff
    }

    static func dismantleNSView(_ surface: Surface, coordinator: Coordinator) {
        surface.stop()
        coordinator.close()
    }

    /// Holds the web view and follows its window: loads when the window is
    /// shown, closes the page when the window closes.
    final class Surface: NSView {
        weak var coordinator: Coordinator?
        private var visibility: NSKeyValueObservation?

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            NotificationCenter.default.removeObserver(self)
            visibility = nil
            guard let window else {
                coordinator?.close()
                return
            }
            NotificationCenter.default.addObserver(self, selector: #selector(windowWillClose),
                                                   name: NSWindow.willCloseNotification, object: window)
            visibility = window.observe(\.isVisible, options: [.new]) { [weak self] _, change in
                guard change.newValue == true else { return }
                Task { @MainActor in self?.openIfShown() }
            }
            openIfShown()
        }

        @objc private func windowWillClose(_ notification: Notification) {
            coordinator?.close()
        }

        private func openIfShown() {
            guard let window, window.isVisible else { return }
            coordinator?.open(in: self)
        }

        func stop() {
            NotificationCenter.default.removeObserver(self)
            visibility = nil
            coordinator = nil
        }
    }

    /// Records the player's last real mouse-down, and empties WebKit's
    /// context menu ("Open Link in New Window", "Download Linked File", ...).
    final class PlayerWebView: WKWebView {
        private(set) var lastMouseDown: TimeInterval?

        /// One real click opens at most one browser tab, as a browser uses up
        /// transient activation.
        func useUpClick() { lastMouseDown = nil }

        override func mouseDown(with event: NSEvent) {
            lastMouseDown = event.timestamp
            super.mouseDown(with: event)
        }

        override func willOpenMenu(_ menu: NSMenu, with event: NSEvent) {
            Self.scrub(menu)
            super.willOpenMenu(menu, with: event)
        }

        static func scrub(_ menu: NSMenu) { menu.removeAllItems() }
    }

    @MainActor final class Coordinator: NSObject, WKNavigationDelegate, WKUIDelegate {
        struct Record: Hashable {
            let url: URL?
            let target: YouTubePlayerPolicy.Target
            let decision: YouTubePlayerPolicy.Decision
        }

        /// The most recent decisions kept for inspection.
        static let recordLimit = 64
        /// How many times a page whose WebContent process ended is reopened.
        static let restartLimit = 1

        let address: URL
        var title: String {
            didSet { webView?.setAccessibilityLabel(title) }
        }
        var handoff: YouTubeBrowserHandoff
        private var admitOnceForTesting: URL?
        private(set) weak var webView: PlayerWebView?
        private weak var surface: NSView?
        private(set) var loads = 0
        private(set) var restarts = 0
        private(set) var closes = 0
        private(set) var records: [Record] = []
        private(set) var refusedResponses: [URL?] = []
        /// The JavaScript panels and file pickers answered without a sheet.
        private(set) var refusedPanels: [String] = []
        private(set) var cancelledChallenges: [String] = []

        init(address: URL, title: String, handoff: YouTubeBrowserHandoff, admitOnceForTesting: URL? = nil) {
            self.address = address
            self.title = title
            self.handoff = handoff
            self.admitOnceForTesting = admitOnceForTesting
        }

        /// Opens the page in `surface` unless it is open already.
        func open(in surface: NSView) {
            guard webView == nil else { return }
            self.surface = surface
            let web = PlayerWebView(frame: surface.bounds, configuration: YouTubePlayerBrowser.configuration())
            web.autoresizingMask = [.width, .height]
            web.navigationDelegate = self
            web.uiDelegate = self
            web.allowsLinkPreview = false
            web.allowsBackForwardNavigationGestures = false
            web.setAccessibilityLabel(title)
            surface.addSubview(web)
            webView = web
            loads += 1
            web.load(YouTubePlayerBrowser.request(for: address))
        }

        /// Closes the page: stops the video, ends picture in picture and
        /// fullscreen, and releases the web view.
        func close() {
            guard let web = webView else { return }
            closes += 1
            web.navigationDelegate = nil
            web.uiDelegate = nil
            web.pauseAllMediaPlayback(completionHandler: nil)
            web.closeAllMediaPresentations(completionHandler: nil)
            web.stopLoading()
            web.removeFromSuperview()
            webView = nil
        }

        private var recentClick: Bool {
            YouTubePlayerPolicy.isRecentClick(at: webView?.lastMouseDown, now: ProcessInfo.processInfo.systemUptime)
        }

        private func record(_ url: URL?, _ target: YouTubePlayerPolicy.Target, _ decision: YouTubePlayerPolicy.Decision) {
            if records.count >= Self.recordLimit { records.removeFirst() }
            records.append(Record(url: url, target: target, decision: decision))
        }

        private func decide(_ url: URL?, in target: YouTubePlayerPolicy.Target) -> YouTubePlayerPolicy.Decision {
            if target == .topFrame, let once = admitOnceForTesting, url?.absoluteString == once.absoluteString {
                admitOnceForTesting = nil
                record(url, target, .allow)
                return .allow
            }
            let decision = YouTubePlayerPolicy.decide(url, in: target, admitting: address)
            record(url, target, decision)
            if case let .openInBrowser(destination) = decision {
                webView?.useUpClick()
                handoff.open(destination)
            }
            return decision
        }

        func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                     decisionHandler: @escaping @MainActor (WKNavigationActionPolicy) -> Void) {
            guard webView === self.webView else {
                decisionHandler(.cancel)
                return
            }
            let target: YouTubePlayerPolicy.Target = switch action.targetFrame?.isMainFrame {
            case true?: .topFrame
            case false?: .childFrame
            case nil: .newWindow(userActivated: action.navigationType == .linkActivated && recentClick)
            }
            decisionHandler(decide(action.request.url, in: target) == .allow ? .allow : .cancel)
        }

        func webView(_ webView: WKWebView, decidePolicyFor response: WKNavigationResponse,
                     decisionHandler: @escaping @MainActor (WKNavigationResponsePolicy) -> Void) {
            let url = response.response.url
            let disposition = (response.response as? HTTPURLResponse)?.value(forHTTPHeaderField: "Content-Disposition")
            let attachment = disposition?.trimmingCharacters(in: .whitespaces).lowercased().hasPrefix("attachment") == true
            guard webView === self.webView,
                  YouTubePlayerPolicy.admitsResponse(from: url, topFrame: response.isForMainFrame,
                                                     canShow: response.canShowMIMEType, attachment: attachment,
                                                     admitting: address) else {
                if refusedResponses.count >= Self.recordLimit { refusedResponses.removeFirst() }
                refusedResponses.append(url)
                decisionHandler(.cancel)
                return
            }
            decisionHandler(.allow)
        }

        func webView(_ webView: WKWebView, didReceive challenge: URLAuthenticationChallenge,
                     completionHandler: @escaping @MainActor (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
            let method = challenge.protectionSpace.authenticationMethod
            let disposition = YouTubePlayerPolicy.disposition(forChallenge: method)
            if disposition == .cancelAuthenticationChallenge {
                if cancelledChallenges.count >= Self.recordLimit { cancelledChallenges.removeFirst() }
                cancelledChallenges.append(method)
            }
            completionHandler(disposition, nil)
        }

        func webViewWebContentProcessDidTerminate(_ webView: WKWebView) {
            guard webView === self.webView, let surface else { return }
            close()
            guard restarts < Self.restartLimit, surface.window?.isVisible == true else { return }
            restarts += 1
            open(in: surface)
        }

        // Upstream's `allow` list grants no camera or microphone.
        func webView(_ webView: WKWebView, requestMediaCapturePermissionFor origin: WKSecurityOrigin,
                     initiatedByFrame frame: WKFrameInfo, type: WKMediaCaptureType,
                     decisionHandler: @escaping @MainActor (WKPermissionDecision) -> Void) {
            decisionHandler(.deny)
        }

        // Panels and pickers are answered at once, as if dismissed: no sheet.
        private func refusePanel(_ kind: String) {
            if refusedPanels.count >= Self.recordLimit { refusedPanels.removeFirst() }
            refusedPanels.append(kind)
        }

        func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String,
                     initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping @MainActor () -> Void) {
            refusePanel("alert")
            completionHandler()
        }

        func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String,
                     initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping @MainActor (Bool) -> Void) {
            refusePanel("confirm")
            completionHandler(false)
        }

        func webView(_ webView: WKWebView, runJavaScriptTextInputPanelWithPrompt prompt: String, defaultText: String?,
                     initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping @MainActor (String?) -> Void) {
            refusePanel("prompt")
            completionHandler(nil)
        }

        func webView(_ webView: WKWebView, runOpenPanelWith parameters: WKOpenPanelParameters,
                     initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping @MainActor ([URL]?) -> Void) {
            refusePanel("open")
            completionHandler(nil)
        }

        // `window.open`: handed off only after a real recent click. No window
        // is ever created here.
        func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration,
                     for action: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
            if webView === self.webView { _ = decide(action.request.url, in: .newWindow(userActivated: recentClick)) }
            return nil
        }
    }
}
