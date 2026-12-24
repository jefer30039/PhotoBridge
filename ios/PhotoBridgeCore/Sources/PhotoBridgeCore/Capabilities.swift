import Foundation

/// Qué se puede hacer aquí. Se prueba cada cosa en vez de preguntar si esto es LiveContainer.
enum Capabilities {
    /// Prefijo para las tareas de `BGContinuedProcessingTask`, o `nil` si el Info.plist no lo permite.
    /// SideStore cambia el bundle id al firmar (y con él esta lista), así que no puede ser fijo.
    static var continuedProcessingPrefix: String? {
        guard let bundleID = Bundle.main.bundleIdentifier,
              permittedTasks.contains("\(bundleID).sync.*") else { return nil }
        return "\(bundleID).sync."
    }

    static var permittedTasks: [String] {
        Bundle.main.object(forInfoDictionaryKey: "BGTaskSchedulerPermittedIdentifiers") as? [String] ?? []
    }
}

/// Protege una prueba que quizá cierre la app en vez de fallar (no se sabe qué hace
/// `BGTaskScheduler` dentro de LiveContainer). Si la app murió a mitad, no se repite hasta que
/// cambie la versión de la app o de iOS.
struct CrashGuard {
    let name: String

    private var key: String { "crashGuard." + name }
    private var fingerprint: String {
        let build = Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String ?? ""
        return build + "/" + ProcessInfo.processInfo.operatingSystemVersionString
    }

    /// `nil` si la última vez no terminó.
    func run<T>(_ probe: () -> T) -> T? {
        let defaults = UserDefaults.standard
        guard defaults.string(forKey: key) != fingerprint else { return nil }
        defaults.set(fingerprint, forKey: key)
        defaults.synchronize() // Tiene que estar en disco antes de un posible cierre.
        let result = probe()
        defaults.removeObject(forKey: key)
        return result
    }
}
