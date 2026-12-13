import Foundation
import Security
import os
import DialbirdCore

/// Keychain-backed secret storage conforming to KMP [AppleKeychainStringStore].
/// Stores IPTV credentials, SMB NAS passwords, Jellyfin tokens, and paired LAN Companion keys.
enum AppleKeychainError: Error, LocalizedError, Equatable {
    case unexpectedStatus(operation: String, status: OSStatus)
    case stringEncodingFailed

    var errorDescription: String? {
        switch self {
        case let .unexpectedStatus(operation, status):
            return "Keychain \(operation) failed with status \(status)."
        case .stringEncodingFailed:
            return "Unable to encode string value for Keychain storage."
        }
    }
}

final class AppleKeychainStore: NSObject, AppleKeychainStringStore {
    private static let logger = Logger(subsystem: "com.dialbird.app", category: "Keychain")
    private let service: String
    private let lock = NSLock()
    private var corruptionDetected = false
    private var lastErrorMessage: String?

    init(service: String = "com.dialbird.app.credentials") {
        self.service = service
        super.init()
    }

    private func baseQuery(forKey key: String? = nil) -> [String: Any] {
        var query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
        ]
        if let key {
            query[kSecAttrAccount as String] = key
        }
        return query
    }

    func getString(key: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        var query = baseQuery(forKey: key)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne

        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecItemNotFound {
            return nil
        }
        guard status == errSecSuccess else {
            if Self.isCorruptionStatus(status) {
                corruptionDetected = true
            }
            return nil
        }
        guard let data = item as? Data, let text = String(data: data, encoding: .utf8) else {
            corruptionDetected = true
            return nil
        }
        return text
    }

    func writeString(_ value: String, forKey key: String) throws {
        lock.lock()
        defer { lock.unlock() }
        let encoded = Data(value.utf8)
        let findQuery = baseQuery(forKey: key)
        let updateAttrs: [String: Any] = [
            kSecValueData as String: encoded,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let status = SecItemUpdate(findQuery as CFDictionary, updateAttrs as CFDictionary)
        if status == errSecItemNotFound {
            var addQuery = findQuery
            addQuery[kSecValueData as String] = encoded
            addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            var addStatus = SecItemAdd(addQuery as CFDictionary, nil)
            if addStatus == errSecDuplicateItem {
                // Concurrent add raced between update and add; retry update once without deleting.
                addStatus = SecItemUpdate(findQuery as CFDictionary, updateAttrs as CFDictionary)
            }
            guard addStatus == errSecSuccess else {
                if Self.isCorruptionStatus(addStatus) {
                    corruptionDetected = true
                }
                throw AppleKeychainError.unexpectedStatus(operation: "add", status: addStatus)
            }
        } else if status != errSecSuccess {
            // Preserve existing Keychain data on transient OS errors (e.g. errSecInteractionNotAllowed).
            // Only replace the item when Keychain reports actual decode/data corruption.
            if Self.isCorruptionStatus(status) {
                corruptionDetected = true
                let delStatus = SecItemDelete(findQuery as CFDictionary)
                if delStatus != errSecSuccess && delStatus != errSecItemNotFound {
                    throw AppleKeychainError.unexpectedStatus(operation: "delete_corrupt", status: delStatus)
                }
                var addQuery = findQuery
                addQuery[kSecValueData as String] = encoded
                addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
                let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
                guard addStatus == errSecSuccess else {
                    if Self.isCorruptionStatus(addStatus) {
                        corruptionDetected = true
                    }
                    throw AppleKeychainError.unexpectedStatus(operation: "replace", status: addStatus)
                }
                return
            }
            throw AppleKeychainError.unexpectedStatus(operation: "update", status: status)
        }
    }

    func deleteValue(forKey key: String) throws {
        lock.lock()
        defer { lock.unlock() }
        let query = baseQuery(forKey: key)
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw AppleKeychainError.unexpectedStatus(operation: "delete", status: status)
        }
    }

    func setString(key: String, value: String?) {
        do {
            if let value {
                try writeString(value, forKey: key)
            } else {
                try deleteValue(forKey: key)
            }
            lock.lock()
            lastErrorMessage = nil
            lock.unlock()
        } catch {
            let desc = error.localizedDescription
            lock.lock()
            lastErrorMessage = desc
            lock.unlock()
            Self.logger.error("Keychain \(value == nil ? "delete" : "write", privacy: .public) failed for key=\(key, privacy: .public): \(desc, privacy: .public)")
        }
    }

    func lastKeychainError() -> String? {
        lock.lock()
        defer { lock.unlock() }
        return lastErrorMessage
    }

    func allKeys() -> [String] {
        lock.lock()
        defer { lock.unlock() }
        var query = baseQuery()
        query[kSecReturnAttributes as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitAll

        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        guard status == errSecSuccess, let rows = result as? [[String: Any]] else {
            return []
        }
        return rows.compactMap { $0[kSecAttrAccount as String] as? String }
    }

    func consumeCorruptionFlag() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        let flag = corruptionDetected
        corruptionDetected = false
        return flag
    }

    static func isCorruptionStatus(_ status: OSStatus) -> Bool {
        status == errSecDecode || status == errSecInvalidData
    }
}

