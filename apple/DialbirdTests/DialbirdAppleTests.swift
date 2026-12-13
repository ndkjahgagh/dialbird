import XCTest
import Security
import DialbirdCore
@testable import Dialbird

final class DialbirdAppleTests: XCTestCase {

    override func setUp() {
        super.setUp()
        AppleCryptoBridge.shared.register()
        AppleSmbClient.shared.register()
        ApplePinnedHttpBridge.shared.register(provider: ApplePinnedHttpProvider.shared)
    }

    func testAppleCryptoBridgeAesGcmRoundTripAndFailClosed() throws {
        let keyBytes = AppleCryptoBridge.shared.randomBytes(count: 32)
        let ivBytes = AppleCryptoBridge.shared.randomBytes(count: 12)
        let plaintext = Data("dialbird-apple-secret-payload".utf8).toKotlinByteArray()

        let sealed = try XCTUnwrap(
            AppleCryptoBridge.shared.seal(keyBytes: keyBytes, iv: ivBytes, plaintext: plaintext)
        )
        XCTAssertGreaterThan(sealed.size, 16)

        let opened = try XCTUnwrap(
            AppleCryptoBridge.shared.open(keyBytes: keyBytes, iv: ivBytes, ciphertextWithTag: sealed)
        )
        XCTAssertEqual(String(data: Data(kotlinByteArray: opened), encoding: .utf8), "dialbird-apple-secret-payload")

        // Flip one byte to verify authentication tag enforcement returns nil (fail closed).
        var tamperedData = Data(kotlinByteArray: sealed)
        tamperedData[0] ^= 0xFF
        let rejected = AppleCryptoBridge.shared.open(
            keyBytes: keyBytes,
            iv: ivBytes,
            ciphertextWithTag: tamperedData.toKotlinByteArray()
        )
        XCTAssertNil(rejected)

        // Invalid key lengths (16-byte AES-128, 24-byte AES-192) and bad IV lengths must return nil from both seal and open.
        let badKey16 = AppleCryptoBridge.shared.randomBytes(count: 16)
        let badKey24 = AppleCryptoBridge.shared.randomBytes(count: 24)
        let badIv8 = AppleCryptoBridge.shared.randomBytes(count: 8)
        let badIv16 = AppleCryptoBridge.shared.randomBytes(count: 16)
        XCTAssertNil(AppleCryptoBridge.shared.seal(keyBytes: badKey16, iv: ivBytes, plaintext: plaintext))
        XCTAssertNil(AppleCryptoBridge.shared.open(keyBytes: badKey16, iv: ivBytes, ciphertextWithTag: sealed))
        XCTAssertNil(AppleCryptoBridge.shared.seal(keyBytes: badKey24, iv: ivBytes, plaintext: plaintext))
        XCTAssertNil(AppleCryptoBridge.shared.open(keyBytes: badKey24, iv: ivBytes, ciphertextWithTag: sealed))
        XCTAssertNil(AppleCryptoBridge.shared.seal(keyBytes: keyBytes, iv: badIv8, plaintext: plaintext))
        XCTAssertNil(AppleCryptoBridge.shared.open(keyBytes: keyBytes, iv: badIv8, ciphertextWithTag: sealed))
        XCTAssertNil(AppleCryptoBridge.shared.seal(keyBytes: keyBytes, iv: badIv16, plaintext: plaintext))
        XCTAssertNil(AppleCryptoBridge.shared.open(keyBytes: keyBytes, iv: badIv16, ciphertextWithTag: sealed))

        // Verify KMP StreamFieldCipher fails closed when sealed payload is tampered.
        let keyB64 = StreamFieldCipher.Companion.shared.newKey()
        let cipher = StreamFieldCipher(encodedKey: keyB64)
        let sealedStr = cipher.seal(value: "https://stream.example.com/live/1.ts", aad: KotlinByteArray(size: 0))
        XCTAssertTrue(sealedStr.hasPrefix(StreamFieldCipher.Companion.shared.PREFIX))
        let secrets = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: "",
            epgUrl: "",
            xtreamBaseUrl: "",
            xtreamBackupBaseUrl: "",
            xtreamUsername: "",
            xtreamPassword: "",
            portalUrl: "",
            portalMac: "",
            portalUser: "",
            portalPassword: "",
            hdhomerunHost: "",
            dispatcharrUrl: "",
            dispatcharrProfile: "",
            dispatcharrApiUsername: "",
            dispatcharrApiPassword: "",
            dispatcharrApiToken: "",
            exportHeaderName: "",
            exportHeaderValue: "",
            configuredMaxConnections: nil,
            sharedConnectionAccount: ""
        )
        // Corrupt the sealed payload body and verify StreamFieldCipher throws (fail closed).
        let corrupted = sealedStr.dropLast(4) + "AAAA"
        XCTAssertThrowsError(try StreamFieldCipher.Companion.shared.open(value: String(corrupted), secrets: secrets, aad: KotlinByteArray(size: 0)))
    }

    func testAppleCryptoBridgePbkdf2Deterministic() throws {
        let salt = Data("salt-value-12345".utf8).toKotlinByteArray()
        let first = AppleCryptoBridge.shared.pbkdf2HmacSha256(
            password: "passphrase-test",
            salt: salt,
            iterations: 1000,
            keyBitLen: 256
        )
        let second = AppleCryptoBridge.shared.pbkdf2HmacSha256(
            password: "passphrase-test",
            salt: salt,
            iterations: 1000,
            keyBitLen: 256
        )
        XCTAssertNotNil(first)
        XCTAssertEqual(first?.size, 32)
        XCTAssertEqual(first.map { Data(kotlinByteArray: $0) }, second.map { Data(kotlinByteArray: $0) })

        // Invalid PBKDF2 parameters must fail closed (return nil) instead of clamping.
        XCTAssertNil(AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "pass", salt: salt, iterations: 0, keyBitLen: 256))
        XCTAssertNil(AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "pass", salt: salt, iterations: -10, keyBitLen: 256))
        XCTAssertNil(AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "pass", salt: salt, iterations: 1000, keyBitLen: 0))
        XCTAssertNil(AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "pass", salt: salt, iterations: 1000, keyBitLen: -128))
        XCTAssertNil(AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "pass", salt: salt, iterations: 1000, keyBitLen: 250))

        // Empty password and/or empty salt must pass valid non-null pointers and derive deterministically.
        let emptySalt = KotlinByteArray(size: 0)
        let emptyPassDerived = AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "", salt: salt, iterations: 1000, keyBitLen: 256)
        let emptySaltDerived = AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "passphrase-test", salt: emptySalt, iterations: 1000, keyBitLen: 256)
        let bothEmptyA = AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "", salt: emptySalt, iterations: 1000, keyBitLen: 256)
        let bothEmptyB = AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "", salt: emptySalt, iterations: 1000, keyBitLen: 256)
        XCTAssertEqual(emptyPassDerived?.size, 32)
        XCTAssertEqual(emptySaltDerived?.size, 32)
        XCTAssertEqual(bothEmptyA?.size, 32)
        XCTAssertEqual(bothEmptyA.map { Data(kotlinByteArray: $0) }, bothEmptyB.map { Data(kotlinByteArray: $0) })
    }

    func testDialbirdFormatStringAndStringsBridge() throws {
        let bridge = AppleStringsBridge()
        XCTAssertEqual(
            dialbirdFormatString("Synced %1$@ (%2$lld channels)", args: ["TestSource", NSNumber(value: 42)]),
            "Synced TestSource (42 channels)"
        )
        XCTAssertEqual(
            dialbirdFormatString("%02d:%02d %.2f", args: [NSNumber(value: 5), NSNumber(value: 9), NSNumber(value: 3.14159)]),
            "05:09 3.14"
        )
        XCTAssertFalse(bridge.string(forKey: "nav_tv_guide").isEmpty)

        // Exercise single-arg and multi-arg plural formatting without C-vararg crash.
        XCTAssertTrue(bridge.pluralString(forKey: "sources", count: 3).contains("3"))
        XCTAssertEqual(
            AppleStringsBridge.formatPluralTemplate("%1$@ · %2$lld ch", count: 14, args: ["MyIPTV"]),
            "MyIPTV · 14 ch"
        )
        XCTAssertEqual(
            AppleStringsBridge.formatPluralTemplate("Save current layout (%1$@ · %2$lld channels)", count: 4, args: ["2x2"]),
            "Save current layout (2x2 · 4 channels)"
        )
        XCTAssertEqual(
            AppleStringsBridge.formatPluralTemplate("Artwork could not load (%1$@ · %2$lld failed)", count: 2, args: ["Jellyfin"]),
            "Artwork could not load (Jellyfin · 2 failed)"
        )
        XCTAssertEqual(
            AppleStringsBridge.formatPluralTemplate("%1$lld of %2$lld tiles", count: 2, args: [4]),
            "2 of 4 tiles"
        )

        // Also invoke bridge.pluralString directly on multi-arg plural keys to ensure no EXC_BAD_ACCESS.
        let jfMsg = bridge.pluralString(forKey: "jellyfin_artwork_load_failed", count: 2, args: ["Jellyfin"])
        XCTAssertFalse(jfMsg.isEmpty)
        let obMsg = bridge.pluralString(forKey: "onboarding_source_channels", count: 10, args: ["Example"])
        XCTAssertFalse(obMsg.isEmpty)
        let mvMsg = bridge.pluralString(forKey: "multiview_save_current_layout", count: 4, args: ["2x2"])
        XCTAssertFalse(mvMsg.isEmpty)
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

    func testTopShelfDeepLinkEscaping() throws {
        // Channel ID containing colons inside catchup key must survive intact.
        let catchupUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "catchup:src1:ch:42:1700000000"))
        let comps = try XCTUnwrap(URLComponents(url: catchupUrl, resolvingAgainstBaseURL: false))
        let query = Dictionary(uniqueKeysWithValues: (comps.queryItems ?? []).compactMap { item in item.value.map { (item.name, $0) } })
        XCTAssertEqual(catchupUrl.host, "catchup")
        XCTAssertEqual(query["channelId"], "src1:ch:42")
        XCTAssertEqual(query["startSec"], "1700000000")

        // Slashes in IDs must be percent-encoded so URL path routing stays single-segment.
        let chUrl = try XCTUnwrap(TopShelfDeepLink.channelDeepLinkUrl(channelId: "group/ch1"))
        XCTAssertEqual(chUrl.absoluteString, "dialbird://channel/group%2Fch1")

        let recUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "recording:nas/rec1"))
        XCTAssertEqual(recUrl.absoluteString, "dialbird://recording/nas%2Frec1")

        let repUrl = try XCTUnwrap(TopShelfDeepLink.deepLinkUrl(forItemKey: "replay:league/rep1"))
        XCTAssertEqual(repUrl.absoluteString, "dialbird://replay/league%2Frep1")
    }

    func testAppleKeychainStoreErrorPreservation() throws {
        XCTAssertFalse(AppleKeychainStore.isCorruptionStatus(errSecInteractionNotAllowed))
        XCTAssertFalse(AppleKeychainStore.isCorruptionStatus(errSecItemNotFound))
        XCTAssertTrue(AppleKeychainStore.isCorruptionStatus(errSecDecode))
        XCTAssertTrue(AppleKeychainStore.isCorruptionStatus(errSecInvalidData))

        let store = AppleKeychainStore(service: "com.dialbird.test.keychain.\(UUID().uuidString)")
        let key = "test_secret_key"
        defer { store.setString(key: key, value: nil) }

        XCTAssertNil(store.getString(key: key))
        XCTAssertFalse(store.consumeCorruptionFlag())

        store.setString(key: key, value: "initial-secret")
        XCTAssertEqual(store.getString(key: key), "initial-secret")
        store.setString(key: key, value: "updated-secret")
        XCTAssertEqual(store.getString(key: key), "updated-secret")
        XCTAssertFalse(store.consumeCorruptionFlag())
    }

    func testDialbirdTimeFormatterCachingAndConsistency() throws {
        let utc = try XCTUnwrap(TimeZone(identifier: "UTC"))
        let t24 = DialbirdTimeFormatter.formatClockTime(epochSec: 1_700_000_000, use24Hour: true, timeZone: utc)
        let t24Repeat = DialbirdTimeFormatter.formatClockTime(epochSec: 1_700_000_000, use24Hour: true, timeZone: utc)
        XCTAssertEqual(t24, t24Repeat)
        XCTAssertEqual(t24, "22:13")

        let t12 = DialbirdTimeFormatter.formatClockTime(epochSec: 1_700_000_000, use24Hour: false, timeZone: utc)
        XCTAssertTrue(t12.contains("10:13"))

        let dt = DialbirdTimeFormatter.formatDateAndTime(epochMs: 1_700_000_000_000, use24Hour: true, timeZone: utc)
        XCTAssertFalse(dt.isEmpty)
        XCTAssertEqual(DialbirdTimeFormatter.formatDuration(ms: 3_665_000), "1:01:05")
    }

    func testMpvLogHttpDiagnosticsExtraction() throws {
        let p456 = ApplePlayerSlotHandle.extractMpvHttpDiagnostics(from: "[ffmpeg] HTTP error 456 ")
        XCTAssertEqual(p456.status, 456)

        let p429 = ApplePlayerSlotHandle.extractMpvHttpDiagnostics(from: "[ffmpeg] Server returned 429 Too Many Requests")
        XCTAssertEqual(p429.status, 429)

        let ra = ApplePlayerSlotHandle.extractMpvHttpDiagnostics(from: "Retry-After: 45")
        XCTAssertEqual(ra.retryAfter, "45")

        let ignored = ApplePlayerSlotHandle.extractMpvHttpDiagnostics(from: "Stream track 403kbps audio")
        XCTAssertNil(ignored.status)
    }

    func testPaletteTokensAndUserAgentPresets() throws {
        let tokens = DialbirdPaletteTokens.shared
        XCTAssertFalse(tokens.HybridTvDaylight.isDark)
        XCTAssertTrue(tokens.HybridTvOled.isDark)
        XCTAssertFalse(tokens.ClubhouseLight.isDark)
        XCTAssertTrue(tokens.BroadcastOledDark.isDark)

        let themeLight = DialbirdTheme.resolve(
            mode: .light,
            systemScheme: .dark,
            lightStartMin: 420,
            darkStartMin: 1200,
            isTv: true
        )
        XCTAssertFalse(themeLight.isDark)

        let presets = UserAgentPresets.shared.PRESETS
        XCTAssertGreaterThanOrEqual(presets.count, 3)
        XCTAssertTrue(presets.contains { $0.label == "TiviMate" })
    }

    func testLanBridgeQrMatrixGeneration() throws {
        let matrix = AppleLanBridge.shared.generateQrMatrix(url: "https://192.168.1.50:8443", sizePx: 128)
        XCTAssertNotNil(matrix)
        if let matrix {
            XCTAssertGreaterThan(matrix.width, 0)
            XCTAssertEqual(matrix.width, matrix.height)
            XCTAssertEqual(Int(matrix.bits.size), Int(matrix.width * matrix.height))
        }
    }

    func testContainerAndCountryExcludeModeLifecycle() throws {
        let tmpDb = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_test_\(UUID().uuidString).db")
            .path
        defer { try? FileManager.default.removeItem(atPath: tmpDb) }

        let engine = ApplePlaybackEngine()
        let keychain = AppleKeychainStore(service: "com.dialbird.test.\(UUID().uuidString)")
        let strings = AppleStringsBridge()

        let container = DialbirdAppleContainer(
            dbPath: tmpDb,
            playbackEngine: engine,
            isTvDevice: false,
            appVersion: "3.5.4",
            supportsPip: true,
            deviceModelName: "iPhoneTest",
            keychainStore: keychain,
            dvrDelegate: nil,
            lanBridgeDelegate: AppleLanBridge.shared,
            preferencesSuiteName: nil,
            strings: AppleStringsBridgeFactory.shared.create(delegate: strings),
            sportsBundleJsonLoader: { nil },
            onLocaleChanged: { _ in KotlinUnit() },
            onClearJellyfinArtworkCache: { KotlinUnit() },
            onClearPlexArtworkCache: { KotlinUnit() },
            onLocalPlaybackActive: { _ in KotlinUnit() },
            platformDownloadsDir: nil,
            vodDownloadPlatformHost: nil
        )
        defer { container.dispose() }

        container.store.setCountryFilterMode(mode: .excludeSelected)
        container.store.toggleAllowedCountry(code: "UK")

        let slot = engine.acquireSlot(slotId: 0)
        XCTAssertTrue(slot.ownsCapacityLease())
        XCTAssertGreaterThanOrEqual(engine.recommendedMaxMultiViewSlots(), 2)
        engine.releaseSlot(slotId: 0)
    }

    /// C08: Kotlin exceptions from @Throws suspend APIs must surface as Swift errors (not abort the process).
    @MainActor
    func testRestoreBadBackupJsonThrowsSwiftErrorInsteadOfTerminating() async throws {
        let tmpDb = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_test_\(UUID().uuidString).db")
            .path
        defer { try? FileManager.default.removeItem(atPath: tmpDb) }

        let strings = AppleStringsBridge()
        let container = DialbirdAppleContainer(
            dbPath: tmpDb,
            playbackEngine: ApplePlaybackEngine(),
            isTvDevice: false,
            appVersion: "3.5.4",
            supportsPip: true,
            deviceModelName: "iPhoneTest",
            keychainStore: AppleKeychainStore(service: "com.dialbird.test.\(UUID().uuidString)"),
            dvrDelegate: nil,
            lanBridgeDelegate: AppleLanBridge.shared,
            preferencesSuiteName: nil,
            strings: AppleStringsBridgeFactory.shared.create(delegate: strings),
            sportsBundleJsonLoader: { nil },
            onLocaleChanged: { _ in KotlinUnit() },
            onClearJellyfinArtworkCache: { KotlinUnit() },
            onClearPlexArtworkCache: { KotlinUnit() },
            onLocalPlaybackActive: { _ in KotlinUnit() },
            platformDownloadsDir: nil,
            vodDownloadPlatformHost: nil
        )
        defer { container.dispose() }

        var restoreError: Error?
        do {
            _ = try await container.store.importBackupJson(
                rawJson: "{ this is not a dialbird backup",
                passphrase: nil,
                allowPlaintextCredentials: false
            )
        } catch {
            restoreError = error
        }
        XCTAssertNotNil(restoreError)

        var exportError: Error?
        do {
            _ = try await container.store.exportBackupJson(includeCredentials: true, passphrase: nil)
        } catch {
            exportError = error
        }
        XCTAssertNotNil(exportError)
    }

    func testAudioGainClampingAndEngineBackendSelection() throws {
        XCTAssertEqual(PlaybackConstants.shared.clampAudioGainPercent(percent: 50), 100)
        XCTAssertEqual(PlaybackConstants.shared.clampAudioGainPercent(percent: 100), 100)
        XCTAssertEqual(PlaybackConstants.shared.clampAudioGainPercent(percent: 165), 165)
        XCTAssertEqual(PlaybackConstants.shared.clampAudioGainPercent(percent: 275), 200)

        // libmpv scales volume 0..200% and mutes cleanly at 0.0 baseVolume.
        XCTAssertEqual(ApplePlayerSlotHandle.computeMpvVolumePercent(baseVolume: 1.0, audioGainPercent: 175), 175.0, accuracy: 0.01)
        XCTAssertEqual(ApplePlayerSlotHandle.computeMpvVolumePercent(baseVolume: 1.0, audioGainPercent: 250), 200.0, accuracy: 0.01)
        XCTAssertEqual(ApplePlayerSlotHandle.computeMpvVolumePercent(baseVolume: 0.0, audioGainPercent: 180), 0.0, accuracy: 0.01)

        // AVPlayer volume scales within 0..1 cleanly.
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 0.5, audioGainPercent: 150), 0.75, accuracy: 0.001)
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 1.0, audioGainPercent: 200), 1.0, accuracy: 0.001)

        // Engine backend selection honors AUTO, PRIMARY, and COMPATIBILITY.
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.m3u8",
                preference: .auto,
                hasLibmpv: true
            ),
            "AVPlayer"
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.m3u8",
                preference: .compatibility,
                hasLibmpv: true
            ),
            "libmpv"
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.ts",
                preference: .primary,
                hasLibmpv: true
            ),
            "AVPlayer"
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(
                forUrlString: "https://cdn.example.com/live/stream.ts",
                preference: .auto,
                hasLibmpv: false
            ),
            "AVPlayer"
        )

        let engine = ApplePlaybackEngine()
        let cfg = PlayerEngineConfig(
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
            audioGainPercent: 160,
            playbackEnginePreference: .compatibility,
            doviProfile7Mode: DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"),
            pgsHdrBrightnessPercent: 70,
            useLibassForAss: true,
            forceTrueHdPassthrough: false,
            plexAudioPassthroughCodecs: PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
            plexSubtitlePolicy: .clientSideNeverBurn
        )
        let slotCfg = AppleModelBuilders.shared.makeRecordingPlaybackConfig(
            recordingId: "rec-gain-test",
            startPositionMs: nil,
            engineConfig: cfg,
            aspectMode: .fit
        )
        engine.initOrUpdateSlotOpening(slotId: 0, config: slotCfg, streamUrl: "https://cdn.example.com/live/1.ts")
        engine.updateSlotEngineBackend(slotId: 0, backendName: "libmpv")
        XCTAssertEqual(engine.slotState(slotId: 0)?.audioGainPercent, 160)
        XCTAssertEqual(engine.slotState(slotId: 0)?.activeEngineBackend, "libmpv")

        let handle = engine.acquireSlot(slotId: 0)
        handle.setAudioGainPercent(percent: 240)
        XCTAssertEqual(engine.slotState(slotId: 0)?.audioGainPercent, 200)
        handle.setAudioGainPercent(percent: 40)
        XCTAssertEqual(engine.slotState(slotId: 0)?.audioGainPercent, 100)
        engine.releaseSlot(slotId: 0)
    }

    func testUserSyncMergeEncryptionRoundTripAndWebDavValidation() throws {
        // WebDAV URL validation enforces HTTPS on public hosts and permits HTTP only on private LAN with opt-in.
        XCTAssertThrowsError(try AppleUserSyncBridge.validateWebDavBaseUrl("http://dav.example.com/sync", allowPrivateLanHttp: true))
        XCTAssertThrowsError(try AppleUserSyncBridge.validateWebDavBaseUrl("https://user:pass@dav.example.com/sync", allowPrivateLanHttp: false))
        XCTAssertThrowsError(try AppleUserSyncBridge.validateWebDavBaseUrl("http://192.168.1.40/dav", allowPrivateLanHttp: false))
        XCTAssertNoThrow(try AppleUserSyncBridge.validateWebDavBaseUrl("https://dav.example.com/remote.php/dav/", allowPrivateLanHttp: false))
        XCTAssertNoThrow(try AppleUserSyncBridge.validateWebDavBaseUrl("http://192.168.1.40:8080/dav", allowPrivateLanHttp: true))

        XCTAssertThrowsError(try AppleUserSyncBridge.sanitizeRelativePath("../escape.json"))
        XCTAssertEqual(try AppleUserSyncBridge.sanitizeRelativePath("DialbirdSync\\dialbird-sync.json"), ["DialbirdSync", "dialbird-sync.json"])

        let syncUrl = try XCTUnwrap(URL(string: "https://dav.example.com/dav/dialbird-sync.enc.json"))
        let req = AppleUserSyncBridge.buildWebDavRequest(
            url: syncUrl,
            method: "PUT",
            username: "davUser",
            password: "davPassword",
            body: Data("{}".utf8)
        )
        XCTAssertEqual(req.httpMethod, "PUT")
        XCTAssertTrue(req.value(forHTTPHeaderField: "Authorization")?.hasPrefix("Basic ") == true)

        // Deterministic timestamp-based merge across local & remote sync payloads
        let localPayload = UserSyncPayload(
            app: "Dialbird",
            schemaVersion: 1,
            exportedAtEpochMs: 1_000,
            deviceId: "iphone-1",
            profiles: [
                SyncedProfile(id: "default", name: "Default", avatarColor: "#38BDF8", isKidsProfile: false, pinHash: "", allowedGroupsJson: nil, countryFilterJson: nil, createdAtEpochMs: 0, updatedAtEpochMs: 100, deleted: false, plexHomeUserUuid: nil),
                SyncedProfile(id: "kids", name: "Kids Old", avatarColor: "#F472B6", isKidsProfile: true, pinHash: "", allowedGroupsJson: "[\"Kids\"]", countryFilterJson: nil, createdAtEpochMs: 100, updatedAtEpochMs: 200, deleted: false, plexHomeUserUuid: nil),
            ],
            favorites: [
                SyncedFavorite(profileId: "default", channelId: "ch-1", addedEpochSec: 10, sortOrder: 0, updatedAtEpochMs: 500, deleted: false),
                SyncedFavorite(profileId: "default", channelId: "ch-deleted", addedEpochSec: 10, sortOrder: 1, updatedAtEpochMs: 900, deleted: true),
            ],
            watchProgress: [],
            channelPrefs: [],
            groupPrefs: [],
            uxSettings: nil,
            vodWatchlist: [],
            followedProgrammes: [],
            speedTestHistory: [],
            enabledAppModules: nil,
            enabledAppModulesUpdatedAtEpochMs: 0
        )
        let remotePayload = UserSyncPayload(
            app: "Dialbird",
            schemaVersion: 1,
            exportedAtEpochMs: 2_000,
            deviceId: "appletv-1",
            profiles: [
                SyncedProfile(id: "kids", name: "Kids Updated", avatarColor: "#34D399", isKidsProfile: true, pinHash: "", allowedGroupsJson: "[\"Kids\"]", countryFilterJson: nil, createdAtEpochMs: 100, updatedAtEpochMs: 800, deleted: false, plexHomeUserUuid: nil),
            ],
            favorites: [
                SyncedFavorite(profileId: "default", channelId: "ch-deleted", addedEpochSec: 10, sortOrder: 1, updatedAtEpochMs: 400, deleted: false),
                SyncedFavorite(profileId: "kids", channelId: "ch-kids-1", addedEpochSec: 20, sortOrder: 0, updatedAtEpochMs: 950, deleted: false),
            ],
            watchProgress: [],
            channelPrefs: [],
            groupPrefs: [],
            uxSettings: nil,
            vodWatchlist: [],
            followedProgrammes: [],
            speedTestHistory: [],
            enabledAppModules: nil,
            enabledAppModulesUpdatedAtEpochMs: 0
        )

        let merged = UserSyncRepository.Companion.shared.mergeSyncPayloads(local: localPayload, remote: remotePayload)
        XCTAssertEqual(merged.profiles.first(where: { $0.id == "kids" })?.name, "Kids Updated")
        XCTAssertEqual(merged.favorites.first(where: { $0.channelId == "ch-deleted" })?.deleted, true)
        XCTAssertTrue(merged.favorites.contains(where: { $0.profileId == "kids" && $0.channelId == "ch-kids-1" }))

        // Encrypted envelope round-trip + wrong-passphrase rejection via AppleCryptoBridge
        let samplePlain = "{\"app\":\"Dialbird\",\"schemaVersion\":1,\"deviceId\":\"appletv-test\"}"
        let passphrase = "test-sync-passphrase-123"
        let encrypted = ConfigBackupCodec.shared.encryptBackupJson(plaintextJson: samplePlain, passphrase: passphrase)
        XCTAssertFalse(encrypted.contains("appletv-test"))
        let decrypted = ConfigBackupCodec.shared.decryptBackupJson(envelopeJson: encrypted, passphrase: passphrase)
        XCTAssertEqual(decrypted, samplePlain)

        let salt = AppleCryptoBridge.shared.randomBytes(count: 16)
        let iv = AppleCryptoBridge.shared.randomBytes(count: 12)
        let keyA = try XCTUnwrap(AppleCryptoBridge.shared.pbkdf2HmacSha256(password: passphrase, salt: salt, iterations: 1000, keyBitLen: 256))
        let keyB = try XCTUnwrap(AppleCryptoBridge.shared.pbkdf2HmacSha256(password: "wrong-passphrase-999", salt: salt, iterations: 1000, keyBitLen: 256))
        let sealedSync = try XCTUnwrap(AppleCryptoBridge.shared.seal(keyBytes: keyA, iv: iv, plaintext: Data(samplePlain.utf8).toKotlinByteArray()))
        XCTAssertNil(AppleCryptoBridge.shared.open(keyBytes: keyB, iv: iv, ciphertextWithTag: sealedSync))

        // Error redaction strips URLs, passwords, and passphrases
        let redacted = AppleUserSyncBridge.redactSyncError(
            "Failed PUT https://dav.example.com/dav with secret davPassword and test-sync-passphrase-123",
            passphrase: passphrase,
            password: "davPassword"
        )
        XCTAssertFalse(redacted.contains("dav.example.com"))
        XCTAssertFalse(redacted.contains("davPassword"))
        XCTAssertFalse(redacted.contains(passphrase))
    }

    func testManualCatchupWindowResolutionAndDiagnosticsRedaction() throws {
        let nowSec: Int64 = 1_700_000_000
        let src = AppleModelBuilders.shared.makePlaylistSource(
            id: "src-cu",
            name: "Catchup Demo",
            sourceType: SourceType.xtream.name,
            classificationMode: ClassificationMode.rawProviderSmartFilter.name,
            priority: 0,
            maxConnections: 2,
            includeUnmatchedGroups: false,
            includeSportsReplayVod: false,
            userAgent: "",
            epgOffsetMinutes: 0,
            enabled: true,
            includedGroupsJson: nil
        )
        let secrets = AppleModelBuilders.shared.makeSourceSecrets(
            playlistUrl: "",
            epgUrl: "",
            xtreamBaseUrl: "https://iptv.example.com",
            xtreamBackupBaseUrl: "",
            xtreamUsername: "demoUserCu",
            xtreamPassword: "demoPassCuSecret",
            portalUrl: "",
            portalMac: "",
            portalUser: "",
            portalPassword: "",
            hdhomerunHost: "",
            dispatcharrUrl: "",
            dispatcharrProfile: "",
            dispatcharrApiUsername: "",
            dispatcharrApiPassword: "",
            dispatcharrApiToken: ""
        )
        let ch = ChannelEntity(
            channelId: "ch-cu-1",
            sourceId: "src-cu",
            streamRef: "xtream:live:4455",
            tvgId: "news.us",
            tvgIdLower: "news.us",
            tvgName: "News HD",
            title: "News HD",
            rawGroup: "News",
            bucket: "News",
            visibility: "visible",
            channelNumber: nil,
            logoUrl: "",
            callSign: "",
            network: "",
            canonicalKey: "",
            secondaryNetworkKey: "",
            fpsTier: 1,
            heightPx: 1080,
            hasCatchup: true,
            catchupType: "xc",
            catchupDays: 7,
            catchupSource: "",
            streamUserAgent: "",
            streamReferer: "",
            normBlob: "news hd",
            paddedBlob: " news hd ",
            sortOrder: 0,
            drmScheme: "",
            drmLicenseRef: "",
            tvgShiftMinutes: 0,
            catchupCorrectionMinutes: 0,
            streamHeadersRef: ""
        )

        let resolved = StreamUrlResolver.shared.resolveManualArchivePlayback(
            channel: ch,
            source: src,
            secrets: secrets,
            startEpochSec: nowSec - 3600,
            durationMinutes: 90,
            globalDefaultUserAgent: StreamUrlResolver.shared.DEFAULT_USER_AGENT,
            nowEpochSec: nowSec,
            useBackupDns: false,
            catchupOffsetMinutes: 0,
            catchupId: "",
            catchupCorrectionMinutes: nil
        )
        XCTAssertNotNil(resolved)
        XCTAssertTrue(resolved?.url.contains("iptv.example.com") == true)
        XCTAssertTrue(resolved?.url.contains("90") == true)

        // Diagnostics redaction removes host credentials from sample output
        let rawDiag = "GET https://iptv.example.com/timeshift/demoUserCu/demoPassCuSecret/90/2023-11-14:20-13/4455.ts Authorization: Bearer token123"
        let cleanDiag = PlaybackDiagnosticsClipboardFormatter.shared.scrubEndpointsAndCredentials(raw: rawDiag)
        XCTAssertFalse(cleanDiag.contains("demoUserCu"))
        XCTAssertFalse(cleanDiag.contains("demoPassCuSecret"))
        XCTAssertFalse(cleanDiag.contains("iptv.example.com"))
    }

    func testKidsProfileIsolationAndPinGate() throws {
        let pinHash = ProfileController.Companion.shared.hashPin(pin: "2468")
        XCTAssertTrue(ProfileController.Companion.shared.verifyPinHash(pin: "2468", encodedHash: pinHash))
        XCTAssertFalse(ProfileController.Companion.shared.verifyPinHash(pin: "0000", encodedHash: pinHash))

        let kidsProfile = AppleModelBuilders.shared.makeUserProfile(
            id: "prof-kids",
            name: "Little Bird",
            avatarColor: "#F472B6",
            isKidsProfile: true,
            pinHash: "",
            allowedGroupsJson: "[\"Kids\"]",
            countryFilterJson: "[\"US\"]"
        )
        let kidsChannel = ChannelEntity(
            channelId: "ch-kids",
            sourceId: "src-1",
            streamRef: "https://cdn.example.com/kids.m3u8",
            tvgId: "",
            tvgIdLower: "",
            tvgName: "",
            title: "US Cartoons HD",
            rawGroup: "Kids",
            bucket: "Kids",
            visibility: "visible",
            channelNumber: nil,
            logoUrl: "",
            callSign: "",
            network: "",
            canonicalKey: "",
            secondaryNetworkKey: "",
            fpsTier: 1,
            heightPx: 720,
            hasCatchup: false,
            catchupType: "",
            catchupDays: 0,
            catchupSource: "",
            streamUserAgent: "",
            streamReferer: "",
            normBlob: "us cartoons hd",
            paddedBlob: " us cartoons hd ",
            sortOrder: 0,
            drmScheme: "",
            drmLicenseRef: "",
            tvgShiftMinutes: 0,
            catchupCorrectionMinutes: 0,
            streamHeadersRef: ""
        )
        let sportsChannel = ChannelEntity(
            channelId: "ch-sports",
            sourceId: "src-1",
            streamRef: "https://cdn.example.com/sports.m3u8",
            tvgId: "",
            tvgIdLower: "",
            tvgName: "",
            title: "US Sports Live",
            rawGroup: "Sports",
            bucket: "Sports",
            visibility: "visible",
            channelNumber: nil,
            logoUrl: "",
            callSign: "",
            network: "",
            canonicalKey: "",
            secondaryNetworkKey: "",
            fpsTier: 1,
            heightPx: 1080,
            hasCatchup: false,
            catchupType: "",
            catchupDays: 0,
            catchupSource: "",
            streamUserAgent: "",
            streamReferer: "",
            normBlob: "us sports live",
            paddedBlob: " us sports live ",
            sortOrder: 1,
            drmScheme: "",
            drmLicenseRef: "",
            tvgShiftMinutes: 0,
            catchupCorrectionMinutes: 0,
            streamHeadersRef: ""
        )

        XCTAssertTrue(ProfileController.Companion.shared.allowsChannel(channel: kidsChannel, profile: kidsProfile, customGroup: nil, sourceType: nil))
        XCTAssertFalse(ProfileController.Companion.shared.allowsChannel(channel: sportsChannel, profile: kidsProfile, customGroup: nil, sourceType: nil))
        XCTAssertTrue(ProfileController.Companion.shared.allowsVodCategory(categoryName: "Kids", profile: kidsProfile))
        XCTAssertFalse(ProfileController.Companion.shared.allowsVodCategory(categoryName: "Action", profile: kidsProfile))
    }

    func testJellyfinMediaSegmentsWindowMatching() throws {
        let intro = JellyfinMediaSegment(id: "seg-intro", type: .intro, startMs: 10_000, endMs: 45_000)
        let commercial = JellyfinMediaSegment(id: "seg-ad", type: .commercial, startMs: 50_000, endMs: 65_000)
        let outro = JellyfinMediaSegment(id: "seg-outro", type: .outro, startMs: 120_000, endMs: 150_000)

        let playbackState = ActivePlaybackState(
            isSinglePlayerOpen: true,
            title: "Episode 1",
            subtitle: "Example Show",
            activeChannelId: "jf-ep-1",
            activeSourceId: "jellyfin",
            isLiveStream: false,
            isSeekable: true,
            isCatchupPlayback: false,
            isReplayPlayback: false,
            isPaused: false,
            isBuffering: false,
            stallDetected: false,
            errorMessage: nil,
            errorCode: .none,
            isDecoderFailure: false,
            lastFailureHttpCode: nil,
            playbackSpeed: 1.0,
            canStartOverCurrentProgram: false,
            feedOptions: [],
            activeFeedIndex: 0,
            gameId: nil,
            decodedWidth: 1920,
            decodedHeight: 1080,
            decodedFps: 24,
            decodedFpsFloat: 24.0,
            displayAspectRatio: 16.0 / 9.0,
            aspectMode: .fit,
            audioTracks: [],
            subtitleTracks: [],
            currentProgramTitle: "",
            currentProgramStartSec: 0,
            currentProgramEndSec: 0,
            nextProgramTitle: "",
            videoDecoderOverride: nil,
            isJellyfinPlayback: true,
            isJellyfinTranscoding: false,
            isIptvVodPlayback: false,
            isPlexPlayback: false,
            activePlexPlayMethod: "",
            activePlexRouteTier: "",
            activePlexAudioDecision: "",
            activePlexVideoDecision: "",
            hasNextEpisode: false,
            nextEpisodeTitle: "",
            upNextCountdownSec: 0,
            upNextIsCatchup: false,
            audioGainPercent: 100,
            activeEngineBackend: "AVPlayer",
            activeMediaSegments: [intro, commercial, outro],
            isOfflinePlayback: false,
            streamVariants: [],
            activeStreamVariantId: nil,
            adjacentEpisodes: [],
            activeEpisodeId: "",
            activeIntroDbSegments: [],
            jellyfinChapters: [],
            jellyfinTrickplay: nil
        )

        XCTAssertNil(playbackState.activeSkipSegment(positionMs: 9_999))
        XCTAssertEqual(playbackState.activeSkipSegment(positionMs: 10_000)?.id, "seg-intro")
        XCTAssertEqual(playbackState.activeSkipSegment(positionMs: 44_999)?.type, .intro)
        XCTAssertNil(playbackState.activeSkipSegment(positionMs: 45_000))
        XCTAssertNil(playbackState.activeSkipSegment(positionMs: 55_000))
        XCTAssertEqual(playbackState.activeSkipSegment(positionMs: 120_000)?.type, .outro)
        XCTAssertNil(playbackState.activeSkipSegment(positionMs: 150_000))
    }

    func testVodDownloadManagerContainmentAndMultiLocalePlurals() throws {
        let tmpDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_dl_test_\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let mgr = AppleVodDownloadManager(customDirectoryURL: tmpDir)
        XCTAssertEqual(mgr.downloadsDirPath(), tmpDir.path)
        XCTAssertThrowsError(try mgr.resolveSafeTargetURL(fileName: "../outside.mp4"))
        let safe = try mgr.resolveSafeTargetURL(fileName: "demo_movie.mp4")
        XCTAssertTrue(safe.path.hasPrefix(tmpDir.standardizedFileURL.path))
        XCTAssertFalse(mgr.deleteLocalFile(path: "/tmp/should_not_delete.mp4"))

        // Verify new Slavic & CJK CLDR plural categories
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 1, languageTag: "ru"), "one")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 3, languageTag: "ru"), "few")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 12, languageTag: "ru"), "many")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 2, languageTag: "pl"), "few")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 5, languageTag: "ja"), "other")
        XCTAssertEqual(AppleStringsBridge.cldrPluralCategory(for: 1, languageTag: "ko"), "other")
    }

    func testApplePlexSecretStoreSerializationAndRedaction() throws {
        final class InMemoryTestKeychain: NSObject, AppleKeychainStringStore {
            private var storage: [String: String] = [:]
            func getString(key: String) -> String? { storage[key] }
            func setString(key: String, value: String?) {
                if let value { storage[key] = value } else { storage.removeValue(forKey: key) }
            }
            func allKeys() -> [String] { Array(storage.keys) }
            func consumeCorruptionFlag() -> Bool { false }
        }

        XCTAssertEqual(
            ApplePlexSecretStore.accessibilityAttribute as String,
            kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly as String
        )

        let backing = InMemoryTestKeychain()
        let secretStore = ApplePlexSecretStore(keychain: backing)
        let mapping = PlexSmbPathMapping(
            serverPathPrefix: "/data/media",
            smbShare: "media",
            smbSubdir: "Library",
            id: "/data/media"
        )
        let cfg = PlexConfig(
            enabled: true,
            accountToken: "plex-acct-secret-123",
            clientIdentifier: "dialbird-apple-test-id",
            username: "plex_owner",
            email: "owner@example.com",
            serverName: "Home NAS",
            serverMachineId: "machine-xyz",
            serverAccessToken: "plex-server-secret-456",
            ownerUserUuid: "uuid-owner",
            activeHomeUserUuid: "uuid-kid",
            activeHomeUserTitle: "Kid Profile",
            homeUserTokens: ["uuid-owner": "owner-tok-111", "uuid-kid": "kid-tok-222"],
            lanBaseUrls: ["https://192-168-0-10.hash.plex.direct:32400"],
            tailscaleBaseUrls: ["http://100.64.0.10:32400"],
            wanBaseUrls: ["https://plex.example.com:32400"],
            preferredPlaybackMode: .forceDirectPlay,
            remoteMaxBitrateKbps: 15_000,
            transcodeMaxBitrateKbps: 8_000,
            allowSmbDirectPath: true,
            smbHostOverride: "192.168.0.10",
            smbUsername: "nasuser",
            smbPassword: "nas-super-secret-password",
            smbDomain: "WORKGROUP",
            smbAllowUnencryptedSmb2Fallback: true,
            smbPathMappings: [mapping],
            homeSessionLocked: false
        )

        secretStore.setPlexConfig(config: cfg)
        let restored = secretStore.getPlexConfig()
        XCTAssertTrue(restored.isConfigured)
        XCTAssertEqual(restored.accountToken, "plex-acct-secret-123")
        XCTAssertEqual(restored.homeUserTokens["uuid-kid"], "kid-tok-222")
        XCTAssertEqual(restored.smbUsername, "nasuser")
        XCTAssertEqual(restored.smbPassword, "nas-super-secret-password")
        XCTAssertEqual(restored.preferredPlaybackMode, .forceDirectPlay)
        XCTAssertEqual(restored.smbPathMappings.first?.smbShare, "media")
        XCTAssertEqual(restored.effectiveTokenForUser(userUuid: "uuid-kid", strict: false), "kid-tok-222")

        // Redaction guard: string representations must never leak tokens or SMB passwords.
        let desc = secretStore.description + " " + secretStore.debugDescription
        XCTAssertFalse(desc.contains("plex-acct-secret-123"))
        XCTAssertFalse(desc.contains("plex-server-secret-456"))
        XCTAssertFalse(desc.contains("kid-tok-222"))
        XCTAssertFalse(desc.contains("nas-super-secret-password"))

        secretStore.clearPlexConfig()
        let cleared = secretStore.getPlexConfig()
        XCTAssertFalse(cleared.isConfigured)
        XCTAssertEqual(cleared.accountToken, "")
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

        var plexCfg = ApplePlexSecretStore.emptyConfig()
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
            homeSessionLocked: false
        )
        XCTAssertEqual(
            ApplePlexSmbPathHelper.resolveLanHost(plexConfig: plexCfg, activeBaseUrl: "https://198.51.100.20:32400"),
            "10.0.0.15"
        )
    }

    func testAppleMpvOptionBuilderVoGpuNextVerifyHostAndDtsX() throws {
        let engineCfg = PlayerEngineConfig(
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
        )

        let plexDirectUrl = try XCTUnwrap(URL(string: "https://192-168-1-20.xyz.plex.direct:32400/library/parts/1/file.mkv"))
        let handheldProfile = AppleMpvOptionBuilder.build(
            url: plexDirectUrl,
            engineConfig: engineCfg,
            isHdmiOutput: false,
            isMultiView: false,
            startPositionMs: 12_500
        )
        XCTAssertEqual(handheldProfile.vo, "gpu-next")
        XCTAssertEqual(handheldProfile.widLayerKind, .metalLayer)
        XCTAssertEqual(handheldProfile.options["vo"], "gpu-next")
        XCTAssertEqual(handheldProfile.options["gpu-api"], "vulkan")
        XCTAssertEqual(handheldProfile.options["gpu-context"], "moltenvk")
        XCTAssertEqual(handheldProfile.options["hwdec"], "videotoolbox")
        XCTAssertEqual(handheldProfile.options["load-unsafe-playlists"], "no")
        XCTAssertEqual(handheldProfile.options["input-default-bindings"], "no")
        XCTAssertEqual(handheldProfile.options["target-colorspace-hint"], "yes")
        XCTAssertEqual(handheldProfile.options["sub-ass"], "yes")
        XCTAssertEqual(handheldProfile.options["ad-lavc-downmix"], "no")
        XCTAssertEqual(handheldProfile.options["audio-spdif"], "")
        XCTAssertTrue(handheldProfile.avoidsPlexDtsXFlacTrap)
        XCTAssertEqual(handheldProfile.options["demuxer-mkv-probe-start-time"], "no")
        XCTAssertEqual(handheldProfile.options["tls-verify"], "yes")
        XCTAssertEqual(handheldProfile.options["stream-lavf-o"], "verifyhost=192-168-1-20.xyz.plex.direct")
        XCTAssertNil(handheldProfile.options["avfoundation-spatialize"])
        XCTAssertEqual(handheldProfile.options["sub-color"], "0.70/0.70/0.70/1.00")
        XCTAssertEqual(handheldProfile.options["start"], "12.500")

        // HDMI output on tvOS/iOS must preserve multichannel 7.1 LPCM and configure HDR10 peak computation.
        let hdmiCfg = PlayerEngineConfig(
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
            doviProfile7Mode: .forceHdr10,
            pgsHdrBrightnessPercent: 100,
            useLibassForAss: true,
            forceTrueHdPassthrough: false,
            plexAudioPassthroughCodecs: PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
            plexSubtitlePolicy: .clientSideNeverBurn
        )
        let hdmiProfile = AppleMpvOptionBuilder.build(
            url: plexDirectUrl,
            engineConfig: hdmiCfg,
            isHdmiOutput: true,
            isMultiView: false
        )
        XCTAssertTrue(hdmiProfile.preservesHdmiMultichannel)
        XCTAssertEqual(hdmiProfile.options["vo"], "gpu-next")
        XCTAssertEqual(hdmiProfile.options["gpu-api"], "vulkan")
        XCTAssertEqual(hdmiProfile.options["gpu-context"], "moltenvk")
        XCTAssertEqual(hdmiProfile.options["audio-channels"], "7.1,5.1,stereo")
        XCTAssertEqual(hdmiProfile.options["hdr-compute-peak"], "yes")
        XCTAssertEqual(hdmiProfile.options["tone-mapping"], "auto")
        XCTAssertNil(hdmiProfile.options["sub-color"])

        // MultiView tiles also stay on Metal/gpu-next with MoltenVK.
        let mvProfile = AppleMpvOptionBuilder.build(
            url: plexDirectUrl,
            engineConfig: engineCfg,
            isHdmiOutput: false,
            isMultiView: true
        )
        XCTAssertEqual(mvProfile.vo, "gpu-next")
        XCTAssertEqual(mvProfile.widLayerKind, .metalLayer)
        XCTAssertEqual(mvProfile.options["gpu-context"], "moltenvk")

        XCTAssertEqual(
            AppleMpvOptionBuilder.audioPathSummary(channels: 8, isHdmi: true, codec: "dca"),
            "AVFoundation LPCM 7.1 (HDMI)"
        )
        XCTAssertEqual(
            AppleMpvOptionBuilder.audioPathSummary(channels: 8, isHdmi: true, codec: "eac3_joc"),
            "E-AC-3 Atmos MAT (7.1)"
        )
    }

    func testEnabledAppModulesRoutingAndOnboardingSteps() throws {
        let plexOnly = EnabledAppModules(
            iptvLive: false,
            sportsHub: false,
            dvrRecordings: false,
            iptvVod: false,
            plex: true,
            jellyfin: false,
            pinPlexRail: false
        )
        XCTAssertTrue(plexOnly.isPlexOnly)
        XCTAssertTrue(plexOnly.hasAnyVod)
        XCTAssertFalse(plexOnly.effectiveSports)
        XCTAssertFalse(plexOnly.effectiveDvr)
        XCTAssertTrue(AppleOnboardingPlanner.hasPrimaryModule(plexOnly))
        XCTAssertEqual(
            AppleOnboardingPlanner.resolveSteps(modules: plexOnly),
            [.welcomeLanguage, .modules, .plexSignIn, .ready]
        )

        // Satellite-only selection without a primary module must be rejected by onboarding planner.
        let satelliteOnly = EnabledAppModules(
            iptvLive: false,
            sportsHub: true,
            dvrRecordings: true,
            iptvVod: false,
            plex: false,
            jellyfin: false,
            pinPlexRail: false
        )
        XCTAssertFalse(AppleOnboardingPlanner.hasPrimaryModule(satelliteOnly))

        let plexNav = AppleNavPolicy.visibleSections(modules: plexOnly, showOnDemandTab: true)
        XCTAssertEqual(plexNav.map(\.section), [.home, .vodLibrary, .settings])
        XCTAssertEqual(plexNav.first(where: { $0.section == .vodLibrary })?.titleKey, "plex_label")

        let hybrid = EnabledAppModules(
            iptvLive: true,
            sportsHub: true,
            dvrRecordings: true,
            iptvVod: true,
            plex: true,
            jellyfin: false,
            pinPlexRail: true
        )
        let hybridNav = AppleNavPolicy.visibleSections(modules: hybrid, showOnDemandTab: true)
        XCTAssertTrue(hybridNav.contains(where: { $0.section == .tvGuide }))
        XCTAssertTrue(hybridNav.contains(where: { $0.section == .sports }))
        XCTAssertTrue(hybridNav.contains(where: { $0.section == .recordings }))
        XCTAssertTrue(hybridNav.contains(where: { $0.section == .multiView }))
        XCTAssertEqual(hybridNav.first(where: { $0.section == .vodLibrary })?.titleKey, "plex_label")

        let hybridNoMultiView = AppleNavPolicy.visibleSections(
            modules: hybrid,
            showOnDemandTab: true,
            isMultiViewSupported: false
        )
        XCTAssertFalse(hybridNoMultiView.contains(where: { $0.section == .multiView }))
    }

    func testAppleVodDownloadManagerPlexFilenamesMarkersAndSidecars() throws {
        let tmpDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_plex_dl_test_\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let mgr = AppleVodDownloadManager(customDirectoryURL: tmpDir)
        XCTAssertEqual(
            AppleVodDownloadManager.plexDownloadFileName(downloadId: "plex:rk100", mode: .original, containerExt: "mkv"),
            "plex:rk100_original.mkv"
        )
        XCTAssertEqual(
            AppleVodDownloadManager.plexDownloadFileName(
                downloadId: "../evil",
                mode: PlexDownloadMode.companion.fromString(raw: "TRANSCODED_1080P_8M"),
                containerExt: "mkv"
            ),
            "__evil_transcoded_1080p_8m.mp4"
        )

        let markers = [
            PlexMarker(id: 1, type: "intro", startTimeOffsetMs: 5_000, endTimeOffsetMs: 42_000, final: false),
            PlexMarker(id: 2, type: "commercial", startTimeOffsetMs: 600_000, endTimeOffsetMs: 630_000, final: false),
            PlexMarker(id: 3, type: "credits", startTimeOffsetMs: 2_400_000, endTimeOffsetMs: 2_520_000, final: true),
        ]
        let markerUrl = try mgr.savePlexMarkers(downloadId: "plex_dl_1", markers: markers)
        XCTAssertTrue(markerUrl.path.hasPrefix(tmpDir.standardizedFileURL.path))
        let loadedMarkers = mgr.loadPlexMarkers(downloadId: "plex_dl_1")
        XCTAssertEqual(loadedMarkers.count, 3)
        XCTAssertEqual(loadedMarkers[0].type, "intro")
        XCTAssertEqual(loadedMarkers[2].final, true)

        let sidecars = [
            PlexExternalSubtitle(
                streamId: 99,
                language: "English",
                languageCode: "eng",
                displayTitle: "English (SRT)",
                codec: "srt",
                url: "https://plex.example.com/sub.srt",
                isDefault: true,
                isForced: false,
                isHearingImpaired: false
            )
        ]
        _ = try mgr.savePlexSubtitleSidecarsManifest(downloadId: "plex_dl_1", sidecars: sidecars)
        let loadedSidecars = mgr.loadPlexSubtitleSidecarsManifest(downloadId: "plex_dl_1")
        XCTAssertEqual(loadedSidecars.count, 1)
        XCTAssertEqual(loadedSidecars[0].streamId, 99)
        XCTAssertEqual(loadedSidecars[0].displayTitle, "English (SRT)")
    }

    func testAppleDvrBridgeComputeCompanionTrimmedWindow() throws {
        let postTrim = ScheduledWindowTrim(
            recordingId: "rec-prev",
            startMs: 1_000_000,
            endMs: 4_000_000,
            prePaddingMinutes: 2,
            postPaddingMinutes: 0,
            trimStart: false,
            trimEnd: true
        )
        let postResult = AppleDvrBridge.computeCompanionTrimmedWindow(
            existingStartMs: 1_000_000,
            existingEndMs: 4_900_000,
            existingStatus: Recording.Companion.shared.SCHEDULED,
            trim: postTrim
        )
        XCTAssertEqual(postResult?.startMs, 1_000_000)
        XCTAssertEqual(postResult?.endMs, 4_000_000)
        XCTAssertEqual(postResult?.prePaddingMinutes, 2)
        XCTAssertEqual(postResult?.postPaddingMinutes, 0)

        let preTrim = ScheduledWindowTrim(
            recordingId: "rec-next",
            startMs: 5_000_000,
            endMs: 8_000_000,
            prePaddingMinutes: 0,
            postPaddingMinutes: 5,
            trimStart: true,
            trimEnd: false
        )
        let preResult = AppleDvrBridge.computeCompanionTrimmedWindow(
            existingStartMs: 4_700_000,
            existingEndMs: 8_000_000,
            existingStatus: Recording.Companion.shared.SCHEDULED,
            trim: preTrim
        )
        XCTAssertEqual(preResult?.startMs, 5_000_000)
        XCTAssertEqual(preResult?.endMs, 8_000_000)
        XCTAssertEqual(preResult?.prePaddingMinutes, 0)
        XCTAssertEqual(preResult?.postPaddingMinutes, 5)

        // Active recordings must never be trimmed or cancelled.
        XCTAssertNil(
            AppleDvrBridge.computeCompanionTrimmedWindow(
                existingStartMs: 1_000_000,
                existingEndMs: 4_900_000,
                existingStatus: Recording.Companion.shared.ACTIVE,
                trim: postTrim
            )
        )

        // Degenerate zero-length or unchanged trim windows must be ignored rather than deleting.
        let degenerateTrim = ScheduledWindowTrim(
            recordingId: "rec-prev",
            startMs: 1_000_000,
            endMs: 1_000_000,
            prePaddingMinutes: 0,
            postPaddingMinutes: 0,
            trimStart: false,
            trimEnd: true
        )
        XCTAssertNil(
            AppleDvrBridge.computeCompanionTrimmedWindow(
                existingStartMs: 1_000_000,
                existingEndMs: 4_900_000,
                existingStatus: Recording.Companion.shared.SCHEDULED,
                trim: degenerateTrim
            )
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

    func testAppleStreamSecuritySchemeAllowlist() throws {
        let allowed = [
            "http://192.168.1.50:8080/live/stream.ts",
            "https://192-168-1-20.xyz.plex.direct:32400/library/parts/1/file.mkv",
            "HTTPS://cdn.example.com/vod/movie.mp4",
            "smb://nas.local/media/movie.mkv",
            "file:///var/mobile/Containers/Data/Application/test/movie.mp4",
            "udp://@239.1.1.1:5000",
            "rtp://239.1.1.2:5004",
            "rtsp://camera.local:554/stream1",
            "rtmp://ingest.example.com/live/key",
            "srt://relay.example.com:9000?mode=caller"
        ]
        for raw in allowed {
            XCTAssertTrue(AppleStreamSecurity.isAllowedPlaybackURLString(raw), "Expected allowed scheme for \(raw)")
            let url = try XCTUnwrap(URL(string: raw))
            XCTAssertTrue(AppleStreamSecurity.isAllowedPlaybackURL(url), "Expected allowed URL for \(raw)")
        }

        let blocked = [
            "",
            "   ",
            "/relative/path/without/scheme.ts",
            "lua://require('os').execute('id')",
            "memory://#EXTM3U",
            "app://internal/action",
            "avfilter://lavfi=testsrc",
            "javascript:alert(1)",
            "edl://http://example.com/a.ts",
            "mf://*.png",
            "fd://0",
            "data:text/plain;base64,SGVsbG8=",
            "https://example.com/stream.ts\r\nX-Injected: 1",
            "https://example.com/stream.ts\nEvil: true"
        ]
        for raw in blocked {
            XCTAssertFalse(AppleStreamSecurity.isAllowedPlaybackURLString(raw), "Expected blocked URL for \(raw)")
        }
    }

    func testAppleOriginBoundRedirectHeaderStrippingAndUpstreamAuth() throws {
        let initialUrl = try XCTUnwrap(URL(string: "https://media.example.com/library/parts/1/file.mkv"))
        let sameOriginDefaultPortUrl = try XCTUnwrap(URL(string: "https://MEDIA.EXAMPLE.COM.:443/cdn/segment1.ts"))
        let crossHostUrl = try XCTUnwrap(URL(string: "https://cdn.other-domain.net/cdn/segment1.ts"))
        let crossPortUrl = try XCTUnwrap(URL(string: "https://media.example.com:32400/cdn/segment1.ts"))
        let crossSchemeUrl = try XCTUnwrap(URL(string: "http://media.example.com/cdn/segment1.ts"))

        XCTAssertTrue(AppleStreamSecurity.isSameOrigin(initialUrl, sameOriginDefaultPortUrl))
        XCTAssertFalse(AppleStreamSecurity.isSameOrigin(initialUrl, crossHostUrl))
        XCTAssertFalse(AppleStreamSecurity.isSameOrigin(initialUrl, crossPortUrl))
        XCTAssertFalse(AppleStreamSecurity.isSameOrigin(initialUrl, crossSchemeUrl))

        let httpUrl = try XCTUnwrap(URL(string: "http://iptv.local/live/1.ts"))
        let httpDefaultPortUrl = try XCTUnwrap(URL(string: "http://iptv.local:80/live/2.ts"))
        XCTAssertTrue(AppleStreamSecurity.isSameOrigin(httpUrl, httpDefaultPortUrl))

        let initialOrigin = try XCTUnwrap(AppleStreamSecurity.NormalizedOrigin(url: initialUrl))
        let headers: [String: String] = [
            "Authorization": "Bearer super-secret-jwt",
            "X-Plex-Token": "plex-secret-token",
            "X-Emby-Token": "emby-secret-token",
            "X-Custom-Auth": "custom-secret-value",
            "User-Agent": "Dialbird/3.5.4"
        ]
        let customAuthSet: Set<String> = ["X-Custom-Auth"]

        // Auth headers attach ONLY when target matches initial origin.
        let sameOriginReq = AppleStreamSecurity.buildUpstreamRequest(
            targetUrl: sameOriginDefaultPortUrl,
            initialOrigin: initialOrigin,
            initialHeaders: headers,
            customAuthHeaderNames: customAuthSet,
            rangeHeader: "bytes=0-1023"
        )
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "Authorization"), "Bearer super-secret-jwt")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "X-Plex-Token"), "plex-secret-token")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "X-Emby-Token"), "emby-secret-token")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "X-Custom-Auth"), "custom-secret-value")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "User-Agent"), "Dialbird/3.5.4")
        XCTAssertEqual(sameOriginReq.value(forHTTPHeaderField: "Range"), "bytes=0-1023")

        let crossOriginUpstreamReq = AppleStreamSecurity.buildUpstreamRequest(
            targetUrl: crossHostUrl,
            initialOrigin: initialOrigin,
            initialHeaders: headers,
            customAuthHeaderNames: customAuthSet
        )
        XCTAssertNil(crossOriginUpstreamReq.value(forHTTPHeaderField: "Authorization"))
        XCTAssertNil(crossOriginUpstreamReq.value(forHTTPHeaderField: "X-Plex-Token"))
        XCTAssertNil(crossOriginUpstreamReq.value(forHTTPHeaderField: "X-Emby-Token"))
        XCTAssertNil(crossOriginUpstreamReq.value(forHTTPHeaderField: "X-Custom-Auth"))
        XCTAssertEqual(crossOriginUpstreamReq.value(forHTTPHeaderField: "User-Agent"), "Dialbird/3.5.4")

        // Exercise URLSessionTaskDelegate redirect handler directly.
        let delegate = AppleOriginBoundRedirectDelegate()
        let task = URLSession.shared.dataTask(with: sameOriginReq)
        defer { task.cancel() }
        delegate.registerTaskPolicy(
            taskIdentifier: task.taskIdentifier,
            initialOrigin: initialOrigin,
            customAuthHeaderNames: customAuthSet
        )

        let redirectResponse = try XCTUnwrap(
            HTTPURLResponse(url: initialUrl, statusCode: 302, httpVersion: "HTTP/1.1", headerFields: nil)
        )

        // 1. Same-origin redirect preserves all credentials.
        var sameRedirectReq = URLRequest(url: sameOriginDefaultPortUrl)
        for (k, v) in headers { sameRedirectReq.setValue(v, forHTTPHeaderField: k) }
        let sameExp = expectation(description: "Same-origin redirect")
        var sameResult: URLRequest?
        delegate.urlSession(
            URLSession.shared,
            task: task,
            willPerformHTTPRedirection: redirectResponse,
            newRequest: sameRedirectReq
        ) { req in
            sameResult = req
            sameExp.fulfill()
        }
        wait(for: [sameExp], timeout: 2.0)
        XCTAssertEqual(sameResult?.value(forHTTPHeaderField: "Authorization"), "Bearer super-secret-jwt")
        XCTAssertEqual(sameResult?.value(forHTTPHeaderField: "X-Plex-Token"), "plex-secret-token")
        XCTAssertEqual(sameResult?.value(forHTTPHeaderField: "X-Emby-Token"), "emby-secret-token")
        XCTAssertEqual(sameResult?.value(forHTTPHeaderField: "X-Custom-Auth"), "custom-secret-value")

        // 2. Cross-origin redirects (host, port, scheme) strip all auth headers while keeping User-Agent.
        for target in [crossHostUrl, crossPortUrl, crossSchemeUrl] {
            var crossRedirectReq = URLRequest(url: target)
            for (k, v) in headers { crossRedirectReq.setValue(v, forHTTPHeaderField: k) }
            let crossExp = expectation(description: "Cross-origin redirect \(target.absoluteString)")
            var crossResult: URLRequest?
            delegate.urlSession(
                URLSession.shared,
                task: task,
                willPerformHTTPRedirection: redirectResponse,
                newRequest: crossRedirectReq
            ) { req in
                crossResult = req
                crossExp.fulfill()
            }
            wait(for: [crossExp], timeout: 2.0)
            XCTAssertNotNil(crossResult)
            XCTAssertNil(crossResult?.value(forHTTPHeaderField: "Authorization"))
            XCTAssertNil(crossResult?.value(forHTTPHeaderField: "X-Plex-Token"))
            XCTAssertNil(crossResult?.value(forHTTPHeaderField: "X-Emby-Token"))
            XCTAssertNil(crossResult?.value(forHTTPHeaderField: "X-Custom-Auth"))
            XCTAssertEqual(crossResult?.value(forHTTPHeaderField: "User-Agent"), "Dialbird/3.5.4")
        }

        // 3. Redirect to non-HTTP(S) scheme is rejected outright.
        let unsafeRedirectReq = URLRequest(url: try XCTUnwrap(URL(string: "file:///etc/passwd")))
        let unsafeExp = expectation(description: "Unsafe redirect scheme blocked")
        var unsafeResult: URLRequest? = unsafeRedirectReq
        delegate.urlSession(
            URLSession.shared,
            task: task,
            willPerformHTTPRedirection: redirectResponse,
            newRequest: unsafeRedirectReq
        ) { req in
            unsafeResult = req
            unsafeExp.fulfill()
        }
        wait(for: [unsafeExp], timeout: 2.0)
        XCTAssertNil(unsafeResult)
    }

    func testAppleMpvLifecycleCoordinatorSerializedTeardownAndDrain() throws {
        let coordinator = AppleMpvLifecycleCoordinator(labelSuffix: "test.\(UUID().uuidString)")
        let fakeHandle = try XCTUnwrap(OpaquePointer(bitPattern: 0x1001))
        let fakeRenderCtx = try XCTUnwrap(OpaquePointer(bitPattern: 0x2002))

        let eventsLock = NSLock()
        var events: [String] = []
        let record: (String) -> Void = { label in
            eventsLock.lock()
            events.append(label)
            eventsLock.unlock()
        }

        let inFlightStarted = DispatchSemaphore(value: 0)
        let releaseInFlight = DispatchSemaphore(value: 0)
        let eventLoopStarted = DispatchSemaphore(value: 0)
        let allowEventLoopExit = DispatchSemaphore(value: 0)

        let gen = coordinator.attach(
            resources: AppleMpvLifecycleCoordinator.AttachedResources(
                handle: fakeHandle,
                renderContext: fakeRenderCtx,
                wakeupHandle: { _ in
                    record("wakeup")
                    allowEventLoopExit.signal()
                },
                freeRenderContext: { ctx in
                    XCTAssertEqual(ctx, fakeRenderCtx)
                    record("free_render_context")
                },
                destroyHandle: { handle in
                    XCTAssertEqual(handle, fakeHandle)
                    record("terminate_destroy")
                }
            )
        )
        XCTAssertTrue(coordinator.isActive)

        coordinator.runEventLoop(generation: gen) { handle, shouldContinue in
            XCTAssertEqual(handle, fakeHandle)
            record("event_loop_start")
            eventLoopStarted.signal()
            _ = allowEventLoopExit.wait(timeout: .now() + 2.0)
            while shouldContinue() {
                Thread.sleep(forTimeInterval: 0.005)
            }
            record("event_loop_exit")
        }
        XCTAssertEqual(eventLoopStarted.wait(timeout: .now() + 2.0), .success)

        // Hold an in-flight render/property callback open while teardown begins.
        let renderFinished = expectation(description: "In-flight render callback completes before teardown")
        DispatchQueue.global(qos: .userInitiated).async {
            let ran = coordinator.withActiveRenderContext { ctx -> Bool in
                XCTAssertEqual(ctx, fakeRenderCtx)
                record("render_callback_start")
                inFlightStarted.signal()
                _ = releaseInFlight.wait(timeout: .now() + 2.0)
                record("render_callback_end")
                return true
            }
            XCTAssertEqual(ran, true)
            renderFinished.fulfill()
        }
        XCTAssertEqual(inFlightStarted.wait(timeout: .now() + 2.0), .success)

        let teardownCompleted = expectation(description: "Serialized teardown waits for drain and finishes in order")
        DispatchQueue.global(qos: .userInitiated).async {
            coordinator.teardown(waitForCompletion: true)
            teardownCompleted.fulfill()
        }

        // Wait briefly for state to flip to tearingDown, then verify new property/command accesses are rejected.
        let deadline = Date().addingTimeInterval(2.0)
        while coordinator.currentState == .active && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.005)
        }
        XCTAssertNotEqual(coordinator.currentState, .active)
        let postTeardownAccess = coordinator.withActiveHandle { _ in 123 }
        XCTAssertNil(postTeardownAccess)
        let postTeardownRender = coordinator.withActiveRenderContext { _ in 456 }
        XCTAssertNil(postTeardownRender)

        // Unblock the in-flight render callback; teardown must now drain event loop -> free_render_context -> terminate_destroy.
        releaseInFlight.signal()
        wait(for: [renderFinished, teardownCompleted], timeout: 3.0)
        XCTAssertEqual(coordinator.currentState, .idle)

        // Second teardown must be an idempotent no-op (never double-frees).
        coordinator.teardown(waitForCompletion: true)

        eventsLock.lock()
        let snapshot = events
        eventsLock.unlock()

        let renderEndIdx = try XCTUnwrap(snapshot.firstIndex(of: "render_callback_end"))
        let loopExitIdx = try XCTUnwrap(snapshot.firstIndex(of: "event_loop_exit"))
        let freeCtxIdx = try XCTUnwrap(snapshot.firstIndex(of: "free_render_context"))
        let destroyIdx = try XCTUnwrap(snapshot.firstIndex(of: "terminate_destroy"))

        XCTAssertLessThan(renderEndIdx, freeCtxIdx)
        XCTAssertLessThan(loopExitIdx, freeCtxIdx)
        XCTAssertLessThan(freeCtxIdx, destroyIdx)
        XCTAssertEqual(snapshot.filter { $0 == "free_render_context" }.count, 1)
        XCTAssertEqual(snapshot.filter { $0 == "terminate_destroy" }.count, 1)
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

    func testWave7MpvCacheSubUseMarginsPerTitleOffsetAndTsFmp4Parity() throws {
        let cfg = PlayerEngineConfig(
            liveBufferProfile: .large,
            audioOutputMode: .auto,
            videoDecoderMode: .hardware,
            abrPolicy: .autoAbr,
            tunneledPlayback: false,
            stereoDownmix: false,
            afrMode: .seamlessOnly,
            audioSyncOffsetMs: 0,
            multiViewTileCount: 1,
            liveBackBufferMs: 0,
            liveTimeshiftSec: 90,
            broadcastLoudnessMode: .off,
            audioGainPercent: 100,
            playbackEnginePreference: .auto,
            doviProfile7Mode: DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"),
            pgsHdrBrightnessPercent: 70,
            useLibassForAss: true,
            forceTrueHdPassthrough: false,
            plexAudioPassthroughCodecs: PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
            plexSubtitlePolicy: .clientSideNeverBurn
        )
        let tsUrl = try XCTUnwrap(URL(string: "https://cdn.example.com/live/channel1.ts?format=fmp4"))
        XCTAssertTrue(AppleMpvOptionBuilder.isTsOrFmp4Stream(url: tsUrl))
        XCTAssertEqual(
            ApplePlayerSlotHandle.resolveBackendName(forUrlString: tsUrl.absoluteString, preference: .auto, hasLibmpv: true),
            "libmpv"
        )

        let profile = AppleMpvOptionBuilder.build(
            url: tsUrl,
            engineConfig: cfg,
            isHdmiOutput: false,
            isMultiView: false,
            subUseMargins: true
        )
        XCTAssertEqual(profile.options["sub-use-margins"], "yes")
        XCTAssertEqual(profile.options["cache"], "yes")
        XCTAssertEqual(profile.options["cache-secs"], "90")
        XCTAssertEqual(profile.options["demuxer-lavf-analyzeduration"], "1.2")
        XCTAssertEqual(profile.options["demuxer-lavf-probesize"], "1048576")
        XCTAssertNotNil(profile.options["demuxer-max-back-bytes"])

        let engine = ApplePlaybackEngine()
        engine.setSubUseMargins(true)
        XCTAssertTrue(engine.subUseMargins)
        engine.setPerTitleSubtitleOffsetMs(1500, titleScope: "movie:a")
        XCTAssertEqual(engine.effectiveSubtitleOffsetMs(forTitleScope: "movie:a"), 1500)
        engine.setPerTitleSubtitleOffsetMs(0, titleScope: "movie:b")
        XCTAssertEqual(engine.effectiveSubtitleOffsetMs(forTitleScope: "movie:a"), 1500)
        XCTAssertEqual(engine.effectiveSubtitleOffsetMs(forTitleScope: "movie:b"), 0)
    }

    func testWave7StreamFormatClassifierAndPremiumFormatBadges() {
        let dvAtmosImax = AppleStreamFormatClassifier.classify(
            colormatrix: "dolbyvision",
            primaries: "bt.2020",
            gamma: "smpte2084",
            videoCodec: "hevc dvhe.07.06",
            audioCodec: "truehd",
            audioCodecDesc: "TrueHD Atmos",
            audioTrackTitle: "English Dolby Atmos",
            audioChannels: 8,
            mediaTitle: "Dune (IMAX Enhanced)",
            aspectRatio: 1.90,
            width: 3840,
            height: 2160,
            fps: 23.976,
            doviConversionMode: "CONVERT_TO_8_1",
            revision: 1
        )
        XCTAssertEqual(dvAtmosImax.hdrFormat, "Dolby Vision")
        XCTAssertEqual(dvAtmosImax.dolbyVisionProfile, 7)
        XCTAssertEqual(dvAtmosImax.videoFriendlyLabel, "Dolby Vision P7\u{2192}8.1")
        XCTAssertEqual(dvAtmosImax.audioFriendlyLabel, "Dolby Atmos (TrueHD)")
        XCTAssertTrue(dvAtmosImax.badgePills.contains("4K"))
        XCTAssertTrue(dvAtmosImax.badgePills.contains("Dolby Atmos"))

        let dtsImax = AppleStreamFormatClassifier.classify(
            gamma: "smpte2084",
            videoCodec: "hevc",
            audioCodec: "dtsx-p2",
            audioCodecDesc: "DTS:X P2",
            audioChannels: 8,
            mediaTitle: "Guardians IMAX",
            aspectRatio: 1.90,
            width: 3840,
            height: 2160,
            fps: 23.976,
            revision: 2
        )
        XCTAssertTrue(dtsImax.isImaxEnhanced)
        XCTAssertTrue(dtsImax.badgePills.contains("IMAX Enhanced"))
        XCTAssertTrue(dtsImax.badgePills.contains("HDR10"))
    }

    func testWave7TopShelfSportsGatingAndDeepLinks() throws {
        let suite = "group.com.dialbird.test.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }

        let sampleGames = [
            TopShelfSportsEntry(
                gameId: "nba_1",
                title: "BOS vs LAL",
                leagueLabel: "NBA",
                statusDetail: "Q4 2:10",
                channelId: "espn:hd",
                artworkUrl: nil
            )
        ]

        TopShelfSportsStore.sync(sportsEnabled: true, parentalRestricted: false, games: sampleGames, suiteName: suite)
        let loaded = try XCTUnwrap(TopShelfSportsStore.load(from: defaults))
        XCTAssertTrue(loaded.sportsEnabled)
        XCTAssertEqual(loaded.liveGames.count, 1)

        // Disabling sports module or enabling parental restrictions wipes Top Shelf sports entries.
        TopShelfSportsStore.sync(sportsEnabled: false, parentalRestricted: false, games: sampleGames, suiteName: suite)
        let gatedOff = try XCTUnwrap(TopShelfSportsStore.load(from: defaults))
        XCTAssertFalse(gatedOff.sportsEnabled)
        XCTAssertTrue(gatedOff.liveGames.isEmpty)

        let sportUrl = try XCTUnwrap(TopShelfDeepLink.sportsGameDeepLinkUrl(gameId: "nba_1", channelId: "espn:hd"))
        XCTAssertTrue(sportUrl.absoluteString.hasPrefix("dialbird://channel/"))
        XCTAssertTrue(sportUrl.absoluteString.contains("gameId=nba_1"))
    }

    func testPlexHomeSessionLockRoundTripAndArtworkEpochPurge() throws {
        let base = ApplePlexSecretStore.emptyConfig()
        XCTAssertFalse(base.homeSessionLocked)
        let locked = PlexConfig(
            enabled: true,
            accountToken: "plex-acct",
            clientIdentifier: "cid-1",
            username: "owner",
            email: "owner@example.com",
            serverName: "HomePlex",
            serverMachineId: "srv-1",
            serverAccessToken: "srv-tok",
            ownerUserUuid: "owner-uuid",
            activeHomeUserUuid: "",
            activeHomeUserTitle: "",
            homeUserTokens: ["owner-uuid": "tok-owner"],
            lanBaseUrls: ["https://plex.lan:32400"],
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
            homeSessionLocked: true
        )
        let encoded = try XCTUnwrap(ApplePlexSecretStore.encodePlexConfig(locked))
        let decoded = try XCTUnwrap(ApplePlexSecretStore.decodePlexConfig(encoded))
        XCTAssertTrue(decoded.homeSessionLocked)
        XCTAssertEqual(decoded.effectiveTokenForUser(userUuid: nil, strict: true), "")
        XCTAssertEqual(decoded.effectiveTokenForUser(userUuid: "owner-uuid", strict: true), "tok-owner")

        // Legacy serialized PlexConfig JSON without homeSessionLocked defaults safely to false.
        let legacyEncoded = encoded.replacingOccurrences(of: "\"homeSessionLocked\":true,", with: "")
            .replacingOccurrences(of: ",\"homeSessionLocked\":true", with: "")
        let legacyDecoded = try XCTUnwrap(ApplePlexSecretStore.decodePlexConfig(legacyEncoded))
        XCTAssertFalse(legacyDecoded.homeSessionLocked)

        defer { ApplePlexArtworkAuthStore.shared.clearAndPurgeCache() }
        ApplePlexArtworkAuthStore.shared.clearAndPurgeCache()
        ApplePlexArtworkAuthStore.shared.update(baseUrl: "https://plex.lan:32400", token: "tok-a")
        let epoch1 = ApplePlexArtworkAuthStore.shared.currentEpoch
        let thumbUrl = try XCTUnwrap(URL(string: "https://plex.lan:32400/library/metadata/1/thumb"))
        let hdr = try XCTUnwrap(ApplePlexArtworkAuthStore.shared.tokenHeader(for: thumbUrl))
        XCTAssertEqual(hdr.token, "tok-a")
        XCTAssertEqual(hdr.epoch, epoch1)

        ApplePlexArtworkAuthStore.shared.clearAndPurgeCache()
        XCTAssertGreaterThan(ApplePlexArtworkAuthStore.shared.currentEpoch, epoch1)
        XCTAssertNil(ApplePlexArtworkAuthStore.shared.tokenHeader(for: thumbUrl))
    }

    func testCountryFilterConfigEncodeParsePreservesModeAndIncludeUntagged() throws {
        let cfg = CountryFilterConfig(
            allowedCountries: Set(["US", "CA"]),
            includeUntagged: false,
            mode: .excludeSelected
        )
        let raw = try XCTUnwrap(ProfileController.Companion.shared.encodeCountryFilter(filter: cfg))
        let parsed = try XCTUnwrap(ProfileController.Companion.shared.parseCountryFilter(rawJson: raw))
        XCTAssertEqual(parsed.allowedCountries, Set(["US", "CA"]))
        XCTAssertFalse(parsed.includeUntagged)
        XCTAssertEqual(parsed.mode, .excludeSelected)
    }

    func testKeychainErrorCompanionSchedulePayloadAndTrimPaddingPreservation() throws {
        XCTAssertTrue(
            AppleKeychainError.unexpectedStatus(operation: "write", status: -25300)
                .localizedDescription
                .contains("-25300")
        )
        XCTAssertFalse(AppleKeychainError.stringEncodingFailed.localizedDescription.isEmpty)

        let rec = Recording(
            id: "rec-new",
            channelId: "ch1",
            sourceId: "src1",
            channelTitle: "News",
            groupKey: "grp1",
            feedKey: "feed1",
            title: "Evening News",
            startMs: 1_000_000,
            endMs: 2_000_000,
            status: Recording.Companion.shared.SCHEDULED,
            detail: "",
            safDocumentUri: nil,
            prePaddingMinutes: 2,
            postPaddingMinutes: 5,
            detailCode: nil,
            smbRelativePath: nil,
            adMarkersJson: nil,
            failoverCount: 0,
            originDevice: "iPhone",
            smbTargetId: nil
        )
        let trim = ScheduledWindowTrim(
            recordingId: "rec-prev",
            startMs: 900_000,
            endMs: 1_800_000,
            prePaddingMinutes: 2,
            postPaddingMinutes: 0,
            trimStart: false,
            trimEnd: true
        )
        let trims = AppleDvrBridge.makeTrimPayloads([trim])
        XCTAssertEqual(trims.count, 1)
        XCTAssertEqual(trims.first?.recordingId, "rec-prev")
        XCTAssertEqual(trims.first?.trimStart, false)
        XCTAssertEqual(trims.first?.trimEnd, true)

        let payload = LanDvrCompanionClient.makeSchedulePayload(
            item: rec,
            applyPadding: false,
            trims: trims,
            originDevice: "iPhone"
        )
        let encoded = try JSONEncoder().encode(payload)
        let decoded = try JSONDecoder().decode(CompanionSchedulePayload.self, from: encoded)
        XCTAssertFalse(decoded.applyPadding)
        XCTAssertEqual(decoded.trims, trims)
        XCTAssertEqual(decoded.groupKey, "grp1")
        XCTAssertEqual(decoded.feedKey, "feed1")

        // Untrimmed start boundary preserves existing pre-padding minutes.
        let window = try XCTUnwrap(
            AppleDvrBridge.computeCompanionTrimmedWindow(
                existingStartMs: 500_000,
                existingEndMs: 1_900_000,
                existingPrePaddingMinutes: 5,
                existingPostPaddingMinutes: 15,
                existingStatus: Recording.Companion.shared.SCHEDULED,
                trim: trim
            )
        )
        XCTAssertEqual(window.startMs, 500_000)
        XCTAssertEqual(window.endMs, 1_800_000)
        XCTAssertEqual(window.prePaddingMinutes, 5)
        XCTAssertEqual(window.postPaddingMinutes, 0)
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

    func testLocalTransportProxyTargetEncodingAndHlsPlaylistRewrite() throws {
        let target = try XCTUnwrap(URL(string: "https://cdn.example.com/live/sub/master.m3u8?token=abc"))
        let encoded = AppleOriginBoundAuthProxy.encodeProxyTarget(target)
        let decoded = try XCTUnwrap(AppleOriginBoundAuthProxy.decodeProxyTarget(encoded))
        XCTAssertEqual(decoded.absoluteString, target.absoluteString)

        let playlistUrl = try XCTUnwrap(URL(string: "https://origin.example.com/hls/live.m3u8"))
        let playlist = """
        #EXTM3U
        #EXT-X-KEY:METHOD=AES-128,URI="keys/stream.key"
        seg1.ts
        https://cdn.example.org/hls/seg2.ts
        http://127.0.0.1:8080/internal.ts
        file:///etc/passwd
        """
        let rewritten = AppleOriginBoundAuthProxy.rewriteHlsPlaylist(playlist, playlistUrl: playlistUrl) { resolved in
            URL(string: "http://127.0.0.1:50000/sec/route/u/\(AppleOriginBoundAuthProxy.encodeProxyTarget(resolved))/item")
        }
        XCTAssertTrue(rewritten.contains(#"URI="http://127.0.0.1:50000/sec/route/u/"#))
        XCTAssertTrue(rewritten.contains("http://127.0.0.1:50000/sec/route/u/\(AppleOriginBoundAuthProxy.encodeProxyTarget(URL(string: "https://origin.example.com/hls/seg1.ts")!))/item"))
        XCTAssertTrue(rewritten.contains("http://127.0.0.1:50000/sec/route/u/\(AppleOriginBoundAuthProxy.encodeProxyTarget(URL(string: "https://cdn.example.org/hls/seg2.ts")!))/item"))
        XCTAssertFalse(rewritten.contains("127.0.0.1:8080"))
        XCTAssertFalse(rewritten.contains("/etc/passwd"))
        XCTAssertTrue(rewritten.contains("#EXT-X-COMMENT:blocked-unsafe-uri"))
    }

    func testVodTransportGateEpgOffsetClampAvGainAndGuideProgramFilter() throws {
        // D56: Unmetered LAN download gate fails closed on expensive/constrained/cellular paths.
        XCTAssertTrue(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: true, usesWifiOrEthernet: true, isExpensive: false, isConstrained: false))
        XCTAssertFalse(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: false, usesWifiOrEthernet: true, isExpensive: false, isConstrained: false))
        XCTAssertFalse(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: true, usesWifiOrEthernet: false, isExpensive: false, isConstrained: false))
        XCTAssertFalse(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: true, usesWifiOrEthernet: true, isExpensive: true, isConstrained: false))
        XCTAssertFalse(AppleVodDownloadManager.evaluateUnmeteredLanTransport(isSatisfied: true, usesWifiOrEthernet: true, isExpensive: false, isConstrained: true))

        // D60: Single AVPlayer gain stage without stacked AVAudioMix.
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 0.5, audioGainPercent: 100), 0.5, accuracy: 0.001)
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 0.5, audioGainPercent: 200), 1.0, accuracy: 0.001)
        XCTAssertEqual(ApplePlayerSlotHandle.computeAvPlayerVolume(baseVolume: 0.0, audioGainPercent: 200), 0.0, accuracy: 0.001)

        // D55: Large integer EPG offset clamps cleanly instead of overflowing Int32.
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("9999999999"), 720)
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("-9999999999"), -720)
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("90"), 90)
        XCTAssertEqual(SourcesManagerSheet.parseClampedEpgOffsetMinutes("not-a-number"), 0)

        // D51: Guide filter eligibility honors customGroup override and catchup/favorite toggles.
        let ch = ChannelEntity(
            channelId: "ch-sports-custom",
            sourceId: "src-1",
            streamRef: "xtream:live:1",
            tvgId: "sp.us",
            tvgIdLower: "sp.us",
            tvgName: "Channel 1",
            title: "Channel 1",
            rawGroup: "General",
            bucket: "General",
            visibility: "visible",
            channelNumber: nil,
            logoUrl: "",
            callSign: "",
            network: "",
            canonicalKey: "",
            secondaryNetworkKey: "",
            fpsTier: 1,
            heightPx: 1080,
            hasCatchup: true,
            catchupType: "xc",
            catchupDays: 7,
            catchupSource: "",
            streamUserAgent: "",
            streamReferer: "",
            normBlob: "",
            paddedBlob: " ",
            sortOrder: 0,
            drmScheme: "",
            drmLicenseRef: "",
            tvgShiftMinutes: 0,
            catchupCorrectionMinutes: 0,
            streamHeadersRef: ""
        )
        let pref = ChannelPrefEntity(
            channelId: ch.channelId,
            hidden: false,
            customEpgTvgId: "",
            epgOffsetMinutes: 0,
            preferredVideoDecoder: "AUTO",
            preferredAudioMode: "AUTO",
            audioOffsetMs: 0,
            customSortOrder: 0,
            customTitle: "My Sports Feed",
            customGroup: "Sports",
            backupChannelId: nil,
            preferredEngine: "AUTO",
            audioGainPercent: 100
        )
        XCTAssertTrue(
            LiveGuideView.isChannelEligibleForGuideFilters(
                ch,
                activeSection: .tvGuide,
                favoriteChannelIds: Set([ch.channelId]),
                tvGuideFavoritesOnly: true,
                tvGuideReplaysOnly: true,
                selectedBucket: "Sports",
                channelPrefs: [ch.channelId: pref]
            )
        )
        XCTAssertFalse(
            LiveGuideView.isChannelEligibleForGuideFilters(
                ch,
                activeSection: .tvGuide,
                favoriteChannelIds: Set<String>(),
                tvGuideFavoritesOnly: true,
                tvGuideReplaysOnly: false,
                selectedBucket: "Sports",
                channelPrefs: [ch.channelId: pref]
            )
        )
    }

    func testBundledLicensesChunkingAndRecordingMediaSourceDetection() throws {
        let inventoryJson = #"{"notices":["Apache-2.0.txt","THIRD-PARTY-NOTICES.txt","LGPL-2.1.txt"]}"#
        let orderedFiles = LicensesSheet.resolvedLicenseFileNames(inventoryJson: inventoryJson)
        XCTAssertEqual(
            orderedFiles,
            ["THIRD-PARTY-NOTICES.txt", "NATIVE-SOURCE-OFFER.txt", "Apache-2.0.txt", "LGPL-2.1.txt"]
        )
        let fallbackFiles = LicensesSheet.resolvedLicenseFileNames(inventoryJson: "invalid-json")
        XCTAssertEqual(fallbackFiles.first, "THIRD-PARTY-NOTICES.txt")
        XCTAssertTrue(fallbackFiles.contains("LGPL-3.0-GPL-reference.txt"))

        let sampleLines = (1...45).map { idx in
            idx % 10 == 0 ? "" : "License line \(idx) with copyright and attribution clause."
        }
        let sampleText = sampleLines.joined(separator: "\r\n")
        let chunks = LicensesSheet.chunkLicenseText(sampleText, maxLinesPerChunk: 12, maxCharsPerChunk: 600)
        XCTAssertGreaterThan(chunks.count, 3)
        for chunk in chunks {
            XCTAssertLessThanOrEqual(chunk.components(separatedBy: "\n").count, 12)
            XCTAssertLessThanOrEqual(chunk.count, 600)
        }
        let expectedNonBlank = sampleLines.filter { !$0.isEmpty }
        let actualNonBlank = chunks
            .flatMap { $0.components(separatedBy: "\n") }
            .filter { !$0.trimmingCharacters(in: .whitespaces).isEmpty }
        XCTAssertEqual(actualNonBlank, expectedNonBlank)

        let entries = LicensesSheet.loadBundledLicenseEntries { asset in
            switch asset {
            case "Licenses/APPLE-NATIVE-INVENTORY.json":
                return inventoryJson
            case "Licenses/THIRD-PARTY-NOTICES.txt":
                return "AMSMB2 (MIT/LGPL)\n\nMPVKit (LGPL)"
            case "Licenses/Apache-2.0.txt":
                return sampleText
            default:
                return ""
            }
        }
        XCTAssertEqual(entries.map(\.file), ["THIRD-PARTY-NOTICES.txt", "Apache-2.0.txt"])
        XCTAssertGreaterThan(entries[1].chunks.count, 1)

        func makeRecording(
            safDocumentUri: String? = nil,
            smbRelativePath: String? = nil,
            originDevice: String? = "iPhone"
        ) -> Recording {
            Recording(
                id: "rec-1",
                channelId: "ch-1",
                sourceId: "src-1",
                channelTitle: "News",
                groupKey: "grp",
                feedKey: "feed",
                title: "Tonight",
                startMs: 1_000,
                endMs: 2_000,
                status: Recording.Companion.shared.COMPLETE,
                detail: "",
                safDocumentUri: safDocumentUri,
                prePaddingMinutes: 0,
                postPaddingMinutes: 0,
                detailCode: nil,
                smbRelativePath: smbRelativePath,
                adMarkersJson: nil,
                failoverCount: 0,
                originDevice: originDevice,
                smbTargetId: nil
            )
        }

        XCTAssertFalse(RecordingsView.hasPlayableMediaSource(makeRecording(), hasPairedCompanion: false))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(makeRecording(safDocumentUri: "file:///recordings/a.ts"), hasPairedCompanion: false))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(makeRecording(smbRelativePath: "DialbirdDVR/a.ts"), hasPairedCompanion: false))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(makeRecording(originDevice: "Windows Companion"), hasPairedCompanion: false))
        XCTAssertTrue(RecordingsView.hasPlayableMediaSource(makeRecording(), hasPairedCompanion: true))
        XCTAssertTrue(
            RecordingsView.hasPlayableMediaSource(
                makeRecording(),
                hasPairedCompanion: true,
                isCompanionReplayLocked: false
            )
        )
        XCTAssertFalse(
            RecordingsView.hasPlayableMediaSource(
                makeRecording(),
                hasPairedCompanion: true,
                isCompanionReplayLocked: true
            )
        )
        XCTAssertFalse(
            RecordingsView.hasPlayableMediaSource(
                makeRecording(originDevice: "Windows Companion"),
                hasPairedCompanion: true,
                isCompanionReplayLocked: true
            )
        )
        XCTAssertTrue(
            RecordingsView.hasPlayableMediaSource(
                makeRecording(smbRelativePath: "DialbirdDVR/a.ts"),
                hasPairedCompanion: true,
                isCompanionReplayLocked: true
            )
        )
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
        let firstLoopUrl = try XCTUnwrap(client.playbackLoopbackUrl(recordingId: "rec-42", partIndex: 0))
        XCTAssertTrue(RecordingsView.isCompanionLoopbackUrl(firstLoopUrl))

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
            smbTargetId: nil
        )
        XCTAssertTrue(bridge.isChasePlayReady(item: activeCompanionRec))
        XCTAssertFalse(bridge.resolvePlaybackUris(item: activeCompanionRec).isEmpty)

        replayLocked = true
        XCTAssertFalse(bridge.isChasePlayReady(item: activeCompanionRec))
        XCTAssertTrue(bridge.resolvePlaybackUris(item: activeCompanionRec).isEmpty)

        client.revokeLoopbackStreams()
        let secondLoopUrl = try XCTUnwrap(client.playbackLoopbackUrl(recordingId: "rec-42", partIndex: 0))
        XCTAssertNotEqual(firstLoopUrl, secondLoopUrl)
    }

    func testMultiViewBudgetMaxTilesForLayout() {
        let fourTileBudget = MultiViewBudget(
            sourceConnectionSum: 4,
            deviceDecoderCap: 4,
            maxConcurrentTiles: 4,
            isMultiViewSupported: true,
            allowedLayouts: ["2-split", "2x2", "1+3"],
            accountBySource: [:]
        )
        XCTAssertEqual(fourTileBudget.maxTilesForLayout(layout: "TWO_SIDE_BY_SIDE"), 2)
        XCTAssertEqual(fourTileBudget.maxTilesForLayout(layout: "PIP"), 2)
        XCTAssertEqual(fourTileBudget.maxTilesForLayout(layout: "2x2"), 4)
    }

    func testAppleStringsBridgeRuntimeLocaleSwitchingAndPlurals() throws {
        XCTAssertEqual(DialbirdLocales.supported.count, 18)
        XCTAssertEqual(DialbirdLocales.normalizedTag("zh-CN"), "zh-Hans")
        XCTAssertEqual(DialbirdLocales.normalizedTag("zh"), "zh-Hans")
        XCTAssertEqual(DialbirdLocales.normalizedTag("pt"), "pt-BR")
        XCTAssertEqual(DialbirdLocales.normalizedTag("es_MX"), "es")
        XCTAssertEqual(DialbirdLocales.displayLabel(for: "", systemDefaultLabel: "System Default"), "System Default")
        XCTAssertEqual(DialbirdLocales.displayLabel(for: "fr", systemDefaultLabel: "System Default"), "Français")

        let loctable: [String: [String: Any]] = [
            "en": [
                "nav_tv_guide": "TV Guide",
                "sources": [
                    "NSStringLocalizedFormatKey": "%#@count@",
                    "count": [
                        "one": "%1$lld source",
                        "other": "%1$lld sources"
                    ]
                ],
                "onboarding_source_channels": [
                    "variations": [
                        "plural": [
                            "one": ["stringUnit": ["value": "%1$@ · %2$lld channel"]],
                            "other": ["stringUnit": ["value": "%1$@ · %2$lld channels"]]
                        ]
                    ]
                ]
            ],
            "es": [
                "nav_tv_guide": "Guía de TV",
                "sources": [
                    "one": "%1$lld fuente",
                    "other": "%1$lld fuentes"
                ]
            ],
            "ru": [
                "nav_tv_guide": "Телепрограмма",
                "sources": [
                    "one": "%1$lld источник",
                    "few": "%1$lld источника",
                    "many": "%1$lld источников",
                    "other": "%1$lld источника"
                ]
            ],
            "ar": [
                "nav_tv_guide": "دليل التلفزيون",
                "sources": [
                    "zero": "لا توجد مصادر",
                    "one": "مصدر واحد",
                    "two": "مصدران",
                    "few": "%1$lld مصادر",
                    "many": "%1$lld مصدراً",
                    "other": "%1$lld مصدر"
                ]
            ]
        ]

        let bridge = AppleStringsBridge(loctableOverride: loctable)

        bridge.setLanguageTag("en")
        XCTAssertEqual(bridge.currentLanguageTag, "en")
        XCTAssertEqual(bridge.string(forKey: "nav_tv_guide"), "TV Guide")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 1), "1 source")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 5), "5 sources")
        XCTAssertEqual(bridge.pluralString(forKey: "onboarding_source_channels", count: 1, args: ["Home"]), "Home · 1 channel")
        XCTAssertEqual(bridge.pluralString(forKey: "onboarding_source_channels", count: 8, args: ["Home"]), "Home · 8 channels")

        // Instant runtime switch to Spanish without .lproj bundles.
        bridge.setLanguageTag("es")
        XCTAssertEqual(bridge.currentLanguageTag, "es")
        XCTAssertEqual(bridge.string(forKey: "nav_tv_guide"), "Guía de TV")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 1), "1 fuente")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 4), "4 fuentes")

        // Russian CLDR one / few / many plural rules.
        bridge.setLanguageTag("ru")
        XCTAssertEqual(bridge.string(forKey: "nav_tv_guide"), "Телепрограмма")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 1), "1 источник")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 3), "3 источника")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 12), "12 источников")

        // Arabic CLDR zero / one / two / few / many plural rules.
        bridge.setLanguageTag("ar")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 0), "لا توجد مصادر")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 1), "مصدر واحد")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 2), "مصدران")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 5), "5 مصادر")
        XCTAssertEqual(bridge.pluralString(forKey: "sources", count: 15), "15 مصدراً")

        // Reset back to system default cleanly.
        bridge.setLanguageTag("")
        XCTAssertEqual(bridge.currentLanguageTag, "")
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
                smbTargetId: nil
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

    func testApplePlaybackEngineDecoderOverrideAndOpenGenerationHelpers() throws {
        // Clearing a per-stream override (override == nil) must restore the configured defaultMode (including .software).
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: nil, defaultMode: .software),
            .software
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: nil, defaultMode: .hardware),
            .hardware
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: nil, defaultMode: nil),
            .hardware
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: .software, defaultMode: .hardware),
            .software
        )
        XCTAssertEqual(
            ApplePlayerSlotHandle.effectiveVideoDecoderMode(override: .hardware, defaultMode: .software),
            .hardware
        )

        let engine = ApplePlaybackEngine()
        let rawSlot = engine.acquireSlot(slotId: 0)
        defer { engine.releaseSlot(slotId: 0) }
        let slot = try XCTUnwrap(rawSlot as? ApplePlayerSlotHandle)

        // Initial idle state reports inactive backends and monotonic openGeneration across stop() calls.
        XCTAssertFalse(engine.isMpvBackendActive(slotId: 0))
        XCTAssertFalse(engine.isPictureInPictureActive(slotId: 0))

        let gen0 = slot.currentOpenGeneration()
        slot.stop()
        let gen1 = slot.currentOpenGeneration()
        slot.stop()
        let gen2 = slot.currentOpenGeneration()
        XCTAssertGreaterThan(gen1, gen0)
        XCTAssertGreaterThan(gen2, gen1)

        // Setting/clearing per-slot decoder override and volume must execute safely without crashing on idle slots.
        slot.setVideoDecoderOverride(mode: .software)
        slot.setVideoDecoderOverride(mode: nil)
        engine.setSlotVolume(0.45, slotId: 0)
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
}
