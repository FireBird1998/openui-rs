import Foundation
import Testing
@testable import ChatKit

/// The private-address rule for OAuth URLs (#289), without a server.
@Suite struct MCPHostAddressTests {
    @Test(arguments: [
        // IPv4: this network, private, loopback, link-local and CGNAT ranges, at their edges.
        "0.0.0.0", "0.255.255.255", "10.0.0.0", "10.255.255.255", "127.0.0.1", "127.255.255.254",
        "169.254.0.1", "169.254.169.254", "172.16.0.0", "172.31.255.255", "192.168.0.1", "192.168.255.255",
        "100.64.0.0", "100.127.255.255",
        // Spellings inet_aton reads as loopback, as CFNetwork would connect to them.
        "2130706433", "127.1", "0x7f.0.0.1",
        // IPv6: unspecified, loopback, unique local, link-local, site-local, and embedded IPv4.
        "::", "::1", "fc00::1", "fdff:ffff::1", "fe80::1", "febf::1", "fec0::1", "feff::1",
        "::ffff:10.0.0.1", "::ffff:127.0.0.1", "::127.0.0.1", "64:ff9b::a9fe:a9fe",
    ])
    func aLiteralLocalAddressIsNotPublic(_ literal: String) throws {
        let addresses = try #require(MCPHostAddress.addresses(of: literal, numericOnly: true))
        #expect(!addresses.isEmpty)
        #expect(addresses.allSatisfy { !$0.isPublic })
    }

    @Test(arguments: [
        "1.1.1.1", "9.255.255.255", "11.0.0.0", "126.255.255.255", "128.0.0.0", "169.253.255.255", "169.255.0.0",
        "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.0", "100.63.255.255", "100.128.0.0",
        "2001:4860:4860::8888", "2606:4700::1111", "fbff::1", "fe7f::1", "::ffff:8.8.8.8", "64:ff9b::808:808",
    ])
    func aLiteralPublicAddressIsPublic(_ literal: String) throws {
        let addresses = try #require(MCPHostAddress.addresses(of: literal, numericOnly: true))
        #expect(addresses.count == 1)
        #expect(addresses.allSatisfy { $0.isPublic })
    }

    @Test func aBracketedIPv6LiteralIsRead() throws {
        let addresses = try #require(MCPHostAddress.addresses(of: "[::1]", numericOnly: true))
        #expect(addresses == [.v6(Array(repeating: 0, count: 15) + [1])])
    }

    @Test(arguments: ["localhost", "example.com", "", "[]", "local\u{0}host"])
    func aNameIsNotReadAsALiteral(_ host: String) {
        #expect(MCPHostAddress.addresses(of: host, numericOnly: true) == nil)
    }

    // `localhost` is the one name that resolves the same everywhere without a network.
    @Test func aNameIsResolvedBeforeItIsJudged() async throws {
        let addresses = try #require(try await MCPHostAddress.resolve("localhost"))
        #expect(!addresses.isEmpty)
        #expect(addresses.allSatisfy { !$0.isPublic })
    }

    @Test func aCancelledLookupStopsWaiting() async {
        let lookup = Task {
            withUnsafeCurrentTask { $0?.cancel() }
            return try await MCPHostAddress.resolve("localhost")
        }
        await #expect(throws: CancellationError.self) { try await lookup.value }
    }
}
