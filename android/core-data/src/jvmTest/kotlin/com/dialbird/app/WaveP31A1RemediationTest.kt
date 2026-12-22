package com.dialbird.app

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.LanOnboardingI18n
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.SyncedChannelPref
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncPayload
import com.dialbird.app.data.config.UserSyncRepository
import com.dialbird.app.data.config.UserSyncTombstoneState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.ingest.XtreamClient
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.net.DesktopCaBundleExporter
import com.dialbird.app.data.net.DesktopSystemTrust
import kotlinx.coroutines.runBlocking
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

class WaveP31A1RemediationTest {

    // ==================== M06: Windows Disallowed Store via Win32 CryptoAPI ====================

    @Test
    fun m06_loadWindowsDisallowedThumbprintsSucceedsOnWindows() {
        assumeTrue("Windows-only test", DesktopSystemTrust.isWindowsOs())
        val disallowed = checkNotNull(DesktopSystemTrust.tryLoadWindowsDisallowedThumbprints()) { "Disallowed store enumeration failed" }
        val hex64 = Regex("^[0-9a-f]{64}$")
        for (thumb in disallowed) {
            assertTrue("Expected 64-char lowercase hex SHA-256 thumbprint, got: $thumb", hex64.matches(thumb))
        }
    }

    // ==================== M132: Linux secret-tool Headless Fallback ====================

