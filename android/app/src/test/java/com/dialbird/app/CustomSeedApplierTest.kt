package com.dialbird.app

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.CustomSeedRecoveryStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.testing.DialbirdGlobalStateRule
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

    private class SimplePrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val updates = LinkedHashMap<String, Any?>()
            private var cleared = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) updates[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) updates[key] = null }
            override fun clear() = apply { cleared = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (cleared) data.clear()
                updates.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
            }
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
        val prefs = SimplePrefs()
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
}
