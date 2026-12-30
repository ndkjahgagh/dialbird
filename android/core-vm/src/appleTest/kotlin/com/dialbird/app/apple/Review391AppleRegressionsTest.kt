package com.dialbird.app.apple

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.player.PlaybackEnginePreference
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.player.VideoDecoderMode
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingRemoveResult
import com.dialbird.app.vm.ReminderController
import com.dialbird.app.vm.ReminderHost
import com.dialbird.app.vm.ReminderProgrammePolicy
import com.dialbird.app.vm.ToastController
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.followRuleId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory

/**
 * Pure Apple/KMP regression tests covering `VM-H-17` (Apple system-delivered reminder gating under
 * `ParentalGate.forExternalLauncher` + `ReminderProgrammePolicy`) and `VM-H-01` follow-ID parsing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Review391AppleRegressionsTest {

    @Test
    fun dolbyVisionRequiresBothTheCurrentDisplayAndAnEligibleDecoderOnPhoneAndTv() {
        for (isTv in listOf(false, true)) {
            var display = true
            var config: PlayerEngineConfig? = null
            val host = AppleStorePlatformHost(
                prefs = AppleUserDefaultsPreferencesStore(),
                isTvDeviceFlag = isTv,
                appVersion = "test",
                supportsPip = false,
                dolbyVisionAvailable = { appleDolbyVisionAvailable(config) { display } },
            )
            fun supported() = host.deviceCapabilities().supportsDolbyVisionDisplay

            assertFalse(supported())
            val hardware = PlayerEngineConfig()
            config = hardware
            assertTrue(supported())
            display = false
            assertFalse(supported())
            display = true
            config = hardware.copy(playbackEnginePreference = PlaybackEnginePreference.COMPATIBILITY)
            assertFalse(supported())
            config = hardware.copy(videoDecoderMode = VideoDecoderMode.SOFTWARE)
            assertFalse(supported())
            config = hardware.copy(playbackEnginePreference = PlaybackEnginePreference.PRIMARY)
            assertTrue(supported())
        }
    }

    @OptIn(ExperimentalForeignApi::class)
    @Test
    fun staleCompanionCancellationCannotDetachAnActiveOrFinishedRecording() = runTest {
        val booking = Recording(
            channelId = "channel", sourceId = "source", channelTitle = "Channel",
            groupKey = "", feedKey = "", title = "Film", startMs = 1L, endMs = 2L,
        )
        val path = NSTemporaryDirectory().trimEnd('/') + "/dialbird-${booking.id}.db"
        val db = DialbirdDatabase.buildAppleDatabase(dbPath = path)
        try {
            val dvr = AppleDvrPlatform(AppleUserDefaultsPreferencesStore(), dbProvider = { db })
            val dao = db.recordingDao()
            for (status in listOf(Recording.ACTIVE, Recording.COMPLETE, Recording.PARTIAL)) {
                val current = booking.copy(status = status)
                dao.upsert(current)
                for (force in listOf(false, true)) {
                    assertEquals(RecordingRemoveResult.BlockedActive, dvr.removeRecording(booking, force))
                    assertEquals(current, dao.find(booking.id))
                }
            }
            dao.upsert(booking)
            assertEquals(RecordingRemoveResult.Removed, dvr.removeRecording(booking, forceRemoveRowOnly = true))
            assertNull(dao.find(booking.id))
        } finally {
            db.close()
            for (suffix in listOf("", "-wal", "-shm")) {
                NSFileManager.defaultManager.removeItemAtPath(path + suffix, error = null)
            }
        }
    }

    private class InMemoryUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    @Test
    fun appleSystemDeliveredReminderChecksForExternalLauncherAndProgrammeRating() = runTest {
        val disp = StandardTestDispatcher(testScheduler)
        val channel = ChannelEntity(
            channelId = "ch-apple-h17",
            sourceId = "src-apple",
            streamRef = "https://example.com/live.m3u8",
            tvgId = "apple.h17",
            tvgIdLower = "apple.h17",
            title = "Apple Guide Channel",
            visibility = "visible",
        )
        val nowSec = 1_800_000_000L
        val safeReminder = ReminderEntity(
            reminderId = "epg_${channel.channelId}_${nowSec + 3_600L}",
            title = "Family Show",
            channelId = channel.channelId,
            triggerEpochSec = nowSec + 3_600L,
        )
        val matureReminder = ReminderEntity(
            reminderId = "epg_${channel.channelId}_${nowSec + 7_200L}",
            title = "Mature Drama",
            channelId = channel.channelId,
            triggerEpochSec = nowSec + 7_200L,
        )
        val ratingsByReminderId = mapOf(
            safeReminder.reminderId to "TV-G",
            matureReminder.reminderId to "TV-MA",
        )
        val persisted = LinkedHashMap<String, ReminderEntity>().apply {
            put(safeReminder.reminderId, safeReminder)
            put(matureReminder.reminderId, matureReminder)
        }
        val scheduled = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val observedRules = mutableListOf<ParentRules>()

        // Temporarily unlocked parental rules: Apple UNUserNotificationCenter delivers without app code,
        // so ReminderController must apply ParentalGate.forExternalLauncher (forcing unlocked = false).
        val unlockedRules = ParentRules(enabled = true, unlocked = true, maxRating = "TV-PG")
        val ui = InMemoryUi(
            MainUiState(
                parent = unlockedRules,
                reminders = listOf(safeReminder, matureReminder),
            ),
        )
        val alarms = object : ReminderAlarms {
            override val deliversWithoutAppCode: Boolean = true
            override var activeBannerReminderId: String? = null
            override fun schedule(reminder: ReminderEntity): Boolean {
                scheduled += reminder.reminderId
                return true
            }
            override fun cancel(reminderId: String) {
                cancelled += reminderId
            }
            override fun postNotificationNow(reminder: ReminderEntity): Boolean = true
            override fun parentRules(): ParentRules = unlockedRules
            override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) = Unit
            override fun registerForegroundHandler(handler: ((String) -> Boolean)?) = Unit
        }
        val storePort = object : ReminderStore {
            override suspend fun pruneExpired(cutoffSec: Long) = Unit
            override suspend fun getById(reminderId: String): ReminderEntity? = persisted[reminderId]
            override suspend fun upsert(reminder: ReminderEntity) {
                persisted[reminder.reminderId] = reminder
            }
            override suspend fun markFired(reminderId: String) {
                persisted[reminderId]?.let { persisted[reminderId] = it.copy(fired = true) }
            }
            override suspend fun deleteById(reminderId: String) {
                persisted.remove(reminderId)
            }
            override suspend fun channelById(channelId: String): ChannelEntity? =
                if (channelId == channel.channelId) channel else null
            override suspend fun customGroupFor(channelId: String): String? = null
        }
        val host = object : ReminderHost {
            override fun isHostForeground(): Boolean = true
            override fun isSavedRecordingOpen(): Boolean = false
            override fun enabledChannel(channelId: String): ChannelEntity? =
                if (channelId == channel.channelId) channel else null
            override fun hasEnabledChannel(channelId: String): Boolean = channelId == channel.channelId
            override fun allowsChannelId(channelId: String): Boolean = channelId == channel.channelId
            override fun allowsStoredChannel(channel: ChannelEntity, customGroup: String?): Boolean = true
            override suspend fun allowsProgramme(reminder: ReminderEntity, rules: ParentRules): Boolean {
                observedRules += rules
                val rating = ratingsByReminderId[reminder.reminderId].orEmpty()
                return rating.isNotBlank() && ParentalGate.allowsRating(rating, rules)
            }
            override fun tune(channel: ChannelEntity, gameId: String?) = Unit
        }

        val parentScope = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + disp)
        val controller = ReminderController(
            parent = parentScope,
            ui = ui,
            host = host,
            store = storePort,
            alarms = alarms,
            toasts = ToastController(parentScope, mainImmediate = disp),
            strings = KeyTokenStrings,
            ioDispatcher = disp,
            mainImmediate = disp,
            nowMs = { nowSec * 1000L },
        )
        try {
            assertNull(controller.registerPersistedReminder(matureReminder))
            assertFalse(matureReminder.reminderId in scheduled)
            assertTrue(matureReminder.reminderId in cancelled)
            assertTrue(observedRules.isNotEmpty())
            assertTrue(observedRules.all { !it.unlocked }, "forExternalLauncher must strip unlocked=true before programme check")

            assertEquals(true, controller.registerPersistedReminder(safeReminder))
            assertTrue(safeReminder.reminderId in scheduled)

            // Reconciling after cold start must withdraw TV-MA and re-register TV-G.
            scheduled.clear()
            cancelled.clear()
            controller.onStoredRemindersLoaded(listOf(safeReminder, matureReminder))
            controller.reconcileDeliveryAccess()
            advanceUntilIdle()
            assertTrue(matureReminder.reminderId in cancelled)
            assertFalse(matureReminder.reminderId in scheduled)
            assertTrue(safeReminder.reminderId in scheduled)
        } finally {
            controller.onCleared()
            parentScope.cancel()
        }
    }

    @Test
    fun appleFollowReminderLeadTimeNeedsRatingUnderExternalLauncherRules() {
        val providerStart = 1_800_003_600L
        val reminder = ReminderEntity(
            reminderId = "follow_rule_42_ch_kids_1_$providerStart",
            title = "Cartoon Hour",
            channelId = "ch_kids_1",
            triggerEpochSec = providerStart - 600L,
        )
        assertEquals("rule_42", reminder.followRuleId())
        val unlockedParent = ParentRules(enabled = true, unlocked = true, maxRating = "TV-PG")
        val externalRules = ParentalGate.forExternalLauncher(unlockedParent)
        assertFalse(externalRules.unlocked)
        assertTrue(ReminderProgrammePolicy.needsRating(reminder, externalRules))
    }
}
