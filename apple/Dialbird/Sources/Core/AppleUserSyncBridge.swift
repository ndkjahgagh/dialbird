import Foundation
import DialbirdCore

/// Swift bridge for 100% user-owned encrypted sync, delegating transport (SMB NAS / WebDAV),
/// merge, and AES-256-GCM encryption to KMP [DialbirdAppleContainer].
final class AppleUserSyncBridge {
    enum WebDavError: Error, LocalizedError {
        case invalidUrl(String)
        case invalidPath
        case httpError(Int)
        case payloadTooLarge

        var errorDescription: String? {
            switch self {
            case .invalidUrl(let msg): return msg
            case .invalidPath: return "Invalid WebDAV sync relative path."
            case .httpError(let code): return "WebDAV request failed with HTTP \(code)."
            case .payloadTooLarge: return "Encrypted sync payload exceeds 2 MiB limit."
            }
        }
    }

    private weak var container: DialbirdAppleContainer?

    init(container: DialbirdAppleContainer? = nil) {
        self.container = container
    }

    func attach(container: DialbirdAppleContainer) {
        self.container = container
    }

    // MARK: - Container Sync Operations

    func saveConfig(
        config: UserSyncConfig,
        passwordOrToken: String? = nil,
        passphrase: String? = nil
    ) async -> Bool {
        guard let container else { return false }
        do {
            let res = try await container.saveUserSyncConfig(
                config: config,
                passwordOrToken: passwordOrToken,
                passphrase: passphrase
            )
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func clearConfig() {
        container?.clearUserSyncConfig()
    }

    func testConnectionNow() async -> Bool {
        guard let container else { return false }
        do {
            let res = try await container.testUserSyncConnectionNow()
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func syncNow() {
        container?.syncNowWithUserRemote()
    }

    func syncNowAsync() async -> UserSyncResult {
        guard let container else { return UserSyncResult.NotConfigured.shared }
        do {
            return try await container.syncNowWithUserRemoteAsync()
        } catch {
            let safe = Self.redactSyncError(error.localizedDescription)
            return UserSyncResult.Failed(reason: safe)
        }
    }

    static func canSubmitReview(pin: String, reviewId: Int64) -> Bool {
        reviewId > 0 && (4...8).contains(pin.utf8.count) && pin.utf8.allSatisfy { (48...57).contains($0) }
    }

    static func reviewMessageKey(for kind: SyncParentalRelaxationKind) -> String? {
        switch kind {
        case .deleteKidsProfile, .deleteProtectedProfile: return "profiles_delete_confirm_body"
        case .changeProfilePin: return "sync_review_pin"
        case .turnOffKidsMode: return "sync_review_kids_off"
        case .widenKidsScope: return "sync_review_scope"
        default: return nil
        }
    }

    func confirmPendingParentalRelaxationSync(authPin: String, reviewId: Int64) async -> UserSyncResult {
        guard let container, Self.canSubmitReview(pin: authPin, reviewId: reviewId) else {
            return UserSyncResult.NotConfigured.shared
        }
        do {
            return try await container.confirmPendingParentalRelaxationSync(authPin: authPin, reviewId: reviewId)
        } catch {
            return UserSyncResult.Failed(reason: Self.redactSyncError(error.localizedDescription, password: authPin))
        }
    }

    func dismissPendingParentalRelaxationSync(reviewId: Int64) {
        container?.dismissPendingParentalRelaxationSync(reviewId: reviewId)
    }

    // MARK: - WebDAV Validation & Error Redaction Helpers

    static func validateWebDavBaseUrl(
        _ rawUrl: String,
        allowPrivateLanHttp: Bool,
        strictHttps: Bool = false
    ) throws -> URL {
        let trimmed = rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)
            .trimmingCharacters(in: CharacterSet(charactersIn: "/"))
        guard !trimmed.isEmpty, StreamUrlResolver.shared.isSafeHttpUrl(url: trimmed) else {
            throw WebDavError.invalidUrl("Blocked or invalid WebDAV URL.")
        }
        guard var comps = URLComponents(string: trimmed),
              let scheme = comps.scheme?.lowercased(),
              let host = comps.host, !host.isEmpty else {
            throw WebDavError.invalidUrl("Invalid WebDAV URL.")
        }
        if comps.user != nil || comps.password != nil {
            throw WebDavError.invalidUrl("Do not embed credentials in the WebDAV URL.")
        }
        let isLan = StreamUrlResolver.shared.isPrivateLanHostString(rawHost: host)
        if scheme != "https" {
            guard scheme == "http", isLan, allowPrivateLanHttp, !strictHttps else {
                throw WebDavError.invalidUrl("WebDAV sync requires HTTPS (or explicit private-LAN HTTP opt-in).")
            }
        }
        comps.query = nil
        comps.fragment = nil
        guard let cleanUrl = comps.url else {
            throw WebDavError.invalidUrl("Invalid WebDAV URL.")
        }
        return cleanUrl
    }

    static func sanitizeRelativePath(_ rawPath: String) throws -> [String] {
        let clean = rawPath.trimmingCharacters(in: .whitespacesAndNewlines)
            .replacingOccurrences(of: "\\", with: "/")
        let segments = clean.split(separator: "/")
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty }
        guard !segments.isEmpty else {
            throw WebDavError.invalidPath
        }
        for seg in segments {
            if seg == "." || seg == ".." || seg.contains("..") {
                throw WebDavError.invalidPath
            }
            if seg.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7F }) {
                throw WebDavError.invalidPath
            }
        }
        return segments
    }

    static func buildWebDavRequest(
        url: URL,
        method: String,
        username: String,
        password: String,
        body: Data? = nil,
        extraHeaders: [String: String] = [:]
    ) -> URLRequest {
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 20)
        req.httpMethod = method
        req.setValue(StreamUrlResolver.shared.DEFAULT_USER_AGENT, forHTTPHeaderField: "User-Agent")
        if !username.isEmpty || !password.isEmpty {
            let token = Data("\(username):\(password)".utf8).base64EncodedString()
            req.setValue("Basic \(token)", forHTTPHeaderField: "Authorization")
        }
        for (k, v) in extraHeaders where !k.isEmpty {
            req.setValue(v, forHTTPHeaderField: k)
        }
        if let body {
            req.httpBody = body
            req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        }
        return req
    }

    static func redactSyncError(
        _ raw: String?,
        passphrase: String = "",
        password: String = ""
    ) -> String {
        var msg = PlaybackDiagnosticsClipboardFormatter.shared.scrubEndpointsAndCredentials(raw: raw ?? "Sync failed")
        if !passphrase.isEmpty {
            msg = msg.replacingOccurrences(of: passphrase, with: "***")
        }
        if !password.isEmpty {
            msg = msg.replacingOccurrences(of: password, with: "***")
        }
        return String(msg.prefix(240))
    }
}
