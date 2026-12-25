import Foundation
import Photos

/// Lo que se puede borrar del iPhone porque la tablet lo recibió.
public struct Removable: Sendable, Equatable {
    public struct Group: Sendable, Equatable {
        public var assetIDs: [String] = []
        public var bytes: Int64 = 0

        public init() {}
    }

    /// Sigue completo en la galería de la tablet.
    public var confirmed = Group()
    /// Llegó, pero ya no está: puede que solo quede en Google Fotos, o en ningún sitio.
    public var unconfirmed = Group()

    public init() {}
}

/// Busca qué fotos se pueden borrar del iPhone. Lo que la tablet nunca recibió no aparece.
public struct SpaceCleaner: Sendable {
    private let scanner: any LibraryScanning
    private let tablet: any TabletAPI
    private let minimumStay: TimeInterval

    /// - Parameter minimumStay: cuánto tiene que llevar en la tablet, para que Google Fotos pueda subirla.
    public init(scanner: any LibraryScanning, tablet: any TabletAPI, minimumStay: TimeInterval = 24 * 60 * 60) {
        self.scanner = scanner
        self.tablet = tablet
        self.minimumStay = minimumStay
    }

    @concurrent
    public func find(takenBefore date: Date, now: Date = .now) async throws -> Removable {
        guard try await tablet.status().checksFiles else { throw SyncError.tabletOutdated }
        var result = Removable()
        var remaining = scanner.removableAssets(takenBefore: date)[...]
        while !remaining.isEmpty {
            try Task.checkCancellation()
            let batch = Array(remaining.prefix(200))
            remaining = remaining.dropFirst(batch.count)
            // Tal como están ahora: si se editó después de enviarla, la tablet no tiene esa versión.
            let resources = Dictionary(grouping: scanner.resources(of: batch, asSeen: true), by: \.assetID)
            let keys = resources.values.joined().map(\.key)
            guard !keys.isEmpty else { continue }
            let received = Dictionary(try await tablet.check(keys).map { ($0.key, $0) }, uniquingKeysWith: { first, _ in first })
            for assetID in batch {
                guard let expected = resources[assetID], !expected.isEmpty else { continue }
                let files = expected.compactMap { received[$0.key] }
                guard files.count == expected.count,
                      files.allSatisfy({ now.timeIntervalSince($0.receivedAt) >= minimumStay }) else { continue }
                let group = files.allSatisfy(\.present) ? \Removable.confirmed : \.unconfirmed
                result[keyPath: group].assetIDs.append(assetID)
                result[keyPath: group].bytes += files.reduce(0) { $0 + $1.size }
            }
        }
        return result
    }

    /// iOS pide confirmación. `false` si el usuario dice que no.
    public static func delete(_ assetIDs: [String]) async throws -> Bool {
        do {
            try await PHPhotoLibrary.shared().performChanges { @Sendable in
                PHAssetChangeRequest.deleteAssets(PHAsset.fetchAssets(withLocalIdentifiers: assetIDs, options: nil))
            }
            return true
        } catch let error as PHPhotosError where error.code == .userCancelled {
            return false
        }
    }
}
