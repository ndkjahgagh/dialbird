package com.dialbird.app.vm

import androidx.room.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import com.dialbird.app.ControllableStorePlatformHost
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.StoreTestPlaybackEngine
import com.dialbird.app.closeDatabaseAfterVirtualWork
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.store.DeepLinkCoordinator
import com.dialbird.app.vm.core.ReminderAlarms
import com.dialbird.app.vm.core.ReminderStore
import com.dialbird.app.vm.core.Strings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Permanent D06 regression tests (adapted from `AuditDeepReminder.postponedGame`):
 * tapping stale notifications from an earlier postponed occurrence (with either an explicit
 * `expectedTriggerEpochSec` or a legacy `null` trigger) must NEVER mark the latest postponed
 * reminder fired or cancel its alarm, while still allowing deep-link navigation to open the event.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class D06PostponedReminderRegressionTest {
    private val dispatcher = StandardTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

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
        override fun tune(channel: ChannelEntity, gameId: String?) {
            tuned += channel.channelId to gameId
        }
    }

    private class FakeStore : ReminderStore {
        val rows = mutableMapOf<String, ReminderEntity>()
        val channels = mutableMapOf<String, ChannelEntity>()
        val pruned = mutableListOf<Long>()
        val deleted = mutableListOf<String>()
        override suspend fun pruneExpired(cutoffSec: Long) {
            pruned += cutoffSec
        }
        override suspend fun getById(reminderId: String) = rows[reminderId]
        override suspend fun upsert(reminder: ReminderEntity) {
            rows[reminder.reminderId] = reminder
        }
        override suspend fun markFired(reminderId: String) {
            rows[reminderId]?.let { rows[reminderId] = it.copy(fired = true) }
        }
        override suspend fun deleteById(reminderId: String) {
            deleted += reminderId
            rows.remove(reminderId)
        }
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
        override fun schedule(reminder: ReminderEntity): Boolean {
            scheduled += reminder.reminderId
            return exact
        }
        override suspend fun scheduleConfirmed(reminder: ReminderEntity): Boolean {
            authorization?.await()
            return schedule(reminder)
        }
        override fun cancel(reminderId: String) {
            cancelled += reminderId
        }
        override fun postNotificationNow(reminder: ReminderEntity): Boolean {
            notified += reminder.reminderId
            return postResult
        }
        override fun parentRules() = rules
        override fun warnsOnInexactAlarm(): Boolean = warnsInexact
        override fun registerForegroundEntityHandler(handler: ((ReminderEntity) -> Boolean)?) {
            entityHandler = handler
        }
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
        nowMs: () -> Long = { testScheduler.currentTime + NOW_BASE_MS },
    ): Env {
        val parent = CoroutineScope(SupervisorJob(backgroundScope.coroutineContext[Job]) + dispatcher)
        val ui = FakeUi()
        val host = FakeHost()
        val store = FakeStore()
        val alarms = FakeAlarms()
        val toasts = ToastController(parent, mainImmediate = dispatcher)
        val c = ReminderController(
            parent, ui, host, store, alarms, toasts, FakeStrings,
            ioDispatcher = dispatcher, mainImmediate = dispatcher, nowMs = nowMs,
        )
        return Env(c, parent, ui, host, store, alarms, toasts)
    }

    @Test
    fun postponedGameLegacyOneArgTapDoesNotAcknowledgeOrCancelLatestReminder() = runTest(dispatcher) {
        val e = env()
        val now = NOW_BASE_MS / 1000L
        e.c.scheduleReminder("Original", "s", "", "401", now + 600L)
        runCurrent()
        val old = e.store.rows.getValue("game_401")
        e.store.markFired(old.reminderId)

        e.c.scheduleReminder("Postponed", "s", "", "401", now + 7200L)
        runCurrent()
        val before = e.store.rows.getValue(old.reminderId)
        assertEquals("Postponed", before.title)
        assertFalse(before.fired, "rescheduled reminder must start unfired")

        val cancelsBefore = e.alarms.cancelled.size
        // Legacy 1-arg notification tap (expectedTriggerEpochSec = null) while postponed reminder is in the future.
        e.c.acknowledgeFromDeepLink(old.reminderId)
        runCurrent()

        val after = e.store.rows.getValue(old.reminderId)
        assertFalse(after.fired, "stale legacy tap must NOT mark future postponed reminder as fired")
        assertEquals(now + 7200L, after.triggerEpochSec)
        assertEquals(cancelsBefore, e.alarms.cancelled.size, "stale legacy tap must NOT cancel latest alarm")
        e.parent.cancel()
    }

    @Test
    fun rescheduledTwiceReverseOrderStaleTapsPreserveLatestAndLatestTapAcknowledges() = runTest(dispatcher) {
        var clockMs = NOW_BASE_MS
        val e = env(nowMs = { clockMs })
        val now = NOW_BASE_MS / 1000L
        val t1 = now + 600L
        val t2 = now + 3600L
        val t3 = now + 7200L

        e.c.scheduleReminder("Tipoff #1", "sub", "", "401", t1)
        runCurrent()
        e.store.markFired("game_401")

        e.c.scheduleReminder("Postponed #1", "sub", "", "401", t2)
        runCurrent()
        e.store.markFired("game_401")

        e.c.scheduleReminder("Postponed #2", "sub", "", "401", t3)
        runCurrent()

        val cancelsBefore = e.alarms.cancelled.size
        // Tap old notifications in reverse order: T2, T1, then legacy null.
        e.c.acknowledgeFromDeepLink("game_401", expectedTriggerEpochSec = t2)
        runCurrent()
        e.c.acknowledgeFromDeepLink("game_401", expectedTriggerEpochSec = t1)
        runCurrent()
        e.c.acknowledgeFromDeepLink("game_401", expectedTriggerEpochSec = null)
        runCurrent()

        val stillPending = e.store.rows.getValue("game_401")
        assertFalse(stillPending.fired, "all stale taps must leave latest reminder unfired")
        assertEquals(t3, stillPending.triggerEpochSec)
        assertEquals(cancelsBefore, e.alarms.cancelled.size, "zero extra alarm cancellations allowed on stale taps")

        // Advance to T3 and tap the latest occurrence's notification -> MUST acknowledge and cancel once.
        clockMs = t3 * 1000L
        e.c.acknowledgeFromDeepLink("game_401", expectedTriggerEpochSec = t3)
        runCurrent()

        val acknowledged = e.store.rows.getValue("game_401")
        assertTrue(acknowledged.fired, "matching latest trigger must acknowledge reminder")
        assertEquals(cancelsBefore + 1, e.alarms.cancelled.size, "matching latest tap must cancel alarm once")

        // Duplicate tap on the already-fired latest notification produces zero extra cancels.
        e.c.acknowledgeFromDeepLink("game_401", expectedTriggerEpochSec = t3)
        runCurrent()
        assertEquals(cancelsBefore + 1, e.alarms.cancelled.size, "duplicate tap must not issue extra alarm cancels")
        e.parent.cancel()
    }

    @Test
    fun deepLinkCoordinatorStaleTapStillNavigatesWithoutAcknowledgingFutureReminder() = runBlocking {
        val scheduler = TestCoroutineScheduler()
        val worker = StandardTestDispatcher(scheduler)
        Dispatchers.setMain(worker)
        val db = Room.inMemoryDatabaseBuilder<DialbirdDatabase>()
            .setDriver(BundledSQLiteDriver())
            .build()
        val scope = CoroutineScope(SupervisorJob() + worker)
        val platform = ControllableStorePlatformHost(nowMs = NOW_BASE_MS)
        val startSec = platform.nowMs / 1000L
        val staleTrigger = startSec + 600L
        val latestTrigger = startSec + 7200L
        var store: DialbirdStore? = null
        try {
            val source = PlaylistSourceEntity(
                id = "s1",
                name = "Sports",
                sourceType = SourceType.M3U_PLAYLIST.name,
                classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            )
            val ch = ChannelEntity(
                channelId = "ch-sport",
                sourceId = "s1",
                streamRef = "https://example.invalid/sport.ts",
                tvgId = "sport.1",
                tvgIdLower = "sport.1",
                title = "Arena HD",
                rawGroup = "Sports",
                bucket = "Sports",
            )
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(listOf(ch))
            db.reminderDao().upsert(
                ReminderEntity(
                    reminderId = "game_401",
                    title = "Postponed Match",
                    subtitle = "Arena HD",
                    channelId = ch.channelId,
                    gameId = "401",
                    triggerEpochSec = latestTrigger,
                    fired = false,
                ),
            )
            val engine = StoreTestPlaybackEngine()
            val created = DialbirdStore(
                parentScope = scope,
                dbProvider = { db },
                playbackEngine = engine,
                storePlatform = platform,
                ioDispatcher = worker,
                mainImmediate = worker,
                autoStartStartupLoads = false,
            ).also { store = it }
            created.hostLifecycle.isHostForeground = true

            // Cold launch (catalog not yet loaded): stale notification tap MUST still queue navigation
            // to the event/channel while leaving the future reminder unfired.
            created.deepLinks.handleReminderDeepLink(
                reminderId = "game_401",
                channelId = ch.channelId,
                gameId = "401",
                expectedTriggerEpochSec = staleTrigger,
            )
            repeat(20) {
                scheduler.runCurrent()
                delay(10L)
            }

            val queued = assertIs<DeepLinkCoordinator.PendingDeepLink.Channel>(
                created.deepLinks.pendingDeepLink,
                "cold-launch stale notification tap must still queue navigation to channel/event",
            )
            assertEquals(ch.channelId, queued.channelId)
            assertEquals("401", queued.gameId)

            val dbRowCold = assertNotNull(db.reminderDao().getById("game_401"))
            assertFalse(dbRowCold.fired, "stale cold-launch tap must NOT mark postponed reminder fired in Room")
            assertEquals(latestTrigger, dbRowCold.triggerEpochSec)

            // Loaded catalog: stale tap STILL opens/tunes the event channel while keeping latest reminder unfired.
            created.catalogProjection.enabledChannelsById = mapOf(ch.channelId to ch)
            created.uiStateHolder.update {
                it.copy(
                    onboardingCompleted = true,
                    showOnboardingOverlay = false,
                    hasLoadedCatalog = true,
                    catalogFromDatabase = true,
                    sources = listOf(source),
                    allEnabledChannels = listOf(ch),
                    visibleChannels = listOf(ch),
                )
            }
            created.deepLinks.handleReminderDeepLink(
                reminderId = "game_401",
                channelId = ch.channelId,
                gameId = "401",
                expectedTriggerEpochSec = staleTrigger,
            )
            repeat(40) {
                scheduler.runCurrent()
                delay(10L)
                if (created.uiState.value.singlePlayer.activeChannelId == ch.channelId) return@repeat
            }

            assertEquals(
                ch.channelId,
                created.uiState.value.singlePlayer.activeChannelId,
                "stale reminder tap must still navigate/tune to the event channel",
            )
            val dbRowLoaded = assertNotNull(db.reminderDao().getById("game_401"))
            assertFalse(dbRowLoaded.fired, "stale loaded tap must NOT mark future postponed reminder fired")
        } finally {
            store?.onCleared()
            closeDatabaseAfterVirtualWork(scope, scheduler, db)
            Dispatchers.resetMain()
        }
    }

    private companion object {
        const val NOW_BASE_MS = 1_700_000_000_000L
    }
}
