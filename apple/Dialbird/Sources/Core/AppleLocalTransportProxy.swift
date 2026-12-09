import Foundation
import Darwin
import Network
import os

/// URL scheme allowlist, normalized origin matching, and cross-origin credential stripping
/// helpers used by `ApplePlaybackEngine` and `AppleOriginBoundAuthProxy`.
enum AppleStreamSecurity {
    static let allowedPlaybackSchemes: Set<String> = [
        "http", "https", "smb", "file", "udp", "rtp", "rtsp", "rtmp", "srt"
    ]

    private static let standardAuthHeaderNames: Set<String> = [
        "authorization",
        "proxy-authorization",
        "x-plex-token",
        "x-emby-token",
        "x-emby-authorization",
        "x-mediabrowser-token",
        "x-api-key",
        "cookie",
        "cookie2"
    ]

    private static let nonAuthSafeHeaderNames: Set<String> = [
        "user-agent",
        "accept",
        "accept-language",
        "accept-encoding",
        "range",
        "if-range",
        "icy-metadata"
    ]

    struct NormalizedOrigin: Equatable, Hashable {
        let scheme: String
        let host: String
        let port: Int

        init?(url: URL) {
            guard let rawScheme = url.scheme?.lowercased(),
                  rawScheme == "http" || rawScheme == "https",
                  let rawHost = url.host?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased(),
                  !rawHost.isEmpty else {
                return nil
            }
            let normalizedHost = rawHost.hasSuffix(".") ? String(rawHost.dropLast()) : rawHost
            guard !normalizedHost.isEmpty else { return nil }
            let resolvedPort = url.port ?? (rawScheme == "https" ? 443 : 80)
            self.scheme = rawScheme
            self.host = normalizedHost
            self.port = resolvedPort
        }
    }

    static func isAllowedPlaybackURLString(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              !trimmed.contains("\r"),
              !trimmed.contains("\n"),
              !trimmed.contains("\0"),
              let url = URL(string: trimmed) else {
            return false
        }
        return isAllowedPlaybackURL(url)
    }

    static func isAllowedPlaybackURL(_ url: URL) -> Bool {
        let raw = url.absoluteString
        guard !raw.contains("\r"),
              !raw.contains("\n"),
              !raw.contains("\0"),
              let scheme = url.scheme?.lowercased(),
              !scheme.isEmpty else {
            return false
        }
        return allowedPlaybackSchemes.contains(scheme)
    }

    static func isSameOrigin(_ lhs: URL, _ rhs: URL) -> Bool {
        guard let originA = NormalizedOrigin(url: lhs),
              let originB = NormalizedOrigin(url: rhs) else {
            return false
        }
        return originA == originB
    }

    static func isAuthOrCustomSensitiveHeader(
        _ name: String,
        customAuthHeaderNames: Set<String> = []
    ) -> Bool {
        let lower = name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !lower.isEmpty else { return false }
        if standardAuthHeaderNames.contains(lower) {
            return true
        }
        if customAuthHeaderNames.contains(where: { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == lower }) {
            return true
        }
        if lower.contains("auth")
            || lower.contains("token")
            || lower.contains("secret")
            || lower.contains("key")
            || lower.contains("session")
            || lower.contains("credential")
            || lower.contains("password")
            || lower.contains("cookie") {
            return true
        }
        return !nonAuthSafeHeaderNames.contains(lower)
    }

    static func hasSensitiveOrCustomAuthHeaders(
        _ headers: [String: String],
        customAuthHeaderNames: Set<String> = []
    ) -> Bool {
        headers.keys.contains {
            isAuthOrCustomSensitiveHeader($0, customAuthHeaderNames: customAuthHeaderNames)
        }
    }

    static func nonSensitiveHeaders(from headers: [String: String], customAuthHeaderNames: Set<String> = []) -> [String: String] {
        var filtered: [String: String] = [:]
        for (key, value) in headers where !isAuthOrCustomSensitiveHeader(key, customAuthHeaderNames: customAuthHeaderNames) {
            filtered[key] = value
        }
        return filtered
    }

    static func isLoopbackOrMetadataHost(_ host: String) -> Bool {
        let lower = host.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            .trimmingCharacters(in: CharacterSet(charactersIn: "[]"))
        guard !lower.isEmpty else { return true }
        if lower == "localhost" || lower == "localhost.localdomain" || lower == "0.0.0.0" || lower == "::" ||
            lower == "::1" || lower == "metadata" || lower == "metadata.google.internal" ||
            lower == "169.254.169.254" || lower == "100.100.100.200" {
            return true
        }
        var addr4 = in_addr()
        if inet_pton(AF_INET, lower, &addr4) == 1 {
            let ip = UInt32(bigEndian: addr4.s_addr)
            let a = (ip >> 24) & 0xFF
            let b = (ip >> 16) & 0xFF
            if a == 0 || a == 127 || (a == 169 && b == 254) || a >= 224 { return true }
        }
        var addr6 = in6_addr()
        if inet_pton(AF_INET6, lower, &addr6) == 1 {
            let bytes = withUnsafeBytes(of: &addr6) { Array($0) }
            if bytes.count == 16 {
                let isAllZero = bytes.allSatisfy { $0 == 0 }
                let isLoopback = bytes[0..<15].allSatisfy { $0 == 0 } && bytes[15] == 1
                let isLinkLocal = bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0x80
                let isMulticast = bytes[0] == 0xFF
                if isAllZero || isLoopback || isLinkLocal || isMulticast { return true }
            }
        }
        return false
    }

    static func isPrivateOrLanUrl(_ url: URL) -> Bool {
        guard let host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            .trimmingCharacters(in: CharacterSet(charactersIn: "[]")),
              !host.isEmpty else { return false }
        if isLoopbackOrMetadataHost(host) { return true }
        if host.hasSuffix(".local") || host.hasSuffix(".lan") || host.hasSuffix(".home") || host.hasSuffix(".arpa") {
            return true
        }
        var addr4 = in_addr()
        if inet_pton(AF_INET, host, &addr4) == 1 {
            let ip = UInt32(bigEndian: addr4.s_addr)
            let a = (ip >> 24) & 0xFF
            let b = (ip >> 16) & 0xFF
            if a == 10 || (a == 172 && (16...31).contains(b)) || (a == 192 && b == 168) ||
                (a == 100 && (64...127).contains(b)) {
                return true
            }
            return false
        }
        var addr6 = in6_addr()
        if inet_pton(AF_INET6, host, &addr6) == 1 {
            let bytes = withUnsafeBytes(of: &addr6) { Array($0) }
            if bytes.count == 16 {
                let isUla = (bytes[0] & 0xFE) == 0xFC
                let isSiteLocal = bytes[0] == 0xFE && (bytes[1] & 0xC0) == 0xC0
                if isUla || isSiteLocal { return true }
            }
        }
        return false
    }

