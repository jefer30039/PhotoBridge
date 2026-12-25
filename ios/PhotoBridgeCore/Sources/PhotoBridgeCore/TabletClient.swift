import Foundation

public protocol TabletAPI: Sendable {
    func status() async throws -> TabletStatus
    func missing(_ keys: [String]) async throws -> Set<String>
    func upload(
        _ file: ExportedFile, as resource: LibraryResource,
        onProgress: @escaping @Sendable (Double) -> Void
    ) async throws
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

    public init(address: TabletAddress, token: String, timeout: TimeInterval = 30) {
        self.address = address
        self.token = token
        self.session = Self.session(timeout: timeout)
    }

    private static func session(timeout: TimeInterval) -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = timeout
        configuration.waitsForConnectivity = false
        return URLSession(configuration: configuration)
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
    ) async throws {
        var request = request("files/" + Self.encode(key: resource.key))
        request.httpMethod = "PUT"
        request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
        request.setValue(file.sha256, forHTTPHeaderField: "X-Sha256")
        request.setValue(Self.encode(filename: resource.filename), forHTTPHeaderField: "X-Filename")
        if let createdAt = resource.createdAt {
            let millis = Int64(createdAt.timeIntervalSince1970 * 1000)
            request.setValue(String(millis), forHTTPHeaderField: "X-Created")
        }
        let upload = request
        let (_, response) = try await Self.reachable {
            try await session.upload(for: upload, fromFile: file.url, delegate: UploadObserver(onProgress))
        }
        try Self.check(response)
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
