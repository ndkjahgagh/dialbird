package com.dialbird.app.vm

import com.dialbird.app.ActivePlaybackTarget
import com.dialbird.app.MainUiState
import com.dialbird.app.closeDatabaseAfterWork
import com.dialbird.app.newDaemonSingleThreadDispatcher
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.FollowedProgrammeRule
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.UxPreferenceKeys
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.ReminderEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.jellyfin.JellyfinItem
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.core.KeyTokenStrings
import com.dialbird.app.vm.core.UiStateAccess
import com.dialbird.app.vod.VodCatalogItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Which followed programmes get an alert, and follow list edits made while settings reload. */
class FollowAlertBookingTest {
    private val nowSec = 9_000L

    /** The time the controller sees. */
    @Volatile
    private var clockSec = nowSec

    private class FakeUi(initial: MainUiState) : UiStateAccess {
        val flow = MutableStateFlow(initial)
        override val value: MainUiState get() = flow.value
        override fun update(transform: (MainUiState) -> MainUiState) = flow.update(transform)
    }

    private class AlertHost : UxPersonalizationHost {
        val registered = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        val recorded = CopyOnWriteArrayList<Long>()
        override suspend fun registerFollowAlert(entity: ReminderEntity) { registered.add(entity.reminderId) }
        override fun cancelFollowAlert(id: String) { cancelled.add(id) }
        override val activeTarget: ActivePlaybackTarget? = null
        override fun isHostForeground(): Boolean = true
        override fun allowsChannelWithPrefs(
            channel: ChannelEntity,
            rules: ParentRules,
            channelPrefs: Map<String, ChannelPrefEntity>,
        ): Boolean = true
        override fun resolveDisplayChannelTitle(channel: ChannelEntity, state: MainUiState): String = channel.title
        override fun resolveAuthoritativeChannel(channel: ChannelEntity): ChannelEntity = channel
        override suspend fun scheduleFollowedProgrammeRecording(
            channel: ChannelEntity,
            title: String,
            startEpochSec: Long,
            endEpochSec: Long,
        ): Boolean = recorded.add(startEpochSec)
        override fun canAccessRecording(recording: Recording): Boolean = true
        override fun resolveVodCategoryName(item: VodCatalogItem, state: MainUiState): String = item.categoryName
        override fun resolveJellyfinViewName(item: JellyfinItem, state: MainUiState): String = item.libraryViewName
        override fun openPlexPlayback(item: PlexMediaItem, startOver: Boolean) = Unit
        override fun openJellyfinPlayback(item: JellyfinItem, startOver: Boolean) = Unit
        override fun openContinueWatchingItem(item: PlaybackProgressEntity, startOver: Boolean) = Unit
        override fun captureCurrentDiagnostics(slotIndex: Int): StreamDiagnosticsSnapshot? = null
        override fun getVodCaptionOffsetMs(scopeKey: String): Int? = null
        override fun saveVodCaptionOffsetMs(scopeKey: String, offsetMs: Int) = Unit
        override fun updateCaptionOffsetMs(offsetMs: Long) = Unit
        override fun activeVodCaptionScopeKey(): String? = null
        override fun readGlobalCaptionStyle(): CaptionStylePrefs = CaptionStylePrefs()
    }

    /** Runs [onSpeedHistoryRead] once, after a settings reload has read the follow list and before it publishes. */
    private class HookedPrefs(private val delegate: PreferencesStore = InMemoryPreferencesStore()) : PreferencesStore by delegate {
        var onSpeedHistoryRead: (() -> Unit)? = null
        override fun getString(key: String, defaultValue: String?): String? {
            if (key == UxPreferenceKeys.KEY_SPEED_TEST_HISTORY_JSON) {
                val hook = onSpeedHistoryRead
                onSpeedHistoryRead = null
                hook?.invoke()
            }
            return delegate.getString(key, defaultValue)
        }
    }

    private class Env(
        val db: DialbirdDatabase,
        val ui: FakeUi,
        val host: AlertHost,
        val prefs: HookedPrefs,
        val controller: UxPersonalizationAndDiagnosticsController,
    ) {
        suspend fun evaluate() {
            ui.update { it.copy(upcomingFollowedMatches = emptyList()) }
            controller.evaluateFollowedProgrammesAsync()
            withTimeout(20_000L) { while (ui.value.upcomingFollowedMatches.isEmpty()) delay(10L) }
        }

        suspend fun pendingIds(): List<String> = db.reminderDao().getPending().map { it.reminderId }
    }