    static func buildUpstreamRequest(
        targetUrl: URL,
        initialOrigin: NormalizedOrigin?,
        initialHeaders: [String: String],
        customAuthHeaderNames: Set<String> = [],
        method: String = "GET",
        rangeHeader: String? = nil
    ) -> URLRequest {
        var request = URLRequest(url: targetUrl)
        request.httpMethod = method
        let targetOrigin = NormalizedOrigin(url: targetUrl)
        let sameOrigin = (initialOrigin != nil) && (targetOrigin == initialOrigin)

        for (key, value) in initialHeaders {
            if key.lowercased() == "accept-encoding" { continue }
            if sameOrigin || !isAuthOrCustomSensitiveHeader(key, customAuthHeaderNames: customAuthHeaderNames) {
                request.setValue(value, forHTTPHeaderField: key)
            }
        }
        if let rangeHeader, !rangeHeader.isEmpty {
            request.setValue(rangeHeader, forHTTPHeaderField: "Range")
        }
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        return request
    }

    static func sanitizedRedirectRequest(
        initialOrigin: NormalizedOrigin?,
        initialTargetIsLan: Bool = false,
        redirectedRequest: URLRequest,
        customAuthHeaderNames: Set<String> = []
    ) -> URLRequest? {
        guard let targetUrl = redirectedRequest.url,
              let scheme = targetUrl.scheme?.lowercased(),
              scheme == "http" || scheme == "https" else {
            return nil
        }
        if isLoopbackOrMetadataHost(targetUrl.host ?? "") {
            return nil
        }
        if !initialTargetIsLan && isPrivateOrLanUrl(targetUrl) {
            return nil
        }

        if let initialOrigin,
           let targetOrigin = NormalizedOrigin(url: targetUrl),
           initialOrigin == targetOrigin {
            return redirectedRequest
        }

        var cleaned = redirectedRequest
        if let existingFields = cleaned.allHTTPHeaderFields {
            for key in existingFields.keys where isAuthOrCustomSensitiveHeader(key, customAuthHeaderNames: customAuthHeaderNames) {
                cleaned.setValue(nil, forHTTPHeaderField: key)
            }
        }
        for authHeader in standardAuthHeaderNames {
            cleaned.setValue(nil, forHTTPHeaderField: authHeader)
        }
        for customHeader in customAuthHeaderNames {
            cleaned.setValue(nil, forHTTPHeaderField: customHeader)
        }
        return cleaned
    }
}

/// `URLSession` delegate enforcing origin-bound redirect header stripping and streaming HTTP chunk relay.
final class AppleOriginBoundRedirectDelegate: NSObject, URLSessionDataDelegate, URLSessionTaskDelegate {
    struct RedirectPolicyContext {
        let initialOrigin: AppleStreamSecurity.NormalizedOrigin?
        let initialTargetIsLan: Bool
        let customAuthHeaderNames: Set<String>

        init(
            initialOrigin: AppleStreamSecurity.NormalizedOrigin?,
            initialTargetIsLan: Bool = false,
            customAuthHeaderNames: Set<String>
        ) {
            self.initialOrigin = initialOrigin
            self.initialTargetIsLan = initialTargetIsLan
            self.customAuthHeaderNames = customAuthHeaderNames
        }
    }

    fileprivate final class StreamTaskState {
        let routeId: String
        let initialTargetUrl: URL
        let method: String
        let connection: NWConnection
        let policy: RedirectPolicyContext
        let rewritePlaylistUrl: ((URL) -> URL?)?
        weak var task: URLSessionDataTask?
        fileprivate var rangeProbe: RangeProbe?
        var expectsPlaylist = false
        var headersSent = false
        var prefix: AppleHlsPrefix?
        var advertisedPlaylist = false
        var playlistBuffer = Data()
        var bufferedHttpResponse: HTTPURLResponse?
        let sendBudget = AppleProxySendBudget()
        var cancelled = false

        init(
            routeId: String,
            initialTargetUrl: URL = URL(string: "http://localhost")!,
            method: String = "GET",
            connection: NWConnection,
            policy: RedirectPolicyContext,
            rewritePlaylistUrl: ((URL) -> URL?)? = nil
        ) {
            self.routeId = routeId
            self.initialTargetUrl = initialTargetUrl
            self.method = method
            self.connection = connection
            self.policy = policy
            self.rewritePlaylistUrl = rewritePlaylistUrl
        }
    }

    fileprivate final class RangeProbe {
        let streamSession: URLSession
        let response: HTTPURLResponse
        let disposition: (URLSession.ResponseDisposition) -> Void
        let taskIdentifier: Int
        weak var task: URLSessionDataTask?
        var prefix = AppleHlsPrefix()
        var advertisedPlaylist = false

        init(streamSession: URLSession, response: HTTPURLResponse, task: URLSessionDataTask,
             disposition: @escaping (URLSession.ResponseDisposition) -> Void) {
            self.streamSession = streamSession
            self.response = response
            self.taskIdentifier = task.taskIdentifier
            self.task = task
            self.disposition = disposition
        }
    }

    private static let rangeProbeDeadline: TimeInterval = 5
    private let lock = NSLock()
    private var policyContexts: [Int: RedirectPolicyContext] = [:]
    private var streamStates: [Int: StreamTaskState] = [:]
    private var probeStates: [Int: StreamTaskState] = [:]
    private var defaultPolicy: RedirectPolicyContext?
    fileprivate weak var probeSession: URLSession?

    init(defaultPolicy: RedirectPolicyContext? = nil) {
        self.defaultPolicy = defaultPolicy
        super.init()
    }

    func registerTaskPolicy(
        taskIdentifier: Int,
        initialOrigin: AppleStreamSecurity.NormalizedOrigin?,
        customAuthHeaderNames: Set<String> = []
    ) {
        lock.lock()
        policyContexts[taskIdentifier] = RedirectPolicyContext(
            initialOrigin: initialOrigin,
            customAuthHeaderNames: customAuthHeaderNames
        )
        lock.unlock()
    }

    func unregisterTaskPolicy(taskIdentifier: Int) {
        lock.lock()
        policyContexts.removeValue(forKey: taskIdentifier)
        streamStates.removeValue(forKey: taskIdentifier)
        lock.unlock()
    }

    fileprivate func registerStreamState(_ state: StreamTaskState, for task: URLSessionDataTask) {
        lock.lock()
        state.task = task
        policyContexts[task.taskIdentifier] = state.policy
        streamStates[task.taskIdentifier] = state
        lock.unlock()
    }

