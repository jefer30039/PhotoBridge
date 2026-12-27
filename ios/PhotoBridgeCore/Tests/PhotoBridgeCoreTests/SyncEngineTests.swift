import Foundation
import Photos
import Testing
@testable import PhotoBridgeCore

struct SyncEngineTests {
    let library = FakeLibrary()
    let tablet = FakeTablet()
    let store = MemoryStore()

    func engine(retries: Int = 3, parallel: Int = 3) -> SyncEngine {
        SyncEngine(
            scanner: library, exporter: library, tablet: tablet, store: store,
            retryDelays: Array(repeating: .zero, count: retries), batchSize: 2, parallel: parallel)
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
        await #expect(throws: SyncError.tabletUnreachable) { try await engine(parallel: 1).run { _ in } }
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

    @Test func tellsWhichVersionIsCurrentOnlyWhenComplete() async throws {
        library.assets = ["a": ["1.HEIC"], "b": ["2.HEIC"]]
        library.editions = ["a": "~pb7", "b": "~pb8"]
        tablet.received = ["a/1.HEIC", "b/2.HEIC"]
        tablet.failures = ["b/2~pb8.HEIC": 100]
        _ = try await engine().run { _ in }
        #expect(tablet.received.contains("a/1~pb7.HEIC"))
        #expect(tablet.current == ["a/1~pb7.HEIC"])
        #expect(store.load().pending == ["b"])
    }

    @Test func sendsSeveralPhotosAtOnceButOneVideo() async throws {
        library.assets = ["a": ["1.HEIC"], "b": ["2.MOV"], "c": ["3.MOV"], "d": ["4.HEIC"], "e": ["5.HEIC"]]
        tablet.delay = .milliseconds(50)
        let engine = SyncEngine(scanner: library, exporter: library, tablet: tablet, store: store, retryDelays: [])
        let seen = Reports()
        let result = try await engine.run { seen.add($0) }
        #expect(result.sentFiles == 5)
        #expect(tablet.mostAtOnce > 1)
        #expect(tablet.mostVideosAtOnce == 1)
        #expect(seen.all.map(\.fraction) == seen.all.map(\.fraction).sorted())
        #expect(seen.all.last?.fraction == 1)
    }

    @Test func whatTheTabletAlreadyHadIsNotCountedAsSent() async throws {
        library.assets = ["a": ["1.HEIC"], "b": ["2.HEIC"]]
        tablet.known = ["a/1.HEIC"]
        let result = try await engine().run { _ in }
        #expect(result.sentFiles == 1)
        #expect(result.checkedAssets == 2)
        #expect(tablet.current.sorted() == ["a/1.HEIC", "b/2.HEIC"])
    }

    @Test func olderTabletGetsOriginals() async throws {
        library.assets = ["a": ["1.HEIC"]]
        library.editions = ["a": "~pb7"]
        tablet.version = 1
        _ = try await engine().run { _ in }
        #expect(tablet.received == ["a/1.HEIC"])
        #expect(tablet.current.isEmpty)
    }
}

struct SpaceCleanerTests {
    let library = FakeLibrary()
    let tablet = FakeTablet()
    let now = Date(timeIntervalSince1970: 1_000_000_000)

    func find() async throws -> Removable {
        try await SpaceCleaner(scanner: library, tablet: tablet).find(takenBefore: now, now: now)
    }

    func receive(_ keys: String..., hoursAgo: Double = 48, present: Bool = true) {
        for key in keys {
            tablet.files[key] = CheckedFile(
                key: key, size: 10, receivedAt: now.addingTimeInterval(-hoursAgo * 3600), present: present)
        }
    }

    @Test func separatesWhatCannotBeConfirmed() async throws {
        library.assets = ["a": ["1.HEIC", "1.MOV"], "b": ["2.HEIC", "2.MOV"], "c": ["3.HEIC"], "d": [], "e": ["5.HEIC", "5.MOV"]]
        receive("a/1.HEIC", "a/1.MOV", "b/2.HEIC", "e/5.HEIC")
        receive("b/2.MOV", present: false) // Falta una mitad.
        let found = try await find()
        #expect(found.confirmed.assetIDs == ["a"])
        #expect(found.confirmed.bytes == 20)
        #expect(found.unconfirmed.assetIDs == ["b"])
        #expect(found.unconfirmed.bytes == 20)
        // Ni «c», que nunca llegó, ni «e», que llegó a medias.
    }

    @Test func waitsUntilGooglePhotosHadTimeToUpload() async throws {
        library.assets = ["a": ["1.HEIC"], "b": ["2.HEIC"]]
        receive("a/1.HEIC", hoursAgo: 23, present: false)
        receive("b/2.HEIC", hoursAgo: 25)
        let found = try await find()
        #expect(found.confirmed.assetIDs == ["b"])
        #expect(found.unconfirmed.assetIDs.isEmpty)
    }