    @Test
    fun m132_linuxSecretToolHeadlessDbusErrorFallsBackTo0600KeyFile() {
        val dir = Files.createTempDirectory("dialbird-m132-headless").toFile()
        try {
            val fallbackKey = File(dir, "vault.key")
            val runner = object : DesktopCredentialStore.VaultCommandRunner {
                override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult =
                    DesktopCredentialStore.VaultCommandResult(
                        exitCode = 1,
                        stdout = "",
                        stderr = "The name org.freedesktop.secrets was not provided by any .service files",
                    )
            }
            val provider = DesktopCredentialStore.LinuxSecretToolKeyProvider(
                fallbackKeyFile = fallbackKey,
                commandRunner = runner,
                keychainAccount = "test-account",
            )
            assertTrue(provider.lookupKey() is DesktopCredentialStore.VaultKeyLookupResult.ToolUnavailable)
            val created = provider.createKeyOnFirstUse()
            assertEquals(32, created.size)
            assertTrue(fallbackKey.exists())
            if (Files.getFileStore(fallbackKey.toPath()).supportsFileAttributeView("posix")) {
                assertEquals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(fallbackKey.toPath()))
            }
            val readBack = provider.readExistingKey()
            assertNotNull(readBack)
            assertTrue(created.contentEquals(readBack))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun m132_linuxSecretToolTimeoutStillFailsClosed() {
        val dir = Files.createTempDirectory("dialbird-m132-timeout").toFile()
        try {
            val fallbackKey = File(dir, "vault.key")
            val runner = object : DesktopCredentialStore.VaultCommandRunner {
                override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult =
                    DesktopCredentialStore.VaultCommandResult(
                        exitCode = -1,
                        stdout = "",
                        stderr = "",
                        timedOut = true,
                    )
            }
            val provider = DesktopCredentialStore.LinuxSecretToolKeyProvider(
                fallbackKeyFile = fallbackKey,
                commandRunner = runner,
                keychainAccount = "test-account",
            )
            assertTrue(provider.lookupKey() is DesktopCredentialStore.VaultKeyLookupResult.Failure)
            var threw = false
            try {
                provider.createKeyOnFirstUse()
            } catch (_: IllegalStateException) {
                threw = true
            }
            assertTrue("Timeout must fail closed", threw)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun m132_migrationKeepsFallbackKeyUntilReadBackMatches() {
        val dir = Files.createTempDirectory("dialbird-m132-migrate").toFile()
        try {
            val fallbackKey = File(dir, "vault.key")
            val existing = ByteArray(32) { (it + 7).toByte() }
            fallbackKey.writeText(Base64.getEncoder().encodeToString(existing))

            // 1) Store succeeds, but read-back still returns NotFound -> fallback key must NOT be deleted.
            val unverifiedRunner = object : DesktopCredentialStore.VaultCommandRunner {
                override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult =
                    if ("store" in cmd) {
                        DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = "", stderr = "")
                    } else {
                        DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "")
                    }
            }
            val unverifiedProvider = DesktopCredentialStore.LinuxSecretToolKeyProvider(
                fallbackKeyFile = fallbackKey,
                commandRunner = unverifiedRunner,
                keychainAccount = "test-account",
            )
            val key1 = unverifiedProvider.readExistingKey()
            assertNotNull(key1)
            assertTrue(existing.contentEquals(key1))
            assertTrue("Fallback key must be kept when read-back fails", fallbackKey.exists())

            // 2) Store succeeds AND subsequent lookup returns the exact key -> fallback key is wiped.
            var storedValue: String? = null
            val verifiedRunner = object : DesktopCredentialStore.VaultCommandRunner {
                override fun run(cmd: List<String>, stdinText: String?): DesktopCredentialStore.VaultCommandResult =
                    if ("store" in cmd) {
                        storedValue = stdinText
                        DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = "", stderr = "")
                    } else if (storedValue != null) {
                        DesktopCredentialStore.VaultCommandResult(exitCode = 0, stdout = storedValue!!, stderr = "")
                    } else {
                        DesktopCredentialStore.VaultCommandResult(exitCode = 1, stdout = "", stderr = "")
                    }
            }
            val verifiedProvider = DesktopCredentialStore.LinuxSecretToolKeyProvider(
                fallbackKeyFile = fallbackKey,
                commandRunner = verifiedRunner,
                keychainAccount = "test-account",
            )
            val key2 = verifiedProvider.readExistingKey()
            assertNotNull(key2)
            assertTrue(existing.contentEquals(key2))
            assertFalse("Fallback key must be deleted once Secret Service read-back succeeds", fallbackKey.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ==================== M10 & P18: Xtream is_adult + Broadened Regex + ParentRules Memoization ====================

    @Test
    fun m10_xtreamParsesIsAdultForLiveVodSeriesAndSkipsInReplays() {
        val liveJson = """[{"stream_id":101,"name":"Benign Title","category_id":"1","is_adult":"1"},{"stream_id":102,"name":"Kids Cartoon","category_id":"1","is_adult":"0"}]"""
        val liveOut = ArrayList<MappedChannelCandidate>()
        XtreamClient.parseLiveStreamsStreaming(Buffer().writeUtf8(liveJson), mapOf("1" to "General")) { liveOut.add(it) }
        assertEquals(2, liveOut.size)
        assertTrue(liveOut[0].isAdult)
        assertFalse(liveOut[1].isAdult)

        val vodJson = """[{"stream_id":201,"name":"Late Movie","category_id":"2","is_adult":1},{"stream_id":202,"name":"Family Film","category_id":"2","is_adult":0}]"""
        val vodPage = XtreamClient.parseVodStreams(Buffer().writeUtf8(vodJson), "src1", "2", "Cinema")
        assertEquals(2, vodPage.items.size)
        assertTrue(vodPage.items[0].isAdult)
        assertFalse(vodPage.items[1].isAdult)

        val seriesJson = """[{"series_id":301,"name":"Late Series","category_id":"3","is_adult":"1"}]"""
        val seriesPage = XtreamClient.parseSeriesList(Buffer().writeUtf8(seriesJson), "src1", "3", "Shows")
        assertEquals(1, seriesPage.items.size)
        assertTrue(seriesPage.items[0].isAdult)

        val replayJson = """[{"stream_id":401,"name":"NFL Replay 2026","is_adult":"1","container_extension":"mp4"}]"""
        val replays = ArrayList<SportsReplayEntity>()
        XtreamClient.parseReplayVodStreams(Buffer().writeUtf8(replayJson), "src1", "Sports Replays", replays, HashSet())
        assertTrue("Adult-flagged VOD must never enter sports replays", replays.isEmpty())
    }

    @Test
    fun m10_and_p18_parentRulesEnforcesIsAdultBroadRegexAndMemoizedLookups() {
        val rules = ParentRules(
            enabled = true,
            unlocked = false,
            channels = setOf("ch-direct", "feed:lin:ESPN"),
            groups = setOf("  Late Night  "),
            blockAdult = true,
        )
        val adultFlagged = ChannelEntity(
            channelId = "ch-1",
            sourceId = "s1",
            streamRef = "xtream:live:101.ts",
            title = "Channel 99",
            rawGroup = "General",
            bucket = "General",
            isAdult = true,
        )
        val benign = ChannelEntity(
            channelId = "ch-2",
            sourceId = "s1",
            streamRef = "xtream:live:102.ts",
            title = "Channel 100",
            rawGroup = "General",
            bucket = "General",
            isAdult = false,
        )
        val feedBlocked = benign.copy(channelId = "ch-3", canonicalKey = "lin:ESPN")
        val groupBlocked = benign.copy(channelId = "ch-4", bucket = "late night")

        assertFalse(rules.allows(adultFlagged))
        assertTrue(rules.allows(benign))
        assertFalse(rules.allows(feedBlocked))
        assertFalse(rules.allows(groupBlocked))
        // Repeated calls exercise memoized adultGroupCache.
        assertTrue(rules.allows(benign))

        assertFalse(ParentalGate.allowsVodItem("Movies", rules, isAdult = true))
        assertTrue(ParentalGate.allowsVodItem("Movies", rules, isAdult = false))

        // Broadened ADULT_CATEGORY_RE matches multilingual adult & bare +18 without false positives.
        assertTrue(ParentalGate.isAdultCategory("ADULTOS +18"))
        assertTrue(ParentalGate.isAdultCategory("Pour adultes"))
        assertTrue(ParentalGate.isAdultCategory("Adulti"))
        assertTrue(ParentalGate.isAdultCategory("+18"))
        assertTrue(ParentalGate.isAdultCategory("VIP +18"))
        assertFalse(ParentalGate.isAdultCategory("Family Movies"))
        assertFalse(ParentalGate.isAdultCategory("Fox 18"))
        assertFalse(ParentalGate.isAdultCategory("2+18"))
        assertFalse(ParentalGate.isAdultCategory("+180"))
    }

    // ==================== M20, M21, M22, M65, M66: User Sync Data Integrity ====================

    private fun newInMemoryDb(): DialbirdDatabase =
        Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()

    @Test
    fun m20_freshDeviceStamps1LOnFirstSyncWhileExplicitModuleChangeWins() = runBlocking {
        val db = newInMemoryDb()
        try {
            val prefs = InMemoryPreferencesStore()
            val freshModules = EnabledAppModules(iptvLive = true, plex = false, jellyfin = false, dvrRecordings = true, iptvVod = false)
            ModuleGatingPolicy.persistModules(prefs, freshModules, configured = true)

            var clock = 1_750_000_000_000L
            val repo = UserSyncRepository(
                db = db,
                prefs = prefs,
                secretProvider = InMemorySecretStore(),
                nowMs = { clock },
            )
            // First sync on fresh device -> must stamp 1L, NOT clock!
            val firstPayload = repo.exportLocalPayload(deviceId = "new-tv", exportedAtMs = clock)
            assertEquals(1L, firstPayload.enabledAppModulesUpdatedAtEpochMs)

            // Remote household has Plex enabled with older real timestamp -> remote wins!
            val remotePayload = UserSyncPayload(
                exportedAtEpochMs = clock - 10_000L,
                deviceId = "living-room",
                enabledAppModules = EnabledAppModules(iptvLive = true, plex = true, jellyfin = true, dvrRecordings = true, iptvVod = true),
                enabledAppModulesUpdatedAtEpochMs = clock - 20_000L,
            )
            val merged = UserSyncRepository.mergeSyncPayloads(firstPayload, remotePayload)
            assertEquals(true, merged.enabledAppModules?.plex)

            // Explicit user change via recordModulesChanged stamps a real monotonic timestamp and beats remote.
            clock += 5_000L
            val userChanged = EnabledAppModules(iptvLive = true, plex = false, jellyfin = true, dvrRecordings = true, iptvVod = false)
            ModuleGatingPolicy.persistModules(prefs, userChanged, configured = true)
            repo.recordModulesChanged(userChanged, timestampMs = clock)
            val secondPayload = repo.exportLocalPayload(deviceId = "new-tv", exportedAtMs = clock + 100L)
            assertEquals(clock, secondPayload.enabledAppModulesUpdatedAtEpochMs)
            val merged2 = UserSyncRepository.mergeSyncPayloads(secondPayload, remotePayload)
            assertEquals(false, merged2.enabledAppModules?.plex)
        } finally {
            db.close()
        }
    }

    @Test
    fun m21_untouchedDefaultRowAndOverlengthTitleDoNotClobberRemoteChannelPref() = runBlocking {
        val db = newInMemoryDb()
        try {
            val prefs = InMemoryPreferencesStore()
            val repo = UserSyncRepository(db = db, prefs = prefs, secretProvider = InMemorySecretStore())
            // Case A: leftover default row without timestamp in local DB.
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-default"))
            // Case B: over-length title stored locally before sync.
            db.channelPrefDao().upsert(ChannelPrefEntity(channelId = "ch-long", customTitle = "X".repeat(120)))

            val snapTs = 1_750_000_000_000L
            val preSyncLocal = repo.exportLocalPayload(deviceId = "dev-a", exportedAtMs = snapTs)
            val merged = UserSyncPayload(
                exportedAtEpochMs = snapTs + 1_000L,
                deviceId = "dev-b",
                channelPrefs = listOf(
                    SyncedChannelPref(channelId = "ch-default", customTitle = "Remote Name", updatedAtEpochMs = snapTs + 500L),
                    SyncedChannelPref(channelId = "ch-long", customTitle = "Remote Short", updatedAtEpochMs = snapTs + 500L),
                ),
            )
            repo.applyMergedPayload(merged, preSyncLocal = preSyncLocal, snapshotTimestampMs = snapTs)

            assertEquals("Remote Name", db.channelPrefDao().getById("ch-default")?.customTitle)
            assertEquals("Remote Short", db.channelPrefDao().getById("ch-long")?.customTitle)
        } finally {
            db.close()
        }
    }

    @Test
    fun m22_unsyncedBulkGroupPrefsAndOldTombstonesSurviveUntilUpload() {
        val now = 1_800_000_000_000L
        val oldUnsyncedTs = now - (120L * 24L * 60L * 60L * 1000L) // 120 days ago (> 90d TTL)
        val groupMap = (1..700).associate { "group-$it" to (now - 10_000L + it) }
        val state = UserSyncTombstoneState(
            groupPrefUpdatedAt = groupMap,
            profileTombstones = mapOf("deleted-prof" to oldUnsyncedTs),
            lastSuccessfulUploadEpochMs = 0L,
        )

        // While sync is configured and never uploaded, all 700 group prefs and the 120d-old tombstone survive.
        val protected = UserSyncRepository.sanitizeTombstones(state, nowEpochMs = now, protectUnsynced = true)
        assertEquals(700, protected.groupPrefUpdatedAt.size)
        assertTrue("deleted-prof" in protected.profileTombstones)

        // After a successful upload at `now`, synced entries revert to normal cap (500) and 90d TTL.
        val uploaded = protected.copy(lastSuccessfulUploadEpochMs = now)
        val pruned = UserSyncRepository.sanitizeTombstones(uploaded, nowEpochMs = now, protectUnsynced = true)
        assertEquals(UserSyncRepository.MAX_GROUP_PREF_TIMESTAMPS, pruned.groupPrefUpdatedAt.size)
        assertFalse("deleted-prof" in pruned.profileTombstones)
    }

    @Test
    fun m65_monotonicTimestampsBeatFastClockRemoteEntries() = runBlocking {
        val db = newInMemoryDb()
        try {
            val prefs = InMemoryPreferencesStore()
            val localNow = 1_750_000_000_000L
            val futureTs = localNow + 3L * 3_600_000L // +3h fast clock on another box
            val repo = UserSyncRepository(
                db = db,
                prefs = prefs,
                secretProvider = InMemorySecretStore(),
                nowMs = { localNow },
            )
            // Seed known future timestamp as received from a fast-clock remote device.
            repo.saveTombstones(
                UserSyncTombstoneState(
                    favoriteUpdatedAt = mapOf("default\u0000ch-1" to futureTs),
                    channelPrefUpdatedAt = mapOf("ch-1" to futureTs),
                ),
            )
            // Local device un-favorites and deletes channel pref using its slower wall clock.
            repo.recordFavoriteChange("default", "ch-1", deleted = true, timestampMs = localNow)
            repo.recordChannelPrefDeleted("ch-1", timestampMs = localNow)

            val after = repo.loadTombstones()
            assertEquals(futureTs + 1L, after.favoriteTombstones["default\u0000ch-1"])
            assertEquals(futureTs + 1L, after.channelPrefTombstones["ch-1"])
        } finally {
            db.close()
        }
    }

    @Test
    fun m66_compactSyncJsonAndGzipEnvelopeHandle5000ChannelPrefsAndRejectFutureVersion() {
        val prefs = (1..5_000).map { i ->
            SyncedChannelPref(
                channelId = "ch-id-number-$i",
                customSortOrder = i,
                updatedAtEpochMs = 1_750_000_000_000L + i,
            )
        }
        val payload = UserSyncPayload(
            exportedAtEpochMs = 1_750_000_000_000L,
            deviceId = "tv-1",
            channelPrefs = prefs,
        )
        val compactJson = UserSyncRepository.syncPayloadJson.encodeToString(UserSyncPayload.serializer(), payload)
        assertTrue("app must always be emitted", "\"app\":\"Dialbird\"" in compactJson)
        assertTrue("schemaVersion must always be emitted", "\"schemaVersion\":3" in compactJson)
        assertFalse("default hidden=false should be omitted", "\"hidden\":false" in compactJson)

        val envelope = ConfigBackupCodec.encryptCompressedBackupJson(compactJson, "strong-passphrase-123")
        assertTrue("\"envelopeVersion\":8" in envelope)
        assertTrue(
            "Compressed 5,000-pref envelope should be well below 2 MiB (was ${envelope.length} bytes)",
            envelope.encodeToByteArray().size < 512 * 1024,
        )
        val decrypted = ConfigBackupCodec.decryptBackupJson(envelope, "strong-passphrase-123")
        val decoded = UserSyncRepository.syncPayloadJson.decodeFromString(UserSyncPayload.serializer(), decrypted)
        assertEquals(5_000, decoded.channelPrefs.size)
        assertEquals("ch-id-number-5000", decoded.channelPrefs.last().channelId)

        // Future unknown envelope version produces a clear "update the app" error.
        val futureEnv = envelope.replace("\"envelopeVersion\":8", "\"envelopeVersion\":99")
        var errMsg: String? = null
        try {
            ConfigBackupCodec.decryptBackupJson(futureEnv, "strong-passphrase-123")
        } catch (e: IllegalArgumentException) {
            errMsg = e.message
        }
        assertNotNull(errMsg)
        assertTrue("Expected update-the-app hint, got: $errMsg", errMsg!!.contains("update the app", ignoreCase = true))

        // Oversized payload message names the largest collection.
        val msg = UserSyncRepository.describeOversizedSyncPayload(payload)
        assertTrue(msg.contains("channel customizations") && msg.contains("5000"))
    }

    @Test
    fun m056_macOsTrustSettingsRecognizesAppleX509BasicAndX509BasicPolicies() {
        val fpAppleBasic = "a1".repeat(32)
        val fpBasic = "b2".repeat(32)
        val fpDenied = "c3".repeat(32)
        val dump = """
            Cert 0: Corp Root CA
            SHA-256 Hash: $fpAppleBasic
            Number of trust settings : 1
            Trust Setting 0:
               Policy OID : Apple X509 Basic
               Result Type: kSecTrustSettingsResultTrustRoot
            Cert 1: Lab Root CA
            SHA-256 Hash: $fpBasic
            Number of trust settings : 1
            Trust Setting 0:
               Policy OID : X509 Basic
               Result Type: kSecTrustSettingsResultTrustAsRoot
            Cert 2: Revoked Root CA
            SHA-256 Hash: $fpDenied
            Number of trust settings : 1
            Trust Setting 0:
               Policy OID : Apple X509 Basic
               Result Type: kSecTrustSettingsResultDeny
        """.trimIndent()
        val policy = DesktopCaBundleExporter.parseMacOsTrustSettings(userDump = dump, adminDump = null)
        assertTrue(fpAppleBasic in policy.explicitSslTrustedFingerprints)
        assertTrue(fpBasic in policy.explicitSslTrustedFingerprints)
        assertTrue("corp root ca" in policy.explicitSslTrustedSubjectNames)
        assertTrue("lab root ca" in policy.explicitSslTrustedSubjectNames)
        assertTrue(fpDenied in policy.deniedFingerprints)
        assertFalse(fpDenied in policy.explicitSslTrustedFingerprints)
    }

    @Test
    fun l279_lanOnboardingI18nChineseErrSaveFailedHasNoStraySpace() {
        val zh = LanOnboardingI18n.stringsFor("zh-CN")
        assertEquals("无法保存源。请解锁设备后重试。", zh.errSaveFailed)
        for (lang in listOf("en", "es", "zh-CN", "hi", "ar", "pt-BR", "fr")) {
            val s = LanOnboardingI18n.stringsFor(lang)
            assertFalse("Unexpected Android mention in $lang errSaveFailed", "Android" in s.errSaveFailed)
        }
    }
}
