package com.dialbird.app.i18n

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.runComposeUiTest
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.nav_tv_guide
import org.jetbrains.compose.resources.stringResource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * D-07 regression: switching the in-app language must re-translate `stringResource()` text live,
 * WITHOUT the test (or production) relying on `Locale.setDefault` to steer Compose resources.
 */
@OptIn(ExperimentalTestApi::class)
class DesktopAppLocaleUiTest {

    @Test
    fun stringResourceFollowsInAppLanguageLiveWithoutJvmDefaultLocaleChange() = runComposeUiTest {
        // Guards CMP upgrades: the reflective LocalComposeEnvironment bridge must stay wired.
        assertTrue(ComposeEnvironmentOverride.isAvailable)
        val jvmDefaultBefore = Locale.getDefault()
        val languageTag = mutableStateOf("fr")
        setContent {
            ProvideAppResourceLocale(DesktopAppLocale.resolve(languageTag.value)) {
                Text(stringResource(Res.string.nav_tv_guide))
            }
        }

        fun awaitText(expected: String) {
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText(expected).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText(expected).assertIsDisplayed()
        }

        awaitText("Guide TV")

        languageTag.value = "zh-CN"
        awaitText("电视指南")

        languageTag.value = "pt-BR"
        awaitText("Guia de TV")

        languageTag.value = "en"
        awaitText("TV Guide")

        // The provider alone drives resolution; the JVM default was never touched.
        assertEquals(jvmDefaultBefore, Locale.getDefault())
    }

    @Test
    fun resolveMapsSystemTagToCapturedOsLocaleAndExplicitTagsToSupportedLocales() {
        assertEquals("fr", DesktopAppLocale.resolve("fr-CA").toLanguageTag())
        assertEquals("zh-CN", DesktopAppLocale.resolve("zh-Hans").toLanguageTag())
        assertEquals(
            DialbirdLocales.resolveLocaleForTag(DesktopAppLocale.systemLocale.toLanguageTag()),
            DesktopAppLocale.resolve(""),
        )
    }
}
