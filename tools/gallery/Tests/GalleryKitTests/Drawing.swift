// What the tests learn about a drawing, through the public interface only:
// ElementDrawing's chrome sees every component drawn, its fallback every
// element nothing could draw, and ImageRenderer draws off-screen, with no
// window and no display.
import AppKit
import Darwin
import Foundation
import GalleryKit
import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import Testing

/// What one off-screen drawing drew.
@MainActor final class DrawingRecord {
    /// Each component the chrome saw, with the type of the view drawn for it.
    private(set) var drawn: [(component: String, view: String?)] = []
    /// Each element that fell back to the "not drawn" box.
    private(set) var fallback: [String] = []

    /// The components drawn by the library's placeholder, not natively.
    var placeholders: [String] { drawn.filter { DrawnView.isPlaceholder($0.view) }.map(\.component) }

    var drawing: ElementDrawing {
        ElementDrawing(
            chrome: { [self] view, element, _ in
                drawn.append((element.typeName, DrawnView.typeName(view)))
                return view
            },
            fallback: { [self] element, _ in
                fallback.append(element.typeName)
                return AnyView(EmptyView())
            }
        )
    }

    /// Draws `view` off-screen with this record's drawing, `width` points wide.
    func render(_ view: some View, width: CGFloat = 800) -> NSImage? {
        ImageRenderer(content: view.frame(width: width).environment(\.elementDrawing, drawing)).nsImage
    }
}

/// Reads which view a component was drawn with.
///
/// The library has no public way to say whether a component is drawn
/// natively or by the placeholder that names it (#128: "a component not yet
/// drawn shows a placeholder that names it"). Every component it declares
/// draws through `defineComponent`, whose view the chrome receives as an
/// `AnyView`; Swift's runtime reflection names the type inside it. The
/// placeholder's type is `OpenUIIntelligentUI.Placeholder`.
///
/// It reads only the view a component's definition returns, not views drawn
/// inside it: a natively drawn component that falls back to a placeholder
/// of its own inside (Chart draws one for a chart type it doesn't know)
/// reads as drawn. The examples use only chart types it draws.
///
/// This fails safe. If the type is renamed, nothing reads as a placeholder:
/// every component then counts as drawn, and the coverage test asks for an
/// example of each one that has none. If reflection stops reading the type
/// at all, `theDrawnViewOfEveryComponentCanBeRead` fails.
enum DrawnView {
    static let placeholder = "OpenUIIntelligentUI.Placeholder"

    static func isPlaceholder(_ typeName: String?) -> Bool { typeName == placeholder }

    static func typeName(_ view: AnyView) -> String? {
        guard let storage = Mirror(reflecting: view).children.first(where: { $0.label == "storage" })?.value,
              let inner = Mirror(reflecting: storage).children.first(where: { $0.label == "view" })?.value
        else { return nil }
        return String(reflecting: type(of: inner))
    }
}

/// An element of one component with no props, as a parse result gives it.
func bareElement(_ component: String) throws -> Element {
    // An element node is recognised only with the core's keys in the core's
    // order, so the text is written out rather than serialised from a dictionary.
    let name = String(decoding: try JSONSerialization.data(withJSONObject: component, options: [.fragmentsAllowed]),
                      as: UTF8.self)
    let text = #"{"meta":{},"root":{"type":"element","typeName":\#(name),"props":{},"partial":false,"hasDynamicProps":false}}"#
    let result = try ParseResult(json: text, depthLimited: false, sizeLimited: false)
    return try #require(result.root)
}

/// Every component type in an evaluated tree, looking inside props.
func componentTypes(in root: Element?) -> Set<String> {
    var found: Set<String> = []
    var pending: [PropValue] = root.map { [.element($0)] } ?? []
    while let value = pending.popLast() {
        switch value {
        case let .element(element):
            found.insert(element.typeName)
            pending.append(contentsOf: element.props.map(\.value))
        case let .list(items): pending.append(contentsOf: items)
        case let .record(fields): pending.append(contentsOf: fields.map(\.value))
        case .expression, .binding, .plan, .scalar: continue
        }
    }
    return found
}

extension GalleryExample: CustomTestStringConvertible {
    public var testDescription: String { id }
}

/// The local addresses of this process's TCP sockets listening on `port`,
/// read from the kernel's own record of them (libproc), so a test sees the
/// address a server really bound, not the one it says it uses. No packet
/// is sent.
func listeningAddresses(port: UInt16) -> [String] {
    let pid = getpid()
    let size = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, nil, 0)
    guard size > 0 else { return [] }
    let stride = MemoryLayout<proc_fdinfo>.stride
    var fds = [proc_fdinfo](repeating: proc_fdinfo(), count: Int(size) / stride + 16)
    let got = fds.withUnsafeMutableBytes { proc_pidinfo(pid, PROC_PIDLISTFDS, 0, $0.baseAddress, Int32($0.count)) }
    guard got > 0 else { return [] }
    var found: [String] = []
    for fd in fds.prefix(Int(got) / stride) where fd.proc_fdtype == UInt32(PROX_FDTYPE_SOCKET) {
        var info = socket_fdinfo()
        let length = Int32(MemoryLayout<socket_fdinfo>.size)
        guard proc_pidfdinfo(pid, fd.proc_fd, PROC_PIDFDSOCKETINFO, &info, length) == length,
              info.psi.soi_kind == Int32(SOCKINFO_TCP) else { continue }
        let tcp = info.psi.soi_proto.pri_tcp
        guard tcp.tcpsi_state == Int32(TSI_S_LISTEN),
              UInt16(bigEndian: UInt16(truncatingIfNeeded: tcp.tcpsi_ini.insi_lport)) == port else { continue }
        var text = [CChar](repeating: 0, count: Int(INET6_ADDRSTRLEN))
        if tcp.tcpsi_ini.insi_vflag & UInt8(INI_IPV4) != 0 {
            var address = tcp.tcpsi_ini.insi_laddr.ina_46.i46a_addr4
            inet_ntop(AF_INET, &address, &text, socklen_t(text.count))
        } else {
            var address = tcp.tcpsi_ini.insi_laddr.ina_6
            inet_ntop(AF_INET6, &address, &text, socklen_t(text.count))
        }
        found.append(String(decoding: text.prefix { $0 != 0 }.map { UInt8(bitPattern: $0) }, as: UTF8.self))
    }
    return found
}
