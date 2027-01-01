package com.dialbird.app

import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.store.CompositeJobRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Wave3ARemediationTest {

    @Test
    fun compositeJobRegistryCatchesUncaughtBackgroundExceptions() = kotlinx.coroutines.test.runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val registry = CompositeJobRegistry()
        try {
            val job1 = registry.launchKeyed(scope, "boom-keyed") {
                throw IllegalStateException("simulated DB failure")
            }
            val job2 = registry.launchTracked(scope) {
                throw IllegalStateException("simulated tracked failure")
            }
            job1.join()
            job2.join()
            assertTrue(job1.isCompleted)
            assertTrue(job2.isCompleted)
        } finally {
            registry.cancelAll()
            scope.cancel()
        }
    }

    @Test
    fun plexDeepLinkWaitsForStartupHydrationAndGuideSearchConsumesSeq() = runBlocking {
        val tmpDir = Files.createTempDirectory("dialbird-wave3a-").toFile()
        val dbFile = File(tmpDir, "test.db")
        val db: DialbirdDatabase = DialbirdDatabase.buildJvmDatabase(dbFile)
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("wave3a-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        val prefs = InMemoryPreferencesStore()
        prefs.edit(commit = true) {
            putBoolean("onboarding_completed", true)
            putBoolean("modules_configured", true)
            putBoolean("module_plex", true)
        }
        val store = DialbirdStore(
            parentScope = scope,
            prefs = prefs,
            playbackEngine = NoOpPlaybackEngine(maxMultiViewSlots = 2, failOnAcquire = true),
            dbProvider = { db },
            autoStartStartupLoads = false,
            mainImmediate = mainDisp,
            ioDispatcher = Dispatchers.IO,
            defaultDispatcher = Dispatchers.Default,
        )
        try {
            withContext(mainDisp) {
                store.onForegroundStart()
                // H37: Simulate cold start before hydration completes.
                store.startupStateHydrated = false
                store.openPlexDeepLink("machine-1", "12345")
                assertNotNull("Plex deep link must remain queued while startupStateHydrated is false", store.deepLinks.pendingDeepLink)
                assertTrue(store.deepLinks.deepLinkHeldByStartupHydration)

                store.startupStateHydrated = true
                store.deepLinks.maybeExecutePendingDeepLink()
                assertNull("Plex deep link must dispatch once startupStateHydrated becomes true", store.deepLinks.pendingDeepLink)
                assertFalse(store.deepLinks.deepLinkHeldByStartupHydration)

                // H58: openChannelSearch increments seq; consumeGuideSearchRequest marks it consumed.
                store.openChannelSearch("ESPN")
                val afterOpen = store.uiState.value
                assertTrue(afterOpen.guideSearchRequestSeq > afterOpen.guideSearchConsumedSeq)
                store.consumeGuideSearchRequest()
                val afterConsume = store.uiState.value
                assertEquals(afterConsume.guideSearchRequestSeq, afterConsume.guideSearchConsumedSeq)
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                store = store,
                onBeforeJoin = { withContext(mainDisp) { store.onCleared() } },
            )
            mainExec.shutdownNow()
            tmpDir.deleteRecursively()
        }
    }
}
