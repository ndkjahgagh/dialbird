package com.dialbird.app.i18n

import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import com.dialbird.app.data.ingest.SyncStringKey
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.ui.DialbirdKeyCharResult
import com.dialbird.app.ui.JvmPlatformArtworkHost
import com.dialbird.app.ui.dialbirdKeyChar
import com.dialbird.app.ui.dialbirdRepeatCount
import com.dialbird.app.ui.resetJvmKeyRepeatState
import com.dialbird.app.ui.settings.OssLicense
import com.dialbird.app.vm.core.VmPluralKey
import com.dialbird.app.vm.core.VmStringKey
import com.dialbird.shared.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class ComposeResourceStringsTest {
    @Before
    fun setUpKeys() = resetJvmKeyRepeatState()

    @After
    fun tearDownKeys() = resetJvmKeyRepeatState()
    @Test
    fun switchingLanguageWarmsAllPluralBucketsAndParentalPrompts() = runBlocking {
        var selected = "es"
        val strings = ComposeResourceStrings { selected }
        strings.prewarmLanguageSwitches()
        for (locale in DialbirdLocales.SUPPORTED) {
            selected = locale.tag
            val buckets = ComposeTemplateFormatter.sampleCounts(selected)
                .map { ComposeTemplateFormatter.pluralBucketFor(selected, it) }.toSet()
            for (count in listOf(0, 1, 2, 3, 5, 10, 11, 90, 100, 101, 102, 1_000_000)) {
                assertTrue(ComposeTemplateFormatter.pluralBucketFor(selected, count) in buckets)
            }
            val env = ComposeResourceStrings.environmentForTag(selected)
            assertEquals(getString(env, Res.string.parental_already_enabled), strings.alreadyEnabled())
            assertEquals(getString(env, Res.string.parental_pin_digit_requirement), strings.pinDigitRequirement())
            assertEquals(getPluralString(env, Res.plurals.parental_try_again_seconds, 2, 2), strings.tryAgainSeconds(2))
            strings.syncMessages.prewarm()
            val key = SyncStringKey.ERR_SOURCE_NOT_FOUND
            assertEquals(getString(env, Res.string.err_sync_source_not_found), strings.syncMessages.resolveString(key, "fallback"))
        }
    }

    @Test
    fun localeNormalizationPreservesSupportedRegionsAndFallsBackBeforeChoosingDirection() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            for (tag in listOf("", "system", "default", "ar_EG")) assertTrue(PlatformI18n.isRtlLocale(tag))
            for (tag in listOf("en", "fr_CA", "he-IL", "fa-IR", "ur_PK")) assertFalse(PlatformI18n.isRtlLocale(tag))
            for (tag in listOf("zh", "zh-Hans-SG", "zh-SG")) assertEquals("zh-CN", DialbirdLocales.resourceLocale(Locale.forLanguageTag(tag)).toLanguageTag())
            for (tag in listOf("pt", "pt-PT")) assertEquals("pt-BR", DialbirdLocales.resourceLocale(Locale.forLanguageTag(tag)).toLanguageTag())
            assertEquals(Locale.UK, DialbirdLocales.resourceLocale(Locale.UK))
            Locale.setDefault(Locale.forLanguageTag("hi-IN"))
            assertEquals("EEE, MMM d", PlatformI18n.bestDateTimePattern("en", "EEEMMMd", ""))
            assertEquals("EEE, d MMM", PlatformI18n.bestDateTimePattern("en_GB", "EEEMMMd", ""))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun sportsTimeAndTechnicalTextUseTheChosenLocaleAcrossPlatforms() {
        fun label(tag: String) = DialbirdStringMappers.scheduledGameLabel(
            1_704_067_200L, true, java.util.TimeZone.getTimeZone("UTC"), true, Locale.forLanguageTag(tag),
        )
        assertTrue(label("pt-BR").contains(" de "))
        assertTrue(label("zh-CN").contains("1月1日"))
        assertTrue(label("ar").startsWith("\u2068"))
        assertTrue(label("ar").endsWith("\u2069"))
        assertEquals("\u2066-1:01\u2069", LocaleFormatters.formatBehindLive(61_000, true))
        assertEquals("-1:01", LocaleFormatters.formatBehindLive(61_000, false))
        val offset = LocaleFormatters.formatTimeWithZone(0, java.time.ZoneId.of("GMT+05:30"), true, Locale.forLanguageTag("ar"))
        assertTrue(offset.contains("\u2066") && offset.contains("+05:30\u2069"))
        assertEquals("Team Feed", DialbirdStringMappers.feedBadgeBase("Team Feed • Alt • Alt"))
        assertEquals(DialbirdStringMappers.bucketLabel("Local TV"), DialbirdStringMappers.bucketLabel("Local News"))
        assertEquals(DialbirdStringMappers.leagueLabel("cfb"), DialbirdStringMappers.leagueLabel("ncaaf"))
    }

    @Test
    fun translatesExtraPeriodsHalvesAndInningsWithoutChangingTheScore() {
        val detail = DialbirdStringMappers.translateEspnStatusTokens(
            raw = "2nd Period · 1st Half · Bottom 7th · 3-1",
            halftimeLabel = "Pausa", endOfLabel = "Fin", finalLabel = "Final", otLabel = "TE",
            delayedLabel = "Retrasado", topLabel = "Alta", botLabel = "Baja", midLabel = "Mitad",
            periodFormat = "Período %1\$s", halfFormat = "Tiempo %1\$s", inningFormat = "Entrada %1\$s",
        )
        assertEquals("Período 2 · Tiempo 1 · Baja Entrada 7 · 3-1", detail)
    }

    @Test
    fun libraryMinutesUseLocalizedSingularAndPluralForms() = runBlocking {
        suspend fun minutes(tag: String, n: Int): String =
            getPluralString(ComposeResourceStrings.environmentForTag(tag), Res.plurals.library_minutes_left, n, n)
        assertEquals("Queda 1 min", minutes("es", 1))
        assertEquals("Quedan 2 min", minutes("es", 2))
        assertEquals("Falta 1 min", minutes("pt-BR", 1))
        assertEquals("Faltam 2 min", minutes("pt-BR", 2))
        assertTrue(minutes("ar", 2).contains("2"))
    }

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
        assertEquals("1000000 de canales", ComposeResourceStrings { "es" }.quantity(VmPluralKey.CHANNELS, 1_000_000))
        assertEquals("1000000 de chaînes", ComposeResourceStrings { "fr" }.quantity(VmPluralKey.CHANNELS, 1_000_000))
        assertEquals("1000000 de canais", ComposeResourceStrings { "pt-BR" }.quantity(VmPluralKey.CHANNELS, 1_000_000))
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
                assertEquals("en", ComposeResourceStrings { "" }.currentNormalizedTag())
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
        val tempArtDir = Files.createTempDirectory("dialbird-test-art-").toFile()
        var customCacheHost: JvmPlatformArtworkHost? = null
        try {
            customCacheHost = JvmPlatformArtworkHost(cacheRootDir = tempArtDir)
            customCacheHost.shutdown()
        } finally {
            runCatching { customCacheHost?.shutdown() }
            tempArtDir.deleteRecursively()
        }
    }

    private fun locateSharedUiResourcesRoot(): File {
        val candidates = listOf(
            File("src/commonMain/composeResources"),
            File("android/shared-ui/src/commonMain/composeResources"),
            File("dialbird/android/shared-ui/src/commonMain/composeResources"),
        )
        val resRoot = candidates.firstOrNull { File(it, "values/strings.xml").isFile }
        assertNotNull("Could not locate composeResources/values/strings.xml", resRoot)
        return resRoot!!
    }

    private data class ParsedLocaleXmls(
        val fileNames: List<String>,
        val strings: LinkedHashMap<String, String>,
        val allStrings: LinkedHashMap<String, String>,
        val plurals: LinkedHashMap<String, List<Pair<String, String>>>,
        val rawByFile: Map<String, String>,
    )

    private fun parseLocaleDirectory(dir: File, expectPrologAndCleanEscapes: Boolean): ParsedLocaleXmls {
        val factory = DocumentBuilderFactory.newInstance()
        val xmlFiles = dir.listFiles { f -> f.isFile && f.name.endsWith(".xml") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("Expected XML files in ${dir.path}", xmlFiles.isNotEmpty())

        val strings = linkedMapOf<String, String>()
        val allStrings = linkedMapOf<String, String>()
        val plurals = linkedMapOf<String, List<Pair<String, String>>>()
        val rawByFile = linkedMapOf<String, String>()

        for (file in xmlFiles) {
            val raw = file.readText(Charsets.UTF_8)
            rawByFile[file.name] = raw
            if (expectPrologAndCleanEscapes) {
                assertTrue(
                    "${file.path} must start with <?xml version=\"1.0\" encoding=\"utf-8\"?>",
                    raw.startsWith("""<?xml version="1.0" encoding="utf-8"?>"""),
                )
                assertFalse("${file.path} must not contain \\' escapes", raw.contains("\\'"))
                assertFalse("${file.path} must not contain &apos; entities", raw.contains("&apos;"))
            }
            val doc = factory.newDocumentBuilder().parse(file)
            val stringNodes = doc.getElementsByTagName("string")
            for (i in 0 until stringNodes.length) {
                val el = stringNodes.item(i) as Element
                val name = el.getAttribute("name")
                assertFalse(
                    "Duplicate <string name=\"$name\"> across XMLs in ${dir.name} (${file.name})",
                    allStrings.containsKey(name),
                )
                allStrings[name] = el.textContent
                if (el.getAttribute("translatable") == "false") continue
                strings[name] = el.textContent
            }
            val pluralNodes = doc.getElementsByTagName("plurals")
            for (i in 0 until pluralNodes.length) {
                val el = pluralNodes.item(i) as Element
                val name = el.getAttribute("name")
                assertFalse(
                    "Duplicate <plurals name=\"$name\"> across XMLs in ${dir.name} (${file.name})",
                    plurals.containsKey(name),
                )
                val items = mutableListOf<Pair<String, String>>()
                val seenQuantities = hashSetOf<String>()
                val children = el.getElementsByTagName("item")
                for (j in 0 until children.length) {
                    val item = children.item(j) as Element
                    val qty = item.getAttribute("quantity")
                    assertTrue(
                        "Duplicate plural quantity '$qty' for $name in ${dir.name}/${file.name}",
                        seenQuantities.add(qty),
                    )
                    items += qty to item.textContent
                }
                plurals[name] = items
            }
        }
        return ParsedLocaleXmls(
            fileNames = xmlFiles.map { it.name },
            strings = strings,
            allStrings = allStrings,
            plurals = plurals,
            rawByFile = rawByFile,
        )
    }

    @Test
    fun unifiedSevenLocalesHaveCompleteParityAndRemovedLocaleDirsAreAbsent() {
        val resRoot = locateSharedUiResourcesRoot()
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

        val placeholderRegex = Regex("""%(?:\d+\$)?[sScdoxXeEfgGaAtTbBhH]""")
        val arabicIndicDigitRegex = Regex("""[\u0660-\u0669]""")
        val unisolatedArabicSignedTokenRegex = Regex("""(?:^|[\s(])([+-](?:\d+(?:\.\d+)?|%\d+\$[sd]))(?=$|[\s)])""")
        val requiredArabicPluralForms = setOf("zero", "one", "two", "few", "many", "other")

        val en = parseLocaleDirectory(File(resRoot, "values"), expectPrologAndCleanEscapes = true)
        assertEquals(
            "Expected the complete shared UI resource inventory in values/",
            setOf(
                "strings.xml", "channel_grouping.xml", "demo.xml", "guide_library.xml",
                "guide_search.xml", "playback_output.xml", "plex_history.xml", "provider_health.xml",
                "recording_trash.xml", "recurring_rules.xml", "reimagined.xml", "reminder_alarms.xml", "saved_guide_search.xml", "sync_review.xml",
            ),
            en.fileNames.toSet(),
        )

        for (dir in expectedDirs) {
            val locDir = File(resRoot, dir)
            assertTrue("Missing locale directory $dir", locDir.isDirectory)
            val parsed = parseLocaleDirectory(locDir, expectPrologAndCleanEscapes = true)
            assertEquals("XML file set mismatch in $dir", en.fileNames, parsed.fileNames)
            assertEquals("String key parity mismatch in $dir", en.strings.keys, parsed.strings.keys)
            assertEquals("Plural key parity mismatch in $dir", en.plurals.keys, parsed.plurals.keys)

            // UI-SH-P1-27: Dispatcharr strict-HTTPS error must quote exact localized settings_strict_https_title.
            val strictHttpsTitle = parsed.strings["settings_strict_https_title"].orEmpty()
            val dispatcharrHttpsErr = parsed.strings["source_dispatcharr_err_https_required"].orEmpty()
            assertTrue("Blank settings_strict_https_title in $dir", strictHttpsTitle.isNotBlank())
            assertTrue(
                "source_dispatcharr_err_https_required in $dir must contain exact settings_strict_https_title " +
                    "'$strictHttpsTitle' but was '$dispatcharrHttpsErr'",
                dispatcharrHttpsErr.contains(strictHttpsTitle),
            )

            // P3-07: demo_channel must not use triple-space layout hack.
            val demoChannel = parsed.strings["demo_channel"].orEmpty()
            assertFalse("demo_channel must not use triple-space layout hack in $dir: $demoChannel", demoChannel.contains("   "))

            for ((key, enVal) in en.strings) {
                val trVal = parsed.strings[key].orEmpty()
                assertTrue("Blank string $key in $dir", trVal.isNotBlank())
                assertFalse("Literal %% found in $dir/$key: $trVal", trVal.contains("%%"))
                val enPh = placeholderRegex.findAll(enVal).map { it.value }.sorted().toList()
                val trPh = placeholderRegex.findAll(trVal).map { it.value }.sorted().toList()
                assertEquals("Placeholder mismatch for $key in $dir", enPh, trPh)
            }
            for ((key, enItems) in en.plurals) {
                val trItems = parsed.plurals[key].orEmpty()
                val qtySet = trItems.map { it.first }.toSet()
                assertTrue("$dir plural $key must include 'other'", "other" in qtySet)
                if (dir == "values-ar") {
                    assertEquals(
                        "Arabic plural $key must declare all 6 CLDR forms",
                        requiredArabicPluralForms,
                        qtySet,
                    )
                }
                if (dir in setOf("values-es", "values-fr", "values-pt-rBR")) {
                    assertEquals(
                        "$dir plural $key should use one/many/other quantities",
                        setOf("one", "many", "other"),
                        qtySet,
                    )
                }
                val enPh = placeholderRegex.findAll(enItems.first().second).map { it.value }.sorted().toList()
                for ((qty, txt) in trItems) {
                    assertTrue("Blank plural $key[$qty] in $dir", txt.isNotBlank())
                    assertFalse("Literal %% found in $dir plural $key[$qty]: $txt", txt.contains("%%"))
                    val trPh = placeholderRegex.findAll(txt).map { it.value }.sorted().toList()
                    assertEquals("Placeholder mismatch for plural $key[$qty] in $dir", enPh, trPh)
                }
            }

            if (dir == "values-ar") {
                val optimizerPreview = parsed.strings["settings_title_optimizer_preview"].orEmpty()
                assertFalse("Arabic settings_title_optimizer_preview must not use LTR arrow →", optimizerPreview.contains("→"))
                assertTrue("Arabic settings_title_optimizer_preview must use RTL arrow ←", optimizerPreview.contains("←"))
                for ((fileName, raw) in parsed.rawByFile) {
                    assertFalse(
                        "Eastern Arabic-Indic digit found in values-ar/$fileName",
                        arabicIndicDigitRegex.containsMatchIn(raw),
                    )
                }
                for ((key, value) in parsed.strings) {
                    val badMatch = unisolatedArabicSignedTokenRegex.find(value)
                    assertTrue(
                        "Unisolated signed token '${badMatch?.groupValues?.getOrNull(1)}' in values-ar/$key: $value",
                        badMatch == null,
                    )
                }
            }
        }
    }

    @Test
    fun platformI18nJvmPreservesEnglishDayFirstRegionPatterns() {
        val originalDefault = Locale.getDefault()
        try {
            Locale.setDefault(Locale.US)
            assertEquals("EEE, MMM d", PlatformI18n.bestDateTimePattern("en-US", "EEEMMMd", "EEE, MMM d"))
            assertEquals("EEE, MMM d", PlatformI18n.bestDateTimePattern("en", "EEEMMMd", "EEE, MMM d"))

            for (region in listOf("GB", "AU", "IE", "IN", "NZ", "SG", "ZA")) {
                assertEquals(
                    "en-$region must use day-first date pattern",
                    "EEE, d MMM",
                    PlatformI18n.bestDateTimePattern("en-$region", "EEEMMMd", "EEE, MMM d"),
                )
                assertEquals(
                    "en-$region-u-nu-latn (westernDigitLocale) must preserve day-first region",
                    "EEE, d MMM",
                    PlatformI18n.bestDateTimePattern("en-$region-u-nu-latn", "EEEMMMd", "EEE, MMM d"),
                )
            }

            // Fallback to OS default country when tag has no explicit region
            Locale.setDefault(Locale.UK)
            assertEquals("EEE, d MMM", PlatformI18n.bestDateTimePattern("", "EEEMMMd", "EEE, MMM d"))
            assertEquals("EEE, d MMM", PlatformI18n.bestDateTimePattern("en", "EEEMMMd", "EEE, MMM d"))
            assertEquals("EEE, MMM d", PlatformI18n.bestDateTimePattern("en-US", "EEEMMMd", "EEE, MMM d"))
        } finally {
            Locale.setDefault(originalDefault)
        }
    }

    @Test
    fun espnQuarterAndOvertimeTemplatesAndDynamicPluralsResolveCleanly() = runBlocking {
        suspend fun translateForLocale(tag: String, raw: String): String {
            val env = ComposeResourceStrings.environmentForTag(tag)
            return DialbirdStringMappers.translateEspnStatusTokens(
                raw = raw,
                halftimeLabel = getString(env, Res.string.sports_espn_halftime),
                endOfLabel = getString(env, Res.string.sports_espn_end_of),
                finalLabel = getString(env, Res.string.sports_status_final),
                otLabel = getString(env, Res.string.sports_espn_ot),
                delayedLabel = getString(env, Res.string.sports_espn_delayed),
                topLabel = getString(env, Res.string.sports_espn_top),
                botLabel = getString(env, Res.string.sports_espn_bot),
                midLabel = getString(env, Res.string.sports_espn_mid),
                quarterFormat = getString(env, Res.string.sports_espn_quarter_fmt),
                otFormat = getString(env, Res.string.sports_espn_ot_fmt),
            )
        }

        // Chinese uses classifier 节 and 第N加时 for numbered OT while keeping plain 加时 for single OT.
        assertEquals("第3节 4:12", translateForLocale("zh-CN", "Q3 4:12"))
        assertEquals("已结束/第2加时", translateForLocale("zh-CN", "Final/2OT"))
        assertEquals("已结束/加时", translateForLocale("zh-CN", "Final/OT"))
        assertEquals("第2加时 1:05", translateForLocale("zh-CN", "2OT 1:05"))

        // Arabic puts a space before quarter/OT numbers.
        assertEquals("الربع 2 8:00", translateForLocale("ar", "Q2 8:00"))
        assertEquals("منتهية/إضافي 2", translateForLocale("ar", "Final/2OT"))
        assertEquals("منتهية/إضافي", translateForLocale("ar", "Final/OT"))

        // English & Spanish remain crisp and idiomatic.
        assertEquals("Q4 2:00", translateForLocale("en", "Q4 2:00"))
        assertEquals("Final/2OT", translateForLocale("en", "Final/2OT"))
        assertEquals("C4 2:00", translateForLocale("es", "Q4 2:00"))
        assertEquals("Finalizado/2TE", translateForLocale("es", "Final/2OT"))

        // RECORDINGS_ERR_DEVICE_LIMIT uses plural resource when passed numeric limit, and template caching works across locales.
        val enStrings = ComposeResourceStrings { "en" }
        enStrings.prewarm("en")
        val limitOne = enStrings.str(VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT, 1)
        val limitTwo = enStrings.str(VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT, 2)
        assertTrue("Expected singular '1 recording' in: $limitOne", limitOne.contains("1 recording"))
        assertFalse("Must not use plural '1 recordings' in: $limitOne", limitOne.contains("1 recordings"))
        assertTrue("Expected plural '2 recordings' in: $limitTwo", limitTwo.contains("2 recordings"))

        val arStrings = ComposeResourceStrings { "ar" }
        arStrings.prewarm("ar")
        val arLimitOne = arStrings.str(VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT, 1)
        val arLimitTwo = arStrings.str(VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT, 2)
        val arLimitThree = arStrings.str(VmStringKey.RECORDINGS_ERR_DEVICE_LIMIT, 3)
        assertNotEquals("Arabic 1 vs 2 forms must differ", arLimitOne, arLimitTwo)
        assertNotEquals("Arabic 2 vs 3 forms must differ", arLimitTwo, arLimitThree)

        // Verify ComposeSyncMessageResolver template caching & new unit/plural resources resolve across all 7 locales.
        for (tag in DialbirdLocales.SUPPORTED.map { it.tag }) {
            val env = ComposeResourceStrings.environmentForTag(tag)
            val syncResolver = ComposeSyncMessageResolver { tag }
            assertFalse(syncResolver.resolveString(SyncStringKey.ERR_PROVIDER_TIMEOUT, "fallback").isBlank())
            assertTrue(syncResolver.resolvePlural(SyncStringKey.PLURAL_READ_ENTRIES_NONE_SHOWN, 3, "fallback").contains("3"))

            val pct = getString(env, Res.string.settings_unit_percent_fmt, "75")
            assertTrue("Expected 75 and % in $tag: $pct", pct.contains("75") && pct.contains("%"))
            assertFalse("Must not contain literal %% in $tag: $pct", pct.contains("%%"))
            val failoverOne = getPluralString(env, Res.plurals.recordings_detail_failover_recovered_plural, 1, 1)
            val failoverThree = getPluralString(env, Res.plurals.recordings_detail_failover_recovered_plural, 3, 3)
            assertTrue(failoverOne.contains("1"))
            assertTrue(failoverThree.contains("3"))
        }
    }
}
