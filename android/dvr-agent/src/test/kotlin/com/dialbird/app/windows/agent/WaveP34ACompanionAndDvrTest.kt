package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.windows.PairedCompanionClient
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.data.windows.WindowsTlsKeyStore
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.finalizeOpenHlsPlaylistsInDir
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WaveP34ACompanionAndDvrTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ==================== M02: Pairing revocation & secret rotation ====================

    @Test
    fun m02_companionVault_dedupsCertClientsOnly_revokesByToken_andRotatesSecret() {
        val dir = tempFolder.newFolder("vault")
        val store = WindowsTlsKeyStore(
            tlsKeysFile = File(dir, "tls-keys.dpapi.json"),
            pairedClientsFile = File(dir, "companion-clients.dpapi.json"),
        )
        val initialSecret = store.getOrCreateCompanionPairingSecret()
        assertTrue(initialSecret.isNotBlank())

        // Two cert-less Apple clients must BOTH remain paired (must not evict each other).
        store.upsertPairedClient(
            PairedCompanionClient("apple-1", "iPhone", certSha256Fingerprint = null, bearerToken = "tok-apple-1", createdAtMs = 1L),
        )
        store.upsertPairedClient(
            PairedCompanionClient("apple-2", "Apple TV", certSha256Fingerprint = null, bearerToken = "tok-apple-2", createdAtMs = 2L),
        )
        // Re-pairing the same mTLS cert fingerprint replaces the previous entry for that device.
        store.upsertPairedClient(
            PairedCompanionClient("mtls-1", "Laptop A", certSha256Fingerprint = "AA:BB:CC", bearerToken = "tok-mtls-1", createdAtMs = 3L),
        )
        store.upsertPairedClient(
            PairedCompanionClient("mtls-2", "Laptop A New", certSha256Fingerprint = "aabbcc", bearerToken = "tok-mtls-2", createdAtMs = 4L),
        )
        val afterUpsert = store.listPairedClients().map { it.clientId }.toSet()
        assertEquals(setOf("apple-1", "apple-2", "mtls-2"), afterUpsert)

        // Token revocation respects mTLS fingerprint binding.
        assertFalse(store.removePairedClientByToken("tok-mtls-2", "DEAD:BEEF"))
        assertTrue(store.removePairedClientByToken("tok-apple-1", null))
        assertTrue(store.removePairedClientByToken("tok-mtls-2", "AA:BB:CC"))
        assertEquals(listOf("apple-2"), store.listPairedClients().map { it.clientId })

        // Rotating secret without clearing preserves remaining clients; clearing wipes them.
        val rotated1 = store.rotateCompanionPairingSecret(clearClients = false)
        assertNotEquals(initialSecret, rotated1)
        assertEquals(listOf("apple-2"), store.listPairedClients().map { it.clientId })

        val rotated2 = store.rotateCompanionPairingSecret(clearClients = true)
        assertNotEquals(rotated1, rotated2)
        assertTrue(store.listPairedClients().isEmpty())
    }

    // ==================== M41: Tri-state NAS recovery media check ====================

    @Test
    fun m41_checkRecoverableMedia_returnsUnknownWhenNasConfigMissingOrTargetUnmatched() {
        val root = tempFolder.newFolder("m41-root")
        val paths = WindowsPlatformPaths.detect(root).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val nasRec = Recording(
            id = "rec-nas-1",
            channelId = "ch-1",
            channelTitle = "News",
            title = "Evening News",
            groupKey = "News",
            feedKey = "news",
            startMs = 1_000L,
            endMs = 2_000L,
            status = Recording.ACTIVE,
            detailCode = RecordingDetailCodes.ACTIVE,
            sourceId = "src-1",
            smbRelativePath = "News\\rec-nas-1.ts",
            smbTargetId = "expected-target-1",
        )

        // Unconfigured SMB -> UNKNOWN (never falsely ABSENT / FAILED).
        assertEquals(
            DesktopRecordingRecovery.MediaCheck.UNKNOWN,
            DesktopRecordingRecovery.checkRecoverableMedia(nasRec, paths, prefs) { SmbDvrConfig() },
        )
        // Local-only recording with no files -> ABSENT.
        val otherTarget = SmbDvrConfig(enabled = true, host = "example.invalid", share = "other")
        var probed = false
        val result = DesktopRecordingRecovery.checkRecoverableMedia(nasRec, paths, prefs, { otherTarget }) { _, _ ->
            probed = true
            error("Unexpected remote probe")
        }
        assertEquals(DesktopRecordingRecovery.MediaCheck.UNKNOWN, result)
        assertEquals(false, probed)

        val localOnlyRec = nasRec.copy(id = "rec-local-empty", smbRelativePath = null, smbTargetId = null)
        assertEquals(
            DesktopRecordingRecovery.MediaCheck.ABSENT,
            DesktopRecordingRecovery.checkRecoverableMedia(localOnlyRec, paths, prefs) { SmbDvrConfig() },
        )
    }

    // ==================== M42: Shared HLS playlist finalizer ====================

    @Test
    fun m42_finalizeOpenHlsPlaylistsInDir_convertsEventToVodRecursivelyAndSkipsMaster() {
        val recDir = tempFolder.newFolder("rec-hls")
        val master = File(recDir, "master.m3u8").apply {
            writeText("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=4000000\nindex.m3u8\n")
        }
        val topEvent = File(recDir, "index.m3u8").apply {
            writeText("#EXTM3U\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXTINF:6.0,\nseg-0.ts\n")
        }
        val sessionDir = File(recDir, "session-1").apply { mkdirs() }
        val sessionEvent = File(sessionDir, "index.m3u8").apply {
            writeText("#EXTM3U\n#EXT-X-PLAYLIST-TYPE:EVENT\n#EXTINF:6.0,\nseg-1.ts\n")
        }

        finalizeOpenHlsPlaylistsInDir(recDir)

        assertFalse("#EXT-X-ENDLIST" in master.readText())
        assertTrue("#EXT-X-PLAYLIST-TYPE:VOD" in topEvent.readText())
        assertTrue("#EXT-X-ENDLIST" in topEvent.readText())
        assertTrue("#EXT-X-PLAYLIST-TYPE:VOD" in sessionEvent.readText())
        assertTrue("#EXT-X-ENDLIST" in sessionEvent.readText())
    }

    // ==================== M43: Prior custom DVR roots & fail-closed delete ====================

    @Test
    fun m43_priorCustomRootRemainsPlayableAndDeletable_andUnverifiedExistingDirFailsClosed() {
        val dataRoot = tempFolder.newFolder("m43-data")
        val oldRoot = tempFolder.newFolder("m43-old-dvr")
        val newRoot = tempFolder.newFolder("m43-new-dvr")
        val orphanRoot = tempFolder.newFolder("m43-orphan-dvr")

        val paths = WindowsPlatformPaths.detect(dataRoot).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val oldRecDir = File(oldRoot, "rec_old").apply { mkdirs() }
        val oldMedia = File(oldRecDir, "stream.ts").apply { writeBytes(ByteArray(1024)) }

        prefs.edit { putString(Recording.PREF_DVR_SAF_TREE_URI, oldRoot.toURI().toString()) }
        // Switch folder to newRoot after remembering oldRoot.
        WindowsRecordingStorage.recordPriorRootUri(prefs, prefs.getString(Recording.PREF_DVR_SAF_TREE_URI))
        prefs.edit { putString(Recording.PREF_DVR_SAF_TREE_URI, newRoot.toURI().toString()) }

        val oldRec = Recording(
            id = "rec_old",
            channelId = "ch-1",
            channelTitle = "Ch",
            title = "Old Show",
            groupKey = "General",
            feedKey = "ch",
            startMs = 1_000L,
            endMs = 2_000L,
            status = Recording.COMPLETE,
            sourceId = "src-1",
            safDocumentUri = oldRecDir.toURI().toString(),
        )
        val playable = WindowsRecordingStorage.resolveLocalPlayableFiles(oldRec, paths, prefs)
        assertEquals(listOf(oldMedia.canonicalFile), playable.map { it.canonicalFile })
        assertTrue(WindowsRecordingStorage.deleteLocalMediaResult(oldRec, paths, prefs))
        assertFalse(oldRecDir.exists())

        // Legacy unverified folder NOT in PREF_DVR_PRIOR_ROOT_URIS still fails closed on delete.
        val orphanDir = File(orphanRoot, "rec_orphan").apply { mkdirs() }
        File(orphanDir, "stream.ts").writeBytes(ByteArray(1024))
        val orphanRec = oldRec.copy(id = "rec_orphan", safDocumentUri = orphanDir.toURI().toString())
        assertFalse(WindowsRecordingStorage.deleteLocalMediaResult(orphanRec, paths, prefs))
        assertTrue(orphanDir.exists())
    }

    // ==================== M110: Failover specs carry sourceId for all Xtream mirrors ====================

    @Test
    fun m110_buildOrderedDvrFailoverSpecsWithSource_keepsSourceIdAcrossMirrorDnsIndices() {
        val primarySrc = PlaylistSourceEntity(
            id = "src-a",
            name = "Primary",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            enabled = true,
            maxConnections = 1,
        )
        val backupSrc = PlaylistSourceEntity(
            id = "src-b",
            name = "Backup",
            sourceType = SourceType.XTREAM.name,
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            enabled = true,
            maxConnections = 1,
        )
        val primaryCh = ChannelEntity(
            channelId = "ch-a",
            sourceId = "src-a",
            streamRef = "xtream:live:101.ts",
            title = "Sport 1",
            rawGroup = "Sports",
        )
        val backupCh = ChannelEntity(
            channelId = "ch-b",
            sourceId = "src-b",
            streamRef = "xtream:live:202.ts",
            title = "Sport 1 HD",
            rawGroup = "Sports",
        )
        val secretsMap = mapOf(
            "src-a" to SourceSecrets(xtreamBaseUrl = "https://a1.example.com", xtreamUsername = "ua", xtreamPassword = "pa"),
            "src-b" to SourceSecrets(
                xtreamBaseUrl = "https://b1.example.com",
                xtreamBackupBaseUrl = "https://b2.example.com",
                xtreamUsername = "ub",
                xtreamPassword = "pb",
            ),
        )
        val specs = LiveCapture.buildOrderedDvrFailoverSpecsWithSource(
            primaryChannel = primaryCh,
            primarySource = primarySrc,
            primarySecrets = secretsMap.getValue("src-a"),
            primaryUrl = "https://a1.example.com/live/ua/pa/101.ts",
            peers = listOf(backupCh to backupSrc),
            secretsForSource = { secretsMap.getValue(it) },
            globalDefaultUserAgent = "Dialbird/3.5",
        )
        val backupSpecs = specs.filter { it.sourceId == "src-b" }
        assertEquals("Both primary and mirror DNS URLs must keep backup sourceId", 2, backupSpecs.size)
        assertTrue(backupSpecs.any { "b1.example.com" in it.request.url })
        assertTrue(backupSpecs.any { "b2.example.com" in it.request.url })
    }

    // ==================== P23: Single-canonicalization HLS rewrite & traversal block ====================

    @Test
    fun p23_rewriteLocalHlsPlaylist_rewritesPlainSegmentsAndBlocksTraversal() {
        val baseDir = tempFolder.newFolder("hls-base")
        val manifest = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXTINF:6.0,
            seg_0001.ts
            #EXTINF:6.0,
            ../escape.ts
            #EXTINF:6.0,
            sub/seg_0002.ts
            #EXT-X-ENDLIST
        """.trimIndent()
        val rewritten = CompanionStreamHandler.rewriteLocalHlsPlaylist(
            manifestText = manifest,
            baseDir = baseDir,
            currentPlaylistDirRel = "",
            recordingId = "rec-1",
            partIndex = 0,
        )
        assertTrue("/api/dvr/recordings/rec-1/stream/seg_0001.ts?part=0" in rewritten)
        assertTrue("/api/dvr/recordings/rec-1/stream/sub/seg_0002.ts?part=0" in rewritten)
        assertFalse("escape.ts" in rewritten)
    }
}