    fileprivate func cancelAllStreams(forRouteId routeId: String) {
        lock.lock()
        let matching = streamStates.values.filter { $0.routeId == routeId }
        lock.unlock()
        for state in matching {
            cancelStream(state)
            state.connection.cancel()
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        _ = response
        lock.lock()
        let isProbe = session === probeSession
        let registered = isProbe ? probeStates[task.taskIdentifier]?.policy :
            (policyContexts[task.taskIdentifier] ?? defaultPolicy)
        lock.unlock()
        if isProbe && registered == nil {
            completionHandler(nil)
            return
        }

        let effectiveOrigin = registered?.initialOrigin
            ?? task.originalRequest?.url.flatMap(AppleStreamSecurity.NormalizedOrigin.init(url:))
        let initialTargetIsLan = registered?.initialTargetIsLan
            ?? (task.originalRequest?.url.map(AppleStreamSecurity.isPrivateOrLanUrl) ?? false)
        let customHeaders = registered?.customAuthHeaderNames ?? []

        let sanitized = AppleStreamSecurity.sanitizedRedirectRequest(
            initialOrigin: effectiveOrigin,
            initialTargetIsLan: initialTargetIsLan,
            redirectedRequest: request,
            customAuthHeaderNames: customHeaders
        )
        completionHandler(sanitized)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        if session === probeSession {
            guard let probe = rangeProbe(for: dataTask), let prefixResponse = response as? HTTPURLResponse,
                  let finalUrl = prefixResponse.url, Self.isMatchingPrefix(prefixResponse, for: probe.response) else {
                completionHandler(.cancel)
                finishRangeProbe(task: dataTask, kind: .ambiguous)
                return
            }
            probe.advertisedPlaylist = AppleHlsPrefix.isAdvertised(
                contentType: prefixResponse.value(forHTTPHeaderField: "Content-Type") ?? "", finalUrl: finalUrl
            )
            completionHandler(.allow)
            return
        }

        lock.lock()
        let state = streamStates[dataTask.taskIdentifier]
        let cancelled = state?.cancelled ?? true
        lock.unlock()

        guard let state, !cancelled else {
            completionHandler(.cancel)
            return
        }

        guard let httpResp = response as? HTTPURLResponse else {
            completionHandler(.cancel)
            state.connection.cancel()
            return
        }

        if state.expectsPlaylist &&
            (httpResp.statusCode != 200 || httpResp.value(forHTTPHeaderField: "Content-Range") != nil) {
            rejectResponse(state)
            completionHandler(.cancel)
            return
        }
        if state.rewritePlaylistUrl != nil && state.method == "GET" &&
            (200...299).contains(httpResp.statusCode) {
            let finalUrl = httpResp.url ?? state.initialTargetUrl
            let contentType = httpResp.value(forHTTPHeaderField: "Content-Type") ?? ""
            state.advertisedPlaylist = state.expectsPlaylist ||
                AppleHlsPrefix.isAdvertised(contentType: contentType, finalUrl: finalUrl)
            if state.advertisedPlaylist {
                guard Self.canBufferPlaylist(httpResp) else {
                    if httpResp.statusCode == 206 {
                        switch reloadFullPlaylist(
                            session: session,
                            replacing: dataTask,
                            response: httpResp,
                            state: state
                        ) {
                        case .reloaded, .cancelled:
                            completionHandler(.cancel)
                            return
                        case .ineligible:
                            break
                        }
                    }
                    rejectResponse(state)
                    completionHandler(.cancel)
                    return
                }
            } else if httpResp.statusCode == 206 && !Self.canBufferPlaylist(httpResp) &&
                Self.needsByteZeroRangeProbe(httpResp) {
                // Short byte-zero probes (e.g. AVPlayer bytes=0-1), missing Content-Range,
                // or non-zero 206 seeks cannot reliably distinguish an unlabelled playlist
                // from ordinary media without probing the byte-zero prefix.
                if !AppleHlsPrefix.isExplicitMediaType(contentType) {
                    startRangeProbe(session, task: dataTask, state: state, response: httpResp,
                                    disposition: completionHandler)
                    return
                }
                state.headersSent = true
                send(Self.buildHttpResponseHeaderBlock(from: httpResp), state: state, task: dataTask)
                completionHandler(.allow)
                return
            }
            state.prefix = AppleHlsPrefix()
            state.bufferedHttpResponse = httpResp
        } else {
            state.headersSent = true
            send(Self.buildHttpResponseHeaderBlock(from: httpResp), state: state, task: dataTask)
        }
        completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !data.isEmpty else { return }
        if session === probeSession {
            guard let probe = rangeProbe(for: dataTask) else { return }
            var kind = probe.prefix.observe(data)
            if kind == .ordinary && probe.advertisedPlaylist { kind = .ambiguous }
            if kind != .needMore { finishRangeProbe(task: dataTask, kind: kind) }
            return
        }

        lock.lock()
        let state = streamStates[dataTask.taskIdentifier]
        let cancelled = state?.cancelled ?? true
        lock.unlock()
        guard let state, !cancelled else { return }

        if let response = state.bufferedHttpResponse {
            if var prefix = state.prefix {
                let earlier = prefix.bytes
                switch prefix.observe(data) {
                case .needMore:
                    state.prefix = prefix
                case .ambiguous:
                    rejectResponse(state)
                case .ordinary:
                    guard !state.advertisedPlaylist else {
                        rejectResponse(state)
                        return
                    }
                    state.prefix = nil
                    state.bufferedHttpResponse = nil
                    state.headersSent = true
                    var headerAndPrefix = Self.buildHttpResponseHeaderBlock(from: response)
                    headerAndPrefix.append(earlier)
                    send(headerAndPrefix, state: state, task: dataTask)
                    send(data, state: state, task: dataTask)
                case .playlist:
                    guard Self.canBufferPlaylist(response) else {
                        if response.statusCode == 206 {
                            switch reloadFullPlaylist(
                                session: session,
                                replacing: dataTask,
                                response: response,
                                state: state
                            ) {
                            case .reloaded:
                                dataTask.cancel()
                                return
                            case .cancelled:
                                return
                            case .ineligible:
                                break
                            }
                        }
                        rejectResponse(state)
                        return
                    }
                    state.prefix = nil
                    state.playlistBuffer = earlier
                    appendPlaylist(data, state: state)
                }
            } else {
                appendPlaylist(data, state: state)
            }
        } else {
            send(data, state: state, task: dataTask)
        }
    }

    private enum PlaylistReloadOutcome {
        case reloaded
        case cancelled
        case ineligible
    }

    private static func byteRange(_ response: HTTPURLResponse) -> AppleHlsPrefix.ByteRange? {
        AppleHlsPrefix.ByteRange(response.value(forHTTPHeaderField: "Content-Range"))
    }

    private static func needsByteZeroRangeProbe(_ response: HTTPURLResponse) -> Bool {
        guard let range = byteRange(response) else { return true }
        if range.first != 0 { return true }
        let requiredLast: Int64
        if let total = range.total {
            requiredLast = min(Int64(63), max(Int64(0), total - 1))
        } else {
            requiredLast = 63
        }
        return range.last < requiredLast
    }

    private func reloadFullPlaylist(
        session: URLSession,
        replacing dataTask: URLSessionDataTask,
        response: HTTPURLResponse,
        state: StreamTaskState
    ) -> PlaylistReloadOutcome {
        guard !state.expectsPlaylist,
              dataTask.originalRequest?.value(forHTTPHeaderField: "Range") != nil else {
            return .ineligible
        }
        if let total = Self.byteRange(response)?.total,
           total > Int64(AppleHlsPrefix.maximumPlaylistBytes) {
            return .ineligible
        }
        guard let request = Self.followupRequest(
            for: dataTask,
            response: response,
            policy: state.policy,
            range: nil
        ) else {
            return .ineligible
        }
        let replacement = session.dataTask(with: request)
        lock.lock()
        guard !state.cancelled, state.task === dataTask else {
            lock.unlock()
            replacement.cancel()
            return .cancelled
        }
        streamStates.removeValue(forKey: dataTask.taskIdentifier)
        policyContexts.removeValue(forKey: dataTask.taskIdentifier)
        state.expectsPlaylist = true
        state.prefix = nil
        state.bufferedHttpResponse = nil
        state.playlistBuffer.removeAll(keepingCapacity: false)
        state.task = replacement
        streamStates[replacement.taskIdentifier] = state
        policyContexts[replacement.taskIdentifier] = state.policy
        lock.unlock()
        replacement.resume()
        return .reloaded
    }

    private static func isMatchingPrefix(_ probe: HTTPURLResponse, for original: HTTPURLResponse) -> Bool {
        guard probe.url == original.url else { return false }
        let probeTotal: Int64?
        switch probe.statusCode {
        case 200:
            guard probe.value(forHTTPHeaderField: "Content-Range") == nil else { return false }
            probeTotal = probe.expectedContentLength >= 0 ? probe.expectedContentLength : nil
        case 206:
            guard let prefixRange = byteRange(probe), prefixRange.first == 0 else { return false }
            probeTotal = prefixRange.total
        default:
            return false
        }
        if let originalTotal = byteRange(original)?.total, let probeTotal, originalTotal != probeTotal {
            return false
        }
        for name in ["ETag", "Last-Modified"] {
            if let originalValue = original.value(forHTTPHeaderField: name),
               let probeValue = probe.value(forHTTPHeaderField: name), originalValue != probeValue {
                return false
            }
        }
        let originalEncoding = original.value(forHTTPHeaderField: "Content-Encoding")?.lowercased() ?? "identity"
        let probeEncoding = probe.value(forHTTPHeaderField: "Content-Encoding")?.lowercased() ?? "identity"
        return originalEncoding == probeEncoding
    }

    private static func followupRequest(for task: URLSessionDataTask, response: HTTPURLResponse,
                                        policy: RedirectPolicyContext, range: String?) -> URLRequest? {
        guard let finalUrl = response.url,
              var request = (task.currentRequest ?? task.originalRequest) else { return nil }
        request.url = finalUrl
        request.setValue(range, forHTTPHeaderField: "Range")
        request.setValue(nil, forHTTPHeaderField: "If-Range")
        request.setValue(nil, forHTTPHeaderField: "If-None-Match")
        request.setValue(nil, forHTTPHeaderField: "If-Modified-Since")
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        return AppleStreamSecurity.sanitizedRedirectRequest(
            initialOrigin: policy.initialOrigin,
            initialTargetIsLan: policy.initialTargetIsLan,
            redirectedRequest: request,
            customAuthHeaderNames: policy.customAuthHeaderNames
        )
    }

    private func startRangeProbe(
        _ session: URLSession, task: URLSessionDataTask, state: StreamTaskState, response: HTTPURLResponse,
        disposition: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let range = "bytes=0-\(AppleHlsPrefix.maximumPrefixBytes - 1)"
        guard let probeSession, var request = Self.followupRequest(for: task, response: response,
                                                                  policy: state.policy, range: range) else {
            rejectResponse(state)
            disposition(.cancel)
            return
        }
        request.timeoutInterval = Self.rangeProbeDeadline
        let probeTask = probeSession.dataTask(with: request)
        lock.lock()
        guard !state.cancelled else {
            lock.unlock()
            probeTask.cancel()
            disposition(.cancel)
            return
        }
        state.rangeProbe = RangeProbe(streamSession: session, response: response, task: probeTask,
                                      disposition: disposition)
        probeStates[probeTask.taskIdentifier] = state
        lock.unlock()

        // The separate connection pool lets the probe run while the original 206 is paused at its headers.
        probeTask.resume()
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + Self.rangeProbeDeadline) {
            [weak self, weak probeTask, weak probeSession] in
            probeSession?.delegateQueue.addOperation { [weak self, weak probeTask] in
                guard let probeTask else { return }
                self?.finishRangeProbe(task: probeTask, kind: .ambiguous)
            }
        }
    }

