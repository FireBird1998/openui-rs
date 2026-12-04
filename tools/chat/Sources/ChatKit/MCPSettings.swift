import Foundation
import Observation

/// The MCP servers in Settings and their tools, shared by Settings and the
/// chat windows: Settings changes them, and each turn offers their enabled
/// tools to the model (#155).
@MainActor @Observable
public final class MCPSettings: ChatToolbox {
    struct Tool: Codable, Identifiable {
        let name: String
        var enabled = true
        /// What the server listed, kept for offering the tool to the model.
        /// Settings saved before #155 have none of these.
        var description: String?
        /// The input schema as compact JSON text.
        var inputSchema: String?
        var readOnly: Bool?
        /// The person chose "always allow this tool".
        var alwaysAllowed: Bool?
        /// Two names that differ in any byte are two tools (#155).
        var id: ExactName { ExactName(name) }

        init(_ listed: MCPService.ListedTool, enabled: Bool, alwaysAllowed: Bool) {
            name = listed.name
            self.enabled = enabled
            description = listed.description
            inputSchema = listed.inputSchema
            readOnly = listed.readOnly
            self.alwaysAllowed = alwaysAllowed ? true : nil
        }
    }

    struct Server: Codable, Identifiable {
        let address: URL
        var tools: [Tool]
        var id: URL { address }
    }

    private static let preferenceKey = "mcpServers"
    nonisolated static let maxServers = 16
    nonisolated static let maxPreferenceBytes = defaultHostByteLimit
    @ObservationIgnored private let service: MCPService
    @ObservationIgnored private let preferences: any ChatPreferenceStore

    var address = ""
    private(set) var servers: [Server] = []
    private(set) var working = false
    private(set) var message: String?
    private var loadTask: Task<[MCPService.ListedTool], any Error>?

    var canCancel: Bool { loadTask != nil }

    public convenience init() {
        self.init(service: MCPService(), preferences: UserDefaults.standard)
    }

    init(service: MCPService = MCPService(), preferences: any ChatPreferenceStore = UserDefaults.standard) {
        self.service = service
        self.preferences = preferences
        if let text = preferences.string(forKey: Self.preferenceKey),
           text.utf8.prefix(Self.maxPreferenceBytes + 1).count <= Self.maxPreferenceBytes,
           let saved = try? JSONDecoder().decode([Server].self, from: Data(text.utf8)) {
            var addresses: Set<URL> = []
            var names: Set<ExactName> = []
            for server in saved.prefix(Self.maxServers) {
                guard MCPAddress.valid(server.address), !addresses.contains(server.address),
                      server.tools.count <= MCPService.maxTools,
                      server.tools.allSatisfy({ MCPService.validToolName($0.name) }) else { continue }
                let tools = Set(server.tools.map(\.id))
                guard tools.count == server.tools.count, names.isDisjoint(with: tools) else { continue }
                addresses.insert(server.address)
                names.formUnion(tools)
                servers.append(server)
            }
        }
    }

    func addServer() async {
        guard !working else { return }
        guard let endpoint = MCPAddress.parse(address) else {
            message = MCPFailure.address.localizedDescription
            return
        }
        guard !servers.contains(where: { $0.address == endpoint }) else {
            message = MCPFailure.configured.localizedDescription
            return
        }
        guard servers.count < Self.maxServers else {
            message = MCPFailure.serverLimit.localizedDescription
            return
        }
        let submittedAddress = address
        if await load(endpoint, adding: true), address == submittedAddress { address = "" }
    }

    func refresh(_ endpoint: URL) async {
        _ = await load(endpoint)
    }

    func signInAgain(_ endpoint: URL) async {
        _ = await load(endpoint, signInAgain: true)
    }

    func cancel() { loadTask?.cancel() }

    private func load(_ endpoint: URL, adding: Bool = false, signInAgain: Bool = false) async -> Bool {
        guard !working, adding || servers.contains(where: { $0.address == endpoint }) else { return false }
        working = true
        message = nil
        let task = Task {
            try await service.tools(at: endpoint, interactive: adding || signInAgain, signInAgain: signInAgain)
        }
        loadTask = task
        defer {
            loadTask = nil
            working = false
        }
        var listed = false
        do {
            let tools = try await withTaskCancellationHandler {
                try await task.value
            } onCancel: {
                task.cancel()
            }
            listed = true
            guard !task.isCancelled, !Task.isCancelled else { throw CancellationError() }
            // Names match byte for byte: a canonically equivalent spelling is
            // another tool, and inherits neither a grant nor a conflict.
            var owners: [ExactName: URL] = [:]
            for server in servers where server.address != endpoint {
                for tool in server.tools { owners[tool.id] = server.address }
            }
            for tool in tools {
                if let owner = owners[ExactName(tool.name)] { throw MCPFailure.duplicateTool(tool.name, owner, endpoint) }
            }
            let previous = servers.first(where: { $0.address == endpoint })
            let disabled = Set(previous?.tools.filter { !$0.enabled }.map(\.id) ?? [])
            let allowed = Set(previous?.tools.filter { $0.alwaysAllowed == true }.map(\.id) ?? [])
            let fresh = Server(address: endpoint, tools: tools.map {
                Tool($0, enabled: !disabled.contains(ExactName($0.name)), alwaysAllowed: allowed.contains(ExactName($0.name)))
            })
            let changed = adding ? servers + [fresh] : servers.map { $0.address == endpoint ? fresh : $0 }
            // A list too large to save is refused, so what Settings shows is
            // what the next launch reads.
            guard commit(changed) else { throw MCPFailure.settingsTooLarge }
            return true
        } catch {
            if adding && listed {
                do { try await service.remove(endpoint, retainingRegistration: true) }
                catch {
                    message = MCPFailure.credentials.localizedDescription
                    return false
                }
            }
            if !(error is CancellationError) {
                message = (error as? MCPFailure ?? .connection).localizedDescription
            }
            return false
        }
    }

