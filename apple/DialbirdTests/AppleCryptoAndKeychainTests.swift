import XCTest
import Security
import DialbirdCore
@testable import Dialbird

final class AppleCryptoAndKeychainTests: XCTestCase {

    override func setUp() {
        super.setUp()
        AppleCryptoBridge.shared.register()
        AppleSmbClient.shared.register()
        ApplePinnedHttpBridge.shared.register(provider: ApplePinnedHttpProvider.shared)
    }


    func testBulkKotlinByteArrayDataInteropRoundTrip() {
        // 0-byte payload
        let empty = Data()
        let emptyK = empty.toKotlinByteArray()
        XCTAssertEqual(emptyK.size, 0)
        XCTAssertEqual(Data(kotlinByteArray: emptyK), empty)

        // 1-byte payload
        let one = Data([0xAB])
        let oneK = one.toKotlinByteArray()
        XCTAssertEqual(oneK.size, 1)
        XCTAssertEqual(Data(kotlinByteArray: oneK), one)

        // 2 MiB payload exercising bulk native memcpy path (O5)
        let largeSize = 2 * 1024 * 1024
        var large = Data(count: largeSize)
        large.withUnsafeMutableBytes { raw in
            guard let ptr = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            for i in 0..<largeSize {
                ptr[i] = UInt8(truncatingIfNeeded: (i &* 31) ^ (i >> 7))
            }
        }
        let largeK = large.toKotlinByteArray()
        XCTAssertEqual(Int(largeK.size), largeSize)
        XCTAssertEqual(Data(kotlinByteArray: largeK), large)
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
        let keyB64 = Data(kotlinByteArray: AppleCryptoBridge.shared.randomBytes(count: 32)).base64EncodedString()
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
            enabledAppModulesUpdatedAtEpochMs: 0,
            speedTestClearedAtEpochMs: 100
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
            enabledAppModulesUpdatedAtEpochMs: 0,
            speedTestClearedAtEpochMs: 200
        )

        let merged = UserSyncRepository.Companion.shared.mergeSyncPayloads(local: localPayload, remote: remotePayload)
        XCTAssertEqual(merged.speedTestClearedAtEpochMs, 200)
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