    private func rangeProbe(for task: URLSessionTask) -> RangeProbe? {
        lock.lock()
        defer { lock.unlock() }
        return probeStates[task.taskIdentifier]?.rangeProbe
    }

    // The caller holds lock. Only one callback can take the original response disposition.
    private func removeRangeProbe(from state: StreamTaskState) -> RangeProbe? {
        let probe = state.rangeProbe
        state.rangeProbe = nil
        if let probe { probeStates.removeValue(forKey: probe.taskIdentifier) }
        return probe
    }

    private func finishRangeProbe(task: URLSessionTask, kind: AppleHlsPrefix.Kind) {
        lock.lock()
        guard let state = probeStates[task.taskIdentifier], let probe = removeRangeProbe(from: state) else {
            lock.unlock()
            return
        }
        let originalTask = state.task
        lock.unlock()

        task.cancel()
        guard let originalTask else {
            probe.disposition(.cancel)
            return
        }
        if kind == .ordinary {
            state.headersSent = true
            send(Self.buildHttpResponseHeaderBlock(from: probe.response), state: state, task: originalTask)
            probe.disposition(.allow)
        } else if kind == .playlist,
                  let request = Self.followupRequest(for: originalTask, response: probe.response,
                                                     policy: state.policy, range: nil) {
            let replacement = probe.streamSession.dataTask(with: request)
            lock.lock()
            guard !state.cancelled else {
                lock.unlock()
                replacement.cancel()
                probe.disposition(.cancel)
                return
            }
            streamStates.removeValue(forKey: originalTask.taskIdentifier)
            policyContexts.removeValue(forKey: originalTask.taskIdentifier)
            state.expectsPlaylist = true
            state.task = replacement
            streamStates[replacement.taskIdentifier] = state
            policyContexts[replacement.taskIdentifier] = state.policy
            lock.unlock()
            probe.disposition(.cancel)
            replacement.resume()
        } else {
            rejectResponse(state)
            probe.disposition(.cancel)
        }
    }