    @Test func editedAfterSendingIsNotOffered() async throws {
        library.assets = ["a": ["1.HEIC"]]
        library.editions = ["a": "~pb7"]
        receive("a/1.HEIC")
        #expect(try await find() == Removable())
        receive("a/1~pb7.HEIC")
        #expect(try await find().confirmed.assetIDs == ["a"])
    }

    @Test func olderTabletCannotConfirm() async {
        tablet.version = 2
        await #expect(throws: SyncError.tabletOutdated) { try await find() }
    }
}

struct FileSelectionTests {
    typealias File = FileSelection.File
    let edited = Date(timeIntervalSince1970: 1735.5)

    @Test func untouchedPhotosAreSentAsTheyAre() {
        let selection = FileSelection(
            candidates: [.init(type: .photo, filename: "IMG_1.HEIC"), .init(type: .pairedVideo, filename: "IMG_1.MOV"),
                         .init(type: .alternatePhoto, filename: "IMG_1.DNG")],
            asSeen: true, isLive: true, editedAt: nil)
        #expect(selection.edition == "")
        #expect(selection.files.map(\.filename) == ["IMG_1.HEIC", "IMG_1.MOV", "IMG_1.DNG"])
    }

    @Test func portraitsAreSentWithTheBlur() {
        let candidates: [FileSelection.Candidate] = [
            .init(type: .photo, filename: "IMG_1.HEIC", fileExtension: "heic"),
            .init(type: .adjustmentData, filename: "Adjustments.plist", fileExtension: "plist"),
            .init(type: .fullSizePhoto, filename: "FullSizeRender.jpeg", fileExtension: "jpeg"),
        ]
        let seen = FileSelection(candidates: candidates, asSeen: true, isLive: false, editedAt: edited)
        #expect(seen.edition == "~pb1735500")
        #expect(seen.files == [File(index: 2, filename: "IMG_1.JPG")])

        let original = FileSelection(candidates: candidates, asSeen: false, isLive: false, editedAt: edited)
        #expect(original.edition == "")
        #expect(original.files == [File(index: 0, filename: "IMG_1.HEIC")])
    }

    @Test func editedLivePhotosKeepTheirMotion() {
        var candidates: [FileSelection.Candidate] = [
            .init(type: .photo, filename: "IMG_1.HEIC"), .init(type: .pairedVideo, filename: "IMG_1.MOV"),
            .init(type: .fullSizePhoto, filename: "FullSizeRender.heic", fileExtension: "heic"),
        ]
        func files(isLive: Bool) -> [File] {
            FileSelection(candidates: candidates, asSeen: true, isLive: isLive, editedAt: edited).files
        }
        #expect(files(isLive: true) == [File(index: 2, filename: "IMG_1.HEIC"), File(index: 1, filename: "IMG_1.MOV")])
        #expect(files(isLive: false) == [File(index: 2, filename: "IMG_1.HEIC")])
        candidates.append(.init(type: .fullSizePairedVideo, filename: "FullSizeRender.mov"))
        #expect(files(isLive: true).last == File(index: 3, filename: "IMG_1.MOV"))
    }

    @Test func editedVideosAreSentAsSeen() {
        let candidates: [FileSelection.Candidate] = [
            .init(type: .video, filename: "IMG_2.MOV", fileExtension: "mov"),
            .init(type: .fullSizeVideo, filename: "FullSizeRender.mp4", fileExtension: "mp4"),
        ]
        let seen = FileSelection(candidates: candidates, asSeen: true, isVideo: true, editedAt: edited)
        #expect(seen.edition == "~pb1735500")
        #expect(seen.files == [File(index: 1, filename: "IMG_2.MP4")])
        let untouched = FileSelection(candidates: [candidates[0]], asSeen: true, isVideo: true, editedAt: nil)
        #expect(untouched.edition == "")
        #expect(untouched.files == [File(index: 0, filename: "IMG_2.MOV")])
    }

    @Test func slowMotionIsAnotherVersionOfTheVideo() {
        var candidates: [FileSelection.Candidate] = [.init(type: .video, filename: "IMG_3.MOV", fileExtension: "mov")]
        let untouched = FileSelection(candidates: candidates, asSeen: true, isVideo: true, isSlow: true, editedAt: nil)
        #expect(untouched.edition == "~pb1")
        #expect(untouched.files == [File(index: 0, filename: "IMG_3.MOV")])
        candidates.append(.init(type: .fullSizeVideo, filename: "FullSizeRender.mov", fileExtension: "mov"))
        let changed = FileSelection(candidates: candidates, asSeen: true, isVideo: true, isSlow: true, editedAt: edited)
        #expect(changed.edition == "~pb17355001")
        #expect(changed.files.map(\.filename) == ["IMG_3.MOV"])
    }

