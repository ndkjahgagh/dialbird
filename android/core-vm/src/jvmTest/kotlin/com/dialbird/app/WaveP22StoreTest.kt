package com.dialbird.app

import com.dialbird.app.data.config.EditorApplyResult
import com.dialbird.app.data.config.EditorCatalogPayload
import com.dialbird.app.data.config.EditorChannelPatch
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.LanPlaylistEditorHandler
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WaveP22StoreTest {

    @Test
    fun offlineMaxStoragePrefHelpersReadAndClampGbAndLegacyBytes() {
        val prefs = InMemoryPreferencesStore()
        assertEquals(0, DialbirdStore.readStoredOfflineMaxStorageGb(prefs))
        assertEquals(0L, DialbirdStore.readStoredOfflineMaxStorageBytes(prefs))

        prefs.edit(commit = true) {
            putInt(DialbirdStore.PREF_OFFLINE_MAX_STORAGE_GB, 25)
        }
        assertEquals(25, DialbirdStore.readStoredOfflineMaxStorageGb(prefs))
        assertEquals(25L * 1024L * 1024L * 1024L, DialbirdStore.readStoredOfflineMaxStorageBytes(prefs))

        // Legacy explicit bytes fallback
        val legacyPrefs = InMemoryPreferencesStore()
        legacyPrefs.edit(commit = true) {
            putLong(DialbirdStore.PREF_OFFLINE_MAX_STORAGE_BYTES, 10L * 1024L * 1024L * 1024L)
        }
        assertEquals(10, DialbirdStore.readStoredOfflineMaxStorageGb(legacyPrefs))
        assertEquals(10L * 1024L * 1024L * 1024L, DialbirdStore.readStoredOfflineMaxStorageBytes(legacyPrefs))
    }

    @Test
    fun channelPrefDaoGetByIdsAndLanEditorAcceptBulkBatch() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-p22-p44-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        try {
            val prefDao = db.channelPrefDao()
            val seed = (1..30).map { i ->
                ChannelPrefEntity(channelId = "ch-$i", hidden = i % 2 == 0)
            }
            prefDao.upsertAll(seed)
            val fetched = prefDao.getByIds(listOf("ch-1", "ch-2", "ch-15", "ch-999"))
            assertEquals(setOf("ch-1", "ch-2", "ch-15"), fetched.map { it.channelId }.toSet())
        } finally {
            db.close()
            tmpDir.deleteRecursively()
        }

        // P44: Verify LanPlaylistEditorHandler accepts 1,500-patch bulk batch (previously capped at 250).
        var appliedCount = 0
        val handler = LanPlaylistEditorHandler(
            isParentalRestricted = { false },
            loadCatalogSnapshot = {
                EditorCatalogPayload(
                    ok = true,
                    channels = emptyList(),
                    groups = emptyList(),
                    extraEpgs = emptyList(),
                )
            },
            applyChannelEdits = { patches ->
                appliedCount = patches.size
                EditorApplyResult(ok = true, updated = patches.size, message = "ok")
            },
            applyGroupEdits = { EditorApplyResult(ok = true, updated = it.size, message = "ok") },
            addExtraEpg = { _, _ -> "ok" },
            toggleExtraEpg = {},
            removeExtraEpg = {},
            triggerEpgSync = { "ok" },
            resolveProbeTargets = { emptyMap() },
        )
        val patches = (1..1_500).map { i -> EditorChannelPatch(channelId = "c$i", hidden = true) }
        val payload = """{"patches":${Json.encodeToString(patches)}}"""
        val (status, _) = handler.handlePatchChannels(payload)
        assertEquals(200, status)
        assertEquals(1_500, appliedCount)
        assertTrue(appliedCount > 250)
    }
}
