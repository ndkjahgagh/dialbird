package com.dialbird.app.i18n

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.LayoutDirection
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdAppTheme
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.channels
import com.dialbird.shared.ui.generated.resources.demo_channel
import com.dialbird.shared.ui.generated.resources.guide_saved_searches
import com.dialbird.shared.ui.generated.resources.nav_tv_guide
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * D-07 regression: switching the in-app language must re-translate `stringResource()` and
 * `pluralStringResource()` text (including split feature XMLs and Arabic RTL `LocalLayoutDirection`)
 * live, WITHOUT relying on `Locale.setDefault` to steer Compose resources.
 */
@OptIn(ExperimentalTestApi::class)
class DesktopAppLocaleUiTest {

    @Test
    fun stringResourceFollowsInAppLanguageLiveWithoutJvmDefaultLocaleChange() = runComposeUiTest {
        // Guards CMP upgrades: the reflective LocalComposeEnvironment bridge must stay wired.
        assertTrue(ComposeEnvironmentOverride.isAvailable)
        val jvmDefaultBefore = Locale.getDefault()
        val languageTag = mutableStateOf("fr")
        val channelCount = mutableIntStateOf(2)
        var observedLayoutDirection: LayoutDirection? = null
        val identities = mutableSetOf<Any>()

        setContent {
            val resolvedLocale = DesktopAppLocale.resolve(languageTag.value)
            ProvideAppResourceLocale(resolvedLocale) {
                val identity = remember { Any() }
                androidx.compose.runtime.SideEffect { identities += identity }
                DialbirdAppTheme(palette = CinemaGlassDarkPalette, locale = resolvedLocale) {
                    observedLayoutDirection = LocalLayoutDirection.current
                    Column {
                        Text(stringResource(Res.string.nav_tv_guide))
                        Text(pluralStringResource(Res.plurals.channels, channelCount.intValue, channelCount.intValue))
                        Text(stringResource(Res.string.guide_saved_searches))
                        Text(stringResource(Res.string.demo_channel))
                    }
                }
            }
        }

        fun awaitText(expected: String) {
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(expected).assertIsDisplayed()
        }

        // French (strings.xml + plurals + feature XMLs + LTR)
        awaitText("Guide TV")
        awaitText("2 chaînes")
        awaitText("Recherches enregistrées")
        awaitText("01 · Dialbird Nature")
        assertEquals(LayoutDirection.Ltr, observedLayoutDirection)

        // Spanish
        languageTag.value = "es"
        awaitText("Guía de TV")
        awaitText("2 canales")
        awaitText("Búsquedas guardadas")
        awaitText("01 · Dialbird Naturaleza")
        assertEquals(LayoutDirection.Ltr, observedLayoutDirection)

        // Hindi
        languageTag.value = "hi"
        awaitText("टीवी गाइड")
        awaitText("2 चैनल")
        awaitText("सहेजी गई खोजें")
        awaitText("01 · Dialbird प्रकृति")
        assertEquals(LayoutDirection.Ltr, observedLayoutDirection)

        // Arabic (RTL layout direction + dual/few/one/zero CLDR plural forms + feature XMLs)
        languageTag.value = "ar"
        awaitText("دليل التلفزيون")
        awaitText("قناتان (2)")
        awaitText("عمليات البحث المحفوظة")
        awaitText("01 · طبيعة Dialbird")
        assertEquals(LayoutDirection.Rtl, observedLayoutDirection)

        channelCount.intValue = 3
        awaitText("3 قنوات")

        channelCount.intValue = 1
        awaitText("قناة واحدة (1)")

        // Simplified Chinese
        languageTag.value = "zh-CN"
        channelCount.intValue = 2
        awaitText("电视指南")
        awaitText("2 个频道")
        awaitText("已保存的搜索")
        assertEquals(LayoutDirection.Ltr, observedLayoutDirection)

        // Brazilian Portuguese
        languageTag.value = "pt-BR"
        awaitText("Guia de TV")
        awaitText("2 canais")
        awaitText("Buscas salvas")
        assertEquals(LayoutDirection.Ltr, observedLayoutDirection)

        // English
        languageTag.value = "en"
        awaitText("TV Guide")
        awaitText("2 channels")
        awaitText("Saved searches")
        awaitText("01 · Dialbird Nature")
        assertEquals(LayoutDirection.Ltr, observedLayoutDirection)

        // The provider alone drives resolution; the JVM default was never touched.
        assertEquals("Switching text resources must retain the composition", 1, identities.size)
        assertEquals(jvmDefaultBefore, Locale.getDefault())
    }

    @Test
    fun resolveMapsSystemTagToCapturedOsLocaleAndExplicitTagsToSupportedLocales() {
        assertEquals("fr", DesktopAppLocale.resolve("fr-CA").toLanguageTag())
        assertEquals("zh-CN", DesktopAppLocale.resolve("zh-Hans").toLanguageTag())
        assertEquals("ar", DesktopAppLocale.resolve("ar-EG").toLanguageTag())
        assertEquals("hi", DesktopAppLocale.resolve("hi-IN").toLanguageTag())
        assertEquals("es", DesktopAppLocale.resolve("es-MX").toLanguageTag())
        assertEquals(
            DialbirdLocales.resolveLocaleForTag(DesktopAppLocale.systemLocale.toLanguageTag()),
            DesktopAppLocale.resolve(""),
        )
        assertEquals(DesktopAppLocale.systemLocale, DesktopAppLocale.captureSystemLocaleIfNeeded())
    }
}
