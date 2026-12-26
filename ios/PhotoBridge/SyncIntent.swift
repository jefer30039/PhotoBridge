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
    @MainActor
    func perform() async throws -> some IntentResult & ReturnsValue<String> {
        progress.totalUnitCount = 1000
        progress.localizedDescription = "Enviando fotos"
        if #available(iOS 27, *) {
            return .result(value: try await performBackgroundTask { @MainActor in await sync(limit: nil) })
        }
        // iOS corta a los 30 segundos: se para antes, para que quede anotado.
        return .result(value: await sync(limit: .seconds(25)))
    }

    @MainActor
    private func sync(limit: Duration?) async -> String {
        await SyncController.shared.syncFromShortcut(limit: limit) { [progress] current in
            progress.completedUnitCount = Int64(current.fraction * 1000)
            progress.localizedAdditionalDescription = "\(current.checkedAssets) de \(current.totalAssets)"
        }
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
    let continuesInBackground = true
    private let onProgress: @MainActor (SyncProgress) -> Void
    private var expireAction: (@MainActor @Sendable () -> Void)?
    private var expired = false

    init(onProgress: @escaping @MainActor (SyncProgress) -> Void) {
        self.onProgress = onProgress
    }

    /// Puede cortarse antes de que la sincronización haya dicho cómo pararla.
    func onExpire(_ action: @escaping @MainActor @Sendable () -> Void) {
        expireAction = action
        if expired { action() }
    }

    func expire() {
        expired = true
        expireAction?()
    }

    func report(_ progress: SyncProgress) { onProgress(progress) }

    func finish(success: Bool) {}
}
