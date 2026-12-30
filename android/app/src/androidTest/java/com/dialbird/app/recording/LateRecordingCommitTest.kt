package com.dialbird.app.recording

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainActivity
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ModuleGatingPolicy
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.runInWriteTransaction
import com.dialbird.app.ui.RestoreDialbirdPreferencesRule
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class LateRecordingCommitTest {
    @get:Rule val restorePreferences = RestoreDialbirdPreferencesRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun futureRecordingBecomesDueWhileWaitingForRoomWriter() = runBlocking {
        if (!RecordingScheduler.hasExactAccess(context)) {
            // Drain stdout to EOF so appops finishes before re-checking exact-alarm access.
            // Do not revoke back to `default` inside the instrumented process (kills process on API 31–36).
            runCatching {
                instrumentation.uiAutomation.executeShellCommand(
                    "appops set ${context.packageName} SCHEDULE_EXACT_ALARM allow",
                ).use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { it.readBytes() }
                }
            }
        }
        assumeTrue("Exact alarms must be enabled on the test device", RecordingScheduler.hasExactAccess(context))
        val db = DialbirdDatabase.getInstance(context)
        val source = "late-commit-" + UUID.randomUUID()
        val credentials = CredentialStore.getInstance(context)
        ModuleGatingPolicy.persistModules(
            AndroidSharedPreferencesStore(context.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)),
            EnabledAppModules(iptvLive = true, sportsHub = true, dvrRecordings = true),
            configured = true,
        )
        val segment = instrumentation.context.assets.open("one-second.ts").use { it.readBytes() }
        RecorderDeviceTest.Feed(segment).use { feed ->
            ActivityScenario.launch(MainActivity::class.java).use {
                try {
                    db.playlistSourceDao().upsert(PlaylistSourceEntity(
                        source, "Late commit", "M3U_PLAYLIST", "CURATED_PASSTHROUGH", 0,
                    ))
                    credentials.setSecrets(source, SourceSecrets(playlistUrl = feed.base + "/playlist.m3u"))
                    db.channelDao().insertBatch(listOf(ChannelEntity(
                        channelId = source, sourceId = source, canonicalKey = source,
                        streamRef = feed.base + "/live.m3u8", title = "Fixture", bucket = "Sports",
                    )))
                    // Leave ample lead time after activity launch & DB seeding so slow CI emulators
                    // do not overrun item.startMs while acquiring the Room write lock.
                    val start = System.currentTimeMillis() + 6_000L
                    val item = Recording(
                        channelId = source, sourceId = source, channelTitle = "Fixture", groupKey = "Sports",
                        feedKey = source, title = "Late commit", startMs = start, endMs = start + 5_000L,
                    )
                    try {
                        // The default run controls delivery so CI need not race a vendor-specific
                        // minimum alarm interval. The opt-in run uses the actual platform timer.
                        val realAlarm = InstrumentationRegistry.getArguments().getString("lateCommitRealAlarm") == "true"
                        val committed = enqueueBehindWriter(db, item, if (realAlarm) 1_500L else 4_000L)
                        if (!realAlarm) {
                            RecordingScheduler.cancelAlarmForRecording(context, item.id)
                            delay((item.endMs + 500L - System.currentTimeMillis()).coerceAtLeast(0L))
                            deliverRecordingAlarm(context, item.id)
                        }
                        val timing = "key=${item.id.hashCode()} start=$start committed=$committed end=${item.endMs}"
                        android.util.Log.i("DialbirdDvrTiming", timing)
                        assertTrue("No recording time remained at commit. $timing", committed in start until item.endMs)
                        val dao = db.recordingDao()
                        val saved = withTimeout(25_000) {
                            var row = checkNotNull(dao.find(item.id))
                            while (row.status == Recording.SCHEDULED || row.status == Recording.ACTIVE) {
                                delay(100)
                                row = checkNotNull(dao.find(item.id))
                            }
                            row
                        }
                        assertEquals("$timing ${saved.detailCode} ${saved.detail}", Recording.COMPLETE, saved.status)
                        assertTrue("No local media. $timing", (saved.media(context)?.length() ?: 0L) > 0L)
                    } finally {
                        if (RecordingService.isRunning(item.id)) {
                            if (!RecordingService.requestStop(item.id)) {
                                context.startService(RecordingScheduler.service(context, RecordingScheduler.STOP, item.id))
                            }
                            withTimeout(15_000) { while (RecordingService.isRunning(item.id)) delay(100) }
                        }
                        db.recordingDao().find(item.id)?.let { current ->
                            assertEquals(RecordingRemoveResult.Removed, RecordingScheduler.remove(context, current))
                        }
                        assertFalse(item.directory(context).exists())
                    }
                } finally {
                    db.channelDao().deleteBySource(source)
                    db.playlistSourceDao().deleteById(source)
                    credentials.deleteSecrets(source)
                }
            }
        }
    }

    private suspend fun enqueueBehindWriter(db: DialbirdDatabase, item: Recording, remainingMs: Long): Long = coroutineScope {
        val acquired = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // Use a sibling coroutine so add() cannot inherit the writer's Room transaction.
        launch(Dispatchers.IO) {
            db.runInWriteTransaction {
                acquired.complete(Unit)
                release.await()
            }
        }
        withTimeout(10_000) { acquired.await() }
        assertTrue("Writer setup overran the fixture", System.currentTimeMillis() < item.startMs)
        // UNDISPATCHED captures the scheduler's request time before the first suspension.
        val enqueue = async(start = CoroutineStart.UNDISPATCHED) {
            RecordingScheduler.add(context, item)
            System.currentTimeMillis()
        }
        delay(item.endMs - remainingMs - System.currentTimeMillis())
        assertFalse("The writer did not hold the insert", enqueue.isCompleted)
        release.complete(Unit)
        enqueue.await()
    }
}