/// Keychain-backed Plex secret persistence (`accountToken`, `homeUserTokens`, and LAN SMB credentials).
/// Uses `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` via [AppleKeychainStore] and redacts all
/// tokens/passwords in string descriptions so secrets are never written to logs.
final class ApplePlexSecretStore: NSObject, PlexSecretStore {
    static let storageKey = "plex_config"
    static let accessibilityAttribute = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly

    private struct SerializedMapping: Codable, Equatable {
        var id: String
        var serverPathPrefix: String
        var smbShare: String
        var smbSubdir: String
    }

    private struct SerializedConfig: Codable, Equatable {
        var enabled: Bool
        var accountToken: String
        var clientIdentifier: String
        var username: String
        var email: String
        var serverName: String
        var serverMachineId: String
        var serverAccessToken: String
        var ownerUserUuid: String? = nil
        var activeHomeUserUuid: String
        var activeHomeUserTitle: String
        var homeUserTokens: [String: String]
        var lanBaseUrls: [String]
        var tailscaleBaseUrls: [String]
        var wanBaseUrls: [String]
        var preferredPlaybackMode: String
        var remoteMaxBitrateKbps: Int32
        var transcodeMaxBitrateKbps: Int32
        var allowSmbDirectPath: Bool
        var smbHostOverride: String
        var smbUsername: String
        var smbPassword: String
        var smbDomain: String
        var smbAllowUnencryptedSmb2Fallback: Bool
        var smbPathMappings: [SerializedMapping]
        var homeSessionLocked: Bool? = nil
    }

    private static let logger = Logger(subsystem: "com.dialbird.app", category: "PlexSecretStore")
    private let keychain: AppleKeychainStringStore
    private let lock = NSLock()
    private var cachedConfig: PlexConfig?
    private var hasLoadedCache = false
    private var decodeFailureDetected = false

    init(keychain: AppleKeychainStringStore) {
        self.keychain = keychain
        super.init()
    }

    /// Lock-free description that never queries Keychain or acquires `lock` (prevents re-entrant deadlocks)
    /// and never exposes tokens or SMB credentials in logs.
    override var description: String {
        "ApplePlexSecretStore(storageKey=\(Self.storageKey), tokens=[redacted])"
    }

    override var debugDescription: String {
        description
    }

    func getPlexConfig() -> PlexConfig {
        lock.lock()
        defer { lock.unlock() }
        if hasLoadedCache, let cached = cachedConfig {
            return cached
        }
        guard let raw = keychain.getString(key: Self.storageKey), !raw.isEmpty else {
            let empty = Self.emptyConfig()
            cachedConfig = empty
            hasLoadedCache = true
            decodeFailureDetected = false
            return empty
        }
        if let decoded = Self.decodePlexConfig(raw) {
            cachedConfig = decoded
            hasLoadedCache = true
            decodeFailureDetected = false
            return decoded
        }
        // Distinguish corrupt JSON from "not configured": do NOT cache empty over an unreadable
        // persisted blob so subsequent partial updates cannot silently wipe saved tokens.
        decodeFailureDetected = true
        Self.logger.error("Failed to decode persisted Plex config from Keychain; preserving existing item.")
        return Self.emptyConfig()
    }

    func setPlexConfig(config: PlexConfig) {
        lock.lock()
        defer { lock.unlock() }
        if decodeFailureDetected && !config.isConfigured {
            // Avoid overwriting a previously unreadable Keychain blob with an unconfigured default.
            Self.logger.warning("Refusing to overwrite undecodable Plex Keychain entry with unconfigured config; call clearPlexConfig() explicitly to reset.")
            return
        }
        guard let encoded = Self.encodePlexConfig(config) else { return }
        keychain.setString(key: Self.storageKey, value: encoded)
        cachedConfig = config
        hasLoadedCache = true
        decodeFailureDetected = false
    }

    func clearPlexConfig() {
        lock.lock()
        defer { lock.unlock() }
        keychain.setString(key: Self.storageKey, value: nil)
        cachedConfig = Self.emptyConfig()
        hasLoadedCache = true
        decodeFailureDetected = false
    }

    func invalidateCache() {
        lock.lock()
        cachedConfig = nil
        hasLoadedCache = false
        lock.unlock()
    }

