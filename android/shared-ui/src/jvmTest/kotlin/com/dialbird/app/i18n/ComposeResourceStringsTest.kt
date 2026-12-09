package com.dialbird.app.i18n

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.ui.DialbirdKeyCharResult
import com.dialbird.app.ui.JvmPlatformArtworkHost
import com.dialbird.app.ui.dialbirdKeyChar
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.settings.OssLicense
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class ComposeResourceStringsTest {
    @Test
    fun resolvesAllStringAndPluralKeysAcrossAllSupportedLocales() = runBlocking {
        val locales = DialbirdLocales.SUPPORTED.map { it.tag }
        assertEquals(7, locales.size)
        assertEquals(setOf("en", "es", "fr", "pt-BR", "zh-CN", "hi", "ar"), locales.toSet())
        for (tag in locales) {
            val strings = ComposeResourceStrings { tag }
            for (key in VmStringKey.entries) {
                val resolved = strings.str(key, "arg1", "arg2", "arg3")
                assertFalse("Missing translation for $key in locale $tag", resolved.isBlank())
            }
            for (pluralKey in VmPluralKey.entries) {
                val singular = strings.quantity(pluralKey, 1, 1)
                val plural = strings.quantity(pluralKey, 5, 5)
                assertFalse("Missing singular plural for $pluralKey in $tag", singular.isBlank())
                assertFalse("Missing other plural for $pluralKey in $tag", plural.isBlank())
            }
            val env = ComposeResourceStrings.environmentForTag(tag)
            val brightness = getString(env, Res.string.player_gesture_brightness, 75)
            val volume = getString(env, Res.string.player_gesture_volume, 40)
            assertTrue("Brightness HUD missing 75% in $tag: $brightness", brightness.contains("75%"))
            assertFalse("Brightness HUD contains literal %% in $tag: $brightness", brightness.contains("%%"))
            assertTrue("Volume HUD missing 40% in $tag: $volume", volume.contains("40%"))
            assertFalse("Volume HUD contains literal %% in $tag: $volume", volume.contains("%%"))

            for (segType in MediaSegmentType.entries) {
                val segLabel = getString(env, DialbirdStringMappers.mediaSegmentTypeRes(segType))
                assertFalse("Blank segment label for $segType in $tag", segLabel.isBlank())
            }
            for (kind in listOf("movie", "series", "jellyfin_movie", "jellyfin_series", "plex_movie", "plex_show", "iptv_movie", "iptv_series")) {
                val res = DialbirdStringMappers.watchlistKindLabelRes(kind)
                assertNotNull("Missing watchlistKindLabelRes for $kind", res)
                assertFalse("Blank watchlist kind $kind in $tag", getString(env, res!!).isBlank())
            }
        }
        val enStrings = ComposeResourceStrings { "en" }
        assertTrue(enStrings.quantity(VmPluralKey.CHANNELS, 1).contains("1"))
        assertTrue(enStrings.quantity(VmPluralKey.CHANNELS, 12).contains("12"))
    }

    @Test
    fun v340NewStringsDiscloseEndpointsAndAvoidLibVlcAcrossAllLocales() = runBlocking {
        val addedResources = listOf(
            Res.string.settings_introdb_title,
            Res.string.settings_introdb_subtitle,
            Res.string.settings_jellyfin_skip_mode_title,
            Res.string.settings_jellyfin_skip_off,
            Res.string.settings_jellyfin_skip_prompt,
            Res.string.settings_jellyfin_skip_auto,
            Res.string.player_episodes_adjacent_title,
            Res.string.player_previous_episode,
            Res.string.sports_no_box_score,
            Res.string.err_dvr_module_disabled,
            Res.string.err_offline_dir_unavailable,
            Res.string.err_offline_download_not_ready,
            Res.string.err_offline_download_unavailable_profile,
            Res.string.err_vod_downloads_parental,
            Res.string.err_vod_playback_parental,
            Res.string.profile_err_incorrect_pin,
            Res.string.profile_err_kids_exit_pin,
            Res.string.profile_err_unlock_manage,
            Res.string.vod_download_failed,
        )
        for (tag in DialbirdLocales.SUPPORTED.map { it.tag }) {
            val env = ComposeResourceStrings.environmentForTag(tag)
            val compat = getString(env, Res.string.player_engine_compatibility)
            val engineSub = getString(env, Res.string.settings_engine_default_subtitle)
            assertTrue("Expected libmpv in player_engine_compatibility ($tag): $compat", compat.contains("libmpv"))
            assertFalse("Stale LibVLC in player_engine_compatibility ($tag): $compat", compat.contains("LibVLC", ignoreCase = true))
            assertTrue("Expected libmpv in settings_engine_default_subtitle ($tag): $engineSub", engineSub.contains("libmpv"))
            assertFalse("Stale LibVLC in settings_engine_default_subtitle ($tag): $engineSub", engineSub.contains("LibVLC", ignoreCase = true))

            val privacyB2 = getString(env, Res.string.settings_privacy_b2)
            assertTrue("Missing plex.tv disclosure ($tag)", privacyB2.contains("plex.tv"))
            assertTrue("Missing TMDB disclosure ($tag)", privacyB2.contains("api.themoviedb.org"))
            assertTrue("Missing IntroDB disclosure ($tag)", privacyB2.contains("api.introdb.app"))
            assertTrue("Missing DoH disclosure ($tag)", privacyB2.contains("DNS-over-HTTPS") || privacyB2.contains("DNS sobre HTTPS"))
            assertTrue("Missing WebDAV disclosure ($tag)", privacyB2.contains("WebDAV"))

            for (res in addedResources) {
                val value = getString(env, res)
                assertFalse("Blank resource ${res.key} in $tag", value.isBlank())
            }
            assertTrue(getString(env, Res.string.err_database_integrity_warning, "page 1").contains("page 1"))
            assertTrue(getString(env, Res.string.err_module_disabled, "Plex").contains("Plex"))
            assertTrue(getString(env, Res.string.vod_download_completed, "Movie").contains("Movie"))
        }
    }

    @Test
    fun unsupportedRtlOsLocaleFallsBackToLtrEnglishAndEnvironmentDoesNotMutateDefaultLocale() = runBlocking {
        val originalDefault = Locale.getDefault()
        try {
            for (tag in listOf("he-IL", "fa-IR", "ur-PK")) {
                val osLocale = Locale.forLanguageTag(tag)
                Locale.setDefault(osLocale)
                val resolved = DialbirdLocales.resolveLocaleForTag("")
                assertEquals("en", resolved.language)
                assertFalse("Unsupported RTL locale $tag must not flip English UI RTL", DialbirdLocales.isRtlLocale(resolved))
                assertFalse(DialbirdLocales.isRtlLocale(osLocale))
                val (currentTag, _) = ComposeResourceStrings { "" }.environmentForCurrentLocale()
                assertEquals("en", currentTag)
            }

            Locale.setDefault(Locale.US)
            ComposeResourceStrings.environmentForTag("ar")
            ComposeResourceStrings.environmentForTag("zh-CN")
            assertEquals("environmentForTag must never mutate global Locale.getDefault()", Locale.US, Locale.getDefault())

            val strings = ComposeResourceStrings { "es" }
            strings.prewarm("es")
            assertFalse(strings.str(VmStringKey.ERR_DVR_MODULE_DISABLED).isBlank())
        } finally {
            Locale.setDefault(originalDefault)
        }
    }

    @OptIn(InternalComposeUiApi::class)
    @Test
    fun jvmKeyRepeatTrackerAndAstralKeyCharAndPlatformHelpersWorkCleanly() {
        val down0 = KeyEvent(key = Key.Enter, type = KeyEventType.KeyDown)
        assertEquals(0, down0.dialbirdRepeatCount)
        assertEquals("Same event read twice must return same repeatCount", 0, down0.dialbirdRepeatCount)

        val down1 = KeyEvent(key = Key.Enter, type = KeyEventType.KeyDown)
        assertEquals(1, down1.dialbirdRepeatCount)
        val down2 = KeyEvent(key = Key.Enter, type = KeyEventType.KeyDown)
        assertEquals(2, down2.dialbirdRepeatCount)

        val up = KeyEvent(key = Key.Enter, type = KeyEventType.KeyUp)
        assertEquals(0, up.dialbirdRepeatCount)

        val nextDown = KeyEvent(key = Key.Enter, type = KeyEventType.KeyDown)
        assertEquals(0, nextDown.dialbirdRepeatCount)
        val cleanupUp = KeyEvent(key = Key.Enter, type = KeyEventType.KeyUp)
        assertEquals(0, cleanupUp.dialbirdRepeatCount)

        val emojiCodePoint = 0x1F3AC // clapper board emoji (astral plane)
        val emojiEvent = KeyEvent(key = Key.Unknown, type = KeyEventType.KeyDown, codePoint = emojiCodePoint)
        val keyChar = emojiEvent.dialbirdKeyChar()
        assertTrue(keyChar is DialbirdKeyCharResult.Printable)
        assertEquals(String(Character.toChars(emojiCodePoint)), (keyChar as DialbirdKeyCharResult.Printable).text)

        assertTrue(OssLicense.UNICODE_ICU in OssLicense.entries)
        assertEquals("licenses/THIRD-PARTY-NOTICES.txt", OssLicense.UNICODE_ICU.assetPath)
        val customCacheHost = JvmPlatformArtworkHost(cacheRootDir = File(System.getProperty("java.io.tmpdir"), "dialbird_test_art"))
        customCacheHost.shutdown()
    }

    @Test
    fun unifiedSevenLocalesHaveCompleteParityAndRemovedLocaleDirsAreAbsent() {
        val candidates = listOf(
            File("src/commonMain/composeResources"),
            File("android/shared-ui/src/commonMain/composeResources"),
            File("dialbird/android/shared-ui/src/commonMain/composeResources"),
        )
        val resRoot = candidates.firstOrNull { File(it, "values/strings.xml").isFile }
        assertNotNull("Could not locate composeResources/values/strings.xml", resRoot)

        val expectedDirs = listOf(
            "values",
            "values-es",
            "values-fr",
            "values-pt-rBR",
            "values-zh-rCN",
            "values-hi",
            "values-ar",
        )
        val removedDirs = listOf(
            "values-de", "values-el", "values-it", "values-ja", "values-ko",
            "values-nl", "values-pl", "values-ru", "values-sv", "values-tr", "values-uk",
        )
        for (removed in removedDirs) {
            assertFalse("Unshipped locale dir $removed must be deleted", File(resRoot, removed).exists())
        }

        val placeholderRegex = Regex("""%\d+\$[sd]""")
        val factory = DocumentBuilderFactory.newInstance()
        fun parseXml(file: File): Pair<Map<String, String>, Map<String, List<Pair<String, String>>>> {
            val raw = file.readText()
            assertFalse("${file.path} must not contain \\' escapes", raw.contains("\\'"))
            val doc = factory.newDocumentBuilder().parse(file)
            val strMap = linkedMapOf<String, String>()
            val stringNodes = doc.getElementsByTagName("string")
            for (i in 0 until stringNodes.length) {
                val el = stringNodes.item(i) as Element
                if (el.getAttribute("translatable") == "false") continue
                strMap[el.getAttribute("name")] = el.textContent
            }
            val pluralMap = linkedMapOf<String, List<Pair<String, String>>>()
            val pluralNodes = doc.getElementsByTagName("plurals")
            for (i in 0 until pluralNodes.length) {
                val el = pluralNodes.item(i) as Element
                val items = mutableListOf<Pair<String, String>>()
                val children = el.getElementsByTagName("item")
                for (j in 0 until children.length) {
                    val item = children.item(j) as Element
                    items += item.getAttribute("quantity") to item.textContent
                }
                pluralMap[el.getAttribute("name")] = items
            }
            return strMap to pluralMap
        }

        val (enStrings, enPlurals) = parseXml(File(resRoot, "values/strings.xml"))
        for (dir in expectedDirs) {
            val file = File(resRoot, "$dir/strings.xml")
            assertTrue("Missing $dir/strings.xml", file.isFile)
            val (strings, plurals) = parseXml(file)
            assertEquals("String key parity mismatch in $dir", enStrings.keys, strings.keys)
            assertEquals("Plural key parity mismatch in $dir", enPlurals.keys, plurals.keys)
            for ((key, enVal) in enStrings) {
                val trVal = strings[key].orEmpty()
                assertTrue("Blank string $key in $dir", trVal.isNotBlank())
                assertFalse("Literal %% found in $dir/$key: $trVal", trVal.contains("%%"))
                val enPh = placeholderRegex.findAll(enVal).map { it.value }.sorted().toList()
                val trPh = placeholderRegex.findAll(trVal).map { it.value }.sorted().toList()
                assertEquals("Placeholder mismatch for $key in $dir", enPh, trPh)
            }
            for ((key, enItems) in enPlurals) {
                val trItems = plurals[key].orEmpty()
                assertTrue("$dir plural $key must include 'other'", trItems.any { it.first == "other" })
                val enPh = placeholderRegex.findAll(enItems.first().second).map { it.value }.sorted().toList()
                for ((qty, txt) in trItems) {
                    assertTrue("Blank plural $key[$qty] in $dir", txt.isNotBlank())
                    val trPh = placeholderRegex.findAll(txt).map { it.value }.sorted().toList()
                    assertEquals("Placeholder mismatch for plural $key[$qty] in $dir", enPh, trPh)
                }
            }
        }
    }
}
