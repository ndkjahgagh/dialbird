import Foundation
import Security
import os
import DialbirdCore

/// Keychain-backed secret storage conforming to KMP [AppleKeychainStringStore].
/// Stores IPTV credentials, SMB NAS passwords, Jellyfin tokens, and paired LAN Companion keys.
enum AppleKeychainError: Error, LocalizedError, Equatable, Sendable {
    case unexpectedStatus(operation: String, status: OSStatus)
    case stringEncodingFailed
    case utf8DecodingFailed

    var errorDescription: String? {
        switch self {
        case let .unexpectedStatus(operation, status):
            return "Keychain \(operation) failed with status \(status)."
        case .stringEncodingFailed:
            return "Unable to encode string value for Keychain storage."
        case .utf8DecodingFailed:
            return "Stored Keychain item is not valid UTF-8."
        }
    }
}

/// Distinguishes "item genuinely absent" (`errSecItemNotFound`) from transient OS errors or
/// unreadable/corrupt stored payloads so callers never silently treat read errors as unconfigured.
enum AppleKeychainReadResult: Equatable, Sendable {
    case found(String)
    case notFound
    case failure(AppleKeychainError)
}

final class AppleKeychainStore: NSObject, AppleKeychainStringStore, @unchecked Sendable {
    private static let logger = Logger(subsystem: "com.dialbird.app", category: "Keychain")
    private let service: String
    private let lock = NSLock()
    private var corruptionDetected = false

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

    func readStringResult(forKey key: String) -> AppleKeychainReadResult {
        lock.lock()
        var query = baseQuery(forKey: key)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne

        var item: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &item)
        if status == errSecItemNotFound {
            lock.unlock()
            return .notFound
        }
        guard status == errSecSuccess else {
            if Self.isCorruptionStatus(status) {
                corruptionDetected = true
            }
            let err = AppleKeychainError.unexpectedStatus(operation: "read", status: status)
            let desc = err.localizedDescription
            lock.unlock()
            Self.logger.error("Keychain read failed for key=\(key, privacy: .private): \(desc, privacy: .public)")
            return .failure(err)
        }
        guard let data = item as? Data, let text = String(data: data, encoding: .utf8) else {
            corruptionDetected = true
            let err = AppleKeychainError.utf8DecodingFailed
            let desc = err.localizedDescription
            lock.unlock()
            Self.logger.error("Keychain UTF-8 decode failed for key=\(key, privacy: .private): \(desc, privacy: .public)")
            return .failure(err)
        }
        lock.unlock()
        return .found(text)
    }

    func getString(key: String) -> String? {
        switch readStringResult(forKey: key) {
        case let .found(text):
            return text
        case .notFound, .failure:
            return nil
        }
    }

    func readCredential(key: String) -> AppleCredentialRead {
        switch readStringResult(forKey: key) {
        case let .found(text):
            return AppleCredentialRead(value: text, failed: false)
        case .notFound:
            return AppleCredentialRead(value: nil, failed: false)
        case .failure:
            return AppleCredentialRead(value: nil, failed: true)
        }
    }

    func writeString(_ value: String, forKey key: String, replaceCorrupt: Bool = true) throws {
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
                // Checked edits cannot risk deleting the old credential before a failed add.
                guard replaceCorrupt else {
                    throw AppleKeychainError.unexpectedStatus(operation: "update", status: status)
                }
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
        _ = applyChange(key: key, value: value, replaceCorrupt: true)
    }

    func updateCredential(key: String, value: String?) -> Bool {
        applyChange(key: key, value: value, replaceCorrupt: false)
    }

    private func applyChange(key: String, value: String?, replaceCorrupt: Bool) -> Bool {
        do {
            if let value {
                try writeString(value, forKey: key, replaceCorrupt: replaceCorrupt)
            } else {
                try deleteValue(forKey: key)
            }
            return true
        } catch {
            let desc = error.localizedDescription
            Self.logger.error("Keychain \(value == nil ? "delete" : "write", privacy: .public) failed for key=\(key, privacy: .private): \(desc, privacy: .public)")
            return false
        }
    }

    func allKeys() -> [String] {
        lock.lock()
        defer { lock.unlock() }
        var query = baseQuery()
        query[kSecReturnAttributes as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitAll

        var result: CFTypeRef?
        let status = SecItemCopyMatching(query as CFDictionary, &result)
        if status == errSecItemNotFound {
            return []
        }
        guard status == errSecSuccess, let rows = result as? [[String: Any]] else {
            let err = AppleKeychainError.unexpectedStatus(operation: "list", status: status)
            let desc = err.localizedDescription
            Self.logger.error("Keychain list failed: \(desc, privacy: .public)")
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
