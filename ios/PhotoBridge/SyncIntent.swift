import AppIntents
import PhotoBridgeCore

/// La acción «Sincronizar fotos» de Atajos. Sirve para automatizarla: al conectar el cargador, al
/// llegar al Wi-Fi de casa, a una hora…
struct SyncIntent: AppIntent, ProgressReportingIntent {
    static let title: LocalizedStringResource = "Sincronizar fotos"
    static let description = IntentDescription("Envía a la tablet las fotos y videos nuevos, sin abrir la app.")
    /// También con el iPhone bloqueado.
    static let authenticationPolicy = IntentAuthenticationPolicy.alwaysAllowed

    /// No falla si la tablet no está: una automatización avisaría cada vez que se llega a casa con
    /// ella apagada. El resultado se devuelve como texto y queda anotado en la app.
    func perform() async throws -> some IntentResult & ReturnsValue<String> {
        if #available(iOS 27, *) {
            return .result(value: await SyncController.shared.syncFromShortcut { session, work in
                // iOS muestra una tarjeta con el progreso desde aquí hasta que termina.
                try await performBackgroundTask {
                    progress.totalUnitCount = 1000
                    progress.localizedDescription = "Enviando fotos"
                    await session.extend { [progress] current in
                        progress.completedUnitCount = Int64(current.fraction * 1000)
                        progress.localizedAdditionalDescription = "\(current.checkedAssets) de \(current.totalAssets)"
                    }
                    await session.wait(for: work)
                }
            })
        }
        return .result(value: await SyncController.shared.syncFromShortcut(moreTime: nil))
    }
}

@available(iOS 27, *)
extension SyncIntent: LongRunningIntent {}

struct PhotoBridgeShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: SyncIntent(),
            phrases: ["Sincronizar fotos con \(.applicationName)"],
            shortTitle: "Sincronizar fotos",
            systemImageName: "photo.on.rectangle.angled")
    }
}

/// Cuánto dura lo decide Atajos, no la app.
@MainActor
final class ShortcutSession: RunSession {
    /// Pide más tiempo a iOS, llama a `extend` si se lo da y espera al envío.
    typealias MoreTime = @Sendable (ShortcutSession, Task<Void, Never>) async throws -> Void

    let continuesInBackground = true
    private var onProgress: (@MainActor (SyncProgress) -> Void)?
    private var expireAction: (@MainActor @Sendable () -> Void)?
    private var expired = false
    private var finished = false
    private var sending = false
    private var deadline: Task<Void, any Error>?

    /// iOS corta a los 30 segundos: se para antes, para que quede anotado.
    init() {
        deadline = Task { [weak self] in
            try await Task.sleep(for: .seconds(25))
            self?.expire()
        }
    }

    /// `false` si acaba sin nada que enviar. Si a los 15 segundos no se sabe, `true`: todavía hay
    /// margen para pedir más tiempo. No encontrar la tablet tarda unos 9.
    func needsMoreTime() async -> Bool {
        let limit = ContinuousClock.now + .seconds(15)
        while !finished, !sending, ContinuousClock.now < limit {
            do { try await Task.sleep(for: .milliseconds(100)) } catch { return false }
        }
        return !finished
    }

    func extend(onProgress: @escaping @MainActor (SyncProgress) -> Void) {
        deadline?.cancel()
        self.onProgress = onProgress
    }

    func wait(for work: Task<Void, Never>) async {
        await withTaskCancellationHandler {
            await work.value
        } onCancel: {
            Task { @MainActor in self.expire() }
        }
    }

    /// Puede cortarse antes de que la sincronización haya dicho cómo pararla.
    func onExpire(_ action: @escaping @MainActor @Sendable () -> Void) {
        expireAction = action
        if expired { action() }
    }

    private func expire() {
        guard !finished else { return }
        expired = true
        expireAction?()
    }

    func report(_ progress: SyncProgress) {
        if progress.currentFile != nil || progress.sentFiles > 0 { sending = true }
        onProgress?(progress)
    }

    func finish(success: Bool) {
        finished = true
        deadline?.cancel()
    }
}
