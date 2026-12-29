package com.dialbird.app.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.ProvideAppResourceLocale
import com.dialbird.app.recording.Recording
import com.dialbird.app.ui.onboarding.ModulesStep
import com.dialbird.app.ui.settings.cards.AppearanceSettingsCard
import com.dialbird.app.ui.theme.AppThemeMode
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.CinemaGlassLightPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.common_auto
import com.dialbird.shared.ui.generated.resources.common_search
import com.dialbird.shared.ui.generated.resources.modules_at_least_one_required
import com.dialbird.shared.ui.generated.resources.nav_settings
import com.dialbird.shared.ui.generated.resources.settings_schedule_equal_time_hint
import com.dialbird.shared.ui.generated.resources.settings_theme_mode
import com.dialbird.shared.ui.generated.resources.settings_theme_oled_dark
import com.dialbird.shared.ui.generated.resources.settings_theme_oled_light
import com.dialbird.shared.ui.generated.resources.theme_follow_system
import com.dialbird.shared.ui.generated.resources.theme_scheduled
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Remediation tests covering Wave 2 `home-nav-settings` fixes:
 * C02, H01, H02, H03, C03, C05, H05, H06, and G07 header tab policy.
 */
@OptIn(ExperimentalTestApi::class)
class HomeNavSettingsRemediationTest {

    private fun contrast(a: Color, b: Color): Float {
        val high = maxOf(a.luminance(), b.luminance())
        val low = minOf(a.luminance(), b.luminance())
        return (high + 0.05f) / (low + 0.05f)
    }

    private fun recordingWithStatus(id: String, status: String) = Recording(
        id = id,
        channelId = "ch-1",
        sourceId = "src-1",
        channelTitle = "Channel One",
        groupKey = "sports",
        feedKey = "feed-1",
        title = "Match $id",
        startMs = 1_700_000_000_000L,
        endMs = 1_700_003_600_000L,
        status = status,
    )

    @Test
    fun homeRecordingFilterOnlyAllowsDirectlyOpenableItems() {
        assertTrue(isDirectlyOpenableHomeRecording(recordingWithStatus("1", Recording.COMPLETE)))
        assertTrue(isDirectlyOpenableHomeRecording(recordingWithStatus("2", Recording.PARTIAL)))
        assertFalse(isDirectlyOpenableHomeRecording(recordingWithStatus("3", Recording.SCHEDULED)))
        assertFalse(isDirectlyOpenableHomeRecording(recordingWithStatus("4", Recording.ACTIVE)))
        assertFalse(isDirectlyOpenableHomeRecording(recordingWithStatus("5", Recording.FAILED)))
        assertFalse(isDirectlyOpenableHomeRecording(recordingWithStatus("6", Recording.SKIPPED)))
    }

    @Test
    fun homeProgressBarContrastPassesOnBothWhiteAndBlackArtwork() {
        val trackOnWhite = CinemaGlassDarkPalette.overlayCard.compositeOver(Color.White)
        val trackOnBlack = CinemaGlassDarkPalette.overlayCard.compositeOver(Color.Black)
        assertTrue(
            "Overlay teal vs dark track on white artwork must exceed 4.5:1",
            contrast(CinemaGlassDarkPalette.accent, trackOnWhite) >= 4.5f,
        )
        assertTrue(
            "Overlay teal vs dark track on black artwork must exceed 4.5:1",
            contrast(CinemaGlassDarkPalette.accent, trackOnBlack) >= 4.5f,
        )
    }

