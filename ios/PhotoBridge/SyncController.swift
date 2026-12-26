import Foundation
import Observation
import Photos
import PhotoBridgeCore
import UIKit

@MainActor
@Observable
final class SyncController {
    /// Única: iOS puede arrancar la app en segundo plano, sin ninguna pantalla que la cree.
    static let shared = SyncController()

    /// Cómo fue el último envío hecho sin abrir la app.
    struct AutomaticRun: Codable, Equatable {
        let date: Date
        let sentFiles: Int
        let problem: String?

        static func load(_ key: String) -> AutomaticRun? {
            UserDefaults.standard.data(forKey: key).flatMap { try? JSONDecoder().decode(Self.self, from: $0) }
        }
    }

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

    private(set) var syncsWhileCharging = false
    /// Lo que eligió el usuario; `syncsOnBattery`, si además iOS lo aceptó.
    private(set) var wantsBattery = AutomaticSync.usesBattery
    private(set) var syncsOnBattery = false
    /// El último envío automático con el cargador puesto y el último sin él.
    private(set) var lastAutomatic = AutomaticRun.load("lastAutomatic")
    private(set) var lastOnBattery = AutomaticRun.load("lastOnBattery")

    private let pairings = PairingStore()
    private let state = SyncStateFile()
    private var token: String?
    private var running: Task<Void, Never>?
    private var expired = false
    private var sentSoFar = 0
    private var lastAttempt = Date.distantPast

    var isRunning: Bool { running != nil }

    private init() {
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
        scheduleAutomatic()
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
        lastAutomatic = nil
        lastOnBattery = nil
        UserDefaults.standard.removeObject(forKey: "lastSync")
        UserDefaults.standard.removeObject(forKey: "lastAutomatic")
        UserDefaults.standard.removeObject(forKey: "lastOnBattery")
    }

    // MARK: Sincronización

    /// Al abrir la app. No repite si se acaba de sincronizar, salvo que se haya cortado.
    func startIfDue() {
        if phase == .interrupted || Date.now.timeIntervalSince(lastAttempt) > 60 { start() }
    }

    func start() { start(session: nil) }

    /// Pide a iOS los próximos turnos. Se renuevan cada vez que se usa la app.
    func scheduleAutomatic() {
        syncsWhileCharging = tablet != nil && AutomaticSync.charging.schedule()
        syncsOnBattery = tablet != nil && AutomaticSync.battery.schedule()
    }

    func setBattery(_ enabled: Bool) {
        AutomaticSync.usesBattery = enabled
        wantsBattery = enabled
        if !enabled { AutomaticSync.battery.cancel() }
        scheduleAutomatic()
    }

    /// iOS dio un turno para sincronizar sin abrir la app.
    func startAutomatically(_ session: any RunSession) {
        let access = PHPhotoLibrary.authorizationStatus(for: .readWrite)
        guard running == nil, tablet != nil, token != nil, access == .authorized || access == .limited else {
            return session.finish(success: true)
        }
        start(session: session)
    }

