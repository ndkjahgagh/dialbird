package com.dialbird.app.ui.guide

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import java.util.TimeZone

@OptIn(ExperimentalTestApi::class)
class GuideProgramAndSavedSearchTest {
    @Test
    fun keepPreservesDetailsAndRecordingFocusAndNeverConfirmsAReplacement() = runComposeUiTest {
        val channel = ChannelEntity(channelId = "ch", sourceId = "src", title = "Station", streamRef = "")
        val start = Instant.parse("2026-01-10T13:10:00Z").epochSecond
        val program = EpgProgramEntity(
            sourceId = "src", tvgIdLower = "ch", startEpochSec = start, endEpochSec = start + 3600,
            title = "Documentary", description = "A detailed programme synopsis",
        )
        val item = mutableStateOf(
            Recording(
                id = "first", channelId = "ch", sourceId = "src", channelTitle = "Station",
                groupKey = "", feedKey = "", title = "Local recording", status = Recording.ACTIVE,
                startMs = start * 1000, endMs = (start + 3600) * 1000,
            ),
        )
        val managed = mutableListOf<String>()
        var dismissed = 0
        val status = runBlocking { getString(Res.string.recordings_status_recording) }
        val keep = runBlocking { getString(Res.string.recordings_keep) }
        val stop = runBlocking { getString(Res.string.player_stop_recording) }
        val following = runBlocking { getString(Res.string.guide_following_programme) }
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                CompositionLocalProvider(LocalIsTvDevice provides true) {
                    ProgramDetailDialog(
                        channel = channel, program = program, nowSec = start + 60,
                        activeTimeZone = TimeZone.getTimeZone("UTC"), use24Hour = true, reminders = emptyList(),
                        onRecord = {}, onWatchLive = {}, onPlayCatchup = {}, onToggleReminder = {},
                        onOpenChannelOptions = {}, onDismiss = { dismissed++ }, isFollowedProgramme = true,
                        recordings = listOf(item.value), onManageLocal = { managed += it.id },
                    )
                }
            }
        }
        val originalId = onNodeWithText(program.description).fetchSemanticsNode().id
        onNodeWithText(status).performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        onNodeWithText(status).assertIsFocused().performClick()
        onNode(hasText("Local recording", substring = true) and hasText("13:10", substring = true)).assertExists()
        onNodeWithText(keep).performClick()
        waitForIdle()
        assertEquals(originalId, onNodeWithText(program.description).fetchSemanticsNode().id)
        onNodeWithText(status).assertIsFocused()
        onNodeWithText(following).assertIsOn()

        onNodeWithText(status).performClick()
        onNodeWithText(keep).assertExists()
        runOnIdle { item.value = item.value.copy(id = "replacement") }
        onNodeWithText(keep).assertDoesNotExist()
        runOnIdle {
            assertTrue(managed.isEmpty())
            assertEquals(0, dismissed)
        }
        onNodeWithText(status).performClick()
        onNode(hasText(stop) and hasClickAction()).performClick()
        runOnIdle {
            assertEquals(listOf("replacement"), managed)
            assertEquals(1, dismissed)
        }
    }

    @Test
    fun rangeUsesLocalCalendarDatesClockPreferenceAndDirectionalIsolation() {
        val zone = TimeZone.getTimeZone("America/Los_Angeles")
        val start = Instant.parse("2026-01-11T07:40:00Z").epochSecond
        val end = start + 2400
        val today = LocalDate.of(2026, 1, 10)
        val date = LocaleFormatters.formatFullDate(start * 1000, zone.toZoneId(), Locale.US)
        val tomorrow = LocaleFormatters.formatFullDate(end * 1000, zone.toZoneId(), Locale.US)
        val detail = formatGuideDetailRange(start, end, zone, Locale.US, true, false, today)
        assertFalse(detail.contains(date))
        assertTrue(detail.contains(tomorrow))
        assertTrue(detail.indexOf("23:40") in 0 until detail.indexOf("00:20"))
        val confirmation = formatGuideDetailRange(start, end, zone, Locale.US, false, true)
        assertTrue(confirmation.contains(date) && confirmation.contains(tomorrow))
        assertTrue(confirmation.contains("11:40") && confirmation.contains("12:20"))
        assertTrue(confirmation.startsWith('\u2068') && confirmation.endsWith('\u2069'))
    }

    @Test
    fun savedSearchGroupsItsTimeChoicesAndAnnouncesIndependentDvrStateAndStatus() =
        withTestDialbirdStore(channels = emptyList()) { store, _ ->
            val skip = runBlocking { getString(Res.string.guide_search_skip_dvr) }
            val any = runBlocking { getString(Res.string.guide_search_any_time) }
            val weekends = runBlocking { getString(Res.string.guide_search_weekends) }
            val info = runBlocking { getString(Res.string.guide_search_info) }
            val owner = store.uiState.value.activeProfile.id
            runComposeUiTest {
                setContent {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        SavedGuideSearchDialog(store.savedGuideSearches, owner, "News", null, {}, {}, {})
                    }
                }
                val timeGroup = SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)
                onNodeWithText(any).assert(hasAnyAncestor(timeGroup)).assertIsSelected()
                onNodeWithText(weekends).assert(hasAnyAncestor(timeGroup)).performClick()
                onNodeWithText(any).assertIsNotSelected()
                onNodeWithText(skip).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
                    .assertIsOff().performClick()
                onNodeWithText(skip).assertIsOn()
                onNodeWithText(weekends).assertIsSelected()
                onNodeWithText(info).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            }
        }
}
