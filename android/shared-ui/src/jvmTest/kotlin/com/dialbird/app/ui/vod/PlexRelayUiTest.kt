package com.dialbird.app.ui.vod

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.PlexUiState
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.ui.player.formatPlexRouteTierLabel
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.plex_manual_setup_toggle
import com.dialbird.shared.ui.generated.resources.plex_route_relay
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class PlexRelayUiTest {
    private val address = "https://198-51-100-9.abc.plex.direct:8443"

    @Test
    fun relayHasItsOwnLabelInEveryLanguage() {
        assertEquals(Res.string.plex_route_relay, plexRouteTierLabelRes(PlexRouteTier.RELAY))
        val labels = runBlocking {
            DialbirdLocales.SUPPORTED.map { getString(ComposeResourceStrings.environmentForTag(it.tag), Res.string.plex_route_relay) }
        }
        assertEquals(7, labels.filter { it.startsWith("Plex Relay") }.toSet().size)
    }

    @Test
    fun statsOverlayNamesRelay() = runComposeUiTest {
        val label = runBlocking { getString(Res.string.plex_route_relay) }
        setContent { Column { Text(formatPlexRouteTierLabel("RELAY")) } }
        onNodeWithText(label).assertExists()
    }

    private fun prefilledAddresses(tier: PlexRouteTier): Int {
        var found = -1
        runComposeUiTest {
            val toggle = runBlocking { getString(Res.string.plex_manual_setup_toggle) }
            setContent {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                    PlexQuickSignInCard(
                        plex = PlexUiState(activeBaseUrl = address, activeRouteTier = tier),
                        qrMatrixProvider = { null },
                        onStartPinAuth = {},
                        onCancelPinAuth = {},
                        onConfigureManualServer = { _, _, _, _ -> },
                    )
                }
            }
            onNodeWithText(toggle).performClick()
            waitForIdle()
            found = onAllNodesWithText(address).fetchSemanticsNodes().size
        }
        return found
    }

    @Test
    fun theManualFormNeverOffersARelayAddressForSaving() {
        assertEquals(1, prefilledAddresses(PlexRouteTier.WAN))
        assertEquals(0, prefilledAddresses(PlexRouteTier.RELAY))
    }
}
