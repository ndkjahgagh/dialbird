package com.dialbird.app.ui.player

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import com.dialbird.app.JellyfinChapterInfo
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.ui.LocalDialbirdPlatformUi
import com.dialbird.app.ui.PlatformUiBridge
import com.dialbird.app.ui.ProvidePlatformBackHost
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.player_chapter_number
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.Locale

@OptIn(ExperimentalTestApi::class)
class JellyfinChaptersDialogTest {
    private val previousLocale = Locale.getDefault()

    @Before
    fun useEnglish() = Locale.setDefault(Locale.ENGLISH)

    @After
    fun restoreLocale() = Locale.setDefault(previousLocale)

    @Test
    fun unnamedChaptersGetASingularNumberedLabel() = runComposeUiTest {
        setContent {
            CompositionLocalProvider(
                LocalIsTvDevice provides true,
                LocalDialbirdPlatformUi provides object : PlatformUiBridge {},
            ) {
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = Locale.ENGLISH) {
                    ProvidePlatformBackHost {
                        PlayerChaptersModal(
                            chapters = listOf(
                                JellyfinChapterInfo(index = 0, name = "Opening", startMs = 0L),
                                JellyfinChapterInfo(index = 1, name = "", startMs = 60_000L),
                            ),
                            progressState = PlayerProgressState(),
                            isRtl = false,
                            onSelectChapter = {},
                            onDismiss = {},
                        )
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Opening", substring = true).assertIsDisplayed()
        onNodeWithText("Chapter 2", substring = true).assertIsDisplayed()
    }

    @Test
    fun everyLocaleHasItsOwnNumberedLabel() = runBlocking {
        val labels = DialbirdLocales.SUPPORTED.associate { locale ->
            locale.tag to getString(ComposeResourceStrings.environmentForTag(locale.tag), Res.string.player_chapter_number, 3)
        }
        assertEquals(
            mapOf(
                "en" to "Chapter 3",
                "es" to "Capítulo 3",
                "fr" to "Chapitre 3",
                "pt-BR" to "Capítulo 3",
                "zh-CN" to "第 3 章",
                "hi" to "अध्याय 3",
                "ar" to "الفصل 3",
            ),
            labels,
        )
    }
}
