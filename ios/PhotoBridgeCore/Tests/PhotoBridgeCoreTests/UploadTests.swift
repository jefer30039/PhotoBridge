import Foundation
import Synchronization
import Testing
@testable import PhotoBridgeCore

@Suite(.serialized)
struct UploadTests {
    static let part = Int64(TabletClient.partSize)

    /// Un archivo de dos partes y media.
    func upload() async throws -> Bool {
        let url = URL.temporaryDirectory.appending(path: UUID().uuidString)
        let size = Self.part * 5 / 2
        try Data(count: Int(size)).write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [StubTablet.self]
        let client = TabletClient(
            address: TabletAddress(host: "tablet"), token: "token", session: URLSession(configuration: configuration))
        return try await client.upload(
            ExportedFile(url: url, sha256: "abc", size: size),
            as: LibraryResource(assetID: "a", filename: "1.MOV", createdAt: nil)) { _ in }
    }

    @Test func sendsLargeFilesInParts() async throws {
        StubTablet.reset(.init(size: Self.part * 5 / 2))
        #expect(try await upload())
        #expect(StubTablet.offsets == [0, Self.part, Self.part * 2])
    }

    @Test func continuesWhereItStopped() async throws {
        StubTablet.reset(.init(size: Self.part * 5 / 2, failsAt: Self.part))
        await #expect(throws: SyncError.tabletUnreachable) { try await upload() }
        #expect(try await upload())
        #expect(StubTablet.offsets == [0, Self.part, Self.part, Self.part * 2])
    }

    @Test func finishesWhatArrivedWhole() async throws {
        StubTablet.reset(.init(size: Self.part * 5 / 2, offset: Self.part * 5 / 2))
        #expect(try await upload())
        #expect(StubTablet.offsets == [Self.part * 5 / 2])
    }

    @Test func doesNotSendWhatTheTabletHas() async throws {
        StubTablet.reset(.init(size: Self.part * 5 / 2, stored: true))
        #expect(try await !upload())
        #expect(StubTablet.offsets.isEmpty)
    }
}

/// Contesta como la tablet, sin red.
private final class StubTablet: URLProtocol {
    struct Behavior {
        let size: Int64
        var offset: Int64 = 0
        /// Corta la conexión una vez al llegar aquí.
        var failsAt: Int64?
        var stored = false
        var offsets: [Int64] = []
    }

    private static let behavior = Mutex(Behavior(size: 0))
    static var offsets: [Int64] { behavior.withLock { $0.offsets } }
    static func reset(_ new: Behavior) { behavior.withLock { $0 = new } }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        let path = request.url?.path() ?? ""
        let sent = request.value(forHTTPHeaderField: "X-Offset").flatMap(Int64.init)
        let answer: (status: Int, body: String)? = Self.behavior.withLock { behavior in
            if path.hasSuffix("/begin") { return (200, #"{"stored":\#(behavior.stored),"offset":\#(behavior.offset)}"#) }
            guard let sent else { return (400, "") }
            behavior.offsets.append(sent)
            if behavior.failsAt == sent {
                behavior.failsAt = nil
                return nil
            }
            guard sent == behavior.offset else { return (416, "") }
            behavior.offset = min(behavior.size, sent + UploadTests.part)
            return (behavior.offset == behavior.size ? 201 : 202, #"{"offset":\#(behavior.offset)}"#)
        }
        guard let answer else {
            client?.urlProtocol(self, didFailWithError: URLError(.networkConnectionLost))
            return
        }
        let response = HTTPURLResponse(url: request.url!, statusCode: answer.status, httpVersion: nil, headerFields: nil)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(answer.body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
}