    private func start(session: (any RunSession)?) {
        guard running == nil, let tablet, let token else { return }
        lastAttempt = .now
        expired = false
        sentSoFar = 0
        phase = .connecting
        UIDevice.current.isBatteryMonitoringEnabled = true
        let onBattery = UIDevice.current.batteryState == .unplugged
        running = Task {
            await sync(tablet, token: token, session: session)
            if session != nil { recordAutomatic(onBattery: onBattery) }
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

    // MARK: Liberar espacio

    /// Lo que se puede borrar del iPhone porque la tablet lo recibió.
    func findRemovable(takenBefore date: Date) async throws -> Removable {
        guard let tablet, let token else { throw SyncError.unauthorized }
        let located = try await TabletLocator().locate(tablet, token: token)
        let client = TabletClient(address: located.address, token: token)
        #if DEBUG
        if ProcessInfo.processInfo.environment["PB_FREE"] != nil {
            return try await SpaceCleaner(scanner: LibraryScanner(), tablet: client, minimumStay: 0).find(takenBefore: date)
        }
        #endif
        return try await SpaceCleaner(scanner: LibraryScanner(), tablet: client).find(takenBefore: date)
    }

    private func recordAutomatic(onBattery: Bool) {
        let run: AutomaticRun
        switch phase {
        case .finished(let result): run = AutomaticRun(date: .now, sentFiles: result.sentFiles, problem: nil)
        case .interrupted: run = AutomaticRun(date: .now, sentFiles: sentSoFar, problem: "iOS lo cortó antes de terminar.")
        case .failed(let reason): run = AutomaticRun(date: .now, sentFiles: sentSoFar, problem: reason)
        default: return
        }
        if onBattery { lastOnBattery = run } else { lastAutomatic = run }
        UserDefaults.standard.set(try? JSONEncoder().encode(run), forKey: onBattery ? "lastOnBattery" : "lastAutomatic")
    }

    private func sync(_ tablet: PairedTablet, token: String, session given: (any RunSession)?) async {
        UIApplication.shared.isIdleTimerDisabled = true
        defer { UIApplication.shared.isIdleTimerDisabled = false }

        // Antes de la sesión en segundo plano: el diálogo del permiso puede tardar lo que quiera.
        let access = await PHPhotoLibrary.requestAuthorization(for: .readWrite)
        limitedAccess = access == .limited
        guard access == .authorized || access == .limited else {
            phase = .failed(SyncError.photosDenied.localizedDescription)
            given?.finish(success: false)
            return
        }

        let session: any RunSession = if let given { given } else { await RunSessions.begin() }
        session.onExpire { [weak self] in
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
                sentSoFar = progress.sentFiles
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
        await addEditedPhotoFromEnvironment()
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

    #if DEBUG
    /// Crea una foto y la edita, como haría un editor: `PB_EDITED=original.jpg:como-se-ve.jpg`.
    private func addEditedPhotoFromEnvironment() async {
        guard let value = ProcessInfo.processInfo.environment["PB_EDITED"] else { return }
        let paths = value.split(separator: ":").map { URL(filePath: String($0)) }
        guard paths.count == 2, await PHPhotoLibrary.requestAuthorization(for: .readWrite) == .authorized else { return }
        do {
            try await Self.addPhoto(paths[0], seenAs: paths[1])
            Self.log("creada")
        } catch {
            Self.log("\(error)")
        }
    }

    private nonisolated static func log(_ text: String) {
        FileHandle.standardError.write(Data("PB_EDITED: \(text)\n".utf8))
    }

    /// Crear y editar en el mismo cambio: editar una foto que ya existe pide permiso.
    @concurrent
    private nonisolated static func addPhoto(_ original: URL, seenAs edited: URL) async throws {
        let render = try Data(contentsOf: edited)
        try await PHPhotoLibrary.shared().performChanges { @Sendable in
            let request = PHAssetCreationRequest.forAsset()
            let options = PHAssetResourceCreationOptions()
            options.originalFilename = "EDITADA.JPG"
            request.addResource(with: .photo, fileURL: original, options: options)
            guard let placeholder = request.placeholderForCreatedAsset else { return log("sin placeholder") }
            let output = PHContentEditingOutput(placeholderForCreatedAsset: placeholder)
            output.adjustmentData = PHAdjustmentData(
                formatIdentifier: "io.github.jefer30039.photobridge.prueba", formatVersion: "1", data: Data([1]))
            do {
                try render.write(to: output.renderedContentURL)
                request.contentEditingOutput = output
            } catch {
                log("\(error)")
            }
        }
        let options = PHFetchOptions()
        options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        options.fetchLimit = 1
        guard let asset = PHAsset.fetchAssets(with: options).firstObject else { return }
        let resources = PHAssetResource.assetResources(for: asset).map { "\($0.type.rawValue) \($0.originalFilename)" }
        log("\(resources) editada: \(String(describing: asset.adjustmentTimestamp))")
    }
    #endif
}
