import CryptoKit
import Foundation
import Photos

public protocol ResourceExporting: Sendable {
    func export(_ resource: LibraryResource) async throws -> ExportedFile
}

/// Copia el archivo tal como lo guarda el iPhone a uno temporal y calcula su SHA-256 en el camino.
public struct Exporter: ResourceExporting {
    private let directory = FileManager.default.temporaryDirectory.appending(path: "export")

    public init() {
        // Restos de una sincronización que el sistema cortó.
        try? FileManager.default.removeItem(at: directory)
    }

    public func export(_ resource: LibraryResource) async throws -> ExportedFile {
        guard
            let asset = PHAsset.fetchAssets(withLocalIdentifiers: [resource.assetID], options: nil).firstObject,
            // Si se editó después de listarla, ya no aparece y se vuelve a revisar en la próxima.
            let source = (LibraryScanner.files(of: asset, asSeen: true) + LibraryScanner.files(of: asset, asSeen: false))
                .first(where: { $0.resource.key == resource.key })?.source
        else { throw CocoaError(.fileNoSuchFile) }

        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        let url = directory.appending(path: UUID().uuidString)
        let writer = try HashingWriter(url: url)
        do {
            try await copy(source, to: writer)
            return try writer.finish()
        } catch {
            writer.abandon()
            throw error
        }
    }

    private func copy(_ source: PHAssetResource, to writer: HashingWriter) async throws {
        let options = PHAssetResourceRequestOptions()
        options.isNetworkAccessAllowed = true // El original puede estar solo en iCloud.
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
                let request = PHAssetResourceManager.default().requestData(
                    for: source, options: options,
                    dataReceivedHandler: { writer.write($0) },
                    completionHandler: { error in
                        if let error { continuation.resume(throwing: error) } else { continuation.resume() }
                    })
                writer.onCancel { PHAssetResourceManager.default().cancelDataRequest(request) }
            }
        } onCancel: {
            writer.cancel()
        }
        try Task.checkCancellation()
    }
}

/// PhotoKit entrega los datos en una cola suya, de ahí el cerrojo.
private final class HashingWriter: @unchecked Sendable {
    private let lock = NSLock()
    private let url: URL
    private let handle: FileHandle
    private var hasher = SHA256()
    private var size: Int64 = 0
    private var failure: (any Error)?
    private var cancelled = false
    private var cancelRequest: (@Sendable () -> Void)?

    init(url: URL) throws {
        self.url = url
        try Data().write(to: url)
        handle = try FileHandle(forWritingTo: url)
    }

    func write(_ data: Data) {
        lock.withLock {
            guard failure == nil else { return }
            do {
                try handle.write(contentsOf: data)
                hasher.update(data: data)
                size += Int64(data.count)
            } catch {
                failure = error
            }
        }
    }

    /// La cancelación puede llegar antes de que exista la petición que hay que cancelar.
    func onCancel(_ action: @escaping @Sendable () -> Void) {
        let runNow = lock.withLock {
            cancelRequest = action
            return cancelled
        }
        if runNow { action() }
    }

    func cancel() {
        let action = lock.withLock {
            cancelled = true
            return cancelRequest
        }
        action?()
    }

    func finish() throws -> ExportedFile {
        try lock.withLock {
            if let failure { throw failure }
            try handle.close()
            let hash = hasher.finalize().map { String(format: "%02x", $0) }.joined()
            return ExportedFile(url: url, sha256: hash, size: size)
        }
    }

    func abandon() {
        lock.withLock {
            try? handle.close()
            try? FileManager.default.removeItem(at: url)
        }
    }
}
