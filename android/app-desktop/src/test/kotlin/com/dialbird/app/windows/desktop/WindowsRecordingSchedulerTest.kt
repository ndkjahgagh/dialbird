package com.dialbird.app.windows.desktop

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.recording.ScheduledWindowTrim
import com.dialbird.app.windows.agent.WindowsRecordingStorage
import com.dialbird.app.windows.agent.WindowsTaskScheduler
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files

class WindowsRecordingSchedulerTest {

    @Test
    fun scheduleRecordingAndAutoDvrPersistRoomRowsApplyTrimsAndEnforceConflicts() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-win-sched-").toFile()
        val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
        val prefs = WindowsPreferencesStore(paths)
        val creds = DesktopCredentialStore(paths.secretsFile)
        val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
        val createdTasks = ArrayList<String>()
        val deletedTasks = ArrayList<String>()
        val taskScheduler = WindowsTaskScheduler(
            paths = paths,
            commandRunner = { cmd ->
                when {
                    cmd.contains("/Create") -> createdTasks.add(cmd[cmd.indexOf("/TN") + 1])
                    cmd.contains("/Delete") -> deletedTasks.add(cmd[cmd.indexOf("/TN") + 1])
                }
                Result.success("OK")
            },
        )
        try {
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = "src-1",
                    name = "Test M3U",
                    sourceType = SourceType.M3U_PLAYLIST.name,
                    classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
                    maxConnections = 2,
                    enabled = true,
                ),
            )
            val scheduler = WindowsRecordingScheduler(
                paths = paths,
                prefs = prefs,
                smbSecretStore = creds,
                dbProvider = { db },
                scheduler = taskScheduler,
                secretProvider = creds,
                registerWindowsTasks = true,
            )

            val now = System.currentTimeMillis()
            val firstStart = now + 120_000L
            val firstEnd = firstStart + 600_000L
            val rec1 = scheduler.scheduleRecording(
                item = Recording(
                    id = "rec_one",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "News HD",
                    groupKey = "News",
                    feedKey = "news_hd",
                    title = "Evening News",
                    startMs = firstStart,
                    endMs = firstEnd,
                ),
                prePaddingMinutes = 1,
                postPaddingMinutes = 5,
            )

            val stored1 = db.recordingDao().find("rec_one")
            assertNotNull("scheduleRecording must persist Recording row into Room DB", stored1)
            assertEquals(Recording.SCHEDULED, stored1!!.status)
            assertEquals(1, stored1.prePaddingMinutes)
            assertEquals(5, stored1.postPaddingMinutes)
            assertEquals(rec1.startMs, stored1.startMs)
            assertEquals(rec1.endMs, stored1.endMs)
            assertTrue(createdTasks.contains(taskScheduler.recordingTaskName("rec_one")))

            // Overlapping same-channel recording without trim must be rejected.
            try {
                scheduler.scheduleRecording(
                    item = Recording(
                        id = "rec_conflict",
                        channelId = "ch-1",
                        sourceId = "src-1",
                        channelTitle = "News HD",
                        groupKey = "News",
                        feedKey = "news_hd",
                        title = "Duplicate Window",
                        startMs = firstStart + 60_000L,
                        endMs = firstEnd + 60_000L,
                    ),
                    prePaddingMinutes = 0,
                    postPaddingMinutes = 0,
                )
                fail("Overlapping same-channel recording must throw IllegalArgumentException")
            } catch (_: IllegalArgumentException) {
                assertNull(db.recordingDao().find("rec_conflict"))
            }

            // scheduleAutoDvrRecording trims rec_one's post-padding and persists rec_two cleanly.
            val secondStart = firstEnd
            val secondEnd = secondStart + 600_000L
            scheduler.scheduleAutoDvrRecording(
                item = Recording(
                    id = "rec_two",
                    channelId = "ch-1",
                    sourceId = "src-1",
                    channelTitle = "News HD",
                    groupKey = "News",
                    feedKey = "news_hd",
                    title = "Late Show",
                    startMs = secondStart,
                    endMs = secondEnd,
                ),
                prePaddingMinutes = 0,
                postPaddingMinutes = 2,
                trims = listOf(
                    ScheduledWindowTrim(
                        recordingId = "rec_one",
                        startMs = stored1.startMs,
                        endMs = firstEnd,
                        prePaddingMinutes = 1,
                        postPaddingMinutes = 0,
                        trimStart = false,
                        trimEnd = true,
                    ),
                ),
            )
            val trimmed1 = db.recordingDao().find("rec_one")!!
            assertEquals(firstEnd, trimmed1.endMs)
            assertEquals(0, trimmed1.postPaddingMinutes)
            val stored2 = db.recordingDao().find("rec_two")
            assertNotNull("scheduleAutoDvrRecording must persist Recording row into Room DB", stored2)

            // isRecordingServiceRunning reflects OS lock without blocking on DB.
            assertFalse(scheduler.isRecordingServiceRunning("rec_one"))
            WindowsRecordingStorage.tryAcquireRecordingLock(paths, "rec_one")!!.use {
                assertTrue(scheduler.isRecordingServiceRunning("rec_one"))
                assertEquals(
                    RecordingRemoveResult.BlockedActive,
                    scheduler.removeRecording(trimmed1, forceRemoveRowOnly = false),
                )
            }
            assertFalse(scheduler.isRecordingServiceRunning("rec_one"))
            val deleteDir = WindowsRecordingStorage.resolveRecordingDir(trimmed1, paths, prefs).apply { mkdirs() }
            val deletedMedia = deleteDir.resolve("part.ts").apply { writeText("remove recording and media") }
            assertEquals(
                RecordingRemoveResult.Removed,
                scheduler.removeRecording(trimmed1, forceRemoveRowOnly = false),
            )
            assertTrue(db.recordingDao().getAll().none { it.id == "rec_one" })
            assertEquals(Recording.DISMISSED, db.recordingDao().find("rec_one")?.status)
            assertFalse(deletedMedia.exists())

            val kept = requireNotNull(stored2)
            val keepDir = WindowsRecordingStorage.resolveRecordingDir(kept, paths, prefs).apply { mkdirs() }
            val keptMedia = keepDir.resolve("part.ts").apply { writeText("retain this media") }
            assertEquals(RecordingRemoveResult.Removed, scheduler.removeRecording(kept, forceRemoveRowOnly = true))
            assertTrue(db.recordingDao().getAll().none { it.id == kept.id })
            assertEquals(Recording.DISMISSED, db.recordingDao().find(kept.id)?.status)
            assertEquals("retain this media", keptMedia.readText())
            assertTrue(deletedTasks.contains(taskScheduler.recordingTaskName("rec_one")))
        } finally {
            db.close()
            tempDir.deleteRecursively()
        }
    }
}
