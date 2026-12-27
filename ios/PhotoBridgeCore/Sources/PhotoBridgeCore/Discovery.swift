import Foundation
import Network

public struct FoundTablet: Sendable, Hashable, Identifiable {
    public let id: String
    public let name: String
    public let address: TabletAddress
}

/// Busca tablets con Bonjour. En LiveContainer no está permitido y simplemente no encuentra nada.
public struct Discovery: Sendable {
    public init() {}

    /// La lista completa cada vez que cambia. Termina si el sistema no deja buscar.
    public func tablets() -> AsyncStream<[FoundTablet]> {
        AsyncStream { continuation in
            let browser = NWBrowser(for: .bonjourWithTXTRecord(type: "_photobridge._tcp", domain: nil), using: .tcp)
            browser.browseResultsChangedHandler = { results, _ in
                let found = results.compactMap(Self.tablet(from:))
                continuation.yield(found.sorted { $0.name < $1.name })
            }
            browser.stateUpdateHandler = { state in
                switch state {
                case .failed, .waiting, .cancelled: continuation.finish()
                default: break
                }
            }
            continuation.onTermination = { _ in browser.cancel() }
            browser.start(queue: .global())
        }
    }

    public func find(serverId: String, timeout: Duration = .seconds(5)) async -> FoundTablet? {
        await withTaskGroup(of: FoundTablet?.self) { group in
            group.addTask {
                for await tablets in tablets() {
                    if let match = tablets.first(where: { $0.id == serverId }) { return match }
                }
                return nil
            }
            group.addTask {
                try? await Task.sleep(for: timeout)
                return nil
            }
            let first = await group.next() ?? nil
            group.cancelAll()
            return first
        }
    }

    private static func tablet(from result: NWBrowser.Result) -> FoundTablet? {
        guard case .bonjour(let record) = result.metadata,
              let id = record["id"], let ip = record["ip"] else { return nil }
        let port = record["port"].flatMap(Int.init) ?? TabletAddress.defaultPort
        return FoundTablet(id: id, name: record["name"] ?? ip, address: TabletAddress(host: ip, port: port))
    }
}

/// Dónde se la encontró esta vez.
public struct LocatedTablet: Sendable, Equatable {
    /// Con su dirección en casa al día.
    public let tablet: PairedTablet
    public let address: TabletAddress
    /// Desde otra red, por Tailscale.
    public let isAway: Bool
}

/// Averigua dónde está ahora la tablet ya conectada. Prueba primero la última IP, que responde al
/// instante cuando sigue siendo la misma, y solo busca con Bonjour si no contesta.
public struct TabletLocator: Sendable {
    /// Qué hacer si no está en esta red.
    public enum Away: Sendable, Equatable {
        case never, onWiFi, always
    }

    private let discovery = Discovery()

    public init() {}

    public func locate(_ tablet: PairedTablet, token: String, away: Away = .never) async throws -> LocatedTablet {
        if try await TabletClient.isTablet(tablet.serverId, at: tablet.address, token: token) {
            return LocatedTablet(tablet: tablet, address: tablet.address, isAway: false)
        }
        // A la vez, para no sumar las dos esperas. Si aparece en esta red, se prefiere.
        async let remote = remoteAddress(of: tablet, token: token, away: away)
        if let found = await discovery.find(serverId: tablet.serverId),
           try await TabletClient.isTablet(tablet.serverId, at: found.address, token: token) {
            var moved = tablet
            moved.address = found.address
            moved.name = found.name
            return LocatedTablet(tablet: moved, address: moved.address, isAway: false)
        }
        if let address = try await remote {
            return LocatedTablet(tablet: tablet, address: address, isAway: true)
        }
        try Task.checkCancellation()
        throw SyncError.tabletUnreachable
    }

    private func remoteAddress(of tablet: PairedTablet, token: String, away: Away) async throws -> TabletAddress? {
        guard away != .never, let address = tablet.remote.flatMap(TabletAddress.init) else { return nil }
        if away == .onWiFi, await Self.usesCellular() { return nil }
        return try await TabletClient.isTablet(tablet.serverId, at: address, token: token, timeout: 8) ? address : nil
    }

    private static func usesCellular() async -> Bool {
        for await path in NWPathMonitor() { return path.usesInterfaceType(.cellular) }
        return false
    }

    /// Vuelve cuando el iPhone pasa a usar datos móviles, o si se cancela.
    public static func waitForCellular() async {
        for await path in NWPathMonitor() where path.usesInterfaceType(.cellular) { return }
    }
}
