package com.dialbird.app

import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.data.ingest.SyncSummary
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.recording.PlexSmbProber
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.reminder.ReminderAlarmReceiver
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class Review391DeliveryTest {
    @Test fun incompleteIndexRemovalKeepsRepairQueued() = runBlocking {
        val events = mutableListOf<String>()
        RecordingScheduler.reconcileDeletedNasMedia(
            queueRepair = { events.add("queue") },
            removeIndex = { events.add("attempt"); false },
            clearRepair = { events.add("clear") },
        )
        assertEquals(listOf("queue", "attempt", "attempt"), events)
    }

    @Test fun reminderRetryStaysInsideLateWindowAndHonorsChannel() {
        assertFalse(ReminderAlarmReceiver.channelAllowsPosting(null))
        assertFalse(ReminderAlarmReceiver.channelAllowsPosting(0))
        assertTrue(ReminderAlarmReceiver.channelAllowsPosting(3))
        assertTrue(ReminderAlarmReceiver.isDue(1000L, 4600L))
        assertFalse(ReminderAlarmReceiver.isDue(1000L, 4601L))
        assertFalse(ReminderAlarmReceiver.isDue(4601L, 4600L))
    }

    @Test fun guideOnlyFailureRequiresRetry() {
        val empty = SyncSummary(0, 0, 0, 0, emptyList())
        val failed = PeriodicSyncWorker.withStandaloneOutcomes(empty, 2, 0)
        assertEquals(2, failed.failedSources)
        assertEquals(0, failed.syncedSources)
        val mixed = PeriodicSyncWorker.withStandaloneOutcomes(empty, 2, 1)
        assertEquals(1, mixed.failedSources)
        assertEquals(1, mixed.syncedSources)
    }

    @Test fun systemLanguageIsAuthoritativeAfterMigration() {
        assertEquals("fr", AppLocaleContext.choosePlatformTag("", "fr", false))
        assertEquals("", AppLocaleContext.choosePlatformTag("", "fr", true))
        assertNull(AppLocaleContext.choosePlatformTag(null, "fr", true))
    }

    @Test fun smbVerificationAllowsOnlyEmptyGrowingCaptureOrVerifiedRead() {
        assertFalse(PlexSmbProber.verifiedRead(true, false, 0L, 0))
        assertFalse(PlexSmbProber.verifiedRead(true, false, 10L, 0))
        assertTrue(PlexSmbProber.verifiedRead(true, true, 0L, 0))
        assertTrue(PlexSmbProber.verifiedRead(true, false, 10L, 1))
    }
}
