package com.dialbird.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.ui.guide.GuideLoadingRows
import com.dialbird.app.ui.theme.LocalMotionEnabled
import com.dialbird.app.ui.theme.rememberShimmerProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class GuideShimmerTest {
    @Test
    fun sharedAnimationAdvancesWithoutRecomposingRowsAndStopsForReducedMotion() = runComposeUiTest {
        mainClock.autoAdvance = false
        try {
            val motion = mutableStateOf(true)
            var clock: State<Float>? = null
            var compositions = 0
            setContent {
                CompositionLocalProvider(LocalMotionEnabled provides motion.value) {
                    val progress = rememberShimmerProgress()
                    Column {
                        SideEffect {
                            clock = progress
                            compositions++
                        }
                        GuideLoadingRows(rows = 6, includeHeader = true, progress = progress)
                    }
                }
            }
            mainClock.advanceTimeBy(96L)
            waitForIdle()
            val before = requireNotNull(clock).value
            val settled = compositions
            mainClock.advanceTimeBy(240L)
            waitForIdle()
            assertTrue(requireNotNull(clock).value > before)
            assertEquals(settled, compositions)
            motion.value = false
            mainClock.advanceTimeBy(48L)
            waitForIdle()
            assertNull(clock)
        } finally {
            mainClock.autoAdvance = true
        }
    }
}
