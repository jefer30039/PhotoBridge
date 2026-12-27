import CryptoKit
import Foundation

public protocol TabletAPI: Sendable {
    func status() async throws -> TabletStatus
    func missing(_ keys: [String]) async throws -> Set<String>
    /// `false` si la tablet ya tenía ese contenido y no hizo falta enviarlo.
    func upload(
        _ file: ExportedFile, as resource: LibraryResource,
        onProgress: @escaping @Sendable (Double) -> Void
    ) async throws -> Bool
    /// Los archivos vigentes de estos assets. La tablet quita sus otras versiones si ya los tiene todos.
    func setCurrent(_ keys: [String]) async throws
    /// Los que recibió, y si siguen en su galería.
    func check(_ keys: [String]) async throws -> [CheckedFile]
}

public struct TabletAddress: Codable, Sendable, Hashable {
    public static let defaultPort = 8765

    public var host: String
    public var port: Int

    public init(host: String, port: Int = TabletAddress.defaultPort) {
        self.host = host
        self.port = port
    }

    /// Acepta «192.168.1.20» y «192.168.1.20:8765».
    public init?(_ text: String) {
        let parts = text.trimmingCharacters(in: .whitespaces).split(separator: ":", omittingEmptySubsequences: false)
        guard let host = parts.first, !host.isEmpty, parts.count <= 2,
              host.allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "." || $0 == "-") })
        else { return nil }
        if parts.count == 2 {
            guard let port = Int(parts[1]), (1...65535).contains(port) else { return nil }
            self.init(host: String(host), port: port)
        } else {
            self.init(host: String(host))
        }
    }

    var baseURL: URL {
        var components = URLComponents()
        components.scheme = "http"
        components.host = host
        components.port = port
        components.path = "/v1"
        return components.url!
    }
}

public struct PairResult: Decodable, Sendable {
    public let token: String
    public let serverId: String
    public let name: String
}

public struct TabletClient: TabletAPI {
    private let address: TabletAddress
    private let token: String
    private let session: URLSession
    /// Lo más grande va por partes: si se corta, se sigue desde la última.
    static let partSize = 16 << 20

    /// - Parameter usesCellular: si no, falla antes que gastar datos móviles.
    public init(address: TabletAddress, token: String, timeout: TimeInterval = 30, usesCellular: Bool = true) {
        self.init(address: address, token: token, session: Self.session(timeout: timeout, usesCellular: usesCellular))
    }

    init(address: TabletAddress, token: String, session: URLSession) {
        self.address = address
        self.token = token
        self.session = session
    }

