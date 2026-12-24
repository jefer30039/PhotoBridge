import Foundation
import Observation
import Photos
import PhotoBridgeCore
import UIKit

@MainActor
@Observable
final class SyncController {
    enum Phase: Equatable {
        case idle
        case connecting
        case syncing(SyncProgress)
        case finished(SyncProgress)
        /// El sistema cortó el envío al salir de la app. Sigue solo al volver.
        case interrupted
        case failed(String)
    }

    private(set) var tablet: PairedTablet?
    private(set) var phase = Phase.idle
    private(set) var continuesInBackground = false
    private(set) var limitedAccess = false
    private(set) var lastSync = UserDefaults.standard.object(forKey: "lastSync") as? Date

    private let pairings = PairingStore()
    private let state = SyncStateFile()
    private var token: String?
    private var running: Task<Void, Never>?
    private var expired = false
    private var lastAttempt = Date.distantPast

    var isRunning: Bool { running != nil }

    init() {
        if let saved = pairings.load() {
            tablet = saved.tablet
            token = saved.token
        }
    }

    // MARK: Emparejamiento

    func pair(with address: TabletAddress, code: String) async throws {
        let result = try await TabletClient.pair(with: address, code: code, device: UIDevice.current.name)
        let tablet = PairedTablet(serverId: result.serverId, name: result.name, address: address)
        pairings.save(tablet, token: result.token)
        token = result.token
        self.tablet = tablet
        start()
    }

    func forgetTablet() {
        running?.cancel()
        pairings.clear()
        state.reset()
        tablet = nil
        token = nil
        phase = .idle
        lastSync = nil
        UserDefaults.standard.removeObject(forKey: "lastSync")
    }

    // MARK: Sincronización

    /// Al abrir la app. No repite si se acaba de sincronizar, salvo que se haya cortado.
    func startIfDue() {
        if phase == .interrupted || Date.now.timeIntervalSince(lastAttempt) > 60 { start() }
    }

    func start() {
        guard running == nil, let tablet, let token else { return }
        lastAttempt = .now
        expired = false
        phase = .connecting
        running = Task {
            await sync(tablet, token: token)
            running = nil
        }
    }

    func cancel() {
        running?.cancel()
    }

    /// Vuelve a comparar la fototeca entera con la tablet.
    func checkEverything() {
        guard running == nil else { return }
        state.reset()
        start()
    }

    private func sync(_ tablet: PairedTablet, token: String) async {
        UIApplication.shared.isIdleTimerDisabled = true
        defer { UIApplication.shared.isIdleTimerDisabled = false }

        // Antes de la sesión en segundo plano: el diálogo del permiso puede tardar lo que quiera.
        let access = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        limitedAccess = access == .limited
        guard access == .authorized || access == .limited else {
            phase = .failed(SyncError.photosDenied.localizedDescription)
            return
        }

        let session = await RunSessions.begin { [weak self] in
            self?.expired = true
            self?.running?.cancel()
        }
        continuesInBackground = session.continuesInBackground

        do {
            let located = try await TabletLocator().locate(tablet, token: token)
            if located != tablet {
                pairings.save(located)
                self.tablet = located
            }
            let result = try await run(with: located, token: token, session: session)
            session.finish(success: true)
            phase = .finished(result)
            lastSync = .now
            UserDefaults.standard.set(lastSync, forKey: "lastSync")
        } catch {
            session.finish(success: false)
            guard self.tablet != nil else { return } // Se olvidó la tablet a mitad.
            if expired {
                phase = .interrupted
            } else if error is CancellationError || Task.isCancelled {
                phase = .idle
            } else {
                phase = .failed(error.localizedDescription)
            }
        }
    }

    private func run(with tablet: PairedTablet, token: String, session: any RunSession) async throws -> SyncProgress {
        let engine = SyncEngine(
            scanner: LibraryScanner(), exporter: Exporter(),
            tablet: TabletClient(address: tablet.address, token: token), store: state)
        // Solo interesa el último valor: el progreso llega mucho más rápido de lo que se dibuja.
        let (updates, sink) = AsyncStream.makeStream(of: SyncProgress.self, bufferingPolicy: .bufferingNewest(1))
        let watcher = Task {
            for await progress in updates {
                phase = .syncing(progress)
                session.report(progress)
            }
        }
        do {
            let result = try await engine.run { sink.yield($0) }
            sink.finish()
            await watcher.value
            return result
        } catch {
            sink.finish()
            await watcher.value
            throw error
        }
    }

    /// Para la prueba automática en el simulador: `PB_PAIR=127.0.0.1:8765:123456`.
    func pairFromEnvironment() async {
        #if DEBUG
        guard tablet == nil, let value = ProcessInfo.processInfo.environment["PB_PAIR"] else { return }
        let parts = value.split(separator: ":").map(String.init)
        guard parts.count == 3, let address = TabletAddress(parts[0] + ":" + parts[1]) else { return }
        do {
            try await pair(with: address, code: parts[2])
        } catch {
            print("PB_PAIR: \(error)")
        }
        #endif
    }
}
