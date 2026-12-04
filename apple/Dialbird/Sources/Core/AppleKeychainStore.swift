import Foundation
import Security
import DialbirdCore

/// Keychain-backed secret storage conforming to KMP [AppleKeychainStringStore].
/// Stores IPTV credentials, SMB NAS passwords, Jellyfin tokens, and paired LAN Companion keys.
final class AppleKeychainStore: NSObject, AppleKeychainStringStore {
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
        guard status == errSecSuccess, let data = item as? Data, let text = String(data: data, encoding: .utf8) else {
            if status != errSecSuccess && status != errSecItemNotFound {
                corruptionDetected = true
            }
            return nil
        }
        return text
    }

    func setString(key: String, value: String?) {
        lock.lock()
        defer { lock.unlock() }
        guard let value else {
            let query = baseQuery(forKey: key)
            SecItemDelete(query as CFDictionary)
            return
        }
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
            let addStatus = SecItemAdd(addQuery as CFDictionary, nil)
            if addStatus != errSecSuccess && addStatus != errSecDuplicateItem {
                corruptionDetected = true
            }
        } else if status != errSecSuccess {
            SecItemDelete(findQuery as CFDictionary)
            var addQuery = findQuery
            addQuery[kSecValueData as String] = encoded
            addQuery[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
            _ = SecItemAdd(addQuery as CFDictionary, nil)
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
}
