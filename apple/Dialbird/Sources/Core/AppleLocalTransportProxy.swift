import Foundation
import Darwin
import Network
import os
import DialbirdCore

/// URL scheme allowlist, normalized origin matching, and cross-origin credential stripping
/// helpers used by `ApplePlaybackEngine`, `AppleOriginBoundAuthProxy`, and `OriginScopedRedirectDelegate`.
enum AppleStreamSecurity {
    static let allowedPlaybackSchemes: Set<String> = [
        "http", "https", "smb", "file", "udp", "rtp", "rtsp", "rtmp", "srt"
    ]

    static let allowedNetworkMediaSchemes: Set<String> = [
        "http", "https"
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

    /// Publicly exposed standard auth header names shared with `OriginScopedRedirectDelegate`.
    static let standardAuthHeaders: Set<String> = standardAuthHeaderNames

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

    /// Strict network media URL check (`http` / `https` only; rejects `file://`, `data:`, etc.).
    /// Use for remote streams, artwork URLs, and external HTTP(S) subtitle sidecars.
    static func isAllowedNetworkMediaURLString(_ raw: String) -> Bool {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              !trimmed.contains("\r"),
              !trimmed.contains("\n"),
              !trimmed.contains("\0"),
              let url = URL(string: trimmed) else {
            return false
        }
        return isAllowedNetworkMediaURL(url)
    }

    static func isAllowedNetworkMediaURL(_ url: URL) -> Bool {
        let raw = url.absoluteString
        guard !raw.contains("\r"),
              !raw.contains("\n"),
              !raw.contains("\0"),
              let scheme = url.scheme?.lowercased(),
              allowedNetworkMediaSchemes.contains(scheme),
              let host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines),
              !host.isEmpty else {
            return false
        }
        return true
    }

    /// Validates that a `file://` URL stays strictly inside Dialbird's allowed local media containers
    /// (offline downloads, recordings, caches, or temp demo clips), preventing symlink/path traversal.
    static func isAllowedLocalMediaFileURL(_ url: URL, allowedRoots: [URL]? = nil) -> Bool {
        let raw = url.absoluteString
        guard url.isFileURL,
              !raw.contains("\r"),
              !raw.contains("\n"),
              !raw.contains("\0") else {
            return false
        }
        let resolvedPath = url.resolvingSymlinksInPath().standardizedFileURL.path
        let roots = allowedRoots ?? defaultLocalMediaRoots()
        for root in roots {
            let rootPath = root.resolvingSymlinksInPath().standardizedFileURL.path
            let prefix = rootPath.hasSuffix("/") ? rootPath : "\(rootPath)/"
            if resolvedPath.hasPrefix(prefix) {
                return true
            }
        }
        return false
    }

    private static func defaultLocalMediaRoots() -> [URL] {
        var roots: [URL] = [AppleVodDownloadManager.defaultDownloadsDirectoryURL()]
        let fm = FileManager.default
        if let appSupport = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first {
            roots.append(appSupport.appendingPathComponent("Dialbird", isDirectory: true))
        }
        if let caches = fm.urls(for: .cachesDirectory, in: .userDomainMask).first {
            roots.append(caches.appendingPathComponent("Dialbird", isDirectory: true))
        }
        roots.append(fm.temporaryDirectory)
        return roots
    }

    static func isAllowedPlaybackURLString(_ raw: String) -> Bool {
        if raw.unicodeScalars.contains(where: { $0.value == 0x0D || $0.value == 0x0A || $0.value == 0x00 }) {
            return false
        }
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              let url = URL(string: trimmed) else {
            return false
        }
        return isAllowedPlaybackURL(url)
    }

    static func isAllowedPlaybackURL(_ url: URL) -> Bool {
        let raw = url.absoluteString
        guard !raw.unicodeScalars.contains(where: { $0.value == 0x0D || $0.value == 0x0A || $0.value == 0x00 }),
              let scheme = url.scheme?.lowercased(),
              !scheme.isEmpty else {
            return false
        }
        return allowedPlaybackSchemes.contains(scheme)
    }

    static func isPrivateOrLanHostOrTunnel(_ host: String) -> Bool {
        AppleNetworkAddressPolicy.isPrivateOrLanHost(host)
            || StreamUrlResolver.shared.isPrivateLanHostString(rawHost: host)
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

    // A sidecar has its own route. Never make a different host the trusted
    // origin for credentials supplied with the main stream.
    static func subtitleHeaders(_ headers: [String: String], main: URL?, subtitle: URL) -> [String: String] {
        guard let main, isSameOrigin(main, subtitle) else { return nonSensitiveHeaders(from: headers) }
        return headers
    }

    static func isLoopbackOrMetadataHost(_ host: String) -> Bool {
        AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(host)
    }

    static func isPrivateOrLanUrl(_ url: URL) -> Bool {
        guard let host = url.host?.trimmingCharacters(in: .whitespacesAndNewlines),
              !host.isEmpty else { return false }
        return AppleNetworkAddressPolicy.isPrivateOrLanHost(host)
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
        initialHostIsSplitDnsLan: Bool = false,
        redirectedRequest: URLRequest,
        customAuthHeaderNames: Set<String> = [],
        from currentUrl: URL? = nil,
        stillSameOrigin: Bool = true,
        leftLanZone: Bool = false,
        blockHttpsDowngrade: Bool = false
    ) -> URLRequest? {
        OriginScopedRedirectDelegate.evaluateRedirect(
            from: currentUrl,
            initialOrigin: initialOrigin,
            initialTargetIsLan: initialTargetIsLan,
            initialHostIsSplitDnsLan: initialHostIsSplitDnsLan,
            stillSameOrigin: stillSameOrigin,
            leftLanZone: leftLanZone,
            newRequest: redirectedRequest,
            customAuthHeaderNames: customAuthHeaderNames,
            blockHttpsDowngrade: blockHttpsDowngrade
        ).request
    }
}

/// `URLSession` delegate enforcing multi-hop origin-bound redirect header stripping,
/// HTTPS downgrade checks, HLS/DASH manifest rewriting, and streaming HTTP chunk relay.
final class AppleOriginBoundRedirectDelegate: NSObject, URLSessionDataDelegate, URLSessionTaskDelegate, @unchecked Sendable {
    struct RedirectPolicyContext {
        let initialOrigin: AppleStreamSecurity.NormalizedOrigin?
        let initialTargetIsLan: Bool
        /// Private addresses a split-DNS origin resolved to; empty when the host itself names a LAN or public target.
        let originPinnedIps: Set<String>
        let customAuthHeaderNames: Set<String>
        let blockHttpsDowngrade: Bool
        let validateResolvedDns: Bool
        var initialHostIsSplitDnsLan: Bool { !originPinnedIps.isEmpty }

        init(
            initialOrigin: AppleStreamSecurity.NormalizedOrigin?,
            initialTargetIsLan: Bool = false,
            originPinnedIps: Set<String> = [],
            customAuthHeaderNames: Set<String>,
            blockHttpsDowngrade: Bool = false,
            validateResolvedDns: Bool = false
        ) {
            self.initialOrigin = initialOrigin
            self.initialTargetIsLan = initialTargetIsLan
            self.originPinnedIps = originPinnedIps
            self.customAuthHeaderNames = customAuthHeaderNames
            self.blockHttpsDowngrade = blockHttpsDowngrade
            self.validateResolvedDns = validateResolvedDns
        }
    }

    fileprivate struct HopProgress {
        var stillSameOrigin: Bool = true
        var leftLanZone: Bool = false
        var redirectCount: Int = 0
    }

    fileprivate enum ManifestKind {
        case none
        case hls
        case dashExplicit
        case dashCandidateXml
    }

    fileprivate final class StreamTaskState {
        let routeId: String
        let initialTargetUrl: URL
        let method: String
        let connection: NWConnection
        let policy: RedirectPolicyContext
        let rewritePlaylistUrl: ((URL) -> URL?)?
        let rewriteDashTemplateUrl: ((URL, String) -> String?)?
        weak var task: URLSessionDataTask?
        var pooledSessionLease: AppleOriginBoundAuthProxy.PooledPinnedSessionLease?
        var hopProgress = HopProgress()
        fileprivate var rangeProbe: RangeProbe?
        var expectsPlaylist = false
        var headersSent = false
        var manifestKind: ManifestKind = .none
        var prefix: AppleHlsPrefix?
        var advertisedPlaylist = false
        var playlistBuffer = Data()
        var bufferedHttpResponse: HTTPURLResponse?
        let sendBudget = AppleProxySendBudget()
        var cancelled = false

        init(
            routeId: String,
            initialTargetUrl: URL,
            method: String = "GET",
            connection: NWConnection,
            policy: RedirectPolicyContext,
            rewritePlaylistUrl: ((URL) -> URL?)? = nil,
            rewriteDashTemplateUrl: ((URL, String) -> String?)? = nil
        ) {
            self.routeId = routeId
            self.initialTargetUrl = initialTargetUrl
            self.method = method
            self.connection = connection
            self.policy = policy
            self.rewritePlaylistUrl = rewritePlaylistUrl
            self.rewriteDashTemplateUrl = rewriteDashTemplateUrl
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
        var matchesExactValidators = false

        init(streamSession: URLSession, response: HTTPURLResponse, task: URLSessionDataTask,
             disposition: @escaping (URLSession.ResponseDisposition) -> Void) {
            self.streamSession = streamSession
            self.response = response
            self.taskIdentifier = task.taskIdentifier
            self.task = task
            self.disposition = disposition
        }
    }

    private struct OrdinaryProbeKey: Hashable {
        let routeId: String
        let url: URL
        let etag: String?
        let lastModified: String?
        let totalLength: Int64?
        let contentEncoding: String
    }

    private static let ordinaryProbeCacheTtl: TimeInterval = 60
    private static let maxOrdinaryProbeCacheEntries = 64
    private static let rangeProbeDeadline: TimeInterval = 5
    private static let maxRedirects = 10
    private let lock = NSLock()
    private var policyContexts: [Int: RedirectPolicyContext] = [:]
    private var policyHopStates: [Int: HopProgress] = [:]
    private var streamStates: [ObjectIdentifier: StreamTaskState] = [:]
    private var probeStates: [ObjectIdentifier: StreamTaskState] = [:]
    private var activeStreamsByRoute: [String: [ObjectIdentifier: StreamTaskState]] = [:]
    private var ordinaryProbeCache: [OrdinaryProbeKey: TimeInterval] = [:]
    private var defaultPolicy: RedirectPolicyContext?
    fileprivate weak var ownerProxy: AppleOriginBoundAuthProxy?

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
        policyHopStates[taskIdentifier] = HopProgress()
        lock.unlock()
    }