    private val source = PlaylistSourceEntity(
        id = "s1", name = "IPTV", sourceType = SourceType.M3U_PLAYLIST.name, classificationMode = "CURATED_PASSTHROUGH", enabled = true,
    )

    private fun channel(id: String) = ChannelEntity(
        channelId = id, sourceId = "s1", streamRef = "https://example.invalid/$id.ts", title = "Channel $id", tvgIdLower = id,
    )

    private fun airing(tvg: String, startSec: Long, rating: String = "") = EpgProgramEntity(
        sourceId = "s1", tvgIdLower = tvg, startEpochSec = startSec, endEpochSec = startSec + 1_500L, title = "Big Match", contentRating = rating,
    )

    private fun alertId(channelId: String, startSec: Long, rule: String = "r1") = "follow_${rule}_${channelId}_$startSec"

    /** 220 airings on channel a, half an hour apart, starting in three hours. */
    private fun busyChannel() = List(220) { airing("a", nowSec + 10_800L + it * 1_800L) }

    private fun withEnv(block: suspend (Env) -> Unit): Unit = runBlocking {
        val dir = Files.createTempDirectory("dialbird-follow-alerts-").toFile()
        val db = DialbirdDatabase.buildJvmDatabase(dir.resolve("test.db"))
        val (mainExec, mainDisp) = newDaemonSingleThreadDispatcher("follow-alerts-main")
        val scope = CoroutineScope(SupervisorJob() + mainDisp)
        var controller: UxPersonalizationAndDiagnosticsController? = null
        try {
            val channels = listOf(channel("a"), channel("b"))
            db.playlistSourceDao().upsert(source)
            db.channelDao().insertBatch(channels)
            val ui = FakeUi(
                MainUiState(
                    enabledModules = EnabledAppModules(iptvLive = true),
                    sources = listOf(source),
                    allEnabledChannels = channels,
                    followedProgrammes = listOf(FollowedProgrammeRule(id = "r1", titleQuery = "Big Match")),
                ),
            )
            val host = AlertHost()
            val prefs = HookedPrefs()
            val created = UxPersonalizationAndDiagnosticsController(
                parent = scope,
                ui = ui,
                prefs = prefs,
                dbProvider = { db },
                secretStore = InMemorySecretStore(),
                tmdbSecretStore = InMemorySecretStore(),
                httpClient = IptvHttpClient(),
                host = host,
                toasts = ToastController(scope, mainImmediate = mainDisp),
                strings = KeyTokenStrings,
                ioDispatcher = Dispatchers.IO,
                mainImmediate = mainDisp,
                nowMs = { clockSec * 1000L },
                elapsedMs = { 0L },
                defaultDispatcher = Dispatchers.Default,
            ).also { controller = it }
            withContext(mainDisp) {
                block(Env(db, ui, host, prefs, created))
            }
        } finally {
            closeDatabaseAfterWork(
                scope = scope,
                db = db,
                onBeforeJoin = { withContext(mainDisp) { controller?.onCleared() } },
            )
            mainExec.shutdownNow()
            dir.deleteRecursively()
        }
    }

    @Test
    fun soonestAlertsAreBookedFirstWhenTheLimitIsReached() = withEnv { env ->
        val soon = nowSec + 7_200L
        env.db.epgProgramDao().insertBatch(busyChannel() + airing("b", soon))
        env.evaluate()
        val pending = env.pendingIds()
        assertEquals(200, pending.size)
        assertEquals(alertId("b", soon), pending.first())
        assertEquals(pending.toSet(), env.host.registered.toSet())
        assertTrue(env.host.cancelled.isEmpty())
    }

    @Test
    fun aSoonerAlertReplacesTheFarthestOneOnce() = withEnv { env ->
        env.db.epgProgramDao().insertBatch(busyChannel())
        env.evaluate()
        val farthest = env.pendingIds().last()
        assertEquals(200, env.pendingIds().size)

        val soon = nowSec + 7_200L
        env.db.epgProgramDao().insertBatch(listOf(airing("b", soon)))
        env.evaluate()
        assertEquals(listOf(farthest), env.host.cancelled.toList())
        assertEquals(alertId("b", soon), env.host.registered.last())
        val pending = env.pendingIds()
        assertEquals(200, pending.size)
        assertEquals(alertId("b", soon), pending.first())

        env.evaluate()
        assertEquals(pending, env.pendingIds())
        assertEquals(201, env.host.registered.size)
        assertEquals(1, env.host.cancelled.size)
    }

