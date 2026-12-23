package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.CaptionStylePrefs
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.RemoteKeyAction
import com.dialbird.app.data.config.RemoteKeyBindings
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.WebSourceSubmission
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.ExtraEpgSourceEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.SportsReplayEntity
import com.dialbird.app.data.mapping.SportsReplayFilter
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.LocaleFormatters
import com.dialbird.app.player.FailoverCircuitBreaker
import com.dialbird.app.player.MultiViewBudgetPolicy
import com.dialbird.app.player.PlaybackEventDisposition
import com.dialbird.app.testing.DialbirdGlobalStateRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.time.ZoneOffset
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class Dialbird240PoliciesTest {

    // -------------------------------------------------------------------------
    // 1. 7-Language String & Plural Resource Integrity (values + 6 translations)
    // -------------------------------------------------------------------------

    private data class ParsedResources(
        val translatableStrings: Map<String, String>,
        val nonTranslatableStrings: Set<String>,
        val plurals: Map<String, Map<String, String>>,
    )

    private fun locateSharedComposeResDir(): File {
        val candidates = listOf(
            File("../shared-ui/src/commonMain/composeResources"),
            File("shared-ui/src/commonMain/composeResources"),
        )
        return candidates.firstOrNull { File(it, "values/strings.xml").isFile }
            ?: error("Could not locate shared-ui/src/commonMain/composeResources from working dir ${File(".").absolutePath}")
    }

    private fun locateAppResDir(): File {
        val candidates = listOf(
            File("src/main/res"),
            File("app/src/main/res"),
        )
        return candidates.firstOrNull { File(it, "values/strings.xml").isFile }
            ?: error("Could not locate app/src/main/res from working dir ${File(".").absolutePath}")
    }

    /** Every shared string file of one language, as the app packages them. */
    private fun parseSharedStrings(dirName: String): ParsedResources {
        val files = File(locateSharedComposeResDir(), dirName).listFiles { file -> file.extension == "xml" }.orEmpty().sorted()
        assertTrue("No shared strings in $dirName", files.isNotEmpty())
        val parsed = files.map { parseStringsXml(it) }
        val merged = ParsedResources(
            translatableStrings = parsed.flatMap { it.translatableStrings.entries }.associate { it.toPair() },
            nonTranslatableStrings = parsed.flatMapTo(LinkedHashSet()) { it.nonTranslatableStrings },
            plurals = parsed.flatMap { it.plurals.entries }.associate { it.toPair() },
        )
        assertEquals("Duplicate shared string in $dirName", parsed.sumOf { it.translatableStrings.size }, merged.translatableStrings.size)
        return merged
    }

    private fun parseStringsXml(file: File): ParsedResources {
        assertTrue("Missing resource file: ${file.absolutePath}", file.isFile)
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isCoalescing = false
        }
        val doc = factory.newDocumentBuilder().parse(file)
        val root = doc.documentElement
        assertEquals("resources", root.tagName)

        val translatableStrings = LinkedHashMap<String, String>()
        val nonTranslatableStrings = LinkedHashSet<String>()
        val plurals = LinkedHashMap<String, Map<String, String>>()

        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node !is Element) continue
            when (node.tagName) {
                "string" -> {
                    val name = node.getAttribute("name")
                    assertTrue("Blank string name in ${file.path}", name.isNotBlank())
                    val isNonTranslatable = node.getAttribute("translatable").equals("false", ignoreCase = true)
                    if (isNonTranslatable) {
                        assertTrue("Duplicate non-translatable string '$name' in ${file.path}", nonTranslatableStrings.add(name))
                    } else {
                        assertNull("Duplicate string '$name' in ${file.path}", translatableStrings.put(name, node.textContent))
                    }
                }
                "plurals" -> {
                    val name = node.getAttribute("name")
                    assertTrue("Blank plurals name in ${file.path}", name.isNotBlank())
                    val items = LinkedHashMap<String, String>()
                    val itemNodes = node.getElementsByTagName("item")
                    for (j in 0 until itemNodes.length) {
                        val item = itemNodes.item(j) as Element
                        val qty = item.getAttribute("quantity")
                        assertTrue("Blank quantity in plural '$name' (${file.path})", qty.isNotBlank())
                        assertNull("Duplicate quantity '$qty' in plural '$name' (${file.path})", items.put(qty, item.textContent))
                    }
                    assertNull("Duplicate plurals '$name' in ${file.path}", plurals.put(name, items))
                }
            }
        }
        return ParsedResources(translatableStrings, nonTranslatableStrings, plurals)
    }

    /** What `:app` packages: its own strings plus the ones generated from shared-ui. */
    private fun parseAppStrings(dirName: String): ParsedResources {
        val own = parseStringsXml(File(locateAppResDir(), "$dirName/strings.xml"))
        val generated = parseStringsXml(File(DialbirdGlobalStateRule.resolveSharedStringsDir(), "$dirName/strings.xml"))
        val ownKeys = own.translatableStrings.keys + own.nonTranslatableStrings + own.plurals.keys
        val generatedKeys = generated.translatableStrings.keys + generated.nonTranslatableStrings + generated.plurals.keys
        assertEquals("Strings defined twice in $dirName", emptySet<String>(), ownKeys.intersect(generatedKeys))
        return ParsedResources(
            translatableStrings = own.translatableStrings + generated.translatableStrings,
            nonTranslatableStrings = own.nonTranslatableStrings + generated.nonTranslatableStrings,
            plurals = own.plurals + generated.plurals,
        )
    }

    private val formatSpecRegex = Regex("""%(?:(\d+)\$)?([-#+ 0,(<]*)(\d+)?(?:\.(\d+))?([bBhHsScCdoxXeEfgGaAtT%n])""")

    private fun extractFormatArgTypes(raw: String): Map<Int, Char> {
        val result = LinkedHashMap<Int, Char>()
        var implicitIdx = 0
        for (m in formatSpecRegex.findAll(raw)) {
            val conv = m.groupValues[5].single()
            if (conv == '%' || conv == 'n') continue
            val explicitIdx = m.groupValues[1].toIntOrNull()
            val argIdx = explicitIdx ?: ++implicitIdx
            val prev = result.putIfAbsent(argIdx, conv)
            if (prev != null) {
                assertEquals("Conflicting format conversion for arg $argIdx in '$raw'", prev, conv)
            }
        }
        return result
    }

    private fun hasUnescapedApostrophe(raw: String): Boolean {
        var inDoubleQuotes = false
        var escaped = false
        for (ch in raw) {
            if (escaped) {
                escaped = false
                continue
            }
            when (ch) {
                '\\' -> escaped = true
                '"' -> inDoubleQuotes = !inDoubleQuotes
                '\'' -> if (!inDoubleQuotes) return true
            }
        }
        return false
    }

    @Test
    fun allSevenLocaleStringResourcesHaveFullParityFormatSafetyCldrPluralsAndNoUnescapedApostrophes() {
        verifyResourceTreeParity(
            label = "shared-ui",
            parse = ::parseSharedStrings,
            minTranslatableStrings = 2009,
            minPlurals = 27,
            requireEscapedApostrophes = false,
        )
        verifyResourceTreeParity(
            label = "app",
            parse = ::parseAppStrings,
            minTranslatableStrings = 443,
            minPlurals = 13,
            requireEscapedApostrophes = true,
        )
    }

    /** View-model messages come from the app catalogue and screens from the shared one, so both must use the same words. */
    @Test
    fun stringsPresentInBothCataloguesHaveTheSameTextInEveryLanguage() {
        fun comparable(raw: String): String = raw
            .replace("\\'", "'")
            .replace("\\\"", "\"")
            .replace('\u2019', '\'')
            .replace("%%", "%")
            .trim()

        val differences = ArrayList<String>()
        for (dirName in listOf("values", "values-es", "values-pt-rBR", "values-fr", "values-hi", "values-zh-rCN", "values-ar")) {
            val appResources = parseAppStrings(dirName)
            val sharedResources = parseSharedStrings(dirName)
            val app = appResources.translatableStrings
            val shared = sharedResources.translatableStrings
            val common = app.keys.intersect(shared.keys)
            assertTrue("Expected >= 400 shared string keys in $dirName, got ${common.size}", common.size >= 400)
            common.filter { comparable(app.getValue(it)) != comparable(shared.getValue(it)) }
                .mapTo(differences) { "$dirName/$it" }
            for (key in common) {
                assertEquals(
                    "Format specifier drift for string '$key' in $dirName",
                    extractFormatArgTypes(shared.getValue(key)),
                    extractFormatArgTypes(app.getValue(key)),
                )
            }

            val commonPlurals = appResources.plurals.keys.intersect(sharedResources.plurals.keys)
            assertTrue("Expected >= 10 shared plural keys in $dirName, got ${commonPlurals.size}", commonPlurals.size >= 10)
            for (key in commonPlurals) {
                val appForms = appResources.plurals.getValue(key)
                val sharedForms = sharedResources.plurals.getValue(key)
                if (appForms.mapValues { comparable(it.value) } != sharedForms.mapValues { comparable(it.value) }) {
                    differences += "$dirName/$key"
                }
                assertEquals(
                    "Format specifier drift for plural '$key' in $dirName",
                    sharedForms.mapValues { extractFormatArgTypes(it.value) },
                    appForms.mapValues { extractFormatArgTypes(it.value) },
                )
            }
        }
        assertEquals("Strings that differ between the two catalogues", emptyList<String>(), differences)
    }

    /** A stray `%` or a missing escape would crash `getString` or change the text, so compare what the user sees. */
    @Test
    fun generatedAndroidStringsShowTheSameTextAsSharedUi() {
        val composeArgument = Regex("""%(\d+)\$([ds])""")
        fun argument(conversion: String, index: Int): Any = if (conversion == "d") 40 + index else "arg$index"
        fun shownByCompose(text: String): String =
            composeArgument.replace(text) { argument(it.groupValues[2], it.groupValues[1].toInt()).toString() }
        fun shownByAndroid(text: String): String {
            val unescaped = text.replace("\\'", "'").replace("\\\"", "\"").replace("\\@", "@").replace("\\?", "?")
            val arguments = composeArgument.findAll(unescaped)
                .associate { it.groupValues[1].toInt() to argument(it.groupValues[2], it.groupValues[1].toInt()) }
            if (arguments.isEmpty()) return unescaped
            return String.format(Locale.ROOT, unescaped, *Array(arguments.keys.max()) { arguments[it + 1] ?: "" })
        }

        var percentSigns = 0
        for (dirName in listOf("values", "values-es", "values-pt-rBR", "values-fr", "values-hi", "values-zh-rCN", "values-ar")) {
            val generated = parseStringsXml(File(DialbirdGlobalStateRule.resolveSharedStringsDir(), "$dirName/strings.xml"))
            val shared = parseSharedStrings(dirName)
            for ((key, text) in generated.translatableStrings) {
                assertEquals("$dirName/$key", shownByCompose(shared.translatableStrings.getValue(key)), shownByAndroid(text))
                if ("%%" in text) percentSigns++
            }
            for ((key, forms) in generated.plurals) {
                assertEquals(
                    "$dirName/$key",
                    shared.plurals.getValue(key).mapValues { shownByCompose(it.value) },
                    forms.mapValues { shownByAndroid(it.value) },
                )
            }
        }
        assertTrue("Expected the generated strings to include text with a percent sign", percentSigns > 0)
        assertTrue(
            "The launcher label must be generated",
            "app_name" in parseAppStrings("values").nonTranslatableStrings,
        )
    }

    private fun verifyResourceTreeParity(
        label: String,
        parse: (String) -> ParsedResources,
        minTranslatableStrings: Int,
        minPlurals: Int,
        requireEscapedApostrophes: Boolean,
    ) {
        fun assertApostropheHygiene(context: String, raw: String) {
            if (requireEscapedApostrophes) {
                assertFalse("Unescaped apostrophe in $context: $raw", hasUnescapedApostrophe(raw))
            } else {
                assertFalse("Compose Resource must not contain AAPT \\' escape in $context: $raw", raw.contains("\\'"))
            }
        }

        val base = parse("values")

        assertTrue("Expected at least $minTranslatableStrings translatable strings in $label values (got ${base.translatableStrings.size})", base.translatableStrings.size >= minTranslatableStrings)
        assertTrue("Expected at least $minPlurals plurals in $label values (got ${base.plurals.size})", base.plurals.size >= minPlurals)
        assertTrue("Expected translatable=\"false\" keys in $label values", base.nonTranslatableStrings.isNotEmpty())

        // Base file apostrophe sanity check
        for ((key, value) in base.translatableStrings) {
            assertApostropheHygiene("$label values key '$key'", value)
        }
        for ((key, items) in base.plurals) {
            for ((qty, value) in items) {
                assertApostropheHygiene("$label values plural '$key'[$qty]", value)
            }
        }

        val baseStringFormats = base.translatableStrings.mapValues { (_, v) -> extractFormatArgTypes(v) }
        val basePluralFormats = base.plurals.mapValues { (name, items) ->
            val other = items["other"] ?: error("Base plural '$name' missing 'other'")
            extractFormatArgTypes(other)
        }

        val translatedDirs = listOf(
            "values-es",
            "values-pt-rBR",
            "values-fr",
            "values-hi",
            "values-zh-rCN",
            "values-ar",
        )
        val requiredArabicQuantities = setOf("zero", "one", "two", "few", "many", "other")

        for (dirName in translatedDirs) {
            val loc = parse(dirName)

            // Zero translatable="false" leaks
            assertEquals("$dirName must not declare translatable=\"false\" entries", emptySet<String>(), loc.nonTranslatableStrings)
            val leaked = loc.translatableStrings.keys.intersect(base.nonTranslatableStrings)
            assertEquals("$dirName leaked translatable=\"false\" keys: $leaked", emptySet<String>(), leaked)

            // 100% <string> key parity
            val missingStrings = base.translatableStrings.keys - loc.translatableStrings.keys
            val extraStrings = loc.translatableStrings.keys - base.translatableStrings.keys
            assertEquals("$dirName missing <string> keys", emptySet<String>(), missingStrings)
            assertEquals("$dirName extra <string> keys", emptySet<String>(), extraStrings)
            assertEquals("$dirName translatable string count", base.translatableStrings.size, loc.translatableStrings.size)

            // Exact format arg-type parity & apostrophe hygiene for every <string>
            for ((key, value) in loc.translatableStrings) {
                assertTrue("$dirName key '$key' must not be blank", value.isNotBlank())
                assertApostropheHygiene("$dirName key '$key'", value)
                assertEquals(
                    "Format specifier mismatch in $dirName key '$key'",
                    baseStringFormats.getValue(key),
                    extractFormatArgTypes(value),
                )
            }

            // 100% <plurals> key parity
            val missingPlurals = base.plurals.keys - loc.plurals.keys
            val extraPlurals = loc.plurals.keys - base.plurals.keys
            assertEquals("$dirName missing <plurals> keys", emptySet<String>(), missingPlurals)
            assertEquals("$dirName extra <plurals> keys", emptySet<String>(), extraPlurals)
            assertEquals("$dirName plurals count", base.plurals.size, loc.plurals.size)

            for ((key, items) in loc.plurals) {
                assertTrue("$dirName plural '$key' must have 'other'", "other" in items)
                if (dirName == "values-ar") {
                    assertEquals(
                        "values-ar plural '$key' must define all 6 CLDR forms",
                        requiredArabicQuantities,
                        items.keys,
                    )
                }
                val expectedFmt = basePluralFormats.getValue(key)
                for ((qty, value) in items) {
                    assertTrue("$dirName plural '$key'[$qty] must not be blank", value.isNotBlank())
                    assertApostropheHygiene("$dirName plural '$key'[$qty]", value)
                    assertEquals(
                        "Format specifier mismatch in $dirName plural '$key'[$qty]",
                        expectedFmt,
                        extractFormatArgTypes(value),
                    )
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Transport security and relative catch-up templates (P1-1, P2-1)
    // -------------------------------------------------------------------------

    @Test
    fun p11TransportAllowsPublicHttpSegmentsAndHeadersWhileBlockingConfiguredSecrets() {
        // HTTP HLS segments & credential-free 3-segment paths are allowed
        assertTrue(StreamUrlResolver.isCredentialSafeTransport("http://cdn.example.com/hls/espn/1957.ts"))
        assertTrue(StreamUrlResolver.isCredentialSafeTransport("http://cdn.example.com/stream/channelid/102"))
        assertFalse(StreamUrlResolver.looksLikePlaintextXtreamPath("http://cdn.example.com/hls/espn/1957.ts"))
        assertFalse(StreamUrlResolver.looksLikePlaintextXtreamPath("http://cdn.example.com/stream/channelid/102"))

        // Referer & Origin are in PUBLIC_HTTP_HEADERS
        assertTrue("referer" in StreamUrlResolver.PUBLIC_HTTP_HEADERS)
        assertTrue("origin" in StreamUrlResolver.PUBLIC_HTTP_HEADERS)
        assertFalse(StreamUrlResolver.hasPrivateHeaders(mapOf("Referer" to "https://site.example/", "Origin" to "https://site.example")))
        assertTrue(StreamUrlResolver.hasPrivateHeaders(mapOf("Referer" to "https://site.example/", "X-Api-Key" to "topSecret")))

        // Configured secrets are blocked raw & URL-encoded over cleartext HTTP
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://panel.example:8443",
            xtreamUsername = "user+one",
            xtreamPassword = "pass&word=9",
            playlistUrl = "https://panel.example/get.php?token=MasterTok%2F88",
        )
        val known = StreamUrlResolver.extractKnownSecrets(secrets)
        assertTrue("user+one" in known)
        assertTrue("pass&word=9" in known)
        assertTrue("MasterTok/88" in known)

        // Raw secret in path -> blocked on HTTP, allowed on HTTPS
        assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://edge.example/live/user+one/pass&word=9/555.ts", knownSecrets = known))
        assertTrue(StreamUrlResolver.isCredentialSafeTransport("https://edge.example/live/user+one/pass&word=9/555.ts", knownSecrets = known))

        // URL-encoded secret in path & query -> blocked on HTTP
        assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://edge.example/live/user%2Bone/pass%26word%3D9/555.ts", knownSecrets = known))
        assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://edge.example/hls/MasterTok%2F88/index.m3u8", knownSecrets = known))
        assertFalse(StreamUrlResolver.isCredentialSafeTransport("http://edge.example/play?foo=MasterTok%2F88", knownSecrets = known))

        // Unrelated HTTP HLS segment remains allowed even with active configured secrets
        assertTrue(StreamUrlResolver.isCredentialSafeTransport("http://cdn.example.com/hls/espn/1957.ts", knownSecrets = known))
        assertTrue(StreamUrlResolver.isCredentialSafeTransport("http://cdn.example.com/stream/channelid/102", knownSecrets = known))

        // Active configured secrets registry round-trip
        StreamUrlResolver.updateActiveConfiguredSecrets(listOf(secrets))
        try {
            assertTrue("pass&word=9" in StreamUrlResolver.activeConfiguredSecrets())
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
        }
    }

    @Test
    fun p21RelativeCatchupTemplateResolvesAgainstBaseBeforeSecretExpansion() {
        val m3uSrc = PlaylistSourceEntity(
            id = "s_rel",
            name = "Secure M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
            serverTimezone = "UTC",
        )
        val secrets = SourceSecrets(
            playlistUrl = "https://cdn.example.com/list.m3u?token=SECRET_M3U_77",
        )
        val prog = EpgProgramEntity(
            sourceId = "s_rel",
            tvgIdLower = "espn",
            startEpochSec = 1_750_000_000L,
            endEpochSec = 1_750_003_600L,
            title = "Live Game",
        )

        // HTTPS base + relative catchup template containing {M3U_TOKEN} -> resolves to https:// FIRST, then expands secret!
        val httpsCh = ChannelEntity(
            channelId = "ch_https",
            sourceId = "s_rel",
            streamRef = "https://cdn.example.com/live/espn/index.m3u8",
            title = "ESPN",
            hasCatchup = true,
            catchupType = "default",
            catchupSource = "archive-{utc}-{duration}.m3u8?token={M3U_TOKEN}",
        )
        val httpsReq = StreamUrlResolver.resolveCatchupPlayback(httpsCh, prog, m3uSrc, secrets, nowEpochSec = 1_750_010_000L)
        assertNotNull(httpsReq)
        assertEquals(
            "https://cdn.example.com/live/espn/archive-1750000000-3600.m3u8?token=SECRET_M3U_77",
            httpsReq!!.url,
        )

        // Plain HTTP base + relative catchup template containing {M3U_TOKEN} -> resolves to http:// FIRST, then REFUSES secret expansion!
        val httpCh = httpsCh.copy(
            channelId = "ch_http",
            streamRef = "http://cdn.example.com/live/espn/index.m3u8",
        )
        val httpReq = StreamUrlResolver.resolveCatchupPlayback(httpCh, prog, m3uSrc, secrets, nowEpochSec = 1_750_010_000L)
        org.junit.Assert.assertNull("Unexpanded credential placeholders cannot be returned to a player", httpReq)
    }

    // -------------------------------------------------------------------------
    // 3. Multi-View, failover, sports replays and LAN onboarding (P2-2, P3-8, P3-7, P3-11)
    // -------------------------------------------------------------------------

    @Test
    fun p22MultiViewAutoFillPrefers1080pOrLowerPeerOver4k() {
        val src = PlaylistSourceEntity(
            id = "s1",
            name = "Multi Conn",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 4,
            enabled = true,
        )
        val espn4k = ChannelEntity(
            channelId = "espn_4k",
            sourceId = "s1",
            streamRef = "https://p.example/espn4k",
            title = "ESPN 4K",
            bucket = "US Sports",
            canonicalKey = "NET:ESPN",
            visibility = "visible",
            fpsTier = 2,
            heightPx = 2160,
            channelNumber = 1,
        )
        val espn1080 = ChannelEntity(
            channelId = "espn_1080",
            sourceId = "s1",
            streamRef = "https://p.example/espn1080",
            title = "ESPN FHD",
            bucket = "US Sports",
            canonicalKey = "NET:ESPN",
            visibility = "standby",
            fpsTier = 2,
            heightPx = 1080,
            channelNumber = 2,
        )
        val fs1_4k = ChannelEntity(
            channelId = "fs1_4k",
            sourceId = "s1",
            streamRef = "https://p.example/fs1_4k",
            title = "FS1 4K",
            bucket = "US Sports",
            canonicalKey = "NET:FS1",
            visibility = "visible",
            fpsTier = 2,
            heightPx = 2160,
            channelNumber = 3,
        )
        val nflNet1080 = ChannelEntity(
            channelId = "nfl_1080",
            sourceId = "s1",
            streamRef = "https://p.example/nfl1080",
            title = "NFL Network FHD",
            bucket = "US Sports",
            canonicalKey = "NET:NFL_NETWORK",
            visibility = "visible",
            fpsTier = 2,
            heightPx = 1080,
            channelNumber = 10,
        )

        val picked = MultiViewBudgetPolicy.pickAutoFillSportsChannels(
            channels = listOf(espn4k, fs1_4k, nflNet1080),
            sourcesById = mapOf("s1" to src),
            maxTiles = 2,
            peerPool = listOf(espn1080),
        )
        assertEquals(2, picked.size)
        // Both picked tiles should be <= 1080p: nflNet1080 (ranked ahead of 4K) + espn1080 (swapped in for espn4k)
        assertTrue("Expected <= 1080p channels, got ${picked.map { it.channelId to it.heightPx }}", picked.all { it.heightPx <= 1080 })
        assertEquals(setOf("nfl_1080", "espn_1080"), picked.map { it.channelId }.toSet())
    }

    @Test
    fun p38FailoverCircuitBreakerCapsBehindLiveWindowReloadsWithEscalatingBackoff() {
        val cb = FailoverCircuitBreaker()
        val url = "https://cdn.example/live/101.m3u8"
        val expectedDelays = listOf(300L, 600L, 1_000L, 1_500L)

        for (i in expectedDelays.indices) {
            val (disp, delay) = cb.classifyPlaybackEndingOrError(
                streamUrl = url,
                isLiveStream = true,
                isBehindLiveWindow = true,
                nowMs = 10_000L + i * 2_000L,
            )
            assertEquals("Attempt ${i + 1} should reload zero-penalty", PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY, disp)
            assertEquals("Attempt ${i + 1} backoff", expectedDelays[i], delay)
        }

        // 5th BehindLiveWindow within 60s window exceeds cap (4) -> escalates to failover
        val (fifthDisp, fifthDelay) = cb.classifyPlaybackEndingOrError(
            streamUrl = url,
            isLiveStream = true,
            isBehindLiveWindow = true,
            nowMs = 20_000L,
        )
        assertEquals(PlaybackEventDisposition.FAILOVER_NEXT_FEED_WITH_BACKOFF, fifthDisp)
        assertEquals(500L, fifthDelay)

        // Multi-View tile exceeding cap gives up instead of recording single-player hops
        val (mvDisp, _) = cb.classifyPlaybackEndingOrError(
            streamUrl = url,
            isLiveStream = true,
            isBehindLiveWindow = true,
            isMultiViewTile = true,
            nowMs = 22_000L,
        )
        assertEquals(PlaybackEventDisposition.GIVE_UP_CHANNEL_UNAVAILABLE, mvDisp)

        // After 60s window expires, BehindLiveWindow reloads reset to 300ms backoff again
        val (afterWindowDisp, afterWindowDelay) = cb.classifyPlaybackEndingOrError(
            streamUrl = url,
            isLiveStream = true,
            isBehindLiveWindow = true,
            nowMs = 90_000L,
        )
        assertEquals(PlaybackEventDisposition.RELOAD_SAME_URL_ZERO_PENALTY, afterWindowDisp)
        assertEquals(300L, afterWindowDelay)
    }

    @Test
    fun p37SportsReplayFilterKeysByDateAndCategoryAndPrefersNewerAddedEpoch() {
        val replays = listOf(
            // Same game + same date across two sources: newer addedEpochSec (s2) must beat older higher-priority (s1)
            SportsReplayEntity("r_old_s1", "s1", "NFL Replays", "Chiefs vs Bills 2026-11-20 4K", "ref1", addedEpochSec = 1_763_600_000L),
            SportsReplayEntity("r_new_s2", "s2", "NFL Replays", "Chiefs vs Bills 2026-11-20 1080p", "ref2", addedEpochSec = 1_763_650_000L),
            // Same matchup title from a DIFFERENT year -> must NOT collide!
            SportsReplayEntity("r_prev_year", "s1", "NFL Replays", "Chiefs vs Bills 2025-11-20 1080p", "ref3", addedEpochSec = 1_732_100_000L),
            // Same matchup title in a DIFFERENT category on same date -> must NOT collide!
            SportsReplayEntity("r_fb", "s1", "NCAA Football Replays", "Alabama vs Georgia", "ref4", addedEpochSec = 1_763_700_000L),
            SportsReplayEntity("r_bb", "s1", "NCAA Basketball Replays", "Alabama vs Georgia", "ref5", addedEpochSec = 1_763_700_000L),
        )
        val deduped = SportsReplayFilter.deduplicateReplays(replays, mapOf("s1" to 0, "s2" to 10))
        assertEquals(4, deduped.size)
        val ids = deduped.map { it.replayId }.toSet()
        assertEquals(setOf("r_new_s2", "r_prev_year", "r_fb", "r_bb"), ids)
    }

    @Test
    fun p311LanOnboardingServerValidatesOriginLengthsTypedPinResultAndSevenLanguages() {
        val server = LanOnboardingServer(
            onAddSource = { _, _ -> "ok" },
            onImportBackupJson = { "ok" },
        )

        // Origin validation
        assertTrue(server.isAllowedOriginHeader(null, "192.168.1.20", 8787))
        assertTrue(server.isAllowedOriginHeader("https://192.168.1.20:8787", "192.168.1.20", 8787))
        assertFalse(server.isAllowedOriginHeader("", "192.168.1.20", 8787))
        assertFalse(server.isAllowedOriginHeader("http://192.168.1.20:8787", "192.168.1.20", 8787))
        assertFalse(server.isAllowedOriginHeader("https://192.168.1.99:8787", "192.168.1.20", 8787))
        assertFalse(server.isAllowedOriginHeader("https://192.168.1.20:9999", "192.168.1.20", 8787))
        assertFalse(server.isAllowedOriginHeader("https://192.168.1.20:8787/path", "192.168.1.20", 8787))
        assertFalse(server.isAllowedOriginHeader("https://evil.example:8787", "192.168.1.20", 8787))

        // Submission field length caps
        assertNull(server.validateSubmissionFieldLengths(WebSourceSubmission(name = "Main IPTV", playlistUrl = "https://example.com/a.m3u")))
        assertNotNull(server.validateSubmissionFieldLengths(WebSourceSubmission(name = "A".repeat(121))))
        assertNotNull(server.validateSubmissionFieldLengths(WebSourceSubmission(playlistUrl = "https://example.com/" + "x".repeat(2040))))
        assertNotNull(server.validateSubmissionFieldLengths(WebSourceSubmission(xtreamBaseUrl = "https://example.com/" + "y".repeat(2040))))
        assertNotNull(server.validateSubmissionFieldLengths(WebSourceSubmission(exportHeaderValue = "t".repeat(513))))

        // Typed PinCheckResult: invalid -> per-peer 5-attempt cooldown -> 15-attempt session lock
        for (i in 1..4) {
            val res = server.verifyPinResult("192.168.1.50", "000000", "en")
            assertFalse(res.ok)
            assertEquals(403, res.httpStatus)
            assertEquals("PIN_INVALID", res.errorCode)
        }
        val lockedPeer = server.verifyPinResult("192.168.1.50", "000000", "en")
        assertFalse(lockedPeer.ok)
        assertEquals(429, lockedPeer.httpStatus)
        assertEquals("PIN_LOCKED_COOLDOWN", lockedPeer.errorCode)

        val stillLocked = server.verifyPinResult("192.168.1.50", "000000", "ar")
        assertFalse(stillLocked.ok)
        assertEquals(429, stillLocked.httpStatus)
        assertEquals("PIN_LOCKED_COOLDOWN", stillLocked.errorCode)
        assertTrue(stillLocked.message.isNotBlank())

        // 15 failures across peers no longer end the session (LAN DoS); each peer is only locked out.
        repeat(5) { server.verifyPinResult("192.168.1.51", "000000", "es") }
        repeat(4) { server.verifyPinResult("192.168.1.52", "000000", "fr") }
        val peerLocked = server.verifyPinResult("192.168.1.52", "000000", "fr")
        assertFalse(peerLocked.ok)
        assertEquals(429, peerLocked.httpStatus)
        assertEquals("PIN_LOCKED_COOLDOWN", peerLocked.errorCode)
        assertFalse(peerLocked.shouldStopSession)

        // 7-language negotiation & RTL HTML rendering
        assertEquals(7, LanOnboardingServer.SUPPORTED_LANGUAGES.size)
        assertEquals("ar", LanOnboardingServer.negotiateLanguage("lang=ar", "en-US"))
        assertEquals("zh-CN", LanOnboardingServer.negotiateLanguage("", "en;q=0.5, zh-Hans-CN;q=0.9"))
        assertEquals("pt-BR", LanOnboardingServer.negotiateLanguage("", "de-DE, pt-BR;q=0.8, fr;q=0.7"))
        assertEquals("hi", LanOnboardingServer.negotiateLanguage("", "en-US", fallbackTag = "en", headerOverride = "hi-IN"))
        assertEquals("es", LanOnboardingServer.negotiateLanguage("", "ja-JP", fallbackTag = "es"))
        assertEquals("fr", LanOnboardingServer.negotiateLanguage("foo=1&lang=fr-CA", null))
        assertEquals("en", LanOnboardingServer.negotiateLanguage("", "de-DE", fallbackTag = "unknown"))

        val arHtml = server.buildSetupHtml("ar")
        assertTrue(arHtml.contains("""<html lang="ar" dir="rtl">"""))
        val esHtml = server.buildSetupHtml("es")
        assertTrue(esHtml.contains("""<html lang="es" dir="ltr">"""))
    }

    // -------------------------------------------------------------------------
    // 4. DialbirdLocales, LocaleFormatters (Western Digits), ConfigBackupCodec v4
    // -------------------------------------------------------------------------

    @Test
    fun dialbirdLocalesNormalizeTagAndLocaleFormattersForceWesternDigitsInArabicAndHindi() {
        assertEquals(7, DialbirdLocales.SUPPORTED.size)
        assertEquals(
            setOf("en", "es", "fr", "pt-BR", "zh-CN", "hi", "ar"),
            DialbirdLocales.SUPPORTED.map { it.tag }.toSet(),
        )
        assertEquals("", DialbirdLocales.normalizeTag(""))
        assertEquals("", DialbirdLocales.normalizeTag("system"))
        assertEquals("", DialbirdLocales.normalizeTag("default"))
        assertEquals("en", DialbirdLocales.normalizeTag("en_US"))
        assertEquals("es", DialbirdLocales.normalizeTag("es-419"))
        assertEquals("zh-CN", DialbirdLocales.normalizeTag("zh"))
        assertEquals("zh-CN", DialbirdLocales.normalizeTag("zh_Hans_CN"))
        assertEquals("zh-CN", DialbirdLocales.normalizeTag("zh-SG"))
        assertEquals("hi", DialbirdLocales.normalizeTag("hi-IN"))
        assertEquals("ar", DialbirdLocales.normalizeTag("ar_EG"))
        assertEquals("pt-BR", DialbirdLocales.normalizeTag("pt"))
        assertEquals("pt-BR", DialbirdLocales.normalizeTag("pt_BR"))
        assertEquals("fr", DialbirdLocales.normalizeTag("fr-CA"))
        assertEquals("", DialbirdLocales.normalizeTag("de-DE"))
        assertEquals("", DialbirdLocales.normalizeTag("ja-JP"))
        assertEquals("", DialbirdLocales.normalizeTag("ko-KR"))
        assertEquals("", DialbirdLocales.normalizeTag("it-IT"))
        assertEquals("", DialbirdLocales.normalizeTag("ru-RU"))
        assertEquals("", DialbirdLocales.normalizeTag("tr-TR"))
        assertEquals("", DialbirdLocales.normalizeTag("pl-PL"))
        assertEquals("", DialbirdLocales.normalizeTag("nl-NL"))
        assertEquals("", DialbirdLocales.normalizeTag("uk-UA"))
        assertEquals("", DialbirdLocales.normalizeTag("sv-SE"))
        assertEquals("", DialbirdLocales.normalizeTag("el-GR"))
        assertEquals("", DialbirdLocales.normalizeTag("fi-FI"))

        assertTrue(DialbirdLocales.isRtlLocale(Locale.forLanguageTag("ar")))
        assertFalse(DialbirdLocales.isRtlLocale(Locale.forLanguageTag("en")))
        assertFalse(DialbirdLocales.isRtlLocale(Locale.forLanguageTag("hi")))
        assertTrue(DialbirdLocales.needsSystemFont(Locale.forLanguageTag("ar")))
        assertTrue(DialbirdLocales.needsSystemFont(Locale.forLanguageTag("hi")))
        assertTrue(DialbirdLocales.needsSystemFont(Locale.forLanguageTag("zh-CN")))
        assertFalse(DialbirdLocales.needsSystemFont(Locale.forLanguageTag("es")))

        fun assertWesternDigitsOnly(label: String, text: String) {
            assertTrue("$label must contain ASCII digits: '$text'", text.any { it in '0'..'9' })
            val nonWesternDigit = text.firstOrNull { ch ->
                ch in '\u0660'..'\u0669' || // Arabic-Indic
                    ch in '\u06F0'..'\u06F9' || // Extended Arabic-Indic
                    ch in '\u0966'..'\u096F'    // Devanagari
            }
            assertNull("$label contained non-Western digit '$nonWesternDigit' in '$text'", nonWesternDigit)
        }

        val sampleEpochMs = 1_750_000_000_000L
        for (tag in listOf("ar", "ar-EG", "ar-SA", "hi", "hi-IN")) {
            val loc = Locale.forLanguageTag(tag)
            assertEquals("latn", LocaleFormatters.westernDigitLocale(loc).getUnicodeLocaleType("nu"))
            assertWesternDigitsOnly("$tag 12h time", LocaleFormatters.formatTime(sampleEpochMs, ZoneOffset.UTC, use24Hour = false, locale = loc))
            assertWesternDigitsOnly("$tag 24h time", LocaleFormatters.formatTime(sampleEpochMs, ZoneOffset.UTC, use24Hour = true, locale = loc))
            assertWesternDigitsOnly("$tag dayDate", LocaleFormatters.formatDayDate(sampleEpochMs, ZoneOffset.UTC, locale = loc))
            assertWesternDigitsOnly("$tag dateTimeZone", LocaleFormatters.formatDateTimeWithZone(sampleEpochMs, ZoneOffset.UTC, use24Hour = true, locale = loc))
        }

        val ltrDur = LocaleFormatters.formatDuration(3_723_000L, isRtl = false)
        assertEquals("01:02:03", ltrDur)
        val rtlDur = LocaleFormatters.formatDuration(3_723_000L, isRtl = true)
        assertEquals("\u206601:02:03\u2069", rtlDur)
    }

    @Test
    fun configBackupCodecV4RoundTripsAll240FieldsStripsExtraEpgCredsAndDecodesLegacy23x() {
        val secretStore = InMemorySecretStore()
        val src = PlaylistSourceEntity(
            id = "src_main",
            name = "Primary Provider",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            maxConnections = 2,
        )
        secretStore.setSecrets(
            "src_main",
            SourceSecrets(
                xtreamBaseUrl = "https://xt.example.com:8443",
                xtreamUsername = "u1",
                xtreamPassword = "superSecretPassword",
            ),
        )

        val customBindings = RemoteKeyBindings(
            red = RemoteKeyAction.SLEEP_TIMER,
            green = RemoteKeyAction.START_OVER,
            yellow = RemoteKeyAction.TV_GUIDE,
            blue = RemoteKeyAction.ASPECT_RATIO,
            okLongPress = RemoteKeyAction.MINI_GUIDE,
        )
        val customCaptions = CaptionStylePrefs(
            textScalePercent = 150,
            textColorArgb = 0xFFFFFF00.toInt(),
            bgAlphaPercent = 85,
            edgeType = 2,
            offsetMs = -250L,
        )
        val settings = BackupPlaybackSettings(
            appLanguageTag = "ar",
            dvrPrePaddingMin = 2,
            dvrPostPaddingMin = 30,
            liveTimeshiftSec = 120,
            bgAudioEnabled = true,
            biometricParentalEnabled = true,
            remoteKeyBindings = customBindings,
            captionStyle = customCaptions,
        )
        val presets = listOf(
            MultiViewPresetEntity(
                id = "preset_1",
                name = "Sunday Quad",
                layoutMode = "2x2",
                channelIdsJson = """["c1","c2","c3","c4"]""",
                createdAtEpochMs = 1_750_000_000_000L,
            ),
        )
        val extraEpgs = listOf(
            ExtraEpgSourceEntity(
                id = "epg_pub",
                name = "Public XMLTV",
                epgUrl = "https://public.epg.example/guide.xml.gz",
                enabled = true,
            ),
            ExtraEpgSourceEntity(
                id = "epg_basic_auth",
                name = "Basic Auth XMLTV",
                epgUrl = "https://alice:epgBasicPass@private.epg.example/guide.xml",
                enabled = true,
            ),
            ExtraEpgSourceEntity(
                id = "epg_token_auth",
                name = "Token Auth XMLTV",
                epgUrl = "https://private.epg.example/guide.xml?token=epgTok99",
                enabled = true,
            ),
        )

        val sanitizedJson = ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = secretStore,
            favoriteIds = listOf("c1", "c2"),
            groupPrefs = emptyList(),
            channelPrefs = emptyList(),
            myTeams = emptyList(),
            settings = settings,
            includeCredentials = false,
            multiViewPresets = presets,
            extraEpgSources = extraEpgs,
        )
        assertFalse(sanitizedJson.contains("superSecretPassword"))
        assertFalse(sanitizedJson.contains("epgBasicPass"))
        assertFalse(sanitizedJson.contains("epgTok99"))
        assertFalse(ConfigBackupCodec.containsSensitiveSecrets(sanitizedJson))

        val decodedSanitized = ConfigBackupCodec.decodeJson(sanitizedJson)
        assertEquals("Dialbird", decodedSanitized.app)
        // No DISPATCHARR source: exported as v7 so older app versions can still import it.
        assertEquals(ConfigBackupCodec.PRE_DISPATCHARR_SCHEMA_VERSION, decodedSanitized.schemaVersion)
        assertFalse(decodedSanitized.includesCredentials)
        assertEquals("ar", decodedSanitized.settings.appLanguageTag)
        assertEquals(customBindings, decodedSanitized.settings.remoteKeyBindings)
        assertEquals(customCaptions, decodedSanitized.settings.captionStyle)
        assertEquals(1, decodedSanitized.multiViewPresets.size)
        assertEquals("Sunday Quad", decodedSanitized.multiViewPresets[0].name)
        assertEquals("2x2", decodedSanitized.multiViewPresets[0].layoutMode)

        val epgById = decodedSanitized.extraEpgSources.associateBy { it.id }
        assertEquals("https://public.epg.example/guide.xml.gz", epgById["epg_pub"]?.epgUrl)
        assertEquals("", epgById["epg_basic_auth"]?.epgUrl)
        assertEquals("", epgById["epg_token_auth"]?.epgUrl)

        // Full backup preserves credentialed extraEpgSources and flags sensitive secrets
        val fullJson = ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = secretStore,
            favoriteIds = listOf("c1"),
            groupPrefs = emptyList(),
            channelPrefs = emptyList(),
            myTeams = emptyList(),
            settings = settings,
            includeCredentials = true,
            multiViewPresets = presets,
            extraEpgSources = extraEpgs,
        )
        assertTrue(ConfigBackupCodec.containsSensitiveSecrets(fullJson))
        val decodedFull = ConfigBackupCodec.decodeJson(fullJson)
        val fullEpgById = decodedFull.extraEpgSources.associateBy { it.id }
        assertEquals("https://alice:epgBasicPass@private.epg.example/guide.xml", fullEpgById["epg_basic_auth"]?.epgUrl)
        assertEquals("https://private.epg.example/guide.xml?token=epgTok99", fullEpgById["epg_token_auth"]?.epgUrl)

        // Legacy 2.3.x JSON import (v3 without 2.4.0 fields) decodes cleanly
        val legacy23xJson = """
            {
              "app": "Dialbird",
              "schemaVersion": 3,
              "exportedAtEpochSec": 1740000000,
              "includesCredentials": false,
              "sources": [{"id": "s_old", "name": "Old Source", "sourceType": "M3U_PLAYLIST"}],
              "favoriteChannelIds": ["ch_legacy"],
              "settings": {
                "use24HourTime": true,
                "themeMode": "DARK_OLED"
              }
            }
        """.trimIndent()
        val decodedLegacy = ConfigBackupCodec.decodeJson(legacy23xJson)
        assertEquals(3, decodedLegacy.schemaVersion)
        assertEquals("", decodedLegacy.settings.appLanguageTag)
        assertEquals(RemoteKeyBindings(), decodedLegacy.settings.remoteKeyBindings)
        assertEquals(CaptionStylePrefs(), decodedLegacy.settings.captionStyle)
        assertTrue(decodedLegacy.multiViewPresets.isEmpty())
        assertTrue(decodedLegacy.extraEpgSources.isEmpty())
        assertTrue(decodedLegacy.settings.use24HourTime)
        assertEquals("DARK_OLED", decodedLegacy.settings.themeMode)
    }
}
