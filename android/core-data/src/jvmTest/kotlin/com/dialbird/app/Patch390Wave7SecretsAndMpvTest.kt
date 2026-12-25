package com.dialbird.app

import com.dialbird.app.data.config.BaseSecretStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.KeyValueSecretStore
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.RawSecretRead
import com.dialbird.app.data.config.SecretKeySchema
import com.dialbird.app.data.config.SecretStoreCache
import com.dialbird.app.data.config.SecretVaultPayload
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.UserSyncBackend
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.player.SharedMpvHdrUtils
import com.dialbird.app.player.SharedMpvOptions
import com.dialbird.app.player.SharedMpvStreamSecurity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Patch390Wave7SecretsAndMpvTest {

    private class FakeKeyValueSecretStore(
        schema: SecretKeySchema,
        cache: SecretStoreCache? = null,
        failOnCheckedReadError: Boolean = false,
        private val rawMap: LinkedHashMap<String, String> = LinkedHashMap(),
    ) : KeyValueSecretStore(
        schema = schema,
        cache = cache,
        trimExtraEpgUrls = true,
        failOnCheckedReadError = failOnCheckedReadError,
    ) {
        private val lock = Any()
        var blockReads: Boolean = false
        var failCheckedReads: Boolean = false
        var batchCommitCount: Int = 0

        fun backingMap(): Map<String, String> = rawMap

        override fun beforeRead() {
            if (blockReads) throw IllegalStateException("Seed recovery pending")
        }

        override fun <T> withStorageLock(block: () -> T): T = synchronized(lock) { block() }

        override fun readRawLocked(key: String): String? = rawMap[key]

        override fun readRawCheckedLocked(key: String): RawSecretRead =
            if (failCheckedReads) RawSecretRead(null, failed = true) else RawSecretRead(rawMap[key], failed = false)

        override fun containsRawKeyLocked(key: String): Boolean = key in rawMap

        override fun writeRawLocked(key: String, value: String?, errorLabel: String) {
            if (value == null) rawMap.remove(key) else rawMap[key] = value
        }

        override fun writeBatchRawLocked(updates: Map<String, String?>, errorLabel: String) {
            batchCommitCount++
            for ((k, v) in updates) {
                if (v == null) rawMap.remove(k) else rawMap[k] = v
            }
        }

        override fun allKeysLocked(): Set<String> = rawMap.keys.toSet()
    }

    @Test
    fun keyValueSecretStorePreservesAndroidAndAppleSchemasCacheAndBatchSemantics() {
        // 1. Android schema + SecretStoreCache
        val androidCache = SecretStoreCache()
        val androidRaw = LinkedHashMap<String, String>()
        val androidStore = FakeKeyValueSecretStore(
            schema = SecretKeySchema.ANDROID,
            cache = androidCache,
            failOnCheckedReadError = false,
            rawMap = androidRaw,
        )

        androidStore.setSecretsBatch(
            mapOf(
                "src-1" to SourceSecrets(
                    xtreamBaseUrl = "https://xtream.example.com",
                    xtreamUsername = "alice",
                    xtreamPassword = "secret-password",
                    streamStorageKey = "ssk-v1",
                    dispatcharrUrl = "https://dvr.example.com",
                    dispatcharrApiToken = "dsp-jwt-1",
                ),
                "src-2" to SourceSecrets(
                    playlistUrl = "https://playlist.example.com/list.m3u",
                ),
            ),
        )
        assertEquals(1, androidStore.batchCommitCount)
        assertTrue("src_src-1" in androidRaw)
        assertTrue("src_src-2" in androidRaw)

        // Updating without streamStorageKey must preserve existing streamStorageKey
        androidStore.setSecrets("src-1", SourceSecrets(xtreamUsername = "alice2", xtreamPassword = "pw2"))
        assertEquals("ssk-v1", androidStore.getSecrets("src-1").streamStorageKey)
        assertEquals("alice2", androidStore.getSecrets("src-1").xtreamUsername)

        // All 6 slices round-trip using Android exact key names
        androidStore.setExtraEpgUrl("epg-1", "  https://epg.example.com/guide.xml  ")
        assertEquals("https://epg.example.com/guide.xml", androidRaw["xepg_url_epg-1"])
        assertEquals("https://epg.example.com/guide.xml", androidStore.getExtraEpgUrl("epg-1"))

        androidStore.setSmbDvrConfig(SmbDvrConfig(enabled = true, host = "192.168.1.10", share = "DVR", password = "smb-pw"))
        assertTrue("smb_dvr_config" in androidRaw)
        assertEquals("smb-pw", androidStore.getSmbDvrConfig().password)

        androidStore.setJellyfinConfig(JellyfinConfig(enabled = true, serverUrl = "https://jf.local", userId = "u1", accessToken = "jf-tok"))
        assertTrue("jellyfin_config" in androidRaw)
        assertEquals("jf-tok", androidStore.getJellyfinConfig().accessToken)

        androidStore.setPlexConfig(
            PlexConfig(
                enabled = true,
                accountToken = "plex-acc",
                homeUserTokens = mapOf("u1" to "t1"),
                smbPathMappings = listOf(PlexSmbPathMapping("/media", "Media", "Movies", "m1")),
            ),
        )
        assertTrue("plex_config" in androidRaw)
        assertEquals("plex-acc", androidStore.getPlexConfig().accountToken)

        androidStore.setTmdbConfig(TmdbConfig(enabled = true, apiReadAccessToken = "tmdb-tok"))
        assertTrue("tmdb_config" in androidRaw)
        assertEquals("tmdb-tok", androidStore.getTmdbConfig().apiReadAccessToken)

        androidStore.setUserSyncConfig(
            UserSyncConfig(
                enabled = true,
                backend = UserSyncBackend.WEBDAV,
                webDavBaseUrl = "https://dav.example.com",
                webDavPassword = "dav-secret",
                syncPassphrase = "long-passphrase-123",
            ),
        )
        assertTrue("user_sync_config" in androidRaw)
        assertEquals("dav-secret", androidStore.getUserSyncConfig().webDavPassword)

        androidStore.writeBackupExtensions("""{"relay":"abc"}""")
        assertEquals("""{"relay":"abc"}""", androidRaw["backup_extensions_v9"])
        assertEquals("""{"relay":"abc"}""", androidStore.readBackupExtensions())

        androidStore.markPendingDeletion("src-2")
        assertTrue("pending_delete_src-2" in androidRaw)
        assertEquals(setOf("src-2"), androidStore.pendingDeletions())
        androidStore.deleteSecrets("src-2")
        assertFalse("src_src-2" in androidRaw)
        assertFalse("pending_delete_src-2" in androidRaw)

        // Snapshot & restore round-trip
        val snap = androidStore.rawSecretSnapshot(listOf("src-1", "missing"))
        assertNotNull(snap["src-1"])
        assertNull(snap["missing"])
        androidStore.deleteSecrets("src-1")
        assertEquals("", androidStore.getSecrets("src-1").xtreamUsername)
        androidStore.restoreRawSecretSnapshot(snap)
        assertEquals("alice2", androidStore.getSecrets("src-1").xtreamUsername)

        // Clearing cache rehydrates cleanly from raw backing store
        androidCache.clearAll()
        assertEquals("alice2", androidStore.allSecrets()["src-1"]?.xtreamUsername)
        assertEquals("https://epg.example.com/guide.xml", androidStore.allExtraEpgUrls()["epg-1"])

        // beforeRead gate (Android seed recovery pending) blocks reads
        androidStore.blockReads = true
        try {
            androidStore.getSecrets("src-1")
            fail("Expected beforeRead() to block reads while seed recovery is pending")
        } catch (_: IllegalStateException) {
            // expected
        }
        androidStore.blockReads = false

        // 2. Apple schema + fail-closed checked snapshot/backup reads
        val appleRaw = LinkedHashMap<String, String>()
        val appleStore = FakeKeyValueSecretStore(
            schema = SecretKeySchema.APPLE,
            cache = null,
            failOnCheckedReadError = true,
            rawMap = appleRaw,
        )
        appleStore.setSecrets("s1", SourceSecrets(xtreamPassword = "apple-pw"))
        appleStore.setSmbDvrConfig(SmbDvrConfig(enabled = true, host = "nas.local", share = "Rec"))
        appleStore.setExtraEpgUrl("e1", "https://epg.apple.invalid/xmltv")
        appleStore.markPendingDeletion("s9")

        assertTrue("src:s1" in appleRaw)
        assertTrue("smb_config" in appleRaw)
        assertTrue("xepg:e1" in appleRaw)
        assertTrue("pdel:s9" in appleRaw)

        appleStore.failCheckedReads = true
        try {
            appleStore.rawSecretSnapshot(listOf("s1"))
            fail("Apple fail-closed snapshot read must throw on keychain failure")
        } catch (_: IllegalStateException) {
            // expected
        }
        try {
            appleStore.readBackupExtensions()
            fail("Apple fail-closed backupExtensions read must throw on keychain failure")
        } catch (_: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun backwardCompatLegacyPayloadsDecodeCleanlyAcrossDocumentAndKeyValueStores() {
        // Legacy v1 Desktop VaultPayload JSON omitting newer fields and including unknown future keys
        val legacyDesktopJson = """
            {
              "version": 1,
              "sourceSecrets": {
                "legacy-src": {
                  "playlistUrl": "https://legacy.example.com/list.m3u",
                  "xtreamUsername": "olduser",
                  "xtreamPassword": "oldpassword",
                  "futureUnknownField": "ignored"
                }
              },
              "smbDvrConfig": {
                "enabled": true,
                "host": "192.168.1.5",
                "share": "Recordings"
              },
              "unknownTopLevel": 123
            }
        """.trimIndent()
        val decodedPayload = BaseSecretStore.SHARED_JSON.decodeFromString(SecretVaultPayload.serializer(), legacyDesktopJson)
        assertEquals(1, decodedPayload.version)
        assertEquals("oldpassword", decodedPayload.sourceSecrets["legacy-src"]?.xtreamPassword)
        assertEquals("", decodedPayload.sourceSecrets["legacy-src"]?.dispatcharrApiToken)
        assertEquals("Recordings", decodedPayload.smbDvrConfig?.share)
        assertNull(decodedPayload.backupExtensions)
        assertTrue(decodedPayload.pendingDeletions.isEmpty())

        // Legacy Android / Apple raw JSON entry in KeyValueSecretStore
        val rawMap = linkedMapOf(
            "src_s1" to """{"xtreamUsername":"u1","xtreamPassword":"p1","deprecatedLegacyKey":true}""",
            "plex_config" to """{"enabled":true,"accountToken":"legacy-plex-tok"}""",
        )
        val kvStore = FakeKeyValueSecretStore(schema = SecretKeySchema.ANDROID, cache = SecretStoreCache(), rawMap = rawMap)
        assertEquals("p1", kvStore.getSecrets("s1").xtreamPassword)
        assertEquals("legacy-plex-tok", kvStore.getPlexConfig().accountToken)
        assertFalse(kvStore.getPlexConfig().homeSessionLocked)

        // InMemorySecretStore round-trip + DesktopCredentialStore encrypted file round-trip
        val mem = InMemorySecretStore()
        mem.setSecrets("m1", SourceSecrets(dispatcharrUrl = "https://dsp.local", dispatcharrApiToken = "tok-1", streamStorageKey = "k1"))
        mem.setSecrets("m1", SourceSecrets(dispatcharrUrl = "https://dsp.local", dispatcharrApiToken = "tok-2"))
        assertEquals("k1", mem.getSecrets("m1").streamStorageKey)
        assertEquals("tok-2", mem.getSecrets("m1").dispatcharrApiToken)

        val tempDir = Files.createTempDirectory("dialbird-wave7-desktop-vault-").toFile()
        try {
            val paths = DesktopPlatformPaths.detect(overrideRootDir = tempDir, osOverride = DesktopOs.LINUX).ensureDirectories()
            val writer = DesktopCredentialStore.withLocalKeyFile(paths)
            writer.setSecrets("d1", SourceSecrets(xtreamUsername = "desk", xtreamPassword = "desk-pw", streamStorageKey = "dk1"))
            writer.setSecrets("d1", SourceSecrets(xtreamUsername = "desk", xtreamPassword = "desk-pw-2"))
            writer.setUserSyncConfig(UserSyncConfig(enabled = true, backend = UserSyncBackend.SMB_NAS, syncPassphrase = "passphrase-99"))
            writer.markPendingDeletion("old-src")

            val reader = DesktopCredentialStore.withLocalKeyFile(paths)
            assertEquals("desk-pw-2", reader.getSecrets("d1").xtreamPassword)
            assertEquals("dk1", reader.getSecrets("d1").streamStorageKey)
            assertEquals("passphrase-99", reader.getUserSyncConfig().syncPassphrase)
            assertEquals(setOf("old-src"), reader.pendingDeletions())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun coreDataTransitivelySeesUnifiedSharedMpvSecurityAndHelpers() {
        assertTrue("rtsps" in SharedMpvStreamSecurity.ALLOWED_REMOTE_PLAYBACK_SCHEMES)
        assertTrue("rtmps" in SharedMpvStreamSecurity.ALLOWED_REMOTE_PLAYBACK_SCHEMES)
        assertTrue(SharedMpvStreamSecurity.requiresMpvTlsCaBundle("rtsps://cam.example.com:322/live", usingHttpProxy = false))
        assertTrue(SharedMpvStreamSecurity.requiresMpvTlsCaBundle("rtmps://ingest.example.com/app/key", usingHttpProxy = false))
        assertEquals("1048576", SharedMpvOptions.DEFAULT_DEMUXER_PROBESIZE)
        assertEquals("Dolby Vision", SharedMpvHdrUtils.classifyHdr(colormatrix = "dolbyvision", videoCodec = "dvhe.08.06").hdrFormat)
    }
}
