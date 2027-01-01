package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ModulePreferenceKeys
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.store.StoreBootstrapCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WaveP21BStoreTest {

    @Test
    fun m198_integrityQuickCheckPolicyRespectsCleanShutdownAndInterval() {
        val now = 1_700_000_000_000L
        assertFalse(
            StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(
                hadCleanShutdown = true,
                lastCheckAtMs = now - 3L * 86_400_000L,
                nowMs = now,
            ),
        )
        assertTrue(
            StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(
                hadCleanShutdown = false,
                lastCheckAtMs = now - 60_000L,
                nowMs = now,
            ),
        )
        assertTrue(
            StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(
                hadCleanShutdown = true,
                lastCheckAtMs = now - StoreBootstrapCoordinator.QUICK_CHECK_INTERVAL_MS,
                nowMs = now,
            ),
        )
        assertTrue(
            StoreBootstrapCoordinator.shouldRunIntegrityQuickCheck(
                hadCleanShutdown = true,
                lastCheckAtMs = 0L,
                nowMs = now,
            ),
        )
    }

    @Test
    fun m195_p42_singleCharSkipsEpgScanAndCombinedSearchReturnsBoth() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-p21b-m195-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep21b-m195")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) { putBoolean("onboarding_completed", true) }
        }
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = NoOpPlaybackEngine(maxMultiViewSlots = 2),
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                val nowSec = store.storePlatform.currentTimeMs() / 1000L
                val src = PlaylistSourceEntity(
                    id = "s1",
                    name = "Main",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.entries.first().name,
                    priority = 1,
                    enabled = true,
                )
                val ch = ChannelEntity(
                    channelId = "c1",
                    sourceId = "s1",
                    streamRef = "https://cdn.example.com/1.ts",
                    tvgIdLower = "espn.us",
                    title = "ESPN HD",
                    bucket = "US Sports",
                    visibility = "visible",
                )
                db.playlistSourceDao().upsert(src)
                db.epgProgramDao().insertBatch(
                    listOf(
                        EpgProgramEntity(
                            sourceId = "s1",
                            tvgIdLower = "espn.us",
                            startEpochSec = nowSec - 600L,
                            endEpochSec = nowSec + 3000L,
                            title = "Monday Night Football",
                        ),
                    ),
                )
                store.uiStateHolder.update { cur ->
                    cur.copy(
                        sources = listOf(src),
                        visibleChannels = listOf(ch),
                        allEnabledChannels = listOf(ch),
                    )
                }

                // 1-character query must skip programme LIKE scan.
                assertTrue(store.searchGuidePrograms("o").isEmpty())

                // 2+ char infix query finds match via streamed LIKE fallback and combined search populates liveNowHits too.
                val combined = store.searchGuideProgramsAndLiveNow("ball")
                assertEquals(1, combined.programHits.size)
                assertEquals("Monday Night Football", combined.programHits.first().program.title)
                assertEquals(1, combined.liveNowHits.size)
                assertEquals("c1", combined.liveNowHits.first().channel.channelId)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun m213_desktopWindowHiddenUpdatesVisibilityAndRespectsPopOut() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-p21b-m213-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(File(tmpDir, "test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wavep21b-m213")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore().apply {
            edit(commit = true) { putBoolean("onboarding_completed", true) }
        }
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            dbProvider = { db },
            playbackEngine = NoOpPlaybackEngine(maxMultiViewSlots = 2),
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                store.onForegroundStart()
                assertTrue(store.uiState.value.isHostWindowVisible)

                // Hidden with pop-out playback elsewhere stays visible.
                store.setHostWindowHidden(hidden = true, playbackVisibleElsewhere = true)
                assertTrue(store.uiState.value.isHostWindowVisible)

                // Hidden with no pop-out marks window not visible.
                store.setHostWindowHidden(hidden = true, playbackVisibleElsewhere = false)
                assertFalse(store.uiState.value.isHostWindowVisible)

                // Restored marks window visible again.
                store.setHostWindowHidden(hidden = false, playbackVisibleElsewhere = false)
                assertTrue(store.uiState.value.isHostWindowVisible)
            }
        } finally {
            closeDatabaseAfterWork(scope, db, store = store, onBeforeJoin = { withContext(mainDisp) { store.onCleared() } })
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }
}
