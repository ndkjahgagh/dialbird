import Foundation
import DialbirdCore
import Network
import XCTest
@testable import Dialbird

final class AppleTransportSafetyTests: XCTestCase {
    func testCloneEnvelopeAndPinnedRouteBudgets() throws {
        let limits = AppleCloneLimits.shared
        XCTAssertGreaterThan(limits.responseBytes, limits.backupBytes)
        let body = CloneResponseDelegate(pin: String(repeating: "0", count: 64), limit: 8)
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let task = session.dataTask(with: try XCTUnwrap(URL(string: "https://example.invalid")))
        body.urlSession(session, dataTask: task, didReceive: Data(count: 8))
        XCTAssertFalse(body.oversized)
        body.urlSession(session, dataTask: task, didReceive: Data(count: 1))
        XCTAssertTrue(body.oversized)
        XCTAssertEqual(body.bytes.count, 8)
        let short = ApplePinnedHttpPolicy(host: "example.invalid", port: 443, approvedAddressLiterals: ["192.0.2.1"], connectTimeoutMs: 100)
        let long = ApplePinnedHttpPolicy(host: "example.invalid", port: 443, approvedAddressLiterals: ["192.0.2.1"], connectTimeoutMs: 8000)
        XCTAssertNotEqual(short?.cacheKey, long?.cacheKey)
    }
    func testPinnedRouteAllowsOnlyTheVettedOriginAndAddresses() throws {
        let policy = try XCTUnwrap(ApplePinnedHttpPolicy(
            host: "guide.example",
            port: 443,
            approvedAddressLiterals: ["192.0.2.5", "2001:db8::5"]
        ))

        // URL loading can supply the original authority or one approved address.
        XCTAssertTrue(policy.permits(addressType: 3, address: Data("GUIDE.EXAMPLE".utf8), portNumber: 443))
        XCTAssertTrue(policy.permits(addressType: 1, address: Data([192, 0, 2, 5]), portNumber: 443))
        XCTAssertTrue(policy.permits(
            addressType: 4,
            address: try XCTUnwrap(IPv6Address("2001:db8::5")).rawValue,
            portNumber: 443
        ))
        // A different resolution or redirect cannot select an address on this route.
        XCTAssertFalse(policy.permits(addressType: 1, address: Data([192, 0, 2, 6]), portNumber: 443))
        XCTAssertFalse(policy.permits(addressType: 3, address: Data("other.example".utf8), portNumber: 443))
        XCTAssertFalse(policy.permits(addressType: 3, address: Data("guide.example".utf8), portNumber: 80))
        XCTAssertNil(ApplePinnedHttpPolicy(host: "guide.example", port: 443, approvedAddressLiterals: ["other.example"]))
        XCTAssertNil(ApplePinnedHttpPolicy(host: "guide.example", port: 443, approvedAddressLiterals: []))
    }

    func testPinnedListenerTimeoutOrCancellationRejectsLateReadiness() throws {
        let port = try XCTUnwrap(NWEndpoint.Port(rawValue: 54321))
        let timedOut = ApplePinnedListenerState()
        XCTAssertFalse(timedOut.waitForPort(until: .now()))
        timedOut.ready(port)
        XCTAssertNil(timedOut.port)

        let cancelled = ApplePinnedListenerState()
        cancelled.stop()
        cancelled.ready(port)
        XCTAssertFalse(cancelled.waitForPort(until: .now()))
        XCTAssertNil(cancelled.port)

        let invalidated = ApplePinnedListenerState()
        invalidated.ready(port)
        invalidated.stop()
        XCTAssertFalse(invalidated.waitForPort(until: .now()))
    }

    func testPinnedListenerPublishesBoundPortAndRetiresItOnce() throws {
        let state = ApplePinnedListenerState()
        let port = try XCTUnwrap(NWEndpoint.Port(rawValue: 54321))
        DispatchQueue.global(qos: .userInitiated).async { state.ready(port) }
        XCTAssertTrue(state.waitForPort(until: .now() + 3))
        XCTAssertEqual(state.port, port)
        state.stop()
        state.stop()
        state.ready(port)
        XCTAssertNil(state.port)
    }

    func testLoopbackRouteConfiguresURLSessionWithoutDirectFailover() async throws {
        // Match the worker-thread path used by the HTTP client, isolated from app traffic.
        let provider = ApplePinnedHttpProvider(maxPooledRoutes: 1, idleTtlSeconds: 0, observeNetworkPath: false)
        let created = await Task.detached(priority: .userInitiated) {
            UncheckedSendable(value: provider.createRoute(
                host: "guide.example",
                port: 443,
                approvedAddressLiterals: ["192.0.2.5"]
            ))
        }.value
        let route = try XCTUnwrap(created.value)
        defer { route.close() }
        let configuration = URLSessionConfiguration.ephemeral
        XCTAssertTrue(route.configure(configuration: configuration))
        let proxy = try XCTUnwrap(configuration.proxyConfigurations.first)
        XCTAssertEqual(configuration.proxyConfigurations.count, 1)
        XCTAssertFalse(proxy.allowFailover)
        route.close()
        XCTAssertFalse(route.configure(configuration: .ephemeral))
        XCTAssertEqual(provider.pooledRouteCount, 0)
    }