    @Test
    fun aFollowedProgrammeIsRecordedOnlyOnceItComesWithinTheLead() = withEnv { env ->
        val near = nowSec + 61 * 3_600L
        val far = nowSec + 5 * 86_400L
        env.db.epgProgramDao().insertBatch(listOf(airing("a", near), airing("b", far)))
        env.ui.update { st ->
            st.copy(
                enabledModules = EnabledAppModules(iptvLive = true, dvrRecordings = true),
                followedProgrammes = st.followedProgrammes.map { it.copy(autoRecord = true) },
            )
        }
        env.evaluate()
        assertEquals(listOf(alertId("a", near), alertId("b", far)), env.pendingIds())
        assertEquals(listOf(near), env.host.recorded.toList())

        clockSec = far - 61 * 3_600L
        env.evaluate()
        assertEquals(listOf(near, far), env.host.recorded.toList())
    }

    @Test
    fun alertsOfOtherProfilesAreNeverReplaced() = withEnv { env ->
        val others = List(200) {
            val start = nowSec + 100_000L + it * 60L
            ReminderEntity(reminderId = alertId("a", start, rule = "other"), title = "Other", channelId = "a", triggerEpochSec = start)
        }
        others.forEach { env.db.reminderDao().upsert(it) }
        env.db.epgProgramDao().insertBatch(listOf(airing("b", nowSec + 7_200L)))
        env.evaluate()
        assertEquals(others.map { it.reminderId }, env.pendingIds())
        assertTrue(env.host.registered.isEmpty())
        assertTrue(env.host.cancelled.isEmpty())
    }

    @Test
    fun programmesOverTheMaximumRatingAreNotMatchedOrBooked() = withEnv { env ->
        val allowed = nowSec + 14_400L
        env.db.epgProgramDao().insertBatch(listOf(airing("a", nowSec + 7_200L, "TV-MA"), airing("b", allowed, "TV-PG")))
        env.ui.update { it.copy(parent = ParentRules(enabled = true, unlocked = false, maxRating = "TV-PG")) }
        env.evaluate()
        assertEquals(listOf("b"), env.ui.value.upcomingFollowedMatches.map { it.channelId })
        assertEquals(listOf(alertId("b", allowed)), env.pendingIds())
    }

    @Test
    fun guideFillerNamingAFollowedTitleGetsNoAlert() = withEnv { env ->
        val real = nowSec + 14_400L
        env.db.epgProgramDao().insertBatch(
            listOf(
                airing("a", nowSec + 7_200L).copy(title = "Next game: Big Match at 7:00 PM"),
                airing("a", nowSec + 10_800L).copy(subtitle = "Next scheduled game: Big Match at 7:00 PM"),
                airing("b", real),
            ),
        )
        env.evaluate()
        assertEquals(listOf("b"), env.ui.value.upcomingFollowedMatches.map { it.channelId })
        assertEquals(listOf(alertId("b", real)), env.pendingIds())
    }

    @Test
    fun followAddedDuringASettingsReloadIsKept() = withEnv { env ->
        env.prefs.onSpeedHistoryRead = { assertNotNull(env.controller.toggleFollowProgramme("New Show")) }
        env.controller.reloadUxAndProfilePrefs("default")
        assertTrue(env.ui.value.followedProgrammes.any { it.titleQuery == "New Show" })
    }

    @Test
    fun reloadForAnEarlierProfileDoesNotPublishItsFollows() = withEnv { env ->
        UxPreferencesStore.toggleFollowedProgramme(
            env.prefs,
            "default",
            titleQuery = "Old Profile Show",
            channelId = null,
            createRule = { FollowedProgrammeRule(id = "old", titleQuery = "Old Profile Show") },
        )
        env.prefs.onSpeedHistoryRead = {
            env.ui.update { it.copy(activeProfile = it.activeProfile.copy(id = "second"), followedProgrammes = emptyList()) }
        }
        env.controller.reloadUxAndProfilePrefs("default")
        assertTrue(env.ui.value.followedProgrammes.isEmpty())
    }
}