    @Test func editionGoesInTheKeyAndNotInTheName() {
        let resource = LibraryResource(assetID: "A/L0/001", filename: "IMG_1.JPG", edition: "~pb5", createdAt: nil)
        #expect(resource.key == "A/L0/001/IMG_1~pb5.JPG")
        #expect(resource.filename == "IMG_1.JPG")
    }
}

struct EncodingTests {
    @Test func keyIsURLSafe() {
        #expect(TabletClient.encode(key: "AB?>/L0/001/ñ.HEIC") == "QUI_Pi9MMC8wMDEvw7EuSEVJQw")
        #expect(TabletClient.encode(filename: "IMG ñ/1.HEIC") == "IMG%20%C3%B1%2F1.HEIC")
    }

    /// El mismo caso que en las pruebas de Android.
    @Test func provesItKnowsTheToken() {
        #expect(TabletClient.proof(of: "token", nonce: "0123456789abcdef0123456789abcdef")
            == "40378cb95d45883a078fe0e296d697ddab74a4c56ea68321922c09b7ab0b903a")
    }

    @Test func remembersTabletsPairedBefore() throws {
        let old = #"{"serverId":"a","name":"b","address":{"host":"1.2.3.4","port":8765}}"#
        #expect(try JSONDecoder().decode(PairedTablet.self, from: Data(old.utf8)).remote == nil)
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
    var editions: [String: String] = [:]

    func scan(since token: Data?) throws -> LibraryScan {
        LibraryScan(assetIDs: token == nil ? assets.keys.sorted() : [], token: Data([1]), isFull: token == nil)
    }

    func resources(of assetIDs: [String], asSeen: Bool) -> [LibraryResource] {
        assetIDs.flatMap { id in
            (assets[id] ?? []).map {
                LibraryResource(
                    assetID: id, filename: $0, edition: asSeen ? editions[id] ?? "" : "", createdAt: nil,
                    isVideo: assets[id]?.first?.hasSuffix(".MOV") == true)
            }
        }
    }

    func removableAssets(takenBefore date: Date) -> [String] { assets.keys.sorted() }

    func export(_ resource: LibraryResource) async throws -> ExportedFile {
        ExportedFile(url: .temporaryDirectory.appending(path: UUID().uuidString), sha256: "", size: 0)
    }
}

final class FakeTablet: TabletAPI, @unchecked Sendable {
    var version = 3
    var files: [String: CheckedFile] = [:]
    var serverId = "tablet"
    var current: [String] = []
    var received: Set<String> = []
    var failures: [String: Int] = [:]
    var attempts: [String: Int] = [:]
    var offlineAfterFailure = false
    var full = false
    /// Contenido que ya tiene con otra clave.
    var known: Set<String> = []
    var delay = Duration.zero
    private(set) var mostAtOnce = 0
    private(set) var mostVideosAtOnce = 0
    private var sending: [LibraryResource] = []
    private var offline = false
    /// Le llegan varios envíos a la vez.
    private let lock = NSLock()

    func status() async throws -> TabletStatus {
        if lock.withLock({ offline }) { throw SyncError.tabletUnreachable }
        return TabletStatus(version: version, serverId: serverId, name: "", freeBytes: 0, received: 0)
    }

    func missing(_ keys: [String]) async throws -> Set<String> {
        lock.withLock { Set(keys).subtracting(received) }
    }

    func setCurrent(_ keys: [String]) async throws { current += keys }

    func check(_ keys: [String]) async throws -> [CheckedFile] { keys.compactMap { files[$0] } }

    func upload(
        _ file: ExportedFile, as resource: LibraryResource, onProgress: @escaping @Sendable (Double) -> Void
    ) async throws -> Bool {
        lock.withLock {
            sending.append(resource)
            mostAtOnce = max(mostAtOnce, sending.count)
            mostVideosAtOnce = max(mostVideosAtOnce, sending.count(where: \.isVideo))
        }
        defer { lock.withLock { sending.removeAll { $0 == resource } } }
        onProgress(0.5)
        try await Task.sleep(for: delay)
        return try lock.withLock {
            attempts[resource.key, default: 0] += 1
            if full { throw SyncError.tabletFull }
            if let left = failures[resource.key], left > 0 {
                failures[resource.key] = left - 1
                offline = offlineAfterFailure
                throw SyncError.tabletUnreachable
            }
            received.insert(resource.key)
            return !known.contains(resource.key)
        }
    }
}

final class Reports: @unchecked Sendable {
    private let lock = NSLock()
    private var reports: [SyncProgress] = []
    var all: [SyncProgress] { lock.withLock { reports } }
    func add(_ progress: SyncProgress) { lock.withLock { reports.append(progress) } }
}

final class MemoryStore: SyncStateStoring, @unchecked Sendable {
    private var state = SyncState()
    func load() -> SyncState { state }
    func save(_ state: SyncState) { self.state = state }
}