    func testApplePlexSecretStoreSerializationAndRedaction() throws {
        final class InMemoryTestKeychain: NSObject, AppleKeychainStringStore {
            private var storage: [String: String] = [:]
            func readCredential(key: String) -> AppleCredentialRead {
                AppleCredentialRead(value: storage[key], failed: false)
            }
            func updateCredential(key: String, value: String?) -> Bool {
                setString(key: key, value: value)
                return true
            }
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
            homeSessionLocked: false,
            verifiedSingleUnprotectedOwnerUuid: ""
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
            homeSessionLocked: true,
            verifiedSingleUnprotectedOwnerUuid: ""
        )
        let encoded = try XCTUnwrap(ApplePlexSecretStore.encodePlexConfig(locked))
        let decoded = try XCTUnwrap(ApplePlexSecretStore.decodePlexConfig(encoded))
        XCTAssertTrue(decoded.homeSessionLocked)
        XCTAssertEqual(decoded.effectiveTokenForUser(userUuid: nil, strict: true), "")
        // Locked Plex Home sessions fail closed even for the owner UUID until unlocked.
        XCTAssertEqual(decoded.effectiveTokenForUser(userUuid: "owner-uuid", strict: true), "")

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

    func testAppleCryptoBridgeAesGcmWithAadRoundTripAndFailClosed() throws {
        let keyBytes = AppleCryptoBridge.shared.randomBytes(count: 32)
        let ivBytes = AppleCryptoBridge.shared.randomBytes(count: 12)
        let plaintext = Data("dialbird-apple-v2-aad-secret".utf8).toKotlinByteArray()
        let aad = Data("source:42|field:xtreamPassword".utf8).toKotlinByteArray()
        let wrongAad = Data("source:99|field:xtreamPassword".utf8).toKotlinByteArray()
        let emptyAad = KotlinByteArray(size: 0)

        let sealedWithAad = try XCTUnwrap(
            AppleCryptoBridge.shared.sealWithAad(
                keyBytes: keyBytes,
                iv: ivBytes,
                plaintext: plaintext,
                aad: aad
            )
        )
        XCTAssertGreaterThan(sealedWithAad.size, 16)

        // Matching AAD decrypts cleanly via native CryptoKit AES-256-GCM.
        let opened = try XCTUnwrap(
            AppleCryptoBridge.shared.openWithAad(
                keyBytes: keyBytes,
                iv: ivBytes,
                ciphertextWithTag: sealedWithAad,
                aad: aad
            )
        )
        XCTAssertEqual(String(data: Data(kotlinByteArray: opened), encoding: .utf8), "dialbird-apple-v2-aad-secret")

        // Mismatched or missing AAD must fail closed.
        XCTAssertNil(
            AppleCryptoBridge.shared.openWithAad(
                keyBytes: keyBytes,
                iv: ivBytes,
                ciphertextWithTag: sealedWithAad,
                aad: wrongAad
            )
        )
        XCTAssertNil(
            AppleCryptoBridge.shared.openWithAad(
                keyBytes: keyBytes,
                iv: ivBytes,
                ciphertextWithTag: sealedWithAad,
                aad: emptyAad
            )
        )
        XCTAssertNil(
            AppleCryptoBridge.shared.open(
                keyBytes: keyBytes,
                iv: ivBytes,
                ciphertextWithTag: sealedWithAad
            )
        )

        // Invalid key sizes (16B/24B) and invalid IV sizes (8B/16B) must fail closed on AAD paths too.
        let badKey16 = AppleCryptoBridge.shared.randomBytes(count: 16)
        let badKey24 = AppleCryptoBridge.shared.randomBytes(count: 24)
        let badIv8 = AppleCryptoBridge.shared.randomBytes(count: 8)
        let badIv16 = AppleCryptoBridge.shared.randomBytes(count: 16)
        XCTAssertNil(AppleCryptoBridge.shared.sealWithAad(keyBytes: badKey16, iv: ivBytes, plaintext: plaintext, aad: aad))
        XCTAssertNil(AppleCryptoBridge.shared.openWithAad(keyBytes: badKey16, iv: ivBytes, ciphertextWithTag: sealedWithAad, aad: aad))
        XCTAssertNil(AppleCryptoBridge.shared.sealWithAad(keyBytes: badKey24, iv: ivBytes, plaintext: plaintext, aad: aad))
        XCTAssertNil(AppleCryptoBridge.shared.openWithAad(keyBytes: badKey24, iv: ivBytes, ciphertextWithTag: sealedWithAad, aad: aad))
        XCTAssertNil(AppleCryptoBridge.shared.sealWithAad(keyBytes: keyBytes, iv: badIv8, plaintext: plaintext, aad: aad))
        XCTAssertNil(AppleCryptoBridge.shared.openWithAad(keyBytes: keyBytes, iv: badIv8, ciphertextWithTag: sealedWithAad, aad: aad))
        XCTAssertNil(AppleCryptoBridge.shared.sealWithAad(keyBytes: keyBytes, iv: badIv16, plaintext: plaintext, aad: aad))
        XCTAssertNil(AppleCryptoBridge.shared.openWithAad(keyBytes: keyBytes, iv: badIv16, ciphertextWithTag: sealedWithAad, aad: aad))

        // Verify KMP StreamFieldCipher v2 AAD envelopes interoperate end-to-end with registered AppleCryptoBridge.
        let keyB64 = Data(kotlinByteArray: AppleCryptoBridge.shared.randomBytes(count: 32)).base64EncodedString()
        let cipher = StreamFieldCipher(encodedKey: keyB64)
        let v2Sealed = cipher.seal(value: "https://provider.example/secret.m3u8", aad: aad)
        XCTAssertTrue(v2Sealed.hasPrefix(StreamFieldCipher.Companion.shared.PREFIX_V2))
        let v2Opened = try cipher.open(value: v2Sealed, aad: aad)
        XCTAssertEqual(v2Opened, "https://provider.example/secret.m3u8")
        XCTAssertThrowsError(try cipher.open(value: v2Sealed, aad: wrongAad))
        XCTAssertThrowsError(try cipher.open(value: v2Sealed, aad: emptyAad))
    }

    func testApplePlexSecretStorePreservesCorruptJsonBlobAgainstSilentWipe() throws {
        final class RecordingTestKeychain: NSObject, AppleKeychainStringStore {
            var storage: [String: String] = [:]
            var writeCount = 0
            func readCredential(key: String) -> AppleCredentialRead {
                AppleCredentialRead(value: storage[key], failed: false)
            }
            func updateCredential(key: String, value: String?) -> Bool {
                setString(key: key, value: value)
                return true
            }
            func getString(key: String) -> String? { storage[key] }
            func setString(key: String, value: String?) {
                writeCount += 1
                if let value { storage[key] = value } else { storage.removeValue(forKey: key) }
            }
            func allKeys() -> [String] { Array(storage.keys) }
            func consumeCorruptionFlag() -> Bool { false }
        }

        let backing = RecordingTestKeychain()
        let corruptPayload = "{not-valid-json-plex-secret-token-xyz"
        backing.storage[ApplePlexSecretStore.storageKey] = corruptPayload

        let secretStore = ApplePlexSecretStore(keychain: backing)
        let loaded = secretStore.getPlexConfig()
        XCTAssertFalse(loaded.isConfigured)
        XCTAssertTrue(secretStore.hasPreservedReadOrDecodeFailure)
        let errMsg = try XCTUnwrap(secretStore.lastPlexKeychainError())
        XCTAssertTrue(errMsg.contains("Corrupt Plex config JSON"))
        XCTAssertFalse(errMsg.contains("plex-secret-token-xyz"), "Error diagnostics must not leak raw Keychain payload")
        XCTAssertEqual(backing.storage[ApplePlexSecretStore.storageKey], corruptPayload)

        // A subsequent unconfigured setPlexConfig must NOT silently wipe the preserved corrupt Keychain item.
        secretStore.setPlexConfig(config: ApplePlexSecretStore.emptyConfig())
        XCTAssertEqual(backing.writeCount, 0)
        XCTAssertEqual(backing.storage[ApplePlexSecretStore.storageKey], corruptPayload)
        XCTAssertTrue(secretStore.hasPreservedReadOrDecodeFailure)

        // Explicit clearPlexConfig removes the item and resets failure state.
        secretStore.clearPlexConfig()
        XCTAssertNil(backing.storage[ApplePlexSecretStore.storageKey])
        XCTAssertFalse(secretStore.hasPreservedReadOrDecodeFailure)
        XCTAssertNil(secretStore.lastPlexKeychainError())

        // Verify AppleKeychainStore.readStringResult distinguishes errSecItemNotFound from stored items.
        let kc = AppleKeychainStore(service: "com.dialbird.test.readresult.\(UUID().uuidString)")
        let testKey = "read_result_key"
        defer { try? kc.deleteValue(forKey: testKey) }
        XCTAssertEqual(kc.readStringResult(forKey: testKey), .notFound)
        try kc.writeString("stored-token-value", forKey: testKey)
        XCTAssertEqual(kc.readStringResult(forKey: testKey), .found("stored-token-value"))
        try kc.deleteValue(forKey: testKey)
        XCTAssertEqual(kc.readStringResult(forKey: testKey), .notFound)
    }
}
