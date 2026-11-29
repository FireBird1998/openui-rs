import CoreGraphics
import Foundation
import ImageIO
import Network
import Synchronization
import UniformTypeIdentifiers

/// The gallery's own web server, on 127.0.0.1 and a port the system picks.
/// It serves the pictures and the page the examples show, so nothing they
/// load leaves this Mac:
///
/// - `/picture.png`, a landscape drawn when the server starts;
/// - `/slow.png`, the same after two seconds, to show a photo loading;
/// - `/drawing.svg`, a vector picture;
/// - `/page.html`, a page for links to open;
/// - anything else is 404, which an Image shows as its empty state.
public final class GalleryLoopback: Sendable {
    /// `http://127.0.0.1:<port>`.
    public let base: URL
    private let listener: NWListener

    private init(base: URL, listener: NWListener) {
        self.base = base
        self.listener = listener
    }

    deinit { listener.cancel() }

    /// Stops accepting connections.
    public func stop() { listener.cancel() }

    /// Starts the server and returns once it listens.
    public static func start() async throws -> GalleryLoopback {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        parameters.acceptLocalOnly = true
        let listener = try NWListener(using: parameters)
        let pages = Pages()
        let queue = DispatchQueue(label: "dev.openui-rs.gallery.loopback")
        listener.newConnectionHandler = { connection in
            Exchange(connection: connection, pages: pages, queue: queue).start()
        }
        let waiting = Mutex<CheckedContinuation<UInt16, any Error>?>(nil)
        let port = try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<UInt16, any Error>) in
            waiting.withLock { $0 = continuation }
            listener.stateUpdateHandler = { state in
                let result: Result<UInt16, any Error>?
                switch state {
                case .ready:
                    if let port = listener.port?.rawValue { result = .success(port) }
                    else { result = .failure(GalleryLoopbackError.noPort) }
                case let .failed(error): result = .failure(error)
                case .cancelled: result = .failure(GalleryLoopbackError.cancelled)
                default: result = nil
                }
                if let result, let continuation = waiting.withLock({ $0.take() }) {
                    continuation.resume(with: result)
                }
            }
            listener.start(queue: queue)
        }
        guard let base = URL(string: "http://127.0.0.1:\(port)") else {
            listener.cancel()
            throw GalleryLoopbackError.noPort
        }
        return GalleryLoopback(base: base, listener: listener)
    }
}

public enum GalleryLoopbackError: Error {
    case noPort
    case cancelled
}

/// What the server answers, made once.
private struct Pages: Sendable {
    struct Page: Sendable {
        let type: String
        let body: Data
        let delay: Duration
    }

    let pages: [String: Page]

    init() {
        let picture = Pages.landscape() ?? Data()
        pages = [
            "/picture.png": Page(type: "image/png", body: picture, delay: .zero),
            "/slow.png": Page(type: "image/png", body: picture, delay: .seconds(2)),
            "/drawing.svg": Page(type: "image/svg+xml", body: Data(Pages.drawing.utf8), delay: .zero),
            "/page.html": Page(type: "text/html; charset=utf-8", body: Data(Pages.page.utf8), delay: .zero),
        ]
    }

    func page(for path: String) -> Page? { pages[path] }