    func testURLSessionSendsOriginalAuthorityThroughPinnedRoute() async throws {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        let listener = try NWListener(using: parameters)
        let ready = expectation(description: "HTTP fixture is listening")
        let queue = DispatchQueue(label: "DialbirdTests.pinnedHTTP")
        listener.stateUpdateHandler = { state in
            if case .ready = state { ready.fulfill() }
        }
        listener.newConnectionHandler = { connection in
            connection.start(queue: queue)
            Self.answerHttpFixture(connection, received: Data())
        }
        listener.start(queue: queue)
        defer { listener.cancel() }
        await fulfillment(of: [ready], timeout: 3)
        let port = try XCTUnwrap(listener.port?.rawValue)
        let authority = "dialbird-route-fixture.invalid"
        // Keep this loopback listener out of the app's pool and close it with the lease.
        let provider = ApplePinnedHttpProvider(maxPooledRoutes: 1, idleTtlSeconds: 0, observeNetworkPath: false)
        let route = try XCTUnwrap(provider.createRoute(
            host: authority, port: Int32(port), approvedAddressLiterals: ["127.0.0.1"]
        ))
        defer { route.close() }
        let configuration = URLSessionConfiguration.ephemeral
        // Leave time for the HTTP exchange after the route's 22-second SOCKS handshake budget.
        configuration.timeoutIntervalForRequest = 30
        configuration.timeoutIntervalForResource = 30
        XCTAssertTrue(route.configure(configuration: configuration))
        let session = URLSession(configuration: configuration)
        defer { session.invalidateAndCancel() }
        let url = try XCTUnwrap(URL(string: "http://\(authority):\(port)/guide"))
        let (body, response) = try await session.data(from: url)
        XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 200)
        let request = try XCTUnwrap(String(data: body, encoding: .utf8))
        XCTAssertTrue(request.hasPrefix("GET /guide HTTP/1.1\r\n"))
        XCTAssertTrue(request.lowercased().contains("\r\nhost: \(authority):\(port)\r\n"))
    }

    private static func answerHttpFixture(_ connection: NWConnection, received: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) { data, _, end, error in
            guard error == nil, let data, received.count + data.count <= 8192 else {
                connection.cancel()
                return
            }
            let request = received + data
            guard request.range(of: Data("\r\n\r\n".utf8)) != nil else {
                if end {
                    connection.cancel()
                } else {
                    answerHttpFixture(connection, received: request)
                }
                return
            }
            var response = Data("HTTP/1.1 200 OK\r\nContent-Length: \(request.count)\r\nConnection: close\r\n\r\n".utf8)
            response.append(request)
            connection.send(content: response, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { _ in
                connection.cancel()
            })
        }
    }

    func testSmbIndexLockRequestDoesNotPermitContenderOrDeleteSharing() {
        let request = AppleSmbExclusiveIndexConnection.lockOpenRequest()
        XCTAssertEqual(request.requested_oplock_level, 0)
        XCTAssertEqual(request.impersonation_level, 2)
        XCTAssertEqual(request.share_access, 0)
        XCTAssertEqual(request.file_attributes, 0x80)
        XCTAssertEqual(request.create_disposition, 3) // FILE_OPEN_IF, compatible with SMBJ
        XCTAssertEqual(request.desired_access, 0xC000_0000) // GENERIC_READ | GENERIC_WRITE
        XCTAssertEqual(request.create_options, 0x40) // FILE_NON_DIRECTORY_FILE
        XCTAssertTrue(AppleSmbExclusiveIndexConnection.isLockContention(0xC000_0043))
        XCTAssertTrue(AppleSmbExclusiveIndexConnection.isLockContention(0xC000_0055))
        XCTAssertTrue(AppleSmbExclusiveIndexConnection.isLockContention(0xC000_0056))
        XCTAssertFalse(AppleSmbExclusiveIndexConnection.isLockContention(0xC000_0022)) // ACCESS_DENIED

        XCTAssertEqual(AppleSmbExclusiveIndexConnection.formatHostForConnect("2001:db8::10"), "[2001:db8::10]")
        XCTAssertEqual(AppleSmbExclusiveIndexConnection.formatHostForConnect(" fd12:3456:789a::1 "), "[fd12:3456:789a::1]")
        XCTAssertEqual(AppleSmbExclusiveIndexConnection.formatHostForConnect("[2001:db8::10]"), "[2001:db8::10]")
        XCTAssertEqual(AppleSmbExclusiveIndexConnection.formatHostForConnect("192.168.1.25"), "192.168.1.25")
        XCTAssertEqual(AppleSmbExclusiveIndexConnection.formatHostForConnect("nas.local"), "nas.local")
        XCTAssertEqual(AppleSmbExclusiveIndexConnection.formatHostForConnect("nas.local:1445"), "nas.local:1445")
        XCTAssertEqual(AppleSmbExclusiveIndexConnection.formatHostForConnect("[fd12::1]:1445"), "[fd12::1]:1445")
        XCTAssertTrue(AppleNetworkAddressPolicy.isPrivateOrLanHost("nas"))
        XCTAssertFalse(AppleNetworkAddressPolicy.isPrivateOrLanHost("cdn.example.org"))
    }

    func testProtectedHlsDetectsExtensionlessGenericBodiesAcrossCallbacks() throws {
        let finalUrl = try XCTUnwrap(URL(string: "https://cdn.example/redirected/master"))
        XCTAssertFalse(AppleHlsPrefix.isAdvertised(contentType: "application/octet-stream", finalUrl: finalUrl))

        var sniff = AppleHlsPrefix()
        XCTAssertEqual(sniff.observe(Data([0xEF, 0xBB])), .needMore)
        XCTAssertEqual(sniff.observe(Data([0xBF]) + Data("#EXT".utf8)), .needMore)
        XCTAssertEqual(sniff.observe(Data("M3U\n".utf8)), .playlist)

        let rewritten = AppleOriginBoundAuthProxy.rewriteHlsPlaylist(
            "#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"keys/k\"\nchild\n",
            playlistUrl: finalUrl
        ) { target in URL(string: "http://127.0.0.1/relay" + target.path) }
        XCTAssertTrue(rewritten.contains("127.0.0.1/relay/redirected/keys/k"))
        XCTAssertTrue(rewritten.contains("127.0.0.1/relay/redirected/child"))

        var media = AppleHlsPrefix()
        XCTAssertEqual(media.observe(Data(repeating: 0x47, count: 1024)), .ordinary)
        XCTAssertEqual(media.bytes.count, AppleHlsPrefix.maximumPrefixBytes)
    }

    func testXtreamTransportStreamAndPlaylistDetection() throws {
        let ts = try XCTUnwrap(URL(string: "http://media.example/live/demo.ts"))
        XCTAssertTrue(AppleHlsPrefix.isExplicitMediaType("video/mp2t"))
        XCTAssertFalse(AppleHlsPrefix.isAdvertised(contentType: "video/mp2t", finalUrl: ts))

        // A null MPEG-TS packet cut across network callbacks must remain ordinary media.
        let packet = Data([0x47, 0x1F, 0xFF, 0x10]) + Data(repeating: 0xFF, count: 184)
        var media = AppleHlsPrefix()
        XCTAssertEqual(media.observe(packet.prefix(1)), .ordinary)
        XCTAssertEqual(media.observe(packet.dropFirst() + packet + packet), .ordinary)
        XCTAssertEqual(media.bytes.count, AppleHlsPrefix.maximumPrefixBytes)

        let playlist = try XCTUnwrap(URL(string: "http://media.example/get.php?type=m3u_plus&output=mpegts"))
        XCTAssertFalse(AppleHlsPrefix.isAdvertised(contentType: "application/octet-stream", finalUrl: playlist))
        var generic = AppleHlsPrefix()
        XCTAssertEqual(generic.observe(Data(" \r\n#EXT".utf8)), .needMore)
        XCTAssertEqual(generic.observe(Data("M3U\r\n".utf8)), .playlist)
    }

    func testProtectedHlsRejectsOversizeAndIncompleteRange() {
        XCTAssertFalse(AppleHlsPrefix.canBuffer(
            expectedLength: Int64(AppleHlsPrefix.maximumPlaylistBytes) + 1,
            status: 200,
            contentRange: nil
        ))
        XCTAssertFalse(AppleHlsPrefix.canBuffer(expectedLength: 3, status: 206, contentRange: "bytes 0-2/9"))
        XCTAssertFalse(AppleHlsPrefix.canBuffer(expectedLength: 3, status: 206, contentRange: "bytes 6-8/9"))
        XCTAssertTrue(AppleHlsPrefix.canBuffer(expectedLength: 9, status: 206, contentRange: "bytes 0-8/9"))
        var undecidable = AppleHlsPrefix()
        XCTAssertEqual(undecidable.observe(Data(repeating: 0x20, count: 513)), .ambiguous)
    }

    func testManifestRangeMustAgreeWithTransferLength() {
        XCTAssertFalse(AppleHlsPrefix.canBuffer(expectedLength: 3, status: 206, contentRange: "bytes 0-8/9"))
        XCTAssertFalse(AppleHlsPrefix.canBuffer(expectedLength: 10, status: 206, contentRange: "bytes 0-8/9"))
        XCTAssertFalse(AppleHlsPrefix.canBuffer(expectedLength: 3, status: 200, contentRange: "bytes 0-2/9"))
        XCTAssertFalse(AppleHlsPrefix.canBuffer(expectedLength: 0, status: 204, contentRange: nil))
        XCTAssertTrue(AppleHlsPrefix.canBuffer(expectedLength: -1, status: 206, contentRange: "bytes 0-8/9"))
        XCTAssertTrue(AppleHlsPrefix.canBuffer(expectedLength: 9, status: 206, contentRange: "bytes 0-8/9"))
        XCTAssertTrue(AppleHlsPrefix.canBuffer(expectedLength: -1, status: 200, contentRange: nil))
    }

    func testProtectedGenericHlsSeekReturnsACompleteRewrittenPlaylist() async throws {
        let (body, response, proxyUrl) = try await requestProtectedNonzeroRange("master")
        try assertRewrittenFixturePlaylist(body, response: response, proxyUrl: proxyUrl)
    }

    func testProtectedByteZeroShortProbeAndMidPrefixRangeRewriteUnlabelledHls() async throws {
        for rangeHeader in ["bytes=0-1", "bytes=0-64"] {
            let (body, response, proxyUrl) = try await requestProtected("master", rangeHeader: rangeHeader)
            try assertRewrittenFixturePlaylist(body, response: response, proxyUrl: proxyUrl)
        }

        let (mediaSlice, mediaResp, _) = try await requestProtected("media", rangeHeader: "bytes=0-1")
        XCTAssertEqual(mediaResp.statusCode, 206)
        XCTAssertEqual(mediaResp.value(forHTTPHeaderField: "Content-Range"), "bytes 0-1/\(AppleRangeOriginFixture.media.count)")
        XCTAssertEqual(mediaSlice, AppleRangeOriginFixture.media.subdata(in: 0..<2))

        let (ambiguousBody, ambiguousResp, _) = try await requestProtected("whitespace-padded", rangeHeader: "bytes=0-64")
        XCTAssertEqual(ambiguousResp.statusCode, 502)
        XCTAssertTrue(ambiguousBody.isEmpty)
    }

    func testProtectedAdvertisedStaticPlaylistRangeReloadsFullRewrittenPlaylist() async throws {
        for rangeHeader in ["bytes=0-1", "bytes=0-64"] {
            let (body, response, proxyUrl) = try await requestProtected("static.m3u8", rangeHeader: rangeHeader)
            try assertRewrittenFixturePlaylist(body, response: response, proxyUrl: proxyUrl)
        }
    }

    func testUpstreamIdentityAcceptEncodingAndCompressedResponseFraming() async throws {
        let url = try XCTUnwrap(URL(string: "https://origin.example/live/stream.ts"))
        let origin = AppleStreamSecurity.NormalizedOrigin(url: url)

        let unrangedGet = AppleStreamSecurity.buildUpstreamRequest(
            targetUrl: url,
            initialOrigin: origin,
            initialHeaders: ["Accept-Encoding": "gzip, deflate, br"],
            method: "GET",
            rangeHeader: nil
        )
        XCTAssertEqual(unrangedGet.value(forHTTPHeaderField: "Accept-Encoding"), "identity")

        let headReq = AppleStreamSecurity.buildUpstreamRequest(
            targetUrl: url,
            initialOrigin: origin,
            initialHeaders: [:],
            method: "HEAD",
            rangeHeader: nil
        )
        XCTAssertEqual(headReq.value(forHTTPHeaderField: "Accept-Encoding"), "identity")

        let gzipResponse = try XCTUnwrap(HTTPURLResponse(
            url: url,
            statusCode: 200,
            httpVersion: "HTTP/1.1",
            headerFields: [
                "Content-Type": "video/mp2t",
                "Content-Encoding": "gzip",
                "Content-Length": "42",
                "Content-Range": "bytes 0-41/100",
                "Accept-Ranges": "bytes"
            ]
        ))
        let strippedHeaders = try XCTUnwrap(
            String(data: AppleOriginBoundRedirectDelegate.buildHttpResponseHeaderBlock(from: gzipResponse), encoding: .utf8)
        ).lowercased()
        XCTAssertTrue(strippedHeaders.contains("content-type: video/mp2t\r\n"))
        XCTAssertTrue(strippedHeaders.contains("accept-ranges: bytes\r\n"))
        XCTAssertFalse(strippedHeaders.contains("content-length:"))
        XCTAssertFalse(strippedHeaders.contains("content-range:"))
        XCTAssertFalse(strippedHeaders.contains("content-encoding:"))

        let identityResponse = try XCTUnwrap(HTTPURLResponse(
            url: url,
            statusCode: 206,
            httpVersion: "HTTP/1.1",
            headerFields: [
                "Content-Type": "video/mp2t",
                "Content-Encoding": "IDENTITY",
                "Content-Length": "42",
                "Content-Range": "bytes 0-41/100"
            ]
        ))
        let preservedHeaders = try XCTUnwrap(
            String(data: AppleOriginBoundRedirectDelegate.buildHttpResponseHeaderBlock(from: identityResponse), encoding: .utf8)
        ).lowercased()
        XCTAssertTrue(preservedHeaders.contains("content-length: 42\r\n"))
        XCTAssertTrue(preservedHeaders.contains("content-range: bytes 0-41/100\r\n"))

        let (decompressedBody, decompressedResp, _) = try await requestProtected("compressed-media", rangeHeader: nil)
        XCTAssertEqual(decompressedResp.statusCode, 200)
        XCTAssertNil(decompressedResp.value(forHTTPHeaderField: "Content-Length"))
        XCTAssertEqual(decompressedBody, AppleRangeOriginFixture.media)
    }

    private func assertRewrittenFixturePlaylist(
        _ body: Data,
        response: HTTPURLResponse,
        proxyUrl: URL
    ) throws {
        XCTAssertEqual(response.statusCode, 200)
        XCTAssertEqual(response.value(forHTTPHeaderField: "Content-Type"), "application/vnd.apple.mpegurl")
        XCTAssertNil(response.value(forHTTPHeaderField: "Content-Range"))
        XCTAssertEqual(response.value(forHTTPHeaderField: "Content-Length"), String(body.count))
        let playlist = try XCTUnwrap(String(data: body, encoding: .utf8))
        XCTAssertTrue(playlist.hasPrefix("#EXTM3U\n"))
        XCTAssertTrue(playlist.contains("#EXT-X-ENDLIST"))
        let lines = playlist.components(separatedBy: "\n")
        let keyLine = try XCTUnwrap(lines.first { $0.hasPrefix("#EXT-X-KEY:") })
        let key = try XCTUnwrap(keyLine.components(separatedBy: "\"").dropFirst().first)
        let child = try XCTUnwrap(lines.first { $0.hasPrefix("http://") })
        for (rewritten, target) in [(key, "keys/key"), (child, "segments/first")] {
            let url = try XCTUnwrap(URL(string: rewritten))
            XCTAssertEqual(url.host, proxyUrl.host)
            XCTAssertEqual(url.port, proxyUrl.port)
            XCTAssertEqual(url.pathComponents.prefix(4), proxyUrl.pathComponents.prefix(4))
            let encodedTarget = try XCTUnwrap(url.pathComponents.dropLast().last)
            XCTAssertEqual(
                AppleOriginBoundAuthProxy.decodeProxyTarget(encodedTarget)?.absoluteString,
                "https://d47-origin.invalid/protected/\(target)"
            )
        }
    }

    func testProtectedGenericMediaSeekPreservesOriginalRangeEvenWhenSliceLooksLikeHls() async throws {
        let media = AppleRangeOriginFixture.media
        let range = AppleRangeOriginFixture.seek
        for path in ["media", "media-no-validator"] {
            let (body, response, _) = try await requestProtectedNonzeroRange(path)
            XCTAssertEqual(response.statusCode, 206, path)
            XCTAssertEqual(response.value(forHTTPHeaderField: "Content-Type"), "application/octet-stream")
            XCTAssertEqual(response.value(forHTTPHeaderField: "Accept-Ranges"), "bytes")
            XCTAssertEqual(
                response.value(forHTTPHeaderField: "Content-Range"),
                "bytes \(range.lowerBound)-\(range.upperBound - 1)/\(media.count)"
            )
            XCTAssertEqual(response.value(forHTTPHeaderField: "Content-Length"), String(range.count))
            XCTAssertEqual(body, media.subdata(in: range))
        }
    }

    func testProtectedGenericNonzeroRangeFailsClosedWithoutAUsablePlaylistOrProbe() async throws {
        let cases = ["probe-error", "probe-at-nonzero-offset", "mislabelled-probe", "partial-reload"]
        for path in cases {
            let (body, response, _) = try await requestProtectedNonzeroRange(path)
            XCTAssertEqual(response.statusCode, 502, path)
            XCTAssertNil(response.value(forHTTPHeaderField: "Content-Range"), path)
            XCTAssertTrue(body.isEmpty, path)
        }
    }

    func testProtectedGenericNonzeroRangeRejectsConflictingProbeValidator() async throws {
        let (body, response, _) = try await requestProtectedNonzeroRange("changed-validator")

        XCTAssertEqual(response.statusCode, 502)
        XCTAssertNil(response.value(forHTTPHeaderField: "Content-Range"))
        XCTAssertTrue(body.isEmpty)
    }

    private func requestProtectedNonzeroRange(_ path: String) async throws -> (Data, HTTPURLResponse, URL) {
        try await requestProtected(path, rangeHeader: AppleRangeOriginFixture.seekHeader)
    }

    // Keep the listener alive across range probes as the player does. Each request
    // still owns a separate route and the fixture disallows caching its responses.
    private static let rangeProxy: AppleOriginBoundAuthProxy = {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [AppleRangeOriginFixture.self]
        return AppleOriginBoundAuthProxy(configuration: configuration)
    }()

    private func requestProtected(_ path: String, rangeHeader: String?) async throws -> (Data, HTTPURLResponse, URL) {
        let proxy = Self.rangeProxy
        let target = try XCTUnwrap(URL(string: "https://d47-origin.invalid/protected/\(path)?clip=fixture"))
        let registration = await proxy.registerRouteAsync(
            targetUrl: target,
            headers: ["Authorization": AppleRangeOriginFixture.authorization]
        )
        let route = try XCTUnwrap(registration, "Failed to register fixture route for \(path)")
        defer { proxy.revokeRoute(route.routeId) }

        let player = URLSession(configuration: .ephemeral)
        defer { player.invalidateAndCancel() }
        var request = URLRequest(url: route.proxyUrl, timeoutInterval: 8)
        if let rangeHeader {
            request.setValue(rangeHeader, forHTTPHeaderField: "Range")
        }
        let (body, response) = try await player.data(for: request)
        return (body, try XCTUnwrap(response as? HTTPURLResponse), route.proxyUrl)
    }

    func testProxySendBudgetBoundsBackpressureAndNeverResumesAfterOverflow() {
        let budget = AppleProxySendBudget(lowWater: 2, highWater: 5, capacity: 8)
        var events: [String] = []
        XCTAssertTrue(budget.admit(4) { events.append("suspend") })
        XCTAssertTrue(budget.admit(2) { events.append("suspend") })
        budget.complete(3) { events.append("resume") }
        XCTAssertEqual(events, ["suspend"])
        budget.complete(1) { events.append("resume") }
        XCTAssertEqual(events, ["suspend", "resume"])

        XCTAssertTrue(budget.admit(6) { events.append("suspend") })
        XCTAssertFalse(budget.admit(1) { events.append("suspend") })
        budget.complete(8) { events.append("resume") }
        XCTAssertFalse(budget.admit(1) { events.append("suspend") })
        XCTAssertEqual(events, ["suspend", "resume", "suspend"])
    }

    func testRegisterRouteHonorsAllowPrivateLanFlagForPlexDirectAndTailscaleHosts() throws {
        let proxy = AppleOriginBoundAuthProxy(configuration: .ephemeral)
        let plexUrl = try XCTUnwrap(URL(string: "https://192-168-1-50.abc123.plex.direct:32400/library/parts/1/file.mkv"))
        let tsUrl = try XCTUnwrap(URL(string: "https://nas.tail1234.ts.net:8096/Videos/1/stream"))
        XCTAssertFalse(AppleStreamSecurity.isPrivateOrLanUrl(plexUrl))
        XCTAssertFalse(AppleStreamSecurity.isPrivateOrLanUrl(tsUrl))

        let routeDefault = try XCTUnwrap(proxy.registerRoute(targetUrl: plexUrl, headers: ["X-Plex-Token": "tok"]))
        XCTAssertEqual(proxy.initialTargetIsLan(routeId: routeDefault.routeId), false)
        proxy.revokeRoute(routeDefault.routeId)
        let routeLan = try XCTUnwrap(proxy.registerRoute(targetUrl: plexUrl, headers: ["X-Plex-Token": "tok"], allowPrivateLan: true))
        XCTAssertEqual(proxy.initialTargetIsLan(routeId: routeLan.routeId), true)
        proxy.revokeRoute(routeLan.routeId)
        let routeTs = try XCTUnwrap(proxy.registerRoute(targetUrl: tsUrl, headers: ["Authorization": "MediaBrowser Token=\"t\""], allowPrivateLan: true))
        XCTAssertEqual(proxy.initialTargetIsLan(routeId: routeTs.routeId), true)
        proxy.revokeRoute(routeTs.routeId)
    }

    func testProxySendCompletionCannotResumeAheadOfPendingSuspension() {
        let budget = AppleProxySendBudget(lowWater: 0, highWater: 2, capacity: 4)
        let suspendEntered = DispatchSemaphore(value: 0)
        let allowSuspend = DispatchSemaphore(value: 0)
        let suspendFinished = DispatchSemaphore(value: 0)
        let completionEntered = DispatchSemaphore(value: 0)
        let completed = DispatchSemaphore(value: 0)
        let resumed = DispatchSemaphore(value: 0)
        DispatchQueue.global().async {
            _ = budget.admit(2) {
                suspendEntered.signal()
                _ = allowSuspend.wait(timeout: .now() + 2)
            }
            suspendFinished.signal()
        }
        XCTAssertEqual(suspendEntered.wait(timeout: .now() + 2), .success)
        DispatchQueue.global().async {
            completionEntered.signal()
            budget.complete(2, resume: { resumed.signal() })
            completed.signal()
        }
        XCTAssertEqual(completionEntered.wait(timeout: .now() + 2), .success)
        XCTAssertEqual(completed.wait(timeout: .now() + .milliseconds(100)), .timedOut)
        allowSuspend.signal()
        XCTAssertEqual(suspendFinished.wait(timeout: .now() + 2), .success)
        XCTAssertEqual(resumed.wait(timeout: .now() + 2), .success)
        XCTAssertEqual(completed.wait(timeout: .now() + 2), .success)
    }

    func testStreamSecurityBlocksIpv4MappedIpv6ZoneIdsAndAmbiguousNumericIpv4() throws {
        // IPv4-mapped IPv6 loopback, cloud metadata, and RFC1918 addresses must be detected.
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("[::ffff:127.0.0.1]"))
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("::ffff:127.0.0.1"))
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("[::ffff:169.254.169.254]"))
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("::ffff:169.254.169.254"))
        XCTAssertTrue(AppleStreamSecurity.isPrivateOrLanUrl(try XCTUnwrap(URL(string: "http://[::ffff:127.0.0.1]/live.ts"))))
        XCTAssertTrue(AppleStreamSecurity.isPrivateOrLanUrl(try XCTUnwrap(URL(string: "http://[::ffff:169.254.169.254]/latest/meta-data"))))
        XCTAssertTrue(AppleStreamSecurity.isPrivateOrLanUrl(try XCTUnwrap(URL(string: "http://[::ffff:192.168.1.1]/stream.m3u8"))))
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("64:ff9b::127.0.0.1"))
        XCTAssertTrue(AppleNetworkAddressPolicy.isPrivateOrLanHost("64:ff9b::192.168.1.1"))

        // IPv6 %zone identifiers must be stripped before address classification.
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("[fe80::1%25en0]"))
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("fe80::1%en0"))
        XCTAssertTrue(AppleStreamSecurity.isPrivateOrLanUrl(try XCTUnwrap(URL(string: "http://[fe80::1%25en0]/live.ts"))))

        // Ambiguous decimal / hex / octal / shorthand IPv4 literals must be blocked.
        XCTAssertTrue(AppleNetworkAddressPolicy.isAmbiguousNumericIpv4Literal("2130706433"))
        XCTAssertTrue(AppleNetworkAddressPolicy.isAmbiguousNumericIpv4Literal("0x7f000001"))
        XCTAssertTrue(AppleNetworkAddressPolicy.isAmbiguousNumericIpv4Literal("0177.0.0.1"))
        XCTAssertTrue(AppleNetworkAddressPolicy.isAmbiguousNumericIpv4Literal("127.1"))
        XCTAssertFalse(AppleNetworkAddressPolicy.isAmbiguousNumericIpv4Literal("192.168.1.50"))
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("2130706433"))
        XCTAssertTrue(AppleStreamSecurity.isLoopbackOrMetadataHost("0x7f000001"))
        XCTAssertTrue(AppleStreamSecurity.isPrivateOrLanUrl(try XCTUnwrap(URL(string: "http://2130706433/live.ts"))))
        XCTAssertTrue(AppleStreamSecurity.isPrivateOrLanUrl(try XCTUnwrap(URL(string: "http://0x7f000001/live.ts"))))

        // Canonical public IPv4/IPv6 remains permitted.
        XCTAssertFalse(AppleStreamSecurity.isLoopbackOrMetadataHost("93.184.216.34"))
        XCTAssertFalse(AppleStreamSecurity.isPrivateOrLanUrl(try XCTUnwrap(URL(string: "https://93.184.216.34/live.m3u8"))))
    }

    func testHlsRewriterHandlesCaseInsensitiveAndUnquotedUriOrphanedExtinfAndDashMpd() throws {
        let playlistUrl = try XCTUnwrap(URL(string: "http://cdn.example/live/master.m3u8"))
        let hls = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-KEY:METHOD=AES-128,uri="keys/lower.key"
        #EXT-X-MAP:URI=http://cdn.example/init/unquoted.mp4,BYTERANGE="100@0"
        #EXT-X-KEY:METHOD=AES-128,URI=http://127.0.0.1/blocked.key
        #EXTINF:6.0,Blocked Metadata Segment
        http://[::ffff:169.254.169.254]/meta.ts
        #EXTINF:6.0,Valid Segment
        segments/good.ts
        #EXT-X-ENDLIST
        """

        let rewritten = AppleOriginBoundAuthProxy.rewriteHlsPlaylist(hls, playlistUrl: playlistUrl) { target in
            URL(string: "http://127.0.0.1/relay" + target.path)
        }
        XCTAssertTrue(rewritten.contains("uri=\"http://127.0.0.1/relay/live/keys/lower.key\""))
        XCTAssertTrue(rewritten.contains("URI=http://127.0.0.1/relay/init/unquoted.mp4,BYTERANGE=\"100@0\""))
        XCTAssertFalse(rewritten.contains("blocked.key"))
        XCTAssertFalse(rewritten.contains("169.254.169.254"))
        // Orphaned #EXTINF preceding the blocked segment must be removed while keeping the valid segment's #EXTINF.
        XCTAssertFalse(rewritten.contains("Blocked Metadata Segment"))
        XCTAssertTrue(rewritten.contains("#EXTINF:6.0,Valid Segment"))
        XCTAssertTrue(rewritten.contains("http://127.0.0.1/relay/live/segments/good.ts"))

        // DASH .mpd manifest rewriting covers BaseURL, Location, initialization, templated media, unsafe stripping, and XXE rejection.
        let mpdUrl = try XCTUnwrap(URL(string: "https://cdn.example/dash/stream.mpd"))
        let mpd = """
        <?xml version="1.0" encoding="UTF-8"?>
        <MPD type="static">
          <Location>https://cdn.example/dash/updated.mpd</Location>
          <BaseURL>https://cdn.example/dash/media/</BaseURL>
          <BaseURL>http://127.0.0.1/evil/</BaseURL>
          <Period>
            <AdaptationSet>
              <SegmentTemplate initialization="init.mp4" media="chunk_$Number$.m4s" />
            </AdaptationSet>
          </Period>
        </MPD>
        """
        let rewrittenMpd = try XCTUnwrap(
            AppleOriginBoundAuthProxy.rewriteDashManifest(mpd, manifestUrl: mpdUrl) { target in
                URL(string: "http://127.0.0.1/relay" + target.path)
            }
        )
        XCTAssertTrue(rewrittenMpd.contains("http://127.0.0.1/relay/dash/updated.mpd"))
        XCTAssertTrue(rewrittenMpd.contains("<BaseURL>http://127.0.0.1/relay/dash/media"))
        XCTAssertTrue(rewrittenMpd.contains("initialization=\"http://127.0.0.1/relay/dash/media/init.mp4\""))
        XCTAssertTrue(rewrittenMpd.contains("media=\"http://127.0.0.1/relay/dash/media/chunk_$Number$.m4s\""))
        XCTAssertFalse(rewrittenMpd.contains("evil"))

        // DTD / XXE manifests must be rejected outright.
        let xxeMpd = "<!DOCTYPE MPD [ <!ENTITY xxe SYSTEM \"file:///etc/passwd\"> ]><MPD>&xxe;</MPD>"
        XCTAssertNil(AppleOriginBoundAuthProxy.rewriteDashManifest(xxeMpd, manifestUrl: mpdUrl) { $0 })
    }

    func testDashTemplateInheritedByRepresentationsResolvesAgainstEachRepresentationBaseUrl() throws {
        let mpdUrl = try XCTUnwrap(URL(string: "https://cdn.example/dash/stream.mpd"))
        let mpd = """
        <MPD type="static">
          <Period>
            <AdaptationSet>
              <SegmentTemplate initialization="init.mp4" media="$Number$.m4s" timescale="1000" />
              <Representation id="v1"><BaseURL>video/720/</BaseURL></Representation>
              <Representation id="v2">
                <BaseURL>video/1080/</BaseURL>
                <SegmentTemplate media="hd_$Number$.m4s" />
              </Representation>
              <Representation id="v3">
                <BaseURL>video/single.mp4</BaseURL>
                <SegmentBase indexRange="0-100" />
              </Representation>
            </AdaptationSet>
          </Period>
        </MPD>
        """
        let rewritten = try XCTUnwrap(
            AppleOriginBoundAuthProxy.rewriteDashManifest(mpd, manifestUrl: mpdUrl) { target in
                URL(string: "http://127.0.0.1/relay" + target.path)
            }
        )
        let representations = rewritten.components(separatedBy: "<Representation ").dropFirst().map { $0 }
        XCTAssertEqual(representations.count, 3)
        XCTAssertTrue(representations[0].contains("initialization=\"http://127.0.0.1/relay/dash/video/720/init.mp4\""))
        XCTAssertTrue(representations[0].contains("media=\"http://127.0.0.1/relay/dash/video/720/$Number$.m4s\""))
        XCTAssertTrue(representations[1].contains("initialization=\"http://127.0.0.1/relay/dash/video/1080/init.mp4\""))
        XCTAssertTrue(representations[1].contains("media=\"http://127.0.0.1/relay/dash/video/1080/hd_$Number$.m4s\""))
        XCTAssertFalse(representations[1].contains("/dash/video/1080/$Number$.m4s"))
        // A Representation that indexes a single file must not gain the shared template.
        XCTAssertFalse(representations[2].contains("SegmentTemplate"))
    }

    func testCompanionPinnedSessionDelegateRejectsHttpRedirectsAndRequiresFull64HexPin() throws {
        let fullPin = "A1B2C3D4E5F60718293A4B5C6D7E8F90A1B2C3D4E5F60718293A4B5C6D7E8F90"
        let delegate = CompanionPinnedSessionDelegate(expectedFingerprintHex: fullPin)

        // Full 64-hex pin matches; truncated 32-char prefix fails closed.
        XCTAssertTrue(delegate.evaluateCertificateFingerprintDecision(observedSha256Hex: fullPin))
        XCTAssertFalse(CompanionPinnedSessionDelegate(expectedFingerprintHex: String(fullPin.prefix(32))).evaluateCertificateFingerprintDecision(observedSha256Hex: fullPin))

        // CompanionPinnedSessionDelegate must unconditionally reject HTTP 302 redirects (preventing pinning bypass).
        let sourceUrl = try XCTUnwrap(URL(string: "https://192.168.1.50:44789/api/dvr/recordings"))
        let redirectTarget = try XCTUnwrap(URL(string: "http://192.168.1.50:80/downgraded"))
        let response302 = try XCTUnwrap(
            HTTPURLResponse(url: sourceUrl, statusCode: 302, httpVersion: "HTTP/1.1", headerFields: ["Location": redirectTarget.absoluteString])
        )
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let dummyTask = session.dataTask(with: sourceUrl)
        defer { dummyTask.cancel() }

        let exp = expectation(description: "Companion delegate rejects 302 redirect")
        var redirectedRequest: URLRequest? = URLRequest(url: redirectTarget)
        delegate.urlSession(
            session,
            task: dummyTask,
            willPerformHTTPRedirection: response302,
            newRequest: URLRequest(url: redirectTarget)
        ) { req in
            redirectedRequest = req
            exp.fulfill()
        }
        wait(for: [exp], timeout: 2.0)
        XCTAssertNil(redirectedRequest)

        // OriginScopedRedirectDelegate blocks HTTPS->HTTP downgrade, strips X-Plex-Token cross-origin,
        // and blocks LAN -> public -> LAN zone re-entry.
        let httpsOriginUrl = try XCTUnwrap(URL(string: "https://plex.example/library/thumb"))
        let httpsOrigin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: httpsOriginUrl))
        let downgradeReq = URLRequest(url: try XCTUnwrap(URL(string: "http://plex.example/library/thumb")))
        XCTAssertNil(
            OriginScopedRedirectDelegate.evaluateRedirect(
                from: httpsOriginUrl,
                initialOrigin: httpsOrigin,
                initialTargetIsLan: false,
                stillSameOrigin: true,
                leftLanZone: false,
                newRequest: downgradeReq
            ).request
        )

        var crossOriginReq = URLRequest(url: try XCTUnwrap(URL(string: "https://cdn.example/image.jpg")))
        crossOriginReq.setValue("plex-secret-token", forHTTPHeaderField: "X-Plex-Token")
        crossOriginReq.setValue("Bearer tok-123", forHTTPHeaderField: "Authorization")
        let crossEval = OriginScopedRedirectDelegate.evaluateRedirect(
            from: httpsOriginUrl,
            initialOrigin: httpsOrigin,
            initialTargetIsLan: false,
            stillSameOrigin: true,
            leftLanZone: false,
            newRequest: crossOriginReq
        )
        XCTAssertNotNil(crossEval.request)
        XCTAssertNil(crossEval.request?.value(forHTTPHeaderField: "X-Plex-Token"))
        XCTAssertNil(crossEval.request?.value(forHTTPHeaderField: "Authorization"))
        XCTAssertFalse(crossEval.nextSameOrigin)

        // LAN -> public -> LAN re-entry must be blocked once leftLanZone == true.
        let lanInitialUrl = try XCTUnwrap(URL(string: "https://192.168.1.50/live/master.m3u8"))
        let lanOrigin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: lanInitialUrl))
        let lanReentryReq = URLRequest(url: try XCTUnwrap(URL(string: "https://192.168.1.50/internal")))
        XCTAssertNil(
            OriginScopedRedirectDelegate.evaluateRedirect(
                from: try XCTUnwrap(URL(string: "https://cdn.example/hop")),
                initialOrigin: lanOrigin,
                initialTargetIsLan: true,
                stillSameOrigin: false,
                leftLanZone: true,
                newRequest: lanReentryReq
            ).request
        )
    }

    func testLanDvrCompanionValidatedLanHostRejectsControlCharsDecimalIpv4MetadataAndPublicHosts() {
        // Control chars and URL injection delimiters rejected.
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("192.168.1.50\r\nX-Injected: 1"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("192.168.1.50\t"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("192.168.1.50\0"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("user@192.168.1.50"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("192.168.1.50/evil"))

        // Decimal / hex / octal IPv4 literals rejected.
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("2130706433"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("3232235826"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("0x7f000001"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("0xc0a80132"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("0177.0.0.1"))

        // Cloud metadata IPs (including IPv4-mapped IPv6) rejected.
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("169.254.169.254"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("169.254.170.2"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("100.100.100.200"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("::ffff:169.254.169.254"))

        // Public hostnames and public IPv4 rejected.
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("evil.example"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("api.example.com"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("8.8.8.8"))
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("192.0.2.10"))

        // Legitimate private LAN IPs, ULA IPv6, and local hostnames accepted.
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("192.168.1.50"), "192.168.1.50")
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("10.0.0.12"), "10.0.0.12")
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("fd12:3456:789a::1"), "[fd12:3456:789a::1]")
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("livingroom.local"), "livingroom.local")
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("dvr-server"), "dvr-server")
    }

    func testAllowedNetworkMediaURLRejectsFileAndDataSchemes() throws {
        XCTAssertTrue(AppleStreamSecurity.isAllowedNetworkMediaURLString("https://cdn.example/live/master.m3u8"))
        XCTAssertTrue(AppleStreamSecurity.isAllowedNetworkMediaURLString("http://192.168.1.50:9191/stream.ts"))
        XCTAssertTrue(AppleStreamSecurity.isAllowedNetworkMediaURL(try XCTUnwrap(URL(string: "https://cdn.example/sub.vtt"))))

        // file://, data:, javascript:, smb:// must be rejected by network media URL validators.
        XCTAssertFalse(AppleStreamSecurity.isAllowedNetworkMediaURLString("file:///etc/passwd"))
        XCTAssertFalse(AppleStreamSecurity.isAllowedNetworkMediaURLString("data:text/plain;base64,SGVsbG8="))
        XCTAssertFalse(AppleStreamSecurity.isAllowedNetworkMediaURLString("javascript:alert(1)"))
        XCTAssertFalse(AppleStreamSecurity.isAllowedNetworkMediaURLString("smb://192.168.1.50/share/video.mkv"))
        XCTAssertFalse(AppleStreamSecurity.isAllowedNetworkMediaURL(try XCTUnwrap(URL(string: "file:///var/mobile/secret.db"))))
        XCTAssertFalse(AppleStreamSecurity.isAllowedNetworkMediaURL(try XCTUnwrap(URL(string: "data:image/png;base64,AAAA"))))

        // Local media file URL check permits files strictly inside allowed container roots and rejects /etc/passwd.
        let allowedTempFile = FileManager.default.temporaryDirectory.appendingPathComponent("dialbird-test-clip.mp4")
        XCTAssertTrue(AppleStreamSecurity.isAllowedLocalMediaFileURL(allowedTempFile))
        XCTAssertFalse(AppleStreamSecurity.isAllowedLocalMediaFileURL(URL(fileURLWithPath: "/etc/passwd")))
    }

    func testPlaybackDohRoutesPublicMediaWithoutChangingLanOrTlsRules() throws {
        for raw in ["http://live.example.invalid/watch", "https://live.example.invalid/main.m3u8",
                    "http://203.0.113.9/channel.m3u8", "http://text.example.invalid/en.vtt"] {
            let url = try XCTUnwrap(URL(string: raw))
            XCTAssertFalse(AppleOriginBoundAuthProxy.shouldProxyForPlayback(
                url: url, headers: [:], allowPrivateLan: false, dohEnabled: false
            ))
            XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForPlayback(
                url: url, headers: [:], allowPrivateLan: false, dohEnabled: true
            ))
            XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
                url: url, headers: [:], allowPrivateLan: false, dohEnabled: true
            ))
            // H06: External http:// URLs also proxy for libmpv with DoH off so http -> https
            // redirects validate TLS and http -> LAN redirects remain zone-checked.
            XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
                url: url, headers: [:], allowPrivateLan: false, dohEnabled: false
            ))
            // An explicit split-DNS source can have a public-looking hostname.
            XCTAssertFalse(AppleOriginBoundAuthProxy.shouldProxyForPlayback(
                url: url, headers: [:], allowPrivateLan: true, dohEnabled: true
            ))
        }
        for raw in ["file:///tmp/movie.mp4", "http://tuner", "http://nas.local", "http://nas.ts.net",
                    "http://192-168-1-5.id.plex.direct", "http://10.0.0.4", "http://127.0.0.1"] {
            let url = try XCTUnwrap(URL(string: raw))
            XCTAssertFalse(AppleOriginBoundAuthProxy.shouldProxyForPlayback(
                url: url, headers: [:], allowPrivateLan: false, dohEnabled: true
            ), raw)
        }
        let lan = try XCTUnwrap(URL(string: "https://nas.local/video"))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForPlayback(
            url: lan, headers: ["Authorization": "fixture"], allowPrivateLan: true, dohEnabled: true
        ))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: lan, headers: [:], allowPrivateLan: true, dohEnabled: true
        ))
    }

    func testPlaybackDohPinsHlsChildrenAndKeepsSubtitleCredentialsOnOrigin() throws {
        let main = try XCTUnwrap(URL(string: "https://live.example.invalid/master.m3u8"))
        let cache = AppleDnsCache(observeNetworkPath: false)
        let playlist = """
        #EXTM3U
        #EXT-X-KEY:METHOD=AES-128,URI="https://key.example.invalid/1"
        #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",URI="https://text.example.invalid/sub.m3u8"
        #EXT-X-PART:DURATION=1,URI="part.m4s"
        https://cdn.example.invalid/segment.ts
        """
        var hosts: [String] = []
        let rewritten = AppleOriginBoundAuthProxy.rewriteHlsPlaylist(playlist, playlistUrl: main) { target in
            guard let host = target.host else { return nil }
            let result = AppleNetworkAddressPolicy.resolveUpstream(
                host: host, allowPrivateLan: false, dohProviderId: "quad9", cache: cache
            ) { host, provider in
                hosts.append(host)
                XCTAssertEqual(provider, "quad9")
                return ["203.0.113.7"]
            }
            guard case .approved(let ips) = result, ips == ["203.0.113.7"] else { return nil }
            return URL(string: "http://127.0.0.1:8080/fixture")
        }
        XCTAssertFalse(rewritten.contains("example.invalid"))
        XCTAssertEqual(hosts, ["key.example.invalid", "text.example.invalid", "live.example.invalid", "cdn.example.invalid"])
        let headers = ["X-Api-Key": "fixture", "Authorization": "fixture", "User-Agent": "player"]
        let remote = try XCTUnwrap(URL(string: "http://text.example.invalid/en.vtt"))
        let local = try XCTUnwrap(URL(string: "https://live.example.invalid/en.vtt"))
        XCTAssertEqual(AppleStreamSecurity.subtitleHeaders(headers, main: main, subtitle: remote), ["User-Agent": "player"])
        XCTAssertEqual(AppleStreamSecurity.subtitleHeaders(headers, main: main, subtitle: local), headers)
    }

    func testPlaybackDohIsolatesProvidersAndFailsClosed() {
        let cache = AppleDnsCache(observeNetworkPath: false)
        let host = "live.example.invalid"
        cache.set(host: host, allowPrivateLan: false, ips: ["203.0.113.1"], expectedGeneration: cache.currentGeneration())
        var calls = 0
        func resolve(_ provider: String, _ answers: [String]) -> AppleNetworkAddressPolicy.UpstreamResolution {
            AppleNetworkAddressPolicy.resolveUpstream(
                host: host, allowPrivateLan: false, dohProviderId: provider, cache: cache
            ) { _, actual in
                calls += 1
                XCTAssertEqual(actual, provider)
                return answers
            }
        }
        let unsafe = ["10.0.0.1", "169.254.169.254", "::1", "::ffff:127.0.0.1", "fe80::1", "another.example.invalid"]
        guard case .dnsFailure = resolve("google", []) else { return XCTFail("System DNS fallback") }
        guard case .blocked = resolve("google", unsafe) else { return XCTFail("Untrusted DoH answer") }
        guard case .approved(let ips) = resolve("google", unsafe + ["203.0.113.2", "203.0.113.2", "2001:db8::2"]) else {
            return XCTFail("Public addresses rejected")
        }
        XCTAssertEqual(ips, ["203.0.113.2", "2001:db8::2"])
        guard case .approved(let cached) = resolve("google", []) else { return XCTFail("Expected cache hit") }
        XCTAssertEqual(cached, ips)
        XCTAssertEqual(calls, 3)
        guard case .dnsFailure = resolve("quad9", []) else { return XCTFail("Provider cache leaked") }
        XCTAssertEqual(cache.get(host: host, allowPrivateLan: false), ["203.0.113.1"])
        let stale = AppleNetworkAddressPolicy.resolveUpstream(
            host: host, allowPrivateLan: false, dohProviderId: "quad9", cache: cache
        ) { _, _ in
            cache.invalidateAll()
            return ["203.0.113.4"]
        }
        guard case .dnsFailure = stale else { return XCTFail("Used a result from a previous network") }
        XCTAssertEqual(cache.count, 0)
    }

    func testPlaybackDohBypassesLanAndResolverBootstrap() {
        let cache = AppleDnsCache(observeNetworkPath: false)
        for (host, allowLan) in [("nas.local", true), ("split.example.invalid", true), ("dns.google", false)] {
            cache.set(host: host, allowPrivateLan: allowLan, ips: ["203.0.113.1"], expectedGeneration: cache.currentGeneration())
            let result = AppleNetworkAddressPolicy.resolveUpstream(
                host: host, allowPrivateLan: allowLan, dohProviderId: "google", cache: cache
            ) { _, _ in
                XCTFail("Queried public DNS for a local or bootstrap name")
                return []
            }
            guard case .approved(let ips) = result else { return XCTFail("Expected system DNS") }
            XCTAssertEqual(ips, ["203.0.113.1"])
        }
    }

    func testDnsCacheTtlLruAndGenerationInvalidation() {
        var now: TimeInterval = 100.0
        let cache = AppleDnsCache(
            ttlSeconds: 240.0,
            maxEntries: 2,
            now: { now },
            observeNetworkPath: false
        )
        let gen0 = cache.currentGeneration()
        cache.set(host: "a.example.invalid", allowPrivateLan: false, ips: ["192.0.2.1"], expectedGeneration: gen0)
        cache.set(host: "b.example.invalid", allowPrivateLan: false, ips: ["192.0.2.2"], expectedGeneration: gen0)

        // Private LAN flag isolates cache entries.
        XCTAssertEqual(cache.get(host: "a.example.invalid", allowPrivateLan: false), ["192.0.2.1"])
        XCTAssertNil(cache.get(host: "a.example.invalid", allowPrivateLan: true))

        // Touching a.example.invalid keeps it ahead of b.example.invalid when evicting LRU.
        cache.set(host: "c.example.invalid", allowPrivateLan: false, ips: ["192.0.2.3"], expectedGeneration: gen0)
        XCTAssertEqual(cache.count, 2)
        XCTAssertEqual(cache.get(host: "a.example.invalid", allowPrivateLan: false), ["192.0.2.1"])
        XCTAssertNil(cache.get(host: "b.example.invalid", allowPrivateLan: false))

        // Entry expires cleanly at TTL boundary.
        now += 240.0
        XCTAssertNil(cache.get(host: "a.example.invalid", allowPrivateLan: false))

        // Stale in-flight lookups with an older generation must not repopulate after invalidation.
        cache.set(host: "d.example.invalid", allowPrivateLan: false, ips: ["192.0.2.4"], expectedGeneration: gen0)
        cache.invalidateAll()
        XCTAssertEqual(cache.count, 0)
        cache.set(host: "stale.example.invalid", allowPrivateLan: false, ips: ["192.0.2.5"], expectedGeneration: gen0)
        XCTAssertNil(cache.get(host: "stale.example.invalid", allowPrivateLan: false))
    }

    func testPinnedRoutePoolReusesMatchingOriginAndRespectsLruAndInvalidation() throws {
        var now: TimeInterval = 50.0
        let pool = ApplePinnedHttpProvider(
            maxPooledRoutes: 2,
            idleTtlSeconds: 60.0,
            maxConcurrentLeasesPerRoute: 4,
            now: { now },
            observeNetworkPath: false
        )
        defer { pool.invalidateAll() }

        let r1 = try XCTUnwrap(pool.createRoute(
            host: "one.example.invalid",
            port: 443,
            approvedAddressLiterals: ["192.0.2.10", "192.0.2.11"]
        ))
        let r1Reordered = try XCTUnwrap(pool.createRoute(
            host: "ONE.EXAMPLE.INVALID",
            port: 443,
            approvedAddressLiterals: ["192.0.2.11", "192.0.2.10"]
        ))
        XCTAssertEqual(pool.pooledRouteCount, 1)
        r1.close()
        r1Reordered.close()
        XCTAssertEqual(pool.pooledRouteCount, 1)

        let r2 = try XCTUnwrap(pool.createRoute(host: "two.example.invalid", port: 443, approvedAddressLiterals: ["192.0.2.20"]))
        r2.close()
        let r3 = try XCTUnwrap(pool.createRoute(host: "three.example.invalid", port: 443, approvedAddressLiterals: ["192.0.2.30"]))
        XCTAssertEqual(pool.pooledRouteCount, 2)
        XCTAssertEqual(pool.pooledHosts, Set(["two.example.invalid", "three.example.invalid"]))
        r3.close()

        now += 61.0
        let r4 = try XCTUnwrap(pool.createRoute(host: "four.example.invalid", port: 443, approvedAddressLiterals: ["192.0.2.40"]))
        XCTAssertEqual(pool.pooledHosts, Set(["four.example.invalid"]))
        r4.close()
        pool.invalidateAll()
        XCTAssertEqual(pool.pooledRouteCount, 0)
    }

    func testM004ArtworkAndTrickplayValidateResolvedInitialUpstreamIPs() async throws {
        // Direct upstream IP validation blocks loopback/metadata always and private LAN unless allowed.
        func approvedIps(_ host: String, allowPrivateLan: Bool) -> [String]? {
            guard case .approved(let ips) = AppleNetworkAddressPolicy.resolveUpstream(
                host: host, allowPrivateLan: allowPrivateLan
            ) else { return nil }
            return ips
        }
        XCTAssertNil(approvedIps("192.168.1.50", allowPrivateLan: false))
        XCTAssertEqual(approvedIps("192.168.1.50", allowPrivateLan: true), ["192.168.1.50"])
        XCTAssertNil(approvedIps("127.0.0.1", allowPrivateLan: true))
        XCTAssertNil(approvedIps("169.254.169.254", allowPrivateLan: true))

        func fetchArtwork(_ url: URL, auth: Bool, _ resolver: UpstreamResolverSpy) async -> Data? {
            await ApplePlexArtworkAuthStore.fetchArtworkData(
                for: URLRequest(url: url),
                attachMediaServerAuth: auth,
                maxBytes: 1024,
                resolveUpstream: { host, allowLan in resolver.resolve(host, allowLan) }
            )
        }
        func fetchSheet(_ url: URL, allowPrivateLan: Bool, _ resolver: UpstreamResolverSpy) async -> Data? {
            await TrickplaySpriteCache.fetchSheetData(
                for: URLRequest(url: url),
                allowPrivateLan: allowPrivateLan,
                resolveUpstream: { host, allowLan in resolver.resolve(host, allowLan) }
            )
        }

        // Public DNS names resolving to private/loopback/metadata IPs must be rejected before URLSession runs.
        let publicArtworkUrl = try XCTUnwrap(URL(string: "https://evil-rebind.example.invalid/poster.jpg"))
        for answer in ["192.168.1.50", "127.0.0.1", "169.254.169.254"] {
            for auth in [false, true] {
                let resolver = UpstreamResolverSpy(.approved([answer]))
                let data = await fetchArtwork(publicArtworkUrl, auth: auth, resolver)
                XCTAssertNil(data, answer)
                XCTAssertEqual(resolver.calls, ["evil-rebind.example.invalid lan=false"])
            }
        }

        // Active Plex server origin permits private LAN when configured, while still blocking loopback/metadata.
        ApplePlexArtworkAuthStore.shared.update(baseUrl: "http://192.168.1.50:32400", token: "plex-fixture")
        defer { ApplePlexArtworkAuthStore.shared.clearAndPurgeCache() }
        let lanPlexThumb = try XCTUnwrap(URL(string: "http://192.168.1.50:32400/library/metadata/1/thumb"))
        let lanResolver = UpstreamResolverSpy(.blocked)
        let lanData = await fetchArtwork(lanPlexThumb, auth: true, lanResolver)
        XCTAssertNil(lanData)
        XCTAssertEqual(lanResolver.calls, ["192.168.1.50 lan=true"])

        let unconfiguredLanThumb = try XCTUnwrap(URL(string: "http://192.168.1.99:8096/Items/1/Images/Primary"))
        let unconfiguredResolver = UpstreamResolverSpy(.approved(["192.168.1.99"]))
        let unconfiguredData = await fetchArtwork(unconfiguredLanThumb, auth: true, unconfiguredResolver)
        XCTAssertNil(unconfiguredData)
        XCTAssertEqual(unconfiguredResolver.calls, [])

        // Trickplay initial requests enforce resolved-IP validation with allowPrivateLan == false for public hosts.
        let trickplayPublicUrl = try XCTUnwrap(URL(string: "https://trickplay.example.invalid/tiles/0.jpg"))
        let trickplayResolver = UpstreamResolverSpy(.approved(["192.168.1.50"]))
        let trickplayData = await fetchSheet(trickplayPublicUrl, allowPrivateLan: false, trickplayResolver)
        XCTAssertNil(trickplayData)
        XCTAssertEqual(trickplayResolver.calls, ["trickplay.example.invalid lan=false"])

        // Metadata hosts and URLs with embedded credentials never reach the resolver.
        let trickplayMetaUrl = try XCTUnwrap(URL(string: "http://169.254.169.254/latest/meta-data"))
        let trickplayCredUrl = try XCTUnwrap(URL(string: "https://user:pass@trickplay.example.invalid/tiles/0.jpg"))
        for (url, allowLan) in [(trickplayMetaUrl, true), (trickplayCredUrl, false)] {
            let resolver = UpstreamResolverSpy(.approved(["203.0.113.20"]))
            let data = await fetchSheet(url, allowPrivateLan: allowLan, resolver)
            XCTAssertNil(data)
            XCTAssertEqual(resolver.calls, [])
        }
    }

    func testH06MpvProxyCoversExternalHttpWithoutBreakingFileOrLanRoutes() throws {
        // External http:// and https:// URLs both route through the proxy even when allowPrivateLan == true
        // (e.g. a public stream inside a LAN M3U playlist) or dohEnabled == false.
        let extHttp = try XCTUnwrap(URL(string: "http://stream.example.invalid/live.ts"))
        let extHttps = try XCTUnwrap(URL(string: "https://stream.example.invalid/live.ts"))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: extHttp, headers: [:], allowPrivateLan: false, dohEnabled: false
        ))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: extHttp, headers: [:], allowPrivateLan: true, dohEnabled: false
        ))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: extHttps, headers: [:], allowPrivateLan: false, dohEnabled: false
        ))

        // Local file:// URLs and authorized LAN plain http:// streams stay unproxied.
        let fileUrl = try XCTUnwrap(URL(string: "file:///tmp/movie.mp4"))
        let lanHttp = try XCTUnwrap(URL(string: "http://192.168.1.50:5004/auto/v2.1"))
        let lanHttps = try XCTUnwrap(URL(string: "https://192.168.1.50:32400/video.mkv"))
        XCTAssertFalse(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: fileUrl, headers: [:], allowPrivateLan: false, dohEnabled: false
        ))
        XCTAssertFalse(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: lanHttp, headers: [:], allowPrivateLan: true, dohEnabled: false
        ))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: lanHttps, headers: [:], allowPrivateLan: true, dohEnabled: false
        ))

        // Non-app-owned loopback and cloud metadata HTTP targets are forced into the proxy so they fail closed.
        let rogueLoopback = try XCTUnwrap(URL(string: "http://127.0.0.1:9999/internal"))
        let metadataUrl = try XCTUnwrap(URL(string: "http://169.254.169.254/latest/meta-data"))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: rogueLoopback, headers: [:], allowPrivateLan: true, dohEnabled: false
        ))
        XCTAssertTrue(AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: metadataUrl, headers: [:], allowPrivateLan: true, dohEnabled: false
        ))

        // Private LAN URL literals registered with allowPrivateLan == false remain non-LAN-authorized,
        // and public URLs registered with allowPrivateLan == true also remain non-LAN-authorized.
        let proxy = AppleOriginBoundAuthProxy(configuration: .ephemeral)
        let route = try XCTUnwrap(proxy.registerRoute(targetUrl: lanHttp, headers: [:], allowPrivateLan: false))
        XCTAssertEqual(proxy.initialTargetIsLan(routeId: route.routeId), false)
        proxy.revokeRoute(route.routeId)
        let publicOnLanSourceRoute = try XCTUnwrap(proxy.registerRoute(targetUrl: extHttp, headers: [:], allowPrivateLan: true))
        XCTAssertEqual(proxy.initialTargetIsLan(routeId: publicOnLanSourceRoute.routeId), false)
        proxy.revokeRoute(publicOnLanSourceRoute.routeId)

        // External http:// subtitles also route through the proxy when allowPrivateLan == false, dohEnabled == false.
        var proxiedSubUrl: URL?
        let extSub = ExternalSubtitleConfig(
            url: "http://subs.example.invalid/en.vtt",
            mimeType: "text/vtt",
            language: "eng",
            label: "English",
            isDefault: false,
            isForced: false,
            isHearingImpaired: false,
            streamId: KotlinLong(value: 7)
        )
        let resolved = ApplePlayerSlotHandle.resolveSidecarSubtitle(
            sub: extSub,
            mainUrl: extHttp,
            headers: ["Authorization": "Bearer secret", "User-Agent": "Dialbird"],
            allowPrivateLan: false,
            dohEnabled: false
        ) { targetUrl, hdrs, allowLan in
            proxiedSubUrl = targetUrl
            XCTAssertFalse(allowLan)
            XCTAssertNil(hdrs["Authorization"])
            XCTAssertEqual(hdrs["User-Agent"], "Dialbird")
            return AppleOriginBoundAuthProxy.RegisteredRoute(
                routeId: "sub-route-1",
                proxyUrl: URL(string: "http://127.0.0.1:50001/sec/sub-route-1/u/x/en.vtt")!
            )
        }
        XCTAssertEqual(proxiedSubUrl?.absoluteString, "http://subs.example.invalid/en.vtt")
        XCTAssertEqual(resolved?.routeId, "sub-route-1")
    }

    func testLanSourceAcceptsSplitDnsHostOnlyWhenEveryAnswerIsPrivate() throws {
        let url = try XCTUnwrap(URL(string: "https://iptv.split.example.invalid/live.ts"))
        func resolvedZone(_ answers: [String]?, allowPrivateLan: Bool) throws -> Bool? {
            let proxy = AppleOriginBoundAuthProxy(configuration: .ephemeral, systemLookup: { host in
                XCTAssertTrue(allowPrivateLan, "A public source must not consult split DNS")
                XCTAssertEqual(host, "iptv.split.example.invalid")
                return answers
            })
            let route = try XCTUnwrap(proxy.registerRoute(targetUrl: url, headers: [:], allowPrivateLan: allowPrivateLan))
            defer { proxy.revokeRoute(route.routeId) }
            XCTAssertEqual(proxy.initialTargetIsLan(routeId: route.routeId), false)
            proxy.resolveOriginZoneIfPending(routeId: route.routeId)
            return proxy.initialTargetIsLan(routeId: route.routeId)
        }

        XCTAssertEqual(try resolvedZone(["192.168.1.10"], allowPrivateLan: true), true)
        XCTAssertEqual(try resolvedZone(["192.168.1.10", "fd00::10"], allowPrivateLan: true), true)
        XCTAssertEqual(try resolvedZone(["192.168.1.10"], allowPrivateLan: false), false)
        for rejected in [["203.0.113.7"], ["192.168.1.10", "203.0.113.7"], ["192.168.1.10", "127.0.0.1"],
                         ["169.254.169.254"], []] {
            XCTAssertEqual(try resolvedZone(rejected, allowPrivateLan: true), false, "\(rejected)")
        }
        XCTAssertEqual(try resolvedZone(nil, allowPrivateLan: true), false)
    }

    func testSplitDnsZoneIsFinalOnceAnsweredAndRetriedAfterALookupFailure() throws {
        let url = try XCTUnwrap(URL(string: "https://rebind.split.example.invalid/live.ts"))
        var answers: [[String]?] = [nil, ["203.0.113.7"], ["192.168.1.10"]]
        let proxy = AppleOriginBoundAuthProxy(configuration: .ephemeral, systemLookup: { _ in answers.removeFirst() })
        let route = try XCTUnwrap(proxy.registerRoute(targetUrl: url, headers: [:], allowPrivateLan: true))
        defer { proxy.revokeRoute(route.routeId) }
        for _ in 0..<3 {
            proxy.resolveOriginZoneIfPending(routeId: route.routeId)
            XCTAssertEqual(proxy.initialTargetIsLan(routeId: route.routeId), false)
        }
        // The failed lookup was retried; the public answer then settled the route.
        XCTAssertEqual(answers.count, 1)
    }

    func testFirstRequestResolvesTheSplitDnsZoneOfALanSource() async throws {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.protocolClasses = [AppleRangeOriginFixture.self]
        let proxy = AppleOriginBoundAuthProxy(configuration: configuration, systemLookup: { _ in ["192.168.1.10"] })
        let target = try XCTUnwrap(URL(string: "https://d47-origin.invalid/protected/media?clip=fixture"))
        let registration = await proxy.registerRouteAsync(
            targetUrl: target,
            headers: ["Authorization": AppleRangeOriginFixture.authorization],
            allowPrivateLan: true
        )
        let route = try XCTUnwrap(registration)
        defer { proxy.revokeRoute(route.routeId) }

        let player = URLSession(configuration: .ephemeral)
        defer { player.invalidateAndCancel() }
        let (body, response) = try await player.data(for: URLRequest(url: route.proxyUrl, timeoutInterval: 8))
        XCTAssertEqual((response as? HTTPURLResponse)?.statusCode, 200)
        XCTAssertEqual(body, AppleRangeOriginFixture.media)
        XCTAssertEqual(proxy.initialTargetIsLan(routeId: route.routeId), true)
    }

    func testSplitDnsPinRejectsOtherLanAddressesAndKeepsSameHostRedirectsOnTheLan() throws {
        func approved(_ ips: [String], pinned: Set<String>) -> Bool {
            if case .approved = AppleNetworkAddressPolicy.enforcingPinnedLanAddresses(.approved(ips), pinnedIps: pinned) {
                return true
            }
            return false
        }
        XCTAssertTrue(approved(["192.168.1.10"], pinned: ["192.168.1.10"]))
        XCTAssertTrue(approved(["203.0.113.7"], pinned: ["192.168.1.10"]))
        XCTAssertFalse(approved(["192.168.1.1"], pinned: ["192.168.1.10"]))
        XCTAssertFalse(approved(["192.168.1.10", "192.168.1.1"], pinned: ["192.168.1.10"]))
        XCTAssertTrue(approved(["192.168.1.1"], pinned: []))

        let start = try XCTUnwrap(URL(string: "https://iptv.split.example.invalid/live"))
        let origin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: start))
        func redirect(to target: String, leftLanZone: Bool = false) throws -> OriginScopedRedirectDelegate.RedirectEvaluation {
            OriginScopedRedirectDelegate.evaluateRedirect(
                from: start,
                initialOrigin: origin,
                initialTargetIsLan: true,
                initialHostIsSplitDnsLan: true,
                stillSameOrigin: !leftLanZone,
                leftLanZone: leftLanZone,
                newRequest: URLRequest(url: try XCTUnwrap(URL(string: target)))
            )
        }
        let sameHost = try redirect(to: "https://iptv.split.example.invalid/live/token")
        XCTAssertNotNil(sameHost.request)
        XCTAssertFalse(sameHost.nextLeftLanZone)
        let publicHost = try redirect(to: "https://cdn.example.invalid/live")
        XCTAssertNotNil(publicHost.request)
        XCTAssertTrue(publicHost.nextLeftLanZone)
        XCTAssertNil(try redirect(to: "https://iptv.split.example.invalid/live", leftLanZone: true).request)
        XCTAssertNil(try redirect(to: "https://192.168.1.1/admin").request)
    }

    func testM046ResolvePlaybackDohBypassAndProviderMismatch() throws {
        let wasEnabled = IptvHttpClient.Companion.shared.isDohEnabled()
        let prevProvider = IptvHttpClient.Companion.shared.currentDohProvider().id
        defer {
            IptvHttpClient.Companion.shared.configureDoh(enabled: wasEnabled, providerId: prevProvider)
        }

        IptvHttpClient.Companion.shared.configureDoh(enabled: false, providerId: "quad9")
        XCTAssertTrue(try IptvHttpClient.Companion.shared.resolvePlaybackDoh(
            host: "cdn.example.invalid", providerId: "quad9"
        ).isEmpty)

        IptvHttpClient.Companion.shared.configureDoh(enabled: true, providerId: "cloudflare")
        XCTAssertTrue(try IptvHttpClient.Companion.shared.resolvePlaybackDoh(
            host: "cdn.example.invalid", providerId: "quad9"
        ).isEmpty)
        for bypassed in ["192.168.1.10", "127.0.0.1", "nas.local", "dns.google", "cloudflare-dns.com"] {
            XCTAssertTrue(try IptvHttpClient.Companion.shared.resolvePlaybackDoh(
                host: bypassed, providerId: "cloudflare"
            ).isEmpty, bypassed)
        }
        XCTAssertTrue(PublicDohPolicy.shared.shouldBypassDoh(rawHost: "localhost"))
        XCTAssertTrue(PublicDohPolicy.shared.shouldBypassDoh(rawHost: "127.0.0.1"))
        XCTAssertTrue(PublicDohPolicy.shared.shouldBypassDoh(rawHost: "nas.local"))
        XCTAssertTrue(PublicDohPolicy.shared.shouldBypassDoh(rawHost: "dns.quad9.net"))
        XCTAssertFalse(PublicDohPolicy.shared.shouldBypassDoh(rawHost: "cdn.example.invalid"))
    }

    func testM004PinnedFetcherBlocksDnsRebindingToctouAndCrossLanRedirects() async throws {
        // 1. ApplePinnedHttpFetcher rejects public hosts resolving to private/loopback/metadata IPs
        // in a single pinned resolution step without issuing any unpinned URLSession lookup.
        let provider = ApplePinnedHttpProvider(maxPooledRoutes: 1, idleTtlSeconds: 0, observeNetworkPath: false)
        let resolveLock = NSLock()
        var resolveCount = 0
        let publicReq = URLRequest(url: try XCTUnwrap(URL(string: "https://rebind.example.invalid/poster.jpg")))
        let blockedPrivate = await ApplePinnedHttpFetcher.fetch(
            request: publicReq,
            allowPrivateLan: false,
            maxBytes: 1024 * 1024,
            provider: provider
        ) { _, _ in
            resolveLock.lock()
            resolveCount += 1
            resolveLock.unlock()
            return .approved(["192.168.1.50"])
        }
        XCTAssertNil(blockedPrivate)
        XCTAssertEqual(resolveCount, 1)
        XCTAssertEqual(provider.pooledRouteCount, 0)

        let blockedLoopbackEvenWhenLanAllowed = await ApplePinnedHttpFetcher.fetch(
            request: publicReq,
            allowPrivateLan: true,
            maxBytes: 1024 * 1024,
            provider: provider
        ) { _, _ in .approved(["127.0.0.1"]) }
        XCTAssertNil(blockedLoopbackEvenWhenLanAllowed)
        XCTAssertEqual(provider.pooledRouteCount, 0)

        let blockedMetadata = await ApplePinnedHttpFetcher.fetch(
            request: publicReq,
            allowPrivateLan: true,
            maxBytes: 1024 * 1024,
            provider: provider
        ) { _, _ in .approved(["169.254.169.254"]) }
        XCTAssertNil(blockedMetadata)

        // 2. OriginScopedRedirectDelegate pins LAN redirects to the initial LAN host+portKey
        // and classifies .ts.net / .plex.direct as private-LAN targets.
        let lanInitialUrl = try XCTUnwrap(URL(string: "http://192.168.1.50:8096/Items/1/Images/Primary"))
        let lanInitialOrigin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: lanInitialUrl))
        let otherLanHostReq = URLRequest(url: try XCTUnwrap(URL(string: "http://192.168.1.1/admin")))
        XCTAssertNil(OriginScopedRedirectDelegate.evaluateRedirect(
            from: lanInitialUrl,
            initialOrigin: lanInitialOrigin,
            initialTargetIsLan: true,
            stillSameOrigin: true,
            leftLanZone: false,
            newRequest: otherLanHostReq
        ).request)

        let otherLanPortReq = URLRequest(url: try XCTUnwrap(URL(string: "http://192.168.1.50:32400/identity")))
        XCTAssertNil(OriginScopedRedirectDelegate.evaluateRedirect(
            from: lanInitialUrl,
            initialOrigin: lanInitialOrigin,
            initialTargetIsLan: true,
            stillSameOrigin: true,
            leftLanZone: false,
            newRequest: otherLanPortReq
        ).request)

        let lanWebUrl = try XCTUnwrap(URL(string: "http://192.168.1.50/logo.png"))
        let lanWebOrigin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: lanWebUrl))
        let lanHttpsUpgrade = URLRequest(url: try XCTUnwrap(URL(string: "https://192.168.1.50/logo.png")))
        XCTAssertNotNil(OriginScopedRedirectDelegate.evaluateRedirect(
            from: lanWebUrl,
            initialOrigin: lanWebOrigin,
            initialTargetIsLan: true,
            stillSameOrigin: true,
            leftLanZone: false,
            newRequest: lanHttpsUpgrade
        ).request)

        let publicOriginUrl = try XCTUnwrap(URL(string: "https://cdn.example/poster.jpg"))
        let publicOrigin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: publicOriginUrl))
        for tunnelHost in ["https://nas.tail1234.ts.net/secret", "https://192-168-1-50.abc123.plex.direct:32400/thumb"] {
            let tunnelReq = URLRequest(url: try XCTUnwrap(URL(string: tunnelHost)))
            XCTAssertNil(OriginScopedRedirectDelegate.evaluateRedirect(
                from: publicOriginUrl,
                initialOrigin: publicOrigin,
                initialTargetIsLan: false,
                stillSameOrigin: true,
                leftLanZone: false,
                newRequest: tunnelReq
            ).request, tunnelHost)
        }
    }

}

private final class UpstreamResolverSpy: @unchecked Sendable {
    private let lock = NSLock()
    private let answer: AppleNetworkAddressPolicy.UpstreamResolution
    private var recorded: [String] = []

    init(_ answer: AppleNetworkAddressPolicy.UpstreamResolution) {
        self.answer = answer
    }

    var calls: [String] {
        lock.lock()
        defer { lock.unlock() }
        return recorded
    }

    func resolve(_ host: String, _ allowPrivateLan: Bool) -> AppleNetworkAddressPolicy.UpstreamResolution {
        lock.lock()
        defer { lock.unlock() }
        recorded.append("\(host) lan=\(allowPrivateLan)")
        return answer
    }
}

private final class AppleRangeOriginFixture: URLProtocol, @unchecked Sendable {
    static let authorization = "Bearer fixture"
    static let seek = 12..<28
    static let seekHeader = "bytes=\(seek.lowerBound)-\(seek.upperBound - 1)"
    static let media: Data = {
        var bytes = Data(repeating: 0x47, count: 2048)
        let marker = Data("#EXTM3U".utf8)
        bytes.replaceSubrange(seek.lowerBound..<(seek.lowerBound + marker.count), with: marker)
        return bytes
    }()
    private static let playlist = Data((
        "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n"
        + String(repeating: "# playlist padding\n", count: 40)
        + "#EXT-X-KEY:METHOD=AES-128,URI=\"keys/key\"\n#EXTINF:10,\nsegments/first\n#EXT-X-ENDLIST\n"
    ).utf8)
    private static let whitespacePaddedPlaylist = Data((
        String(repeating: " ", count: 62) + "#EXTM3U\n#EXTINF:10,\nsegments/first\n#EXT-X-ENDLIST\n"
    ).utf8)

    override class func canInit(with request: URLRequest) -> Bool {
        request.url?.host == "d47-origin.invalid"
    }

    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        guard let url = request.url, url.query == "clip=fixture",
              request.value(forHTTPHeaderField: "Authorization") == Self.authorization,
              request.value(forHTTPHeaderField: "Accept-Encoding") == "identity" else {
            failRequest()
            return
        }
        let resource: Data
        switch url.path {
        case "/protected/master", "/protected/static.m3u8", "/protected/probe-error",
             "/protected/changed-validator", "/protected/probe-at-nonzero-offset", "/protected/partial-reload":
            resource = Self.playlist
        case "/protected/whitespace-padded":
            resource = Self.whitespacePaddedPlaylist
        case "/protected/media", "/protected/media-no-validator", "/protected/mislabelled-probe",
             "/protected/compressed-media":
            resource = Self.media
        default:
            failRequest()
            return
        }

        let rangeHeader = request.value(forHTTPHeaderField: "Range")
        let isProbe = rangeHeader == "bytes=0-\(AppleHlsPrefix.maximumPrefixBytes - 1)"
        let range: Range<Int>
        if rangeHeader == Self.seekHeader {
            range = Self.seek
        } else if let header = rangeHeader {
            guard url.path != "/protected/probe-error",
                  header.hasPrefix("bytes=0-"),
                  let last = Int(header.dropFirst("bytes=0-".count)),
                  last >= 0, last < AppleHlsPrefix.maximumPrefixBytes else {
                failRequest()
                return
            }
            let start = url.path == "/protected/probe-at-nonzero-offset" ? 1 : 0
            range = start..<min(start + last + 1, resource.count)
        } else {
            range = 0..<resource.count
        }
        let isPartial = rangeHeader != nil
        let bytes = resource.subdata(in: range)
        var headers = [
            "Accept-Ranges": "bytes",
            "Content-Type": url.path == "/protected/static.m3u8"
                ? "application/vnd.apple.mpegurl"
                : "application/octet-stream",
            "Content-Length": url.path == "/protected/compressed-media" ? "16" : String(bytes.count),
        ]
        if url.path == "/protected/compressed-media" {
            headers["Content-Encoding"] = "x-compressed"
        }
        if url.path == "/protected/changed-validator", rangeHeader != Self.seekHeader {
            headers["ETag"] = "\"d47-changed-fixture\""
        } else if url.path != "/protected/media-no-validator" {
            headers["ETag"] = "\"d47-stable-fixture\""
        }
        if isPartial {
            headers["Content-Range"] = "bytes \(range.lowerBound)-\(range.upperBound - 1)/\(resource.count)"
        }
        if isProbe && url.path == "/protected/mislabelled-probe" {
            headers["Content-Type"] = "application/vnd.apple.mpegurl"
        }
        if !isPartial && url.path == "/protected/partial-reload" {
            headers["Content-Range"] = "bytes 0-\(resource.count - 2)/\(resource.count)"
        }
        guard let response = HTTPURLResponse(
            url: url, statusCode: isPartial ? 206 : 200, httpVersion: "HTTP/1.1", headerFields: headers
        ) else {
            failRequest()
            return
        }
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: bytes)
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}

    private func failRequest() {
        client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
    }
}
