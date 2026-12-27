import Foundation
import Synchronization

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
    private let parallel: Int

    public init(
        scanner: any LibraryScanning,
        exporter: any ResourceExporting,
        tablet: any TabletAPI,
        store: any SyncStateStoring,
        retryDelays: [Duration] = [.seconds(1), .seconds(2), .seconds(4)],
        batchSize: Int = 200,
        parallel: Int = 3
    ) {
        self.scanner = scanner
        self.exporter = exporter
        self.tablet = tablet
        self.store = store
        self.retryDelays = retryDelays
        self.batchSize = batchSize
        self.parallel = parallel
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

        let board = ProgressBoard(total: state.pending.count, report: report)
        var remaining = state.pending[...]
        var failed: [String] = []
        while !remaining.isEmpty {
            try Task.checkCancellation()
            let batch = Array(remaining.prefix(batchSize))
            let resources = Dictionary(grouping: scanner.resources(of: batch, asSeen: status.replacesEditions), by: \.assetID)
            let keys = batch.flatMap { resources[$0] ?? [] }.map(\.key)
            let missing = keys.isEmpty ? [] : try await retrying { try await tablet.missing(keys) }
            let wanted = resources.mapValues { $0.filter { missing.contains($0.key) } }.filter { !$0.value.isEmpty }
            board.skip(batch.count(where: { wanted[$0] == nil }))

            let incomplete = try await sendAll(batch.compactMap { wanted[$0] }, board: board)
            let current = batch.filter { !incomplete.contains($0) }.flatMap { resources[$0] ?? [] }.map(\.key)
            failed += batch.filter(incomplete.contains)

            // Antes de darlos por hechos: si se corta aquí, se repite.
            if status.replacesEditions, !current.isEmpty {
                try await retrying { try await tablet.setCurrent(current) }
            }

            remaining = remaining.dropFirst(batch.count)
            state.pending = failed + remaining
            store.save(state)
        }
        return board.progress
    }

    /// Varias fotos a la vez, porque en cada una se pierde más tiempo preparándola que enviándola. Los
    /// videos, de uno en uno: cada uno ocupa en el iPhone otro tanto mientras se envía.
    /// - Returns: los assets a los que les falló algún archivo.
    private func sendAll(_ assets: [[LibraryResource]], board: ProgressBoard) async throws -> Set<String> {
        try await withThrowingTaskGroup(of: (files: [LibraryResource], complete: Bool).self) { group in
            var waiting = assets[...]
            var running = 0
            var sendingVideo = false
            var incomplete = Set<String>()
            while true {
                while running < parallel, let next = waiting.firstIndex(where: { !sendingVideo || !$0[0].isVideo }) {
                    let files = waiting.remove(at: next)
                    if files[0].isVideo { sendingVideo = true }
                    running += 1
                    group.addTask { (files, try await send(files, board: board)) }
                }
                guard let done = try await group.next() else { return incomplete }
                running -= 1
                if done.files[0].isVideo { sendingVideo = false }
                if !done.complete { incomplete.insert(done.files[0].assetID) }
            }
        }
    }

    /// Los archivos de un asset. `false` si alguno falló, pero vale la pena seguir con los demás.
    private func send(_ files: [LibraryResource], board: ProgressBoard) async throws -> Bool {
        let assetID = files[0].assetID
        var complete = true
        for (index, resource) in files.enumerated() {
            board.start(resource)
            let outcome = try await send(resource) { fraction in
                board.advance(assetID, to: (Double(index) + fraction) / Double(files.count))
            }
            board.count(outcome)
            if outcome == .failed { complete = false }
        }
        board.finish(assetID)
        return complete
    }

    private func send(_ resource: LibraryResource, onProgress: @escaping @Sendable (Double) -> Void) async throws -> Outcome {
        do {
            // Se prepara una sola vez aunque haya que reintentar el envío: un video puede ocupar varios GB.
            let file = try await retrying { try await exporter.export(resource) }
            defer { try? FileManager.default.removeItem(at: file.url) }
            let sent = try await retrying { try await tablet.upload(file, as: resource, onProgress: onProgress) }
            return sent ? .sent : .known
        } catch let error where Self.isFatal(error) {
            throw error
        } catch {
            // Si lo que falló es la tablet y no el archivo, insistir con miles más no sirve.
            _ = try await tablet.status()
            return .failed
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

private enum Outcome {
    case sent
    /// La tablet ya tenía ese contenido.
    case known
    case failed
}

/// Junta el avance de lo que se envía a la vez.
private final class ProgressBoard: Sendable {
    private struct State {
        var progress = SyncProgress()
        var names: [(assetID: String, name: String)] = []
        var fractions: [String: Double] = [:]
    }

    private let state: Mutex<State>
    private let report: SyncEngine.Report

    init(total: Int, report: @escaping SyncEngine.Report) {
        var state = State()
        state.progress.totalAssets = total
        self.state = Mutex(state)
        self.report = report
        report(state.progress)
    }

    var progress: SyncProgress { state.withLock { $0.progress } }

    func skip(_ count: Int) { update { $0.progress.checkedAssets += count } }

    func start(_ resource: LibraryResource) {
        update {
            $0.names.removeAll { $0.assetID == resource.assetID }
            $0.names.append((resource.assetID, resource.filename))
        }
    }

    func advance(_ assetID: String, to fraction: Double) { update { $0.fractions[assetID] = fraction } }

    func count(_ outcome: Outcome) {
        update {
            switch outcome {
            case .sent: $0.progress.sentFiles += 1
            case .known: break
            case .failed: $0.progress.failedFiles += 1
            }
        }
    }

    func finish(_ assetID: String) {
        update {
            $0.names.removeAll { $0.assetID == assetID }
            $0.fractions[assetID] = nil
            $0.progress.checkedAssets += 1
        }
    }

    /// Avisa con el cerrojo puesto para que no se vea retroceder.
    private func update(_ change: (inout State) -> Void) {
        state.withLock {
            change(&$0)
            $0.progress.currentFile = $0.names.last?.name
            $0.progress.currentFraction = $0.fractions.values.reduce(0, +)
            report($0.progress)
        }
    }
}