    @Test
    fun headerPolicyExcludesSettingsAndDropsAppearanceShortcutWhenCompressed() {
        val sections = listOf(
            NavSection.HOME,
            NavSection.TV_GUIDE,
            NavSection.SPORTS,
            NavSection.VOD_LIBRARY,
            NavSection.RECORDINGS,
            NavSection.SETTINGS,
        )
        assertEquals(
            listOf(NavSection.HOME, NavSection.TV_GUIDE, NavSection.SPORTS, NavSection.VOD_LIBRARY, NavSection.RECORDINGS),
            DialbirdNavPolicy.headerTabSectionsFor(sections),
        )
        assertTrue(
            shouldShowHeaderAppearanceShortcut(
                maxWidthDp = 1440f,
                fontScale = 1f,
                compact = false,
                visibleTabCount = 5,
                isMutationRestricted = false,
                hasCastButton = false,
                hasProfileButton = false,
            ),
        )
        assertTrue(
            shouldShowHeaderAppearanceShortcut(
                maxWidthDp = 960f,
                fontScale = 1f,
                compact = true,
                visibleTabCount = 4,
                isMutationRestricted = false,
                hasCastButton = false,
                hasProfileButton = false,
            ),
        )
        assertFalse(
            shouldShowHeaderAppearanceShortcut(
                maxWidthDp = 820f,
                fontScale = 1f,
                compact = true,
                visibleTabCount = 5,
                isMutationRestricted = false,
                hasCastButton = true,
                hasProfileButton = true,
            ),
        )
        assertFalse(
            shouldShowHeaderAppearanceShortcut(
                maxWidthDp = 1150f,
                fontScale = 1.6f,
                compact = false,
                visibleTabCount = 6,
                isMutationRestricted = false,
                hasCastButton = true,
                hasProfileButton = true,
            ),
        )
        assertFalse(
            shouldShowHeaderAppearanceShortcut(
                maxWidthDp = 1920f,
                fontScale = 1f,
                compact = false,
                visibleTabCount = 4,
                isMutationRestricted = true,
                hasCastButton = false,
                hasProfileButton = false,
            ),
        )
    }

    @Test
    fun compactTvMarkKeepsThemeReachableAtDoubleTextWithoutBypassingRestrictions() {
        fun shown(width: Float = 864f, restricted: Boolean = false, markOnly: Boolean = true) =
            shouldShowHeaderAppearanceShortcut(
                maxWidthDp = width,
                fontScale = 2f,
                compact = true,
                visibleTabCount = 4,
                isMutationRestricted = restricted,
                hasCastButton = false,
                hasProfileButton = true,
                brandMarkOnly = markOnly,
            )
        assertTrue(shown())
        assertFalse(shown(restricted = true))
        assertFalse(shown(width = 480f))
        assertFalse(shown(markOnly = false))
    }

    @Test
    fun scheduleMinuteSettersRejectEqualStartAndEndTimes() {
        withTestDialbirdStore(channels = emptyList()) { store, _ ->
            store.setThemeLightStartMin(7 * 60)
            store.setThemeDarkStartMin(20 * 60)

            // Attempting to collide light start with dark start (20:00) preserves 07:00.
            store.setThemeLightStartMin(20 * 60)
            assertEquals(7 * 60, store.uiState.value.themeLightStartMin)
            assertEquals(20 * 60, store.uiState.value.themeDarkStartMin)

            // Attempting to collide dark start with light start (07:00) preserves 20:00.
            store.setThemeDarkStartMin(7 * 60)
            assertEquals(7 * 60, store.uiState.value.themeLightStartMin)
            assertEquals(20 * 60, store.uiState.value.themeDarkStartMin)

            // Valid wraparound update succeeds.
            store.setThemeDarkStartMin(-30)
            assertEquals(23 * 60 + 30, store.uiState.value.themeDarkStartMin)
        }
    }

