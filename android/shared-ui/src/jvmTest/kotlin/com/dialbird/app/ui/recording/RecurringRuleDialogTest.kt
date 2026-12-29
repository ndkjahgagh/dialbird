package com.dialbird.app.ui.recording

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ReminderAlarmNotice
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class RecurringRuleDialogTest {
    private val originalLocale = Locale.getDefault()

    @Before
    fun useEnglish() {
        resetJvmKeyRepeatState()
        Locale.setDefault(Locale.ENGLISH)
    }

    @After
    fun restoreLocale() {
        resetJvmKeyRepeatState()
        Locale.setDefault(originalLocale)
    }

    private data class Saved(
        val label: String,
        val channelId: String,
        val rules: List<String>,
        val start: Int,
        val duration: Int,
        val pre: Int,
        val post: Int,
    )

    private val channels = listOf(
        ChannelEntity(channelId = "ch-a", sourceId = "s", streamRef = "https://example.invalid/a.ts", title = "Alpha One", visibility = "visible"),
        ChannelEntity(channelId = "tuner", sourceId = SourceType.JELLYFIN_LIVE_SOURCE_ID, streamRef = "jellyfin:a", title = "Tuner One", visibility = "visible"),
    )

    private fun recurring(id: String, label: String, rule: String, start: Int, duration: Int) = AutoDvrRuleEntity(
        id = id, label = label, ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = label, channelId = "ch-a",
        recurrenceRule = rule, recurrenceStartMinutes = start, recurrenceDurationMinutes = duration,
    )

    private fun dialogTest(
        initialRule: AutoDvrRuleEntity? = null,
        existingRules: List<AutoDvrRuleEntity> = emptyList(),
        tv: Boolean = false,
        block: ComposeUiTest.(saved: () -> Saved?) -> Unit,
    ) = runComposeUiTest {
        var saved: Saved? = null
        setContent {
            val inputMode = remember {
                object : InputModeManager {
                    override val inputMode: InputMode = if (tv) InputMode.Keyboard else InputMode.Touch
                    override fun requestInputMode(inputMode: InputMode): Boolean = true
                }
            }
            CompositionLocalProvider(LocalIsTvDevice provides tv, LocalInputModeManager provides inputMode) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    AddAutoDvrRuleDialog(
                        channels = channels,
                        defaultPrePad = 2,
                        defaultPostPad = 30,
                        initialRule = initialRule,
                        existingRules = existingRules,
                        use24HourTime = true,
                        locale = Locale.ENGLISH,
                        onSaveRecurring = { label, channelId, rules, start, duration, pre, post ->
                            saved = Saved(label, channelId, rules, start, duration, pre, post)
                        },
                        onSave = { _, _, _, _, _, _ -> error("a repeating rule has its own save") },
                        onDismiss = {},
                    )
                }
            }
        }
        waitForIdle()
        block { saved }
    }

    private fun ComposeUiTest.save() {
        onNodeWithText("Save Rule").performClick()
        waitForIdle()
    }

    @Test
    fun presetsReflectBothPresetAndIndividualDayChoices() = dialogTest {
        onNodeWithText("Repeating time").performScrollTo().performClick()
        onNodeWithText("Every day").performScrollTo().performClick()
        onNodeWithText("Every day").assertIsSelected()
        onNodeWithText("Monday to Friday").assertIsNotSelected().performClick()
        onNodeWithText("Monday to Friday").assertIsSelected()
        onNodeWithText("Every day").assertIsNotSelected()
        onNodeWithText("Monday").performScrollTo().assertIsOn().performClick()
        onNodeWithText("Monday to Friday").assertIsNotSelected()
    }

    @Test
    fun aRepeatingRuleNeedsAChannelAndADayAndIsSavedPerDayPattern() = dialogTest { saved ->
        onNodeWithText("Repeating time").performScrollTo().performClick()
        waitForIdle()
        save()
        onNodeWithText("Choose a channel to record.").assertExists().assertIsDisplayed()

        onNodeWithText("Choose a channel").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Tuner One").assertDoesNotExist()
        onNodeWithText("Alpha One").performClick()
        waitForIdle()
        save()
        onNodeWithText("Choose at least one day.").assertExists().assertIsDisplayed()
        assertNull(saved())

        onNodeWithText("Monday").performScrollTo().performClick()
        onNodeWithText("Wednesday").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Monday").assertIsOn()
        onNodeWithText("These days are saved as separate rules with the same name and time.").assertExists()
        onNode(hasSetTextAction()).performScrollTo().performTextInput("Quiz night")
        save()
        assertEquals(Saved("Quiz night", "ch-a", listOf("WEEKLY:1", "WEEKLY:3"), 20 * 60, 60, 2, 30), saved())
    }

    @Test
    fun theTvPickerMovesAnOvernightRuleAndReturnsFocusToItsField() =
        dialogTest(initialRule = recurring("r", "Late", "DAILY", 23 * 60, 120), tv = true) { saved ->
            onNodeWithText("End time: 01:00 (next day)").assertExists()
            onNodeWithText("Start time: 23:00").performScrollTo().performClick()
            waitForIdle()
            onNodeWithContentDescription("Decrease Hour").performClick()
            onNodeWithText("Confirm").performClick()
            waitForIdle()
            onNodeWithText("Start time: 22:00").assertIsFocused()
            onNodeWithText("End time: 00:00 (next day)").assertExists()
            save()
            assertEquals(Saved("Late", "ch-a", listOf("DAILY"), 22 * 60, 120, 2, 30), saved())
        }

    /** Focuses a control and presses OK, the way a TV remote does. */
    private fun ComposeUiTest.pressOk(text: String) {
        val control = onNodeWithText(text)
        control.performScrollTo().requestFocus()
        waitForIdle()
        control.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
    }

    @Test
    fun onTvFocusStaysOnThePressedTypeAndReturnsToTheChannelButton() =
        dialogTest(initialRule = recurring("r", "Late", "DAILY", 23 * 60, 120), tv = true) { _ ->
            pressOk("Start time: 23:00")
            onNodeWithText("Confirm").performClick()
            waitForIdle()
            onNodeWithText("Start time: 23:00").assertIsFocused()

            pressOk("Keyword")
            onNodeWithText("Keyword").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            onNodeWithText("Keyword").assertIsSelected().assertIsFocused()

            pressOk("Repeating time")
            onNodeWithText("Repeating time").assertIsSelected().assertIsFocused()

            pressOk("Choose a channel")
            onNodeWithText("Back").performClick()
            waitForIdle()
            onNodeWithText("Choose a channel").assertIsFocused()

            pressOk("Choose a channel")
            onNodeWithText("Alpha One").performClick()
            waitForIdle()
            onNodeWithText("Choose a channel").assertIsFocused()
        }

    @Test
    fun aMonthlyRuleFromABackupKeepsItsDay() =
        dialogTest(initialRule = recurring("r", "Monthly", "MONTHLY:15", 600, 60)) { saved ->
            onNodeWithText("Monthly on day 15").assertExists()
            save()
            assertEquals(listOf("MONTHLY:15"), saved()?.rules)
        }

    @Test
    fun anOverlappingRuleOnTheSameChannelIsRefused() {
        val other = recurring("other", "Early news", "WEEKDAYS", 630, 60)
        val edited = recurring("r", "Show", "WEEKLY:2", 600, 60)
        dialogTest(initialRule = edited, existingRules = listOf(edited, other)) { saved ->
            save()
            onNodeWithText("This time overlaps the rule “Early news” on the same channel.").assertExists()
            assertNull(saved())
        }
    }

    @Test
    fun theRuleListNamesTheTypeAndShowsTheSchedule() = runComposeUiTest {
        setContent {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                AutoDvrRulesCard(
                    rules = listOf(recurring("r", "Late", "WEEKDAYS", 23 * 60, 120)),
                    channelsById = channels.associateBy { it.channelId },
                    hasFavoriteTeams = false,
                    use24HourTime = true,
                    locale = Locale.ENGLISH,
                    onAutoRecordMyTeams = {},
                    onAddRule = {},
                    onToggleRule = { _, _ -> },
                    onDeleteRule = {},
                )
            }
        }
        waitForIdle()
        onNodeWithText("Repeating time").assertExists()
        onNodeWithText("Scheduled").assertDoesNotExist()
        onNodeWithText("Monday to Friday · 23:00–01:00 (next day)", substring = true).assertExists()
        onNodeWithContentDescription("Edit · Late").assertExists()
        onNodeWithContentDescription("Delete · Late").assertExists()
    }

    @Test
    fun theReminderNoticeShowsOnlyWhileAndroidRefusesExactAlarms() = runComposeUiTest {
        val title = "Reminders may be late"
        var allowed by mutableStateOf(false)
        var sdk by mutableStateOf(34)
        setContent {
            val exact = allowed
            val bridge = remember(exact) {
                object : PlatformUiBridge {
                    override fun hasExactAlarmPermission(): Boolean = exact
                }
            }
            CompositionLocalProvider(LocalDialbirdPlatformUi provides bridge) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) { ReminderAlarmNotice(sdkInt = sdk) }
            }
        }
        waitForIdle()
        onNodeWithText(title).assertExists()
        // This platform has no permission screen, so the button explains the path instead.
        onNodeWithText("Open Android Settings").performClick()
        waitForIdle()
        onNodeWithText("Special app access", substring = true).assertExists()

        allowed = true
        waitForIdle()
        onNodeWithText(title).assertDoesNotExist()

        allowed = false
        sdk = 30
        waitForIdle()
        onNodeWithText(title).assertDoesNotExist()
    }
}