    private static func session(timeout: TimeInterval, usesCellular: Bool = true) -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = timeout
        configuration.waitsForConnectivity = false
        configuration.allowsExpensiveNetworkAccess = usesCellular
        return URLSession(configuration: configuration)
    }

    /// Si en esa dirección está la tablet. En otra red la misma IP puede ser de cualquiera, así que
    /// tiene que demostrar que conoce el token antes de recibirlo.
    static func isTablet(
        _ serverId: String, at address: TabletAddress, token: String, timeout: TimeInterval = 4
    ) async throws -> Bool {
        struct Body: Encodable { let nonce: String }
        struct Reply: Decodable { let serverId: String; let proofs: [String] }
        let nonce = UUID().uuidString + UUID().uuidString
        var request = URLRequest(url: address.baseURL.appending(path: "hello"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(Body(nonce: nonce))
        let session = session(timeout: timeout)
        defer { session.finishTasksAndInvalidate() }
        let data: Data, response: URLResponse
        do {
            (data, response) = try await session.data(for: request)
        } catch {
            try Task.checkCancellation()
            return false
        }
        if (response as? HTTPURLResponse)?.statusCode == 404 { throw SyncError.tabletOutdated }
        guard let reply = try? JSONDecoder().decode(Reply.self, from: data), reply.serverId == serverId else { return false }
        guard reply.proofs.contains(proof(of: token, nonce: nonce)) else { throw SyncError.unauthorized }
        return true
    }

    /// La tablet solo guarda el hash del token, y con él calcula lo mismo.
    static func proof(of token: String, nonce: String) -> String {
        func hex(_ bytes: some Sequence<UInt8>) -> String { bytes.map { String(format: "%02x", $0) }.joined() }
        let key = SymmetricKey(data: Data(hex(SHA256.hash(data: Data(token.utf8))).utf8))
        return hex(HMAC<SHA256>.authenticationCode(for: Data(nonce.utf8), using: key))
    }

    public static func pair(with address: TabletAddress, code: String, device: String) async throws -> PairResult {
        struct Body: Encodable { let code: String; let device: String }
        var request = URLRequest(url: address.baseURL.appending(path: "pair"))
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(Body(code: code, device: device))
        let session = session(timeout: 10)
        defer { session.finishTasksAndInvalidate() }
        let (data, response) = try await reachable { try await session.data(for: request) }
        if (response as? HTTPURLResponse)?.statusCode == 403 { throw SyncError.wrongCode }
        try check(response)
        return try JSONDecoder().decode(PairResult.self, from: data)
    }

    public func status() async throws -> TabletStatus {
        try await send(request("status"))
    }

    public func missing(_ keys: [String]) async throws -> Set<String> {
        struct Body: Encodable { let keys: [String] }
        struct Reply: Decodable { let missing: [String] }
        var request = request("missing")
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(Body(keys: keys))
        let reply: Reply = try await send(request)
        return Set(reply.missing)
    }

    public func setCurrent(_ keys: [String]) async throws {
        struct Body: Encodable { let keys: [String] }
        struct Reply: Decodable { let retired: Int }
        var request = request("current")
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(Body(keys: keys))
        let _: Reply = try await send(request)
    }

    public func check(_ keys: [String]) async throws -> [CheckedFile] {
        struct Body: Encodable { let keys: [String] }
        struct Reply: Decodable { let files: [CheckedFile] }
        var request = request("check")
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(Body(keys: keys))
        let reply: Reply = try await send(request)
        return reply.files
    }

    public func upload(
        _ file: ExportedFile, as resource: LibraryResource,
        onProgress: @escaping @Sendable (Double) -> Void
    ) async throws -> Bool {
        let begun = try await begin(resource.key, sha256: file.sha256)
        if begun.stored { return false }
        let request = uploadRequest(for: file, as: resource)
        guard file.size > Self.partSize else {
            let (_, response) = try await Self.reachable {
                try await session.upload(for: request, fromFile: file.url, delegate: UploadObserver(onProgress))
            }
            try Self.check(response)
            return true
        }

        let handle = try FileHandle(forReadingFrom: file.url)
        defer { try? handle.close() }
        var offset = begun.offset ?? 0
        // Al menos una vez: puede haber llegado todo y faltar que la tablet lo dé por bueno.
        repeat {
            try Task.checkCancellation()
            try handle.seek(toOffset: UInt64(offset))
            let part = try handle.read(upToCount: Self.partSize) ?? Data()
            var request = request
            request.setValue(String(offset), forHTTPHeaderField: "X-Offset")
            request.setValue(String(file.size), forHTTPHeaderField: "X-Size")
            let from = Double(offset) / Double(file.size), share = Double(part.count) / Double(file.size)
            let upload = request
            let (_, response) = try await Self.reachable {
                try await session.upload(for: upload, from: part, delegate: UploadObserver { onProgress(from + $0 * share) })
            }
            try Self.check(response)
            offset += Int64(part.count)
        } while offset < file.size
        return true
    }

    private struct Begun: Decodable {
        let stored: Bool
        let offset: Int64?
    }

    private func begin(_ key: String, sha256: String) async throws -> Begun {
        struct Body: Encodable { let key: String; let sha256: String }
        var request = request("begin")
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.httpBody = try JSONEncoder().encode(Body(key: key, sha256: sha256))
        request.timeoutInterval = 120 // Puede tener que releer varios GB que llegaron antes.
        return try await send(request)
    }

    private func uploadRequest(for file: ExportedFile, as resource: LibraryResource) -> URLRequest {
        var request = request("files/" + Self.encode(key: resource.key))
        request.httpMethod = "PUT"
        request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        request.setValue(file.sha256, forHTTPHeaderField: "X-Sha256")
        request.setValue(Self.encode(filename: resource.filename), forHTTPHeaderField: "X-Filename")
        if let createdAt = resource.createdAt {
            let millis = Int64(createdAt.timeIntervalSince1970 * 1000)
            request.setValue(String(millis), forHTTPHeaderField: "X-Created")
        }
        if resource.isScreenshot { request.setValue("screenshot", forHTTPHeaderField: "X-Kind") }
        return request
    }

    private func request(_ path: String) -> URLRequest {
        var request = URLRequest(url: address.baseURL.appending(path: path))
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        return request
    }

    private func send<Reply: Decodable>(_ request: URLRequest) async throws -> Reply {
        let (data, response) = try await Self.reachable { try await session.data(for: request) }
        try Self.check(response)
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .millisecondsSince1970
        return try decoder.decode(Reply.self, from: data)
    }

    /// Unifica los errores de red. Cancelar no es un fallo de red.
    private static func reachable<T>(_ body: () async throws -> T) async throws -> T {
        do {
            return try await body()
        } catch let error as URLError {
            if error.code == .cancelled { throw CancellationError() }
            throw SyncError.tabletUnreachable
        }
    }

    private static func check(_ response: URLResponse) throws {
        switch (response as? HTTPURLResponse)?.statusCode ?? 0 {
        case 200..<300: return
        case 401: throw SyncError.unauthorized
        case 409: throw SyncError.corrupted
        case 507: throw SyncError.tabletFull
        case let status: throw SyncError.server(status)
        }
    }

    /// base64url sin relleno: la clave lleva «/» y no puede ir tal cual en la ruta.
    static func encode(key: String) -> String {
        Data(key.utf8).base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func encode(filename: String) -> String {
        let plain = CharacterSet(charactersIn: "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._")
        return filename.addingPercentEncoding(withAllowedCharacters: plain) ?? "archivo"
    }
}

private final class UploadObserver: NSObject, URLSessionTaskDelegate {
    private let onProgress: @Sendable (Double) -> Void

    init(_ onProgress: @escaping @Sendable (Double) -> Void) {
        self.onProgress = onProgress
    }

    func urlSession(
        _ session: URLSession, task: URLSessionTask, didSendBodyData bytesSent: Int64,
        totalBytesSent: Int64, totalBytesExpectedToSend: Int64
    ) {
        guard totalBytesExpectedToSend > 0 else { return }
        onProgress(Double(totalBytesSent) / Double(totalBytesExpectedToSend))
    }
}
