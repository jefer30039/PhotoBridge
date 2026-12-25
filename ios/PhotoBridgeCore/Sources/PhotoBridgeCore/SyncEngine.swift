import Foundation

/// El ciclo completo: qué cambió → qué le falta a la tablet → exportar → enviar → confirmar.
/// No sabe si corre en LiveContainer o en SideStore, ni en primer o segundo plano.
public struct SyncEngine: Sendable {
    public typealias Report = @Sendable (SyncProgress) -> Void

    private let scanner: any LibraryScanning
    private let exporter: any ResourceExporting
    private let tablet: any TabletAPI
    private let store: any SyncStateStoring
    private let retryDelays: [Duration]
    private let batchSize: Int

    public init(
        scanner: any LibraryScanning,
        exporter: any ResourceExporting,
        tablet: any TabletAPI,
        store: any SyncStateStoring,
        retryDelays: [Duration] = [.seconds(1), .seconds(2), .seconds(4)],
        batchSize: Int = 200
    ) {
        self.scanner = scanner
        self.exporter = exporter
        self.tablet = tablet
        self.store = store
        self.retryDelays = retryDelays
        self.batchSize = batchSize
    }

    @concurrent
    public func run(report: @escaping Report) async throws -> SyncProgress {
        let status = try await tablet.status()
        var state = store.load()
        if state.serverId != status.serverId {
            state = SyncState()
            state.serverId = status.serverId
        }

        let scan = try scanner.scan(since: state.changeToken)
        if scan.isFull {
            state.pending = scan.assetIDs
        } else {
            let changed = Set(scan.assetIDs)
            state.pending = scan.assetIDs + state.pending.filter { !changed.contains($0) }
        }
        state.changeToken = scan.token
        store.save(state)

        var progress = SyncProgress()
        progress.totalAssets = state.pending.count
        report(progress)

        var remaining = state.pending[...]
        var failed: [String] = []
        while !remaining.isEmpty {
            try Task.checkCancellation()
            let batch = Array(remaining.prefix(batchSize))
            let resources = Dictionary(grouping: scanner.resources(of: batch, asSeen: status.replacesEditions), by: \.assetID)
            let keys = batch.flatMap { resources[$0] ?? [] }.map(\.key)
            let missing = keys.isEmpty ? [] : try await retrying { try await tablet.missing(keys) }

            var current: [String] = []
            for assetID in batch {
                var complete = true
                for resource in resources[assetID] ?? [] where missing.contains(resource.key) {
                    progress.currentFile = resource.filename
                    progress.currentFraction = 0
                    report(progress)
                    if try await send(resource, progress: progress, report: report) {
                        progress.sentFiles += 1
                    } else {
                        progress.failedFiles += 1
                        complete = false
                    }
                }
                if complete {
                    current += (resources[assetID] ?? []).map(\.key)
                } else {
                    failed.append(assetID)
                }
                progress.checkedAssets += 1
                progress.currentFile = nil
                progress.currentFraction = 0
                report(progress)
            }

            // Antes de darlos por hechos: si se corta aquí, se repite.
            if status.replacesEditions, !current.isEmpty {
                try await retrying { try await tablet.setCurrent(current) }
            }

            remaining = remaining.dropFirst(batch.count)
            state.pending = failed + remaining
            store.save(state)
        }
        return progress
    }

    /// `false` si este archivo falló pero vale la pena seguir con el siguiente.
    private func send(_ resource: LibraryResource, progress: SyncProgress, report: @escaping Report) async throws -> Bool {
        do {
            try await retrying {
                let file = try await exporter.export(resource)
                defer { try? FileManager.default.removeItem(at: file.url) }
                try await tablet.upload(file, as: resource) { fraction in
                    var current = progress
                    current.currentFraction = fraction
                    report(current)
                }
            }
            return true
        } catch let error where Self.isFatal(error) {
            throw error
        } catch {
            // Si lo que falló es la tablet y no el archivo, insistir con miles más no sirve.
            _ = try await tablet.status()
            return false
        }
    }

    private func retrying<T>(_ body: () async throws -> T) async throws -> T {
        for delay in retryDelays {
            do {
                return try await body()
            } catch let error where Self.isFatal(error) {
                throw error
            } catch {
                try await Task.sleep(for: delay)
            }
        }
        return try await body()
    }

    private static func isFatal(_ error: any Error) -> Bool {
        if error is CancellationError || Task.isCancelled { return true }
        return switch error as? SyncError {
        case .unauthorized, .tabletFull, .photosDenied: true
        default: false
        }
    }
}
