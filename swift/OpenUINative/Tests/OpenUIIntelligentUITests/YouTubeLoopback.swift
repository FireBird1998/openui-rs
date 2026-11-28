import Darwin
import Foundation
@testable import OpenUIIntelligentUI
import SwiftTestSupport
import Testing

/// A loopback stand-in for youtube-nocookie.com. `/embed/<id>` serves the
/// test's page (`page.html`) and sets a cookie; or redirects to the path or
/// address in `redirect`; or, by `embed-mode`, answers as a download
/// (`application/octet-stream`, `Content-Disposition: attachment`) or as 401
/// with `WWW-Authenticate: Basic`. `/sw.js` serves a service worker that
/// answers every fetch from its cache. Every other path answers plain text.
/// Each request is logged with its Referer, Cookie and Authorization headers. It listens on
/// 127.0.0.1 only and never reaches the internet.
@MainActor final class YouTubeLoopback {
    struct Request: Decodable, Equatable {
        let path: String
        let referer: String?
        let cookie: String?
        let authorization: String?
    }

    let origin: YouTubeEmbedOrigin
    let base: URL
    let directory: URL
    private let server: Process

    var requests: [Request] {
        let log = (try? String(contentsOf: directory.appending(path: "requests"), encoding: .utf8)) ?? ""
        return log.split(separator: "\n").compactMap { try? JSONDecoder().decode(Request.self, from: Data($0.utf8)) }
    }

    var paths: [String] { requests.map(\.path) }

    static func start(page: String) async throws -> YouTubeLoopback {
        NativeTestWatchdog.beginWaiting("the YouTube loopback server to start and publish its port")
        defer { NativeTestWatchdog.finishedWaiting() }
        let directory = FileManager.default.temporaryDirectory.appending(path: "YouTube-\(UUID())", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
        try page.write(to: directory.appending(path: "page.html"), atomically: true, encoding: .utf8)
        let server = Process()
        server.executableURL = URL(fileURLWithPath: "/usr/bin/python3")
        server.arguments = ["-c", script, directory.path]
        server.currentDirectoryURL = directory
        let readiness = Pipe()
        server.standardOutput = readiness
        do {
            try server.run()
            try await HtmlViewLoopback.awaitReadiness(of: server, on: readiness, within: HtmlViewLoopback.readinessBound)
            let text = try String(contentsOf: directory.appending(path: "ready"), encoding: .utf8)
            let port = try #require(Int(text))
            return try YouTubeLoopback(port: port, directory: directory, server: server)
        } catch {
            stop(server, directory: directory)
            throw error
        }
    }

    private init(port: Int, directory: URL, server: Process) throws {
        origin = YouTubeEmbedOrigin(scheme: "http", host: "127.0.0.1", port: port)
        base = try #require(URL(string: "http://127.0.0.1:\(port)"))
        self.directory = directory
        self.server = server
    }

    /// From now on `/embed/<id>` answers 302 to `path`.
    func redirectEmbed(to path: String) throws {
        try path.write(to: directory.appending(path: "redirect"), atomically: true, encoding: .utf8)
    }

    enum EmbedMode: String {
        case download, auth
    }

    /// From now on `/embed/<id>` answers in `mode`.
    func answerEmbed(as mode: EmbedMode) throws {
        try mode.rawValue.write(to: directory.appending(path: "embed-mode"), atomically: true, encoding: .utf8)
    }

    func stop() { Self.stop(server, directory: directory) }

    private static func stop(_ server: Process, directory: URL) {
        NativeTestWatchdog.beginWaiting("the YouTube loopback server to exit")
        defer { NativeTestWatchdog.finishedWaiting() }
        if server.isRunning {
            server.terminate()
            let deadline = ContinuousClock.now + .seconds(2)
            while server.isRunning && ContinuousClock.now < deadline { Thread.sleep(forTimeInterval: 0.02) }
            if server.isRunning {
                kill(server.processIdentifier, SIGKILL)
                Issue.record("YouTube fixture PID \(server.processIdentifier) exceeded its shutdown deadline.")
            }
        }
        try? FileManager.default.removeItem(at: directory)
    }

    // The fixture exits when its parent does: it polls its parent's PID.
    private static let script = #"""
    import http.server
    import json
    import os
    import pathlib
    import sys
    import threading
    import time

    directory = pathlib.Path(sys.argv[1])
    parent = os.getppid()
    log_lock = threading.Lock()

    def watch_parent():
        while os.getppid() == parent:
            time.sleep(0.5)
        os._exit(0)

    threading.Thread(target=watch_parent, daemon=True).start()

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            with log_lock, (directory / "requests").open("a") as log:
                log.write(json.dumps({"path": self.path, "referer": self.headers.get("Referer"),
                                      "cookie": self.headers.get("Cookie"),
                                      "authorization": self.headers.get("Authorization")}) + "\n")
            redirect = directory / "redirect"
            mode_file = directory / "embed-mode"
            mode = mode_file.read_text() if mode_file.exists() else ""
            if self.path.startswith("/embed/") and mode == "download":
                body = b"\x00not a page\x00"
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Disposition", 'attachment; filename="video.bin"')
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if self.path.startswith("/embed/") and mode == "auth":
                body = b"authentication required"
                self.send_response(401)
                self.send_header("WWW-Authenticate", 'Basic realm="player"')
                self.send_header("Content-Type", "text/plain")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if self.path == "/sw.js":
                body = (b"self.addEventListener('install', e => self.skipWaiting());"
                        b"self.addEventListener('activate', e => e.waitUntil(clients.claim()));"
                        b"self.addEventListener('fetch', e => e.respondWith(new Response("
                        b"'<body>served by the service worker</body>', {headers: {'Content-Type': 'text/html'}})));")
                self.send_response(200)
                self.send_header("Content-Type", "text/javascript")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if self.path.startswith("/embed/") and redirect.exists():
                self.send_response(302)
                self.send_header("Location", redirect.read_text())
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            if self.path.startswith("/embed/"):
                body = (directory / "page.html").read_bytes()
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Set-Cookie", "player=" + self.path[len("/embed/"):] + "; Path=/")
                self.send_header("Cache-Control", "no-store")
            else:
                body = b"loopback target reached"
                self.send_response(200)
                self.send_header("Content-Type", "text/plain")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        do_POST = do_GET

        def log_message(self, format, *args):
            pass

    httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    (directory / "starting").write_text(str(httpd.server_port))
    (directory / "starting").rename(directory / "ready")
    print("R", end="", flush=True)
    sys.stdout = open("/dev/null", "w")
    httpd.serve_forever()
    """#
}
