package com.dialbird.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.dialbird.app.NavSection
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.channels
import com.dialbird.shared.ui.generated.resources.common_syncing_clock
import com.dialbird.shared.ui.generated.resources.dialbird_mark
import com.dialbird.shared.ui.generated.resources.guide_outside_catchup_window
import com.dialbird.shared.ui.generated.resources.nav_tv_guide
import com.dialbird.shared.ui.generated.resources.plex_sans_bold
import com.dialbird.shared.ui.generated.resources.plex_sans_medium
import com.dialbird.shared.ui.generated.resources.plex_sans_regular
import com.dialbird.shared.ui.generated.resources.plex_sans_semibold
import com.dialbird.shared.ui.generated.resources.settings_country_filter_title
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class ComposeUiSmokeTest {

    @Test
    fun allSevenLocalesResolveComposeResourcesCleanly() = runBlocking {
        // Verify drawable & font accessors are generated cleanly in Res.
        assertNotNull(Res.drawable.dialbird_mark)
        assertNotNull(Res.font.plex_sans_regular)
        assertNotNull(Res.font.plex_sans_medium)
        assertNotNull(Res.font.plex_sans_semibold)
        assertNotNull(Res.font.plex_sans_bold)

        val originalLocale = Locale.getDefault()
        val tags = listOf("en", "es", "zh-CN", "hi", "ar", "pt-BR", "fr")
        val resolvedGuideLabels = LinkedHashMap<String, String>()
        try {
            for (tag in tags) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                val guide = getString(Res.string.nav_tv_guide)
                val countryTitle = getString(Res.string.settings_country_filter_title)
                val apostropheString = getString(Res.string.guide_outside_catchup_window)
                val formatted = getString(Res.string.common_syncing_clock, "12:00")
                val pluralOne = getPluralString(Res.plurals.channels, 1, 1)
                val pluralFive = getPluralString(Res.plurals.channels, 5, 5)

                assertTrue("$tag nav_tv_guide blank", guide.isNotBlank())
                assertTrue("$tag settings_country_filter_title blank", countryTitle.isNotBlank())
                assertTrue("$tag guide_outside_catchup_window blank", apostropheString.isNotBlank())
                assertFalse("$tag leaked literal \\' escape: $apostropheString", apostropheString.contains("\\'"))
                assertTrue("$tag formatted string missing arg: $formatted", formatted.contains("12:00"))
                assertTrue("$tag plural(1) missing arg: $pluralOne", pluralOne.contains("1"))
                assertTrue("$tag plural(5) missing arg: $pluralFive", pluralFive.contains("5"))

                resolvedGuideLabels[tag] = guide
            }

            // Confirm regional resources (-rCN / -rBR) and non-English locales resolve distinct strings.
            assertEquals("TV Guide", resolvedGuideLabels["en"])
            assertEquals("电视指南", resolvedGuideLabels["zh-CN"])
            assertEquals("Guia de TV", resolvedGuideLabels["pt-BR"])
            assertEquals("Guide TV", resolvedGuideLabels["fr"])
            assertNotEquals(resolvedGuideLabels["en"], resolvedGuideLabels["es"])
            assertNotEquals(resolvedGuideLabels["en"], resolvedGuideLabels["hi"])
            assertNotEquals(resolvedGuideLabels["en"], resolvedGuideLabels["ar"])

            // Arabic CLDR 6-form plural resolution check.
            Locale.setDefault(Locale.forLanguageTag("ar"))
            for (qty in listOf(0, 1, 2, 3, 11, 100)) {
                val arPlural = getPluralString(Res.plurals.channels, qty, qty)
                assertTrue("ar plural($qty) blank", arPlural.isNotBlank())
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun watchNowHomeAndDialbirdRootRenderOnJvmHeadlessUiTest() = runComposeUiTest {
        withTestDialbirdStore(
            channels = listOf(
                ChannelEntity(
                    channelId = "ch-news-1",
                    sourceId = "src-smoke",
                    streamRef = "https://example.invalid/live/news1.m3u8",
                    title = "Example News HD",
                    visibility = "visible",
                ),
            ),
            sourceId = "src-smoke",
            sourceName = "Example Source",
            threadName = "dialbird-ui-smoke-main",
            tempDirPrefix = "dialbird-shared-ui-smoke-",
        ) { createdStore, _ ->
            createdStore.setCountryFilterMode(CountryFilterMode.EXCLUDE_SELECTED)
            assertEquals(CountryFilterMode.EXCLUDE_SELECTED, createdStore.uiState.value.countryFilterMode)

            setContent {
                val st by createdStore.uiState.collectAsStateMultiplatform()
                val focusRequester = remember { FocusRequester() }
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            WatchNowHomeScreen(
                                state = st,
                                viewModel = createdStore,
                                entryFocus = focusRequester,
                            )
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Example News")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("Example News")[0].assertIsDisplayed()
            onNodeWithText("Example News HD").assertDoesNotExist()

            createdStore.selectSection(NavSection.TV_GUIDE)
            setContent {
                val bridge = remember { object : PlatformUiBridge {} }
                CompositionLocalProvider(
                    LocalIsTvDevice provides false,
                    LocalDialbirdPlatformUi provides bridge,
                ) {
                    DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                        Box(Modifier.size(width = 1280.dp, height = 720.dp)) {
                            DialbirdRootApp(viewModel = createdStore)
                        }
                    }
                }
            }

            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("TV Guide", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("TV Guide", substring = true)[0].assertExists()
        }
    }
}
