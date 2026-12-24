import Foundation
import Testing
@testable import PhotoBridgeCore

struct SyncEngineTests {
    let library = FakeLibrary()
    let tablet = FakeTablet()
    let store = MemoryStore()

    func engine(retries: Int = 3) -> SyncEngine {
        SyncEngine(
            scanner: library, exporter: library, tablet: tablet, store: store,
            retryDelays: Array(repeating: .zero, count: retries), batchSize: 2)
    }

    @Test func sendsOnlyWhatIsMissing() async throws {
        library.assets = ["a": ["1.HEIC", "1.MOV"], "b": ["2.JPG"], "c": ["3.PNG"]]
        tablet.received = ["b/2.JPG"]
        let result = try await engine().run { _ in }
        #expect(result.sentFiles == 3)
        #expect(result.checkedAssets == 3)
        #expect(tablet.received == ["a/1.HEIC", "a/1.MOV", "b/2.JPG", "c/3.PNG"])
        #expect(store.load().pending.isEmpty)
        #expect(store.load().changeToken != nil)
    }

    @Test func retriesAndRecovers() async throws {
        library.assets = ["a": ["1.HEIC"]]
        tablet.failures = ["a/1.HEIC": 3]
        let result = try await engine().run { _ in }
        #expect(result.sentFiles == 1)
        #expect(tablet.attempts["a/1.HEIC"] == 4)
    }

    @Test func oneBadFileDoesNotStopTheRestAndStaysPending() async throws {
        library.assets = ["a": ["1.HEIC"], "b": ["2.HEIC"], "c": ["3.HEIC"]]
        tablet.failures = ["a/1.HEIC": 100]
        let result = try await engine().run { _ in }
        #expect(result.sentFiles == 2)
        #expect(result.failedFiles == 1)
        #expect(store.load().pending == ["a"])

        // La siguiente revisión no trae cambios, pero lo pendiente se vuelve a intentar.
        tablet.failures = [:]
        #expect(try await engine().run { _ in }.sentFiles == 1)
        #expect(store.load().pending.isEmpty)
    }

    @Test func stopsWhenTheTabletDisappears() async {
        library.assets = ["a": ["1.HEIC"], "b": ["2.HEIC"]]
        tablet.failures = ["a/1.HEIC": 100]
        tablet.offlineAfterFailure = true
        await #expect(throws: SyncError.tabletUnreachable) { try await engine().run { _ in } }
        #expect(tablet.attempts["b/2.HEIC"] == nil)
        #expect(Set(store.load().pending) == ["a", "b"])
    }

    @Test func fullTabletStopsWithoutRetrying() async {
        library.assets = ["a": ["1.HEIC"]]
        tablet.full = true
        await #expect(throws: SyncError.tabletFull) { try await engine().run { _ in } }
        #expect(tablet.attempts["a/1.HEIC"] == 1)
    }

    @Test func anotherTabletStartsOver() async throws {
        library.assets = ["a": ["1.HEIC"]]
        _ = try await engine().run { _ in }
        tablet.serverId = "otra"
        tablet.received = []
        #expect(try await engine().run { _ in }.sentFiles == 1)
    }
}

struct EncodingTests {
    @Test func keyIsURLSafe() {
        #expect(TabletClient.encode(key: "AB?>/L0/001/ñ.HEIC") == "QUI_Pi9MMC8wMDEvw7EuSEVJQw")
        #expect(TabletClient.encode(filename: "IMG ñ/1.HEIC") == "IMG%20%C3%B1%2F1.HEIC")
    }

    @Test func parsesAddresses() {
        #expect(TabletAddress(" 192.168.1.20 ") == TabletAddress(host: "192.168.1.20", port: 8765))
        #expect(TabletAddress("192.168.1.20:9000") == TabletAddress(host: "192.168.1.20", port: 9000))
        #expect(TabletAddress("") == nil)
        #expect(TabletAddress("a b") == nil)
        #expect(TabletAddress("1.2.3.4:99999") == nil)
    }
}

final class FakeLibrary: LibraryScanning, ResourceExporting, @unchecked Sendable {
    var assets: [String: [String]] = [:]

    func scan(since token: Data?) throws -> LibraryScan {
        LibraryScan(assetIDs: token == nil ? assets.keys.sorted() : [], token: Data([1]), isFull: token == nil)
    }

    func resources(of assetIDs: [String]) -> [LibraryResource] {
        assetIDs.flatMap { id in
            (assets[id] ?? []).map { LibraryResource(assetID: id, filename: $0, createdAt: nil) }
        }
    }

    func export(_ resource: LibraryResource) async throws -> ExportedFile {
        ExportedFile(url: .temporaryDirectory.appending(path: UUID().uuidString), sha256: "", size: 0)
    }
}

final class FakeTablet: TabletAPI, @unchecked Sendable {
    var serverId = "tablet"
    var received: Set<String> = []
    var failures: [String: Int] = [:]
    var attempts: [String: Int] = [:]
    var offlineAfterFailure = false
    var full = false
    private var offline = false

    func status() async throws -> TabletStatus {
        if offline { throw SyncError.tabletUnreachable }
        return TabletStatus(version: 1, serverId: serverId, name: "", freeBytes: 0, received: received.count)
    }

    func missing(_ keys: [String]) async throws -> Set<String> {
        Set(keys).subtracting(received)
    }

    func upload(
        _ file: ExportedFile, as resource: LibraryResource, onProgress: @escaping @Sendable (Double) -> Void
    ) async throws {
        attempts[resource.key, default: 0] += 1
        if full { throw SyncError.tabletFull }
        if let left = failures[resource.key], left > 0 {
            failures[resource.key] = left - 1
            offline = offlineAfterFailure
            throw SyncError.tabletUnreachable
        }
        received.insert(resource.key)
    }
}

final class MemoryStore: SyncStateStoring, @unchecked Sendable {
    private var state = SyncState()
    func load() -> SyncState { state }
    func save(_ state: SyncState) { self.state = state }
}
