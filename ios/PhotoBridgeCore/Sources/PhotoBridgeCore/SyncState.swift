import Foundation

/// Lo que recuerda el iPhone. Solo sirve para ir rápido: si se pierde, se vuelve a preguntar todo.
public struct SyncState: Codable, Sendable, Equatable {
    /// La tablet a la que corresponde. Si cambia, lo demás no vale.
    public var serverId: String?
    public var changeToken: Data?
    /// Assets que la tablet todavía no confirmó.
    public var pending: [String] = []

    public init() {}
}

public protocol SyncStateStoring: Sendable {
    func load() -> SyncState
    func save(_ state: SyncState)
}

public struct SyncStateFile: SyncStateStoring {
    private let url: URL

    public init(url: URL = .applicationSupportDirectory.appending(path: "sync-state.json")) {
        self.url = url
    }

    public func load() -> SyncState {
        guard let data = try? Data(contentsOf: url),
              let state = try? JSONDecoder().decode(SyncState.self, from: data) else { return SyncState() }
        return state
    }

    public func save(_ state: SyncState) {
        try? FileManager.default.createDirectory(
            at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? JSONEncoder().encode(state).write(to: url, options: .atomic)
    }

    public func reset() {
        try? FileManager.default.removeItem(at: url)
    }
}
