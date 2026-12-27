import Foundation

/// Un archivo de la fototeca. Una Live Photo son dos: la imagen y el video.
public struct LibraryResource: Sendable, Hashable {
    /// `localIdentifier` del asset + "/" + nombre del archivo, con la marca de la edición si la hay
    /// («IMG_1~pb1735001234567.HEIC»). Identifica el archivo en la tablet, que sabe leer esa marca.
    public let key: String
    public let assetID: String
    public let filename: String
    public let createdAt: Date?
    public let isVideo: Bool
    /// Capturas y grabaciones de pantalla: en la tablet van en su propia carpeta.
    public let isScreenshot: Bool

    public init(
        assetID: String, filename: String, edition: String = "", createdAt: Date?,
        isVideo: Bool = false, isScreenshot: Bool = false
    ) {
        let name = filename as NSString
        let suffix = name.pathExtension.isEmpty ? "" : "." + name.pathExtension
        self.key = assetID + "/" + (edition.isEmpty ? filename : name.deletingPathExtension + edition + suffix)
        self.assetID = assetID
        self.filename = filename
        self.createdAt = createdAt
        self.isVideo = isVideo
        self.isScreenshot = isScreenshot
    }

    /// Lleva la marca de una edición: no es el original.
    var isAsSeen: Bool { !key.hasSuffix("/" + filename) }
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
    /// Desde la versión 2 sabe sustituir una foto por su versión editada. Antes la duplicaría.
    var replacesEditions: Bool { version >= 2 }
    /// Desde la 3 dice qué archivos siguen en su galería.
    var checksFiles: Bool { version >= 3 }
    public let serverId: String
    public let name: String
    public let freeBytes: Int64
    public let received: Int
    /// Su dirección de Tailscale, si lo tiene conectado.
    public let remote: String?

    public init(version: Int, serverId: String, name: String, freeBytes: Int64, received: Int, remote: String? = nil) {
        self.version = version
        self.serverId = serverId
        self.name = name
        self.freeBytes = freeBytes
        self.received = received
        self.remote = remote
    }
}

/// Un archivo que la tablet recibió.
public struct CheckedFile: Codable, Sendable, Equatable {
    public let key: String
    public let size: Int64
    public let receivedAt: Date
    /// Sigue completo en su galería. Si no, no se puede comprobar que exista en algún sitio.
    public let present: Bool

    public init(key: String, size: Int64, receivedAt: Date, present: Bool) {
        self.key = key
        self.size = size
        self.receivedAt = receivedAt
        self.present = present
    }
}

public struct SyncProgress: Sendable, Equatable {
    public var totalAssets = 0
    public var checkedAssets = 0
    public var sentFiles = 0
    public var failedFiles = 0
    public var currentFile: String?
    /// Avance de lo que se está enviando: 1 por cada foto o video.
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
    case tabletOutdated
    /// Se acabó el Wi-Fi en un envío fuera de casa sin permiso para gastar datos.
    case onCellular
    /// El hash que calculó la tablet no coincide con el del iPhone.
    case corrupted
    case server(Int)
}

extension SyncError: LocalizedError {
    public var errorDescription: String? {
        switch self {
        case .photosDenied: "PhotoBridge no tiene permiso para ver tus fotos."
        case .tabletUnreachable: "No se encuentra la tablet. Revisa que esté en el mismo Wi-Fi y con PhotoBridge encendida."
        case .unauthorized: "La tablet ya no reconoce este iPhone. Vuelve a conectarla."
        case .tabletFull: "La tablet no tiene espacio."
        case .wrongCode: "El código no coincide. Mira el que muestra la tablet ahora."
        case .tabletOutdated: "Actualiza PhotoBridge en la tablet: las dos apps tienen que ser de la misma versión."
        case .onCellular: "El iPhone pasó a datos móviles. Sigue cuando haya Wi-Fi."
        case .corrupted: "El archivo llegó dañado."
        case .server(let status): "La tablet respondió con un error (\(status))."
        }
    }
}
