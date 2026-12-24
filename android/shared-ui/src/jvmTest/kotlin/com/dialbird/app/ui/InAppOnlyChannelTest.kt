package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.ActivePlaybackState
import com.dialbird.app.DialbirdStore
import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.cast.CastConnectionState
import com.dialbird.app.cast.CastSessionUiState
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.ui.browse.BrowseChannelContextMenuHost
import com.dialbird.app.ui.guide.TvGuideScreen
import com.dialbird.app.ui.player.PlayerDiagnosticsState
import com.dialbird.app.ui.player.PlayerProgressState
import com.dialbird.app.ui.player.PlayerRecoveryOptionsDialog
import com.dialbird.app.ui.player.PlayerTopOsdHeader
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/** A Jellyfin tuner channel plays only in the app's own player, so nothing may offer to send it elsewhere. */
@OptIn(ExperimentalTestApi::class)
class InAppOnlyChannelTest {
    private val ordinary = channel("ordinary", "src-ui", "Alpha News")
    private val tuner = channel("tuner", SourceType.JELLYFIN_LIVE_SOURCE_ID, "Bravo News")

    private fun channel(id: String, sourceId: String, title: String) = ChannelEntity(
        channelId = id, sourceId = sourceId, streamRef = "https://example.invalid/$id.ts", title = title, visibility = "visible",
    )

    @Composable
    private fun Host(content: @Composable () -> Unit) = CompositionLocalProvider(
        LocalIsTvDevice provides false,
        LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
        LocalCastChannel provides {},
    ) {
        DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
            Box(Modifier.size(420.dp, 900.dp)) { content() }
        }
    }

    private fun DialbirdStore.state() = uiState.value.copy(
        isTvDevice = false, cast = CastSessionUiState(isSupported = true), activeSection = NavSection.TV_GUIDE,
        visibleChannels = listOf(ordinary, tuner), hasLoadedCatalog = true, tvGuideGridMode = false,
    )

    /** Shows [content] for each channel and checks how many of [actions] it offers. */
    private fun offeredOnlyForOrdinaryChannels(
        vararg actions: String,
        content: @Composable (DialbirdStore, MainUiState, ChannelEntity) -> Unit,
    ) = runComposeUiTest {
        withTestDialbirdStore(channels = listOf(ordinary)) { store, _ ->
            var shown by mutableStateOf(ordinary)
            setContent { Host { key(shown) { content(store, store.state(), shown) } } }
            for (channel in listOf(ordinary, tuner)) {
                shown = channel
                waitForIdle()
                for (action in actions) {
                    assertEquals("$action for ${channel.title}", if (channel == ordinary) 1 else 0, onAllNodesWithText(action).fetchSemanticsNodes().size)
                }
            }
        }
    }

    @Test
    fun channelOptionsOfferNeitherCastNorAnotherPlayer() =
        offeredOnlyForOrdinaryChannels("Cast to TV", "Open in External Player") { store, state, channel ->
            BrowseChannelContextMenuHost(channel, state, store, onDismiss = {})
        }

    @Test
    fun theGuideOffersNeitherCastNorAnotherPlayer() = runComposeUiTest {
        withTestDialbirdStore(channels = listOf(ordinary)) { store, _ ->
            setContent { Host { TvGuideScreen(store.state(), store, TimeZone.getTimeZone("UTC"), isPhoneCompact = true) } }
            for (channel in listOf(ordinary, tuner)) {
                onNodeWithContentDescription("Channel options for ${channel.title}").performClick()
                waitForIdle()
                for (action in listOf("Cast to TV", "Open in External Player")) {
                    assertEquals("$action for ${channel.title}", if (channel == ordinary) 1 else 0, onAllNodesWithText(action).fetchSemanticsNodes().size)
                }
                onNodeWithText("Close").performClick()
                waitForIdle()
            }
        }
    }

    @Test
    fun aFailedChannelOffersNoOtherPlayer() = offeredOnlyForOrdinaryChannels("External Player") { store, state, channel ->
        PlayerRecoveryOptionsDialog(
            viewModel = store,
            state = state,
            sp = ActivePlaybackState(isSinglePlayerOpen = true, activeChannelId = channel.channelId, activeSourceId = channel.sourceId),
            platformUi = LocalDialbirdPlatformUi.current,
            onOpenPlaybackOptions = {},
            onOpenFeedback = {},
            onRequestExternalPlayer = {},
            onDismiss = {},
        )
    }

    private val castUi = object : CastUiDelegate {
        @Composable
        override fun ToolbarBadge(castState: CastSessionUiState, onClick: () -> Unit, modifier: Modifier) = BasicText("cast badge")

        @Composable
        override fun MiniBar(store: DialbirdStore, onOpenRemote: () -> Unit, modifier: Modifier) = Unit

        @Composable
        override fun RemotePlayerOverlay(
            store: DialbirdStore, channelTitle: String, channelSubtitle: String, logoUrl: String, isLive: Boolean,
            hasFeedOptions: Boolean, feedOptionsCount: Int, onOpenRoutePicker: () -> Unit, onOpenMiniGuide: () -> Unit,
            onOpenRecents: () -> Unit, onOpenBroadcastPicker: () -> Unit, onOpenSleepTimer: () -> Unit,
            onCloseToMiniController: () -> Unit,
        ) = Unit

        @Composable
        override fun CredentialWarningDialog(onCancel: () -> Unit, onContinue: () -> Unit) = Unit
    }

    @Composable
    private fun PlayerHeader(store: DialbirdStore, state: MainUiState, channel: ChannelEntity) = PlayerTopOsdHeader(
        viewModel = store,
        state = state,
        sp = ActivePlaybackState(isSinglePlayerOpen = true, activeChannelId = channel.channelId, activeSourceId = channel.sourceId),
        activeChannel = channel,
        activeEpgProgs = emptyList(),
        progressState = PlayerProgressState(),
        diagnosticsState = PlayerDiagnosticsState(),
        activeTimeZone = TimeZone.getTimeZone("UTC"),
        activeLocale = Locale.ENGLISH,
        isRtl = false,
        castUi = castUi,
        showCastPicker = {},
        onBumpOsdTimer = {},
        onHeightMeasured = {},
    )

    @Test
    fun thePlayerOffersNoCast() = offeredOnlyForOrdinaryChannels("cast badge") { store, state, channel ->
        PlayerHeader(store, state, channel)
    }

    @Test
    fun aRunningCastCanStillBeReachedFromThePlayer() = runComposeUiTest {
        withTestDialbirdStore(channels = listOf(ordinary)) { store, _ ->
            val connected = CastSessionUiState(isSupported = true, connectionState = CastConnectionState.CONNECTED)
            setContent { Host { PlayerHeader(store, store.state().copy(cast = connected), tuner) } }
            onNodeWithText("cast badge").assertExists()
        }
    }
}