    func setEnabled(_ enabled: Bool, server endpoint: URL, tool name: String) {
        guard !working, var server = servers.first(where: { $0.address == endpoint }) else { return }
        server.tools = server.tools.map { tool in
            guard ToolName.same(tool.name, name) else { return tool }
            var changed = tool
            changed.enabled = enabled
            return changed
        }
        if commit(servers.map { $0.address == endpoint ? server : $0 }) { message = nil }
    }

    // MARK: Tools for the model (#155)

    public func offeredTools() -> [OfferedTool] {
        let tools = servers.flatMap { server in
            server.tools.filter(\.enabled).map { tool in
                let schema = tool.inputSchema.flatMap { try? JSONValue.parse($0) }
                return OfferedTool(server: server.address, name: tool.name, description: tool.description,
                                   inputSchema: schema ?? Self.emptySchema, readOnly: tool.readOnly == true)
            }
        }
        return OfferedTool.unambiguous(tools)
    }

    /// A tool listed without a usable schema takes any object.
    private static let emptySchema = JSONValue.object([("type", .string("object"))])

    /// The saved tool with exactly this server and name.
    private func saved(_ server: URL, _ name: String) -> Tool? {
        servers.first { $0.address == server }?.tools.first { ToolName.same($0.name, name) }
    }

    public func isAlwaysAllowed(_ tool: OfferedTool) -> Bool {
        saved(tool.server, tool.name)?.alwaysAllowed == true
    }

    @discardableResult public func alwaysAllow(_ tool: OfferedTool) -> Bool {
        // A tool that is no longer enabled keeps no grant.
        guard saved(tool.server, tool.name)?.enabled == true else { return false }
        return setAlwaysAllowed(true, server: tool.server, tool: tool.name)
    }

    /// Settings' Revoke: the tool asks again before it runs.
    func revokeAlwaysAllow(server endpoint: URL, tool name: String) {
        setAlwaysAllowed(false, server: endpoint, tool: name)
    }

    @discardableResult
    private func setAlwaysAllowed(_ allowed: Bool, server endpoint: URL, tool name: String) -> Bool {
        guard let index = servers.firstIndex(where: { $0.address == endpoint }),
              let toolIndex = servers[index].tools.firstIndex(where: { ToolName.same($0.name, name) }) else { return false }
        var changed = servers
        changed[index].tools[toolIndex].alwaysAllowed = allowed ? true : nil
        guard commit(changed) else { return false }
        message = nil
        return true
    }

    public func call(_ tool: OfferedTool, arguments: JSONValue, approved: Bool) async throws -> String {
        // Only a tool still enabled in Settings, on its own server, runs; one
        // that changes data runs only when the person allowed this call or
        // always allows it now.
        guard let saved = saved(tool.server, tool.name), saved.enabled else { throw MCPFailure.toolUnavailable }
        guard approved || saved.readOnly == true || saved.alwaysAllowed == true else {
            throw MCPFailure.toolNotApproved
        }
        return try await service.call(saved.name, arguments: arguments, at: tool.server)
    }

    func remove(_ endpoint: URL) async {
        guard !working, servers.contains(where: { $0.address == endpoint }) else { return }
        working = true
        message = nil
        defer { working = false }
        // Checked before the credentials go, so a refusal changes nothing.
        guard Self.encoded(servers.filter { $0.address != endpoint }) != nil else {
            message = MCPFailure.settingsTooLarge.localizedDescription
            return
        }
        do {
            try await service.remove(endpoint)
            // The other servers as they are now, not as they were before the
            // wait: a grant revoked or kept meanwhile is not overwritten.
            let remaining = servers.filter { $0.address != endpoint }
            guard let text = Self.encoded(remaining) else {
                message = MCPFailure.settingsTooLarge.localizedDescription
                return
            }
            preferences.set(text, forKey: Self.preferenceKey)
            servers = remaining
        } catch {
            message = (error as? MCPFailure ?? .credentials).localizedDescription
        }
    }

    /// Saves `changed` and then shows it, or, when it is too large to save,
    /// changes nothing, says so and returns false.
    private func commit(_ changed: [Server]) -> Bool {
        guard let text = Self.encoded(changed) else {
            message = MCPFailure.settingsTooLarge.localizedDescription
            return false
        }
        preferences.set(text, forKey: Self.preferenceKey)
        servers = changed
        return true
    }

    /// The saved form of `servers`, or nil when it is larger than Settings
    /// reads back at launch.
    nonisolated static func encoded(_ servers: [Server]) -> String? {
        guard let data = try? JSONEncoder().encode(servers), data.count <= maxPreferenceBytes else { return nil }
        return String(decoding: data, as: UTF8.self)
    }
}