    /// A 960 × 640 landscape: sky, sun, two hills and a lake.
    static func landscape() -> Data? {
        let width = 960, height = 640
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8, bytesPerRow: 0,
                                      space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        else { return nil }
        let sky = [CGColor(srgbRed: 0.36, green: 0.62, blue: 0.93, alpha: 1),
                   CGColor(srgbRed: 0.98, green: 0.80, blue: 0.62, alpha: 1)] as CFArray
        if let gradient = CGGradient(colorsSpace: space, colors: sky, locations: [0, 1]) {
            context.drawLinearGradient(gradient, start: CGPoint(x: 0, y: CGFloat(height)), end: CGPoint(x: 0, y: 200),
                                       options: [.drawsAfterEndLocation])
        }
        context.setFillColor(CGColor(srgbRed: 1, green: 0.86, blue: 0.35, alpha: 1))
        context.fillEllipse(in: CGRect(x: 640, y: 400, width: 120, height: 120))
        context.setFillColor(CGColor(srgbRed: 0.27, green: 0.55, blue: 0.33, alpha: 1))
        context.fillEllipse(in: CGRect(x: -200, y: -260, width: 900, height: 620))
        context.setFillColor(CGColor(srgbRed: 0.20, green: 0.45, blue: 0.28, alpha: 1))
        context.fillEllipse(in: CGRect(x: 380, y: -300, width: 900, height: 600))
        context.setFillColor(CGColor(srgbRed: 0.22, green: 0.50, blue: 0.78, alpha: 1))
        context.fillEllipse(in: CGRect(x: 260, y: -40, width: 440, height: 140))
        guard let image = context.makeImage() else { return nil }
        let data = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(data, UTType.png.identifier as CFString, 1, nil)
        else { return nil }
        CGImageDestinationAddImage(destination, image, nil)
        guard CGImageDestinationFinalize(destination) else { return nil }
        return data as Data
    }

    static let drawing = """
    <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 300 200" width="300" height="200">
      <rect width="300" height="200" fill="#1d3557"/>
      <circle cx="230" cy="50" r="22" fill="#f1faee"/>
      <path d="M0 200 L90 90 L150 160 L210 70 L300 200 Z" fill="#457b9d"/>
      <path d="M0 200 L60 140 L120 200 Z" fill="#a8dadc"/>
    </svg>
    """

    static let page = """
    <!doctype html>
    <html><head><meta charset="utf-8"><title>Gallery page</title></head>
    <body style="font: 16px -apple-system, sans-serif; margin: 3em">
    <h1>The gallery's own page</h1>
    <p>A Link in the gallery opened this page from the gallery's server on 127.0.0.1.</p>
    </body></html>
    """
}

/// One connection: read a request's head, answer it, close.
private final class Exchange: Sendable {
    private let connection: NWConnection
    private let pages: Pages
    private let queue: DispatchQueue
    private static let headLimit = 16 * 1024

    init(connection: NWConnection, pages: Pages, queue: DispatchQueue) {
        self.connection = connection
        self.pages = pages
        self.queue = queue
    }

    func start() {
        connection.start(queue: queue)
        receive(Data())
    }

    private func receive(_ head: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: Self.headLimit) { [self] data, _, complete, error in
            var head = head
            if let data { head.append(data) }
            if head.range(of: Data("\r\n\r\n".utf8)) != nil {
                answer(head)
            } else if error != nil || complete || head.count > Self.headLimit {
                connection.cancel()
            } else {
                receive(head)
            }
        }
    }

    private func answer(_ head: Data) {
        let line = String(decoding: head.prefix { $0 != 13 && $0 != 10 }, as: UTF8.self)
        let words = line.split(separator: " ")
        let method = words.first.map(String.init) ?? ""
        let target = words.dropFirst().first.map(String.init) ?? ""
        let path = String(target.prefix { $0 != "?" && $0 != "#" })
        guard method == "GET" || method == "HEAD" else {
            send(status: "405 Method Not Allowed", type: "text/plain", body: Data("Method not allowed\n".utf8), head: false)
            return
        }
        guard let page = pages.page(for: path) else {
            send(status: "404 Not Found", type: "text/plain", body: Data("Not found\n".utf8), head: method == "HEAD")
            return
        }
        let reply: @Sendable () -> Void = { [self] in send(status: "200 OK", type: page.type, body: page.body, head: method == "HEAD") }
        if page.delay == .zero {
            reply()
        } else {
            let seconds = Double(page.delay.components.seconds) + Double(page.delay.components.attoseconds) / 1e18
            queue.asyncAfter(deadline: .now() + seconds, execute: reply)
        }
    }

    private func send(status: String, type: String, body: Data, head: Bool) {
        var reply = Data("""
        HTTP/1.1 \(status)\r
        Content-Type: \(type)\r
        Content-Length: \(body.count)\r
        Cache-Control: no-store\r
        Connection: close\r
        \r

        """.utf8)
        if !head { reply.append(body) }
        connection.send(content: reply, completion: .contentProcessed { [connection] _ in connection.cancel() })
    }
}