    private static func canBufferPlaylist(_ response: HTTPURLResponse) -> Bool {
        AppleHlsPrefix.canBuffer(
            expectedLength: response.expectedContentLength,
            status: response.statusCode,
            contentRange: response.value(forHTTPHeaderField: "Content-Range")
        )
    }

    private func appendPlaylist(_ data: Data, state: StreamTaskState) {
        guard data.count <= AppleHlsPrefix.maximumPlaylistBytes - state.playlistBuffer.count else {
            rejectResponse(state)
            return
        }
        state.playlistBuffer.append(data)
    }

    private func rejectResponse(_ state: StreamTaskState) {
        cancelStream(state)
        Self.sendBadGateway(to: state.connection)
    }

    fileprivate func cancelStream(_ state: StreamTaskState) {
        lock.lock()
        state.cancelled = true
        let probe = removeRangeProbe(from: state)
        let task = state.task
        lock.unlock()
        state.sendBudget.stop()
        probe?.task?.cancel()
        probe?.disposition(.cancel)
        task?.cancel()
    }

    private func send(_ data: Data, state: StreamTaskState, task: URLSessionDataTask) {
        guard state.sendBudget.admit(data.count, suspend: { task.suspend() }) else {
            cancelStream(state)
            state.connection.cancel()
            return
        }
        state.connection.send(content: data, completion: .contentProcessed { [weak self, weak state, weak task] error in
            guard let state, let task else { return }
            if error != nil {
                self?.cancelStream(state)
                state.connection.cancel()
            } else {
                state.sendBudget.complete(data.count, resume: { task.resume() })
            }
        })
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if session === probeSession {
            finishRangeProbe(task: task, kind: .ambiguous)
            return
        }
        lock.lock()
        let state = streamStates.removeValue(forKey: task.taskIdentifier)
        policyContexts.removeValue(forKey: task.taskIdentifier)
        let cancelled = state?.cancelled ?? true
        let probe = state.flatMap { removeRangeProbe(from: $0) }
        lock.unlock()

        probe?.task?.cancel()
        probe?.disposition(.cancel)
        guard let state, !cancelled else { return }
        state.sendBudget.stop()
        if probe != nil || (error != nil && !state.headersSent) {
            Self.sendBadGateway(to: state.connection)
            return
        }

        if let response = state.bufferedHttpResponse {
            if let prefix = state.prefix {
                guard !state.advertisedPlaylist,
                      !(response.statusCode == 206 && !Self.canBufferPlaylist(response)) else {
                    Self.sendBadGateway(to: state.connection)
                    return
                }
                // The complete response ended before a playlist could be identified.
                var payload = Self.buildHttpResponseHeaderBlock(from: response)
                payload.append(prefix.bytes)
                Self.sendFinal(payload, to: state.connection)
                return
            }

            guard let original = String(data: state.playlistBuffer, encoding: .utf8),
                  let rewrite = state.rewritePlaylistUrl else {
                Self.sendBadGateway(to: state.connection)
                return
            }
            let text = original.trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\u{FEFF}")))
            guard text.hasPrefix("#EXTM3U") else {
                Self.sendBadGateway(to: state.connection)
                return
            }
            let finalUrl = response.url ?? state.initialTargetUrl
            let payload = Data(AppleOriginBoundAuthProxy.rewriteHlsPlaylist(
                text,
                playlistUrl: finalUrl,
                rewriteUri: rewrite
            ).utf8)
            guard payload.count <= AppleHlsPrefix.maximumPlaylistBytes else {
                Self.sendBadGateway(to: state.connection)
                return
            }
            // The rewritten body is a complete, fresh playlist. It no longer
            // matches an upstream range, content encoding, or byte count.
            var result = Data("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: \(payload.count)\r\nConnection: close\r\n\r\n".utf8)
            result.append(payload)
            Self.sendFinal(result, to: state.connection)
            return
        }

        Self.sendFinal(nil, to: state.connection)
    }

    private static func sendBadGateway(to connection: NWConnection) {
        sendFinal(Data("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8), to: connection)
    }

    private static func sendFinal(_ data: Data?, to connection: NWConnection) {
        connection.send(content: data, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
            connection.cancel()
        })
    }

    static func buildHttpResponseHeaderBlock(from response: HTTPURLResponse) -> Data {
        let statusCode = response.statusCode
        let reason = HTTPURLResponse.localizedString(forStatusCode: statusCode)
        var headerText = "HTTP/1.1 \(statusCode) \(reason)\r\n"
        let contentEncoding = response.value(forHTTPHeaderField: "Content-Encoding")?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        let hasNonIdentityEncoding = contentEncoding.map { !$0.isEmpty && $0 != "identity" } ?? false
        let forwardedNames: Set<String> = hasNonIdentityEncoding
            ? ["content-type", "accept-ranges", "retry-after"]
            : ["content-type", "content-length", "content-range", "accept-ranges", "retry-after"]
        for (rawKey, rawVal) in response.allHeaderFields {
            guard let key = rawKey as? String,
                  let val = rawVal as? String else { continue }
            let lower = key.lowercased()
            if forwardedNames.contains(lower) {
                let cleanKey = key.replacingOccurrences(of: "\r", with: "").replacingOccurrences(of: "\n", with: "")
                let cleanVal = val.replacingOccurrences(of: "\r", with: "").replacingOccurrences(of: "\n", with: "")
                headerText += "\(cleanKey): \(cleanVal)\r\n"
            }
        }
        headerText += "Connection: close\r\n\r\n"
        return Data(headerText.utf8)
    }
}

/// Loopback-only HTTP/1.1 proxy backed by `URLSession` + `AppleOriginBoundRedirectDelegate`
/// so `libmpv` never receives credential headers directly and never leaks credentials on cross-origin redirects.
final class AppleOriginBoundAuthProxy {
    struct RegisteredRoute {
        let routeId: String
        let proxyUrl: URL
    }

