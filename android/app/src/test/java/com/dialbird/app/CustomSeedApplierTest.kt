package com.dialbird.app

import android.content.Context
import android.content.ContextWrapper
import androidx.room.InvalidationTracker
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.CustomSeedRecoveryStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.AutoDvrRuleDao
import com.dialbird.app.data.db.ChannelDao
import com.dialbird.app.data.db.ChannelPrefDao
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramDao
import com.dialbird.app.data.db.ExtraEpgSourceDao
import com.dialbird.app.data.db.FavoriteDao
import com.dialbird.app.data.db.GroupPrefDao
import com.dialbird.app.data.db.MultiViewPresetDao
import com.dialbird.app.data.db.MyTeamDao
import com.dialbird.app.data.db.PlaybackProgressDao
import com.dialbird.app.data.db.PlaylistSourceDao
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.PlexDownloadRuleDao
import com.dialbird.app.data.db.DispatcharrPendingBookingDao
import com.dialbird.app.data.db.LocalMediaDao
import com.dialbird.app.data.db.PlexOfflineProgressOutboxDao
import com.dialbird.app.data.db.SyncApplyCheckpointDao
import com.dialbird.app.data.db.WorkCopyGroupingDao
import com.dialbird.app.data.db.RecentChannelDao
import com.dialbird.app.data.db.ReminderDao
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayDao
import com.dialbird.app.data.db.UserProfileDao
import com.dialbird.app.data.db.VodDownloadDao
import com.dialbird.app.data.db.VodMetadataCacheDao
import com.dialbird.app.recording.RecordingDao
import com.dialbird.app.testing.DialbirdGlobalStateRule
import com.dialbird.app.testing.InMemorySharedPreferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

class CustomSeedApplierTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    private class CombinedSeedSecretStore :
        SourceSecretProvider by InMemorySecretStore(),
        CustomSeedRecoveryStore {
        private var recovery: String? = null
        override fun readSeedRecovery(): String? = recovery
        override fun writeSeedRecovery(value: String?) {
            recovery = value
        }
    }

    @Test
    fun replacementSeedCannotSilentlyOmitRows() {
        val first = """{"id":"one","name":"First","playlistUrl":"https://one.example.org/list"}"""
        for (bad in listOf("null", first, """{"id":"two","name":""}""",
            """{"id":"src_test__staging","name":"reserved"}""",
            """{"id":"two","name":"Second","playlistUrl":"file:///broken"}""")) {
            val seed = """{"seedId":"v2","sources":[$first,$bad]}"""
            assertNull(CustomSeedImporter.parseSeedJson(seed))
        }
    }

    @Test
    fun parseSeedJsonHandlesMultiHostXtreamAndM3uAndRejectsInvalidPayloads() {
        assertNull(CustomSeedImporter.parseSeedJson(""))
        assertNull(CustomSeedImporter.parseSeedJson("""{"seedId":"s1","sources":[]}"""))
        assertNull(CustomSeedImporter.parseSeedJson("""{"seedId":"","sources":[{"id":"a","name":"A"}]}"""))

        val payload = CustomSeedImporter.parseSeedJson(
            """
            {
              "seedId": "seed-v1",
              "replaceExisting": true,
              "sources": [

                {
                  "id": "src_xt",
                  "name": "Alpha XC",
                  "sourceType": "XTREAM",
                  "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                  "priority": 10,
                  "xtreamBaseUrl": "http://primary.example.com/",
                  "xtreamBackupBaseUrl": "http://backup.example.com/",
                  "xtreamFallbackBaseUrls": [
                    "http://fallback1.example.com/",
                    "http://backup.example.com",
                    "http://fallback2.example.com/"
                  ],
                  "xtreamUsername": "demoUser",
                  "xtreamPassword": "demoPass"
                },
                {
                  "id": "src_m3u",
                  "name": "Beta M3U",
                  "sourceType": "M3U_PLAYLIST",
                  "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                  "priority": 20,
                  "playlistUrl": "https://cdn.example.com/list.m3u"
                }
              ]
            }
            """.trimIndent(),
        )
        assertNotNull(payload)
        assertEquals("seed-v1", payload!!.seedId)
        assertTrue(payload.replaceExisting)
        assertEquals(2, payload.entries.size)

        val xt = payload.entries[0]
        assertEquals("src_xt", xt.entity.id)
        assertEquals(SourceType.XTREAM.name, xt.entity.sourceType)
        assertEquals(ClassificationMode.RAW_PROVIDER_SMART_FILTER.name, xt.entity.classificationMode)
        assertEquals(10, xt.entity.priority)
        assertEquals("http://primary.example.com/", xt.secrets.xtreamBaseUrl)
        assertEquals(listOf("http://fallback1.example.com", "http://fallback2.example.com"), xt.secrets.xtreamFallbackBaseUrls)

        val m3u = payload.entries[1]
        assertEquals(SourceType.M3U_PLAYLIST.name, m3u.entity.sourceType)
        assertEquals("https://cdn.example.com/list.m3u", m3u.secrets.playlistUrl)
        assertTrue(m3u.secrets.xtreamFallbackBaseUrls.isEmpty())
    }

    @Test
    fun validateSeedPayloadRejectsUnsafeUrlsAndDuplicateOrReservedIds() {
        val validEntry = CustomSeedImporter.SeedEntry(
            entity = PlaylistSourceEntity(
                id = "src_ok",
                name = "OK",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            ),
            secrets = SourceSecrets(playlistUrl = "https://cdn.example.com/list.m3u"),
        )
        // Valid payload passes cleanly
        assertTrue(
            CustomSeedApplier.validateSeedPayload(
                CustomSeedImporter.CustomSeedPayload(seedId = "seed-ok", replaceExisting = false, entries = listOf(validEntry)),
            ),
        )

        val unsafeUrls = listOf(
            SourceSecrets(playlistUrl = "file:///etc/passwd"),
            SourceSecrets(xtreamBaseUrl = "javascript:alert(1)"),
            SourceSecrets(epgUrl = "http://169.254.169.254/latest/meta-data"),
            SourceSecrets(portalUrl = "http://127.0.0.1\\@public.example.com/c/"),
        )
        for (badSecrets in unsafeUrls) {
            assertFalse(
                "Expected unsafe seed URL to be rejected: $badSecrets",
                CustomSeedApplier.validateSeedPayload(
                    CustomSeedImporter.CustomSeedPayload(
                        seedId = "seed-bad-url",
                        replaceExisting = false,
                        entries = listOf(validEntry.copy(secrets = badSecrets)),
                    ),
                ),
            )
        }

        // Duplicate source IDs rejected
        assertFalse(
            "Expected duplicate source IDs to be rejected",
            CustomSeedApplier.validateSeedPayload(
                CustomSeedImporter.CustomSeedPayload(
                    seedId = "seed-dup",
                    replaceExisting = false,
                    entries = listOf(validEntry, validEntry),
                ),
            ),
        )

        // Reserved source ID rejected
        assertFalse(
            "Expected reserved source ID to be rejected",
            CustomSeedApplier.validateSeedPayload(
                CustomSeedImporter.CustomSeedPayload(
                    seedId = "seed-reserved",
                    replaceExisting = false,
                    entries = listOf(validEntry.copy(entity = validEntry.entity.copy(id = "nas_shared"))),
                ),
            ),
        )
    }

    @Test
    fun applyIfNeededSuspendHandlesMissingOversizeInvalidUtf8AndSha256Idempotency() = runBlocking {
        val ctx = ContextWrapper(null)
        val prefs = InMemorySharedPreferences()
        val secrets = CombinedSeedSecretStore()
        val dbOpens = AtomicInteger(0)

        // 1. Missing asset with expectSeedAsset = false is a silent no-op (normal release build)
        CustomSeedApplier.applyIfNeededSuspend(
            context = ctx,
            prefs = prefs,
            dbProvider = {
                dbOpens.incrementAndGet()
                error("DB must not be opened when seed asset is absent")
            },
            secretStore = secrets,
            expectSeedAsset = false,
            assetOpener = { throw FileNotFoundException("no seed") },
        )
        assertEquals(0, dbOpens.get())

        // 2. Missing asset when expectSeedAsset = true fails loudly
        try {
            CustomSeedApplier.applyIfNeededSuspend(
                context = ctx,
                prefs = prefs,
                dbProvider = { error("DB must not be opened") },
                secretStore = secrets,
                expectSeedAsset = true,
                assetOpener = { throw FileNotFoundException("missing expected seed") },
            )
            fail("Expected IOException when expected seed asset is missing")
        } catch (_: IOException) {
            // Expected
        }

        // 3. Oversize seed asset (> MAX_BACKUP_BYTES) fails closed before parsing or DB access
        val oversize = ByteArray(ConfigBackupCodec.MAX_BACKUP_BYTES + 16) { 'a'.code.toByte() }
        try {
            CustomSeedApplier.applyIfNeededSuspend(
                context = ctx,
                prefs = prefs,
                dbProvider = { error("DB must not be opened") },
                secretStore = secrets,
                expectSeedAsset = true,
                assetOpener = { ByteArrayInputStream(oversize) },
            )
            fail("Expected oversize seed asset to fail")
        } catch (_: IOException) {
            // Expected
        }

        // 4. Invalid UTF-8 bytes rejected cleanly
        val badUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0xC0.toByte(), 0xAF.toByte())
        try {
            CustomSeedApplier.applyIfNeededSuspend(
                context = ctx,
                prefs = prefs,
                dbProvider = { error("DB must not be opened") },
                secretStore = secrets,
                expectSeedAsset = true,
                assetOpener = { ByteArrayInputStream(badUtf8) },
            )
            fail("Expected invalid UTF-8 seed asset to fail")
        } catch (_: IOException) {
            // Expected (CharacterCodingException extends IOException)
        }

        // 5. Already-applied seedId + matching SHA-256 short-circuits idempotently without touching DB
        val validJson = """
            {"seedId":"seed-idemp","sources":[{"id":"s1","name":"One","sourceType":"M3U_PLAYLIST","playlistUrl":"https://cdn.example.com/a.m3u"}]}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(validJson).joinToString("") { "%02x".format(it) }
        prefs.edit()
            .putString(CustomSeedImporter.PREF_SEED_APPLIED_ID, "seed-idemp")
            .putString(CustomSeedImporter.PREF_SEED_SHA256, digest)
            .commit()
        CustomSeedApplier.applyIfNeededSuspend(
            context = ctx,
            prefs = prefs,
            dbProvider = {
                dbOpens.incrementAndGet()
                error("DB must not be opened when seed SHA-256 already applied")
            },
            secretStore = secrets,
            expectSeedAsset = true,
            assetOpener = { ByteArrayInputStream(validJson) },
        )
        assertEquals(0, dbOpens.get())
    }

    @Test
    fun recoverPendingIfNeededHandlesIdleNullAndCorruptRecoveryPayloadsWithoutOpeningDb() = runBlocking {
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
        }
        val prefs = InMemorySharedPreferences()
        val secrets = CombinedSeedSecretStore()
        val dbOpens = AtomicInteger(0)

        // 1. No pending recovery flag -> fast no-op without opening DB.
        assertFalse(
            CustomSeedApplier.recoverPendingIfNeeded(
                context = ctx,
                prefs = prefs,
                dbProvider = {
                    dbOpens.incrementAndGet()
                    error("DB must not be opened when no seed recovery is pending")
                },
                secretStore = secrets,
            ),
        )
        assertEquals(0, dbOpens.get())

        // 2. Pending flag with null vault recovery payload clears pending flag cleanly without opening DB.
        prefs.edit().putBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, true).commit()
        assertTrue(
            CustomSeedApplier.recoverPendingIfNeeded(
                context = ctx,
                prefs = prefs,
                dbProvider = {
                    dbOpens.incrementAndGet()
                    error("DB must not be opened when vault recovery payload is absent")
                },
                secretStore = secrets,
            ),
        )
        assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
        assertEquals(0, dbOpens.get())

        // 3. Pending flag with corrupt recovery JSON clears both vault recovery and pending flag without boot-looping.
        secrets.writeSeedRecovery("{not-valid-json")
        prefs.edit().putBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, true).commit()
        assertTrue(
            CustomSeedApplier.recoverPendingIfNeeded(
                context = ctx,
                prefs = prefs,
                dbProvider = {
                    dbOpens.incrementAndGet()
                    error("DB must not be opened for corrupt recovery JSON")
                },
                secretStore = secrets,
            ),
        )
        assertNull(secrets.readSeedRecovery())
        assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
        assertEquals(0, dbOpens.get())
    }

    private class UninvokedDialbirdDatabase(
        private val onDbAccess: () -> Unit,
    ) : DialbirdDatabase() {
        private fun unexpected(): Nothing {
            onDbAccess()
            throw AssertionError("DialbirdDatabase must not be mutated before CustomSeedRecoveryStore check")
        }

        override fun createInvalidationTracker(): InvalidationTracker = unexpected()
        override fun clearAllTables(): Unit = unexpected()
        override fun playlistSourceDao(): PlaylistSourceDao = unexpected()
        override fun recordingDao(): RecordingDao = unexpected()
        override fun channelDao(): ChannelDao = unexpected()
        override fun epgProgramDao(): EpgProgramDao = unexpected()
        override fun sportsReplayDao(): SportsReplayDao = unexpected()
        override fun favoriteDao(): FavoriteDao = unexpected()
        override fun recentChannelDao(): RecentChannelDao = unexpected()
        override fun groupPrefDao(): GroupPrefDao = unexpected()
        override fun channelPrefDao(): ChannelPrefDao = unexpected()
        override fun reminderDao(): ReminderDao = unexpected()
        override fun myTeamDao(): MyTeamDao = unexpected()
        override fun playbackProgressDao(): PlaybackProgressDao = unexpected()
        override fun multiViewPresetDao(): MultiViewPresetDao = unexpected()
        override fun extraEpgSourceDao(): ExtraEpgSourceDao = unexpected()
        override fun autoDvrRuleDao(): AutoDvrRuleDao = unexpected()
        override fun userProfileDao(): UserProfileDao = unexpected()
        override fun vodDownloadDao(): VodDownloadDao = unexpected()
        override fun vodMetadataCacheDao(): VodMetadataCacheDao = unexpected()
        override fun plexOfflineProgressOutboxDao(): PlexOfflineProgressOutboxDao = unexpected()
        override fun plexDownloadRuleDao(): PlexDownloadRuleDao = unexpected()
        override fun syncApplyCheckpointDao(): SyncApplyCheckpointDao = unexpected()
        override fun dispatcharrPendingBookingDao(): DispatcharrPendingBookingDao = unexpected()
        override fun localMediaDao(): LocalMediaDao = unexpected()
        override fun workCopyGroupingDao(): WorkCopyGroupingDao = unexpected()
    }

    @Test
    fun applyIfNeededSuspendUsesOpenerOverrideAndRejectsNonRecoverableSecretStore() = runBlocking {
        val ctx = ContextWrapper(null)
        val prefs = InMemorySharedPreferences()
        val validJson = """
            {"seedId":"seed-v2","replaceExisting":true,"sources":[{"id":"s1","name":"One","sourceType":"M3U_PLAYLIST","playlistUrl":"https://cdn.example.com/a.m3u"}]}
        """.trimIndent().toByteArray(Charsets.UTF_8)

        // 1. Global seedAssetOpenerOverride returning null with expectSeedAsset = false is a clean no-op.
        CustomSeedApplier.seedAssetOpenerOverride = { null }
        assertFalse(
            CustomSeedApplier.applyIfNeededSuspend(
                context = ctx,
                prefs = prefs,
                dbProvider = { error("DB must not open when seed override returns null") },
                secretStore = CombinedSeedSecretStore(),
                expectSeedAsset = false,
            ),
        )

        // 2. A secretStore that implements SourceSecretProvider WITHOUT CustomSeedRecoveryStore must be
        //    rejected inside CustomSeedImporter.applyPayloadSuspend BEFORE touching any DAO or prefs.
        //    (Note: InMemorySecretStore implements CustomSeedRecoveryStore, so delegate ONLY SourceSecretProvider.)
        CustomSeedApplier.seedAssetOpenerOverride = { ByteArrayInputStream(validJson) }
        val backingSecrets = InMemorySecretStore()
        val nonRecoverableStore: SourceSecretProvider = object : SourceSecretProvider by backingSecrets {}
        var dbProviderInvoked = false
        var dbAccessed = false
        val stubDb = UninvokedDialbirdDatabase { dbAccessed = true }
        try {
            CustomSeedApplier.applyIfNeededSuspend(
                context = ctx,
                prefs = prefs,
                dbProvider = {
                    dbProviderInvoked = true
                    stubDb
                },
                secretStore = nonRecoverableStore,
                expectSeedAsset = true,
            )
            fail("Expected failure when secretStore does not implement CustomSeedRecoveryStore")
        } catch (err: IllegalStateException) {
            assertTrue(
                "Expected CustomSeedImporter recovery-store rejection, got: ${err.message}",
                err.message.orEmpty().contains("cannot recover an interrupted seed import", ignoreCase = true),
            )
        }
        assertTrue("Expected valid seed to pass parsing/validation and invoke dbProvider", dbProviderInvoked)
        assertFalse("Non-recoverable secretStore must fail before touching any DB DAO", dbAccessed)
        assertEquals("", backingSecrets.getSecrets("s1").playlistUrl)
        assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
        assertNull(prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID, null))
        assertNull(prefs.getString(CustomSeedApplier.PREF_SEED_SHA256, null))
    }
}
