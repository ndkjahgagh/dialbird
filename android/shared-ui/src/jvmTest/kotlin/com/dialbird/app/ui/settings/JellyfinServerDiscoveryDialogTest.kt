package com.dialbird.app.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runComposeUiTest
import com.dialbird.app.JellyfinUiState
import com.dialbird.app.jellyfin.JellyfinDiscoveredServer
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class JellyfinServerDiscoveryDialogTest {
    private val den = JellyfinDiscoveredServer("http://192.168.1.61:8096", "srv", "Den", "192.168.1.61")
    private val signIns = mutableListOf<String>()

    private fun label(id: StringResource) = runBlocking { getString(id) }

    private fun ComposeUiTest.showDialog(
        state: JellyfinUiState = JellyfinUiState(),
        discover: (suspend () -> List<JellyfinDiscoveredServer>)?,
    ) {
        setContent {
            CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides object : PlatformUiBridge {}) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    ProvidePlatformBackHost {
                        JellyfinConfigDialog(
                            jellyfinState = state,
                            onStartQuickConnect = { signIns += it },
                            onCancelQuickConnect = {},
                            onSignInPassword = { url, _, _ -> signIns += url },
                            onDismiss = {},
                            onDiscoverServers = discover,
                        )
                    }
                }
            }
        }
        waitForIdle()
    }

    @Test
    fun choosingAFoundServerOnlyFillsInItsAddress() = runComposeUiTest {
        val reply = CompletableDeferred<List<JellyfinDiscoveredServer>>()
        var scans = 0
        showDialog { scans++; reply.await() }

        onNodeWithText(label(Res.string.settings_jellyfin_find_servers)).performScrollTo().performClick()
        waitForIdle()
        // Still focusable while scanning, and a second press does not start another scan.
        onNodeWithText(label(Res.string.source_hdhr_scanning)).assertIsEnabled().performClick()
        waitForIdle()
        assertEquals(1, scans)

        reply.complete(listOf(den))
        waitForIdle()
        onNode(hasSetTextAction() and hasText(den.address)).assertDoesNotExist()
        val choice = "Den · ${den.address}"
        onNodeWithText(choice).performScrollTo().performClick()
        waitForIdle()

        onNode(hasSetTextAction() and hasText(den.address)).assertExists()
        onNodeWithText(choice).assertIsSelected()
        assertTrue("Nothing may be sent before the user signs in", signIns.isEmpty())

        onNodeWithText(label(Res.string.settings_jellyfin_get_code_btn)).performScrollTo().performClick()
        assertEquals(listOf(den.address), signIns)
    }

    @Test
    fun anEmptyScanSaysSoAndCanBeRepeated() = runComposeUiTest {
        var scans = 0
        showDialog { if (++scans == 1) emptyList() else listOf(den) }
        val find = label(Res.string.settings_jellyfin_find_servers)
        val none = label(Res.string.settings_jellyfin_no_servers_found)

        onNodeWithText(find).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText(none).assertExists()

        onNodeWithText(find).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText(none).assertDoesNotExist()
        onNodeWithText("Den · ${den.address}").assertExists()
    }

    @Test
    fun scanningIsNotOfferedWhenRestrictedOrWhileACodeIsShowing() {
        val find = label(Res.string.settings_jellyfin_find_servers)
        runComposeUiTest {
            showDialog(discover = null)
            assertTrue(onAllNodesWithText(find).fetchSemanticsNodes().isEmpty())
        }
        runComposeUiTest {
            showDialog(JellyfinUiState(quickConnectCode = "123456")) { listOf(den) }
            assertTrue(onAllNodesWithText(find).fetchSemanticsNodes().isEmpty())
        }
    }
}
