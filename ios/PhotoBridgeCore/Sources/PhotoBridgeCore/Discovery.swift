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

/// Averigua dónde está ahora la tablet ya conectada. Prueba primero la última IP, que responde al
/// instante cuando sigue siendo la misma, y solo busca con Bonjour si no contesta.
public struct TabletLocator: Sendable {
    private let discovery = Discovery()

    public init() {}

    public func locate(_ tablet: PairedTablet, token: String) async throws -> PairedTablet {
        if try await responds(tablet, token: token) { return tablet }
        if let found = await discovery.find(serverId: tablet.serverId) {
            var moved = tablet
            moved.address = found.address
            moved.name = found.name
            if try await responds(moved, token: token) { return moved }
        }
        try Task.checkCancellation()
        throw SyncError.tabletUnreachable
    }

    private func responds(_ tablet: PairedTablet, token: String) async throws -> Bool {
        do {
            _ = try await TabletClient(address: tablet.address, token: token, timeout: 4).status()
            return true
        } catch SyncError.unauthorized {
            throw SyncError.unauthorized
        } catch {
            return false
        }
    }
}
