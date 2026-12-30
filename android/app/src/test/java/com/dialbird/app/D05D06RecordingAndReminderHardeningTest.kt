package com.dialbird.app

import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import androidx.work.ExistingWorkPolicy
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingReconcileWorker
import com.dialbird.app.recording.RecordingScheduler
import com.dialbird.app.recording.RecordingStorage
import com.dialbird.app.recording.SmbSizeResult
import com.dialbird.app.reminder.ReminderAlarmReceiver
import com.dialbird.app.reminder.ReminderScheduler
import com.dialbird.app.reminder.ReminderTimingAction
import com.dialbird.app.testing.InMemorySharedPreferences
import com.dialbird.app.vm.core.runIsolatedReconciliation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Permanent asserting unit tests covering Android DVR storage resilience (D04-android),
 * durable boot/alarm reconciliation & reminder scheduling (D05), and guarded trigger-epoch
 * reminder acknowledgement (D06-android).
 */
class D05D06RecordingAndReminderHardeningTest {

    // -------------------------------------------------------------------------
    // D04-android: Transient NAS outage must preserve leading NAS part 0
    // -------------------------------------------------------------------------

    @Test
    fun d04_unreachableNasPreservesLeadingNasPartSoLocalPart1NeverShiftsIntoSlot0() {
        assertTrue(
            "Transient SMB outage must preserve slot 0 for a completed recording with local spillover parts",
            RecordingStorage.shouldPreserveLeadingNasPart(
                status = Recording.COMPLETE,
                sizeResult = SmbSizeResult.Unreachable,
                internalBytes = 4L * 1024L * 1024L,
                activeBytes = 0L,
                minBytes = RecordingStorage.CHASE_PLAY_MIN_BYTES,
                hasInternalParts = true,
            ),
        )
        assertTrue(
            "Transient SMB outage must preserve slot 0 for an active recording when enough media is buffered",
            RecordingStorage.shouldPreserveLeadingNasPart(
                status = Recording.ACTIVE,
                sizeResult = SmbSizeResult.Unreachable,
                internalBytes = 512L * 1024L,
                activeBytes = 1024L * 1024L,
                minBytes = RecordingStorage.CHASE_PLAY_MIN_BYTES,
                hasInternalParts = true,
            ),
        )
        assertFalse(
            "Definitive SMB NotFound drops missing NAS part",
            RecordingStorage.shouldPreserveLeadingNasPart(
                status = Recording.COMPLETE,
                sizeResult = SmbSizeResult.NotFound,
                internalBytes = 4L * 1024L * 1024L,
                activeBytes = 0L,
                minBytes = RecordingStorage.CHASE_PLAY_MIN_BYTES,
                hasInternalParts = true,
            ),
        )
        assertTrue(
            "Confirmed Found NAS file >= 188 B is preserved",
            RecordingStorage.shouldPreserveLeadingNasPart(
                status = Recording.COMPLETE,
                sizeResult = SmbSizeResult.Found(1024L * 1024L),
                internalBytes = 0L,
                activeBytes = 0L,
                minBytes = RecordingStorage.CHASE_PLAY_MIN_BYTES,
                hasInternalParts = false,
            ),
        )
        assertFalse(
            "Confirmed Found NAS file smaller than a single TS packet is rejected",
            RecordingStorage.shouldPreserveLeadingNasPart(
                status = Recording.COMPLETE,
                sizeResult = SmbSizeResult.Found(64L),
                internalBytes = 0L,
                activeBytes = 0L,
                minBytes = RecordingStorage.CHASE_PLAY_MIN_BYTES,
                hasInternalParts = false,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // D05: Recovery allowlist, isBootAction split, durable reconcile marker
    // -------------------------------------------------------------------------

    @Test
    fun d05_recoveryAllowlistAndBootActionSplitDistinguishRebootFromTimeAndAlarmPermissionChanges() {
        val allowlisted = listOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )
        for (action in allowlisted) {
            assertTrue("Expected allowlisted recovery action: $action", RecordingScheduler.isAllowlistedRecoverySystemAction(action))
        }
        assertFalse(RecordingScheduler.isAllowlistedRecoverySystemAction(null))
        assertFalse(RecordingScheduler.isAllowlistedRecoverySystemAction(""))
        assertFalse(RecordingScheduler.isAllowlistedRecoverySystemAction("com.example.invalid.SPOOF_ACTION"))
        assertFalse(RecordingScheduler.isAllowlistedRecoverySystemAction(RecordingScheduler.START))

        assertTrue(RecordingScheduler.isBootSystemAction(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(RecordingScheduler.isBootSystemAction(Intent.ACTION_TIME_CHANGED))
        assertFalse(RecordingScheduler.isBootSystemAction(Intent.ACTION_TIMEZONE_CHANGED))
        assertFalse(RecordingScheduler.isBootSystemAction(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertFalse(RecordingScheduler.isBootSystemAction(AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED))

        val now = 1_700_000_000_000L
        val activeStart = now - 60_000L
        val activeEnd = now + 600_000L

        assertEquals(
            "BOOT_COMPLETED with afterBoot=true waits for foreground",
            RecordingScheduler.BootOrAlarmRecoveryAction.WAIT_FOR_FOREGROUND,
            RecordingScheduler.decideRecoveryAction(
                systemAction = Intent.ACTION_BOOT_COMPLETED,
                startMs = activeStart,
                endMs = activeEnd,
                nowMs = now,
                afterBoot = true,
            ),
        )
        assertEquals(
            "TIME_CHANGED must NOT classify an active recording as reboot-interrupted",
            RecordingScheduler.BootOrAlarmRecoveryAction.START_SPECIAL_USE,
            RecordingScheduler.decideRecoveryAction(
                systemAction = Intent.ACTION_TIME_CHANGED,
                startMs = activeStart,
                endMs = activeEnd,
                nowMs = now,
                afterBoot = true,
            ),
        )
        assertEquals(
            "TIMEZONE_CHANGED must NOT classify an active recording as reboot-interrupted",
            RecordingScheduler.BootOrAlarmRecoveryAction.START_SPECIAL_USE,
            RecordingScheduler.decideRecoveryAction(
                systemAction = Intent.ACTION_TIMEZONE_CHANGED,
                startMs = activeStart,
                endMs = activeEnd,
                nowMs = now,
                afterBoot = true,
            ),
        )
        assertEquals(
            "EXACT_ALARM permission restoration must NOT classify an active recording as reboot-interrupted",
            RecordingScheduler.BootOrAlarmRecoveryAction.START_SPECIAL_USE,
            RecordingScheduler.decideRecoveryAction(
                systemAction = AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
                startMs = activeStart,
                endMs = activeEnd,
                nowMs = now,
                afterBoot = true,
            ),
        )
        assertEquals(
            RecordingScheduler.BootOrAlarmRecoveryAction.REARM_FUTURE,
            RecordingScheduler.decideRecoveryAction(
                systemAction = Intent.ACTION_BOOT_COMPLETED,
                startMs = now + 60_000L,
                endMs = now + 600_000L,
                nowMs = now,
                afterBoot = true,
            ),
        )
        assertEquals(
            RecordingScheduler.BootOrAlarmRecoveryAction.EXPIRE,
            RecordingScheduler.decideRecoveryAction(
                systemAction = Intent.ACTION_BOOT_COMPLETED,
                startMs = now - 600_000L,
                endMs = now - 1_000L,
                nowMs = now,
                afterBoot = true,
            ),
        )
    }

    @Test
    fun d05_needsRecordingReconcileMarkerPersistsAndClearsCleanlyAndWorkerExpeditedPolicyMatchesApi31() {
        val prefs = InMemorySharedPreferences()
        val ctx = PrefsContext(prefs)

        assertFalse(RecordingScheduler.needsRecordingReconcile(ctx))
        assertNull(RecordingScheduler.readPendingReconcileAction(ctx))

        RecordingScheduler.markNeedsRecordingReconcile(ctx, Intent.ACTION_BOOT_COMPLETED)
        assertTrue(RecordingScheduler.needsRecordingReconcile(ctx))
        assertEquals(Intent.ACTION_BOOT_COMPLETED, RecordingScheduler.readPendingReconcileAction(ctx))

        RecordingScheduler.clearNeedsRecordingReconcile(ctx)
        assertFalse(RecordingScheduler.needsRecordingReconcile(ctx))
        assertNull(RecordingScheduler.readPendingReconcileAction(ctx))

        assertTrue(RecordingReconcileWorker.shouldUseExpeditedReconcile(Build.VERSION_CODES.S))
        assertFalse(RecordingReconcileWorker.shouldUseExpeditedReconcile(Build.VERSION_CODES.R))
        assertEquals("dialbird_recording_reconcile", RecordingReconcileWorker.UNIQUE_RECONCILE_WORK_NAME)
    }

    @Test
    fun d05_earlyWakeupOrPostponedReminderIsRearmedAndDeliveryWorkUsesAppendOrReplace() {
        val nowSec = 1_700_000_000L
        assertEquals(
            "Reminder more than 15 s in the future must be re-armed instead of dropped",
            ReminderTimingAction.REARM_FUTURE,
            ReminderAlarmReceiver.classifyReminderTiming(
                triggerEpochSec = nowSec + ReminderAlarmReceiver.EARLY_WAKEUP_REARM_THRESHOLD_SEC + 60L,
                nowSec = nowSec,
            ),
        )
        assertEquals(
            "Even a slightly early alarm wakeup must be re-armed rather than dropped",
            ReminderTimingAction.REARM_FUTURE,
            ReminderAlarmReceiver.classifyReminderTiming(triggerEpochSec = nowSec + 5L, nowSec = nowSec),
        )
        assertEquals(
            ReminderTimingAction.DUE,
            ReminderAlarmReceiver.classifyReminderTiming(triggerEpochSec = nowSec, nowSec = nowSec),
        )
        assertEquals(
            ReminderTimingAction.DUE,
            ReminderAlarmReceiver.classifyReminderTiming(
                triggerEpochSec = nowSec - ReminderScheduler.MAX_LATE_WINDOW_SEC,
                nowSec = nowSec,
            ),
        )
        assertEquals(
            ReminderTimingAction.EXPIRED,
            ReminderAlarmReceiver.classifyReminderTiming(
                triggerEpochSec = nowSec - ReminderScheduler.MAX_LATE_WINDOW_SEC - 1L,
                nowSec = nowSec,
            ),
        )
        // Preserve existing isDue boundary contract
        assertTrue(ReminderAlarmReceiver.isDue(1_000L, 4_600L))
        assertFalse(ReminderAlarmReceiver.isDue(1_000L, 4_601L))
        assertFalse(ReminderAlarmReceiver.isDue(4_601L, 4_600L))

        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, ReminderScheduler.DELIVERY_WORK_POLICY)
    }

    @Test
    fun d05_isolatedReconciliationAlwaysRunsRemindersWhenRecordingsFailButRethrowsCancellation() = runBlocking {
        var recordedFailure: Throwable? = null
        var remindersRan = false
        runIsolatedReconciliation(
            reconcileRecordings = { throw IllegalStateException("transient Room lock") },
            onRecordingsFailure = { recordedFailure = it },
            reconcileReminders = { remindersRan = true },
        )
        assertNotNull(recordedFailure)
        assertTrue(recordedFailure is IllegalStateException)
        assertTrue("Reminder reconciliation must still run after recording reconciliation throws", remindersRan)

        var failureCallbackCalled = false
        var remindersRanOnCancel = false
        var caughtCancel = false
        try {
            runIsolatedReconciliation(
                reconcileRecordings = { throw CancellationException("cancelled") },
                onRecordingsFailure = { failureCallbackCalled = true },
                reconcileReminders = { remindersRanOnCancel = true },
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate", caughtCancel)
        assertFalse(failureCallbackCalled)
        assertFalse(remindersRanOnCancel)
    }

    // -------------------------------------------------------------------------
    // D06-android: Trigger-epoch deep-link extraction & conditional fire guard
    // -------------------------------------------------------------------------

    @Test
    fun d06_reminderDeepLinkPreservesTriggerEpochSecAndHandlesLegacyIntentsWithoutExtra() {
        assertEquals(
            ReminderScheduler.EXTRA_REMINDER_TRIGGER_EPOCH_SEC,
            ReminderAlarmReceiver.EXTRA_REMINDER_TRIGGER_EPOCH_SEC,
        )
        assertEquals(
            1_750_000_000L,
            ReminderAlarmReceiver.extractReminderTriggerEpochSecRaw(hasExtra = true, rawValue = 1_750_000_000L),
        )
        assertNull(ReminderAlarmReceiver.extractReminderTriggerEpochSecRaw(hasExtra = false, rawValue = 1_750_000_000L))
        assertNull(ReminderAlarmReceiver.extractReminderTriggerEpochSecRaw(hasExtra = true, rawValue = 0L))
        assertNull(ReminderAlarmReceiver.extractReminderTriggerEpochSecRaw(hasExtra = true, rawValue = -1L))

        val parsedWithTrigger = DeepLinkAndSearchRouter.parseReminderDeepLinkExtras(
            action = ReminderAlarmReceiver.ACTION_WATCH_REMINDER,
            reminderIdExtra = "rem-game-42",
            encodedSchemeSpecificPart = null,
            channelIdExtra = "ch-espn",
            gameIdExtra = "game-42",
            hasTriggerExtra = true,
            rawTriggerEpochSec = 1_750_000_900L,
        )
        assertNotNull(parsedWithTrigger)
        assertEquals("rem-game-42", parsedWithTrigger!!.reminderId)
        assertEquals("ch-espn", parsedWithTrigger.channelId)
        assertEquals("game-42", parsedWithTrigger.gameId)
        assertEquals(1_750_000_900L, parsedWithTrigger.expectedTriggerEpochSec)

        val parsedLegacy = DeepLinkAndSearchRouter.parseReminderDeepLinkExtras(
            action = ReminderAlarmReceiver.ACTION_WATCH_REMINDER,
            reminderIdExtra = null,
            encodedSchemeSpecificPart = "rem%20legacy",
            channelIdExtra = "ch-1",
            gameIdExtra = null,
            hasTriggerExtra = false,
            rawTriggerEpochSec = -1L,
        )
        assertNotNull(parsedLegacy)
        assertEquals("rem legacy", parsedLegacy!!.reminderId)
        assertNull("Legacy notifications without extra must keep expectedTriggerEpochSec = null", parsedLegacy.expectedTriggerEpochSec)

        assertNull(
            DeepLinkAndSearchRouter.parseReminderDeepLinkExtras(
                action = Intent.ACTION_VIEW,
                reminderIdExtra = "rem-1",
                encodedSchemeSpecificPart = null,
                channelIdExtra = "ch-1",
                gameIdExtra = "",
                hasTriggerExtra = true,
                rawTriggerEpochSec = 1_750_000_900L,
            ),
        )
    }

    private class PrefsContext(
        private val prefs: SharedPreferences,
    ) : Application() {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }
}
