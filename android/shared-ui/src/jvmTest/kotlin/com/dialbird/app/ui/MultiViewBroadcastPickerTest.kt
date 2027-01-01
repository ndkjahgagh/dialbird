package com.dialbird.app.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import com.dialbird.app.sports.GameFeedOption
import com.dialbird.app.ui.sports.BroadcastPickerDialog
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class MultiViewBroadcastPickerTest {
    @Test fun remoteAddsChosenBroadcastAndCannotAddOfflineFeed() {
        val add = runBlocking { getString(Res.string.multiview_add_feed) }
        val feeds = listOf("Home", "Away", "Offline").map {
            GameFeedOption(channelId = it, sourceId = "src", title = it)
        }
        var added = -1
        var watched = -1
        runDesktopComposeUiTest(width = 1280, height = 920) {
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides true,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        ProvidePlatformBackHost {
                            BroadcastPickerDialog(
                                title = "Home vs Away", feeds = feeds, recommendedIndex = 0, activeIndex = 0,
                                isInPlayer = false, unhealthyIds = setOf("Offline"),
                                onSelectFeed = { watched = it }, onAddToMultiView = { added = it }, onDismiss = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithContentDescription("$add, Offline").assertDoesNotExist()
            onNodeWithContentDescription("$add, Away").assertIsDisplayed().requestFocus().assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals(1, added)
            assertEquals(-1, watched)
        }
    }
}