    static func emptyConfig() -> PlexConfig {
        PlexConfig(
            enabled: false,
            accountToken: "",
            clientIdentifier: "",
            username: "",
            email: "",
            serverName: "",
            serverMachineId: "",
            serverAccessToken: "",
            ownerUserUuid: "",
            activeHomeUserUuid: "",
            activeHomeUserTitle: "",
            homeUserTokens: [:],
            lanBaseUrls: [],
            tailscaleBaseUrls: [],
            wanBaseUrls: [],
            preferredPlaybackMode: .auto,
            remoteMaxBitrateKbps: 20_000,
            transcodeMaxBitrateKbps: 12_000,
            allowSmbDirectPath: true,
            smbHostOverride: "",
            smbUsername: "",
            smbPassword: "",
            smbDomain: "",
            smbAllowUnencryptedSmb2Fallback: false,
            smbPathMappings: [],
            homeSessionLocked: false
        )
    }

    static func encodePlexConfig(_ config: PlexConfig) -> String? {
        let dto = SerializedConfig(
            enabled: config.enabled,
            accountToken: config.accountToken,
            clientIdentifier: config.clientIdentifier,
            username: config.username,
            email: config.email,
            serverName: config.serverName,
            serverMachineId: config.serverMachineId,
            serverAccessToken: config.serverAccessToken,
            ownerUserUuid: config.ownerUserUuid,
            activeHomeUserUuid: config.activeHomeUserUuid,
            activeHomeUserTitle: config.activeHomeUserTitle,
            homeUserTokens: config.homeUserTokens,
            lanBaseUrls: config.lanBaseUrls,
            tailscaleBaseUrls: config.tailscaleBaseUrls,
            wanBaseUrls: config.wanBaseUrls,
            preferredPlaybackMode: config.preferredPlaybackMode.name,
            remoteMaxBitrateKbps: config.remoteMaxBitrateKbps,
            transcodeMaxBitrateKbps: config.transcodeMaxBitrateKbps,
            allowSmbDirectPath: config.allowSmbDirectPath,
            smbHostOverride: config.smbHostOverride,
            smbUsername: config.smbUsername,
            smbPassword: config.smbPassword,
            smbDomain: config.smbDomain,
            smbAllowUnencryptedSmb2Fallback: config.smbAllowUnencryptedSmb2Fallback,
            smbPathMappings: config.smbPathMappings.map {
                SerializedMapping(
                    id: $0.id,
                    serverPathPrefix: $0.serverPathPrefix,
                    smbShare: $0.smbShare,
                    smbSubdir: $0.smbSubdir
                )
            },
            homeSessionLocked: config.homeSessionLocked
        )
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.sortedKeys]
        guard let data = try? encoder.encode(dto) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func decodePlexConfig(_ raw: String) -> PlexConfig? {
        guard let data = raw.data(using: .utf8),
              let dto = try? JSONDecoder().decode(SerializedConfig.self, from: data) else {
            return nil
        }
        return PlexConfig(
            enabled: dto.enabled,
            accountToken: dto.accountToken,
            clientIdentifier: dto.clientIdentifier,
            username: dto.username,
            email: dto.email,
            serverName: dto.serverName,
            serverMachineId: dto.serverMachineId,
            serverAccessToken: dto.serverAccessToken,
            ownerUserUuid: dto.ownerUserUuid ?? "",
            activeHomeUserUuid: dto.activeHomeUserUuid,
            activeHomeUserTitle: dto.activeHomeUserTitle,
            homeUserTokens: dto.homeUserTokens,
            lanBaseUrls: dto.lanBaseUrls,
            tailscaleBaseUrls: dto.tailscaleBaseUrls,
            wanBaseUrls: dto.wanBaseUrls,
            preferredPlaybackMode: PlexPlaybackMode.companion.fromString(raw: dto.preferredPlaybackMode),
            remoteMaxBitrateKbps: dto.remoteMaxBitrateKbps,
            transcodeMaxBitrateKbps: dto.transcodeMaxBitrateKbps,
            allowSmbDirectPath: dto.allowSmbDirectPath,
            smbHostOverride: dto.smbHostOverride,
            smbUsername: dto.smbUsername,
            smbPassword: dto.smbPassword,
            smbDomain: dto.smbDomain,
            smbAllowUnencryptedSmb2Fallback: dto.smbAllowUnencryptedSmb2Fallback,
            smbPathMappings: dto.smbPathMappings.map {
                PlexSmbPathMapping(
                    serverPathPrefix: $0.serverPathPrefix,
                    smbShare: $0.smbShare,
                    smbSubdir: $0.smbSubdir,
                    id: $0.id
                )
            },
            homeSessionLocked: dto.homeSessionLocked ?? false
        )
    }
}
