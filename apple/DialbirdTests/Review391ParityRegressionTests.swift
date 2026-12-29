import AVFoundation
import CoreMedia
import DialbirdCore
import Foundation
import Network
import XCTest
@testable import Dialbird

final class Review391ParityRegressionTests: XCTestCase {

    // MARK: - APL-H-1: Split-DNS LAN redirect preservation & pinned LAN IP enforcement

    func testOriginScopedRedirectDelegatePreservesSplitDnsLanHostOnSameHostRedirect() throws {
        let initialUrl = try XCTUnwrap(URL(string: "https://media.example.org/watch/1"))
        let initialOrigin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: initialUrl))

        let sameHostUrl = try XCTUnwrap(URL(string: "https://media.example.org/watch/2"))
        var sameHostReq = URLRequest(url: sameHostUrl)
        sameHostReq.setValue("Bearer split-dns-token", forHTTPHeaderField: "Authorization")

        // When initialHostIsSplitDnsLan == true, same-host redirects keep LAN zone and origin headers.
        let allowed = OriginScopedRedirectDelegate.evaluateRedirect(
            from: initialUrl,
            initialOrigin: initialOrigin,
            initialTargetIsLan: true,
            initialHostIsSplitDnsLan: true,
            stillSameOrigin: true,
            leftLanZone: false,
            newRequest: sameHostReq
        )
        XCTAssertNotNil(allowed.request)
        XCTAssertTrue(allowed.nextSameOrigin)
        XCTAssertFalse(allowed.nextLeftLanZone)
        XCTAssertEqual(allowed.request?.value(forHTTPHeaderField: "Authorization"), "Bearer split-dns-token")

        // Omitting initialHostIsSplitDnsLan treats the public-looking host as leaving the LAN zone.
        let withoutSplitFlag = OriginScopedRedirectDelegate.evaluateRedirect(
            from: initialUrl,
            initialOrigin: initialOrigin,
            initialTargetIsLan: true,
            initialHostIsSplitDnsLan: false,
            stillSameOrigin: true,
            leftLanZone: false,
            newRequest: sameHostReq
        )
        XCTAssertTrue(withoutSplitFlag.nextLeftLanZone)

        // Split-DNS LAN origin must still block pivoting to a different RFC1918 LAN host.
        let pivotReq = URLRequest(url: try XCTUnwrap(URL(string: "https://192.168.1.99/admin")))
        let pivotEval = OriginScopedRedirectDelegate.evaluateRedirect(
            from: initialUrl,
            initialOrigin: initialOrigin,
            initialTargetIsLan: true,
            initialHostIsSplitDnsLan: true,
            stillSameOrigin: true,
            leftLanZone: false,
            newRequest: pivotReq
        )
        XCTAssertNil(pivotEval.request)

        // Redirecting from split-DNS LAN to a public CDN strips auth headers and marks leftLanZone = true.
        var publicReq = URLRequest(url: try XCTUnwrap(URL(string: "https://cdn.example.net/segment.ts")))
        publicReq.setValue("Bearer split-dns-token", forHTTPHeaderField: "Authorization")
        let publicEval = OriginScopedRedirectDelegate.evaluateRedirect(
            from: initialUrl,
            initialOrigin: initialOrigin,
            initialTargetIsLan: true,
            initialHostIsSplitDnsLan: true,
            stillSameOrigin: true,
            leftLanZone: false,
            newRequest: publicReq
        )
        XCTAssertNotNil(publicEval.request)
        XCTAssertFalse(publicEval.nextSameOrigin)
        XCTAssertTrue(publicEval.nextLeftLanZone)
        XCTAssertNil(publicEval.request?.value(forHTTPHeaderField: "Authorization"))

        // Re-entering the split-DNS LAN host after leaving to public is blocked (LAN -> public -> LAN).
        let reentryEval = OriginScopedRedirectDelegate.evaluateRedirect(
            from: publicReq.url,
            initialOrigin: initialOrigin,
            initialTargetIsLan: true,
            initialHostIsSplitDnsLan: true,
            stillSameOrigin: publicEval.nextSameOrigin,
            leftLanZone: publicEval.nextLeftLanZone,
            newRequest: sameHostReq
        )
        XCTAssertNil(reentryEval.request)
    }

    func testEnforcingPinnedLanAddressesBlocksDnsRebindToDifferentPrivateIp() {
        let pinned: Set<String> = ["192.168.1.50"]

        let matching = AppleNetworkAddressPolicy.enforcingPinnedLanAddresses(
            .approved(["192.168.1.50"]),
            pinnedIps: pinned
        )
        if case .approved(let ips) = matching {
            XCTAssertEqual(ips, ["192.168.1.50"])
        } else {
            XCTFail("Expected matching pinned LAN IP to remain approved")
        }

        let rebound = AppleNetworkAddressPolicy.enforcingPinnedLanAddresses(
            .approved(["192.168.1.99"]),
            pinnedIps: pinned
        )
        if case .blocked = rebound {
            // Expected
        } else {
            XCTFail("Expected unpinned private LAN IP to be blocked")
        }

        let publicCdn = AppleNetworkAddressPolicy.enforcingPinnedLanAddresses(
            .approved(["93.184.216.34"]),
            pinnedIps: pinned
        )
        if case .approved(let ips) = publicCdn {
            XCTAssertEqual(ips, ["93.184.216.34"])
        } else {
            XCTFail("Expected public CDN IP not to be blocked by LAN IP pin")
        }
    }

    // MARK: - APL-H-2: SMB guest signing exemption

    func testSmbExclusiveIndexConnectionGuestDoesNotRequireMandatorySigning() {
        XCTAssertFalse(AppleSmbExclusiveIndexConnection.requiresMandatorySigning(forUser: ""))
        XCTAssertFalse(AppleSmbExclusiveIndexConnection.requiresMandatorySigning(forUser: "   "))
        XCTAssertFalse(AppleSmbExclusiveIndexConnection.requiresMandatorySigning(forUser: "guest"))
        XCTAssertFalse(AppleSmbExclusiveIndexConnection.requiresMandatorySigning(forUser: "GUEST"))
        XCTAssertFalse(AppleSmbExclusiveIndexConnection.requiresMandatorySigning(forUser: " Guest "))
        XCTAssertTrue(AppleSmbExclusiveIndexConnection.requiresMandatorySigning(forUser: "nasuser"))
        XCTAssertTrue(AppleSmbExclusiveIndexConnection.requiresMandatorySigning(forUser: "guest2"))
    }

    // MARK: - APL-H-5: AppleStringsBridge generation lock under concurrent locale switches

    func testStringsBridgeGenerationLockPreventsStaleLanguagePoisoning() {
        let bridge = AppleStringsBridge()
        let tags = ["en", "fr", "es", "de", ""]

        DispatchQueue.concurrentPerform(iterations: 48) { idx in
            if idx % 2 == 0 {
                bridge.setLanguageTag(tags[idx % tags.count])
            } else {
                let resolved = bridge.string(forKey: "player_chapter_number", args: [Int64(3)])
                XCTAssertTrue(resolved.contains("3"), "Expected formatted chapter string, got: \(resolved)")
            }
        }

        bridge.setLanguageTag("fr")
        XCTAssertEqual(bridge.string(forKey: "player_chapter_number", args: [Int64(3)]), "Chapitre 3")
        bridge.setLanguageTag("es")
        XCTAssertEqual(bridge.string(forKey: "player_chapter_number", args: [Int64(3)]), "Capítulo 3")
        bridge.setLanguageTag("en")
        XCTAssertEqual(bridge.string(forKey: "player_chapter_number", args: [Int64(3)]), "Chapter 3")
    }

    // MARK: - APL-M-12: TopShelfImageUrlValidator single-label internal host rejection

    func testTopShelfImageUrlValidatorRejectsSingleLabelInternalHosts() {
        XCTAssertNil(TopShelfImageUrlValidator.validatedHttpImageUrl("http://synology:8096/logo.png"))
        XCTAssertNil(TopShelfImageUrlValidator.validatedHttpImageUrl("https://dispatcharr/icon.png"))
        XCTAssertNil(TopShelfImageUrlValidator.validatedHttpImageUrl("http://nas./thumb.jpg"))
        XCTAssertNil(TopShelfImageUrlValidator.validatedHttpImageUrl("http://localhost:8096/logo.png"))
        XCTAssertNil(TopShelfImageUrlValidator.validatedHttpImageUrl("http://192.168.1.50/logo.png"))
        XCTAssertNil(TopShelfImageUrlValidator.validatedHttpImageUrl("https://images.example.com/poster.jpg?X-Plex-Token=abc"))
        XCTAssertNotNil(TopShelfImageUrlValidator.validatedHttpImageUrl("https://images.example.com/poster.jpg"))
    }

    // MARK: - APL-L-14: Constant-time credential comparison

    func testConstantTimeEqualMatchesExactInputsAndRejectsDifferences() {
        XCTAssertTrue(AppleNetworkAddressPolicy.constantTimeEqual("", ""))
        XCTAssertTrue(AppleNetworkAddressPolicy.constantTimeEqual("socks-secret-1", "socks-secret-1"))
        XCTAssertFalse(AppleNetworkAddressPolicy.constantTimeEqual("socks-secret-1", "socks-secret-2"))
        XCTAssertFalse(AppleNetworkAddressPolicy.constantTimeEqual("socks-secret", "socks-secret-1"))
        XCTAssertTrue(AppleNetworkAddressPolicy.constantTimeEqual(Data([0x01, 0x02, 0xFF]), Data([0x01, 0x02, 0xFF])))
        XCTAssertFalse(AppleNetworkAddressPolicy.constantTimeEqual(Data([0x01, 0x02, 0xFF]), Data([0x01, 0x02, 0xFE])))
        XCTAssertFalse(AppleNetworkAddressPolicy.constantTimeEqual(Data([0x01, 0x02]), Data([0x01, 0x02, 0x00])))
    }

    // MARK: - APL-M-2: SOCKS5 ATYP=3 trailing-dot FQDN matching

    func testPinnedHttpPolicyAcceptsTrailingDotFqdnInSocks5Atyp3() throws {
        let policy = try XCTUnwrap(ApplePinnedHttpPolicy(
            host: "guide.example.com.",
            port: 443,
            approvedAddressLiterals: ["192.0.2.5"]
        ))
        XCTAssertEqual(policy.host, "guide.example.com")
        XCTAssertTrue(policy.permits(addressType: 3, address: Data("guide.example.com.".utf8), portNumber: 443))
        XCTAssertTrue(policy.permits(addressType: 3, address: Data("GUIDE.EXAMPLE.COM.".utf8), portNumber: 443))
        XCTAssertTrue(policy.permits(addressType: 3, address: Data("guide.example.com".utf8), portNumber: 443))
        XCTAssertFalse(policy.permits(addressType: 3, address: Data("evil.example.com.".utf8), portNumber: 443))
        XCTAssertFalse(policy.permits(addressType: 3, address: Data(".".utf8), portNumber: 443))
        XCTAssertFalse(policy.permits(addressType: 3, address: Data("guide.example.com..".utf8), portNumber: 443))
        XCTAssertFalse(policy.permits(addressType: 3, address: Data("guide.example.com.".utf8), portNumber: 80))
    }

    // MARK: - APL-M-9: CaptionStylePrefs.textColorArgb propagation to libmpv & AVPlayer

    func testCaptionTextColorArgbPropagatesToMpvOptionsAndAvTextStyleRule() throws {
        let yellowArgb = Int32(bitPattern: 0xFFFFFF00)
        XCTAssertEqual(AppleMpvOptionBuilder.mpvSubColorString(textColorArgb: yellowArgb), "#FFFFFF00")

        let opts = AppleMpvOptionBuilder.captionOptions(
            scale: 100,
            background: 50,
            edge: 1,
            textColorArgb: yellowArgb
        )
        XCTAssertEqual(opts["sub-color"], "#FFFFFF00")

        let style = AppleCaptionStyle(scale: 120, background: 75, edge: 2, textColorArgb: yellowArgb)
        let rule = try XCTUnwrap(style.textStyleRule())
        let fg = try XCTUnwrap(rule.textMarkupAttributes[kCMTextMarkupAttribute_ForegroundColorARGB as String] as? [Double])
        XCTAssertEqual(fg.count, 4)
        XCTAssertEqual(fg[0], 1.0, accuracy: 0.01)
        XCTAssertEqual(fg[1], 1.0, accuracy: 0.01)
        XCTAssertEqual(fg[2], 1.0, accuracy: 0.01)
        XCTAssertEqual(fg[3], 0.0, accuracy: 0.01)
    }

    // MARK: - APL-M-1 / APL-I-2: Pooled ApplePinnedHttpRoute uses fresh per-flow connect deadline on reuse

    func testPinnedHttpRouteReusesPooledRoutePastInitialConnectDeadline() async throws {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: .ipv4(.loopback), port: .any)
        let listener = try NWListener(using: parameters)
        let ready = expectation(description: "HTTP loopback fixture listening")
        let queue = DispatchQueue(label: "DialbirdTests.review391.pinnedReuse")
        listener.stateUpdateHandler = { state in
            if case .ready = state { ready.fulfill() }
        }
        listener.newConnectionHandler = { connection in
            connection.start(queue: queue)
            Self.answerSimpleHttpFixture(connection, received: Data())
        }
        listener.start(queue: queue)
        defer { listener.cancel() }
        await fulfillment(of: [ready], timeout: 3)

        let port = try XCTUnwrap(listener.port?.rawValue)
        let authority = "dialbird-reuse-deadline.invalid"
        let connectTimeoutMs: Int64 = 500
        let provider = ApplePinnedHttpProvider(
            maxPooledRoutes: 1,
            idleTtlSeconds: 60.0,
            observeNetworkPath: false
        )
        defer { provider.invalidateAll() }

        let url = try XCTUnwrap(URL(string: "http://\(authority):\(port)/ping"))

        // First request creates and pools the route with a 500ms connect deadline.
        let route1 = try XCTUnwrap(provider.createRoute(
            host: authority,
            port: Int32(port),
            approvedAddressLiterals: ["127.0.0.1"],
            connectTimeoutMs: connectTimeoutMs
        ))
        let config1 = URLSessionConfiguration.ephemeral
        config1.timeoutIntervalForRequest = 10
        config1.timeoutIntervalForResource = 10
        XCTAssertTrue(route1.configure(configuration: config1))
        let session1 = URLSession(configuration: config1)
        let (_, resp1) = try await session1.data(from: url)
        session1.invalidateAndCancel()
        XCTAssertEqual((resp1 as? HTTPURLResponse)?.statusCode, 200)
        route1.close()
        XCTAssertEqual(provider.pooledRouteCount, 1)

        // Wait past the initial 500ms connect deadline while keeping the route pooled (< 60s idle TTL).
        try await Task.sleep(nanoseconds: 750_000_000)

        // Re-acquiring the pooled route must mint a fresh per-flow connect deadline for new flows.
        let route2 = try XCTUnwrap(provider.createRoute(
            host: authority,
            port: Int32(port),
            approvedAddressLiterals: ["127.0.0.1"],
            connectTimeoutMs: connectTimeoutMs
        ))
        defer { route2.close() }
        XCTAssertEqual(provider.pooledRouteCount, 1)
        let config2 = URLSessionConfiguration.ephemeral
        config2.timeoutIntervalForRequest = 10
        config2.timeoutIntervalForResource = 10
        XCTAssertTrue(route2.configure(configuration: config2))
        let session2 = URLSession(configuration: config2)
        defer { session2.invalidateAndCancel() }
        let (body2, resp2) = try await session2.data(from: url)
        XCTAssertEqual((resp2 as? HTTPURLResponse)?.statusCode, 200)
        let rawReq2 = try XCTUnwrap(String(data: body2, encoding: .utf8))
        XCTAssertTrue(rawReq2.hasPrefix("GET /ping HTTP/1.1\r\n"))
    }

    private static func answerSimpleHttpFixture(_ connection: NWConnection, received: Data) {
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
                    answerSimpleHttpFixture(connection, received: request)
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

    // MARK: - APL-M-4 / APL-I-2: Case-insensitive lowercase user-agent preservation for libmpv

    func testMpvHttpHeadersPreservesLowercaseUserAgentAndExcludesItFromHeaderFields() {
        let lower = AppleMpvOptionBuilder.mpvHttpHeaders(from: [
            "user-agent": "DialbirdCustom/3.9\r\nInjected: bad",
            "Referer": "https://origin.example.com/\r\n",
            "X-Stream-Token": "abc123",
        ])
        XCTAssertEqual(lower.userAgent, "DialbirdCustom/3.9Injected: bad")
        XCTAssertEqual(lower.headerFields, [
            "Referer: https://origin.example.com/",
            "X-Stream-Token: abc123",
        ])

        let mixed = AppleMpvOptionBuilder.mpvHttpHeaders(from: [
            "uSeR-aGeNt": "MixedAgent/1.0",
            "Accept": "*/*",
        ])
        XCTAssertEqual(mixed.userAgent, "MixedAgent/1.0")
        XCTAssertEqual(mixed.headerFields, ["Accept: */*"])

        let missing = AppleMpvOptionBuilder.mpvHttpHeaders(from: [
            "Origin": "https://origin.example.com",
        ])
        XCTAssertEqual(missing.userAgent, "")
        XCTAssertEqual(missing.headerFields, ["Origin: https://origin.example.com"])
    }
}