    @Test
    fun modulesStepValidationBannerAnnouncesAssertivelyInLightMode() = runComposeUiTest {
        val errorText = runBlocking {
            getString(ComposeResourceStrings.environmentForTag("en"), Res.string.modules_at_least_one_required)
        }
        setContent {
            ProvideAppResourceLocale(Locale.ENGLISH) {
                DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                    Box(Modifier.size(480.dp, 640.dp)) {
                        ModulesStep(
                            firstFocus = remember { FocusRequester() },
                            modules = EnabledAppModules(
                                iptvLive = false,
                                sportsHub = false,
                                dvrRecordings = false,
                                iptvVod = false,
                                plex = false,
                                jellyfin = false,
                            ),
                            showValidationError = true,
                            validationErrorSeq = 1,
                            onUpdateModules = {},
                        )
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText(errorText)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Assertive))
    }

    @Test
    fun simpleTvFavoritesSelectHomeAndRepeatedSettingsEntersContent() =
        withTestDialbirdStore(channels = emptyList(), isTvDevice = true, startForeground = true) { store, _ ->
            runComposeUiTest {
                val selected = mutableStateOf(NavSection.FAVORITES)
                val entry = FocusRequester()
                val tabs = NavSection.entries.associateWith { FocusRequester() }
                val state = store.uiState.value.copy(
                    isTvDevice = true, simpleTvMode = true, activeSection = NavSection.FAVORITES,
                    pendingContentFocusRestore = false, pendingDirectoryFocusRestore = false,
                    enabledModules = EnabledAppModules(iptvLive = true),
                )
                val home = runBlocking {
                    getString(DialbirdNavPolicy.navLabelRes(NavSection.HOME, state.enabledModules, compact = false))
                }
                val settings = runBlocking { getString(Res.string.nav_settings) }
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                            // A D-pad starts in keyboard mode. Touch-mode selectable tabs reject focus.
                            val remote = remember {
                                object : InputModeManager {
                                    override val inputMode = InputMode.Keyboard
                                    override fun requestInputMode(inputMode: InputMode) = inputMode == InputMode.Keyboard
                                }
                            }
                            CompositionLocalProvider(LocalIsTvDevice provides true, LocalInputModeManager provides remote) {
                                Column(Modifier.size(960.dp, 540.dp)) {
                                    ReimaginedHeader(
                                        state = state, store = store, sections = listOf(NavSection.HOME, NavSection.SETTINGS),
                                        selected = selected.value, requesters = tabs, entry = entry,
                                        activeTimeZone = TimeZone.getTimeZone("UTC"),
                                        hasSyncError = false, hasSources = false, compact = false,
                                    )
                                    Box(Modifier.size(60.dp).testTag("settings-entry").focusRequester(entry).focusable())
                                }
                            }
                        }
                    }
                }
                // The entry request is deliberately deferred until after first layout.
                mainClock.advanceTimeByFrame()
                waitForIdle()
                onNodeWithText(home).assertIsSelected().assertIsFocused()
                val gear = onNodeWithContentDescription(settings)
                gear.assertIsNotSelected()
                runOnIdle { selected.value = NavSection.SETTINGS }
                gear.assertIsSelected().requestFocus()
                gear.assertIsFocused().performKeyInput { pressKey(Key.Enter) }
                waitForIdle()
                onNodeWithTag("settings-entry").assertIsFocused()
            }
        }

    @Test
    fun reimaginedHeaderSuppressesSearchOnGuideAndOpensAppearanceChooserWithoutOverridingAuto() =
        withTestDialbirdStore(channels = emptyList(), startForeground = true) { store, _ ->
            val searchLabel = runBlocking { getString(Res.string.common_search) }
            val themeLabel = runBlocking { getString(Res.string.settings_theme_mode) }
            val lightLabel = runBlocking { getString(Res.string.settings_theme_oled_light) }
            val darkLabel = runBlocking { getString(Res.string.settings_theme_oled_dark) }
            val autoLabel = runBlocking { getString(Res.string.common_auto) }
            val followSystemLabel = runBlocking { getString(Res.string.theme_follow_system) }
            val scheduledLabel = runBlocking { getString(Res.string.theme_scheduled) }

            store.setThemeMode(AppThemeMode.SYSTEM)
            val sections = listOf(
                NavSection.HOME,
                NavSection.TV_GUIDE,
                NavSection.VOD_LIBRARY,
                NavSection.RECORDINGS,
                NavSection.SETTINGS,
            )
            val requesters = NavSection.entries.associateWith { FocusRequester() }
            val guideState = store.uiState.value.copy(
                themeMode = AppThemeMode.SYSTEM,
                enabledModules = EnabledAppModules(iptvLive = true, plex = true),
            )
            runComposeUiTest {
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                            CompositionLocalProvider(LocalIsTvDevice provides false) {
                                Box(Modifier.size(1440.dp, 720.dp)) {
                                    ReimaginedHeader(
                                        state = guideState,
                                        store = store,
                                        sections = sections,
                                        selected = NavSection.TV_GUIDE,
                                        requesters = requesters,
                                        entry = remember { FocusRequester() },
                                        activeTimeZone = TimeZone.getTimeZone("UTC"),
                                        hasSyncError = false,
                                        hasSources = false,
                                        compact = false,
                                    )
                                }
                            }
                        }
                    }
                }
                waitForIdle()
                assertEquals(
                    "Duplicate header Search button must be hidden on TV Guide",
                    0,
                    onNodeWithContentDescription(searchLabel).runCatching { fetchSemanticsNode() }.let { if (it.isSuccess) 1 else 0 },
                )
                onNodeWithContentDescription(themeLabel).assertIsDisplayed().performClick()
                waitForIdle()
                // Opening the chooser must not override AppThemeMode.SYSTEM.
                assertEquals(AppThemeMode.SYSTEM, store.uiState.value.themeMode)
                onNodeWithText(lightLabel).assertIsDisplayed()
                onNodeWithText(darkLabel).assertIsDisplayed()
                onNode(hasText(autoLabel) and hasClickAction()).assertIsDisplayed()
                onNodeWithText(followSystemLabel).assertIsDisplayed()
                onNodeWithText(scheduledLabel).assertIsDisplayed()
            }
        }

    @Test
    fun appearanceSettingsCardUsesSingleAutoChoiceAndTwoCompactScheduleRows() =
        withTestDialbirdStore(channels = emptyList()) { store, _ ->
            val equalHint = runBlocking { getString(Res.string.settings_schedule_equal_time_hint) }
            val lightLabel = runBlocking { getString(Res.string.settings_theme_oled_light) }
            val darkLabel = runBlocking { getString(Res.string.settings_theme_oled_dark) }
            val autoLabel = runBlocking { getString(Res.string.common_auto) }
            val followSystemLabel = runBlocking { getString(Res.string.theme_follow_system) }
            val scheduledLabel = runBlocking { getString(Res.string.theme_scheduled) }

            store.setThemeMode(AppThemeMode.SCHEDULED)
            store.setThemeLightStartMin(7 * 60)
            store.setThemeDarkStartMin(7 * 60 + 30)
            val cardState = store.uiState.value.copy(
                themeMode = AppThemeMode.SCHEDULED,
                themeLightStartMin = 7 * 60,
                themeDarkStartMin = 7 * 60 + 30,
            )
            runComposeUiTest {
                setContent {
                    ProvideAppResourceLocale(Locale.ENGLISH) {
                        DialbirdAppTheme(palette = CinemaGlassLightPalette, locale = Locale.ENGLISH) {
                            Box(Modifier.size(800.dp, 900.dp)) {
                                AppearanceSettingsCard(
                                    state = cardState,
                                    viewModel = store,
                                    activeLocale = Locale.ENGLISH,
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                onNodeWithText(lightLabel).assertIsDisplayed()
                onNodeWithText(darkLabel).assertIsDisplayed()
                onNode(hasText(autoLabel) and hasClickAction()).assertIsDisplayed()
                onNodeWithText(followSystemLabel).assertIsDisplayed()
                onNodeWithText(scheduledLabel).assertIsDisplayed()
                assertEquals(0, onAllNodesWithText("Off").fetchSemanticsNodes().size)
                assertEquals(0, onAllNodesWithText("-1h").fetchSemanticsNodes().size)
                assertEquals(0, onAllNodesWithText("+1h").fetchSemanticsNodes().size)

                // Stepping start time +30m collides with 07:30 end time -> rejected with visible hint.
                onNodeWithContentDescription("Increase Start time · OLED Light").performClick()
                waitForIdle()
                assertEquals(7 * 60, store.uiState.value.themeLightStartMin)
                onNodeWithText(equalHint).assertIsDisplayed()
            }
        }
}