    private struct RouteEntry {
        let targetUrl: URL
        let initialTail: String
        let initialOrigin: AppleStreamSecurity.NormalizedOrigin
        let initialTargetIsLan: Bool
        let headers: [String: String]
        let customAuthHeaderNames: Set<String>
    }

    static let shared = AppleOriginBoundAuthProxy()
    private static let logger = Logger(subsystem: "com.dialbird.app", category: "AppleOriginBoundAuthProxy")

    private let lock = NSLock()
    private let queue = DispatchQueue(label: "com.dialbird.auth.proxy", qos: .userInitiated)
    private let delegateQueue: OperationQueue
    private let delegate = AppleOriginBoundRedirectDelegate()
    private let session: URLSession
    private let probeSession: URLSession
    private var listener: NWListener?
    private var port: UInt16 = 0
    private let proxySecret = UUID().uuidString.replacingOccurrences(of: "-", with: "")
    private var routes: [String: RouteEntry] = [:]

    init(configuration config: URLSessionConfiguration = .ephemeral) {
        let opQueue = OperationQueue()
        opQueue.name = "com.dialbird.auth.proxy.session"
        // URLSession delivers body blocks in order on a serial delegate queue.
        opQueue.maxConcurrentOperationCount = 1
        self.delegateQueue = opQueue

        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = 30
        self.session = URLSession(configuration: config, delegate: delegate, delegateQueue: opQueue)
        self.probeSession = URLSession(configuration: config, delegate: delegate, delegateQueue: opQueue)
        delegate.probeSession = probeSession
    }

    deinit {
        listener?.cancel()
        probeSession.invalidateAndCancel()
        session.invalidateAndCancel()
    }

    static func shouldProxy(url: URL, headers: [String: String], customAuthHeaderNames: Set<String> = []) -> Bool {
        guard AppleStreamSecurity.NormalizedOrigin(url: url) != nil else { return false }
        return AppleStreamSecurity.hasSensitiveOrCustomAuthHeaders(headers, customAuthHeaderNames: customAuthHeaderNames)
    }

    func registerRoute(
        targetUrl: URL,
        headers: [String: String],
        customAuthHeaderNames: Set<String> = []
    ) -> RegisteredRoute? {
        guard let origin = AppleStreamSecurity.NormalizedOrigin(url: targetUrl) else { return nil }
        ensureStarted()

        for _ in 0..<40 {
            lock.lock()
            let currentPort = port
            lock.unlock()
            if currentPort != 0 { break }
            Thread.sleep(forTimeInterval: 0.025)
        }

        lock.lock()
        let boundPort = port
        guard boundPort != 0 else {
            lock.unlock()
            Self.logger.error("Origin-bound auth proxy failed to bind loopback listener")
            return nil
        }

        let tail = Self.safePathTail(for: targetUrl)

        let routeId = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        routes[routeId] = RouteEntry(
            targetUrl: targetUrl,
            initialTail: tail,
            initialOrigin: origin,
            initialTargetIsLan: AppleStreamSecurity.isPrivateOrLanUrl(targetUrl),
            headers: headers,
            customAuthHeaderNames: customAuthHeaderNames
        )
        lock.unlock()

        guard let proxyUrl = makeEncodedProxyUrl(boundPort: boundPort, routeId: routeId, targetUrl: targetUrl) else {
            revokeRoute(routeId)
            return nil
        }
        return RegisteredRoute(routeId: routeId, proxyUrl: proxyUrl)
    }

    static func encodeProxyTarget(_ url: URL) -> String {
        Data(url.absoluteString.utf8)
            .base64EncodedString()
            .replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_")
            .replacingOccurrences(of: "=", with: "")
    }

    static func decodeProxyTarget(_ encoded: String) -> URL? {
        guard !encoded.isEmpty else { return nil }
        var base64 = encoded
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
        let rem = base64.count % 4
        if rem != 0 {
            base64 += String(repeating: "=", count: 4 - rem)
        }
        guard let data = Data(base64Encoded: base64),
              let str = String(data: data, encoding: .utf8),
              let url = URL(string: str),
              AppleStreamSecurity.NormalizedOrigin(url: url) != nil else {
            return nil
        }
        return url
    }

    private static func safePathTail(for url: URL) -> String {
        let rawLast = url.lastPathComponent
        let safeLast = rawLast.filter { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "." || $0 == "_" || $0 == "-") }
        return safeLast.isEmpty ? "stream" : safeLast
    }

    private func makeEncodedProxyUrl(boundPort: UInt16, routeId: String, targetUrl: URL) -> URL? {
        let encodedTarget = Self.encodeProxyTarget(targetUrl)
        let tail = Self.safePathTail(for: targetUrl)
        return URL(string: "http://127.0.0.1:\(boundPort)/\(proxySecret)/\(routeId)/u/\(encodedTarget)/\(tail)")
    }

