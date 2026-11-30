@testable import OpenUIIntelligentUI
import Foundation
import SwiftTestSupport
import Testing

@Suite(NativeTestWatchdog()) @MainActor struct PhotoLoaderTests {
    private func load(_ source: PhotoSource) async -> PhotoRaster? {
        guard let size = PhotoSize(points: CGSize(width: 128, height: 128), scale: 1) else { return nil }
        return await PhotoLoader.load(source, size: size)
    }

    @Test func photoLoaderDecodesLoopbackImage() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let source = try #require(PhotoSource(server.url("picture")))
        let image = try #require(await load(source))
        #expect(image.first.width == 64)
        #expect(image.first.height == 32)
        #expect(server.requests == ["/picture"])
    }

    @Test func photoSourcesRejectNonAbsoluteHTTPAddresses() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let authority = String(server.base.absoluteString.dropFirst("http://".count))
        for refused in ["", "/picture", "//\(authority)/picture", "ftp://\(authority)/picture",
                        server.fileURL.absoluteString, "data:image/png;base64,AAAA", "https://"] {
            #expect(PhotoSource(refused) == nil)
        }
        #expect(PhotoSource(" HTTPS://\(authority)/picture ")?.url.scheme == "https")
        #expect(server.requests.isEmpty)
    }

    /// #288: a browser's URL parser removes `.` and `..` path segments,
    /// including their `%2e` spellings, before an `<img>` requests the URL.
    @Test func photoSourcesRemoveDotSegmentsAsABrowserDoes() throws {
        let cases = [
            ("http://example.org/a/../b", "http://example.org/b"),
            ("http://example.org/a/./b/.", "http://example.org/a/b/"),
            ("http://example.org/a/b/..", "http://example.org/a/"),
            ("http://example.org/../../a", "http://example.org/a"),
            ("http://example.org/..", "http://example.org/"),
            ("http://example.org/a/%2e%2E/b/%2E/c", "http://example.org/b/c"),
            ("http://example.org/a/.%2e/b/%2e./c", "http://example.org/c"),
            (#"http://example.org\a\..\b"#, "http://example.org/b"),
            ("http://example.org/a/../b?x=/../y#/../z", "http://example.org/b?x=/../y#/../z"),
            ("http://example.org/a/..b/.c/...", "http://example.org/a/..b/.c/..."),
            ("http://example.org/a//../b", "http://example.org/a/b"),
            ("http://example.org/a/%252e%252e/b", "http://example.org/a/%252e%252e/b"),
            // #288 review: a combining mark after a slash formed one Character
            // with it, so the slash was dropped or a dot segment was missed.
            ("http://example.org/\u{301}file.txt", "http://example.org/%CC%81file.txt"),
            ("http://example.org/%CC%81file.txt", "http://example.org/%CC%81file.txt"),
            ("http://example.org/a/../\u{301}b", "http://example.org/%CC%81b"),
            ("http://example.org/a/\u{301}/../b", "http://example.org/a/b"),
            ("http://example.org/a/..\u{301}/b", "http://example.org/a/..%CC%81/b"),
            ("http://example.org/a/.\u{301}", "http://example.org/a/.%CC%81"),
            ("http://example.org/\u{301}", "http://example.org/%CC%81"),
        ]
        for (source, expected) in cases {
            #expect(PhotoSource(source)?.url.absoluteString == expected, "\(source)")
        }
    }

    // Pins a recorded difference from a browser (proposed CONFORMANCE row, #288):
    // a browser keeps `%` not followed by two hex digits, and a bare `|`, as
    // written, but Foundation re-escapes them, before and after #288.
    @Test func aPercentWithoutTwoHexDigitsAndABarAreReEscaped() {
        #expect(PhotoSource("http://example.org/a%zz")?.url.absoluteString == "http://example.org/a%25zz")
        #expect(PhotoSource("http://example.org/a|b")?.url.absoluteString == "http://example.org/a%7Cb")
    }

    // A browser's URL parser splits `/a/\u{301}/../picture` into the segments
    // `a`, `%CC%81`, `..` and `picture`, so it requests `/a/picture`. A split
    // by Character joins the slash and the mark and requests `/picture`.
    @Test func photoLoaderRequestsTheDotSegmentFreePath() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let source = try #require(PhotoSource(server.base.absoluteString + "/a/\u{301}/../picture"))
        #expect(await load(source) != nil)
        #expect(server.requests == ["/a/picture"])
    }

    @Test func photoLoaderFollowsHTTPRedirectsWithoutCookiesOrReferrers() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let redirect = try #require(PhotoSource(server.url("redirect")))
        #expect(await load(redirect) != nil)
        #expect(server.requests == ["/redirect", "/picture"])
    }

    @Test func photoLoaderRefusesNonHTTPRedirectsAndBoundsRedirectLoops() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let file = try #require(PhotoSource(server.url("file-redirect")))
        let loop = try #require(PhotoSource(server.url("loop")))
        #expect(await load(file) == nil)
        #expect(await load(loop) == nil)
        #expect(server.requests == ["/file-redirect", "/loop"])
    }

    @Test func photoLoaderLimitsBodyAndDecodedSize() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let paths = ["broken", "large", "dimension", "pixels"]
        for path in paths {
            let source = try #require(PhotoSource(server.url(path)))
            #expect(await load(source) == nil, "Unexpectedly decoded \(path)")
        }
        #expect(server.requests == paths.map { "/" + $0 })
    }

    @Test func imageBodyDecodesAt404AndAfterTwentyRedirects() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let missing = try #require(PhotoSource(server.url("missing")))
        let many = try #require(PhotoSource(server.url("hops/20")))
        let tooMany = try #require(PhotoSource(server.url("hops/21")))
        #expect(await load(missing) != nil)
        #expect(await load(many) != nil)
        #expect(await load(tooMany) == nil)
        let throughTwenty = (0...20).reversed().map { "/hops/\($0)" }
        let throughTwentyOne = (1...21).reversed().map { "/hops/\($0)" }
        #expect(server.requests == ["/missing"] + throughTwenty + throughTwentyOne)
        #expect(server.metric("hops-0-User-Agent") == "Image")
        #expect(server.metric("hops-0-Accept-Language") == "*")
    }

    @Test func imageRequestsRefuseCredentialsAndOmitIdentifyingHeaders() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let host = server.base.absoluteString.dropFirst("http://".count)
        if let credentials = PhotoSource("http://photo-user:secret@\(host)/credential-target") {
            _ = await load(credentials)
            Issue.record("A URL with credentials was admitted")
        }
        let redirect = try #require(PhotoSource(server.url("credential-redirect")))
        let challenged = try #require(PhotoSource(server.url("auth")))
        let digest = try #require(PhotoSource(server.url("digest")))
        let ntlm = try #require(PhotoSource(server.url("ntlm")))
        let challengedWithImage = try #require(PhotoSource(server.url("auth-with-image")))
        let headers = try #require(PhotoSource(server.url("headers")))
        #expect(await load(redirect) == nil)
        #expect(await load(challenged) == nil)
        #expect(await load(digest) == nil)
        #expect(await load(ntlm) == nil)
        #expect(await load(challengedWithImage) != nil)
        #expect(await load(headers) != nil)
        // Pins main's behaviour (proposed CONFORMANCE row, #288): CFNetwork sends
        // each challenged request twice, the second time still without
        // credentials, where an <img> sends it once. The fixture logs any
        // Authorization header as its own line, so the exact ordered list also
        // proves neither request carried one.
        #expect(server.requests == ["/credential-redirect", "/auth", "/auth", "/digest", "/digest", "/ntlm", "/ntlm",
                                    "/auth-with-image", "/auth-with-image", "/headers"])
        #expect(server.metric("headers-User-Agent") == "Image")
        #expect(server.metric("headers-Accept-Language") == "*")
    }

    @Test(arguments: [
        NSURLAuthenticationMethodHTTPBasic, NSURLAuthenticationMethodHTTPDigest,
        NSURLAuthenticationMethodNTLM, NSURLAuthenticationMethodNegotiate,
        NSURLAuthenticationMethodClientCertificate, NSURLAuthenticationMethodServerTrust,
    ])
    func authenticationDelegatesAnswerWithTheExpectedDisposition(_ method: String) async {
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let space = URLProtectionSpace(host: "127.0.0.1", port: 443, protocol: "https",
                                       realm: "photo", authenticationMethod: method)
        let credential = method == NSURLAuthenticationMethodHTTPBasic
            ? URLCredential(user: "fixture", password: "proposed", persistence: .none) : nil
        let challenge = URLAuthenticationChallenge(protectionSpace: space, proposedCredential: credential,
                                                  previousFailureCount: 0, failureResponse: nil, error: nil,
                                                  sender: ChallengeSender())
        let url = URL(fileURLWithPath: "/")
        let redirects = PhotoRedirects(url)
        let expected: URLSession.AuthChallengeDisposition = method == NSURLAuthenticationMethodServerTrust
            ? .performDefaultHandling : .rejectProtectionSpace
        let sessionReply = await withCheckedContinuation { continuation in
            PhotoAuthentication().urlSession(session, didReceive: challenge) { disposition, credential in
                continuation.resume(returning: (disposition, credential == nil))
            }
        }
        let task = session.dataTask(with: url)
        let taskReply = await withCheckedContinuation { continuation in
            redirects.urlSession(session, task: task, didReceive: challenge) { disposition, credential in
                continuation.resume(returning: (disposition, credential == nil))
            }
        }
        #expect(sessionReply.0 == expected && sessionReply.1, "Session delegate: \(method)")
        #expect(taskReply.0 == expected && taskReply.1, "Task delegate: \(method)")
    }

    @Test func imageBodyReaderClosesTheConnectionBeforeReadingTheExcess() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let source = try #require(PhotoSource(server.url("streamed")))
        #expect(await load(source) == nil)
        try await waitForCollectionEvent("the fixture's streamed-body byte count") {
            server.metric("streamed") != nil
        }
        let sent = try #require(server.metric("streamed").flatMap(Int.init))
        let seconds = try #require(server.metric("streamed-seconds").flatMap(Double.init))
        print("photo-body-limit transport sent \(sent) bytes in \(seconds) s")
        // The fixture offers 64 MiB and counts on its own thread. The client
        // must have closed the connection, so the excess was never sent, and
        // the loader cannot have stopped before its 8 MiB limit. How far past
        // 8 MiB the fixture got is kernel socket buffering on both sides, not
        // a property of the loader, so it is not bounded. The transfer itself,
        // first byte to the client's close, took about 1.07 s in serial runs;
        // a reader that held the connection open would end only at the 15 s
        // resource timeout.
        #expect(server.metric("streamed-closed") == "1", "The connection stayed open for the whole body")
        #expect((8 * 1024 * 1024 + 1..<64 * 1024 * 1024).contains(sent), "Server sent \(sent) bytes")
        #expect(seconds < 5, "The transfer took \(seconds) s before the client closed the connection")
    }

    @Test func photoLoaderTimesOutWhenAResponseStalls() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let source = try #require(PhotoSource(server.url("stalled")))
        // The fixture eventually sends a valid PNG. A request that waits for
        // it would decode, regardless of when Swift Testing resumes the test.
        #expect(await load(source) == nil)
        #expect(server.requests.first == "/stalled")
    }
}


private final class ChallengeSender: NSObject, URLAuthenticationChallengeSender {
    func use(_ credential: URLCredential, for challenge: URLAuthenticationChallenge) {}
    func continueWithoutCredential(for challenge: URLAuthenticationChallenge) {}
    func cancel(_ challenge: URLAuthenticationChallenge) {}
}
