package com.dialbird.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.rememberTvFocusRestoreScope
import com.dialbird.app.ui.settings.cards.DvrSettingsCard
import com.dialbird.app.ui.settings.cards.GuideAndMultiViewSettingsCard
import com.dialbird.app.ui.settings.cards.OnDemandSettingsCard
import com.dialbird.app.ui.settings.cards.PlaybackSettingsCard
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.withTestDialbirdStore
import com.dialbird.shared.ui.generated.resources.*
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalTestApi::class)
class ModuleSettingsVisibilityTest {
    private val plexOnly = EnabledAppModules(
        iptvLive = false, iptvVod = false, sportsHub = false,
        dvrRecordings = false, plex = true, jellyfin = false,
    )

    @Test
    fun vodEnableSwitchRemainsSearchableWhenOff() {
        assertTrue(SettingTarget.Vod.available(plexOnly))
        assertTrue(SettingTarget.VodModule.available(plexOnly))
    }

    @Test
    fun moduleChangesKeepSearchAndRenderedSettingsInSync() = runComposeUiTest {
        val live = listOf(
            SettingTarget.Buffer, SettingTarget.Timeshift, SettingTarget.Preview, SettingTarget.Zap,
            SettingTarget.Resume, SettingTarget.Offline, SettingTarget.Scaling,
        )
        val dvr = listOf(
            SettingTarget.SmbDvr, SettingTarget.AdSkip, SettingTarget.AdJump, SettingTarget.PrePad, SettingTarget.PostPad,
        )
        val global = listOf(
            SettingTarget.Clock, SettingTarget.TimeFormat, SettingTarget.TimeZone, SettingTarget.Decode,
            SettingTarget.Vod, SettingTarget.IntroDb,
        )
        val labels = runBlocking {
            (live + dvr + global + SettingTarget.JellyfinConnect).associateWith { target ->
                getString(when (target) {
                    SettingTarget.SmbDvr -> Res.string.settings_dvr_smb_configure
                    SettingTarget.JellyfinConnect -> Res.string.settings_jellyfin_connect_btn
                    else -> target.label
                })
            }
        }
        val modules = mutableStateOf(plexOnly)
        withTestDialbirdStore(channels = emptyList()) { store, _ ->
            val initial = store.uiState.value
            setContent {
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides remember { object : PlatformUiBridge {} },
                ) {
                    DialbirdAppTheme(locale = Locale.getDefault()) {
                        val focus = rememberTvFocusRestoreScope()
                        val state = initial.copy(isTvDevice = false, enabledModules = modules.value)
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            DvrSettingsCard(
                                state, store, null, focus, onMarkFocus = { _, _ -> }, onOpenSmbDvrModal = {},
                            )
                            PlaybackSettingsCard(
                                state, store, focus, onMarkFocus = { _, _ -> },
                                onOpenRemoteKeys = {}, onOpenCaptionStyle = {},
                            )
                            GuideAndMultiViewSettingsCard(state, store, TimeZone.getTimeZone("UTC"), isRtl = false)
                            OnDemandSettingsCard(
                                state, store, focus, onMarkFocus = { _, _ -> }, onOpenJellyfinModal = {},
                                onConfirmDisconnectJellyfin = {}, onSaveTmdbToken = {},
                            )
                        }
                    }
                }
            }
            val liveOnly = plexOnly.copy(iptvLive = true)
            for (configuration in listOf(
                plexOnly, liveOnly, liveOnly.copy(dvrRecordings = true, jellyfin = true),
                plexOnly.copy(iptvVod = true, jellyfin = true), plexOnly,
            )) {
                runOnIdle { modules.value = configuration }
                waitForIdle()
                for ((target, label) in labels) {
                    val expected = when (target) {
                        in live -> configuration.iptvLive
                        in dvr -> configuration.effectiveDvr
                        SettingTarget.JellyfinConnect -> configuration.jellyfin
                        else -> true
                    }
                    val nodes = onAllNodesWithText(label, useUnmergedTree = true).fetchSemanticsNodes()
                    assertEquals("Rendered $target in $configuration", expected, nodes.isNotEmpty())
                    assertEquals("Search $target in $configuration", expected, target.available(configuration))
                }
            }
        }
    }
}
