import Foundation
import DialbirdCore

/// Swift bridge for 100% user-owned encrypted sync over SMB NAS (`AppleSmbClient` / AMSMB2)
/// or WebDAV (`URLSession`), delegating merge & AES-256-GCM encryption to KMP [DialbirdAppleContainer].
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

    private static let maxSyncEnvelopeBytes = 2 * 1024 * 1024
    private weak var container: DialbirdAppleContainer?
    private let session: URLSession

    init(container: DialbirdAppleContainer? = nil, session: URLSession = .shared) {
        self.container = container
        self.session = session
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

    func testConnection() {
        container?.testUserSyncConnection()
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

    // MARK: - Native SMB NAS Helpers (AMSMB2 via AppleSmbClient)

    func testSmbSyncConnection(smbConfig: SmbDvrConfig) -> SmbTestResult {
        AppleSmbClient.shared.testConnection(config: smbConfig)
    }

    func readSmbSyncEnvelope(smbConfig: SmbDvrConfig, relativePath: String) -> SmbTextReadResult {
        let result = AppleSmbClient.shared.readTextFileResult(
            config: smbConfig,
            relativePath: relativePath,
            maxBytes: Int32(Self.maxSyncEnvelopeBytes)
        )
        if let found = result as? SmbTextReadResult.Found, found.text.utf8.count > Self.maxSyncEnvelopeBytes {
            return AppleResultFactories.shared.smbTextReadError()
        }
        return result
    }

    func writeSmbSyncEnvelope(smbConfig: SmbDvrConfig, relativePath: String, encryptedEnvelope: String) -> Bool {
        guard encryptedEnvelope.utf8.count <= Self.maxSyncEnvelopeBytes else {
            return false
        }
        return AppleSmbClient.shared.writeTextFileAtomic(
            config: smbConfig,
            relativePath: relativePath,
            content: encryptedEnvelope
        )
    }

    // MARK: - Native URLSession WebDAV Helpers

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

    func testWebDavEndpoint(config: UserSyncConfig) async throws -> Bool {
        let baseUrl = try Self.validateWebDavBaseUrl(
            config.webDavBaseUrl,
            allowPrivateLanHttp: config.webDavAllowPrivateLanHttp
        )
        let probeUrl = baseUrl.appendingPathComponent("")
        let req = Self.buildWebDavRequest(
            url: probeUrl,
            method: "PROPFIND",
            username: config.webDavUsername,
            password: config.webDavPassword,
            extraHeaders: ["Depth": "0"]
        )
        let (_, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { return false }
        return (200...299).contains(http.statusCode) || http.statusCode == 207
    }

    func readWebDavFile(config: UserSyncConfig, relativePath: String) async throws -> String? {
        let baseUrl = try Self.validateWebDavBaseUrl(
            config.webDavBaseUrl,
            allowPrivateLanHttp: config.webDavAllowPrivateLanHttp
        )
        let segments = try Self.sanitizeRelativePath(relativePath)
        let targetUrl = segments.reduce(baseUrl) { $0.appendingPathComponent($1) }
        let req = Self.buildWebDavRequest(
            url: targetUrl,
            method: "GET",
            username: config.webDavUsername,
            password: config.webDavPassword
        )
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw WebDavError.httpError(-1)
        }
        if http.statusCode == 404 {
            return nil
        }
        guard (200...299).contains(http.statusCode) else {
            throw WebDavError.httpError(http.statusCode)
        }
        guard data.count <= Self.maxSyncEnvelopeBytes else {
            throw WebDavError.payloadTooLarge
        }
        guard let text = String(data: data, encoding: .utf8), !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            return nil
        }
        return text
    }

    func writeWebDavFile(config: UserSyncConfig, relativePath: String, content: String) async throws {
        let baseUrl = try Self.validateWebDavBaseUrl(
            config.webDavBaseUrl,
            allowPrivateLanHttp: config.webDavAllowPrivateLanHttp
        )
        let segments = try Self.sanitizeRelativePath(relativePath)
        let body = Data(content.utf8)
        guard body.count <= Self.maxSyncEnvelopeBytes else {
            throw WebDavError.payloadTooLarge
        }

        if segments.count > 1 {
            var collectionUrl = baseUrl
            for folder in segments.dropLast() {
                collectionUrl = collectionUrl.appendingPathComponent(folder, isDirectory: true)
                let mkcol = Self.buildWebDavRequest(
                    url: collectionUrl,
                    method: "MKCOL",
                    username: config.webDavUsername,
                    password: config.webDavPassword
                )
                let (_, mkResp) = try await session.data(for: mkcol)
                if let http = mkResp as? HTTPURLResponse,
                   ![200, 201, 204, 301, 405].contains(http.statusCode) {
                    throw WebDavError.httpError(http.statusCode)
                }
            }
        }

        let targetUrl = segments.reduce(baseUrl) { $0.appendingPathComponent($1) }
        let putReq = Self.buildWebDavRequest(
            url: targetUrl,
            method: "PUT",
            username: config.webDavUsername,
            password: config.webDavPassword,
            body: body
        )
        let (_, resp) = try await session.data(for: putReq)
        guard let http = resp as? HTTPURLResponse else {
            throw WebDavError.httpError(-1)
        }
        guard (200...299).contains(http.statusCode) else {
            throw WebDavError.httpError(http.statusCode)
        }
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