    static func rewriteHlsPlaylist(
        _ playlistText: String,
        playlistUrl: URL,
        rewriteUri: (URL) -> URL?
    ) -> String {
        let lineBreak = playlistText.contains("\r\n") ? "\r\n" : "\n"
        let lines = playlistText.replacingOccurrences(of: "\r\n", with: "\n").components(separatedBy: "\n")
        let uriAttrRegex = try? NSRegularExpression(pattern: #"URI="([^"]+)""#, options: [])
        var outLines: [String] = []
        outLines.reserveCapacity(lines.count)

        for rawLine in lines {
            let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty {
                outLines.append("")
                continue
            }
            if trimmed.hasPrefix("#") {
                if let regex = uriAttrRegex {
                    let nsLine = rawLine as NSString
                    let matches = regex.matches(in: rawLine, options: [], range: NSRange(location: 0, length: nsLine.length))
                    if !matches.isEmpty {
                        var rewrittenLine = rawLine
                        var blockedTag = false
                        for match in matches.reversed() {
                            guard match.numberOfRanges >= 2 else { continue }
                            let uriRange = match.range(at: 1)
                            let rawUri = nsLine.substring(with: uriRange)
                            if let resolved = URL(string: rawUri, relativeTo: playlistUrl)?.absoluteURL,
                               AppleStreamSecurity.NormalizedOrigin(url: resolved) != nil,
                               !AppleStreamSecurity.isLoopbackOrMetadataHost(resolved.host ?? ""),
                               let proxied = rewriteUri(resolved) {
                                rewrittenLine = (rewrittenLine as NSString).replacingCharacters(in: uriRange, with: proxied.absoluteString)
                            } else {
                                blockedTag = true
                                break
                            }
                        }
                        if blockedTag {
                            outLines.append("#EXT-X-COMMENT:blocked-unsafe-uri")
                        } else {
                            outLines.append(rewrittenLine)
                        }
                        continue
                    }
                }
                outLines.append(rawLine)
                continue
            }
            if let resolved = URL(string: trimmed, relativeTo: playlistUrl)?.absoluteURL,
               AppleStreamSecurity.NormalizedOrigin(url: resolved) != nil,
               !AppleStreamSecurity.isLoopbackOrMetadataHost(resolved.host ?? ""),
               let proxied = rewriteUri(resolved) {
                outLines.append(proxied.absoluteString)
            } else {
                outLines.append("#EXT-X-COMMENT:blocked-unsafe-uri")
            }
        }
        return outLines.joined(separator: lineBreak)
    }

    func revokeRoute(_ routeId: String?) {
        guard let routeId, !routeId.isEmpty else { return }
        lock.lock()
        routes.removeValue(forKey: routeId)
        lock.unlock()
        delegate.cancelAllStreams(forRouteId: routeId)
    }

    private func ensureStarted() {
        lock.lock()
        if listener != nil {
            lock.unlock()
            return
        }
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: .any)
        guard let nwListener = try? NWListener(using: params) else {
            lock.unlock()
            return
        }
        nwListener.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            if case .ready = state, let actual = nwListener.port?.rawValue {
                self.lock.lock()
                self.port = actual
                self.lock.unlock()
            } else if case .failed = state {
                self.lock.lock()
                if self.listener === nwListener {
                    self.listener = nil
                    self.port = 0
                }
                self.lock.unlock()
            }
        }
        nwListener.newConnectionHandler = { [weak self] conn in
            self?.handleConnection(conn)
        }
        listener = nwListener
        lock.unlock()
        nwListener.start(queue: queue)
    }

    private func handleConnection(_ conn: NWConnection) {
        conn.start(queue: queue)
        receiveHeaderBlock(conn: conn, accumulated: Data())
    }

    private func receiveHeaderBlock(conn: NWConnection, accumulated: Data) {
        let delimiter = Data("\r\n\r\n".utf8)
        conn.receive(minimumIncompleteLength: 1, maximumLength: 16 * 1024) { [weak self] data, _, isComplete, error in
            guard let self else {
                conn.cancel()
                return
            }
            if error != nil {
                conn.cancel()
                return
            }
            var buffer = accumulated
            if let data {
                buffer.append(data)
            }
            if buffer.count > 64 * 1024 {
                self.sendSimpleErrorAndClose(conn: conn, status: "431 Request Header Fields Too Large")
                return
            }
            if let range = buffer.range(of: delimiter) {
                let headerData = buffer[..<range.lowerBound]
                self.dispatchParsedRequest(conn: conn, headerData: Data(headerData))
                return
            }
            if isComplete {
                conn.cancel()
                return
            }
            self.receiveHeaderBlock(conn: conn, accumulated: buffer)
        }
    }

    private func dispatchParsedRequest(conn: NWConnection, headerData: Data) {
        guard let raw = String(data: headerData, encoding: .utf8) else {
            sendSimpleErrorAndClose(conn: conn, status: "400 Bad Request")
            return
        }
        let lines = raw.components(separatedBy: "\r\n")
        guard let requestLine = lines.first?.split(separator: " ", omittingEmptySubsequences: true),
              requestLine.count >= 2 else {
            sendSimpleErrorAndClose(conn: conn, status: "400 Bad Request")
            return
        }

        let method = String(requestLine[0]).uppercased()
        guard method == "GET" || method == "HEAD" else {
            sendSimpleErrorAndClose(conn: conn, status: "405 Method Not Allowed")
            return
        }

        let rawTarget = String(requestLine[1])
        let trimmedTarget = rawTarget.hasPrefix("/") ? String(rawTarget.dropFirst()) : rawTarget
        let pathParts = trimmedTarget.split(separator: "/", maxSplits: 2, omittingEmptySubsequences: false).map(String.init)
        guard pathParts.count >= 2, pathParts[0] == proxySecret else {
            sendSimpleErrorAndClose(conn: conn, status: "403 Forbidden")
            return
        }

        let routeId = pathParts[1]
        lock.lock()
        let entry = routes[routeId]
        let boundPort = port
        lock.unlock()
        guard let entry else {
            sendSimpleErrorAndClose(conn: conn, status: "404 Not Found")
            return
        }

        let rangeHeader = lines.first(where: { $0.lowercased().hasPrefix("range:") })?
            .split(separator: ":", maxSplits: 1)
            .last?
            .trimmingCharacters(in: .whitespacesAndNewlines)

        let resolvedTargetUrl: URL
        if pathParts.count >= 3, !pathParts[2].isEmpty {
            let remainderParts = pathParts[2].split(separator: "/", maxSplits: 2, omittingEmptySubsequences: false).map(String.init)
            if remainderParts.count >= 2, remainderParts[0] == "u" {
                guard let decoded = Self.decodeProxyTarget(remainderParts[1]) else {
                    sendSimpleErrorAndClose(conn: conn, status: "403 Forbidden")
                    return
                }
                resolvedTargetUrl = decoded
            } else if pathParts[2] != entry.initialTail {
                guard let relativeResolved = URL(string: pathParts[2], relativeTo: entry.targetUrl)?.absoluteURL,
                      AppleStreamSecurity.NormalizedOrigin(url: relativeResolved) != nil else {
                    sendSimpleErrorAndClose(conn: conn, status: "403 Forbidden")
                    return
                }
                resolvedTargetUrl = relativeResolved
            } else {
                resolvedTargetUrl = entry.targetUrl
            }
        } else {
            resolvedTargetUrl = entry.targetUrl
        }

        guard AppleStreamSecurity.NormalizedOrigin(url: resolvedTargetUrl) != nil,
              !AppleStreamSecurity.isLoopbackOrMetadataHost(resolvedTargetUrl.host ?? "") else {
            sendSimpleErrorAndClose(conn: conn, status: "403 Forbidden")
            return
        }
        if !entry.initialTargetIsLan && AppleStreamSecurity.isPrivateOrLanUrl(resolvedTargetUrl) {
            sendSimpleErrorAndClose(conn: conn, status: "403 Forbidden")
            return
        }

        let upstreamRequest = AppleStreamSecurity.buildUpstreamRequest(
            targetUrl: resolvedTargetUrl,
            initialOrigin: entry.initialOrigin,
            initialHeaders: entry.headers,
            customAuthHeaderNames: entry.customAuthHeaderNames,
            method: method,
            rangeHeader: rangeHeader
        )

        let dataTask = session.dataTask(with: upstreamRequest)
        let streamState = AppleOriginBoundRedirectDelegate.StreamTaskState(
            routeId: routeId,
            initialTargetUrl: resolvedTargetUrl,
            method: method,
            connection: conn,
            policy: AppleOriginBoundRedirectDelegate.RedirectPolicyContext(
                initialOrigin: entry.initialOrigin,
                initialTargetIsLan: entry.initialTargetIsLan,
                customAuthHeaderNames: entry.customAuthHeaderNames
            ),
            rewritePlaylistUrl: { [weak self] target in
                guard let self, boundPort != 0 else { return nil }
                if !entry.initialTargetIsLan && AppleStreamSecurity.isPrivateOrLanUrl(target) {
                    return nil
                }
                return self.makeEncodedProxyUrl(boundPort: boundPort, routeId: routeId, targetUrl: target)
            }
        )
        delegate.registerStreamState(streamState, for: dataTask)

        conn.stateUpdateHandler = { [weak delegate = self.delegate, weak streamState] newState in
            switch newState {
            case .cancelled, .failed:
                guard let streamState else { return }
                delegate?.cancelStream(streamState)
            default:
                break
            }
        }
        dataTask.resume()
    }

    private func sendSimpleErrorAndClose(conn: NWConnection, status: String) {
        let payload = Data("HTTP/1.1 \(status)\r\nConnection: close\r\n\r\n".utf8)
        conn.send(content: payload, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
            conn.cancel()
        })
    }
}

