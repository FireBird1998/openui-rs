import Darwin
import Foundation
import Synchronization

/// One address an OAuth URL's host stands for. Sign-in refuses to reach a
/// URL unless every address its host resolves to is public, so a server's
/// metadata cannot aim the app's own requests at this Mac or its network.
enum MCPHostAddress: Equatable, Sendable {
    case v4(UInt8, UInt8, UInt8, UInt8)
    /// Sixteen bytes, in network order.
    case v6([UInt8])

    /// More addresses than this for one host is refused rather than read.
    static let maxAddresses = 64

    /// False for the private and local ranges: this network (0/8), 10/8,
    /// loopback (127/8), link-local (169.254/16, which holds cloud metadata),
    /// 172.16/12, 192.168/16 and shared CGNAT space (100.64/10); in IPv6 the
    /// unspecified and loopback addresses, unique local (fc00::/7),
    /// link-local (fe80::/10) and site-local (fec0::/10), and any IPv4
    /// address embedded as mapped, compatible or NAT64 (64:ff9b::/96).
    var isPublic: Bool {
        switch self {
        case let .v4(a, b, _, _):
            return !(a == 0 || a == 10 || a == 127 || (a == 169 && b == 254) ||
                     (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168) ||
                     (a == 100 && (64...127).contains(b)))
        case .v6(let bytes):
            guard bytes.count == 16 else { return false }
            if let embedded = Self.embeddedV4(bytes) { return embedded.isPublic }
            if bytes[0] & 0xfe == 0xfc { return false }
            if bytes[0] == 0xfe && bytes[1] & 0x80 == 0x80 { return false }
            return true
        }
    }

    private static func embeddedV4(_ bytes: [UInt8]) -> MCPHostAddress? {
        let tail = MCPHostAddress.v4(bytes[12], bytes[13], bytes[14], bytes[15])
        let zeros = bytes[0..<10].allSatisfy { $0 == 0 }
        // ::a.b.c.d (also :: and ::1) and ::ffff:a.b.c.d
        if zeros && ((bytes[10] == 0 && bytes[11] == 0) || (bytes[10] == 0xff && bytes[11] == 0xff)) { return tail }
        // 64:ff9b::a.b.c.d
        if bytes[0..<4] == [0x00, 0x64, 0xff, 0x9b], bytes[4..<12].allSatisfy({ $0 == 0 }) { return tail }
        return nil
    }

    private init?(_ entry: addrinfo) {
        guard let address = entry.ai_addr else { return nil }
        switch entry.ai_family {
        case AF_INET where Int(entry.ai_addrlen) >= MemoryLayout<sockaddr_in>.size:
            let value = UnsafeRawPointer(address).loadUnaligned(as: sockaddr_in.self).sin_addr
            let bytes = withUnsafeBytes(of: value) { Array($0) }
            guard bytes.count == 4 else { return nil }
            self = .v4(bytes[0], bytes[1], bytes[2], bytes[3])
        case AF_INET6 where Int(entry.ai_addrlen) >= MemoryLayout<sockaddr_in6>.size:
            let value = UnsafeRawPointer(address).loadUnaligned(as: sockaddr_in6.self).sin6_addr
            let bytes = withUnsafeBytes(of: value) { Array($0) }
            guard bytes.count == 16 else { return nil }
            self = .v6(bytes)
        default:
            return nil
        }
    }

    /// The addresses `host` names, or nil if it names none, more than
    /// `maxAddresses`, or one of another family. With `numericOnly`, only a
    /// literal address is read and nothing is looked up.
    static func addresses(of host: String, numericOnly: Bool) -> [MCPHostAddress]? {
        let bare = host.hasPrefix("[") && host.hasSuffix("]") ? String(host.dropFirst().dropLast()) : host
        guard !bare.isEmpty, !bare.utf8.contains(0) else { return nil }
        var hints = addrinfo()
        hints.ai_family = AF_UNSPEC
        hints.ai_socktype = SOCK_STREAM
        hints.ai_flags = numericOnly ? AI_NUMERICHOST : 0
        var list: UnsafeMutablePointer<addrinfo>?
        guard getaddrinfo(bare, nil, &hints, &list) == 0, let first = list else { return nil }
        defer { freeaddrinfo(first) }
        var found: [MCPHostAddress] = []
        var next: UnsafeMutablePointer<addrinfo>? = first
        // One entry per pass; one pass past the limit finds an extra entry.
        for _ in 0...maxAddresses {
            guard let entry = next else { return found }
            guard found.count < maxAddresses, let address = MCPHostAddress(entry.pointee) else { return nil }
            found.append(address)
            next = entry.pointee.ai_next
        }
        return nil
    }

    /// Looks `host` up off the caller's thread. Cancelling stops the wait,
    /// though the system lookup itself runs to its own timeout.
    static func resolve(_ host: String) async throws -> [MCPHostAddress]? {
        let wait = ResolutionWait()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                guard wait.start(continuation) else { return }
                DispatchQueue.global(qos: .userInitiated).async {
                    wait.finish(.success(addresses(of: host, numericOnly: false)))
                }
            }
        } onCancel: {
            wait.finish(.failure(CancellationError()))
        }
    }
}

/// Resumes a lookup's continuation once, from the lookup or a cancellation.
private final class ResolutionWait: Sendable {
    private enum Stage {
        case idle, waiting(CheckedContinuation<[MCPHostAddress]?, any Error>), finished
    }
    private let stage = Mutex(Stage.idle)

    /// False, having resumed it, if cancellation came first.
    func start(_ continuation: CheckedContinuation<[MCPHostAddress]?, any Error>) -> Bool {
        let started = stage.withLock { stage in
            guard case .idle = stage else { return false }
            stage = .waiting(continuation)
            return true
        }
        if !started { continuation.resume(throwing: CancellationError()) }
        return started
    }

    func finish(_ result: Result<[MCPHostAddress]?, any Error>) {
        let waiting = stage.withLock { stage -> CheckedContinuation<[MCPHostAddress]?, any Error>? in
            defer { stage = .finished }
            if case .waiting(let continuation) = stage { return continuation }
            return nil
        }
        waiting?.resume(with: result)
    }
}
