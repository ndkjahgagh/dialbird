package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.ReminderBannerState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.app.vm.core.UiStateAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ReminderControllerTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest fun setUp() { Dispatchers.setMain(dispatcher) }
    @AfterTest fun tearDown() { Dispatchers.resetMain() }

    private class FakeUi(initial: MainUiState = MainUiState()) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class FakeHost : ReminderHost {
        var foreground = true
        var savedRecording = false
        var allows = true
        var windowHidden = false
        val blockedChannels = mutableSetOf<String>()
        val storedOnlyChannels = mutableSetOf<String>()
        val channels = mutableMapOf<String, ChannelEntity>()
        val tuned = mutableListOf<Pair<String, String?>>()
        override fun isHostForeground() = foreground
        override fun isHostWindowHidden() = windowHidden
        override fun isSavedRecordingOpen() = savedRecording
        override fun enabledChannel(channelId: String) = channels[channelId]
        override fun hasEnabledChannel(channelId: String) = channels.containsKey(channelId)
        override fun allowsChannelId(channelId: String) =
            allows && channelId !in blockedChannels && channelId !in storedOnlyChannels
        override fun allowsStoredChannel(channel: ChannelEntity, customGroup: String?) =
            allows && channel.channelId !in blockedChannels
        override fun tune(channel: ChannelEntity, gameId: String?) { tuned += channel.channelId to gameId }
    }

    private class FakeStore : ReminderStore {
        val rows = mutableMapOf<String, ReminderEntity>()
        val channels = mutableMapOf<String, ChannelEntity>()
        val pruned = mutableListOf<Long>()
        val deleted = mutableListOf<String>()
        override suspend fun pruneExpired(cutoffSec: Long) { pruned += cutoffSec }
        override suspend fun getById(reminderId: String) = rows[reminderId]
        override suspend fun upsert(reminder: ReminderEntity) { rows[reminder.reminderId] = reminder }
        override suspend fun markFired(reminderId: String) {
            rows[reminderId]?.let { rows[reminderId] = it.copy(fired = true) }
        }
        override suspend fun deleteById(reminderId: String) { deleted += reminderId; rows.remove(reminderId) }
        override suspend fun channelById(channelId: String) = channels[channelId]
        override suspend fun customGroupFor(channelId: String): String? = null
    }

    private class FakeAlarms : ReminderAlarms {
        var exact = true
        var warnsInexact = true
        var postResult = true
        var rules = ParentRules()
        val scheduled = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val notified = mutableListOf<String>()
        var idHandler: ((String) -> Boolean)? = null
        var entityHandler: ((ReminderEntity) -> Boolean)? = null
        override var deliversWithoutAppCode = false
        var authorization: CompletableDeferred<Unit>? = null
        override fun schedule(reminder: ReminderEntity): Boolean { scheduled += reminder.reminderId; return exact }
        override suspend fun scheduleConfirmed(reminder: ReminderEntity): Boolean {
            authorization?.await()
            return schedule(reminder)
        }
        override fun cancel(reminderId: String) { cancelled += reminderId }
        override fun postNotificationNow(reminder: ReminderEntity): Boolean {
            notified += reminder.reminderId
            return postResult
        }
        override fun parentRules() = rules
        override fun warnsOnInexactAlarm(): Boolean = warnsInexact
        override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) { entityHandler = handler }
        override fun registerForegroundHandler(handler: ((String) -> Boolean)?) {
            idHandler = handler
            if (handler == null) entityHandler = null
        }
        override var activeBannerReminderId: String? = null
    }

    private object FakeStrings : Strings {
        override fun str(key: VmStringKey, vararg args: Any) = "${key.name}:${args.joinToString(",")}"
        override fun quantity(key: VmPluralKey, count: Int, vararg args: Any) = "${key.name}#$count"
    }

    private class Env(
        val c: ReminderController,
        val parent: CoroutineScope,
        val ui: FakeUi,
        val host: FakeHost,
        val store: FakeStore,
        val alarms: FakeAlarms,
        val toasts: ToastController,
    )

    private fun TestScope.env(
        warnsOnInexact: Boolean = true,
        nowMs: () -> Long = { testScheduler.currentTime + NOW_BASE_MS },
    ): Env {
        // A child of runTest's backgroundScope. runTest cancels that scope as soon as the body
        // ends, normally or through a failed assertion, so a watcher loop that is still running
        // (delay(10_000) while foreground) cannot keep the virtual-time drain spinning and hang the
        // Gradle test worker. The explicit e.parent.cancel() calls in the tests stay for clarity.
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val ui = FakeUi(); val host = FakeHost(); val store = FakeStore(); val alarms = FakeAlarms().apply { warnsInexact = warnsOnInexact }
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        val c = ReminderController(
            parent, ui, host, store, alarms, toasts, FakeStrings,
            ioDispatcher = dispatcher, mainImmediate = dispatcher, nowMs = nowMs,
        )
        return Env(c, parent, ui, host, store, alarms, toasts)
    }

    private fun channel(id: String) =
        ChannelEntity(channelId = id, sourceId = "src", title = "Title $id", tvgIdLower = id, streamRef = "https://x/$id.ts")

    private fun reminder(id: String, channelId: String = "ch1", trigger: Long = NOW_BASE_MS / 1000L, gameId: String = "") =
        ReminderEntity(reminderId = id, title = "T $id", subtitle = "sub", channelId = channelId, gameId = gameId, triggerEpochSec = trigger)

    @Test fun scheduleUpsertsSchedulesAndToastsSet() = runTest(dispatcher) {
        val e = env()
        e.c.scheduleReminder("Show", "s", "ch1", "", 1_000L)
        runCurrent()
        assertTrue(e.store.rows.containsKey("epg_ch1_1000"))
        assertEquals(listOf("epg_ch1_1000"), e.alarms.scheduled)
        assertEquals("${VmStringKey.ERR_REMINDER_SET}:Show", e.toasts.state.value?.message)
        e.parent.cancel()
    }

    @Test fun scheduleGameReminderUsesGameId() = runTest(dispatcher) {
        val e = env()
        e.c.scheduleReminder("Game", "s", "", "401", 1_000L)
        runCurrent()
        assertTrue(e.store.rows.containsKey("game_401"))
        e.parent.cancel()
    }

    @Test fun inexactAlarmWarnsOnceOnSPlusThenFallsBackToSetToast() = runTest(dispatcher) {
        val e = env(warnsOnInexact = true)
        e.alarms.exact = false
        e.c.scheduleReminder("A", "s", "ch1", "", 1L); runCurrent()
        assertEquals("${VmStringKey.RECORDINGS_ALARM_PERMISSION_PROMPT}:", e.toasts.state.value?.message)
        e.c.scheduleReminder("B", "s", "ch1", "", 2L); runCurrent()
        assertEquals("${VmStringKey.ERR_REMINDER_SET}:B", e.toasts.state.value?.message)
        e.parent.cancel()
    }

    @Test fun inexactAlarmBelowSDoesNotWarn() = runTest(dispatcher) {
        val e = env(warnsOnInexact = false)
        e.alarms.exact = false
        e.c.scheduleReminder("A", "s", "ch1", "", 1L); runCurrent()
        assertEquals("${VmStringKey.ERR_REMINDER_SET}:A", e.toasts.state.value?.message)
        e.parent.cancel()
    }

    @Test fun scheduleIsDroppedWhenChannelNotAllowed() = runTest(dispatcher) {
        val e = env()
        e.host.allows = false
        e.c.scheduleReminder("A", "s", "ch1", "", 1L); runCurrent()
        assertTrue(e.store.rows.isEmpty())
        assertTrue(e.alarms.scheduled.isEmpty())
        e.parent.cancel()
    }

    @Test fun scheduleAndCancelAreBlockedWhenMutationRestricted() = runTest(dispatcher) {
        val e = env()
        val existing = reminder("r-existing")
        e.store.rows["r-existing"] = existing
        e.ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = false), reminders = listOf(existing)) }
        e.c.scheduleReminder("Blocked", "s", "ch1", "", 1_000L); runCurrent()
        assertFalse(e.store.rows.containsKey("epg_ch1_1000"))
        assertTrue(e.alarms.scheduled.isEmpty())
        e.c.cancelReminder("r-existing"); runCurrent()
        assertTrue(e.store.rows.containsKey("r-existing"))
        assertTrue(e.alarms.cancelled.isEmpty())
        assertTrue(e.store.deleted.isEmpty())
        e.parent.cancel()
    }

    @Test fun countdownTicksOutsideUiStateAndDismissClearsIt() = runTest(dispatcher) {
        val e = env()
        try {
        e.host.channels["ch1"] = channel("ch1")
        val r = reminder("r1")
        e.store.rows["r1"] = r
        e.ui.update { it.copy(reminders = listOf(r)) }
        e.c.startReminderWatcher(); runCurrent()
        val shown = e.ui.value
        assertEquals(15, e.c.countdown.value)
        advanceTimeBy(3_001); runCurrent()
        assertEquals(12, e.c.countdown.value)
        // The 1 Hz ticks must not republish MainUiState (state slicing 2b).
        assertTrue(shown === e.ui.value)
        e.c.dismissReminderBanner(acknowledge = false)
        assertNull(e.ui.value.activeReminderBanner)
        assertNull(e.c.countdown.value)
        } finally {
            e.parent.cancel()
        }
    }

    @Test fun watcherPrunesThenShowsBannerAndCountdownTunesAt15s() = runTest(dispatcher) {
        val e = env()
        e.host.channels["ch1"] = channel("ch1")
        val r = reminder("r1", gameId = "g9")
        e.store.rows["r1"] = r
        e.ui.update { it.copy(reminders = listOf(r)) }
        e.c.startReminderWatcher(); runCurrent()
        assertEquals(listOf(NOW_BASE_MS / 1000L - 3600L), e.store.pruned)
        val banner = e.ui.value.activeReminderBanner
        assertEquals("r1", banner?.reminder?.reminderId)
        assertEquals("Title ch1", banner?.channelTitle)
        assertEquals(false, banner?.missed)
        assertEquals(15, e.c.countdown.value)
        assertEquals("r1", e.alarms.activeBannerReminderId)
        advanceTimeBy(1_001); runCurrent()
        assertEquals(14, e.c.countdown.value)
        assertEquals(false, e.ui.value.activeReminderBanner?.missed)
        advanceTimeBy(14_000); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        assertNull(e.c.countdown.value)
        assertEquals(listOf<Pair<String, String?>>("ch1" to "g9"), e.host.tuned)
        assertTrue(e.store.rows.getValue("r1").fired)
        assertEquals(listOf("r1"), e.alarms.cancelled)
        assertNull(e.alarms.activeBannerReminderId)
        assertTrue(e.ui.value.reminders.isEmpty())
        e.parent.cancel()
    }

    @Test fun missedReminderHasNoCountdown() = runTest(dispatcher) {
        val e = env()
        val r = reminder("old", trigger = NOW_BASE_MS / 1000L - 600L)
        e.store.rows[r.reminderId] = r
        e.ui.update { it.copy(reminders = listOf(r)) }
        e.c.startReminderWatcher(); runCurrent()
        assertEquals(true, e.ui.value.activeReminderBanner?.missed)
        assertNull(e.c.countdown.value)
        assertEquals("old", e.ui.value.activeReminderBanner?.reminder?.reminderId)
        advanceTimeBy(9_000); runCurrent()
        assertTrue(e.host.tuned.isEmpty())
        e.parent.cancel()
    }

    @Test fun watcherSkipsBlockedChannelWhenRestricted() = runTest(dispatcher) {
        val e = env()
        val r = reminder("r1", channelId = "locked")
        e.ui.update { it.copy(reminders = listOf(r), parent = ParentRules(enabled = true)) }
        e.c.startReminderWatcher(); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        e.parent.cancel()
    }

    @Test fun stopWatcherStopsTicking() = runTest(dispatcher) {
        val e = env()
        e.c.startReminderWatcher(); runCurrent()
        e.c.stopWatcher()
        val r = reminder("late", trigger = NOW_BASE_MS / 1000L + 12L)
        e.ui.update { it.copy(reminders = listOf(r)) }
        advanceTimeBy(30_000); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        e.parent.cancel()
    }

    @Test fun tuneWithMissingChannelShowsToast() = runTest(dispatcher) {
        val e = env()
        val r = reminder("r1", channelId = "gone")
        e.ui.update { it.copy(activeReminderBanner = ReminderBannerState(r, "x")) }
        e.c.tuneActiveReminderBanner(); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        assertTrue(e.host.tuned.isEmpty())
        assertEquals("${VmStringKey.ERR_REMINDER_TOAST}:T r1", e.toasts.state.value?.message)
        e.parent.cancel()
    }

    @Test fun tuneIsIgnoredWhileSavedRecordingOpen() = runTest(dispatcher) {
        val e = env()
        val r = reminder("r1")
        e.ui.update { it.copy(activeReminderBanner = ReminderBannerState(r, "x")) }
        e.host.savedRecording = true
        e.c.tuneActiveReminderBanner(); runCurrent()
        assertEquals("r1", e.ui.value.activeReminderBanner?.reminder?.reminderId)
        e.parent.cancel()
    }

    @Test fun backgroundSyncHandsBannerOffToNotification() = runTest(dispatcher) {
        val e = env()
        val r = reminder("r1")
        e.store.rows["r1"] = r
        e.alarms.activeBannerReminderId = "r1"
        e.ui.update { it.copy(activeReminderBanner = ReminderBannerState(r, "x")) }
        e.host.foreground = false
        e.c.syncForegroundReminderHandler(); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        assertNull(e.alarms.activeBannerReminderId)
        assertNull(e.alarms.idHandler)
        assertTrue(e.store.rows.getValue("r1").fired)
        assertEquals(listOf("r1"), e.alarms.notified)
        e.parent.cancel()
    }

    @Test fun handoffIsSuppressedForUnknownChannelWhenRestricted() = runTest(dispatcher) {
        val e = env()
        val r = reminder("r1", channelId = "unknown")
        e.store.rows["r1"] = r
        e.alarms.rules = ParentRules(enabled = true)
        e.ui.update { it.copy(activeReminderBanner = ReminderBannerState(r, "x")) }
        e.host.foreground = false
        e.c.syncForegroundReminderHandler(); runCurrent()
        assertTrue(e.store.rows.getValue("r1").fired)
        assertTrue(e.alarms.notified.isEmpty())
        e.parent.cancel()
    }

    @Test fun foregroundSyncRegistersHandlers() = runTest(dispatcher) {
        val e = env()
        e.c.syncForegroundReminderHandler()
        assertTrue(e.alarms.idHandler != null)
        assertTrue(e.alarms.entityHandler != null)
        // Unknown id is not handled.
        assertFalse(e.c.handleForegroundAlarmReminderByIdSync("nope"))
        e.parent.cancel()
    }

    @Test fun lateForegroundHandoffCannotAutoTune() = runTest(dispatcher) {
        val e = env()
        e.host.channels["ch1"] = channel("ch1")
        val r = reminder("late", trigger = NOW_BASE_MS / 1000L - 600)
        assertTrue(e.c.handleForegroundAlarmReminderSync(r))
        assertTrue(e.ui.value.activeReminderBanner!!.missed)
        assertNull(e.c.countdown.value)
        e.parent.cancel()
    }

    @Test fun hiddenNotificationRejectionKeepsVisiblePendingState() = runTest(dispatcher) {
        val e = env()
        e.host.channels["ch1"] = channel("ch1")
        e.host.windowHidden = true
        e.alarms.postResult = false
        val r = reminder("retry")
        e.store.rows[r.reminderId] = r
        e.ui.update { it.copy(reminders = listOf(r)) }
        e.c.startReminderWatcher()
        runCurrent()
        assertEquals(listOf(r), e.ui.value.reminders)
        e.parent.cancel()
    }

    @Test fun foregroundAlarmIsRejectedInPip() = runTest(dispatcher) {
        val e = env()
        e.ui.update { it.copy(isInPictureInPictureMode = true) }
        assertFalse(e.c.handleForegroundAlarmReminderSync(reminder("r1")))
        e.parent.cancel()
    }

    @Test fun cancelReminderDismissesMatchingBannerDeletesAndToasts() = runTest(dispatcher) {
        val e = env()
        val r = reminder("r1")
        e.store.rows["r1"] = r
        e.ui.update { it.copy(reminders = listOf(r), activeReminderBanner = ReminderBannerState(r, "x")) }
        e.c.cancelReminder("r1"); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        // acknowledge=false keeps the list; observeDatabase removes it later.
        assertEquals(1, e.ui.value.reminders.size)
        assertEquals(listOf("r1"), e.store.deleted)
        assertEquals(listOf("r1"), e.alarms.cancelled)
        assertEquals("${VmStringKey.ERR_REMINDER_REMOVED}:", e.toasts.state.value?.message)
        e.parent.cancel()
    }

    @Test fun deepLinkAcknowledgeMarksFiredAndCancelsAlarm() = runTest(dispatcher) {
        val e = env()
        val r = reminder("r1")
        e.store.rows["r1"] = r
        e.ui.update { it.copy(activeReminderBanner = ReminderBannerState(r, "x")) }
        e.c.acknowledgeFromDeepLink("r1"); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        assertTrue(e.store.rows.getValue("r1").fired)
        assertEquals(listOf("r1"), e.alarms.cancelled)
        e.c.acknowledgeFromDeepLink(""); runCurrent()
        assertEquals(listOf("r1"), e.alarms.cancelled)
        e.parent.cancel()
    }

    @Test fun onClearedUnregistersAndClearsActiveBannerId() = runTest(dispatcher) {
        val e = env()
        e.c.syncForegroundReminderHandler()
        e.alarms.activeBannerReminderId = "r1"
        e.c.onCleared()
        assertNull(e.alarms.idHandler)
        assertNull(e.alarms.entityHandler)
        assertNull(e.alarms.activeBannerReminderId)
        e.parent.cancel()
    }

    // ---- Watcher state machine: lead window, single banner, PiP and parental transitions ----

    @Test fun watcherShowsAReminderOnlyOnceItEntersTheFifteenSecondLeadWindow() = runTest(dispatcher) {
        val e = env()
        try {
            e.host.channels["ch1"] = channel("ch1")
            val r = reminder("soon", trigger = NOW_BASE_MS / 1000L + 30L)
            e.store.rows[r.reminderId] = r
            e.ui.update { it.copy(reminders = listOf(r)) }
            e.c.startReminderWatcher(); runCurrent()
            assertNull(e.ui.value.activeReminderBanner, "30 s out is too early")
            advanceTimeBy(10_001); runCurrent()
            assertNull(e.ui.value.activeReminderBanner, "20 s out is still outside the 15 s lead")
            advanceTimeBy(10_000); runCurrent()
            val banner = e.ui.value.activeReminderBanner
            assertEquals("soon", banner?.reminder?.reminderId)
            assertEquals(false, banner?.missed)
            assertEquals(15, e.c.countdown.value)
        } finally {
            e.parent.cancel()
        }
    }

    @Test fun firedRemindersAreNeverShownAgain() = runTest(dispatcher) {
        val e = env()
        try {
            e.host.channels["ch1"] = channel("ch1")
            e.ui.update { it.copy(reminders = listOf(reminder("done").copy(fired = true))) }
            e.c.startReminderWatcher(); runCurrent()
            advanceTimeBy(30_000); runCurrent()
            assertNull(e.ui.value.activeReminderBanner)
            assertNull(e.c.countdown.value)
        } finally {
            e.parent.cancel()
        }
    }

    @Test fun onlyOneBannerAtATimeAndTheNextDueReminderFollowsAfterDismiss() = runTest(dispatcher) {
        val e = env()
        try {
            e.host.channels["ch1"] = channel("ch1")
            e.host.channels["ch2"] = channel("ch2")
            val first = reminder("r1", channelId = "ch1")
            val second = reminder("r2", channelId = "ch2")
            e.store.rows[first.reminderId] = first
            e.store.rows[second.reminderId] = second
            e.ui.update { it.copy(reminders = listOf(first, second)) }
            e.c.startReminderWatcher(); runCurrent()
            assertEquals("r1", e.ui.value.activeReminderBanner?.reminder?.reminderId)

            advanceTimeBy(5_000); runCurrent()
            e.c.dismissReminderBanner() // acknowledge: r1 leaves the list and is marked fired
            assertEquals(listOf("r2"), e.ui.value.reminders.map { it.reminderId })
            runCurrent()
            assertEquals(listOf("r1"), e.alarms.cancelled)

            // The next watcher tick (t = 10 s) raises the second reminder with a fresh countdown.
            advanceTimeBy(5_001); runCurrent()
            assertEquals("r2", e.ui.value.activeReminderBanner?.reminder?.reminderId)
            assertEquals(15, e.c.countdown.value)
            assertEquals("r2", e.alarms.activeBannerReminderId)
            // The dismissed banner's countdown never fires a tune.
            assertTrue(e.host.tuned.isEmpty())
            advanceTimeBy(15_000); runCurrent()
            assertEquals(listOf<Pair<String, String?>>("ch2" to null), e.host.tuned)
        } finally {
            e.parent.cancel()
        }
    }

    @Test fun parentalLockHoldsBackAReminderOnAHiddenChannelUntilUnlocked() = runTest(dispatcher) {
        val e = env()
        try {
            val locked = ParentRules(enabled = true, unlocked = false)
            val r = reminder("r1", channelId = "hidden")
            e.store.rows[r.reminderId] = r
            e.ui.update { it.copy(reminders = listOf(r), parent = locked) }
            e.c.startReminderWatcher(); runCurrent()
            advanceTimeBy(10_001); runCurrent()
            assertNull(e.ui.value.activeReminderBanner, "locked: the channel is not in the enabled lineup")

            // PIN unlock: the next tick shows it, titled by the reminder subtitle because the channel is unknown.
            e.ui.update { it.copy(parent = locked.copy(unlocked = true)) }
            advanceTimeBy(10_000); runCurrent()
            val banner = e.ui.value.activeReminderBanner
            assertEquals("r1", banner?.reminder?.reminderId)
            assertEquals("sub", banner?.channelTitle)

            // Tuning a channel that is not in the lineup falls back to a toast and still clears the banner.
            e.c.tuneActiveReminderBanner(); runCurrent()
            assertNull(e.ui.value.activeReminderBanner)
            assertTrue(e.host.tuned.isEmpty())
            assertEquals("${VmStringKey.ERR_REMINDER_TOAST}:T r1", e.toasts.state.value?.message)
        } finally {
            e.parent.cancel()
        }
    }

    @Test fun watcherStopsInPictureInPictureAndNeedsARestartAfterwards() = runTest(dispatcher) {
        val e = env()
        try {
            e.host.channels["ch1"] = channel("ch1")
            e.c.startReminderWatcher(); runCurrent()
            e.ui.update { it.copy(isInPictureInPictureMode = true) }
            advanceTimeBy(10_001); runCurrent() // the loop sees PiP and exits
            val r = reminder("r1", trigger = NOW_BASE_MS / 1000L + 20L)
            e.store.rows[r.reminderId] = r
            e.ui.update { it.copy(reminders = listOf(r), isInPictureInPictureMode = false) }
            advanceTimeBy(30_000); runCurrent()
            assertNull(e.ui.value.activeReminderBanner, "the watcher ended while in PiP")

            e.c.startReminderWatcher(); runCurrent()
            assertEquals("r1", e.ui.value.activeReminderBanner?.reminder?.reminderId)
        } finally {
            e.parent.cancel()
        }
    }

    @Test fun tuneWhileBackgroundedKeepsTheBanner() = runTest(dispatcher) {
        val e = env()
        try {
            e.host.channels["ch1"] = channel("ch1")
            val r = reminder("r1")
            e.store.rows[r.reminderId] = r
            e.ui.update { it.copy(reminders = listOf(r)) }
            e.c.startReminderWatcher(); runCurrent()
            e.host.foreground = false
            e.c.tuneActiveReminderBanner()
            assertEquals("r1", e.ui.value.activeReminderBanner?.reminder?.reminderId)
            assertTrue(e.host.tuned.isEmpty())
        } finally {
            e.parent.cancel()
        }
    }

    // D-11: desktop window hidden to the tray / minimized while the process (and the watcher) keeps running.
    @Test fun v343_hiddenWindowDeliversDueReminderAsNotificationWithoutTuning() = runTest(dispatcher) {
        val e = env()
        e.host.windowHidden = true
        e.host.channels["ch1"] = channel("ch1")
        val r = reminder("r1")
        e.store.rows["r1"] = r
        e.ui.update { it.copy(reminders = listOf(r)) }
        e.c.startReminderWatcher(); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        assertEquals(listOf("r1"), e.alarms.notified)
        assertTrue(e.store.rows.getValue("r1").fired)
        assertTrue(e.ui.value.reminders.isEmpty())
        advanceTimeBy(30_001); runCurrent()
        assertTrue(e.host.tuned.isEmpty())
        assertEquals(listOf("r1"), e.alarms.notified)
        e.parent.cancel()
    }

    @Test fun v343_hiddenWindowKeepsMissedRemindersForTheVisibleWindow() = runTest(dispatcher) {
        val e = env()
        e.host.windowHidden = true
        val old = reminder("old", trigger = NOW_BASE_MS / 1000L - 600L)
        e.store.rows[old.reminderId] = old
        e.ui.update { it.copy(reminders = listOf(old)) }
        e.c.startReminderWatcher(); runCurrent()
        assertTrue(e.alarms.notified.isEmpty())
        assertEquals(listOf(old), e.ui.value.reminders)
        e.host.windowHidden = false
        advanceTimeBy(10_001); runCurrent()
        assertEquals(true, e.ui.value.activeReminderBanner?.missed)
        e.parent.cancel()
    }

    @Test fun v343_hidingDuringCountdownHandsOffToNotificationAndNeverTunes() = runTest(dispatcher) {
        val e = env()
        e.host.channels["ch1"] = channel("ch1")
        val r = reminder("r1")
        e.store.rows["r1"] = r
        e.ui.update { it.copy(reminders = listOf(r)) }
        e.c.startReminderWatcher(); runCurrent()
        assertEquals("r1", e.ui.value.activeReminderBanner?.reminder?.reminderId)
        e.host.windowHidden = true
        e.c.syncForegroundReminderHandler(); runCurrent()
        assertNull(e.ui.value.activeReminderBanner)
        assertNull(e.c.countdown.value)
        assertEquals(listOf("r1"), e.alarms.notified)
        assertNull(e.alarms.entityHandler)
        advanceTimeBy(20_000); runCurrent()
        assertTrue(e.host.tuned.isEmpty())
        e.parent.cancel()
    }

    @Test fun v343_countdownExpiringWhileHiddenNotifiesInsteadOfTuning() = runTest(dispatcher) {
        val e = env()
        e.host.channels["ch1"] = channel("ch1")
        val r = reminder("r1")
        e.store.rows["r1"] = r
        e.ui.update { it.copy(reminders = listOf(r)) }
        e.c.startReminderWatcher(); runCurrent()
        // Hidden without a handler resync (e.g. minimized between ticks): the countdown must still not tune.
        e.host.windowHidden = true
        advanceTimeBy(15_001); runCurrent()
        assertTrue(e.host.tuned.isEmpty())
        assertNull(e.ui.value.activeReminderBanner)
        assertEquals(listOf("r1"), e.alarms.notified)
        e.parent.cancel()
    }

    @Test fun h52_postNotificationReturningFalseLeavesReminderPending() = runTest(dispatcher) {
        val e = env()
        e.host.channels["ch1"] = channel("ch1")
        e.alarms.postResult = false
        val r = reminder("r-nopost")
        e.store.rows["r-nopost"] = r
        e.ui.update { it.copy(reminders = listOf(r)) }
        e.c.startReminderWatcher(); runCurrent()
        e.host.windowHidden = true
        e.c.syncForegroundReminderHandler(); runCurrent()
        assertEquals(listOf("r-nopost"), e.alarms.notified)
        assertFalse(e.store.rows.getValue("r-nopost").fired)
        e.parent.cancel()
    }

    private fun Env.storeReminders(vararg rows: ReminderEntity) {
        alarms.deliversWithoutAppCode = true
        rows.forEach { store.rows[it.reminderId] = it }
        ui.update { it.copy(reminders = rows.toList()) }
    }

    private val futureSec = NOW_BASE_MS / 1000L + 3_600L

    @Test fun systemDeliveredReminderIsWithdrawnWhileBlockedAndRegisteredAgainAfterwards() = runTest(dispatcher) {
        val e = env()
        e.storeReminders(reminder("adult", "chAdult", futureSec), reminder("news", "chNews", futureSec))
        e.c.reconcileDeliveryAccess(); runCurrent()
        assertTrue(e.alarms.scheduled.isEmpty(), "An accepted request must not be submitted again")

        e.host.blockedChannels += "chAdult"
        e.c.reconcileDeliveryAccess()
        // Before any coroutine runs: the app may be suspended right after a relock.
        assertEquals(listOf("adult"), e.alarms.cancelled)
        runCurrent()
        assertFalse("news" in e.alarms.cancelled)
        assertTrue(e.alarms.scheduled.isEmpty())
        assertFalse(e.store.rows.getValue("adult").fired)

        e.host.blockedChannels.clear()
        e.c.reconcileDeliveryAccess(); runCurrent()
        e.c.reconcileDeliveryAccess(); runCurrent()
        assertEquals(listOf("adult"), e.alarms.scheduled)
        e.parent.cancel()
    }

    @Test fun withdrawnReminderWhoseTimePassedIsNotDeliveredLate() = runTest(dispatcher) {
        val e = env()
        e.storeReminders(reminder("adult", "chAdult", NOW_BASE_MS / 1000L - 60L))
        e.host.blockedChannels += "chAdult"
        e.c.reconcileDeliveryAccess(); runCurrent()
        e.host.blockedChannels.clear()
        e.c.reconcileDeliveryAccess(); runCurrent()
        assertTrue(e.alarms.scheduled.isEmpty())
        e.parent.cancel()
    }

    @Test fun storedRemindersAreRegisteredAfterRestartOnlyWhereAllowed() = runTest(dispatcher) {
        val e = env()
        val rows = arrayOf(
            reminder("adult", "chAdult", futureSec), reminder("early", "chEarly", futureSec), reminder("gone", "chGone", futureSec),
        )
        e.storeReminders(*rows)
        e.host.blockedChannels += "chAdult"
        // The catalog is not in memory yet, so these can only be judged from the database row.
        e.host.storedOnlyChannels += listOf("chEarly", "chGone")
        e.store.channels["chAdult"] = channel("chAdult")
        e.store.channels["chEarly"] = channel("chEarly")
        e.c.onStoredRemindersLoaded(rows.toList())
        e.c.reconcileDeliveryAccess(); runCurrent()
        assertEquals(listOf("early"), e.alarms.scheduled)
        e.parent.cancel()
    }

    @Test fun lockedStartupPlaceholderKeepsExistingRequests() = runTest(dispatcher) {
        val e = env()
        e.storeReminders(reminder("adult", "chAdult", futureSec))
        e.host.allows = false
        val viewer = e.ui.value.activeProfile
        e.ui.update { it.copy(activeProfile = viewer.copy(id = ProfileController.LOCKED_PROFILE_ID)) }
        e.c.reconcileDeliveryAccess(); runCurrent()
        assertTrue(e.alarms.cancelled.isEmpty())
        e.ui.update { it.copy(activeProfile = viewer) }
        e.c.reconcileDeliveryAccess()
        assertEquals(listOf("adult"), e.alarms.cancelled)
        e.parent.cancel()
    }

    @Test fun accessLostWhileAuthorizationIsPendingStillWithdrawsTheRequest() = runTest(dispatcher) {
        val e = env()
        val row = reminder("adult", "chAdult", futureSec)
        e.storeReminders(row)
        val sheet = CompletableDeferred<Unit>()
        e.alarms.authorization = sheet
        e.c.onStoredRemindersLoaded(listOf(row))
        e.c.reconcileDeliveryAccess(); runCurrent()
        e.host.blockedChannels += "chAdult"
        sheet.complete(Unit); runCurrent()
        assertEquals(listOf("adult"), e.alarms.scheduled)
        assertEquals(listOf("adult"), e.alarms.cancelled)

        e.host.blockedChannels.clear()
        e.c.reconcileDeliveryAccess(); runCurrent()
        assertEquals(listOf("adult", "adult"), e.alarms.scheduled)
        e.parent.cancel()
    }

    @Test fun platformsThatCheckRulesAtDeliveryKeepTheirAlarms() = runTest(dispatcher) {
        val e = env()
        val row = reminder("adult", "chAdult", futureSec)
        e.storeReminders(row)
        e.alarms.deliversWithoutAppCode = false
        e.host.allows = false
        e.c.onStoredRemindersLoaded(listOf(row))
        e.c.reconcileDeliveryAccess(); runCurrent()
        assertTrue(e.alarms.cancelled.isEmpty())
        assertTrue(e.alarms.scheduled.isEmpty())
        e.parent.cancel()
    }

    private companion object {
        const val NOW_BASE_MS = 1_700_000_000_000L
    }
}
