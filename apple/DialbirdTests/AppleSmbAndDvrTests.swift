import XCTest
import Security
import DialbirdCore
@testable import Dialbird

final class AppleSmbAndDvrTests: XCTestCase {
    func testNasAccessRequiresKnownMatchingTarget() {
        XCTAssertFalse(AppleDvrBridge.ownsNasFile(savedTarget: nil, currentTarget: "new"))
        XCTAssertFalse(AppleDvrBridge.ownsNasFile(savedTarget: "old", currentTarget: "new"))
        XCTAssertFalse(AppleDvrBridge.ownsNasFile(savedTarget: "", currentTarget: ""))
        XCTAssertTrue(AppleDvrBridge.ownsNasFile(savedTarget: "old", currentTarget: "old"))
    }

    override func setUp() {
        super.setUp()
        AppleCryptoBridge.shared.register()
        AppleSmbClient.shared.register()
        ApplePinnedHttpBridge.shared.register(provider: ApplePinnedHttpProvider.shared)
    }


    func testCompanionPinnedSessionDelegateFailClosed() throws {
        let validFp = "A1B2C3D4E5F60718293A4B5C6D7E8F90A1B2C3D4E5F60718293A4B5C6D7E8F90"
        let mismatchedFp = "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF"

        // Empty / nil / short pins must fail closed when TOFU probe is disabled.
        XCTAssertFalse(CompanionPinnedSessionDelegate(expectedFingerprintHex: nil).evaluateCertificateFingerprintDecision(observedSha256Hex: validFp))
        XCTAssertFalse(CompanionPinnedSessionDelegate(expectedFingerprintHex: "").evaluateCertificateFingerprintDecision(observedSha256Hex: validFp))
        XCTAssertFalse(CompanionPinnedSessionDelegate(expectedFingerprintHex: "A1B2C3D4").evaluateCertificateFingerprintDecision(observedSha256Hex: validFp))
        XCTAssertFalse(CompanionPinnedSessionDelegate(expectedFingerprintHex: validFp).evaluateCertificateFingerprintDecision(observedSha256Hex: mismatchedFp))

        // Full 64-hex SHA-256 constant-time match succeeds; truncated 32-char prefix is rejected.
        XCTAssertTrue(CompanionPinnedSessionDelegate(expectedFingerprintHex: validFp).evaluateCertificateFingerprintDecision(observedSha256Hex: validFp))
        XCTAssertTrue(CompanionPinnedSessionDelegate(expectedFingerprintHex: validFp.lowercased()).evaluateCertificateFingerprintDecision(observedSha256Hex: validFp))
        XCTAssertFalse(CompanionPinnedSessionDelegate(expectedFingerprintHex: String(validFp.prefix(32))).evaluateCertificateFingerprintDecision(observedSha256Hex: validFp))
        XCTAssertFalse(CompanionPinnedSessionDelegate(expectedFingerprintHex: String(validFp.prefix(63))).evaluateCertificateFingerprintDecision(observedSha256Hex: validFp))

        // Explicit TOFU probe allows unpinned certificate capture.
        XCTAssertTrue(CompanionPinnedSessionDelegate(expectedFingerprintHex: nil, allowTrustOnFirstUseProbe: true).evaluateCertificateFingerprintDecision(observedSha256Hex: validFp))

        // LAN host validation allows RFC1918 & ULA IPv6, rejects public IPv4 (RFC 5737 TEST-NET-2) and path injection.
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("192.0.2.10"), nil) // 192.0.2.0/24 is public TEST-NET-1
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("198.51.100.10"), nil) // TEST-NET-2
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("192.168.1.50"), "192.168.1.50")
        XCTAssertEqual(LanDvrCompanionClient.validatedLanHostForUrl("fd12:3456:789a::1"), "[fd12:3456:789a::1]")
        XCTAssertNil(LanDvrCompanionClient.validatedLanHostForUrl("192.168.1.50/evil"))
    }

    func testPlexSmbPathParsingAndLanHostValidation() throws {
        let parsed = try XCTUnwrap(ApplePlexSmbPathHelper.parse(plexSmbUri: "plexsmb://Media/Movies/4K/Dune (2021).mkv"))
        XCTAssertEqual(parsed.share, "Media")
        XCTAssertEqual(parsed.relativePath, "Movies/4K/Dune (2021).mkv")

        let winSlashes = try XCTUnwrap(ApplePlexSmbPathHelper.parse(plexSmbUri: "plexsmb://nas_share\\TV\\Show\\Ep01.mkv"))
        XCTAssertEqual(winSlashes.share, "nas_share")
        XCTAssertEqual(winSlashes.relativePath, "TV/Show/Ep01.mkv")

        // Traversal, null byte, empty share/path, and non-plexsmb schemes must fail closed.
        XCTAssertNil(ApplePlexSmbPathHelper.parse(plexSmbUri: "plexsmb://Media/../etc/passwd"))
        XCTAssertNil(ApplePlexSmbPathHelper.parse(plexSmbUri: "plexsmb://../Media/file.mkv"))
        XCTAssertNil(ApplePlexSmbPathHelper.parse(plexSmbUri: "plexsmb://Media/./file.mkv"))
        XCTAssertNil(ApplePlexSmbPathHelper.parse(plexSmbUri: "plexsmb://Media/a\0b.mkv"))
        XCTAssertNil(ApplePlexSmbPathHelper.parse(plexSmbUri: "plexsmb:///Movies/a.mkv"))
        XCTAssertNil(ApplePlexSmbPathHelper.parse(plexSmbUri: "plexsmb://Media/"))
        XCTAssertNil(ApplePlexSmbPathHelper.parse(plexSmbUri: "smb://192.168.1.5/Media/a.mkv"))

        // *.plex.direct IPv4 decoding + RFC1918 LAN enforcement.
        XCTAssertEqual(
            ApplePlexSmbPathHelper.extractPlexDirectIpv4(fromHost: "192-168-0-10.abcdef1234.plex.direct"),
            "192.168.0.10"
        )
        XCTAssertNil(ApplePlexSmbPathHelper.extractPlexDirectIpv4(fromHost: "999-1-1-1.abc.plex.direct"))
        XCTAssertNil(ApplePlexSmbPathHelper.extractPlexDirectIpv4(fromHost: "192-168-0-10.example.com"))

        var plexCfg = PlexConfig(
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
            homeSessionLocked: false,
            verifiedSingleUnprotectedOwnerUuid: ""
        )
        XCTAssertEqual(
            ApplePlexSmbPathHelper.resolveLanHost(
                plexConfig: plexCfg,
                activeBaseUrl: "https://192-168-1-25.abcdef.plex.direct:32400"
            ),
            "192.168.1.25"
        )
        XCTAssertNil(
            ApplePlexSmbPathHelper.resolveLanHost(
                plexConfig: plexCfg,
                activeBaseUrl: "https://198.51.100.20:32400"
            )
        )
        plexCfg = PlexConfig(
            enabled: true,
            accountToken: "tok",
            clientIdentifier: "cid",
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
            smbHostOverride: "10.0.0.15",
            smbUsername: "u",
            smbPassword: "p",
            smbDomain: "",
            smbAllowUnencryptedSmb2Fallback: false,
            smbPathMappings: [],
            homeSessionLocked: false,
            verifiedSingleUnprotectedOwnerUuid: ""
        )
        XCTAssertEqual(
            ApplePlexSmbPathHelper.resolveLanHost(plexConfig: plexCfg, activeBaseUrl: "https://198.51.100.20:32400"),
            "10.0.0.15"
        )
    }

    func testAppleSmbClientAtomicSwapRollbackAndPrevRecovery() async throws {
        final class FakeSmbFs {
            var files: [String: Data] = [:]
            var failMoveToPrimary = false
            var failRollbackMove = false

            func ops() -> AppleSmbClient.SmbAtomicFileOps {
                let notFound = NSError(domain: NSPOSIXErrorDomain, code: Int(ENOENT), userInfo: nil)
                let ioErr = NSError(domain: NSPOSIXErrorDomain, code: Int(EIO), userInfo: nil)
                return AppleSmbClient.SmbAtomicFileOps(
                    fileExists: { path in self.files[path] != nil },
                    readData: { path, limit in
                        guard let data = self.files[path] else { throw notFound }
                        return data.prefix(Int(limit))
                    },
                    writeData: { data, path in
                        self.files[path] = data
                    },
                    moveItem: { src, dst in
                        if self.failMoveToPrimary && src.contains(".tmp.") && !dst.contains(".prev") {
                            throw ioErr
                        }
                        if self.failRollbackMove && src.hasSuffix(".prev") {
                            throw ioErr
                        }
                        guard let data = self.files[src] else { throw notFound }
                        if self.files[dst] != nil {
                            throw NSError(domain: NSPOSIXErrorDomain, code: Int(EEXIST), userInfo: nil)
                        }
                        self.files[dst] = data
                        self.files.removeValue(forKey: src)
                    },
                    removeItem: { path in
                        guard self.files.removeValue(forKey: path) != nil else { throw notFound }
                    }
                )
            }
        }

        let path = "DialbirdDVR/dvr_index.json"
        let fs = FakeSmbFs()
        fs.files[path] = Data("{\"v\":1}".utf8)

        // 1. Clean overwrite succeeds and cleans up .prev and .tmp.
        let ok = await AppleSmbClient.writeTextAtomicWithOps(ops: fs.ops(), cleanPath: path, content: "{\"v\":2}")
        XCTAssertTrue(ok)
        XCTAssertEqual(String(data: try XCTUnwrap(fs.files[path]), encoding: .utf8), "{\"v\":2}")
        XCTAssertNil(fs.files["\(path).prev"])
        XCTAssertFalse(fs.files.keys.contains { $0.contains(".tmp.") })

        // 2. Failure during temp -> primary automatically rolls back .prev -> primary.
        fs.failMoveToPrimary = true
        let failedWithRollback = await AppleSmbClient.writeTextAtomicWithOps(ops: fs.ops(), cleanPath: path, content: "{\"v\":3}")
        XCTAssertFalse(failedWithRollback)
        XCTAssertEqual(String(data: try XCTUnwrap(fs.files[path]), encoding: .utf8), "{\"v\":2}")
        XCTAssertNil(fs.files["\(path).prev"])
        XCTAssertFalse(fs.files.keys.contains { $0.contains(".tmp.") })

        // 3. Failure during both temp -> primary AND rollback preserves .prev, and readTextFileWithOps recovers from .prev.
        fs.failRollbackMove = true
        let failedMidCommit = await AppleSmbClient.writeTextAtomicWithOps(ops: fs.ops(), cleanPath: path, content: "{\"v\":4}")
        XCTAssertFalse(failedMidCommit)
        XCTAssertNil(fs.files[path])
        XCTAssertEqual(String(data: try XCTUnwrap(fs.files["\(path).prev"]), encoding: .utf8), "{\"v\":2}")

        let recovered = await AppleSmbClient.readTextFileWithOps(ops: fs.ops(), cleanPath: path, maxBytes: 4096)
        let recoveredFound = recovered as? SmbTextReadResult.Found
        XCTAssertEqual(recoveredFound?.text, "{\"v\":2}")

        // 4. Subsequent failed write while primary is missing must NOT delete recovery .prev.
        let failedAgain = await AppleSmbClient.writeTextAtomicWithOps(ops: fs.ops(), cleanPath: path, content: "{\"v\":5}")
        XCTAssertFalse(failedAgain)
        XCTAssertEqual(String(data: try XCTUnwrap(fs.files["\(path).prev"]), encoding: .utf8), "{\"v\":2}")
    }

    func testAppleSmbDomainCredentialNormalization() {
        let explicit = AppleSmbClient.normalizeSmbCredentials(
            username: " alice ",
            password: "pw",
            domain: " CORP "
        )
        XCTAssertEqual(explicit.user, "alice")
        XCTAssertEqual(explicit.domain, "CORP")
        XCTAssertEqual(explicit.password, "pw")

        let inlineDomain = AppleSmbClient.normalizeSmbCredentials(
            username: "WORKGROUP\\bob",
            password: "pw2",
            domain: ""
        )
        XCTAssertEqual(inlineDomain.user, "bob")
        XCTAssertEqual(inlineDomain.domain, "WORKGROUP")

        let blankDomain = AppleSmbClient.normalizeSmbCredentials(
            username: "charlie",
            password: "pw3",
            domain: "   "
        )
        XCTAssertEqual(blankDomain.user, "charlie")
        XCTAssertEqual(blankDomain.domain, "")

        let guest = AppleSmbClient.normalizeSmbCredentials(
            username: "",
            password: "",
            domain: "WORKGROUP"
        )
        XCTAssertEqual(guest.user, "guest")
        XCTAssertEqual(guest.domain, "")
    }

    func testAppleSmbBoundedChunkBufferAndByteRangeParsing() async throws {
        var chunkBuf = SmbProxyChunkBuffer(flushThresholdBytes: 8, maxBufferBytes: 16)
        let input = Data((0..<35).map { UInt8($0) })
        var flushedChunks: [Data] = []
        try await chunkBuf.append(input) { part in
            XCTAssertLessThanOrEqual(part.count, 16)
            flushedChunks.append(part)
        }
        try await chunkBuf.drain { part in
            XCTAssertLessThanOrEqual(part.count, 16)
            flushedChunks.append(part)
        }
        let reassembled = flushedChunks.reduce(into: Data()) { $0.append($1) }
        XCTAssertEqual(reassembled, input)

        let smbUri = try XCTUnwrap(ApplePlexSmbPathHelper.parseAnySmbUri("smb://192.168.1.50/Media4K/Movies/Dune.mkv"))
        XCTAssertEqual(smbUri.hostOverride, "192.168.1.50")
        XCTAssertEqual(smbUri.share, "Media4K")
        XCTAssertEqual(smbUri.relativePath, "Movies/Dune.mkv")
        XCTAssertNil(ApplePlexSmbPathHelper.parseAnySmbUri("smb://192.168.1.50/Media4K/../secret.mkv"))

        let rangeA = try XCTUnwrap(ApplePlexSmbPathHelper.parseHttpByteRange("bytes=100-199", fileSize: 1000))
        XCTAssertEqual(rangeA.start, 100)
        XCTAssertEqual(rangeA.endInclusive, 199)
        let rangeSuffix = try XCTUnwrap(ApplePlexSmbPathHelper.parseHttpByteRange("bytes=-50", fileSize: 1000))
        XCTAssertEqual(rangeSuffix.start, 950)
        XCTAssertEqual(rangeSuffix.endInclusive, 999)
        XCTAssertNil(ApplePlexSmbPathHelper.parseHttpByteRange("bytes=200-100", fileSize: 1000))
    }

    func testRemoteRemovalRejectsLateAndDuplicateMutations() {
        let timedOut = RemoteRemovalDeadline(seconds: 0)
        XCTAssertNil(timedOut.begin())
        XCTAssertTrue(timedOut.expireBeforeStart())
        let cancelled = RemoteRemovalDeadline(seconds: 10)
        XCTAssertTrue(cancelled.expireBeforeStart())
        XCTAssertNil(cancelled.begin())
        let started = RemoteRemovalDeadline(seconds: 10)
        XCTAssertNotNil(started.begin())
        XCTAssertNil(started.begin())
        XCTAssertFalse(started.expireBeforeStart())
    }

    func testRemoteRemovalTimeoutRetiresDelayedLookupBeforeItCanDelete() {
        let deadline = RemoteRemovalDeadline(seconds: 0.1)
        let signal = DispatchSemaphore(value: 0)
        let proceed = DispatchSemaphore(value: 0)
        let deleted = LockedBox<Bool>()
        let worker = Task.detached {
            proceed.wait()
            deleted.set(deadline.begin() != nil)
            signal.signal()
        }
        XCTAssertFalse(deadline.wait(for: worker, signal: signal))
        proceed.signal()
        XCTAssertEqual(signal.wait(timeout: .now() + 3), .success)
        XCTAssertEqual(deleted.get(), false)
    }

    func testAppleSmbTimeoutDoesNotJoinDetachedProbe() async {
        let start = Date()
        let result = await AppleSmbClient.withBoundedTimeout(seconds: 0.1, fallback: false) {
            await Task.detached {
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                return true
            }.value
        }
        XCTAssertFalse(result)
        XCTAssertLessThan(Date().timeIntervalSince(start), 1)
        let success = await AppleSmbClient.withBoundedTimeout(seconds: 2, fallback: false) { true }
        XCTAssertTrue(success)
    }

    func testAppleSmbBoundedTimeoutAndFallbackPlanner() async throws {
        let start = Date()
        let timedOut = await AppleSmbClient.withBoundedTimeout(seconds: 0.15, fallback: false) {
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            return true
        }
        let elapsed = Date().timeIntervalSince(start)
        XCTAssertFalse(timedOut)
        XCTAssertLessThan(elapsed, 1.5)

        let extracted = ApplePlexSmbPlaybackPlanner.extractOutboundHeadersAndFallback(
            from: [
                "X-Plex-Token": "tok-123",
                "x-dialbird-smb-fallback-url": "https://192-168-1-10.abc.plex.direct:32400/file.mkv",
            ]
        )
        XCTAssertEqual(extracted.outbound["X-Plex-Token"], "tok-123")
        XCTAssertNil(extracted.outbound["x-dialbird-smb-fallback-url"])
        XCTAssertEqual(extracted.headerFallbackUrl, "https://192-168-1-10.abc.plex.direct:32400/file.mkv")

        let smbPlan = ApplePlexSmbPlaybackPlanner.resolvePrePlaybackPlan(
            loopbackUrl: "http://127.0.0.1:44444/tok/id/stream.mkv",
            fallbackUrl: extracted.headerFallbackUrl
        )
        XCTAssertEqual(smbPlan.effectiveUrl, "http://127.0.0.1:44444/tok/id/stream.mkv")
        XCTAssertEqual(smbPlan.activeFallbackUrl, extracted.headerFallbackUrl)
        XCTAssertFalse(smbPlan.fallbackAttempted)

        let httpFallbackPlan = ApplePlexSmbPlaybackPlanner.resolvePrePlaybackPlan(
            loopbackUrl: nil,
            fallbackUrl: extracted.headerFallbackUrl
        )
        XCTAssertEqual(httpFallbackPlan.effectiveUrl, extracted.headerFallbackUrl)
        XCTAssertNil(httpFallbackPlan.activeFallbackUrl)
        XCTAssertTrue(httpFallbackPlan.fallbackAttempted)

        let baseCfg = SlotPlaybackConfig(
            channelId: "rk_1",
            isLive: false,
            isMultiView: false,
            forcedFormat: .auto,
            playWhenReady: true,
            startPositionMs: KotlinLong(value: 10_000),
            isVodReplay: false,
            bypassVodDiskCache: true,
            preserveTrackOverrides: false,
            preferExtensionAudio: false,
            enableMediaSession: true,
            engineConfig: PlayerEngineConfig(
                liveBufferProfile: .normal,
                audioOutputMode: .auto,
                videoDecoderMode: .hardware,
                abrPolicy: .autoAbr,
                tunneledPlayback: false,
                stereoDownmix: false,
                afrMode: .seamlessOnly,
                audioSyncOffsetMs: 0,
                multiViewTileCount: 1,
                liveBackBufferMs: 0,
                liveTimeshiftSec: 0,
                broadcastLoudnessMode: .off,
                audioGainPercent: 100,
                playbackEnginePreference: .auto,
                doviProfile7Mode: DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"),
                pgsHdrBrightnessPercent: 70,
                useLibassForAss: true,
                forceTrueHdPassthrough: false,
                plexAudioPassthroughCodecs: PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
                plexSubtitlePolicy: .clientSideNeverBurn
            ),
            aspectMode: .fit,
            videoDecoderOverride: nil,
            loudnessMode: .off,
            backupDnsAttempted: false,
            externalSubtitles: [],
            subtitlesDisabled: false
        )
        let resumed = ApplePlexSmbPlaybackPlanner.copyConfig(baseCfg, resumePositionMs: 42_000)
        XCTAssertEqual(resumed.startPositionMs?.int64Value, 42_000)
    }

    func testCompanionRemovalDoesNotOverruleRefusalWithFilteredList() async throws {
        for status in [400, 401, 403, 404, 409, 429] {
            do {
                try await LanDvrCompanionClient.confirmRemoval(
                    id: "hidden", removal: RemoteRemovalDeadline(seconds: 10),
                    submit: { _ in throw NSError(domain: "LanCompanion", code: status) },
                    readBack: {
                        XCTFail("A filtered listing cannot override a definite response")
                        return []
                    }
                )
                XCTAssertEqual(status, 404)
            } catch {
                XCTAssertNotEqual(status, 404)
                XCTAssertEqual((error as NSError).domain, "LanCompanion")
                XCTAssertEqual((error as NSError).code, status)
            }
        }
    }

    func testConfirmedCompanionRemapKeepsServerChannelAndPathChecks() async throws {
        let server = CompanionServerRecord(
            host: "192.168.1.50", port: 44789, friendlyName: "Companion",
            serverFingerprint: String(repeating: "a", count: 64), bearerToken: "test", clientId: "client"
        )
        let payload = CompanionSchedulePayload(
            id: "recording", channelId: "apple", sourceId: "local", channelTitle: "Channel", groupKey: "",
            feedKey: "stable", title: "Game", startMs: 200, endMs: 300, prePaddingMinutes: 0,
            postPaddingMinutes: 0, originDevice: "phone"
        )
        var row = CompanionRecordingItem(
            id: "recording", channelId: "remote", sourceId: "server", channelTitle: "Channel", feedKey: "stable",
            title: "Game", startMs: 200, endMs: 300, status: Recording.Companion.shared.SCHEDULED, detail: ""
        )
        let confirmed = try await LanDvrCompanionClient.confirmSchedule(
            payload: payload, submit: { row }, readBack: { [] }
        )
        let stored = try JSONEncoder().encode(AppleDvrBridge.Receipt(confirmed, server: server))
        let receipt = try JSONDecoder().decode(AppleDvrBridge.Receipt.self, from: stored)
        row.smbRelativePath = "recordings/game.ts"
        func allowed(_ owner: CompanionRecordingItem, paired: CompanionServerRecord) -> Bool {
            AppleDvrBridge.authorizedOwner(
                owner, server: paired, receipt: receipt, recordingId: "recording",
                localChannel: "apple", localPath: "recordings/game.ts"
            )
        }
        XCTAssertTrue(allowed(row, paired: server))
        XCTAssertFalse(AppleDvrBridge.authorizedOwner(
            row, server: server, receipt: nil, recordingId: "recording", localChannel: "apple", localPath: nil
        ))
        var other = server
        other.serverFingerprint = String(repeating: "b", count: 64)
        XCTAssertFalse(allowed(row, paired: other))
        var changed = row
        changed.channelId = "apple"
        XCTAssertFalse(allowed(changed, paired: server))
        changed = row
        changed.sourceId = "another"
        XCTAssertFalse(allowed(changed, paired: server))
        changed = row
        changed.smbRelativePath = "recordings/other.ts"
        XCTAssertFalse(allowed(changed, paired: server))
        changed = row
        changed.id = "other"
        XCTAssertFalse(allowed(changed, paired: server))
        changed = row
        changed.endMs += 1
        do {
            _ = try await LanDvrCompanionClient.confirmSchedule(
                payload: payload, submit: { changed }, readBack: { [] }
            )
            XCTFail("An unrelated schedule must not produce a receipt")
        } catch {
            XCTAssertEqual((error as NSError).code, -12)
        }
    }

    func testScheduledCompanionRemovalRequiresVisibleKnownStatus() {
        var row = CompanionRecordingItem(
            id: "visible", channelId: "ch", sourceId: "source", channelTitle: "Channel",
            title: "Game", startMs: 200, endMs: 300, status: Recording.Companion.shared.SCHEDULED, detail: ""
        )
        XCTAssertEqual(AppleDvrBridge.scheduledRemovalAction(id: "hidden", rows: [row]), .unconfirmed)
        XCTAssertEqual(AppleDvrBridge.scheduledRemovalAction(id: row.id, rows: [row]), .cancel)
        row.status = Recording.Companion.shared.ACTIVE
        XCTAssertEqual(AppleDvrBridge.scheduledRemovalAction(id: row.id, rows: [row]), .cancel)
        row.status = Recording.Companion.shared.COMPLETE
        XCTAssertEqual(AppleDvrBridge.scheduledRemovalAction(id: row.id, rows: [row]), .preserve)
        row.status = Recording.Companion.shared.PARTIAL
        XCTAssertEqual(AppleDvrBridge.scheduledRemovalAction(id: row.id, rows: [row]), .preserve)
        row.status = Recording.Companion.shared.FAILED
        XCTAssertEqual(AppleDvrBridge.scheduledRemovalAction(id: row.id, rows: [row]), .delete)
        row.status = "UNKNOWN"
        XCTAssertEqual(AppleDvrBridge.scheduledRemovalAction(id: row.id, rows: [row]), .unconfirmed)
    }

    func testCompanionRemovalReadbackConfirmsOnlyAbsentIdWithoutRepeatingWrite() async throws {
        var writes = 0
        var reads = 0
        let completed = CompanionRecordingItem(
            id: "completed", channelId: "ch", sourceId: "source", channelTitle: "Channel",
            title: "Game", startMs: 200, endMs: 300, status: Recording.Companion.shared.COMPLETE, detail: ""
        )
        let attempt: (String, TimeInterval) async throws -> Void = { id, seconds in
            try await LanDvrCompanionClient.confirmRemoval(
                id: id, removal: RemoteRemovalDeadline(seconds: seconds),
                submit: { budget in
                    XCTAssertLessThanOrEqual(budget, seconds)
                    writes += 1
                    throw URLError(.timedOut)
                },
                readBack: {
                    reads += 1
                    return [completed]
                }
            )
        }
        try await attempt("missing", 10)
        do {
            try await attempt("completed", 10)
            XCTFail("A completed recording must survive an ambiguous cancellation")
        } catch {
            XCTAssertEqual((error as? URLError)?.code, .timedOut)
        }
        do {
            try await attempt("expired", 0)
            XCTFail("No mutation may start after timeout")
        } catch {
            XCTAssertEqual((error as? URLError)?.code, .timedOut)
        }
        XCTAssertEqual(writes, 2)
        XCTAssertEqual(reads, 2)
    }

    func testCompanionScheduleReadbackConfirmsLostResponseWithoutRepeatingWrite() async throws {
        let status = Recording.Companion.shared.SCHEDULED
        let trim = CompanionWindowTrimPayload(
            recordingId: "before", startMs: 100, endMs: 200, trimStart: false, trimEnd: true,
            prePaddingMinutes: 0, postPaddingMinutes: 0
        )
        let payload = CompanionSchedulePayload(
            id: "new", channelId: "ch", sourceId: "source", channelTitle: "Channel", groupKey: "",
            feedKey: "feed", title: "New", startMs: 200, endMs: 300, prePaddingMinutes: 0,
            postPaddingMinutes: 0, applyPadding: false, trims: [trim], originDevice: "phone"
        )
        let main = CompanionRecordingItem(
            id: "new", channelId: "ch", sourceId: "source", channelTitle: "Channel",
            title: "New", startMs: 200, endMs: 300, status: status, detail: ""
        )
        let prior = CompanionRecordingItem(
            id: "before", channelId: "ch", sourceId: "source", channelTitle: "Channel",
            title: "Before", startMs: 100, endMs: 200, prePaddingMinutes: 4, postPaddingMinutes: 0,
            status: status, detail: ""
        )
        var writes = 0
        var reads = 0
        let confirmed = try await LanDvrCompanionClient.confirmSchedule(
            payload: payload,
            submit: {
                writes += 1
                throw URLError(.timedOut)
            },
            readBack: {
                reads += 1
                return [main, prior]
            }
        )
        XCTAssertEqual(writes, 1)
        XCTAssertEqual(reads, 1)
        XCTAssertEqual(confirmed.id, main.id)
        XCTAssertEqual(confirmed.appliedTrims, [prior])

        var untrimmed = prior
        untrimmed.endMs = 225
        untrimmed.postPaddingMinutes = 3
        do {
            _ = try await LanDvrCompanionClient.confirmSchedule(
                payload: payload, submit: { main }, readBack: { [main, untrimmed] }
            )
            XCTFail("A schedule without its requested trim must remain unconfirmed")
        } catch {
            XCTAssertEqual((error as NSError).code, -12)
        }
    }

    func testSmbDisconnectedWriterLeavesPreviousIndexReadableAndEnforcesSizeBounds() async throws {
        final class FakeIndexFs: @unchecked Sendable {
            private let lock = NSLock()
            private var files: [String: Data] = [:]
            private var connected = true
            private var disconnectAfterBackup: Bool

            init(disconnectAfterBackup: Bool) {
                self.disconnectAfterBackup = disconnectAfterBackup
            }

            func reconnectReader() {
                lock.lock()
                defer { lock.unlock() }
                connected = true
            }

            func getData(_ path: String) -> Data? {
                lock.lock()
                defer { lock.unlock() }
                return files[path]
            }

            func setData(_ path: String, _ data: Data) {
                lock.lock()
                defer { lock.unlock() }
                files[path] = data
            }

            func atomicOps() -> AppleSmbClient.SmbAtomicFileOps {
                let notFound = NSError(domain: NSPOSIXErrorDomain, code: Int(ENOENT), userInfo: nil)
                let eexist = NSError(domain: NSPOSIXErrorDomain, code: Int(EEXIST), userInfo: nil)
                return AppleSmbClient.SmbAtomicFileOps(
                    fileExists: { path in
                        self.lock.lock()
                        defer { self.lock.unlock() }
                        guard self.connected else { throw POSIXError(.ENOTCONN) }
                        return self.files[path] != nil
                    },
                    readData: { path, limit in
                        self.lock.lock()
                        defer { self.lock.unlock() }
                        guard self.connected else { throw POSIXError(.ENOTCONN) }
                        guard let data = self.files[path] else { throw notFound }
                        return data.prefix(Int(limit))
                    },
                    writeData: { data, path in
                        self.lock.lock()
                        defer { self.lock.unlock() }
                        guard self.connected else { throw POSIXError(.ENOTCONN) }
                        self.files[path] = data
                    },
                    moveItem: { src, dst in
                        self.lock.lock()
                        defer { self.lock.unlock() }
                        guard self.connected else { throw POSIXError(.ENOTCONN) }
                        guard let data = self.files[src] else { throw notFound }
                        if self.files[dst] != nil { throw eexist }
                        self.files[dst] = data
                        self.files.removeValue(forKey: src)
                        if dst.hasSuffix(".prev"), self.disconnectAfterBackup {
                            self.disconnectAfterBackup = false
                            self.connected = false
                        }
                    },
                    removeItem: { path in
                        self.lock.lock()
                        defer { self.lock.unlock() }
                        guard self.connected else { throw POSIXError(.ENOTCONN) }
                        guard self.files.removeValue(forKey: path) != nil else { throw notFound }
                    }
                )
            }
        }

        let fs = FakeIndexFs(disconnectAfterBackup: true)
        let indexPath = "DialbirdDVR/dvr_index.json"
        fs.setData(indexPath, Data("previous index".utf8))

        let committed = await AppleSmbClient.writeTextAtomicWithOps(
            ops: fs.atomicOps(),
            cleanPath: indexPath,
            content: "new index"
        )
        XCTAssertFalse(committed)
        XCTAssertNil(fs.getData(indexPath))
        XCTAssertEqual(fs.getData("\(indexPath).prev"), Data("previous index".utf8))

        fs.reconnectReader()
        let read = await AppleSmbClient.readTextFileWithOps(ops: fs.atomicOps(), cleanPath: indexPath, maxBytes: 1024)
        XCTAssertEqual((read as? SmbTextReadResult.Found)?.text, "previous index")

        // Size bounds: zero maxBytes and payloads exceeding 2 MiB must fail closed.
        let zeroRead = await AppleSmbClient.readTextFileWithOps(ops: fs.atomicOps(), cleanPath: indexPath, maxBytes: 0)
        XCTAssertTrue(zeroRead is SmbTextReadResult.ReadError)

        let oversizedString = String(repeating: "a", count: AppleSmbClient.maxAtomicTextBytes + 1)
        let oversizedWrite = await AppleSmbClient.writeTextAtomicWithOps(
            ops: fs.atomicOps(),
            cleanPath: "DialbirdDVR/big.json",
            content: oversizedString
        )
        XCTAssertFalse(oversizedWrite)

        fs.setData("DialbirdDVR/big.json", Data(oversizedString.utf8))
        let oversizedRead = await AppleSmbClient.readTextFileWithOps(
            ops: fs.atomicOps(),
            cleanPath: "DialbirdDVR/big.json",
            maxBytes: AppleSmbClient.maxAtomicTextBytes + 1024
        )
        XCTAssertTrue(oversizedRead is SmbTextReadResult.ReadError)
    }

    func testSavedRecordingPlaybackAuthorizationAndCompanionRevocation() throws {
        XCTAssertTrue(
            RecordingsView.isSavedPlaybackAuthorized(
                ownerProfileId: "prof-parent",
                activeProfileId: "prof-parent",
                effectiveDvr: true,
                usesCompanionStream: true,
                companionPaired: true,
                isCompanionReplayLocked: false,
                canAccessSource: true
            )
        )
        // Profile switch revokes playback immediately.
        XCTAssertFalse(
            RecordingsView.isSavedPlaybackAuthorized(
                ownerProfileId: "prof-parent",
                activeProfileId: "prof-kids",
                effectiveDvr: true,
                usesCompanionStream: true,
                companionPaired: true,
                isCompanionReplayLocked: false,
                canAccessSource: true
            )
        )
        // Replay lock revokes Companion-backed playback while preserving direct NAS/Dispatcharr streams if still accessible.
        XCTAssertFalse(
            RecordingsView.isSavedPlaybackAuthorized(
                ownerProfileId: "prof-parent",
                activeProfileId: "prof-parent",
                effectiveDvr: true,
                usesCompanionStream: true,
                companionPaired: true,
                isCompanionReplayLocked: true,
                canAccessSource: true
            )
        )
        XCTAssertTrue(
            RecordingsView.isSavedPlaybackAuthorized(
                ownerProfileId: "prof-parent",
                activeProfileId: "prof-parent",
                effectiveDvr: true,
                usesCompanionStream: false,
                companionPaired: true,
                isCompanionReplayLocked: true,
                canAccessSource: true
            )
        )
        // Companion unpair revokes Companion-backed playback.
        XCTAssertFalse(
            RecordingsView.isSavedPlaybackAuthorized(
                ownerProfileId: "prof-parent",
                activeProfileId: "prof-parent",
                effectiveDvr: true,
                usesCompanionStream: true,
                companionPaired: false,
                isCompanionReplayLocked: false,
                canAccessSource: true
            )
        )
        XCTAssertTrue(
            RecordingsView.isSavedPlaybackAuthorized(
                ownerProfileId: "prof-parent",
                activeProfileId: "prof-parent",
                effectiveDvr: true,
                usesCompanionStream: false,
                companionPaired: false,
                isCompanionReplayLocked: false,
                canAccessSource: true
            )
        )
        // Disabling DVR or failing source access revokes all saved recording playback.
        XCTAssertFalse(
            RecordingsView.isSavedPlaybackAuthorized(
                ownerProfileId: "prof-parent",
                activeProfileId: "prof-parent",
                effectiveDvr: false,
                usesCompanionStream: false,
                companionPaired: true,
                isCompanionReplayLocked: false,
                canAccessSource: true
            )
        )
        XCTAssertFalse(
            RecordingsView.isSavedPlaybackAuthorized(
                ownerProfileId: "prof-parent",
                activeProfileId: "prof-parent",
                effectiveDvr: true,
                usesCompanionStream: false,
                companionPaired: true,
                isCompanionReplayLocked: false,
                canAccessSource: false
            )
        )

        XCTAssertTrue(RecordingsView.isCompanionLoopbackUrl("http://127.0.0.1:51234/tok123/rec-42/0/stream.ts"))
        XCTAssertFalse(RecordingsView.isCompanionLoopbackUrl("http://127.0.0.1:51234/tok123/uuid123/stream.ts"))

        let keychain = AppleKeychainStore(service: "com.dialbird.test.companion.\(UUID().uuidString)")
        defer { keychain.setString(key: LanDvrCompanionClient.keychainKey, value: nil) }
        let record = CompanionServerRecord(
            host: "192.168.1.50",
            port: 44789,
            friendlyName: "Test PC",
            serverFingerprint: String(repeating: "A", count: 64),
            bearerToken: "test-token",
            clientId: "client-1"
        )
        let encoded = try XCTUnwrap(String(data: JSONEncoder().encode(record), encoding: .utf8))
        keychain.setString(key: LanDvrCompanionClient.keychainKey, value: encoded)

        let client = LanDvrCompanionClient(keychain: keychain)
        defer { client.revokeLoopbackStreams() }
        func registeredPartZero() throws -> URL {
            // Each call waits up to one second on the listener's readiness condition.
            // A loaded simulator may need more than one interval to bind a fresh port.
            var raw: String?
            for _ in 0..<5 {
                raw = client.playbackLoopbackUrl(recordingId: "rec-42", partIndex: 0)
                if raw != nil { break }
            }
            let text = try XCTUnwrap(raw, "Companion loopback listener did not become ready")
            let url = try XCTUnwrap(URL(string: text))
            XCTAssertTrue(RecordingsView.isCompanionLoopbackUrl(text))
            XCTAssertTrue(url.path.hasSuffix("/rec-42/0/stream.ts"))
            XCTAssertTrue(client.isRegisteredLoopbackUrl(url))
            return url
        }
        let firstLoopUrl = try registeredPartZero()
        var stalePairing = record
        stalePairing.bearerToken = "previous"
        XCTAssertNil(client.playbackLoopbackUrl(recordingId: "rec-42", expectedServer: stalePairing))
        XCTAssertTrue(client.isRegisteredLoopbackUrl(firstLoopUrl))

        var replayLocked = false
        let bridge = AppleDvrBridge(
            companion: client,
            originLabel: "iPhone",
            smbSecretProvider: { nil },
            isCompanionReplayLockedProvider: { replayLocked }
        )
        let activeCompanionRec = Recording(
            id: "rec-42",
            channelId: "ch-1",
            sourceId: "src-1",
            channelTitle: "News",
            groupKey: "grp",
            feedKey: "feed",
            title: "Live Bulletin",
            startMs: 1_000,
            endMs: 2_000,
            status: Recording.Companion.shared.ACTIVE,
            detail: "",
            safDocumentUri: nil,
            prePaddingMinutes: 0,
            postPaddingMinutes: 0,
            detailCode: nil,
            smbRelativePath: nil,
            adMarkersJson: nil,
            failoverCount: 0,
            originDevice: "Windows Companion",
            smbTargetId: nil,
            contentRating: "",
            autoRuleId: nil,
            userOverridden: false,
            programUid: "",
            alarmRevision: 0,
            appliedAlarmRevision: 0
        )
        XCTAssertTrue(bridge.isChasePlayReady(item: activeCompanionRec))
        // Use explicit part metadata so this test never probes the dummy LAN server.
        let parts = bridge.resolvePlaybackUris(item: activeCompanionRec, knownPartCount: 3)
        XCTAssertEqual(parts.count, 3)
        XCTAssertEqual(parts.first, firstLoopUrl.absoluteString)
        let partOneText = try XCTUnwrap(parts.dropFirst().first)
        let partOne = try XCTUnwrap(URL(string: partOneText))
        XCTAssertTrue(partOne.path.hasSuffix("/rec-42/1/stream.ts"))
        XCTAssertTrue(client.isRegisteredLoopbackUrl(partOne))
        let partTwo = try XCTUnwrap(parts.last.flatMap { URL(string: $0) })
        XCTAssertTrue(partTwo.path.hasSuffix("/rec-42/2/stream.ts"))
        XCTAssertTrue(client.isRegisteredLoopbackUrl(partTwo))
        // A recording longer than the route cache must still support part zero, resume and the end.
        let longRecording = bridge.resolvePlaybackUris(item: activeCompanionRec, knownPartCount: 45)
        XCTAssertEqual(longRecording.count, 45)
        for index in [0, 16, 44] {
            XCTAssertTrue(client.isRegisteredLoopbackUrl(try XCTUnwrap(URL(string: longRecording[index]))))
        }
        let item = CompanionRecordingItem(
            id: "rec-42", channelId: "ch-1", sourceId: "src-1", channelTitle: "News",
            title: "Long", startMs: 1_000, endMs: 2_000, status: Recording.Companion.shared.PARTIAL,
            detail: "", streamReady: true, partCount: 17,
            segments: (0..<17).filter { $0 != 7 }.map {
                CompanionSegmentItem(segmentId: "seg-\($0)", partIndex: $0, storage: "LOCAL", availability: "PRESENT")
            },
            manifestRevision: "rev-17"
        )
        let manifest = try XCTUnwrap(client.playbackManifest(
            recordingId: item.id, item: item, count: 0, expectedServer: record
        ))
        XCTAssertEqual(manifest.count, 17)
        XCTAssertEqual(manifest[7].availability, .absent)
        XCTAssertEqual(manifest[16].segmentId, "seg-16")
        XCTAssertEqual(manifest[16].manifestRevision, "rev-17")
        XCTAssertTrue(client.isRegisteredLoopbackUrl(try XCTUnwrap(URL(string: try XCTUnwrap(manifest[16].streamUrl)))))
        XCTAssertNil(client.playbackManifest(recordingId: item.id, item: item, count: 0, expectedServer: stalePairing))
        XCTAssertTrue(LanDvrCompanionClient.countOnlyParts(count: Int.max, revision: nil) { _, _, _ in nil }.isEmpty)
        XCTAssertEqual(bridge.resolvePlaybackUris(item: activeCompanionRec, knownPartCount: 1), [firstLoopUrl.absoluteString])

        replayLocked = true
        XCTAssertFalse(bridge.isChasePlayReady(item: activeCompanionRec))
        XCTAssertTrue(bridge.resolvePlaybackUris(item: activeCompanionRec, knownPartCount: 2).isEmpty)

        client.revokeLoopbackStreams()
        XCTAssertFalse(client.isRegisteredLoopbackUrl(firstLoopUrl))
        XCTAssertFalse(client.isRegisteredLoopbackUrl(partOne))
        let secondLoopUrl = try registeredPartZero()
        XCTAssertNotEqual(firstLoopUrl, secondLoopUrl)
        // A change of port alone must not satisfy revocation.
        XCTAssertNotEqual(firstLoopUrl.path, secondLoopUrl.path)
        XCTAssertFalse(client.isRegisteredLoopbackUrl(firstLoopUrl))
        XCTAssertFalse(client.isRegisteredLoopbackUrl(partOne))
    }

    func testAppleDvrBridgeCompanionDeletePropagationAndPlayableStatusGating() throws {
        let keychain = AppleKeychainStore(service: "com.dialbird.test.dvr.unpaired.\(UUID().uuidString)")
        defer { keychain.setString(key: LanDvrCompanionClient.keychainKey, value: nil) }
        let unpairedClient = LanDvrCompanionClient(keychain: keychain)
        let bridge = AppleDvrBridge(
            companion: unpairedClient,
            originLabel: "Apple TV",
            smbSecretProvider: { nil }
        )

        func makeRec(id: String, status: String, originDevice: String?, smbPath: String? = nil) -> Recording {
            Recording(
                id: id,
                channelId: "ch-1",
                sourceId: "src-1",
                channelTitle: "News",
                groupKey: "grp",
                feedKey: "feed",
                title: "Evening News",
                startMs: 1_000,
                endMs: 2_000,
                status: status,
                detail: "",
                safDocumentUri: nil,
                prePaddingMinutes: 0,
                postPaddingMinutes: 0,
                detailCode: nil,
                smbRelativePath: smbPath,
                adMarkersJson: nil,
                failoverCount: 0,
                originDevice: originDevice,
                smbTargetId: nil,
                contentRating: "",
                autoRuleId: nil,
                userOverridden: false,
                programUid: "",
                alarmRevision: 0,
                appliedAlarmRevision: 0
            )
        }

        // Apple-scheduled Companion rows store originDevice="Apple TV" (not "Companion").
        // Deleting while unpaired must propagate StorageDeleteFailed instead of silently deleting locally.
        let appleOriginRec = makeRec(id: "rec-apple-1", status: Recording.Companion.shared.COMPLETE, originDevice: "Apple TV")
        let failedDelete = bridge.removeRecording(item: appleOriginRec, forceRemoveRowOnly: false)
        let failedTyped = try XCTUnwrap(failedDelete as? RecordingRemoveResult.StorageDeleteFailed)
        XCTAssertEqual(failedTyped.storage, "Companion")

        // Explicit forceRemoveRowOnly still succeeds so users can clear orphaned rows intentionally.
        let forcedDelete = bridge.removeRecording(item: appleOriginRec, forceRemoveRowOnly: true)
        XCTAssertTrue(forcedDelete is RecordingRemoveResult.Removed)

        // RecordingsView must gate Play strictly on playable statuses (COMPLETE/PARTIAL/ACTIVE), never SCHEDULED/FAILED.
        let scheduled = makeRec(id: "rec-sched", status: Recording.Companion.shared.SCHEDULED, originDevice: "Apple TV", smbPath: "DialbirdDVR/sched.ts")
        let failed = makeRec(id: "rec-fail", status: Recording.Companion.shared.FAILED, originDevice: "Windows Companion", smbPath: "DialbirdDVR/fail.ts")
        let partial = makeRec(id: "rec-part", status: Recording.Companion.shared.PARTIAL, originDevice: "Apple TV")
        let active = makeRec(id: "rec-act", status: Recording.Companion.shared.ACTIVE, originDevice: "Apple TV")
        XCTAssertFalse(RecordingsView.hasPlayableMediaSource(scheduled, hasPairedCompanion: true))
        XCTAssertFalse(RecordingsView.hasPlayableMediaSource(failed, hasPairedCompanion: true))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(partial, hasPairedCompanion: true))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(active, hasPairedCompanion: true))
    }

    func testAppleDispatcharrRefreshScheduleBoundaries() {
        let now: Int64 = 1_700_000_000

        // Empty or non-active/non-scheduled rows require no polling.
        XCTAssertNil(AppleDispatcharrRefreshSchedule.nextRefreshSeconds(entries: [], nowSec: now))
        XCTAssertNil(AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
            entries: [AppleDispatcharrRefreshSchedule.Entry(status: .other, startEpochSec: now + 30, endEpochSec: now + 90)],
            nowSec: now
        ))

        // Future scheduled start boundary adds +3s buffer and caps at 3600 + 3s.
        XCTAssertEqual(
            AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                entries: [AppleDispatcharrRefreshSchedule.Entry(status: .scheduled, startEpochSec: now + 60, endEpochSec: now + 3660)],
                nowSec: now
            ),
            63
        )
        XCTAssertEqual(
            AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                entries: [AppleDispatcharrRefreshSchedule.Entry(status: .scheduled, startEpochSec: now + 7200, endEpochSec: now + 10800)],
                nowSec: now
            ),
            3603
        )

        // Bounded retry windows after a boundary: 0..-120s -> 10s, -121..-300s -> 30s, <-300s -> nil (stops polling).
        XCTAssertEqual(
            AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                entries: [AppleDispatcharrRefreshSchedule.Entry(status: .recording, startEpochSec: now - 3600, endEpochSec: now)],
                nowSec: now
            ),
            10
        )
        XCTAssertEqual(
            AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                entries: [AppleDispatcharrRefreshSchedule.Entry(status: .recording, startEpochSec: now - 3600, endEpochSec: now - 120)],
                nowSec: now
            ),
            10
        )
        XCTAssertEqual(
            AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                entries: [AppleDispatcharrRefreshSchedule.Entry(status: .recording, startEpochSec: now - 3600, endEpochSec: now - 121)],
                nowSec: now
            ),
            30
        )
        XCTAssertEqual(
            AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                entries: [AppleDispatcharrRefreshSchedule.Entry(status: .recording, startEpochSec: now - 3600, endEpochSec: now - 300)],
                nowSec: now
            ),
            30
        )
        XCTAssertNil(
            AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                entries: [AppleDispatcharrRefreshSchedule.Entry(status: .recording, startEpochSec: now - 3600, endEpochSec: now - 301)],
                nowSec: now
            )
        )

        // Multiple entries choose the earliest upcoming boundary.
        XCTAssertEqual(
            AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
                entries: [
                    AppleDispatcharrRefreshSchedule.Entry(status: .scheduled, startEpochSec: now + 500, endEpochSec: now + 4100),
                    AppleDispatcharrRefreshSchedule.Entry(status: .recording, startEpochSec: now - 1800, endEpochSec: now + 20)
                ],
                nowSec: now
            ),
            23
        )
    }

    func testLoopbackProxyVerificationAndCompanionMetadataDecoding() throws {
        // H12: arbitrary loopback URLs must NEVER be treated as registered app-owned proxy handles.
        let arbitrary = try XCTUnwrap(URL(string: "http://127.0.0.1:8080/stream/rec-1/0"))
        XCTAssertFalse(LanDvrCompanionClient.shared.isRegisteredLoopbackUrl(arbitrary))
        XCTAssertFalse(AppleSmbClient.shared.isRegisteredLoopbackUrl(arbitrary))

        // M135: fallback extra part indices must never trap on 0 or negative expectedExtraParts.
        XCTAssertEqual(AppleDvrBridge.fallbackAdditionalPartIndices(expectedExtraParts: 0), [])
        XCTAssertEqual(AppleDvrBridge.fallbackAdditionalPartIndices(expectedExtraParts: -1), [])
        XCTAssertEqual(AppleDvrBridge.fallbackAdditionalPartIndices(expectedExtraParts: 2), [1, 2])

        // H14: CompanionRecordingItem decodes optional failoverCount, partCount, and adMarkersJson cleanly.
        let json = """
        {
          "id": "rec-h14",
          "channelId": "ch-1",
          "sourceId": "src-1",
          "channelTitle": "Local 11 HD",
          "title": "Texans Game",
          "startMs": 1000,
          "endMs": 4000,
          "status": "COMPLETE",
          "failoverCount": 2,
          "partCount": 3,
          "adMarkersJson": "[{\\"startMs\\":10000,\\"endMs\\":45000,\\"partIndex\\":0}]"
        }
        """
        let decoded = try JSONDecoder().decode(CompanionRecordingItem.self, from: Data(json.utf8))
        XCTAssertEqual(decoded.failoverCount, 2)
        XCTAssertEqual(decoded.partCount, 3)
        XCTAssertEqual(decoded.adMarkersJson?.contains("45000"), true)
    }
}
