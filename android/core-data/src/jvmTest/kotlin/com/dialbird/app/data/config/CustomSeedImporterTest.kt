package com.dialbird.app.data.config

import androidx.room.useReaderConnection
import androidx.room.useWriterConnection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real in-memory Room behavioral tests for [CustomSeedImporter] (`REG-04` / `TA-30`):
 * - Positive initial commit persisting sources, secrets, prefs, and commit marker (plus idempotency & merge/replace semantics)
 * - Fail-closed rejection of a non-[CustomSeedRecoveryStore] secret store BEFORE committing DB or prefs
 * - `replaceExisting = true` partial-failure rollback for both vault write failure and mid-SQLite-transaction failure
 */
class CustomSeedImporterTest {

    private fun seedChannel(channelId: String, sourceId: String, title: String) = ChannelEntity(
        channelId = channelId,
        sourceId = sourceId,
        streamRef = "https://cdn.example.com/$channelId.ts",
        title = title,
        bucket = "News",
    )

    @Test
    fun positiveInitialCommitPersistsSourcesSecretsPrefsAndUpgradePreservesKeptSourceChannels() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val secrets = InMemorySecretStore()
            val cacheClears = AtomicInteger(0)

            val initialJson = """
                {
                  "seedId": "seed-initial-v1",
                  "replaceExisting": true,
                  "sources": [
                    {
                      "id": "src_keep",
                      "name": "Kept M3U",
                      "sourceType": "M3U_PLAYLIST",
                      "classificationMode": "CURATED_PASSTHROUGH",
                      "priority": 10,
                      "playlistUrl": "https://cdn.example.com/kept.m3u"
                    },
                    {
                      "id": "src_drop",
                      "name": "Drop Xtream",
                      "sourceType": "XTREAM",
                      "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                      "priority": 20,
                      "xtreamBaseUrl": "https://drop.example.com:8443/",
                      "xtreamUsername": "u1",
                      "xtreamPassword": "p1"
                    }
                  ]
                }
            """.trimIndent()
            val initialPayload = requireNotNull(CustomSeedImporter.parseSeedJson(initialJson))

