import Foundation
import Security

public struct PairedTablet: Codable, Sendable, Equatable {
    public let serverId: String
    public var name: String
    public var address: TabletAddress
    /// Dónde está vista desde otra red (Tailscale). La dice ella misma.
    public var remote: String?

    public init(serverId: String, name: String, address: TabletAddress, remote: String? = nil) {
        self.serverId = serverId
        self.name = name
        self.address = address
        self.remote = remote
    }
}

/// Recuerda la tablet: los datos en `UserDefaults`, el token en el Keychain.
public struct PairingStore: Sendable {
    private static let tabletKey = "pairedTablet"
    private static let fallbackKey = "pairingToken"

    public init() {}

    public func load() -> (tablet: PairedTablet, token: String)? {
        guard let data = UserDefaults.standard.data(forKey: Self.tabletKey),
              let tablet = try? JSONDecoder().decode(PairedTablet.self, from: data),
              let token = readToken() else { return nil }
        return (tablet, token)
    }

    public func save(_ tablet: PairedTablet) {
        UserDefaults.standard.set(try? JSONEncoder().encode(tablet), forKey: Self.tabletKey)
    }

    public func save(_ tablet: PairedTablet, token: String) {
        save(tablet)
        SecItemDelete(Self.query as CFDictionary)
        var item = Self.query
        item[kSecValueData as String] = Data(token.utf8)
        // Hace falta leerlo con el iPhone bloqueado para seguir en segundo plano.
        item[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        // Una app sin firmar, o dentro de otra, puede no tener Keychain. El token solo permite
        // enviar fotos a la tablet, así que guardarlo en la app es preferible a no funcionar.
        if SecItemAdd(item as CFDictionary, nil) == errSecSuccess {
            UserDefaults.standard.removeObject(forKey: Self.fallbackKey)
        } else {
            UserDefaults.standard.set(token, forKey: Self.fallbackKey)
        }
    }

    public func clear() {
        SecItemDelete(Self.query as CFDictionary)
        UserDefaults.standard.removeObject(forKey: Self.fallbackKey)
        UserDefaults.standard.removeObject(forKey: Self.tabletKey)
    }

    private func readToken() -> String? {
        var query = Self.query
        query[kSecReturnData as String] = true
        var result: CFTypeRef?
        if SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess, let data = result as? Data {
            return String(decoding: data, as: UTF8.self)
        }
        return UserDefaults.standard.string(forKey: Self.fallbackKey)
    }

    private static var query: [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: "PhotoBridge",
            kSecAttrAccount as String: "tablet",
        ]
    }
}
