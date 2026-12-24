import Foundation

/// Un archivo de la fototeca. Una Live Photo son dos: la imagen y el video.
public struct LibraryResource: Sendable, Hashable {
    /// `localIdentifier` del asset + "/" + nombre del recurso. Identifica el archivo en la tablet.
    public let key: String
    public let assetID: String
    public let filename: String
    public let createdAt: Date?

    public init(assetID: String, filename: String, createdAt: Date?) {
        self.key = assetID + "/" + filename
        self.assetID = assetID
        self.filename = filename
        self.createdAt = createdAt
    }
}

/// Un archivo ya copiado a disco, listo para enviar.
public struct ExportedFile: Sendable {
    public let url: URL
    public let sha256: String
    public let size: Int64

    public init(url: URL, sha256: String, size: Int64) {
        self.url = url
        self.sha256 = sha256
        self.size = size
    }
}

public struct TabletStatus: Codable, Sendable, Equatable {
    public let version: Int
    public let serverId: String
    public let name: String
    public let freeBytes: Int64
    public let received: Int

    public init(version: Int, serverId: String, name: String, freeBytes: Int64, received: Int) {
        self.version = version
        self.serverId = serverId
        self.name = name
        self.freeBytes = freeBytes
        self.received = received
    }
}

public struct SyncProgress: Sendable, Equatable {
    public var totalAssets = 0
    public var checkedAssets = 0
    public var sentFiles = 0
    public var failedFiles = 0
    public var currentFile: String?
    /// Avance del archivo actual, de 0 a 1.
    public var currentFraction = 0.0

    public init() {}

    public var fraction: Double {
        guard totalAssets > 0 else { return 0 }
        return min(1, (Double(checkedAssets) + currentFraction) / Double(totalAssets))
    }
}

public enum SyncError: Error, Equatable {
    case photosDenied
    case tabletUnreachable
    case unauthorized
    case tabletFull
    case wrongCode
    /// El hash que calculó la tablet no coincide con el del iPhone.
    case corrupted
    case server(Int)
}

extension SyncError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .photosDenied: "PhotoBridge no tiene permiso para ver tus fotos."
        case .tabletUnreachable: "No se encuentra la tablet. Revisa que esté en el mismo Wi-Fi y con «Recibir fotos» encendido."
        case .unauthorized: "La tablet ya no reconoce este iPhone. Vuelve a conectarla."
        case .tabletFull: "La tablet no tiene espacio."
        case .wrongCode: "El código no coincide. Mira el que muestra la tablet ahora."
        case .corrupted: "El archivo llegó dañado."
        case .server(let status): "La tablet respondió con un error (\(status))."
        }
    }
}
