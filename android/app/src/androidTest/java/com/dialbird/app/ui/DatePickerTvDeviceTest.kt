package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import java.time.LocalDate
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Verifies UI-F04: DialbirdDatePickerDialog uses D-pad steppers on TV without opening an IME text field. */
class DatePickerTvDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun tvDatePickerStepsDateWithoutEditableTextField() {
        val selected = mutableStateOf<LocalDate?>(null)
        val open = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    if (open.value) {
                        DialbirdDatePickerDialog(
                            initialDate = LocalDate.of(2026, 2, 28),
                            onDateSelected = {
                                selected.value = it
                                open.value = false
                            },
                            onDismiss = { open.value = false },
                        )
                    }
                }
            }
        }
        // Zero editable TextFields (no Material3 DisplayMode.Input IME trap on TV!)
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        // Increase Day from Feb 28 -> wraps to Feb 01
        compose.onNodeWithContentDescription("Increase Day").performClick()
        // Increase Year from 2026 -> 2027
        compose.onNodeWithContentDescription("Increase Year").performClick()
        // Increase Month from Feb -> Mar
        compose.onNodeWithContentDescription("Increase Month").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitForIdle()
        assertEquals(LocalDate.of(2027, 3, 1), selected.value)
    }

    @Test
    fun tvDatePickerClampsLeapDayWhenSteppingYear() {
        val selected = mutableStateOf<LocalDate?>(null)
        compose.setContent {
            CompositionLocalProvider(LocalIsTvDevice provides true) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    DialbirdDatePickerDialog(
                        initialDate = LocalDate.of(2028, 2, 29),
                        onDateSelected = { selected.value = it },
                        onDismiss = {},
                    )
                }
            }
        }
        compose.onNodeWithContentDescription("Increase Year").performClick()
        compose.onNodeWithText("Confirm").performClick()
        compose.waitForIdle()
        assertEquals(LocalDate.of(2029, 2, 28), selected.value)
    }
}