            val applied = CustomSeedImporter.applyPayloadSuspend(
                payload = initialPayload,
                prefs = prefs,
                db = db,
                secretStore = secrets,
                clearStartupCache = { cacheClears.incrementAndGet() },
                digest = "digest-v1",
            )
            assertTrue("Initial custom seed commit must return true", applied)
            assertEquals(1, cacheClears.get())
            assertEquals("seed-initial-v1", prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID))
            assertEquals("digest-v1", prefs.getString(CustomSeedImporter.PREF_SEED_SHA256))
            assertTrue(prefs.getBoolean(CustomSeedImporter.PREF_ONBOARDING_COMPLETED, false))
            assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
            assertNull(secrets.readSeedRecovery())

            val sources = db.playlistSourceDao().getAll().associateBy { it.id }
            assertEquals(setOf("src_keep", "src_drop"), sources.keys)
            assertEquals("Kept M3U", sources.getValue("src_keep").name)
            assertEquals("https://cdn.example.com/kept.m3u", secrets.getSecrets("src_keep").playlistUrl)
            assertEquals("p1", secrets.getSecrets("src_drop").xtreamPassword)

            val committedToken = db.useReaderConnection { conn ->
                conn.usePrepared("SELECT token FROM dialbird_seed_commit WHERE slot = 1") { stmt ->
                    if (stmt.step()) stmt.getText(0) else null
                }
            }
            assertFalse("Expected non-blank dialbird_seed_commit token", committedToken.isNullOrBlank())

            // Re-applying same seedId + digest must be a strict idempotent no-op.
            assertFalse(
                CustomSeedImporter.applyPayloadSuspend(
                    payload = initialPayload,
                    prefs = prefs,
                    db = db,
                    secretStore = secrets,
                    clearStartupCache = { cacheClears.incrementAndGet() },
                    digest = "digest-v1",
                ),
            )
            assertEquals(1, cacheClears.get())

            // Seed channels & favorites for both sources, then upgrade with replaceExisting = true keeping src_keep unchanged.
            db.channelDao().insertBatch(
                listOf(
                    seedChannel("ch_keep_1", "src_keep", "Keep News"),
                    seedChannel("ch_drop_1", "src_drop", "Drop News"),
                ),
            )
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch_keep_1"))
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch_drop_1"))

            val upgradeJson = """
                {
                  "seedId": "seed-upgrade-v2",
                  "replaceExisting": true,
                  "sources": [
                    {
                      "id": "src_keep",
                      "name": "Kept M3U Renamed",
                      "sourceType": "M3U_PLAYLIST",
                      "classificationMode": "CURATED_PASSTHROUGH",
                      "priority": 10,
                      "playlistUrl": "https://cdn.example.com/kept.m3u"
                    },
                    {
                      "id": "src_added",
                      "name": "Added M3U",
                      "sourceType": "M3U_PLAYLIST",
                      "classificationMode": "CURATED_PASSTHROUGH",
                      "priority": 30,
                      "playlistUrl": "https://cdn.example.com/added.m3u"
                    }
                  ]
                }
            """.trimIndent()
            assertTrue(
                CustomSeedImporter.applyPayloadSuspend(
                    payload = requireNotNull(CustomSeedImporter.parseSeedJson(upgradeJson)),
                    prefs = prefs,
                    db = db,
                    secretStore = secrets,
                    clearStartupCache = { cacheClears.incrementAndGet() },
                    digest = "digest-v2",
                ),
            )

            assertEquals(setOf("src_keep", "src_added"), db.playlistSourceDao().getAll().map { it.id }.toSet())
            assertEquals(listOf("ch_keep_1"), db.channelDao().getBySource("src_keep").map { it.channelId })
            assertTrue("Removed source channels must be cleaned up", db.channelDao().getBySource("src_drop").isEmpty())
            assertEquals(listOf("ch_keep_1"), db.favoriteDao().getAllIds())
            assertEquals("", secrets.getSecrets("src_drop").xtreamPassword)
            assertEquals("https://cdn.example.com/added.m3u", secrets.getSecrets("src_added").playlistUrl)
        } finally {
            db.close()
        }
    }

    @Test
    fun rejectsNonRecoverableSecretStoreBeforeCommittingDbOrPrefs() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val backingSecrets = InMemorySecretStore()
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src_pre",
                    name = "Pre-existing",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                ),
            )
            db.channelDao().insertBatch(listOf(seedChannel("ch_pre", "src_pre", "Existing Channel")))
            backingSecrets.setSecrets("src_pre", SourceSecrets(playlistUrl = "https://cdn.example.com/pre.m3u"))

            // Delegate ONLY SourceSecretProvider so `secretStore as? CustomSeedRecoveryStore` is genuinely null.
            val nonRecoverableStore: SourceSecretProvider = object : SourceSecretProvider by backingSecrets {}
            val payload = requireNotNull(
                CustomSeedImporter.parseSeedJson(
                    """
                    {
                      "seedId": "seed-non-recoverable",
                      "replaceExisting": true,
                      "sources": [
                        {
                          "id": "src_new",
                          "name": "Replacement",
                          "sourceType": "M3U_PLAYLIST",
                          "playlistUrl": "https://cdn.example.com/new.m3u"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            )

            try {
                CustomSeedImporter.applyPayloadSuspend(
                    payload = payload,
                    prefs = prefs,
                    db = db,
                    secretStore = nonRecoverableStore,
                    digest = "digest-nr",
                )
                fail("Expected non-recoverable secretStore to be rejected before commit")
            } catch (err: IllegalStateException) {
                assertTrue(
                    "Unexpected error message: ${err.message}",
                    err.message.orEmpty().contains("cannot recover an interrupted seed import", ignoreCase = true),
                )
            }

            assertEquals(listOf("src_pre"), db.playlistSourceDao().getAll().map { it.id })
            assertEquals(listOf("ch_pre"), db.channelDao().getBySource("src_pre").map { it.channelId })
            assertEquals("https://cdn.example.com/pre.m3u", backingSecrets.getSecrets("src_pre").playlistUrl)
            assertEquals("", backingSecrets.getSecrets("src_new").playlistUrl)
            assertNull(prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID))
            assertNull(prefs.getString(CustomSeedImporter.PREF_SEED_SHA256))
            assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
        } finally {
            db.close()
        }
    }

    @Test
    fun replaceExistingPartialFailureRollsBackBothDatabaseAndSecrets() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val prefs = InMemoryPreferencesStore()
            val backingSecrets = InMemorySecretStore()

            // Establish seed-v1 with two existing sources, channels, and favorites.
            val seedV1 = requireNotNull(
                CustomSeedImporter.parseSeedJson(
                    """
                    {
                      "seedId": "seed-v1",
                      "replaceExisting": true,
                      "sources": [
                        {
                          "id": "src_old_1",
                          "name": "Old One",
                          "sourceType": "M3U_PLAYLIST",
                          "playlistUrl": "https://cdn.example.com/old1.m3u"
                        },
                        {
                          "id": "src_old_2",
                          "name": "Old Two",
                          "sourceType": "M3U_PLAYLIST",
                          "playlistUrl": "https://cdn.example.com/old2.m3u"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            )
            assertTrue(
                CustomSeedImporter.applyPayloadSuspend(
                    payload = seedV1,
                    prefs = prefs,
                    db = db,
                    secretStore = backingSecrets,
                    digest = "digest-v1",
                ),
            )
            db.channelDao().insertBatch(
                listOf(
                    seedChannel("ch_old_1", "src_old_1", "Old Channel 1"),
                    seedChannel("ch_old_2", "src_old_2", "Old Channel 2"),
                ),
            )
            db.favoriteDao().upsert(FavoriteChannelEntity(channelId = "ch_old_1"))

            val seedV2 = requireNotNull(
                CustomSeedImporter.parseSeedJson(
                    """
                    {
                      "seedId": "seed-v2",
                      "replaceExisting": true,
                      "sources": [
                        {
                          "id": "src_new_1",
                          "name": "New One",
                          "sourceType": "M3U_PLAYLIST",
                          "playlistUrl": "https://cdn.example.com/new1.m3u"
                        },
                        {
                          "id": "src_new_2",
                          "name": "New Two",
                          "sourceType": "M3U_PLAYLIST",
                          "playlistUrl": "https://cdn.example.com/new2.m3u"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            )

            // 1. Partial failure during setSecretsBatch (writes first source's secret, then fails mid-batch)
            //    must roll back the partial secret write and leave DB & prefs untouched.
            val partiallyFailingSecrets = object :
                SourceSecretProvider by backingSecrets,
                CustomSeedRecoveryStore by backingSecrets {
                override fun setSecretsBatch(updates: Map<String, SourceSecrets>) {
                    val first = updates.entries.first()
                    backingSecrets.setSecrets(first.key, first.value)
                    throw IllegalStateException("Simulated mid-batch secret vault write failure")
                }
            }
            val vaultFailure = runCatching {
                CustomSeedImporter.applyPayloadSuspend(
                    payload = seedV2,
                    prefs = prefs,
                    db = db,
                    secretStore = partiallyFailingSecrets,
                    digest = "digest-v2",
                )
            }.exceptionOrNull()
            assertNotNull("Expected mid-batch vault failure to propagate", vaultFailure)
            assertEquals(setOf("src_old_1", "src_old_2"), db.playlistSourceDao().getAll().map { it.id }.toSet())
            assertEquals(listOf("ch_old_1"), db.channelDao().getBySource("src_old_1").map { it.channelId })
            assertEquals(listOf("ch_old_2"), db.channelDao().getBySource("src_old_2").map { it.channelId })
            assertEquals(listOf("ch_old_1"), db.favoriteDao().getAllIds())
            assertEquals("https://cdn.example.com/old1.m3u", backingSecrets.getSecrets("src_old_1").playlistUrl)
            assertEquals("https://cdn.example.com/old2.m3u", backingSecrets.getSecrets("src_old_2").playlistUrl)
            assertEquals("", backingSecrets.getSecrets("src_new_1").playlistUrl)
            assertEquals("", backingSecrets.getSecrets("src_new_2").playlistUrl)
            assertEquals("seed-v1", prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID))
            assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
            assertNull(backingSecrets.readSeedRecovery())

            // 2. Partial failure MID-ROOM-TRANSACTION during replaceExisting = true:
            //    old sources/channels/favorites are deleted and src_new_1 is inserted, then a SQLite trigger
            //    aborts inserting src_new_2. Both the Room transaction AND written secrets must roll back atomically.
            db.useWriterConnection { conn ->
                conn.usePrepared(
                    """
                    CREATE TRIGGER fail_second_seed_source
                    BEFORE INSERT ON playlist_sources
                    WHEN NEW.id = 'src_new_2'
                    BEGIN
                        SELECT RAISE(ABORT, 'simulated mid-replace db failure');
                    END
                    """.trimIndent(),
                ) { it.step() }
            }
            val dbTxFailure = try {
                runCatching {
                    CustomSeedImporter.applyPayloadSuspend(
                        payload = seedV2,
                        prefs = prefs,
                        db = db,
                        secretStore = backingSecrets,
                        digest = "digest-v2",
                    )
                }.exceptionOrNull()
            } finally {
                db.useWriterConnection { conn ->
                    conn.usePrepared("DROP TRIGGER IF EXISTS fail_second_seed_source") { it.step() }
                }
            }
            assertNotNull("Expected mid-transaction SQLite failure to propagate", dbTxFailure)

            assertEquals(
                "Room transaction must roll back deleted old sources and partial new source",
                setOf("src_old_1", "src_old_2"),
                db.playlistSourceDao().getAll().map { it.id }.toSet(),
            )
            assertEquals(listOf("ch_old_1"), db.channelDao().getBySource("src_old_1").map { it.channelId })
            assertEquals(listOf("ch_old_2"), db.channelDao().getBySource("src_old_2").map { it.channelId })
            assertEquals(listOf("ch_old_1"), db.favoriteDao().getAllIds())
            assertEquals("https://cdn.example.com/old1.m3u", backingSecrets.getSecrets("src_old_1").playlistUrl)
            assertEquals("https://cdn.example.com/old2.m3u", backingSecrets.getSecrets("src_old_2").playlistUrl)
            assertEquals(
                "Secrets written before Room transaction abort must be restored to snapshot",
                "",
                backingSecrets.getSecrets("src_new_1").playlistUrl,
            )
            assertEquals("", backingSecrets.getSecrets("src_new_2").playlistUrl)
            assertEquals("seed-v1", prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID))
            assertEquals("digest-v1", prefs.getString(CustomSeedImporter.PREF_SEED_SHA256))
            assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
            assertNull(backingSecrets.readSeedRecovery())
        } finally {
            db.close()
        }
    }
}