/// Serialized per-holder lifecycle coordinator ensuring in-flight `mpv_set_property`/`mpv_command`/render
/// accesses and the `mpv_wait_event` loop fully drain BEFORE `mpv_render_context_free` and `mpv_terminate_destroy`.
final class AppleMpvLifecycleCoordinator {
    enum State: Equatable {
        case idle
        case active
        case tearingDown
    }

    struct AttachedResources {
        let handle: OpaquePointer
        let renderContext: OpaquePointer?
        let wakeupHandle: (OpaquePointer) -> Void
        let freeRenderContext: ((OpaquePointer) -> Void)?
        let destroyHandle: (OpaquePointer) -> Void
    }

    private let condition = NSCondition()
    private let teardownQueue: DispatchQueue
    private let teardownQueueKey = DispatchSpecificKey<UInt8>()
    private let eventLoopQueue: DispatchQueue
    private let eventLoopQueueKey = DispatchSpecificKey<UInt8>()

    private var state: State = .idle
    private var generation: UInt64 = 0
    private var currentResources: AttachedResources?
    private var inFlightAccessCount: Int = 0
    private var eventLoopActive: Bool = false

    init(labelSuffix: String = UUID().uuidString) {
        self.teardownQueue = DispatchQueue(label: "com.dialbird.mpv.teardown.\(labelSuffix)", qos: .userInitiated)
        self.eventLoopQueue = DispatchQueue(label: "com.dialbird.mpv.events.\(labelSuffix)", qos: .userInitiated)
        self.teardownQueue.setSpecific(key: teardownQueueKey, value: 1)
        self.eventLoopQueue.setSpecific(key: eventLoopQueueKey, value: 1)
    }

    var currentState: State {
        condition.lock()
        defer { condition.unlock() }
        return state
    }

    var isActive: Bool {
        currentState == .active
    }

    @discardableResult
    func attach(resources: AttachedResources) -> UInt64 {
        condition.lock()
        while state == .tearingDown {
            condition.wait()
        }
        generation &+= 1
        currentResources = resources
        state = .active
        let gen = generation
        condition.unlock()
        return gen
    }

    func withActiveHandle<T>(_ body: (OpaquePointer) -> T) -> T? {
        condition.lock()
        guard state == .active, let handle = currentResources?.handle else {
            condition.unlock()
            return nil
        }
        inFlightAccessCount += 1
        condition.unlock()

        defer {
            condition.lock()
            inFlightAccessCount -= 1
            if inFlightAccessCount == 0 {
                condition.broadcast()
            }
            condition.unlock()
        }
        return body(handle)
    }

    func withActiveRenderContext<T>(_ body: (OpaquePointer) -> T) -> T? {
        condition.lock()
        guard state == .active, let renderContext = currentResources?.renderContext else {
            condition.unlock()
            return nil
        }
        inFlightAccessCount += 1
        condition.unlock()

        defer {
            condition.lock()
            inFlightAccessCount -= 1
            if inFlightAccessCount == 0 {
                condition.broadcast()
            }
            condition.unlock()
        }
        return body(renderContext)
    }

    func runEventLoop(
        generation expectedGen: UInt64,
        body: @escaping (_ handle: OpaquePointer, _ shouldContinue: @escaping () -> Bool) -> Void
    ) {
        condition.lock()
        guard state == .active, generation == expectedGen, let handle = currentResources?.handle else {
            condition.unlock()
            return
        }
        eventLoopActive = true
        condition.unlock()

        eventLoopQueue.async {
            defer {
                self.condition.lock()
                self.eventLoopActive = false
                self.condition.broadcast()
                self.condition.unlock()
            }
            body(handle) { [weak self] in
                guard let self else { return false }
                self.condition.lock()
                defer { self.condition.unlock() }
                return self.state == .active && self.generation == expectedGen
            }
        }
    }

    func teardown(waitForCompletion: Bool) {
        condition.lock()
        switch state {
        case .idle:
            condition.unlock()
            return
        case .tearingDown:
            if waitForCompletion,
               DispatchQueue.getSpecific(key: teardownQueueKey) == nil,
               DispatchQueue.getSpecific(key: eventLoopQueueKey) == nil {
                while state == .tearingDown {
                    condition.wait()
                }
            }
            condition.unlock()
            return
        case .active:
            state = .tearingDown
            let resources = currentResources
            currentResources = nil
            condition.broadcast()
            condition.unlock()

            guard let resources else {
                condition.lock()
                state = .idle
                condition.broadcast()
                condition.unlock()
                return
            }

            resources.wakeupHandle(resources.handle)

            let orderedTeardown = {
                self.condition.lock()
                while self.inFlightAccessCount > 0 || self.eventLoopActive {
                    self.condition.wait()
                }
                self.condition.unlock()

                if let ctx = resources.renderContext, let freeCtx = resources.freeRenderContext {
                    freeCtx(ctx)
                }
                resources.destroyHandle(resources.handle)

                self.condition.lock()
                self.state = .idle
                self.condition.broadcast()
                self.condition.unlock()
            }

            if waitForCompletion,
               DispatchQueue.getSpecific(key: teardownQueueKey) == nil,
               DispatchQueue.getSpecific(key: eventLoopQueueKey) == nil {
                teardownQueue.sync(execute: orderedTeardown)
            } else {
                teardownQueue.async(execute: orderedTeardown)
            }
        }
    }
}
