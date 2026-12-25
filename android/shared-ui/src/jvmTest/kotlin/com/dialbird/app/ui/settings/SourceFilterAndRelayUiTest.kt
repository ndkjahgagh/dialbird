package com.dialbird.app.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.settings.cards.PlaybackSettingsCard
import com.dialbird.app.ui.settings.cards.UdpxyRelaySection
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class SourceFilterAndRelayUiTest {
    private fun label(id: StringResource) = runBlocking { getString(id) }

    private fun ComposeUiTest.show(content: @Composable () -> Unit) = setContent {
        CompositionLocalProvider(LocalIsTvDevice provides false, LocalDialbirdPlatformUi provides object : PlatformUiBridge {}) {
            DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.getDefault()) {
                ProvidePlatformBackHost { content() }
            }
        }
    }

    private fun ComposeUiTest.waitForText(text: String) =
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun editorPrefillsTheChannelFilterRefusesEmptyRulesAndSavesTheText() = runComposeUiTest {
        val store = InMemorySecretStore().apply {
            setSecrets("s1", SourceSecrets(playlistUrl = "https://example.org/channels.m3u"))
        }
        val source = PlaylistSourceEntity(
            id = "s1", name = "Provider", sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val saved = mutableListOf<String>()
        show {
            SourceEditorDialog(
                target = SourceEditorTarget(source, SourceType.M3U_PLAYLIST),
                secretStore = store,
                onDismiss = {},
                onSave = { _, _, filter, done -> saved.add(filter); done(true) },
                onLoadDraftGroups = { _, _ -> emptyList() },
                initialFilterExpression = "group:news",
                onCatchupOffsetSaved = { _, _ -> },
            )
        }
        val advanced = label(Res.string.source_show_advanced)
        waitForText(advanced)
        onNodeWithText(advanced).performScrollTo().performClick()
        val field = onNode(hasSetTextAction() and hasText(label(Res.string.source_filter_label)))
        field.performScrollTo()
        onNode(hasSetTextAction() and hasText("group:news")).assertExists()

        val save = onNodeWithText(label(Res.string.source_save_and_sync))
        field.performTextReplacement(" - ")
        save.performClick()
        waitForText(label(Res.string.source_err_filter))
        assertTrue(saved.isEmpty())

        field.performTextReplacement(" group:news, -shopping ")
        save.performClick()
        waitUntil(timeoutMillis = 5_000) { saved.isNotEmpty() }
        assertEquals(listOf("group:news, -shopping"), saved)
    }

    @Test
    fun relayFieldShowsAnErrorWhenRefusedAndTheStoredAddressWhenAccepted() = runComposeUiTest {
        var stored = ""
        show {
            UdpxyRelaySection(
                loadAddress = { stored },
                onSaveAddress = { raw ->
                    val accepted = raw.isEmpty() || raw.startsWith("http://192.168.")
                    if (accepted) stored = raw.trimEnd('/')
                    accepted
                },
                enabled = true,
            )
        }
        val error = label(Res.string.settings_err_udpxy)
        val save = onNodeWithText(label(Res.string.common_save))
        onNode(hasSetTextAction()).performTextReplacement("http://8.8.8.8:4022")
        save.performClick()
        waitForText(error)
        assertEquals("", stored)

        onNode(hasSetTextAction()).performTextReplacement("http://192.168.1.2:4022/")
        save.performClick()
        waitUntil(timeoutMillis = 5_000) { stored.isNotEmpty() }
        onNodeWithText(error).assertDoesNotExist()
        onNode(hasSetTextAction() and hasText("http://192.168.1.2:4022")).assertExists()

        onNodeWithText(label(Res.string.common_clear)).performClick()
        waitUntil(timeoutMillis = 5_000) { stored.isEmpty() }
    }

    @Test
    fun relayControlsAreDisabledForRestrictedProfiles() = runComposeUiTest {
        show { UdpxyRelaySection(loadAddress = { "" }, onSaveAddress = { error("saved") }, enabled = false) }
        onNode(hasSetTextAction() or hasText(label(Res.string.settings_udpxy_label))).assertIsNotEnabled()
        onNodeWithText(label(Res.string.common_save)).assertIsNotEnabled()
        onNodeWithText(label(Res.string.common_clear)).assertIsNotEnabled()
    }

    @Test
    fun displayModePauseOfZeroIsShownAsAutomatic() = runComposeUiTest {
        withTestDialbirdStore(channels = emptyList()) { store, _ ->
            show {
                PlaybackSettingsCard(
                    state = store.uiState.value,
                    viewModel = store,
                    focusRestore = rememberTvFocusRestoreScope(),
                    onMarkFocus = { _, _ -> },
                    onOpenRemoteKeys = {},
                    onOpenCaptionStyle = {},
                    showAutoFrameRateControls = true,
                )
            }
            val threeSeconds = hasText(runBlocking { getString(Res.string.common_seconds_short, 3) })
            onNode(hasText(label(Res.string.common_auto)) and hasAnySibling(threeSeconds)).assertExists()
        }
    }

    @Test
    fun autoFrameRateControlsAreHiddenWhenUnsupported() = runComposeUiTest {
        withTestDialbirdStore(channels = emptyList()) { store, _ ->
            show {
                PlaybackSettingsCard(
                    state = store.uiState.value,
                    viewModel = store,
                    focusRestore = rememberTvFocusRestoreScope(),
                    onMarkFocus = { _, _ -> },
                    onOpenRemoteKeys = {},
                    onOpenCaptionStyle = {},
                    showAutoFrameRateControls = false,
                )
            }
            onNodeWithText(label(Res.string.settings_live_buffer_title)).assertExists()
            onNodeWithText(label(Res.string.settings_afr_title)).assertDoesNotExist()
            onNodeWithText(label(Res.string.settings_afr_delay_title)).assertDoesNotExist()
        }
    }

    @Test
    fun storeAcceptsOnlyPlainLocalNetworkRelayAddresses() = withTestDialbirdStore(channels = emptyList()) { store, _ ->
        assertTrue(store.setUdpxyBaseUrl(" http://192.168.1.2:4022/ "))
        assertEquals("http://192.168.1.2:4022", store.getUdpxyBaseUrl())
        listOf(
            "192.168.1.2:4022",
            "udp://192.168.1.2:4022",
            "http://8.8.8.8:4022",
            "http://user:pass@192.168.1.2:4022",
            "http://192.168.1.2:4022/?a=b",
        ).forEach { assertFalse(it, store.setUdpxyBaseUrl(it)) }
        assertEquals("http://192.168.1.2:4022", store.getUdpxyBaseUrl())
        assertTrue(store.setUdpxyBaseUrl(""))
        assertEquals("", store.getUdpxyBaseUrl())
    }
}
