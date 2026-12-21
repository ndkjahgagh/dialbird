package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.EpgSyncCoordinator
import com.dialbird.app.data.ingest.GuardedHttpExecutor
import com.dialbird.app.data.ingest.IptvHttpSecurity
import com.dialbird.app.data.ingest.PublicDohPolicy
import com.dialbird.app.data.ingest.PublicDohResolver
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.recording.Recording
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParentalAndSecurityRemediationTest {

    @Test
    fun parentalGateP002SplitsAdultRankAboveRAnd15PlusAbovePg13AndFailsClosed() {
        val rCeiling = ParentRules(enabled = true, unlocked = false, maxRating = "R", blockAdult = false)
        assertTrue(ParentalGate.allowsRating("R", rCeiling))
        assertTrue(ParentalGate.allowsRating("TV-MA", rCeiling))
        assertTrue(ParentalGate.allowsRating("UK: 15", rCeiling))
        assertTrue(ParentalGate.allowsRating("DE/FSK 16", rCeiling))
        for (explicit in listOf("NC-17", "NC17", "X", "XX", "XXX", "AO", "X18+", "ADULT", "NR", "UNRATED", "NOT RATED")) {
            assertFalse(ParentalGate.allowsRating(explicit, rCeiling), "maxRating=R must block $explicit")
        }

        val pg13Ceiling = ParentRules(enabled = true, unlocked = false, maxRating = "PG-13")
        assertTrue(ParentalGate.allowsRating("PG-13", pg13Ceiling))
        assertTrue(ParentalGate.allowsRating("TV-14", pg13Ceiling))
        assertFalse(ParentalGate.allowsRating("UK: 15", pg13Ceiling))
        assertFalse(ParentalGate.allowsRating("DE/FSK 16", pg13Ceiling))

        // blockAdult=true with no rating ceiling still blocks explicit adult rating tokens.
        val blockAdultOnly = ParentRules(enabled = true, unlocked = false, blockAdult = true, maxRating = null)
        assertFalse(ParentalGate.allowsRating("NC-17", blockAdultOnly))
        assertFalse(ParentalGate.allowsRating("XXX", blockAdultOnly))
        assertFalse(ParentalGate.allowsRating("AO", blockAdultOnly))

        // Unrecognized non-blank ceiling stays fail-closed in stricterMaxRating instead of relaxing to TV-PG.
        val strictUnknown = ParentalGate.stricterMaxRating("CUSTOM_UNKNOWN_TIER", "TV-PG")
        assertEquals("CUSTOM_UNKNOWN_TIER", strictUnknown)
        assertFalse(ParentalGate.allowsRating("G", ParentRules(enabled = true, unlocked = false, maxRating = strictUnknown)))

        // Continue Watching iptv_vod fails closed under any rating ceiling.
        val iptvVodItem = PlaybackProgressEntity(
            itemKey = "iptv_vod:movie-1",
            itemType = "iptv_vod",
            itemId = "movie-1",
            title = "Movie",
            channelId = "Movies",
            positionMs = 10_000L,
            durationMs = 100_000L,
            updatedAtEpochMs = 1_000L,
        )
        assertTrue(
            ParentalGate.filterContinueWatching(
                items = listOf(iptvVodItem),
                rules = pg13Ceiling,
                recordings = emptyList(),
                allEnabledChannels = emptyList(),
            ).isEmpty(),
        )

        // Shared NAS recordings with no matching local channel fail closed under restricted rules.
        val unmatchedNas = Recording(
            id = "nas-1",
            channelId = "unknown-ch",
            sourceId = Recording.NAS_SHARED_SOURCE_ID,
            channelTitle = "Mystery",
            groupKey = "General",
            feedKey = "f",
            title = "Late Show",
            startMs = 1_000L,
            endMs = 2_000L,
            status = Recording.COMPLETE,
        )
        assertFalse(ParentalGate.allowsRecording(unmatchedNas, emptyMap(), pg13Ceiling))
    }

    @Test
    fun parentalControlsP002LockoutResistsWallClockJumpsWhenBootUnavailable() {
        val prefs = InMemoryPreferencesStore()
        var wallMs = 1_700_000_000_000L
        var elapsedMs = 500_000L
        val controls = ParentalControls(
            prefs = prefs,
            elapsed = { elapsedMs },
            wall = { wallMs },
            bootCount = { -1 },
        )
        controls.setPin("1234")
        repeat(5) { assertFalse(controls.verify("0000")) }
        assertTrue((controls.lockoutRemainingSeconds() ?: 0) in 55..60)

        // Jumping wall clock +2 hours forward or -2 hours backward must NOT wipe monotonic lockout.
        wallMs += 7_200_000L
        assertTrue((controls.lockoutRemainingSeconds() ?: 0) in 55..60, "Wall-clock forward jump bypassed lockout!")
        wallMs -= 14_400_000L
        assertTrue((controls.lockoutRemainingSeconds() ?: 0) in 55..60, "Wall-clock backward jump bypassed lockout!")

        // Advancing real monotonic elapsed time clears the lockout cleanly.
        elapsedMs += 61_000L
        assertNull(controls.lockoutRemainingSeconds())
        assertTrue(controls.verify("1234"))
    }

    @Test
    fun epgOriginZonePolicyAndDrmConfigAndLocalM3uEnforceP008() {
        // Public EPG host NEVER inherits allowPrivateLan=true even when base source allows LAN.
        val publicFromLanSource = EpgSyncCoordinator.originZonePolicyForEpgUrl(
            candidateUrl = "https://rebind.example.invalid/epg.xml",
            allowLanForExplicitSource = true,
        )
        assertNotNull(publicFromLanSource)
        assertFalse(publicFromLanSource.allowPrivateLan)
        assertFalse(publicFromLanSource.lanOnly)

        // Unauthorized LAN EPG URL fails closed (null).
        assertNull(
            EpgSyncCoordinator.originZonePolicyForEpgUrl(
                candidateUrl = "http://192.168.1.50:9191/epg.xml",
                allowLanForExplicitSource = false,
            ),
        )

        // Authorized LAN EPG URL is pinned with lanOnly = true and rootOriginHost.
        val lanPolicy = EpgSyncCoordinator.originZonePolicyForEpgUrl(
            candidateUrl = "http://192.168.1.50:9191/epg.xml",
            allowLanForExplicitSource = true,
        )
        assertNotNull(lanPolicy)
        assertTrue(lanPolicy.allowPrivateLan)
        assertTrue(lanPolicy.lanOnly)
        assertEquals("192.168.1.50", lanPolicy.rootOriginHost)

        // P0-08: resolveDrmConfig unconditionally blocks HTTPS private-LAN license URLs when allowPrivateLan=false.
        val lanDrmChannel = ChannelEntity(
            channelId = "ch-drm",
            sourceId = "s-pub",
            streamRef = "https://cdn.example.invalid/live.mpd",
            title = "DRM Test",
            drmScheme = "widevine",
            drmLicenseRef = "https://192.168.1.1:8443/license",
        )
        assertNull(
            StreamUrlResolver.resolveDrmConfig(lanDrmChannel, SourceSecrets(), allowPrivateLan = false),
            "Public playlist must not reach HTTPS private-LAN DRM license server",
        )
        assertNotNull(
            StreamUrlResolver.resolveDrmConfig(lanDrmChannel, SourceSecrets(), allowPrivateLan = true),
        )
    }

    @Test
    fun iptvHttpSecurityP105AndGuardedHttpExecutorEnforceLimitsAndPortPinning() {
        // >64 KiB JSON fails closed (returns true).
        val oversizedJson = ByteArray(65_537) { 'a'.code.toByte() }
        assertTrue(IptvHttpSecurity.containsJsonCredentialKeys(oversizedJson, emptyList()))

        // Jellyfin LAN artwork pins port strictly.
        val jfOrigin = "http://192.168.1.50:8096".toParsedHttpUrlOrNull()!!
        assertTrue(
            IptvHttpSecurity.isAllowedJellyfinArtworkUrl(
                "http://192.168.1.50:8096/Items/1/Images/Primary".toParsedHttpUrlOrNull()!!,
                jfOrigin,
            ),
        )
        assertFalse(
            IptvHttpSecurity.isAllowedJellyfinArtworkUrl(
                "http://192.168.1.50:2375/containers/json".toParsedHttpUrlOrNull()!!,
                jfOrigin,
            ),
        )

        // GuardedHttpExecutor: blocks public->LAN redirect, blocks private IP resolution when disallowed, and strips auth headers cross-origin.
        val ctx = GuardedHttpExecutor.beginRequest(
            rawUrl = "https://public.example.invalid/start",
            headers = mapOf("Authorization" to "Bearer tok", "Cookie" to "sid=1", "User-Agent" to "Dialbird"),
            allowPrivateLan = false,
        )
        assertFailsWith<okio.IOException> {
            GuardedHttpExecutor.validateResolvedAddresses(
                host = "public.example.invalid",
                port = 443,
                addresses = listOf(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)),
                allowPrivateLan = false,
            )
        }
        val crossZone = GuardedHttpExecutor.evaluateRedirect(
            context = ctx,
            statusCode = 302,
            locationHeader = "http://192.168.1.1/admin",
        )
        assertTrue(crossZone is GuardedHttpExecutor.RedirectDecision.Reject)

        val crossOriginPublic = GuardedHttpExecutor.evaluateRedirect(
            context = ctx,
            statusCode = 302,
            locationHeader = "https://cdn.example.invalid/video.ts",
        )
        assertTrue(crossOriginPublic is GuardedHttpExecutor.RedirectDecision.Follow)
        assertFalse("Authorization" in crossOriginPublic.context.headers)
        assertFalse("Cookie" in crossOriginPublic.context.headers)
        assertEquals("Dialbird", crossOriginPublic.context.headers["User-Agent"])
    }

    @Test
    fun credentialRedactorMirrorFailoverCookieStripHttpsSwapAndBackupWebDavP106() {
        val secretWithSpaceAndAt = "my pass@word"
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://primary.example.invalid",
            xtreamBackupBaseUrl = "http://backup.example.invalid",
            xtreamUsername = "user@one",
            xtreamPassword = secretWithSpaceAndAt,
            streamStorageKey = StreamFieldCipher.newKey(),
        )

        // 4-variant redaction covers raw, form (+/%40), %20, and @-preserving encodings.
        val logText = "raw=$secretWithSpaceAndAt form=my+pass%40word pct=my%20pass%40word at=my%20pass@word"
        val scrubbed = StreamUrlResolver.redactSecretsForLog(logText, secrets)
        assertFalse("my pass" in scrubbed, scrubbed)
        assertFalse("my+pass" in scrubbed, scrubbed)
        assertFalse("my%20pass" in scrubbed, scrubbed)

        // SyncRepository.appendRedactedDetail strips user:pass@ userinfo and pathless query tokens.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val repo = SyncRepository(db, InMemorySecretStore())
            val detail = repo.appendRedactedDetail(
                base = "Connection failed.",
                error = IOException("failed connecting to https://alice:topsecret@host.example.invalid?token=abc1234567890123"),
                secrets = secrets,
            )
            assertFalse("alice" in detail, detail)
            assertFalse("topsecret" in detail, detail)
            assertFalse("abc1234567890123" in detail, detail)
        } finally {
            db.close()
        }

        // Mirror failover strips Cookie across alternate mirror origin.
        val cipher = StreamFieldCipher(secrets.streamStorageKey)
        val headersRef = cipher.seal(StoredStreamHeaders.encode(mapOf("Cookie" to "session=secret", "X-Custom" to "ok")))
        val ch = ChannelEntity(
            channelId = "ch-1",
            sourceId = "s-1",
            streamRef = "xtream:live:42.ts",
            title = "Live",
            streamHeadersRef = headersRef,
        )
        val src = PlaylistSourceEntity("s-1", "Src", "XTREAM", "RAW_PROVIDER_SMART_FILTER")
        val prevStrict = StreamUrlResolver.isStrictHttpsCredentialsEnabled()
        try {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(false)
            val mirrorReq = StreamUrlResolver.resolveLivePlaybackAtDnsIndex(ch, src, secrets, backupDnsIndex = 1)
            assertNotNull(mirrorReq)
            assertFalse(mirrorReq.headers.keys.any { it.equals("Cookie", ignoreCase = true) }, "Cookie leaked to backup mirror!")

            // Strict HTTPS blocks HTTPS->HTTP mirror credential downgrade.
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(true)
            assertEquals(
                "",
                StreamUrlResolver.resolveStreamRefAtDnsIndex("xtream:live:42.ts", secrets, backupDnsIndex = 1),
                "HTTPS->HTTP mirror swap must fail closed under strict HTTPS",
            )
        } finally {
            StreamUrlResolver.setStrictHttpsCredentialsEnabled(prevStrict)
        }

        // ConfigBackupCodec blanks path-embedded WebDAV tokens on includeCredentials=false and re-decodes cleanly.
        val exported = ConfigBackupCodec.exportJson(
            sources = emptyList(),
            secretProvider = InMemorySecretStore(),
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = false,
            userSyncConfig = UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://cloud.example.invalid/public.php/webdav/AbCdEf1234567890XyZ",
                webDavUsername = "alice",
                webDavPassword = "secret-password",
                syncPassphrase = "long-passphrase",
            ),
        )
        assertFalse("AbCdEf1234567890XyZ" in exported)
        val decoded = ConfigBackupCodec.decodeJson(exported, allowPlaintextCredentials = false)
        assertEquals("", decoded.userSyncConfig?.webDavBaseUrl)
    }

    @Test
    fun publicDohValidationConcurrencyAndCustomSeedAndModuleGatingAndCatchupP225P147() = runBlocking {
        // P2-25: label >63 bytes rejected; QR=0/TC=1 rejected; concurrent A/AAAA resolution.
        assertFailsWith<IllegalArgumentException> {
            PublicDohPolicy.encodeDnsWireQuery("${"a".repeat(64)}.example.invalid", 1)
        }
        val truncatedPacket = ByteArray(12).also {
            it[2] = 0x82.toByte() // QR=1, TC=1 (truncated)
            it[7] = 1
        }
        assertTrue(PublicDohPolicy.parseDnsWireAddresses(truncatedPacket).isEmpty())

        val prevDoh = PublicDohResolver.isEnabled()
        try {
            PublicDohResolver.configure(true, "cloudflare")
            val lock = Mutex()
            var inFlight = 0
            var maxInFlight = 0
            PublicDohResolver.resolveHostSuspend("concurrent.example.invalid") { _, _ ->
                lock.withLock {
                    inFlight++
                    if (inFlight > maxInFlight) maxInFlight = inFlight
                }
                delay(40)
                lock.withLock { inFlight-- }
                null
            }
            assertEquals(2, maxInFlight, "Expected A and AAAA DoH queries to execute concurrently")
        } finally {
            PublicDohResolver.configure(prevDoh, "cloudflare")
        }

        // P1-47 / P2-19: CustomSeedImporter rejects file:/// & UNC URLs + duplicate IDs, parses Stalker/Dispatcharr/headers, and recovers from corrupt JSON.
        val seed = CustomSeedImporter.parseSeedJson(
            """
            {
              "seedId": "seed-sec", "replaceExisting": false,
              "sources": [
                {"id": "bad_file", "name": "Bad", "sourceType": "M3U_PLAYLIST", "playlistUrl": "file:///etc/passwd"},
                {"id": "bad_unc", "name": "BadUNC", "sourceType": "M3U_PLAYLIST", "playlistUrl": "\\\\evil\\share\\a.m3u"},
                {"id": "dsp1", "name": "DSP", "sourceType": "DISPATCHARR", "dispatcharrUrl": "https://dsp.example.invalid", "dispatcharrProfile": "Main"},
                {"id": "dsp1", "name": "Duplicate", "sourceType": "M3U_PLAYLIST", "playlistUrl": "https://dup.example.invalid/list.m3u"},
                {"id": "m3u1", "name": "M3U", "sourceType": "M3U_PLAYLIST", "playlistUrl": "https://m3u.example.invalid/list.m3u", "customHeaders": {"X-Test": "1"}},
                {"id": "stk1", "name": "Stalker", "sourceType": "STALKER", "portalUrl": "https://portal.example.invalid/c/", "portalMac": "00:1A:79:00:00:01"}
              ]
            }
            """.trimIndent(),
        )
        assertNotNull(seed)
        assertEquals(listOf("dsp1", "m3u1", "stk1"), seed.entries.map { it.entity.id })
        assertEquals("https://dsp.example.invalid", seed.entries[0].secrets.dispatcharrUrl)
        assertEquals("Main", seed.entries[0].secrets.dispatcharrProfile)
        assertEquals("X-Test", seed.entries[1].secrets.exportHeaderName)
        assertEquals("1", seed.entries[1].secrets.exportHeaderValue)
        assertEquals("00:1A:79:00:00:01", seed.entries[2].secrets.portalMac)

        // Corrupt recovery payload clears safely without boot-looping.
        val prefs = InMemoryPreferencesStore()
        prefs.edit(commit = true) { putBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, true) }
        val delegateStore = InMemorySecretStore()
        val vault = object : SourceSecretProvider by delegateStore, CustomSeedRecoveryStore {
            var recoveryBlob: String? = "{corrupt-json"
            override fun readSeedRecovery(): String? = recoveryBlob
            override fun writeSeedRecovery(value: String?) { recoveryBlob = value }
        }
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            CustomSeedImporter.recoverPendingImport(prefs, { db }, vault)
            assertNull(vault.recoveryBlob)
            assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
        } finally {
            db.close()
        }

        // P1-47: ModuleGatingPolicy.isDvrModuleEnabledInPrefs prioritizes persisted JSON over stale legacy flags.
        val modPrefs = InMemoryPreferencesStore()
        modPrefs.edit(commit = true) {
            putBoolean(ModulePreferenceKeys.PREF_MODULE_DVR, true)
            putString(
                ModulePreferenceKeys.KEY_ENABLED_APP_MODULES_JSON,
                """{"iptvLive":true,"sportsHub":true,"dvrRecordings":false,"iptvVod":false,"plex":false,"jellyfin":false}""",
            )
        }
        assertFalse(ModuleGatingPolicy.isDvrModuleEnabledInPrefs(modPrefs))

        // P1-47: CatchupTemplateEngine resolves both feedKey == 0L published entries and direct registerProgrammeCatchupId entries.
        try {
            StreamUrlResolver.publishProgrammeIds("src-c", mapOf(0L to mapOf("src-c|espn.us|1000" to "cid-zero")))
            val pZero = EpgProgramEntity(sourceId = "src-c", tvgIdLower = "espn.us", startEpochSec = 1000L, endEpochSec = 2000L, feedKey = 0L, title = "Show")
            assertEquals("cid-zero", StreamUrlResolver.resolveProgrammeCatchupId(pZero))

            StreamUrlResolver.registerProgrammeCatchupId("src-d", "cnn.us", 3000L, "cid-direct")
            val pNonZero = EpgProgramEntity(sourceId = "src-d", tvgIdLower = "cnn.us", startEpochSec = 3000L, endEpochSec = 4000L, feedKey = 99L, title = "News")
            assertEquals("cid-direct", StreamUrlResolver.resolveProgrammeCatchupId(pNonZero))
        } finally {
            StreamUrlResolver.clearProgrammeCatchupIds()
        }
    }

    @Test
    fun parentalMigrateLegacyKeysPreservesPinRulesLockoutAndProtectsSharedPrefsOnDisable() {
        val sharedPrefs = InMemoryPreferencesStore()
        sharedPrefs.edit(commit = true) {
            putBoolean("onboarding_completed", true)
            putString("active_profile_id", "adult-main")
            putString("theme_mode", "OLED")
        }

        var nowMs = 1_000_000L
        var elapsedMs = 50_000L
        val legacyParental = ParentalControls(
            prefs = sharedPrefs,
            elapsed = { elapsedMs },
            wall = { nowMs },
            bootCount = { 7 },
        )
        legacyParental.setPin("2468")
        legacyParental.save(
            ParentRules(
                enabled = true,
                channels = setOf("ch-1", "feed:abc"),
                groups = setOf("News"),
                lockReplays = true,
                blockAdult = true,
                maxRating = "TV-14",
            ),
        )
        // Trigger 3 failed attempts to populate attempts/retryBoot before migration.
        repeat(3) { assertFalse(legacyParental.verify("0000")) }

        val isolatedPrefs = InMemoryPreferencesStore()
        assertTrue(ParentalControls.migrateLegacyKeys(from = sharedPrefs, to = isolatedPrefs))

        // Unrelated app prefs remain intact in sharedPrefs, while parental keys were removed from sharedPrefs.
        assertTrue(sharedPrefs.getBoolean("onboarding_completed", false))
        assertEquals("adult-main", sharedPrefs.getString("active_profile_id", null))
        assertEquals("OLED", sharedPrefs.getString("theme_mode", null))
        assertFalse(sharedPrefs.contains("verifier"))
        assertFalse(sharedPrefs.contains("salt"))
        assertFalse(sharedPrefs.contains("channels"))

        // Migrated isolated store preserves rules, lockout attempt count, and PIN verification.
        val migrated = ParentalControls(
            prefs = isolatedPrefs,
            elapsed = { elapsedMs },
            wall = { nowMs },
            bootCount = { 7 },
        )
        val rules = migrated.rules()
        assertTrue(rules.enabled)
        assertEquals(setOf("ch-1", "feed:abc"), rules.channels)
        assertEquals(setOf("News"), rules.groups)
        assertTrue(rules.lockReplays)
        assertTrue(rules.blockAdult)
        assertEquals("TV-14", rules.maxRating)
        assertEquals(3, isolatedPrefs.getInt("attempts", 0))
        assertTrue(migrated.verify("2468"))

        // Re-running migration is an idempotent no-op and never overwrites an initialized isolated store.
        sharedPrefs.edit(commit = true) { putString("maxRating", "G") }
        assertFalse(ParentalControls.migrateLegacyKeys(from = sharedPrefs, to = isolatedPrefs))
        assertEquals("TV-14", migrated.rules().maxRating)

        // Disabling parental controls clears ONLY the isolated store; shared app settings survive intact (C01).
        migrated.disable()
        assertFalse(migrated.rules().enabled)
        assertTrue(sharedPrefs.getBoolean("onboarding_completed", false))
        assertEquals("adult-main", sharedPrefs.getString("active_profile_id", null))
        assertEquals("OLED", sharedPrefs.getString("theme_mode", null))
    }
}
