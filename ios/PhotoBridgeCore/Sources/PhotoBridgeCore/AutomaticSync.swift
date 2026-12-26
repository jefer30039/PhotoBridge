import BackgroundTasks
import Foundation

/// Turnos para sincronizar sin abrir la app. iOS decide cuándo, casi siempre con el iPhone sin usar.
/// No funcionan en LiveContainer, donde el Info.plist que vale es el suyo.
@MainActor
public enum AutomaticSync: String, CaseIterable {
    /// Mientras carga. Exigir el cargador hace además que iOS no limite el uso del procesador.
    case charging
    /// Sin exigir el cargador. Es opcional porque gasta batería.
    case battery

    private static var registered = Set<AutomaticSync>()
    private static let batteryKey = "syncsOnBattery"

    /// Si el usuario quiere el turno sin cargador.
    public static var usesBattery: Bool {
        get { UserDefaults.standard.bool(forKey: batteryKey) }
        set { UserDefaults.standard.set(newValue, forKey: batteryKey) }
    }

    public var isAvailable: Bool { Self.registered.contains(self) }

    private var isWanted: Bool { self == .charging || Self.usesBattery }

    private var identifier: String? {
        guard let id = Bundle.main.bundleIdentifier.map({ "\($0).\(rawValue)" }),
              Capabilities.permittedTasks.contains(id) else { return nil }
        return id
    }

    /// Hay que llamarla antes de que la app termine de arrancar. `run` recibe la sesión ya abierta.
    public static func register(run: @escaping @MainActor @Sendable (any RunSession) -> Void) {
        for turn in allCases {
            guard let identifier = turn.identifier, !turn.isAvailable else { continue }
            let name = turn == .charging ? "processing" : "processing.\(turn.rawValue)"
            let accepted = CrashGuard(name: name).run { turn.registerHandler(identifier, run: run) } ?? false
            if accepted { registered.insert(turn) }
        }
    }

    /// Pide el próximo turno. `false` si iOS no lo permite (por ejemplo, con la actualización en
    /// segundo plano desactivada en Ajustes) o si el usuario no lo quiere.
    @discardableResult
    public func schedule() -> Bool {
        guard isAvailable, isWanted, let identifier else { return false }
        let request = BGProcessingTaskRequest(identifier: identifier)
        request.requiresExternalPower = self == .charging
        request.requiresNetworkConnectivity = true
        request.earliestBeginDate = Date(timeIntervalSinceNow: (self == .charging ? 1 : 3) * 60 * 60)
        do {
            try BGTaskScheduler.shared.submit(request)
            return true
        } catch {
            return false
        }
    }

    public func cancel() {
        guard isAvailable, let identifier else { return }
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: identifier)
    }

    // Fuera del actor principal: el sistema llama a este cierre desde una cola propia.
    private nonisolated func registerHandler(
        _ identifier: String, run: @escaping @MainActor @Sendable (any RunSession) -> Void
    ) -> Bool {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier, using: nil) { @Sendable task in
            let box = ProcessingBox(task: task)
            Task { @MainActor in
                schedule() // Cada turno pide el siguiente.
                let session = ProcessingSession(box)
                // Pudo desactivarse con el turno ya concedido, y en bajo consumo no se gasta batería.
                if self == .battery, !Self.usesBattery || ProcessInfo.processInfo.isLowPowerModeEnabled {
                    session.finish(success: true)
                } else {
                    run(session)
                }
            }
        }
    }
}

/// `BGTask` no es `Sendable`, pero admite que se use desde otra cola.
private struct ProcessingBox: @unchecked Sendable {
    let task: BGTask
}

@MainActor
private final class ProcessingSession: RunSession {
    let continuesInBackground = true
    private let task: BGTask
    private var finished = false

    init(_ box: ProcessingBox) {
        task = box.task
    }

    func onExpire(_ action: @escaping @MainActor @Sendable () -> Void) {
        task.expirationHandler = { @Sendable in Task { @MainActor in action() } }
    }

    func report(_ progress: SyncProgress) {}

    func finish(success: Bool) {
        guard !finished else { return }
        finished = true
        task.setTaskCompleted(success: success)
    }
}
