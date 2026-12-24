import BackgroundTasks
import Foundation

/// Sincroniza sin abrir la app cuando iOS lo decide: con el iPhone cargando, sin usar y con red.
/// No funciona en LiveContainer, donde el Info.plist que vale es el suyo.
@MainActor
public enum ChargingSync {
    private static var isRegistered = false

    private static var identifier: String? {
        guard let id = Bundle.main.bundleIdentifier.map({ $0 + ".charging" }),
              Capabilities.permittedTasks.contains(id) else { return nil }
        return id
    }

    /// Hay que llamarla antes de que la app termine de arrancar. `run` recibe la sesión ya abierta.
    public static func register(run: @escaping @MainActor @Sendable (any RunSession) -> Void) {
        guard let identifier, !isRegistered else { return }
        isRegistered = CrashGuard(name: "processing").run { registerHandler(identifier, run: run) } ?? false
    }

    /// Pide el próximo turno. `false` si iOS no lo permite (por ejemplo, con la actualización en
    /// segundo plano desactivada en Ajustes).
    @discardableResult
    public static func schedule() -> Bool {
        guard isRegistered, let identifier else { return false }
        let request = BGProcessingTaskRequest(identifier: identifier)
        request.requiresExternalPower = true
        request.requiresNetworkConnectivity = true
        request.earliestBeginDate = Date(timeIntervalSinceNow: 60 * 60)
        do {
            try BGTaskScheduler.shared.submit(request)
            return true
        } catch {
            return false
        }
    }

    // Fuera del actor principal: el sistema llama a este cierre desde una cola propia.
    private nonisolated static func registerHandler(
        _ identifier: String, run: @escaping @MainActor @Sendable (any RunSession) -> Void
    ) -> Bool {
        BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier, using: nil) { @Sendable task in
            let box = ProcessingBox(task: task)
            Task { @MainActor in
                schedule() // Cada turno pide el siguiente.
                run(ProcessingSession(box))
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
