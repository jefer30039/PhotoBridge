import BackgroundTasks
import UIKit

/// Lo que mantiene viva la sincronización cuando se sale de la app.
@MainActor
public protocol RunSession: AnyObject {
    /// `false`: quedan unos 30 segundos desde que se sale.
    var continuesInBackground: Bool { get }
    /// Se llama si el sistema (o el usuario, desde la Live Activity de iOS) corta el trabajo.
    func onExpire(_ action: @escaping @MainActor @Sendable () -> Void)
    func report(_ progress: SyncProgress)
    func finish(success: Bool)
}

@MainActor
public enum RunSessions {
    /// La mejor sesión disponible cuando la app está abierta.
    public static func begin() async -> any RunSession {
        if let session = await ContinuedSession.begin() { return session }
        return ShortSession()
    }
}

// MARK: - Unos 30 segundos (LiveContainer)

@MainActor
private final class ShortSession: RunSession {
    let continuesInBackground = false
    private var identifier = UIBackgroundTaskIdentifier.invalid
    private var expireAction: (@MainActor @Sendable () -> Void)?

    init() {
        identifier = UIApplication.shared.beginBackgroundTask(withName: "sync") { [weak self] in
            MainActor.assumeIsolated {
                self?.expireAction?()
                self?.finish(success: false)
            }
        }
    }

    func onExpire(_ action: @escaping @MainActor @Sendable () -> Void) { expireAction = action }

    func report(_ progress: SyncProgress) {}

    func finish(success: Bool) {
        guard identifier != .invalid else { return }
        UIApplication.shared.endBackgroundTask(identifier)
        identifier = .invalid
    }
}

// MARK: - BGContinuedProcessingTask (SideStore)

@MainActor
private final class ContinuedSession: RunSession {
    private static let title = "Enviando fotos"

    let continuesInBackground = true
    private let task: BGContinuedProcessingTask
    private var finished = false

    private init(task: BGContinuedProcessingTask) {
        self.task = task
        task.progress.totalUnitCount = 1000
    }

    static func begin() async -> ContinuedSession? {
        guard let prefix = Capabilities.continuedProcessingPrefix else { return nil }
        // Un identificador nuevo cada vez: registrar dos veces el mismo cierra la app.
        let identifier = prefix + UUID().uuidString
        let handoff = Handoff()
        let submitted = CrashGuard(name: "continuedProcessing").run {
            submit(identifier, title: title, handoff: handoff)
        }
        guard submitted == true else { return nil }
        guard let task = await handoff.wait(for: .seconds(3)) else {
            BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: identifier)
            return nil
        }
        return ContinuedSession(task: task.value)
    }

    // Fuera del actor principal: el sistema llama a estos cierres desde una cola propia.
    private nonisolated static func submit(
        _ identifier: String, title: String, handoff: Handoff
    ) -> Bool {
        let registered = BGTaskScheduler.shared.register(forTaskWithIdentifier: identifier, using: nil) { @Sendable task in
            guard let task = task as? BGContinuedProcessingTask else { return task.setTaskCompleted(success: false) }
            handoff.resolve(TaskBox(value: task))
        }
        guard registered else { return false }
        let request = BGContinuedProcessingTaskRequest(identifier: identifier, title: title, subtitle: "Preparando…")
        request.strategy = .fail // O empieza ahora, o se usa la otra sesión.
        do {
            try BGTaskScheduler.shared.submit(request)
            return true
        } catch {
            return false
        }
    }

    func onExpire(_ action: @escaping @MainActor @Sendable () -> Void) {
        task.expirationHandler = { @Sendable in Task { @MainActor in action() } }
    }

    func report(_ progress: SyncProgress) {
        guard !finished else { return }
        task.progress.completedUnitCount = Int64(progress.fraction * 1000)
        task.updateTitle(Self.title, subtitle: "\(progress.checkedAssets) de \(progress.totalAssets)")
    }

    func finish(success: Bool) {
        guard !finished else { return }
        finished = true
        if success { task.progress.completedUnitCount = task.progress.totalUnitCount }
        task.setTaskCompleted(success: success)
    }
}

/// `BGTask` no es `Sendable`, pero admite que se use desde otra cola.
private struct TaskBox: @unchecked Sendable {
    let value: BGContinuedProcessingTask
}

/// Pasa la tarea desde la cola del sistema a quien la espera. Si llega tarde, la cierra.
private final class Handoff: @unchecked Sendable {
    private enum State {
        case idle
        case waiting(CheckedContinuation<TaskBox?, Never>)
        case resolved(TaskBox?)
    }

    private let lock = NSLock()
    private var state = State.idle

    func resolve(_ box: TaskBox?) {
        lock.lock()
        switch state {
        case .idle:
            state = .resolved(box)
            lock.unlock()
        case .waiting(let continuation):
            state = .resolved(box)
            lock.unlock()
            continuation.resume(returning: box)
        case .resolved:
            lock.unlock()
            box?.value.setTaskCompleted(success: false)
        }
    }

    func wait(for timeout: Duration) async -> TaskBox? {
        let timer = Task {
            try? await Task.sleep(for: timeout)
            resolve(nil)
        }
        defer { timer.cancel() }
        return await withCheckedContinuation { continuation in
            lock.lock()
            if case .resolved(let box) = state {
                lock.unlock()
                continuation.resume(returning: box)
            } else {
                state = .waiting(continuation)
                lock.unlock()
            }
        }
    }
}
