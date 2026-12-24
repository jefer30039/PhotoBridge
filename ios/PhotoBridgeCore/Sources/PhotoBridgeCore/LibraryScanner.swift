import Foundation
import Photos

public struct LibraryScan: Sendable {
    public let assetIDs: [String]
    /// Marca desde la que preguntar la próxima vez.
    public let token: Data?
    /// `true` si se listó la fototeca entera y no solo los cambios.
    public let isFull: Bool

    public init(assetIDs: [String], token: Data?, isFull: Bool) {
        self.assetIDs = assetIDs
        self.token = token
        self.isFull = isFull
    }
}

public protocol LibraryScanning: Sendable {
    func scan(since token: Data?) throws -> LibraryScan
    func resources(of assetIDs: [String]) -> [LibraryResource]
}

public struct LibraryScanner: LibraryScanning {
    public init() {}

    public func scan(since tokenData: Data?) throws -> LibraryScan {
        let library = PHPhotoLibrary.shared()
        // Se toma antes de listar: lo que cambie mientras tanto saldrá en la próxima revisión.
        let token = try NSKeyedArchiver.archivedData(
            withRootObject: library.currentChangeToken, requiringSecureCoding: true)
        if let tokenData, let changed = changedAssets(since: tokenData, in: library) {
            return LibraryScan(assetIDs: changed, token: token, isFull: false)
        }
        return LibraryScan(assetIDs: allAssets(), token: token, isFull: true)
    }

    /// `nil` si el token ya no sirve (caduca) y hay que listar todo.
    private func changedAssets(since tokenData: Data, in library: PHPhotoLibrary) -> [String]? {
        guard let token = try? NSKeyedUnarchiver.unarchivedObject(
            ofClass: PHPersistentChangeToken.self, from: tokenData) else { return nil }
        do {
            var changed = Set<String>()
            for change in try library.fetchPersistentChanges(since: token) {
                let details = try change.changeDetails(for: PHObjectType.asset)
                changed.formUnion(details.insertedLocalIdentifiers)
                changed.formUnion(details.updatedLocalIdentifiers)
                changed.subtract(details.deletedLocalIdentifiers)
            }
            return Array(changed)
        } catch {
            return nil
        }
    }

    private func allAssets() -> [String] {
        let options = PHFetchOptions()
        options.includeAssetSourceTypes = [.typeUserLibrary]
        // Lo más nuevo primero: es lo que más interesa si la primera sincronización se corta.
        options.sortDescriptors = [NSSortDescriptor(key: "creationDate", ascending: false)]
        var ids: [String] = []
        PHAsset.fetchAssets(with: options).enumerateObjects { asset, _, _ in
            ids.append(asset.localIdentifier)
        }
        return ids
    }

    public func resources(of assetIDs: [String]) -> [LibraryResource] {
        var byAsset: [String: [LibraryResource]] = [:]
        PHAsset.fetchAssets(withLocalIdentifiers: assetIDs, options: nil).enumerateObjects { asset, _, _ in
            byAsset[asset.localIdentifier] = Self.originals(of: asset).map {
                LibraryResource(
                    assetID: asset.localIdentifier, filename: $0.originalFilename, createdAt: asset.creationDate)
            }
        }
        return assetIDs.flatMap { byAsset[$0] ?? [] }
    }

    /// Los originales: foto, video, el video de una Live Photo y el RAW. Las versiones editadas no.
    static func originals(of asset: PHAsset) -> [PHAssetResource] {
        var names = Set<String>()
        return PHAssetResource.assetResources(for: asset).filter {
            [.photo, .video, .pairedVideo, .alternatePhoto].contains($0.type)
                && names.insert($0.originalFilename).inserted
        }
    }
}