    fileprivate func trackStreamState(_ state: StreamTaskState) {
        let stateKey = ObjectIdentifier(state)
        lock.lock()
        if !state.cancelled {
            activeStreamsByRoute[state.routeId, default: [:]][stateKey] = state
        }
        lock.unlock()
    }

    /// Caller must hold `lock`.
    private func untrackStreamStateLocked(_ state: StreamTaskState) {
        let stateKey = ObjectIdentifier(state)
        if var bucket = activeStreamsByRoute[state.routeId] {
            bucket.removeValue(forKey: stateKey)
            if bucket.isEmpty {
                activeStreamsByRoute.removeValue(forKey: state.routeId)
            } else {
                activeStreamsByRoute[state.routeId] = bucket
            }
        }
    }

    private func isProbeTask(_ task: URLSessionTask) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return probeStates[ObjectIdentifier(task)] != nil
    }

    @discardableResult
    fileprivate func registerStreamState(_ state: StreamTaskState, for task: URLSessionDataTask) -> Bool {
        let key = ObjectIdentifier(task)
        lock.lock()
        guard !state.cancelled else {
            lock.unlock()
            return false
        }
        state.task = task
        streamStates[key] = state
        activeStreamsByRoute[state.routeId, default: [:]][ObjectIdentifier(state)] = state
        lock.unlock()
        return true
    }

