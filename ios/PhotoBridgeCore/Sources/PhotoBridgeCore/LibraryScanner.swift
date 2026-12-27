import Foundation
import Photos
import UniformTypeIdentifiers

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
    /// - Parameter asSeen: las fotos y los videos editados, como se ven en el iPhone. Si no, el original.
    func resources(of assetIDs: [String], asSeen: Bool) -> [LibraryResource]
    /// Las que se pueden borrar del iPhone por antigüedad. Las favoritas no.
    func removableAssets(takenBefore date: Date) -> [String]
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

    public func removableAssets(takenBefore date: Date) -> [String] {
        let options = PHFetchOptions()
        options.includeAssetSourceTypes = [.typeUserLibrary]
        options.predicate = NSPredicate(format: "creationDate < %@ AND favorite == NO", date as NSDate)
        var ids: [String] = []
        PHAsset.fetchAssets(with: options).enumerateObjects { asset, _, _ in
            // De una ráfaga solo se envía la elegida, y no se sabe si borrarla se lleva las demás.
            if asset.canPerform(.delete), asset.burstIdentifier == nil { ids.append(asset.localIdentifier) }
        }
        return ids
    }

    public func resources(of assetIDs: [String], asSeen: Bool) -> [LibraryResource] {
        var byAsset: [String: [LibraryResource]] = [:]
        PHAsset.fetchAssets(withLocalIdentifiers: assetIDs, options: nil).enumerateObjects { asset, _, _ in
            guard Self.isSent(asset) else { return }
            byAsset[asset.localIdentifier] = Self.files(of: asset, asSeen: asSeen).map(\.resource)
        }
        return assetIDs.flatMap { byAsset[$0] ?? [] }
    }

    /// Lo mismo que sale al listar la fototeca entera. Al preguntar solo por los cambios llegan también
    /// las ocultas, las de álbumes compartidos y todas las de una ráfaga.
    private static func isSent(_ asset: PHAsset) -> Bool {
        let isLeftover = asset.burstIdentifier != nil && !asset.representsBurst && asset.burstSelectionTypes.isEmpty
        return !asset.isHidden && !isLeftover && asset.sourceType.contains(.typeUserLibrary)
    }

    /// Lo que se envía de un asset, con el recurso de PhotoKit de donde sale.
    static func files(of asset: PHAsset, asSeen: Bool) -> [(resource: LibraryResource, source: PHAssetResource)] {
        let sources = PHAssetResource.assetResources(for: asset)
        let selection = FileSelection(
            candidates: sources.map {
                .init(type: $0.type, filename: $0.originalFilename,
                      fileExtension: UTType($0.uniformTypeIdentifier)?.preferredFilenameExtension)
            },
            asSeen: asSeen,
            isVideo: asset.mediaType == .video,
            isLive: asset.mediaSubtypes.contains(.photoLive),
            isSlow: asset.mediaSubtypes.contains(.videoHighFrameRate),
            editedAt: asset.adjustmentTimestamp)
        return selection.files.map {
            (LibraryResource(
                assetID: asset.localIdentifier, filename: $0.filename, edition: selection.edition,
                createdAt: asset.creationDate, isVideo: asset.mediaType == .video,
                isScreenshot: !asset.mediaSubtypes.isDisjoint(with: [.photoScreenshot, .videoScreenRecording])),
             sources[$0.index])
        }
    }
}

/// Qué archivos de un asset se envían y con qué nombre.
struct FileSelection {
    struct Candidate {
        let type: PHAssetResourceType
        let filename: String
        var fileExtension: String?
    }

    struct File: Equatable {
        let index: Int
        let filename: String
    }

    /// Vacía si se envían los originales. Cambia cada vez que se edita la foto.
    let edition: String
    let files: [File]

    init(candidates: [Candidate], asSeen: Bool, isVideo: Bool = false, isLive: Bool = false, isSlow: Bool = false, editedAt: Date?) {
        func first(_ type: PHAssetResourceType) -> Int? { candidates.firstIndex { $0.type == type } }

        let editedMillis = Int64((editedAt?.timeIntervalSince1970 ?? 0) * 1000)
        var chosen: [File]
        if asSeen, isVideo, isSlow, let video = first(.video) ?? first(.fullSizeVideo) {
            // Se escribe entero lento. El «2» del final distingue esta versión de las que se enviaban
            // antes: sin nada lento o, con un «1», solo con el tramo del iPhone.
            edition = "~pb\(editedMillis * 10 + 2)"
            chosen = [File(index: video, filename: (candidates[video].filename as NSString).deletingPathExtension + ".MOV")]
        } else if asSeen, let render = first(isVideo ? .fullSizeVideo : .fullSizePhoto) {
            // Un retrato, o una foto o un video con recortes, filtros o ajustes. iOS llama a todas
            // «FullSizeRender», y pueden ser JPEG aunque el original sea HEIC.
            edition = "~pb\(editedMillis)"
            let original = candidates[first(isVideo ? .video : .photo) ?? render].filename as NSString
            let type = candidates[render].fileExtension?.uppercased() ?? original.pathExtension
            let name = original.deletingPathExtension
            chosen = [File(index: render, filename: "\(name).\(type == "JPEG" ? "JPG" : type)")]
            // Si se le quitó el movimiento, en el iPhone se ve quieta.
            if isLive, let video = first(.fullSizePairedVideo) ?? first(.pairedVideo) {
                chosen.append(File(index: video, filename: name + ".MOV"))
            }
            chosen += candidates.indices.filter { candidates[$0].type == .alternatePhoto }
                .map { File(index: $0, filename: candidates[$0].filename) }
        } else {
            // Foto, video, el video de una Live Photo y el RAW.
            edition = ""
            chosen = candidates.indices
                .filter { [.photo, .video, .pairedVideo, .alternatePhoto].contains(candidates[$0].type) }
                .map { File(index: $0, filename: candidates[$0].filename) }
        }
        var names = Set<String>()
        files = chosen.filter { names.insert($0.filename).inserted }
    }
}
