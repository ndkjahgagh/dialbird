package com.dialbird.app.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.dialbird.app.MainActivity
import com.dialbird.app.NavSection
import com.dialbird.app.R
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.enterPlayerForTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ParentalAccessTest {
    @get:Rule val restorePreferences = com.dialbird.app.ui.RestoreDialbirdPreferencesRule()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun pinDelayFollowsUptimeAfterTheClockChanges() {
        val name = "test-parent-clock-" + UUID.randomUUID()
        val wrapped = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(prefName: String?, mode: Int): SharedPreferences =
                baseContext.getSharedPreferences(if (prefName == "dialbird_parental") name else prefName, mode)
        }
        var wall = 1_000_000L
        var uptime = 10_000L
        val controls = ParentalControls(wrapped, { uptime }, { wall }, { 7 })
        try {
            controls.setPin("7361")
            repeat(5) { assertFalse(controls.verify("0000")) }
            wall += 86_400_000
            assertTrue(runCatching { controls.verify("7361") }.exceptionOrNull() is IllegalStateException)
            wall -= 172_800_000
            uptime += 60_001
            assertTrue(controls.verify("7361"))
        } finally { ctx.deleteSharedPreferences(name) }
    }

    @Test fun deviceVerifierAndRetryDelayPersistAcrossInstances() {
        val name = "test-parent-" + UUID.randomUUID()
        val wrapped = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(prefName: String?, mode: Int): SharedPreferences =
                baseContext.getSharedPreferences(if (prefName == "dialbird_parental") name else prefName, mode)
        }
        try {
            val controls = ParentalControls(wrapped)
            controls.setPin("7361")
            assertTrue(ParentalControls(wrapped).verify("7361"))
            assertFalse(ctx.getSharedPreferences(name, Context.MODE_PRIVATE).all.values.contains("7361"))
            repeat(5) { assertFalse(controls.verify("1230")) }
            assertTrue(runCatching { ParentalControls(wrapped).verify("7361") }.exceptionOrNull()?.message.orEmpty().startsWith("Try again"))
        } finally { ctx.deleteSharedPreferences(name) }
    }

    @Test fun backgroundRelocksChannelReplaySettingsAndSavedRecording() = runBlocking {
        val controls = ParentalControls(ctx)
        assumeFalse("Existing parent profile", controls.rules().enabled)
        val db = DialbirdDatabase.getInstance(ctx)
        val source = "parent-test-" + UUID.randomUUID()
        val locked = ChannelEntity(channelId = "locked-$source", sourceId = source, streamRef = "https://feed.example/private.ts",
            title = "Private game", bucket = "Private group", canonicalKey = source)
        val open = locked.copy(channelId = "public-$source", bucket = "Public group", canonicalKey = "open-$source")
        val replay = SportsReplayEntity(
            replayId = "replay-$source",
            sourceId = source,
            categoryName = "NBA Replays",
            title = "Lakers vs Celtics Full Game",
            streamRef = "https://feed.example/replay.mp4",
            addedEpochSec = 1_700_000_000L,
        )
        val recording = Recording(
            channelId = locked.channelId,
            sourceId = source,
            channelTitle = locked.title,
            title = "Private game",
            feedKey = locked.canonicalKey,
            groupKey = "Former group",
            startMs = 1L,
            endMs = 2L,
            status = Recording.COMPLETE,
        )
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            db.channelDao().insertBatch(listOf(locked, open))
            db.playlistSourceDao().upsert(
                PlaylistSourceEntity(
                    id = source,
                    name = "Parent test",
                    sourceType = "M3U_PLAYLIST",
                    classificationMode = "CURATED_PASSTHROUGH",
                    priority = 0,
                    includeSportsReplayVod = true,
                ),
            )
            db.sportsReplayDao().insertBatch(listOf(replay))
            db.recordingDao().upsert(recording)
            val launched = ActivityScenario.launch(MainActivity::class.java).also { scenario = it }
            val vm = launched.enterPlayerForTest()
            withTimeout(15_000) {
                vm.uiState.first { s ->
                    s.allEnabledChannels.any { it.channelId == locked.channelId } &&
                        s.sportsReplays.any { it.replayId == replay.replayId } &&
                        s.recordings.any { it.id == recording.id }
                }
            }
            val originalUserAgent = vm.uiState.value.defaultUserAgent
            withContext(Dispatchers.Main) {
                assertNull(vm.submitParentPin("7901", true))
                assertTrue("Creating the PIN should unlock this session", vm.uiState.value.parent.unlocked)
                vm.changeParentRules(vm.uiState.value.parent.copy(groups = setOf(locked.bucket), lockReplays = true))
                assertTrue(locked.bucket in vm.uiState.value.parent.groups)
                assertTrue(vm.uiState.value.sportsReplays.any { it.replayId == replay.replayId })
                assertTrue(vm.uiState.value.recordings.any { it.id == recording.id })
                assertTrue(vm.canAccessRecording(recording))
            }
            launched.moveToState(Lifecycle.State.CREATED)
            launched.moveToState(Lifecycle.State.RESUMED)
            withTimeout(12_000) { vm.uiState.first { it.parent.restricted && it.allEnabledChannels.any { ch -> ch.channelId == open.channelId } } }
            assertFalse(vm.uiState.value.allEnabledChannels.any { it.channelId == locked.channelId })
            assertTrue("Seeded replay must disappear when lockReplays is relocked", vm.uiState.value.sportsReplays.isEmpty())
            assertFalse("Persisted recording from locked channel must be filtered out", vm.uiState.value.recordings.any { it.id == recording.id })
            assertFalse(vm.canAccessRecording(recording))
            withContext(Dispatchers.Main) {
                // Verify Settings mutations and parental rule edits are gated when relocked.
                assertTrue("Settings must be mutation-restricted after background relock", vm.uiState.value.isMutationRestricted)
                vm.selectSection(NavSection.SETTINGS)
                assertEquals(NavSection.SETTINGS, vm.uiState.value.activeSection)
                vm.setDefaultUserAgent("LockedAttempt/1.0")
                assertEquals(originalUserAgent, vm.uiState.value.defaultUserAgent)
                vm.changeParentRules(vm.uiState.value.parent.copy(groups = emptySet(), lockReplays = false))
                assertTrue(locked.bucket in vm.uiState.value.parent.groups)
                assertTrue(vm.uiState.value.parent.lockReplays)

                assertEquals(ctx.getString(R.string.parental_incorrect_pin), vm.submitParentPin("3790", false))
                assertNull(vm.submitParentPin("7901", false))
            }
            withTimeout(10_000) {
                vm.uiState.first { s ->
                    !s.parent.restricted &&
                        s.allEnabledChannels.any { it.channelId == locked.channelId } &&
                        s.sportsReplays.any { it.replayId == replay.replayId } &&
                        s.recordings.any { it.id == recording.id }
                }
            }
            assertTrue(vm.canAccessRecording(recording))
            withContext(Dispatchers.Main) {
                assertFalse(vm.uiState.value.isMutationRestricted)
                vm.setDefaultUserAgent("UnlockedAttempt/1.0")
                assertEquals("UnlockedAttempt/1.0", vm.uiState.value.defaultUserAgent)
                vm.setDefaultUserAgent(originalUserAgent)
            }
        } finally {
            runCatching { controls.disable() }
            runCatching { db.sportsReplayDao().deleteBySource(source) }
            runCatching { db.recordingDao().deleteIdle(recording.id) }
            runCatching { db.channelDao().deleteBySource(source) }
            runCatching { db.playlistSourceDao().deleteById(source) }
            runCatching { scenario?.close() }
        }
    }
}