    fileprivate func isStreamCancelled(_ state: StreamTaskState) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return state.cancelled
    }

    fileprivate func allowPrivateLanForNextHop(_ state: StreamTaskState) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return state.policy.initialTargetIsLan && !state.hopProgress.leftLanZone
    }

    /// Atomically binds a pooled DNS-pinned route/session lease and data task to `state` under `lock`.
    /// Returns `false` if the stream was cancelled concurrently (caller must immediately cancel task & release lease).
    fileprivate func attachPinnedHop(
        state: StreamTaskState,
        task: URLSessionDataTask,
        pooledSessionLease: AppleOriginBoundAuthProxy.PooledPinnedSessionLease
    ) -> Bool {
        let key = ObjectIdentifier(task)
        lock.lock()
        guard !state.cancelled else {
            lock.unlock()
            return false
        }
        let priorLease = state.pooledSessionLease
        state.pooledSessionLease = pooledSessionLease
        state.task = task
        streamStates[key] = state
        lock.unlock()
        priorLease?.release()
        return true
    }

    fileprivate func cancelAllStreams(forRouteId routeId: String) {
        lock.lock()
        let tracked = activeStreamsByRoute.removeValue(forKey: routeId).map { Array($0.values) } ?? []
        let active = streamStates.values.filter { $0.routeId == routeId }
        ordinaryProbeCache = ordinaryProbeCache.filter { $0.key.routeId != routeId }
        lock.unlock()
        var seen = Set<ObjectIdentifier>()
        for state in tracked + active {
            if seen.insert(ObjectIdentifier(state)).inserted {
                cancelStream(state)
                state.connection.cancel()
            }
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        let taskKey = ObjectIdentifier(task)
        lock.lock()
        let probeStreamState = probeStates[taskKey]
        let isProbe = (probeStreamState != nil)
        let streamState = isProbe ? probeStreamState : streamStates[taskKey]
        let registered = streamState?.policy ?? (isProbe ? nil : (policyContexts[task.taskIdentifier] ?? defaultPolicy))
        let priorHop: HopProgress
        if let streamState {
            priorHop = streamState.hopProgress
        } else {
            priorHop = policyHopStates[task.taskIdentifier] ?? HopProgress()
        }
        let isPinnedSingleHop = (streamState?.pooledSessionLease != nil)
        lock.unlock()

        if isProbe && registered == nil {
            completionHandler(nil)
            return
        }

        // For DNS-pinned single-hop sessions, suppress automatic URLSession redirect so didReceive(response)
        // can re-resolve & re-pin the next hop cleanly on a fresh ApplePinnedHttpRoute.
        if isPinnedSingleHop {
            completionHandler(nil)
            return
        }

        if priorHop.redirectCount >= Self.maxRedirects {
            completionHandler(nil)
            return
        }

        let effectiveOrigin = registered?.initialOrigin
            ?? task.originalRequest?.url.flatMap(AppleStreamSecurity.NormalizedOrigin.init(url:))
        let initialTargetIsLan = registered?.initialTargetIsLan
            ?? (task.originalRequest?.url.map(AppleStreamSecurity.isPrivateOrLanUrl) ?? false)
        let customHeaders = registered?.customAuthHeaderNames ?? []
        let blockDowngrade = registered?.blockHttpsDowngrade ?? false

        let eval = OriginScopedRedirectDelegate.evaluateRedirect(
            from: response.url ?? task.currentRequest?.url ?? task.originalRequest?.url,
            initialOrigin: effectiveOrigin,
            initialTargetIsLan: initialTargetIsLan,
            initialHostIsSplitDnsLan: registered?.initialHostIsSplitDnsLan ?? false,
            stillSameOrigin: priorHop.stillSameOrigin,
            leftLanZone: priorHop.leftLanZone,
            newRequest: request,
            customAuthHeaderNames: customHeaders,
            blockHttpsDowngrade: blockDowngrade
        )

        guard let sanitized = eval.request else {
            completionHandler(nil)
            return
        }

        // Defense-in-depth DNS resolution validation on redirect hops for non-mock sessions.
        if registered?.validateResolvedDns == true, let targetHost = sanitized.url?.host {
            let allowPrivateForHop = initialTargetIsLan && !eval.nextLeftLanZone
            let resolution = AppleNetworkAddressPolicy.enforcingPinnedLanAddresses(
                AppleNetworkAddressPolicy.resolveUpstream(host: targetHost, allowPrivateLan: allowPrivateForHop),
                pinnedIps: registered?.originPinnedIps ?? []
            )
            guard case .approved = resolution else {
                completionHandler(nil)
                return
            }
        }

        var nextHop = priorHop
        nextHop.stillSameOrigin = eval.nextSameOrigin
        nextHop.leftLanZone = eval.nextLeftLanZone
        nextHop.redirectCount += 1

        lock.lock()
        if let streamState {
            streamState.hopProgress = nextHop
        } else {
            policyHopStates[task.taskIdentifier] = nextHop
        }
        lock.unlock()

        completionHandler(sanitized)
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let taskKey = ObjectIdentifier(dataTask)
        if isProbeTask(dataTask) {
            guard let probe = rangeProbe(for: dataTask), let prefixResponse = response as? HTTPURLResponse,
                  let finalUrl = prefixResponse.url, Self.isMatchingPrefix(prefixResponse, for: probe.response) else {
                completionHandler(.cancel)
                finishRangeProbe(task: dataTask, kind: .ambiguous)
                return
            }
            probe.advertisedPlaylist = AppleHlsPrefix.isAdvertised(
                contentType: prefixResponse.value(forHTTPHeaderField: "Content-Type") ?? "", finalUrl: finalUrl
            )
            let origEtag = probe.response.value(forHTTPHeaderField: "ETag")
            let probeEtag = prefixResponse.value(forHTTPHeaderField: "ETag")
            let origLm = probe.response.value(forHTTPHeaderField: "Last-Modified")
            let probeLm = prefixResponse.value(forHTTPHeaderField: "Last-Modified")
            probe.matchesExactValidators = (origEtag != nil || origLm != nil) &&
                origEtag == probeEtag &&
                origLm == probeLm
            completionHandler(.allow)
            return
        }

        lock.lock()
        let state = streamStates[taskKey]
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

        // Manual redirect hop following for DNS-pinned production sessions.
        if state.pooledSessionLease != nil,
           [301, 302, 303, 307, 308].contains(httpResp.statusCode),
           let locationRaw = httpResp.value(forHTTPHeaderField: "Location")?.trimmingCharacters(in: .whitespacesAndNewlines),
           !locationRaw.isEmpty {
            let currentUrl = httpResp.url ?? state.initialTargetUrl
            guard let nextUrl = URL(string: locationRaw, relativeTo: currentUrl)?.absoluteURL,
                  state.hopProgress.redirectCount < Self.maxRedirects else {
                rejectResponse(state)
                completionHandler(.cancel)
                return
            }
            var candidateReq = dataTask.currentRequest ?? dataTask.originalRequest ?? URLRequest(url: nextUrl)
            candidateReq.url = nextUrl
            if httpResp.statusCode == 303 && candidateReq.httpMethod?.uppercased() != "HEAD" {
                candidateReq.httpMethod = "GET"
            }
            let eval = OriginScopedRedirectDelegate.evaluateRedirect(
                from: currentUrl,
                initialOrigin: state.policy.initialOrigin,
                initialTargetIsLan: state.policy.initialTargetIsLan,
                initialHostIsSplitDnsLan: state.policy.initialHostIsSplitDnsLan,
                stillSameOrigin: state.hopProgress.stillSameOrigin,
                leftLanZone: state.hopProgress.leftLanZone,
                newRequest: candidateReq,
                customAuthHeaderNames: state.policy.customAuthHeaderNames,
                blockHttpsDowngrade: state.policy.blockHttpsDowngrade
            )
            guard let sanitizedNext = eval.request, let proxy = ownerProxy else {
                rejectResponse(state)
                completionHandler(.cancel)
                return
            }
            lock.lock()
            state.hopProgress.stillSameOrigin = eval.nextSameOrigin
            state.hopProgress.leftLanZone = eval.nextLeftLanZone
            state.hopProgress.redirectCount += 1
            streamStates.removeValue(forKey: taskKey)
            let oldLease = state.pooledSessionLease
            state.pooledSessionLease = nil
            lock.unlock()

            completionHandler(.cancel)
            oldLease?.release()
            proxy.launchPinnedHop(state: state, request: sanitizedNext)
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
            let isExplicitDash = AppleOriginBoundAuthProxy.isDashManifest(contentType: contentType, url: finalUrl)
            let isCandidateDashXml = !isExplicitDash && AppleOriginBoundAuthProxy.isCandidateXmlForDash(contentType: contentType)

            if isExplicitDash || isCandidateDashXml {
                guard Self.canBufferPlaylist(httpResp) else {
                    rejectResponse(state)
                    completionHandler(.cancel)
                    return
                }
                state.manifestKind = isExplicitDash ? .dashExplicit : .dashCandidateXml
                state.bufferedHttpResponse = httpResp
                completionHandler(.allow)
                return
            }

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
                state.manifestKind = .hls
            } else if httpResp.statusCode == 206 && !Self.canBufferPlaylist(httpResp) &&
                Self.needsByteZeroRangeProbe(httpResp) {
                if !AppleHlsPrefix.isExplicitMediaType(contentType) {
                    if let cacheKey = Self.makeOrdinaryProbeKey(routeId: state.routeId, response: httpResp) {
                        let now = ProcessInfo.processInfo.systemUptime
                        lock.lock()
                        let hitExpiry = ordinaryProbeCache[cacheKey]
                        if let hitExpiry, hitExpiry <= now {
                            ordinaryProbeCache.removeValue(forKey: cacheKey)
                        }
                        lock.unlock()
                        if let hitExpiry, hitExpiry > now {
                            state.headersSent = true
                            send(Self.buildHttpResponseHeaderBlock(from: httpResp), state: state, task: dataTask)
                            completionHandler(.allow)
                            return
                        }
                    }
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
        if isProbeTask(dataTask) {
            guard let probe = rangeProbe(for: dataTask) else { return }
            var kind = probe.prefix.observe(data)
            if kind == .ordinary && probe.advertisedPlaylist { kind = .ambiguous }
            if kind != .needMore { finishRangeProbe(task: dataTask, kind: kind) }
            return
        }

        let taskKey = ObjectIdentifier(dataTask)
        lock.lock()
        let state = streamStates[taskKey]
        let cancelled = state?.cancelled ?? true
        lock.unlock()
        guard let state, !cancelled else { return }

        if let response = state.bufferedHttpResponse {
            if state.manifestKind == .dashExplicit || state.manifestKind == .dashCandidateXml {
                appendPlaylist(data, state: state)
                return
            }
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
                    state.manifestKind = .hls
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
            hopProgress: state.hopProgress,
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
        streamStates.removeValue(forKey: ObjectIdentifier(dataTask))
        state.expectsPlaylist = true
        state.prefix = nil
        state.bufferedHttpResponse = nil
        state.playlistBuffer.removeAll(keepingCapacity: false)
        state.task = replacement
        streamStates[ObjectIdentifier(replacement)] = state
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

    private static func followupRequest(
        for task: URLSessionDataTask,
        response: HTTPURLResponse,
        policy: RedirectPolicyContext,
        hopProgress: HopProgress,
        range: String?
    ) -> URLRequest? {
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
            initialHostIsSplitDnsLan: policy.initialHostIsSplitDnsLan,
            redirectedRequest: request,
            customAuthHeaderNames: policy.customAuthHeaderNames,
            from: response.url,
            stillSameOrigin: hopProgress.stillSameOrigin,
            leftLanZone: hopProgress.leftLanZone,
            blockHttpsDowngrade: policy.blockHttpsDowngrade
        )
    }

    private func startRangeProbe(
        _ session: URLSession, task: URLSessionDataTask, state: StreamTaskState, response: HTTPURLResponse,
        disposition: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let range = "bytes=0-\(AppleHlsPrefix.maximumPrefixBytes - 1)"
        guard var request = Self.followupRequest(
            for: task,
            response: response,
            policy: state.policy,
            hopProgress: state.hopProgress,
            range: range
        ) else {
            rejectResponse(state)
            disposition(.cancel)
            return
        }
        request.timeoutInterval = Self.rangeProbeDeadline
        let probeTask = session.dataTask(with: request)
        lock.lock()
        guard !state.cancelled else {
            lock.unlock()
            probeTask.cancel()
            disposition(.cancel)
            return
        }
        state.rangeProbe = RangeProbe(streamSession: session, response: response, task: probeTask,
                                      disposition: disposition)
        probeStates[ObjectIdentifier(probeTask)] = state
        lock.unlock()

        probeTask.resume()
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + Self.rangeProbeDeadline) {
            [weak self, weak probeTask, weak session] in
            session?.delegateQueue.addOperation { [weak self, weak probeTask] in
                guard let probeTask else { return }
                self?.finishRangeProbe(task: probeTask, kind: .ambiguous)
            }
        }
    }

    private func rangeProbe(for task: URLSessionTask) -> RangeProbe? {
        lock.lock()
        defer { lock.unlock() }
        return probeStates[ObjectIdentifier(task)]?.rangeProbe
    }

    // The caller holds lock. Only one callback can take the original response disposition.
    private func removeRangeProbe(from state: StreamTaskState) -> RangeProbe? {
        let probe = state.rangeProbe
        state.rangeProbe = nil
        if let probeTask = probe?.task {
            probeStates.removeValue(forKey: ObjectIdentifier(probeTask))
        }
        return probe
    }

    private static func makeOrdinaryProbeKey(routeId: String, response: HTTPURLResponse) -> OrdinaryProbeKey? {
        guard !routeId.isEmpty, let url = response.url else { return nil }
        let etag = response.value(forHTTPHeaderField: "ETag")
        let lastModified = response.value(forHTTPHeaderField: "Last-Modified")
        guard etag != nil || lastModified != nil else { return nil }
        let encoding = response.value(forHTTPHeaderField: "Content-Encoding")?.lowercased() ?? "identity"
        return OrdinaryProbeKey(
            routeId: routeId,
            url: url,
            etag: etag,
            lastModified: lastModified,
            totalLength: byteRange(response)?.total,
            contentEncoding: encoding
        )
    }

    private func finishRangeProbe(task: URLSessionTask, kind: AppleHlsPrefix.Kind) {
        let probeKey = ObjectIdentifier(task)
        lock.lock()
        guard let state = probeStates.removeValue(forKey: probeKey), let probe = removeRangeProbe(from: state) else {
            lock.unlock()
            return
        }
        let originalTask = state.task
        if kind == .ordinary && probe.matchesExactValidators,
           let cacheKey = Self.makeOrdinaryProbeKey(routeId: state.routeId, response: probe.response) {
            let now = ProcessInfo.processInfo.systemUptime
            ordinaryProbeCache = ordinaryProbeCache.filter { $0.value > now }
            if ordinaryProbeCache.count >= Self.maxOrdinaryProbeCacheEntries,
               let oldest = ordinaryProbeCache.min(by: { $0.value < $1.value })?.key {
                ordinaryProbeCache.removeValue(forKey: oldest)
            }
            ordinaryProbeCache[cacheKey] = now + Self.ordinaryProbeCacheTtl
        }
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
                  let request = Self.followupRequest(
                      for: originalTask,
                      response: probe.response,
                      policy: state.policy,
                      hopProgress: state.hopProgress,
                      range: nil
                  ) {
            let replacement = probe.streamSession.dataTask(with: request)
            lock.lock()
            guard !state.cancelled else {
                lock.unlock()
                replacement.cancel()
                probe.disposition(.cancel)
                return
            }
            streamStates.removeValue(forKey: ObjectIdentifier(originalTask))
            state.expectsPlaylist = true
            state.manifestKind = .hls
            state.task = replacement
            streamStates[ObjectIdentifier(replacement)] = state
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
        untrackStreamStateLocked(state)
        let probe = removeRangeProbe(from: state)
        let task = state.task
        if let task {
            streamStates.removeValue(forKey: ObjectIdentifier(task))
        }
        let lease = state.pooledSessionLease
        state.pooledSessionLease = nil
        lock.unlock()

        state.sendBudget.stop()
        probe?.task?.cancel()
        probe?.disposition(.cancel)
        task?.cancel()
        lease?.release()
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
        if isProbeTask(task) {
            finishRangeProbe(task: task, kind: .ambiguous)
            return
        }
        let taskKey = ObjectIdentifier(task)
        lock.lock()
        let state = streamStates.removeValue(forKey: taskKey)
        if let state {
            untrackStreamStateLocked(state)
        } else {
            policyContexts.removeValue(forKey: task.taskIdentifier)
            policyHopStates.removeValue(forKey: task.taskIdentifier)
        }
        let cancelled = state?.cancelled ?? true
        let probe = state.flatMap { removeRangeProbe(from: $0) }
        let lease = state?.pooledSessionLease
        state?.pooledSessionLease = nil
        lock.unlock()

        probe?.task?.cancel()
        probe?.disposition(.cancel)
        lease?.release()

        guard let state, !cancelled else { return }
        state.sendBudget.stop()
        if probe != nil || (error != nil && !state.headersSent) {
            Self.sendBadGateway(to: state.connection)
            return
        }

        if let response = state.bufferedHttpResponse {
            // A chunked 206 may have no Content-Length. Check the bytes we actually
            // received before rewriting a manifest, unless URLSession decompressed it.
            if response.statusCode == 206, state.prefix == nil {
                let encoding = response.value(forHTTPHeaderField: "Content-Encoding")?
                    .trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ?? ""
                if (encoding.isEmpty || encoding == "identity") && !AppleHlsPrefix.canBuffer(
                    expectedLength: Int64(state.playlistBuffer.count),
                    status: response.statusCode,
                    contentRange: response.value(forHTTPHeaderField: "Content-Range")
                ) {
                    Self.sendBadGateway(to: state.connection)
                    return
                }
            }
            // DASH .mpd rewriting path
            if state.manifestKind == .dashExplicit || state.manifestKind == .dashCandidateXml {
                guard let original = String(data: state.playlistBuffer, encoding: .utf8),
                      let rewrite = state.rewritePlaylistUrl else {
                    Self.sendBadGateway(to: state.connection)
                    return
                }
                if state.manifestKind == .dashCandidateXml && !AppleOriginBoundAuthProxy.looksLikeDashMpdBody(original) {
                    var payload = Self.buildHttpResponseHeaderBlock(from: response)
                    payload.append(state.playlistBuffer)
                    Self.sendFinal(payload, to: state.connection)
                    return
                }
                let finalUrl = response.url ?? state.initialTargetUrl
                guard let rewrittenText = AppleOriginBoundAuthProxy.rewriteDashManifest(
                    original,
                    manifestUrl: finalUrl,
                    rewriteUri: rewrite,
                    rewriteTemplateBase: state.rewriteDashTemplateUrl
                ) else {
                    Self.sendBadGateway(to: state.connection)
                    return
                }
                let payload = Data(rewrittenText.utf8)
                guard payload.count <= AppleHlsPrefix.maximumPlaylistBytes else {
                    Self.sendBadGateway(to: state.connection)
                    return
                }
                var result = Data("HTTP/1.1 200 OK\r\nContent-Type: application/dash+xml; charset=utf-8\r\nContent-Length: \(payload.count)\r\nConnection: close\r\n\r\n".utf8)
                result.append(payload)
                Self.sendFinal(result, to: state.connection)
                return
            }

            if let prefix = state.prefix {
                guard !state.advertisedPlaylist,
                      !(response.statusCode == 206 && !Self.canBufferPlaylist(response)) else {
                    Self.sendBadGateway(to: state.connection)
                    return
                }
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
            var result = Data("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: \(payload.count)\r\nConnection: close\r\n\r\n".utf8)
            result.append(payload)
            Self.sendFinal(result, to: state.connection)
            return
        }

        Self.sendFinal(nil, to: state.connection)
    }

    func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
        _ = error
        ownerProxy?.handlePinnedSessionInvalidated(session)
    }

    fileprivate static func sendBadGateway(to connection: NWConnection) {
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
/// + `ApplePinnedHttpProvider` so `libmpv` and `AVPlayer` never receive credential headers directly,
/// never suffer DNS rebinding into loopback/metadata/LAN hosts, and rewrite HLS + DASH manifests safely.
final class AppleOriginBoundAuthProxy: @unchecked Sendable {
    struct RegisteredRoute {
        let routeId: String
        let proxyUrl: URL
    }

    private struct RouteEntry {
        let targetUrl: URL
        let initialTail: String
        let initialOrigin: AppleStreamSecurity.NormalizedOrigin
        var initialTargetIsLan: Bool
        /// A LAN-authorized route with a public-looking host stays pending until its first request resolves it.
        var originZonePending: Bool
        var originPinnedIps: Set<String> = []
        let headers: [String: String]
        let customAuthHeaderNames: Set<String>
    }

    fileprivate struct PinnedSessionPoolKey: Hashable {
        let scheme: String
        let routeKey: ApplePinnedRouteCacheKey
    }

    fileprivate final class PooledPinnedSessionEntry: @unchecked Sendable {
        let key: PinnedSessionPoolKey
        let pinnedRoute: ApplePinnedHttpRoute
        let session: URLSession
        var activeLeases: Int = 0
        var lastUsedUptime: TimeInterval
        var lastUsedSeq: UInt64
        var retired: Bool

        init(
            key: PinnedSessionPoolKey,
            pinnedRoute: ApplePinnedHttpRoute,
            session: URLSession,
            lastUsedUptime: TimeInterval,
            lastUsedSeq: UInt64,
            retired: Bool
        ) {
            self.key = key
            self.pinnedRoute = pinnedRoute
            self.session = session
            self.lastUsedUptime = lastUsedUptime
            self.lastUsedSeq = lastUsedSeq
            self.retired = retired
        }
    }

    fileprivate final class PooledPinnedSessionLease: @unchecked Sendable {
        private weak var owner: AppleOriginBoundAuthProxy?
        private let entry: PooledPinnedSessionEntry
        private let lock = NSLock()
        private var released = false

        var session: URLSession { entry.session }

        init(owner: AppleOriginBoundAuthProxy, entry: PooledPinnedSessionEntry) {
            self.owner = owner
            self.entry = entry
        }

        deinit {
            release()
        }

        func release() {
            lock.lock()
            guard !released else {
                lock.unlock()
                return
            }
            released = true
            let ownerRef = owner
            lock.unlock()
            if let ownerRef {
                ownerRef.releasePooledPinnedSession(entry)
            } else {
                entry.session.invalidateAndCancel()
                entry.pinnedRoute.close()
            }
        }
    }

    static let shared = AppleOriginBoundAuthProxy()
    private static let logger = Logger(subsystem: "com.dialbird.app", category: "AppleOriginBoundAuthProxy")
    private static let headerReadTimeoutSec: TimeInterval = 5.0
    private static let maxPooledPinnedSessions = 16
    private static let pinnedSessionIdleTtlSeconds: TimeInterval = 60.0
    private static let maxConcurrentLeasesPerPinnedSession = 8
    /// Matches both quoted (`URI="..."`) and unquoted (`URI=http://...`) attributes case-insensitively.
    private static let hlsUriAttrRegex = try? NSRegularExpression(
        pattern: #"(?i)\bURI\s*=\s*(?:"([^"]*)"|([^,\s]+))"#,
        options: []
    )
    private static let dashMpdRootRegex = try? NSRegularExpression(
        pattern: #"<(?:[A-Za-z_][\w.\-]*:)?MPD\b"#,
        options: [.caseInsensitive]
    )
    private static let dashTemplateTokenRegex = try? NSRegularExpression(
        pattern: #"\$[^$\r\n]*\$"#,
        options: []
    )
    private static let explicitSchemeRegex = try? NSRegularExpression(
        pattern: #"^([A-Za-z][A-Za-z0-9+.\-]*):"#,
        options: []
    )

    private let condition = NSCondition()
    private let queue = DispatchQueue(label: "com.dialbird.auth.proxy", qos: .userInitiated)
    private let dnsQueue = DispatchQueue(label: "com.dialbird.auth.proxy.dns", qos: .userInitiated, attributes: .concurrent)
    private let delegateQueue: OperationQueue
    private let delegate = AppleOriginBoundRedirectDelegate()
    private let baseConfig: URLSessionConfiguration
    private let usesCustomUrlProtocol: Bool
    private let systemLookup: (String) -> [String]?
    private let session: URLSession
    private var listener: NWListener?
    private var port: UInt16 = 0
    private let proxySecret = UUID().uuidString.replacingOccurrences(of: "-", with: "")
    private var routes: [String: RouteEntry] = [:]
    private let poolLock = NSLock()
    private let poolPruneQueue = DispatchQueue(label: "com.dialbird.auth.proxy.pool-prune", qos: .utility)
    private var pinnedSessionPool: [PinnedSessionPoolKey: PooledPinnedSessionEntry] = [:]
    private var poolGeneration: UInt64 = 0
    private var poolNextSeq: UInt64 = 0
    private var poolPruneScheduled = false
    private var pathObserverToken: UUID?

    init(
        configuration config: URLSessionConfiguration = .ephemeral,
        systemLookup: @escaping (String) -> [String]? = { AppleNetworkAddressPolicy.systemAddresses(host: $0) }
    ) {
        self.systemLookup = systemLookup
        let opQueue = OperationQueue()
        opQueue.name = "com.dialbird.auth.proxy.session"
        opQueue.maxConcurrentOperationCount = 1
        self.delegateQueue = opQueue

        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.urlCredentialStorage = nil
        config.httpAdditionalHeaders = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = 30
        self.baseConfig = config
        let defaultProtocolIds = Set((URLSessionConfiguration.ephemeral.protocolClasses ?? []).map { ObjectIdentifier($0) })
        let configuredProtocolIds = Set((config.protocolClasses ?? []).map { ObjectIdentifier($0) })
        self.usesCustomUrlProtocol = !configuredProtocolIds.subtracting(defaultProtocolIds).isEmpty
        self.session = URLSession(configuration: config, delegate: delegate, delegateQueue: opQueue)
        delegate.ownerProxy = self
        self.pathObserverToken = AppleNetworkPathObserver.shared.addObserver { [weak self] in
            self?.invalidatePinnedSessionPool()
        }
    }

    deinit {
        if let pathObserverToken {
            AppleNetworkPathObserver.shared.removeObserver(pathObserverToken)
        }
        listener?.cancel()
        invalidatePinnedSessionPool()
        session.invalidateAndCancel()
    }

    static func shouldProxy(url: URL, headers: [String: String], customAuthHeaderNames: Set<String> = []) -> Bool {
        guard AppleStreamSecurity.NormalizedOrigin(url: url) != nil else { return false }
        return AppleStreamSecurity.hasSensitiveOrCustomAuthHeaders(headers, customAuthHeaderNames: customAuthHeaderNames)
    }

    // Even a public IP literal can serve an HLS playlist that references hostnames.
    // Keep LAN-authorized sources on their existing resolver, including split DNS.
    static func shouldProxyForPlayback(
        url: URL, headers: [String: String], allowPrivateLan: Bool,
        dohEnabled: Bool = IptvHttpClient.Companion.shared.isDohEnabled()
    ) -> Bool {
        if shouldProxy(url: url, headers: headers) { return true }
        guard dohEnabled, !allowPrivateLan,
              let origin = AppleStreamSecurity.NormalizedOrigin(url: url) else { return false }
        return !AppleNetworkAddressPolicy.isPrivateOrLanHost(origin.host)
            && !StreamUrlResolver.shared.isPrivateLanHostString(rawHost: origin.host)
    }

    // The iOS/tvOS libmpv build has no system CA store. Validate HTTPS with URLSession, and proxy
    // non-LAN-literal http:// URLs (including public URLs on LAN sources and loopback/metadata hosts)
    // so http -> https redirects validate TLS and http -> LAN/metadata redirects stay zone-gated.
    static func shouldProxyForMpv(
        url: URL, headers: [String: String], allowPrivateLan: Bool = false,
        dohEnabled: Bool = IptvHttpClient.Companion.shared.isDohEnabled()
    ) -> Bool {
        guard let origin = AppleStreamSecurity.NormalizedOrigin(url: url) else { return false }
        if origin.scheme == "https" || shouldProxyForPlayback(
            url: url, headers: headers, allowPrivateLan: allowPrivateLan, dohEnabled: dohEnabled
        ) {
            return true
        }
        let isAuthorizedLanHost = allowPrivateLan
            && AppleNetworkAddressPolicy.isPrivateOrLanHost(origin.host)
            && !AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(origin.host)
        return !isAuthorizedLanHost
    }

    static func isDashManifest(contentType: String, url: URL) -> Bool {
        let ct = contentType.lowercased()
        if ct.contains("dash+xml") { return true }
        return url.pathExtension.lowercased() == "mpd"
    }

    static func isCandidateXmlForDash(contentType: String) -> Bool {
        let ct = contentType.lowercased()
        return ct.contains("application/xml") || ct.contains("text/xml")
    }

    static func looksLikeDashMpdBody(_ text: String) -> Bool {
        let trimmed = text.trimmingCharacters(in: CharacterSet.whitespacesAndNewlines.union(CharacterSet(charactersIn: "\u{FEFF}")))
        guard !trimmed.isEmpty, let regex = dashMpdRootRegex else { return false }
        let sample = String(trimmed.prefix(4096))
        return regex.firstMatch(in: sample, range: NSRange(sample.startIndex..., in: sample)) != nil
    }

    func registerRoute(
        targetUrl: URL,
        headers: [String: String],
        customAuthHeaderNames: Set<String> = [],
        allowPrivateLan: Bool = false
    ) -> RegisteredRoute? {
        guard let origin = AppleStreamSecurity.NormalizedOrigin(url: targetUrl) else { return nil }
        ensureStarted()

        let deadline = Date().addingTimeInterval(5.0)
        condition.lock()
        while port == 0 && listener != nil {
            if !condition.wait(until: deadline) {
                break
            }
        }
        let boundPort = port
        guard boundPort != 0 else {
            condition.unlock()
            Self.logger.error("Origin-bound auth proxy failed to bind loopback listener")
            return nil
        }

        let tail = Self.safePathTail(for: targetUrl)
        let routeId = UUID().uuidString.replacingOccurrences(of: "-", with: "")
        let hostNamesLan = AppleStreamSecurity.isPrivateOrLanHostOrTunnel(origin.host)
        routes[routeId] = RouteEntry(
            targetUrl: targetUrl,
            initialTail: tail,
            initialOrigin: origin,
            // H27 / H06: Only treat the initial route as LAN-authorized when allowPrivateLan is true
            // AND the initial origin is a private/LAN/tunnel host (not loopback/metadata or a public URL).
            // Any other host is resolved before its first request, in case split DNS puts it on the LAN.
            initialTargetIsLan: allowPrivateLan
                && hostNamesLan
                && !AppleNetworkAddressPolicy.isLoopbackOrMetadataHost(origin.host),
            originZonePending: allowPrivateLan && !hostNamesLan,
            headers: headers,
            customAuthHeaderNames: customAuthHeaderNames
        )
        condition.unlock()

        guard let proxyUrl = makeEncodedProxyUrl(boundPort: boundPort, routeId: routeId, targetUrl: targetUrl) else {
            revokeRoute(routeId)
            return nil
        }
        return RegisteredRoute(routeId: routeId, proxyUrl: proxyUrl)
    }

    /// Opt #4: Off-main-queue route registration so NWListener readiness wait never stalls `.main`.
    func registerRouteAsync(
        targetUrl: URL,
        headers: [String: String],
        customAuthHeaderNames: Set<String> = [],
        allowPrivateLan: Bool = false
    ) async -> RegisteredRoute? {
        await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let route = self.registerRoute(
                    targetUrl: targetUrl,
                    headers: headers,
                    customAuthHeaderNames: customAuthHeaderNames,
                    allowPrivateLan: allowPrivateLan
                )
                continuation.resume(returning: route)
            }
        }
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

    private func makeDashTemplateProxyUrl(boundPort: UInt16, routeId: String, baseDir: URL, templateTail: String) -> String {
        let encodedDir = Self.encodeProxyTarget(baseDir)
        return "http://127.0.0.1:\(boundPort)/\(proxySecret)/\(routeId)/d/\(encodedDir)/\(templateTail)"
    }

    private static func isPerEntryHlsTag(_ upperTrimmed: String) -> Bool {
        upperTrimmed.hasPrefix("#EXTINF:") ||
            upperTrimmed.hasPrefix("#EXT-X-STREAM-INF:") ||
            upperTrimmed.hasPrefix("#EXT-X-BYTERANGE:") ||
            upperTrimmed.hasPrefix("#EXT-X-PROGRAM-DATE-TIME:") ||
            upperTrimmed.hasPrefix("#EXT-X-BITRATE:") ||
            upperTrimmed.hasPrefix("#EXT-X-GAP") ||
            upperTrimmed.hasPrefix("#EXT-X-DISCONTINUITY")
    }

    static func rewriteHlsPlaylist(
        _ playlistText: String,
        playlistUrl: URL,
        rewriteUri: (URL) -> URL?
    ) -> String {
        let lineBreak = playlistText.contains("\r\n") ? "\r\n" : "\n"
        let lines = playlistText.replacingOccurrences(of: "\r\n", with: "\n").components(separatedBy: "\n")
        var outLines: [String] = []
        outLines.reserveCapacity(lines.count)
        var pendingEntryTagIndices: [Int] = []

        for rawLine in lines {
            let trimmed = rawLine.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty {
                outLines.append("")
                continue
            }
            if trimmed.hasPrefix("#") {
                if let regex = hlsUriAttrRegex {
                    let nsLine = rawLine as NSString
                    let matches = regex.matches(in: rawLine, options: [], range: NSRange(location: 0, length: nsLine.length))
                    if !matches.isEmpty {
                        var rewrittenLine = rawLine
                        var blockedTag = false
                        for match in matches.reversed() {
                            guard match.numberOfRanges >= 3 else { continue }
                            let quotedRange = match.range(at: 1)
                            let unquotedRange = match.range(at: 2)
                            let uriRange = quotedRange.location != NSNotFound ? quotedRange : unquotedRange
                            guard uriRange.location != NSNotFound else { continue }
                            let rawUri = nsLine.substring(with: uriRange).trimmingCharacters(in: .whitespacesAndNewlines)
                            if let resolved = resolveSafeManifestUrl(rawUri, relativeTo: playlistUrl),
                               let proxied = rewriteUri(resolved) {
                                rewrittenLine = (rewrittenLine as NSString).replacingCharacters(
                                    in: uriRange,
                                    with: proxied.absoluteString
                                )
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
                let upper = trimmed.uppercased()
                if isPerEntryHlsTag(upper) {
                    pendingEntryTagIndices.append(outLines.count)
                } else {
                    pendingEntryTagIndices.removeAll(keepingCapacity: true)
                }
                outLines.append(rawLine)
                continue
            }

            if let resolved = resolveSafeManifestUrl(trimmed, relativeTo: playlistUrl),
               let proxied = rewriteUri(resolved) {
                outLines.append(proxied.absoluteString)
            } else {
                // Strip orphaned per-entry tags (#EXTINF, #EXT-X-STREAM-INF, etc.) bound to the blocked URI.
                for idx in pendingEntryTagIndices.reversed() where idx < outLines.count {
                    outLines.remove(at: idx)
                }
                outLines.append("#EXT-X-COMMENT:blocked-unsafe-uri")
            }
            pendingEntryTagIndices.removeAll(keepingCapacity: true)
        }
        return outLines.joined(separator: lineBreak)
    }

    private static func resolveSafeManifestUrl(_ rawUri: String, relativeTo baseUrl: URL) -> URL? {
        let trimmed = rawUri.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              !trimmed.contains("\r"),
              !trimmed.contains("\n"),
              !trimmed.contains("\0") else {
            return nil
        }
        if let regex = explicitSchemeRegex,
           let m = regex.firstMatch(in: trimmed, range: NSRange(trimmed.startIndex..., in: trimmed)),
           let r = Range(m.range(at: 1), in: trimmed) {
            let scheme = trimmed[r].lowercased()
            guard scheme == "http" || scheme == "https" else { return nil }
        }
        guard let resolved = URL(string: trimmed, relativeTo: baseUrl)?.absoluteURL,
              AppleStreamSecurity.NormalizedOrigin(url: resolved) != nil,
              !AppleStreamSecurity.isLoopbackOrMetadataHost(resolved.host ?? "") else {
            return nil
        }
        // An HTTPS manifest must not list credentialed HTTP entries or downgrade under strict HTTPS.
        if baseUrl.scheme?.lowercased() == "https",
           resolved.scheme?.lowercased() == "http",
           (StreamUrlResolver.shared.isStrictHttpsCredentialsEnabled() || AppleNetworkAddressPolicy.hasUrlCredentials(resolved)) {
            return nil
        }
        return resolved
    }

    /// Parses and rewrites a DASH `.mpd` XML manifest cleanly (XXE-disabled `XMLParser`),
    /// rewriting `<BaseURL>`, `<Location>`, and `media`/`initialization`/`sourceURL`/`index`/`xlink:href`
    /// attributes (including `$Number$`/`$Time$`/`$RepresentationID$` templates) through the proxy.
    static func rewriteDashManifest(
        _ manifestText: String,
        manifestUrl: URL,
        rewriteUri: (URL) -> URL?,
        rewriteTemplateBase: ((URL, String) -> String?)? = nil
    ) -> String? {
        let cleanXml = manifestText.trimmingCharacters(in: CharacterSet(charactersIn: "\u{FEFF}"))
        guard looksLikeDashMpdBody(cleanXml) else { return nil }
        // Block DTD/ENTITY declarations outright to prevent XXE / billion-laughs.
        let upperPrefix = cleanXml.uppercased()
        if upperPrefix.contains("<!DOCTYPE") || upperPrefix.contains("<!ENTITY") {
            return nil
        }

        let builder = DashXmlTreeBuilder()
        guard let root = builder.parse(xml: cleanXml),
              localXmlName(root.name).caseInsensitiveCompare("MPD") == .orderedSame else {
            return nil
        }

        rewriteDashNode(
            root,
            parentBaseUrl: manifestUrl,
            rewriteUri: rewriteUri,
            rewriteTemplateBase: rewriteTemplateBase
        )

        var out = ""
        if cleanXml.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().hasPrefix("<?xml") {
            out += "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
        }
        serializeDashNode(root, into: &out)
        return out
    }

    private static let dashUrlAttrNames: Set<String> = ["media", "initialization", "sourceurl", "index"]

    private static func localXmlName(_ qName: String) -> String {
        if let idx = qName.lastIndex(of: ":") {
            return String(qName[qName.index(after: idx)...])
        }
        return qName
    }

    private static func rewriteDashNode(
        _ node: DashXmlNode,
        parentBaseUrl: URL,
        rewriteUri: (URL) -> URL?,
        rewriteTemplateBase: ((URL, String) -> String?)?,
        inheritedTemplateUrls: [String: String] = [:]
    ) {
        // Capture unmodified template URLs before walking siblings. Resolving them on the AdaptationSet alone
        // would discard each Representation's BaseURL.
        let template = node.children.first { localXmlName($0.name).lowercased() == "segmenttemplate" }
        var templateUrls = inheritedTemplateUrls
        for (name, value) in template?.attributes ?? [] where dashUrlAttrNames.contains(name.lowercased()) {
            templateUrls[name] = value
        }
        let hasOtherSegmentInfo = node.children.contains {
            ["segmentlist", "segmentbase"].contains(localXmlName($0.name).lowercased())
        }
        if localXmlName(node.name).lowercased() == "representation",
           !inheritedTemplateUrls.isEmpty,
           !hasOtherSegmentInfo {
            let local: DashXmlNode
            if let template {
                local = template
            } else {
                let prefix = node.name.dropLast(localXmlName(node.name).count)
                local = DashXmlNode(name: "\(prefix)SegmentTemplate", attributes: [])
                node.children.append(local)
            }
            // DASH itself inherits timing and SegmentTimeline. Copy URL attributes only, so a large shared
            // timeline is never cloned per rendition.
            let ownNames = Set(local.attributes.map { $0.0 })
            for (name, value) in inheritedTemplateUrls.sorted(by: { $0.key < $1.key }) where !ownNames.contains(name) {
                local.attributes.append((name, value))
            }
        }

        var effectiveBaseUrl = parentBaseUrl
        var adoptedBase = false
        var keptChildren: [DashXmlNode] = []

        for child in node.children {
            let local = localXmlName(child.name).lowercased()
            if local == "baseurl" {
                let rawBase = child.textContent.trimmingCharacters(in: .whitespacesAndNewlines)
                if rawBase.isEmpty {
                    keptChildren.append(child)
                    continue
                }
                if let resolvedBase = resolveSafeManifestUrl(rawBase, relativeTo: parentBaseUrl),
                   let proxied = rewriteUri(resolvedBase) {
                    if !adoptedBase {
                        effectiveBaseUrl = resolvedBase
                        adoptedBase = true
                    }
                    child.textContent = proxied.absoluteString
                    keptChildren.append(child)
                }
                // Unsafe BaseURL elements are removed.
            } else if local == "location" {
                let rawLoc = child.textContent.trimmingCharacters(in: .whitespacesAndNewlines)
                if rawLoc.isEmpty {
                    keptChildren.append(child)
                    continue
                }
                if let resolvedLoc = resolveSafeManifestUrl(rawLoc, relativeTo: effectiveBaseUrl),
                   let proxied = rewriteUri(resolvedLoc) {
                    child.textContent = proxied.absoluteString
                    keptChildren.append(child)
                }
            } else {
                keptChildren.append(child)
            }
        }
        node.children = keptChildren

        var nextAttrs: [(String, String)] = []
        for (attrName, rawVal) in node.attributes {
            let lowerAttr = attrName.lowercased()
            let localAttr = localXmlName(attrName).lowercased()
            if dashUrlAttrNames.contains(lowerAttr) {
                let trimmed = rawVal.trimmingCharacters(in: .whitespacesAndNewlines)
                if trimmed.isEmpty {
                    nextAttrs.append((attrName, rawVal))
                } else if let rewritten = rewriteDashUrlAttribute(
                    trimmed,
                    effectiveBaseUrl: effectiveBaseUrl,
                    rewriteUri: rewriteUri,
                    rewriteTemplateBase: rewriteTemplateBase
                ) {
                    nextAttrs.append((attrName, rewritten))
                }
                // Blocked attribute is stripped.
            } else if localAttr == "href" && attrName.contains(":") {
                let trimmed = rawVal.trimmingCharacters(in: .whitespacesAndNewlines)
                if trimmed.isEmpty || trimmed.lowercased().hasPrefix("urn:") {
                    nextAttrs.append((attrName, rawVal))
                } else if let resolved = resolveSafeManifestUrl(trimmed, relativeTo: effectiveBaseUrl),
                          let proxied = rewriteUri(resolved) {
                    nextAttrs.append((attrName, proxied.absoluteString))
                }
            } else {
                nextAttrs.append((attrName, rawVal))
            }
        }
        node.attributes = nextAttrs

        for child in node.children {
            let local = localXmlName(child.name).lowercased()
            if local != "baseurl" && local != "location" {
                rewriteDashNode(
                    child,
                    parentBaseUrl: effectiveBaseUrl,
                    rewriteUri: rewriteUri,
                    rewriteTemplateBase: rewriteTemplateBase,
                    inheritedTemplateUrls: templateUrls
                )
            }
        }
    }

    private static func rewriteDashUrlAttribute(
        _ rawAttr: String,
        effectiveBaseUrl: URL,
        rewriteUri: (URL) -> URL?,
        rewriteTemplateBase: ((URL, String) -> String?)?
    ) -> String? {
        let trimmed = rawAttr.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty,
              !trimmed.unicodeScalars.contains(where: { $0.value < 0x20 || $0.value == 0x7F }) else {
            return nil
        }

        let hasTemplate: Bool
        if let regex = dashTemplateTokenRegex {
            hasTemplate = regex.firstMatch(in: trimmed, range: NSRange(trimmed.startIndex..., in: trimmed)) != nil
        } else {
            hasTemplate = false
        }

        if !hasTemplate {
            guard let resolved = resolveSafeManifestUrl(trimmed, relativeTo: effectiveBaseUrl),
                  let proxied = rewriteUri(resolved) else {
                return nil
            }
            return proxied.absoluteString
        }

        // Template URL containing $Number$, $Time$, $RepresentationID$, etc.
        var tokens: [String] = []
        var substituted = trimmed
        if let regex = dashTemplateTokenRegex {
            let ns = trimmed as NSString
            let matches = regex.matches(in: trimmed, range: NSRange(location: 0, length: ns.length))
            tokens = Array(repeating: "", count: matches.count)
            for (idx, match) in matches.enumerated().reversed() {
                tokens[idx] = ns.substring(with: match.range)
                substituted = (substituted as NSString).replacingCharacters(
                    in: match.range,
                    with: "__DBTMPL_\(idx)__"
                )
            }
        }

        guard let resolved = resolveSafeManifestUrl(substituted, relativeTo: effectiveBaseUrl) else {
            return nil
        }
        let resolvedStr = resolved.absoluteString
        if resolved.scheme?.contains("__DBTMPL_") == true || resolved.host?.contains("__DBTMPL_") == true {
            return nil
        }

        guard let firstTokenRange = resolvedStr.range(of: "__DBTMPL_"),
              let schemeRange = resolvedStr.range(of: "://") else {
            return rewriteUri(resolved)?.absoluteString
        }
        guard let authoritySlash = resolvedStr[schemeRange.upperBound...].firstIndex(of: "/"),
              firstTokenRange.lowerBound > authoritySlash else {
            return nil
        }
        let queryIdx = resolvedStr.firstIndex(of: "?") ?? resolvedStr.endIndex
        let searchLimit = min(firstTokenRange.lowerBound, queryIdx)
        guard let splitSlash = resolvedStr[..<searchLimit].lastIndex(of: "/"),
              splitSlash >= authoritySlash else {
            return nil
        }

        let baseDirStr = String(resolvedStr[...splitSlash])
        guard let baseDirUrl = URL(string: baseDirStr),
              AppleStreamSecurity.NormalizedOrigin(url: baseDirUrl) != nil,
              !AppleStreamSecurity.isLoopbackOrMetadataHost(baseDirUrl.host ?? "") else {
            return nil
        }
        var restoredTail = String(resolvedStr[resolvedStr.index(after: splitSlash)...])
        for (idx, tok) in tokens.enumerated() {
            restoredTail = restoredTail.replacingOccurrences(of: "__DBTMPL_\(idx)__", with: tok)
        }
        if let rewriteTemplateBase {
            return rewriteTemplateBase(baseDirUrl, restoredTail)
        }
        guard let proxiedBase = rewriteUri(baseDirUrl) else { return nil }
        let baseAbs = proxiedBase.absoluteString.hasSuffix("/") ? proxiedBase.absoluteString : "\(proxiedBase.absoluteString)/"
        return baseAbs + restoredTail
    }

    private static func xmlEscape(_ text: String, isAttribute: Bool) -> String {
        var s = text
            .replacingOccurrences(of: "&", with: "&amp;")
            .replacingOccurrences(of: "<", with: "&lt;")
            .replacingOccurrences(of: ">", with: "&gt;")
        if isAttribute {
            s = s.replacingOccurrences(of: "\"", with: "&quot;")
        }
        return s
    }

    private static func serializeDashNode(_ node: DashXmlNode, into out: inout String) {
        out += "<\(node.name)"
        for (k, v) in node.attributes {
            out += " \(k)=\"\(xmlEscape(v, isAttribute: true))\""
        }
        if node.children.isEmpty && node.textContent.isEmpty {
            out += "/>"
            return
        }
        out += ">"
        if !node.textContent.isEmpty {
            out += xmlEscape(node.textContent, isAttribute: false)
        }
        for child in node.children {
            serializeDashNode(child, into: &out)
        }
        out += "</\(node.name)>"
    }

    func initialTargetIsLan(routeId: String) -> Bool? {
        condition.lock()
        defer { condition.unlock() }
        return routes[routeId]?.initialTargetIsLan
    }

    /// Blocking DNS lookup: call off the main thread and off `queue`. The first conclusive answer is final for
    /// the route, so a later DNS change can neither grant LAN access nor widen it; a failed lookup is retried.
    func resolveOriginZoneIfPending(routeId: String) {
        condition.lock()
        let pendingHost = routes[routeId].flatMap { $0.originZonePending ? $0.initialOrigin.host : nil }
        condition.unlock()
        guard let host = pendingHost else { return }

        let dnsCache = AppleDnsCache.shared
        let cacheGeneration = dnsCache.currentGeneration()
        let zone = AppleNetworkAddressPolicy.splitDnsZone(host: host, systemLookup: systemLookup)

        condition.lock()
        guard var entry = routes[routeId], entry.originZonePending else {
            condition.unlock()
            return
        }
        switch zone {
        case .lan(let ips):
            entry.initialTargetIsLan = true
            entry.originPinnedIps = Set(ips.map { $0.lowercased() })
            entry.originZonePending = false
            // An older cached answer would otherwise be checked against, and fail, the new pin.
            dnsCache.set(host: host, allowPrivateLan: true, ips: ips, expectedGeneration: cacheGeneration)
        case .notLan:
            entry.originZonePending = false
        case .unresolved:
            break
        }
        routes[routeId] = entry
        condition.unlock()
    }

    func revokeRoute(_ routeId: String?) {
        guard let routeId, !routeId.isEmpty else { return }
        condition.lock()
        routes.removeValue(forKey: routeId)
        condition.unlock()
        delegate.cancelAllStreams(forRouteId: routeId)
    }

    private func ensureStarted() {
        condition.lock()
        if listener != nil {
            condition.unlock()
            return
        }
        let params = NWParameters.tcp
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: .any)
        guard let nwListener = try? NWListener(using: params) else {
            condition.unlock()
            return
        }
        nwListener.stateUpdateHandler = { [weak self] state in
            guard let self else { return }
            switch state {
            case .ready:
                let actual = nwListener.port?.rawValue ?? 0
                self.condition.lock()
                if self.listener === nwListener {
                    self.port = actual
                }
                self.condition.broadcast()
                self.condition.unlock()
            case .failed, .cancelled:
                self.condition.lock()
                if self.listener === nwListener {
                    self.listener = nil
                    self.port = 0
                }
                self.condition.broadcast()
                self.condition.unlock()
            default:
                break
            }
        }
        nwListener.newConnectionHandler = { [weak self] conn in
            self?.handleConnection(conn)
        }
        listener = nwListener
        condition.unlock()
        nwListener.start(queue: queue)
    }

    private func handleConnection(_ conn: NWConnection) {
        conn.start(queue: queue)
        let timeoutWork = DispatchWorkItem { [weak conn] in
            conn?.cancel()
        }
        queue.asyncAfter(deadline: .now() + Self.headerReadTimeoutSec, execute: timeoutWork)
        receiveHeaderBlock(conn: conn, accumulated: Data(), timeoutWork: timeoutWork)
    }

    private func receiveHeaderBlock(conn: NWConnection, accumulated: Data, timeoutWork: DispatchWorkItem) {
        let delimiter = Data("\r\n\r\n".utf8)
        conn.receive(minimumIncompleteLength: 1, maximumLength: 16 * 1024) { [weak self] data, _, isComplete, error in
            guard let self else {
                timeoutWork.cancel()
                conn.cancel()
                return
            }
            if error != nil {
                timeoutWork.cancel()
                conn.cancel()
                return
            }
            var buffer = accumulated
            if let data {
                buffer.append(data)
            }
            if buffer.count > 64 * 1024 {
                timeoutWork.cancel()
                self.sendSimpleErrorAndClose(conn: conn, status: "431 Request Header Fields Too Large")
                return
            }
            if let range = buffer.range(of: delimiter) {
                timeoutWork.cancel()
                let headerData = buffer[..<range.lowerBound]
                self.dispatchParsedRequest(conn: conn, headerData: Data(headerData))
                return
            }
            if isComplete {
                timeoutWork.cancel()
                conn.cancel()
                return
            }
            self.receiveHeaderBlock(conn: conn, accumulated: buffer, timeoutWork: timeoutWork)
        }
    }

    private func dispatchParsedRequest(conn: NWConnection, headerData: Data, originZoneChecked: Bool = false) {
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
        guard pathParts.count >= 2,
              AppleNetworkAddressPolicy.constantTimeEqual(pathParts[0], proxySecret) else {
            sendSimpleErrorAndClose(conn: conn, status: "403 Forbidden")
            return
        }

        let routeId = pathParts[1]
        condition.lock()
        let entry = routes[routeId]
        let boundPort = port
        condition.unlock()
        guard let entry else {
            sendSimpleErrorAndClose(conn: conn, status: "404 Not Found")
            return
        }
        if entry.originZonePending && !originZoneChecked {
            dnsQueue.async { [weak self] in
                guard let self else {
                    conn.cancel()
                    return
                }
                self.resolveOriginZoneIfPending(routeId: routeId)
                self.queue.async {
                    self.dispatchParsedRequest(conn: conn, headerData: headerData, originZoneChecked: true)
                }
            }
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
            } else if remainderParts.count >= 3, remainderParts[0] == "d" {
                guard let baseDir = Self.decodeProxyTarget(remainderParts[1]),
                      let resolvedDash = URL(string: remainderParts[2], relativeTo: baseDir)?.absoluteURL,
                      AppleStreamSecurity.NormalizedOrigin(url: resolvedDash) != nil else {
                    sendSimpleErrorAndClose(conn: conn, status: "403 Forbidden")
                    return
                }
                resolvedTargetUrl = resolvedDash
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

        let blockDowngrade = StreamUrlResolver.shared.isStrictHttpsCredentialsEnabled()
        let streamState = AppleOriginBoundRedirectDelegate.StreamTaskState(
            routeId: routeId,
            initialTargetUrl: resolvedTargetUrl,
            method: method,
            connection: conn,
            policy: AppleOriginBoundRedirectDelegate.RedirectPolicyContext(
                initialOrigin: entry.initialOrigin,
                initialTargetIsLan: entry.initialTargetIsLan,
                originPinnedIps: entry.originPinnedIps,
                customAuthHeaderNames: entry.customAuthHeaderNames,
                blockHttpsDowngrade: blockDowngrade,
                validateResolvedDns: !usesCustomUrlProtocol
            ),
            rewritePlaylistUrl: { [weak self] target in
                guard let self, boundPort != 0 else { return nil }
                if !entry.initialTargetIsLan && AppleStreamSecurity.isPrivateOrLanUrl(target) {
                    return nil
                }
                return self.makeEncodedProxyUrl(boundPort: boundPort, routeId: routeId, targetUrl: target)
            },
            rewriteDashTemplateUrl: { [weak self] baseDir, tail in
                guard let self, boundPort != 0 else { return nil }
                if !entry.initialTargetIsLan && AppleStreamSecurity.isPrivateOrLanUrl(baseDir) {
                    return nil
                }
                return self.makeDashTemplateProxyUrl(boundPort: boundPort, routeId: routeId, baseDir: baseDir, templateTail: tail)
            }
        )

        delegate.trackStreamState(streamState)

        // Re-check route liveness after tracking so a concurrent revokeRoute() cannot miss
        // an in-flight stream between reading `routes[routeId]` and registering in `activeStreamsByRoute`.
        condition.lock()
        let routeStillActive = (routes[routeId] != nil)
        condition.unlock()
        guard routeStillActive else {
            delegate.cancelStream(streamState)
            sendSimpleErrorAndClose(conn: conn, status: "404 Not Found")
            return
        }

        conn.stateUpdateHandler = { [weak delegate = self.delegate, weak streamState] newState in
            switch newState {
            case .cancelled, .failed:
                guard let streamState else { return }
                delegate?.cancelStream(streamState)
            default:
                break
            }
        }
        switch conn.state {
        case .cancelled, .failed:
            delegate.cancelStream(streamState)
            return
        default:
            break
        }

        if usesCustomUrlProtocol {
            let dataTask = session.dataTask(with: upstreamRequest)
            guard delegate.registerStreamState(streamState, for: dataTask) else {
                dataTask.cancel()
                return
            }
            dataTask.resume()
        } else {
            launchPinnedHop(state: streamState, request: upstreamRequest)
        }
    }

    /// Resolves & validates upstream DNS off-main and pins the hop via `ApplePinnedHttpProvider`
    /// so DNS rebinding cannot pivot an approved hostname into loopback/metadata/private-LAN IPs.
    fileprivate func launchPinnedHop(
        state: AppleOriginBoundRedirectDelegate.StreamTaskState,
        request: URLRequest
    ) {
        guard let targetUrl = request.url,
              let origin = AppleStreamSecurity.NormalizedOrigin(url: targetUrl) else {
            delegate.cancelStream(state)
            sendSimpleErrorAndClose(conn: state.connection, status: "403 Forbidden")
            return
        }
        let allowPrivateForHop = delegate.allowPrivateLanForNextHop(state)

        dnsQueue.async { [weak self] in
            guard let self else {
                state.connection.cancel()
                return
            }
            guard !self.delegate.isStreamCancelled(state) else { return }
            let resolvedIps: [String]
            // Each redirect, playlist child and subtitle request is pinned independently.
            // A LAN-origin route may contain split-DNS names even after a redirect.
            let useDoh = !state.policy.initialTargetIsLan && IptvHttpClient.Companion.shared.isDohEnabled()
            let providerId = useDoh ? IptvHttpClient.Companion.shared.currentDohProvider().id : nil
            let resolution = AppleNetworkAddressPolicy.enforcingPinnedLanAddresses(
                AppleNetworkAddressPolicy.resolveUpstream(
                    host: origin.host, allowPrivateLan: allowPrivateForHop, dohProviderId: providerId
                ),
                pinnedIps: state.policy.originPinnedIps
            )
            switch resolution {
            case .approved(let ips): resolvedIps = ips
            case .dnsFailure:
                self.delegate.cancelStream(state)
                self.sendSimpleErrorAndClose(conn: state.connection, status: "502 Bad Gateway")
                return
            case .blocked:
                self.delegate.cancelStream(state)
                self.sendSimpleErrorAndClose(conn: state.connection, status: "403 Forbidden")
                return
            }
            // H27: For *.plex.direct hosts, intersect resolved IPs with the IP encoded in the first label
            // so DNS-rebinding protection remains intact even when allowPrivateLan is enabled.
            let approvedIps: [String]
            if let expectedPlexIp = ApplePlexSmbPathHelper.extractPlexDirectIpv4(fromHost: origin.host) {
                let matched = resolvedIps.filter { $0 == expectedPlexIp }
                guard !matched.isEmpty else {
                    self.delegate.cancelStream(state)
                    self.sendSimpleErrorAndClose(conn: state.connection, status: "403 Forbidden")
                    return
                }
                approvedIps = matched
            } else {
                approvedIps = resolvedIps
            }

            if let lease = self.acquirePooledPinnedSession(
                origin: origin,
                approvedIps: Array(approvedIps.prefix(4))
            ) {
                let task = lease.session.dataTask(with: request)
                guard self.delegate.attachPinnedHop(
                    state: state,
                    task: task,
                    pooledSessionLease: lease
                ) else {
                    task.cancel()
                    lease.release()
                    return
                }
                task.resume()
                return
            }

            // Fail closed if pinned route cannot be established.
            self.delegate.cancelStream(state)
            AppleOriginBoundRedirectDelegate.sendBadGateway(to: state.connection)
        }
    }

    private func acquirePooledPinnedSession(
        origin: AppleStreamSecurity.NormalizedOrigin,
        approvedIps: [String]
    ) -> PooledPinnedSessionLease? {
        guard let policy = ApplePinnedHttpPolicy(
            host: origin.host,
            port: origin.port,
            approvedAddressLiterals: approvedIps
        ) else {
            return nil
        }
        let key = PinnedSessionPoolKey(scheme: origin.scheme, routeKey: policy.cacheKey)
        let current = ProcessInfo.processInfo.systemUptime
        var toRetire: [PooledPinnedSessionEntry] = []
        var useOverflow = false
        let expectedGen: UInt64

        poolLock.lock()
        pruneIdlePinnedSessionsLocked(nowUptime: current, into: &toRetire)
        if let existing = pinnedSessionPool[key], !existing.retired {
            if existing.activeLeases < Self.maxConcurrentLeasesPerPinnedSession {
                existing.activeLeases += 1
                poolNextSeq &+= 1
                existing.lastUsedSeq = poolNextSeq
                existing.lastUsedUptime = current
                poolLock.unlock()
                retireEntries(toRetire, cancelImmediately: false)
                return PooledPinnedSessionLease(owner: self, entry: existing)
            }
            useOverflow = true
        }
        expectedGen = poolGeneration
        poolLock.unlock()
        retireEntries(toRetire, cancelImmediately: false)

        guard let pinnedRoute = ApplePinnedHttpProvider.shared.createRoute(
            host: origin.host,
            port: Int32(origin.port),
            approvedAddressLiterals: approvedIps
        ) else {
            return nil
        }
        let hopCfg = (baseConfig.copy() as? URLSessionConfiguration) ?? .ephemeral
        hopCfg.httpCookieStorage = nil
        hopCfg.httpShouldSetCookies = false
        hopCfg.urlCache = nil
        hopCfg.urlCredentialStorage = nil
        hopCfg.httpAdditionalHeaders = nil
        hopCfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        guard pinnedRoute.configure(configuration: hopCfg) else {
            pinnedRoute.close()
            return nil
        }
        // P143: Give each pooled origin its own serial OperationQueue so different origins do not head-of-line block.
        let hopQueue = OperationQueue()
        hopQueue.name = "com.dialbird.auth.proxy.session.\(origin.host)"
        hopQueue.maxConcurrentOperationCount = 1
        hopQueue.qualityOfService = .userInitiated
        let hopSession = URLSession(configuration: hopCfg, delegate: delegate, delegateQueue: hopQueue)
        let createdNow = ProcessInfo.processInfo.systemUptime
        let newEntry = PooledPinnedSessionEntry(
            key: key,
            pinnedRoute: pinnedRoute,
            session: hopSession,
            lastUsedUptime: createdNow,
            lastUsedSeq: 0,
            retired: useOverflow
        )

        var postCreateRetire: [PooledPinnedSessionEntry] = []
        poolLock.lock()
        if useOverflow || poolGeneration != expectedGen {
            newEntry.retired = true
            newEntry.activeLeases = 1
            poolLock.unlock()
            return PooledPinnedSessionLease(owner: self, entry: newEntry)
        }
        if let raced = pinnedSessionPool[key], !raced.retired,
           raced.activeLeases < Self.maxConcurrentLeasesPerPinnedSession {
            raced.activeLeases += 1
            poolNextSeq &+= 1
            raced.lastUsedSeq = poolNextSeq
            raced.lastUsedUptime = createdNow
            poolLock.unlock()
            hopSession.invalidateAndCancel()
            pinnedRoute.close()
            return PooledPinnedSessionLease(owner: self, entry: raced)
        }
        if let displaced = pinnedSessionPool.removeValue(forKey: key) {
            displaced.retired = true
            if displaced.activeLeases == 0 {
                postCreateRetire.append(displaced)
            }
        }
        pruneIdlePinnedSessionsLocked(nowUptime: createdNow, into: &postCreateRetire)
        while pinnedSessionPool.count >= Self.maxPooledPinnedSessions {
            guard let victimKey = pinnedSessionPool.min(by: { lhs, rhs in
                let lhsIdle = (lhs.value.activeLeases == 0)
                let rhsIdle = (rhs.value.activeLeases == 0)
                if lhsIdle != rhsIdle { return lhsIdle }
                return lhs.value.lastUsedSeq < rhs.value.lastUsedSeq
            })?.key, let victim = pinnedSessionPool.removeValue(forKey: victimKey) else {
                break
            }
            victim.retired = true
            if victim.activeLeases == 0 {
                postCreateRetire.append(victim)
            }
        }
        poolNextSeq &+= 1
        newEntry.activeLeases = 1
        newEntry.lastUsedSeq = poolNextSeq
        newEntry.lastUsedUptime = createdNow
        pinnedSessionPool[key] = newEntry
        schedulePinnedPoolPruneLocked(delay: Self.pinnedSessionIdleTtlSeconds)
        poolLock.unlock()
        retireEntries(postCreateRetire, cancelImmediately: false)
        return PooledPinnedSessionLease(owner: self, entry: newEntry)
    }

    fileprivate func releasePooledPinnedSession(_ entry: PooledPinnedSessionEntry) {
        let current = ProcessInfo.processInfo.systemUptime
        var toRetire: [PooledPinnedSessionEntry] = []
        poolLock.lock()
        entry.activeLeases = max(0, entry.activeLeases - 1)
        poolNextSeq &+= 1
        entry.lastUsedSeq = poolNextSeq
        entry.lastUsedUptime = current
        if entry.activeLeases == 0 && entry.retired {
            if pinnedSessionPool[entry.key] === entry {
                pinnedSessionPool.removeValue(forKey: entry.key)
            }
            toRetire.append(entry)
        }
        pruneIdlePinnedSessionsLocked(nowUptime: current, into: &toRetire)
        if !pinnedSessionPool.isEmpty {
            schedulePinnedPoolPruneLocked(delay: Self.pinnedSessionIdleTtlSeconds)
        }
        poolLock.unlock()
        retireEntries(toRetire, cancelImmediately: false)
    }

    fileprivate func handlePinnedSessionInvalidated(_ invalidatedSession: URLSession) {
        var toCloseRoute: ApplePinnedHttpRoute? = nil
        poolLock.lock()
        if let entry = pinnedSessionPool.values.first(where: { $0.session === invalidatedSession }) {
            entry.retired = true
            pinnedSessionPool.removeValue(forKey: entry.key)
            if entry.activeLeases == 0 {
                toCloseRoute = entry.pinnedRoute
            }
        }
        poolLock.unlock()
        toCloseRoute?.close()
    }

    func invalidatePinnedSessionPool() {
        var toRetire: [PooledPinnedSessionEntry] = []
        poolLock.lock()
        poolGeneration &+= 1
        for entry in pinnedSessionPool.values {
            entry.retired = true
            if entry.activeLeases == 0 {
                toRetire.append(entry)
            }
        }
        pinnedSessionPool.removeAll()
        poolLock.unlock()
        retireEntries(toRetire, cancelImmediately: true)
    }

    /// Caller must hold `poolLock`.
    private func pruneIdlePinnedSessionsLocked(nowUptime: TimeInterval, into toRetire: inout [PooledPinnedSessionEntry]) {
        guard !pinnedSessionPool.isEmpty else { return }
        var expiredKeys: [PinnedSessionPoolKey] = []
        for (key, entry) in pinnedSessionPool where entry.activeLeases == 0 {
            if entry.retired || (nowUptime - entry.lastUsedUptime) >= Self.pinnedSessionIdleTtlSeconds {
                expiredKeys.append(key)
            }
        }
        for key in expiredKeys {
            if let removed = pinnedSessionPool.removeValue(forKey: key) {
                removed.retired = true
                toRetire.append(removed)
            }
        }
    }

    /// Caller must hold `poolLock`.
    private func schedulePinnedPoolPruneLocked(delay: TimeInterval) {
        guard !poolPruneScheduled else { return }
        poolPruneScheduled = true
        let clampedDelay = max(1.0, delay)
        poolPruneQueue.asyncAfter(deadline: .now() + clampedDelay) { [weak self] in
            self?.runScheduledPinnedPoolPrune()
        }
    }

    private func runScheduledPinnedPoolPrune() {
        let current = ProcessInfo.processInfo.systemUptime
        var toRetire: [PooledPinnedSessionEntry] = []
        poolLock.lock()
        poolPruneScheduled = false
        pruneIdlePinnedSessionsLocked(nowUptime: current, into: &toRetire)
        if !pinnedSessionPool.isEmpty {
            let nextRemaining = pinnedSessionPool.values
                .filter { $0.activeLeases == 0 }
                .map { Self.pinnedSessionIdleTtlSeconds - (current - $0.lastUsedUptime) }
                .min() ?? Self.pinnedSessionIdleTtlSeconds
            schedulePinnedPoolPruneLocked(delay: nextRemaining)
        }
        poolLock.unlock()
        retireEntries(toRetire, cancelImmediately: false)
    }

    private func retireEntries(_ entries: [PooledPinnedSessionEntry], cancelImmediately: Bool) {
        for entry in entries {
            if cancelImmediately {
                entry.session.invalidateAndCancel()
            } else {
                entry.session.finishTasksAndInvalidate()
            }
            entry.pinnedRoute.close()
        }
    }

    private func sendSimpleErrorAndClose(conn: NWConnection, status: String) {
        let payload = Data("HTTP/1.1 \(status)\r\nConnection: close\r\n\r\n".utf8)
        conn.send(content: payload, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
            conn.cancel()
        })
    }
}

private final class DashXmlNode {
    let name: String
    var attributes: [(String, String)]
    var textContent: String = ""
    var children: [DashXmlNode] = []

    init(name: String, attributes: [(String, String)]) {
        self.name = name
        self.attributes = attributes
    }
}

private final class DashXmlTreeBuilder: NSObject, XMLParserDelegate {
    private var root: DashXmlNode?
    private var stack: [DashXmlNode] = []
    private var parseFailed = false

    func parse(xml: String) -> DashXmlNode? {
        guard let data = xml.data(using: .utf8) else { return nil }
        let parser = XMLParser(data: data)
        parser.shouldProcessNamespaces = false
        parser.shouldReportNamespacePrefixes = false
        parser.shouldResolveExternalEntities = false
        parser.externalEntityResolvingPolicy = .never
        parser.delegate = self
        guard parser.parse(), !parseFailed else { return nil }
        return root
    }

    func parser(
        _ parser: XMLParser,
        didStartElement elementName: String,
        namespaceURI: String?,
        qualifiedName qName: String?,
        attributes attributeDict: [String: String] = [:]
    ) {
        let sortedAttrs = attributeDict.sorted { $0.key < $1.key }
        let node = DashXmlNode(name: elementName, attributes: sortedAttrs)
        if let parent = stack.last {
            parent.children.append(node)
        } else {
            root = node
        }
        stack.append(node)
    }

    func parser(_ parser: XMLParser, foundCharacters string: String) {
        stack.last?.textContent.append(string)
    }

    func parser(_ parser: XMLParser, foundCDATA CDATABlock: Data) {
        if let text = String(data: CDATABlock, encoding: .utf8) {
            stack.last?.textContent.append(text)
        }
    }

    func parser(
        _ parser: XMLParser,
        didEndElement elementName: String,
        namespaceURI: String?,
        qualifiedName qName: String?
    ) {
        if !stack.isEmpty {
            stack.removeLast()
        }
    }

    func parser(_ parser: XMLParser, parseErrorOccurred parseError: Error) {
        parseFailed = true
    }
}
