package com.dialbird.app.ui

import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.dialbird.app.DialbirdStore
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.ui.recording.RecordDialog
import com.dialbird.app.ui.recording.RecordingsScreen
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class RecordingFormDeviceTest : DialogStoreDeviceFixture() {
    private val tv: Boolean get() =
        compose.activity.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK ==
            Configuration.UI_MODE_TYPE_TELEVISION
    private val utc = TimeZone.getTimeZone("UTC")
    private val dialog = hasAnyAncestor(isDialog())
    private val editable = SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText)

    private fun keyboardVisible() = compose.runOnIdle {
        WindowInspector.getGlobalWindowViews().any { view ->
            view.hasWindowFocus() &&
                ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
    }

    private fun evidence(action: String) {
        val config = compose.activity.resources.configuration
        val visible = keyboardVisible()
        val bottomPx = compose.runOnIdle {
            val view = WindowInspector.getGlobalWindowViews().singleOrNull { it.hasWindowFocus() }
            view?.let { ViewCompat.getRootWindowInsets(it) }?.getInsets(WindowInsetsCompat.Type.ime())?.bottom
        }
        instrumentation.sendStatus(2, Bundle().apply {
            putString("recordingForm", "$action tv=$tv ime=$visible imeBottomPx=$bottomPx " +
                "${config.screenWidthDp}x${config.screenHeightDp}dp fontScale=2")
        })
    }

    private fun back() {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        // The keyboard can report hidden before its insets have animated
        // away. Sending Down in that interval is still an editing command.
        compose.waitUntil(8_000L) {
            if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle {
                WindowInspector.getGlobalWindowViews().any { view ->
                    val insets = ViewCompat.getRootWindowInsets(view)
                    val ime = WindowInsetsCompat.Type.ime()
                    view.hasWindowFocus() && insets != null &&
                        !insets.isVisible(ime) && insets.getInsets(ime).bottom == 0
                }
            }
        }
        compose.waitForIdle()
    }

    // A TV IME can enqueue frames while the form changes its viewport and
    // validation footer. Keep one clock through the whole interaction. Require
    // normal Espresso idleness again after the form has been dismissed.
    private fun exerciseForm(actions: () -> Unit) {
        compose.waitForIdle()
        val previous = compose.mainClock.autoAdvance
        if (tv) compose.mainClock.autoAdvance = false
        try {
            actions()
        } finally {
            compose.mainClock.autoAdvance = previous
        }
        compose.waitForIdle()
    }

    private fun awaitForm(timeout: Long, condition: () -> Boolean) {
        compose.waitUntil(timeout) {
            if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeByFrame()
            condition()
        }
    }

    private fun edit(field: SemanticsMatcher, value: String, closeWithBack: Boolean) {
        val remote = tv
        val entry = compose.onNode(dialog and editable and field)
        // TV focus drives bring-into-view while the clock is stepped. The
        // touch scroll action itself requires an automatically advancing clock.
        if (!remote) entry.performScrollTo().assertIsDisplayed()
        if (remote) {
            entry.requestFocus()
            compose.mainClock.advanceTimeBy(400L)
            entry.assertIsFocused().assertIsDisplayed()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        } else {
            entry.performTouchInput { click() }
        }
        val editing = dialog and hasSetTextAction() and isFocused()
        compose.waitUntil(8_000L) {
            if (remote) compose.mainClock.advanceTimeByFrame()
            compose.onAllNodes(editing).fetchSemanticsNodes().isNotEmpty() && keyboardVisible()
        }
        if (!remote) {
            instrumentation.uiAutomation.waitForIdle(250, 3_000)
            compose.waitForIdle()
        }
        compose.onNode(editing).performTextReplacement(value)
        if (remote) compose.mainClock.advanceTimeBy(350L)
        val changed = dialog and editable and hasText(value)
        compose.onNode(changed).assertExists()
        if (closeWithBack || remote) {
            evidence("Back from editor")
            back()
            if (remote) {
                compose.mainClock.advanceTimeBy(320L)
                val fieldAfterBack = compose.onNode(changed).fetchSemanticsNode().config
                instrumentation.sendStatus(2, Bundle().apply {
                    val mode = fieldAfterBack.getOrElse(SemanticsProperties.StateDescription) { "unknown" }
                    val focused = fieldAfterBack.getOrElse(SemanticsProperties.Focused) { false }
                    putString("remoteAfterBack", "mode=$mode focused=$focused")
                })
                compose.waitUntil(5_000L) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.onAllNodes(changed and !hasSetTextAction() and isFocused())
                        .fetchSemanticsNodes().isNotEmpty()
                }
                evidence("Returned to remote navigation")
            }
            compose.onNode(isDialog()).assertExists()
            compose.onNode(changed).assertExists()
        }
    }

    private fun press(
        label: String,
        requireKeyboard: Boolean = false,
        role: androidx.compose.ui.semantics.Role? = null,
    ) {
        val remote = tv
        val base = dialog and hasText(label) and hasClickAction()
        val match = if (role != null) {
            base and SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, role)
        } else base
        val action = compose.onNode(match)
        if (remote) {
            // A preceding click can still be mounting the dialog as we freeze the clock.
            compose.waitUntil(5_000L) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodes(match).fetchSemanticsNodes().isNotEmpty()
            }
            // Move focus before scrolling. Otherwise the focused text field
            // can keep asking to be brought back into the short viewport.
            action.requestFocus()
            compose.mainClock.advanceTimeBy(400L)
            action.assertIsFocused()
        }
        if (!remote) {
            compose.waitUntil(5_000L) {
                instrumentation.uiAutomation.waitForIdle(100, 1_000)
                compose.waitForIdle()
                runCatching {
                    val targetNode = action.fetchSemanticsNode()
                    if (hasAnyAncestor(hasScrollAction()).matches(targetNode)) {
                        action.performScrollTo()
                        compose.waitForIdle()
                    }
                    action.assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }
        }
        action.assertIsDisplayed().assertIsEnabled()
        val node = action.fetchSemanticsNode()
        assertEquals("$label clipped vertically", node.size.height.toFloat(), node.boundsInWindow.height, 1f)
        assertEquals("$label clipped horizontally", node.size.width.toFloat(), node.boundsInWindow.width, 1f)
        evidence(label)
        if (remote) {
            action.assertIsFocused()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            compose.mainClock.advanceTimeBy(400L)
        } else {
            if (requireKeyboard) assertTrue("Keyboard closed before tapping $label", keyboardVisible())
            action.performTouchInput { click() }
        }
    }

    @Test
    fun dateAndTimeChangesSurvivePickerBackAndFormReentry() {
        seed(groups = 1)
        val store = loadStore(tv, visible = 1)
        val channel = store.uiState.value.visibleChannels.single()
        val open = mutableStateOf(true)
        val zone = utc.toZoneId()
        // A future UTC start with no guide end leaves the editable form in
        // Later mode. Pick midweek so the target is inside a narrow calendar.
        val targetDay = LocalDate.now(zone).plusMonths(2).withDayOfMonth(11)
            .with(TemporalAdjusters.nextOrSame(DayOfWeek.WEDNESDAY))
        val initial = targetDay.minusDays(1).atTime(9, 5).atZone(zone)
        val nextDay = initial.plusDays(1)
        val changed = nextDay.plusHours(1).plusMinutes(30)
        val use24 = store.uiState.value.use24HourTime
        fun day(value: ZonedDateTime) =
            LocaleFormatters.formatDayDate(value.toInstant().toEpochMilli(), zone, Locale.ENGLISH)
        fun time(value: ZonedDateTime) =
            LocaleFormatters.formatTimeWithZone(value.toInstant().toEpochMilli(), zone, use24, Locale.ENGLISH)
        fun assertDraft(value: ZonedDateTime) {
            awaitForm(5_000L) { compose.onAllNodes(dialog and editable and hasText("New title")).fetchSemanticsNodes().size == 1 }
            compose.onNode(isDialog()).assertExists()
            compose.onNode(dialog and editable and hasText("37")).assertExists()
            if (tv) {
                compose.onNode(dialog and hasText("${day(value)} · ${time(value)}")).assertExists()
            } else {
                compose.onNode(dialog and hasClickAction() and hasText(day(value))).assertExists()
                compose.onNode(dialog and hasClickAction() and hasText(time(value))).assertExists()
            }
            evidence("Draft ${day(value)} ${time(value)}")
        }
        fun assertPicker(title: String) {
            compose.onNode(isDialog()).assertExists()
            compose.onNode(dialog and hasText(title)).assertIsDisplayed()
            compose.onNode(dialog and editable and hasText("New title")).assertDoesNotExist()
        }
        fun touchPickerControl(match: SemanticsMatcher) {
            val button = dialog and hasClickAction() and match
            awaitForm(5_000L) { compose.onAllNodes(button).fetchSemanticsNodes().size == 1 }
            val node = compose.onNode(button)
            if (hasAnyAncestor(hasScrollAction()).matches(node.fetchSemanticsNode())) node.performScrollTo()
            node.assertIsEnabled().assertIsDisplayed().performTouchInput { click() }
            compose.waitForIdle()
        }
        mount(tv, fontScale = 2f) {
            if (open.value) RecordDialog(
                channel = channel, programTitle = "Original", startSec = initial.toEpochSecond(), endSec = null,
                zone = utc, viewModel = store, onDismiss = { open.value = false },
            )
        }
        exerciseForm {
            edit(hasText("Original"), "New title", closeWithBack = true)
            edit(hasText("60"), "37", closeWithBack = true)
            assertDraft(initial)
            if (tv) {
                press("+1 day")
                assertDraft(nextDay)
                press("+1 hr")
                repeat(2) { press("+15 min", role = androidx.compose.ui.semantics.Role.Button) }
            } else {
                press(day(initial))
                assertPicker("Select Date")
                val month = nextDay.month.getDisplayName(TextStyle.FULL, Locale.US)
                touchPickerControl(hasText("$month ${nextDay.dayOfMonth}", substring = true))
                touchPickerControl(hasText("Confirm"))
                assertDraft(nextDay)
                press(time(nextDay))
                assertPicker("Select Time")
                touchPickerControl(hasContentDescription("10", substring = true))
                // Material keeps the hour dial open after keyboard or accessibility
                // input. Select the minute field explicitly in either input mode.
                touchPickerControl(hasContentDescription("Select minutes"))
                touchPickerControl(hasContentDescription("35", substring = true))
                touchPickerControl(hasText("Confirm"))
            }
            assertDraft(changed)
            if (!tv) {
                for ((button, heading) in listOf(day(changed) to "Select Date", time(changed) to "Select Time")) {
                    press(button)
                    assertPicker(heading)
                    back()
                    assertDraft(changed)
                }
            }
            press("Cancel")
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        assertFalse(open.value)
        assertTrue(store.uiState.value.recordings.isEmpty())
    }

    @Test
    fun editedTitleSurvivesBackAndInvalidDurationLeavesCancelAvailable() {
        seed(groups = 1)
        val store = loadStore(tv, visible = 1)
        val channel = store.uiState.value.visibleChannels.single()
        val open = mutableStateOf(true)
        mount(tv, fontScale = 2f) {
            if (open.value) RecordDialog(
                channel = channel, programTitle = "Original", startSec = null, endSec = null,
                zone = utc, viewModel = store, onDismiss = { open.value = false },
            )
        }
        exerciseForm {
            edit(hasText("Original"), "Updated title", closeWithBack = true)
            press("Later")
            edit(hasText("60"), "0", closeWithBack = false)
            press("Schedule", requireKeyboard = true)
            val error = "Enter a duration from 1 to 720 minutes."
            awaitForm(5_000L) { compose.onAllNodesWithText(error).fetchSemanticsNodes().isNotEmpty() }
            val validation = compose.onNodeWithText(error).assertIsDisplayed()
            if (tv) {
                compose.mainClock.advanceTimeBy(400L)
                val shown = validation.fetchSemanticsNode().boundsInWindow
                compose.mainClock.advanceTimeBy(350L)
                assertEquals(shown, validation.assertIsDisplayed().fetchSemanticsNode().boundsInWindow)
            }
            assertTrue(open.value)
            if (keyboardVisible()) back()
            edit(hasText("0"), "25", closeWithBack = false)
            compose.onNodeWithText(error).assertDoesNotExist()
            press("Cancel", requireKeyboard = true)
        }
        compose.waitUntil(5_000L) { !open.value }
        compose.onNode(isDialog()).assertDoesNotExist()
        assertTrue(store.uiState.value.recordings.isEmpty())
    }

    private fun awaitInitialTvFocus(label: String) {
        if (!tv) return
        val target = dialog and hasText(label) and isFocused()
        awaitForm(8_000L) { compose.onAllNodes(target).fetchSemanticsNodes().isNotEmpty() }
        if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeBy(400L)
        compose.onNode(target).assertIsFocused().assertIsDisplayed()
    }

    private fun openRecurringRule(store: DialbirdStore) {
        mount(tv, fontScale = 2f) {
            RecordingsScreen(store.uiState.collectAsState().value, store, utc)
        }
        val add = hasText("Add Rule") and hasClickAction()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(add)
        compose.onNode(add).performScrollTo().assertIsDisplayed().performClick()
        // The scaffold requests the first rule type after its dialog window
        // receives focus. Wait for that real transition before navigating away.
        awaitInitialTvFocus("Team")
    }

    private fun selectFirstStation() {
        val result = hasText("Station 0") and hasClickAction() and !editable
        val choices = hasScrollToIndexAction() and dialog
        if (tv) {
            compose.onNode(dialog and editable and hasText("Station 0")).assertIsFocused()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            awaitForm(5_000L) {
                compose.onAllNodes(dialog and result and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(dialog and result).assertIsFocused().assertIsDisplayed()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitInitialTvFocus("Choose a channel")
        } else {
            compose.onNode(choices).performScrollToNode(result)
            compose.onNode(dialog and result).assertIsDisplayed().performTouchInput { click() }
        }
    }

    @Test
    fun channelPickerBackRestoresPriorSelectionAndKeyboardOnReentry() {
        seed(groups = 1, stations = 2)
        val store = loadStore(tv, visible = 2)
        openRecurringRule(store)
        exerciseForm {
            press("Repeating time")
            val chooseLabel = "Choose a channel"
            val choose = dialog and hasText(chooseLabel) and hasClickAction()
            val search = dialog and editable and hasText("Search channels")
            val original = dialog and hasText("Channel: Station 0")
            fun assertReturnedToForm() {
                awaitForm(5_000L) {
                    compose.onAllNodes(choose).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNode(isDialog()).assertExists()
                compose.onNode(search).assertDoesNotExist()
                awaitInitialTvFocus(chooseLabel)
                compose.onNode(original).performScrollTo().assertIsDisplayed()
                assertFalse(keyboardVisible())
            }

            press(chooseLabel)
            edit(hasText("Search channels"), "Station 0", closeWithBack = true)
            selectFirstStation()
            assertReturnedToForm()

            press(chooseLabel)
            edit(hasText("Station 0"), "Absent station", closeWithBack = true)
            val empty = hasText("No matching channels")
            val choices = dialog and hasScrollToIndexAction()
            awaitForm(5_000L) {
                compose.onAllNodes(dialog and hasText("Station 0") and hasClickAction() and !editable)
                    .fetchSemanticsNodes().isEmpty()
            }
            compose.onNode(choices).performScrollToNode(empty)
            compose.onNode(dialog and empty).assertIsDisplayed()
            back()
            assertReturnedToForm()

            // Re-enter the native IME and search for a different station. Back
            // cancels the picker, so a changed query must never change the rule.
            press(chooseLabel)
            edit(hasText("Absent station"), "Station 1", closeWithBack = true)
            val alternative = hasText("Station 1") and hasClickAction() and !editable
            awaitForm(5_000L) { compose.onAllNodes(dialog and empty).fetchSemanticsNodes().isEmpty() }
            compose.onNode(choices).performScrollToNode(alternative)
            compose.onNode(dialog and alternative).assertIsDisplayed()
            back()
            assertReturnedToForm()
            compose.onNode(dialog and hasText("Channel: Station 1")).assertDoesNotExist()
            evidence("Picker returned to Station 0")
            press("Cancel")
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        assertTrue(runBlocking { database.autoDvrRuleDao().getAll() }.isEmpty())
    }

    @Test
    fun recurringLabelsAndNamedControlsRemainReachableAtDoubleText() {
        seed(groups = 1)
        val labels = listOf("Weekend match report", "Evening news review")
        val rows = labels.mapIndexed { index, label ->
            AutoDvrRuleEntity(
                id = "display-$index", label = label, ruleType = AutoDvrRuleTypes.RECURRING,
                channelId = "station-0", matchQuery = label, enabled = false,
                recurrenceRule = "WEEKLY:${index + 1}", recurrenceStartMinutes = 720,
                recurrenceDurationMinutes = 30,
            )
        }
        runBlocking { database.autoDvrRuleDao().upsertAll(rows) }
        val store = loadStore(tv, visible = 1)
        compose.waitUntil(8_000L) { store.uiState.value.autoDvrRules.size == 2 }
        mount(tv, fontScale = 2f) {
            RecordingsScreen(store.uiState.collectAsState().value, store, utc)
        }
        val list = compose.onNode(hasScrollToIndexAction())
        for (label in labels) {
            list.performScrollToNode(hasText(label))
            val title = compose.onNodeWithText(label, useUnmergedTree = true).performScrollTo().assertIsDisplayed()
            val text = mutableListOf<TextLayoutResult>()
            title.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(text)) }
            val layout = text.single()
            val node = title.fetchSemanticsNode()
            val glyphs = label.indices.filterNot { label[it].isWhitespace() }.map(layout::getBoundingBox)
            val end = layout.getLineEnd(layout.lineCount - 1, visibleEnd = true)
            val visible = glyphs.count {
                it.left >= -1f && it.right <= node.boundsInWindow.width + 1f &&
                    it.top >= -1f && it.bottom <= node.boundsInWindow.height + 1f
            }
            val details = "$label ${layout.size} bounds=${node.boundsInWindow} lines=${layout.lineCount}" +
                " paragraph=${layout.multiParagraph.width}×${layout.multiParagraph.height}" +
                " glyphs=$visible/${glyphs.size} end=$end/${label.length} overflow=${layout.hasVisualOverflow}"
            evidence(details)
            assertEquals(label, layout.layoutInput.text.text)
            assertEquals(details, label.length, end)
            assertEquals(details, glyphs.size, visible)
            assertFalse(details, layout.didOverflowHeight)
            assertFalse(details, (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
            // Text may retain the column's wider paragraph allocation. Only
            // that discrepancy is safe after verifying every painted glyph.
            if (layout.hasVisualOverflow) {
                assertTrue(details, layout.multiParagraph.width > layout.size.width)
            }
            assertEquals(node.size.width.toFloat(), node.boundsInWindow.width, 1f)
            assertEquals(node.size.height.toFloat(), node.boundsInWindow.height, 1f)
            for (action in listOf("Enable auto-record rule $label", "Edit · $label", "Delete · $label")) {
                compose.onNodeWithContentDescription(action)
                    .performScrollTo().assertIsDisplayed().assertHasClickAction()
            }
            evidence("Rule title ${layout.lineCount} lines, named controls")
        }
        val editAction = compose.onNodeWithContentDescription("Edit · ${labels.last()}").performScrollTo()
        if (tv) {
            editAction.requestFocus().assertIsFocused()
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        } else {
            editAction.performTouchInput { click() }
        }
        awaitInitialTvFocus("Team")
        exerciseForm {
            edit(hasText(labels.last()), "Unsaved changes", closeWithBack = true)
            press("Cancel")
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        assertEquals(rows.toSet(), runBlocking { database.autoDvrRuleDao().getAll().toSet() })
    }

    @Test
    fun recurringNameAndChannelSurviveBackAndSaveExactlyOneWeeklyRule() {
        seed(groups = 1)
        val store = loadStore(tv, visible = 1)
        assertTrue(store.uiState.value.enabledModules.effectiveDvr)
        openRecurringRule(store)
        exerciseForm {
            press("Repeating time")
            edit(hasText("Rule name (optional)"), "Draft", closeWithBack = false)
            press("Save Rule", requireKeyboard = true)
            compose.onNodeWithText("Choose a channel to record.").assertIsDisplayed()
            assertTrue(runBlocking { database.autoDvrRuleDao().getAll() }.isEmpty())
            if (keyboardVisible()) back()
            press("Choose a channel")
            edit(hasText("Search channels"), "Station 0", closeWithBack = true)
            selectFirstStation()
            press("Monday")
            edit(hasText("Draft"), "Weekly news", closeWithBack = false)
            press("Save Rule", requireKeyboard = true)
        }
        compose.waitUntil(10_000L) {
            runBlocking { database.autoDvrRuleDao().getAll() }.isNotEmpty()
        }
        compose.onNode(isDialog()).assertDoesNotExist()
        val saved = runBlocking { database.autoDvrRuleDao().getAll() }.single()
        assertEquals("Weekly news", saved.label)
        assertEquals("station-0", saved.channelId)
        assertEquals("WEEKLY:1", saved.recurrenceRule)
    }
}
