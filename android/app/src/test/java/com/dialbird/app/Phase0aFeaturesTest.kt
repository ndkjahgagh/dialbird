package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UserAgentPresets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.XmltvFallbackTarget
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.mapping.CatalogSortPolicy
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.CountryFilterConfig
import com.dialbird.app.data.mapping.CountryFilterMode
import com.dialbird.app.data.mapping.SmartChannelMapper
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase0aFeaturesTest {

    // ==================== 1. USER-AGENT PRESETS ====================

    @Test
    fun `user agent presets expose Dialbird, TiviMate, and VLC and match custom strings cleanly`() {
        assertEquals(listOf("dialbird", "tivimate", "vlc"), UserAgentPresets.PRESETS.map { it.id })
        assertEquals(StreamUrlResolver.DEFAULT_USER_AGENT, UserAgentPresets.DIALBIRD)
        assertEquals("TiviMate/4.7.0", UserAgentPresets.TIVIMATE)
        assertEquals("VLC/3.0.20", UserAgentPresets.VLC)

        assertEquals("tivimate", UserAgentPresets.matchingPreset("  TiviMate/4.7.0 ")?.id)
        assertEquals("vlc", UserAgentPresets.matchingPreset("VLC/3.0.20")?.id)
        assertNull(UserAgentPresets.matchingPreset(""))
        assertNull(UserAgentPresets.matchingPreset("Mozilla/5.0 CustomAgent"))
    }

    // ==================== 2. NORMALIZED XMLTV FALLBACK MATCHING ====================

    @Test
    fun `normalizer strips country and quality noise without collapsing distinct channels`() {
        val espnTitle = SmartChannelMapper.normalizeEpgIdentity("|US| 4K| ESPN FHD HEVC", fallbackCountry = "US")
        assertNotNull(espnTitle)
        assertEquals("US", espnTitle!!.countryCode)
        assertEquals("espn", espnTitle.baseKey)
        assertEquals("us|espn", espnTitle.qualifiedKey)

        val espnId = SmartChannelMapper.normalizeEpgIdentity("ESPN.us")
        assertEquals(espnTitle, espnId)

        val espn2 = SmartChannelMapper.normalizeEpgIdentity("US| ESPN 2 4K")
        val espnPlus = SmartChannelMapper.normalizeEpgIdentity("US| ESPN+ FHD")
        assertNotEquals(espnTitle.baseKey, espn2?.baseKey)
        assertNotEquals(espnTitle.baseKey, espnPlus?.baseKey)
        assertEquals("espn2", espn2?.baseKey)
        assertEquals("espn plus", espnPlus?.baseKey)

        // Protected phrases and English words are not falsely stripped as country codes
        val usaNet = SmartChannelMapper.normalizeEpgIdentity("USA Network HD")
        assertEquals("usa network", usaNet?.baseKey)
        assertNull(usaNet?.countryCode)

        val thisIsUs = SmartChannelMapper.normalizeEpgIdentity("This Is Us")
        assertEquals("this is us", thisIsUs?.baseKey)

        // Pure numeric and dialbird-name synthetic IDs never enter fuzzy normalization
        assertNull(SmartChannelMapper.normalizeEpgIdentity("102"))
        assertNull(SmartChannelMapper.normalizeEpgIdentity("dialbird-name:ch_abc123"))
    }

    @Test
    fun `xmltv parser matches dropped dialbird-name and mismatched tvg-ids while preserving exact priority and avoiding collisions`() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <channel id="ESPN.us"><display-name>ESPN</display-name></channel>
              <channel id="bbc1.uk"><display-name>BBC 1</display-name></channel>
              <channel id="cnn.us"><display-name>CNN</display-name></channel>
              <channel id="cnn.uk"><display-name>CNN</display-name></channel>
              <channel id="gamma.us"><display-name>Gamma Sports</display-name></channel>
              <channel id="xml.gamma.alt"><display-name>Gamma Sports</display-name></channel>
              <channel id="foxnews.us"><display-name>Fox News</display-name></channel>
              <programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="ESPN.us"><title>SportsCenter</title></programme>
              <programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="bbc1.uk"><title>BBC News at Six</title></programme>
              <programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="cnn.us"><title>CNN US Live</title></programme>
              <programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="cnn.uk"><title>CNN UK Live</title></programme>
              <programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="gamma.us"><title>Gamma Exact</title></programme>
              <programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="xml.gamma.alt"><title>Gamma Alt Should Not Override</title></programme>
              <programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="foxnews.us"><title>The Five</title></programme>
            </tv>
        """.trimIndent()

        val targets = listOf(
            // Dropped tvg-id -> dialbird-name:ch_espn_4k + standby dialbird-name:ch_espn_fhd
            XmltvFallbackTarget(
                tvgIdLower = "dialbird-name:ch_espn_4k",
                title = "US| ESPN 4K HEVC",
                tvgName = "US| ESPN 4K",
                rawGroup = "US| SPORTS",
            ),
            XmltvFallbackTarget(
                tvgIdLower = "dialbird-name:ch_espn_fhd",
                title = "US| ESPN FHD",
                tvgName = "ESPN FHD",
                rawGroup = "US| SPORTS",
            ),
            // Mismatched tvg-id format ("bbc_one_hd.uk" vs XMLTV "bbc1.uk" + display "BBC 1")
            XmltvFallbackTarget(
                tvgIdLower = "bbc_one_hd.uk",
                rawTvgId = "bbc_one_hd.uk",
                title = "UK| BBC 1 HD",
                rawGroup = "UK| ENTERTAINMENT",
            ),
            // Ambiguous untagged CNN must NOT guess between cnn.us and cnn.uk
            XmltvFallbackTarget(
                tvgIdLower = "dialbird-name:ch_cnn_untagged",
                title = "CNN HD",
                rawGroup = "News",
            ),
            // Country-qualified CNN US & CNN UK disambiguate cleanly
            XmltvFallbackTarget(
                tvgIdLower = "dialbird-name:ch_cnn_us",
                title = "US| CNN FHD",
                rawGroup = "US| NEWS",
            ),
            XmltvFallbackTarget(
                tvgIdLower = "dialbird-name:ch_cnn_uk",
                title = "UK| CNN 4K",
                rawGroup = "UK| NEWS",
            ),
            // Exact tvg-id ("gamma.us") preserves priority over xml.gamma.alt
            XmltvFallbackTarget(
                tvgIdLower = "gamma.us",
                rawTvgId = "gamma.us",
                title = "Gamma Sports",
                rawGroup = "US| SPORTS",
            ),
            // Different channel ("Fox" must NOT match "Fox News")
            XmltvFallbackTarget(
                tvgIdLower = "dialbird-name:ch_fox",
                title = "US| FOX 4K",
                rawGroup = "US| LOCALS",
            ),
            // Wrong country ("FR| Fox News" must NOT match "foxnews.us")
            XmltvFallbackTarget(
                tvgIdLower = "dialbird-name:ch_foxnews_fr",
                title = "FR| Fox News HD",
                rawGroup = "FR| NEWS",
            ),
        )

        val collected = mutableListOf<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(xml.toByteArray(Charsets.UTF_8)),
            sourceId = "src1",
            activeTvgIdsLower = targets.map { it.tvgIdLower }.toSet(),
            windowStartEpochSec = 0L,
            windowEndEpochSec = Long.MAX_VALUE / 2,
            fallbackTargets = targets,
        ) { collected.addAll(it) }

        val byTarget = collected.groupBy({ it.tvgIdLower }, { it.title })
        assertEquals(listOf("SportsCenter"), byTarget["dialbird-name:ch_espn_4k"])
        assertEquals(listOf("SportsCenter"), byTarget["dialbird-name:ch_espn_fhd"])
        assertEquals(listOf("BBC News at Six"), byTarget["bbc_one_hd.uk"])
        assertEquals(listOf("CNN US Live"), byTarget["dialbird-name:ch_cnn_us"])
        assertEquals(listOf("CNN UK Live"), byTarget["dialbird-name:ch_cnn_uk"])
        assertEquals(listOf("Gamma Exact"), byTarget["gamma.us"])
        assertNull(byTarget["dialbird-name:ch_cnn_untagged"])
        assertNull(byTarget["dialbird-name:ch_fox"])
        assertNull(byTarget["dialbird-name:ch_foxnews_fr"])
        assertEquals(6, stats.programsKept)
    }

    @Test
    fun `xmltv parser supports normalized fallback when channel appears after programmes`() {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <programme start="20250615180000 +0000" stop="20250615190000 +0000" channel="xml.late.espn"><title>Late ESPN Show</title></programme>
              <channel id="xml.late.espn"><display-name>US: ESPN 4K</display-name></channel>
            </tv>
        """.trimIndent()

        val targets = listOf(
            XmltvFallbackTarget(
                tvgIdLower = "dialbird-name:ch_late",
                title = "US| ESPN FHD",
                rawGroup = "US| SPORTS",
            ),
        )
        val collected = mutableListOf<EpgProgramEntity>()
        val stats = XmltvStreamParser.parseAndStreamBatches(
            source = Buffer().write(xml.toByteArray(Charsets.UTF_8)),
            sourceId = "src_late",
            activeTvgIdsLower = setOf("dialbird-name:ch_late"),
            windowStartEpochSec = 0L,
            windowEndEpochSec = Long.MAX_VALUE / 2,
            fallbackTargets = targets,
        ) { collected.addAll(it) }

        assertEquals(1, stats.programsKept)
        assertEquals(listOf("Late ESPN Show"), collected.map { it.title })
        assertEquals("dialbird-name:ch_late", collected.single().tvgIdLower)
    }

    // ==================== 3. COUNTRY EXCLUDE MODE + STANDBY PROMOTION + BACKUP ====================

    @Test
    fun `country filter exclude mode hides selected countries while keeping untagged and bypass sources`() {
        assertEquals(CountryFilterMode.INCLUDE_ONLY, CountryFilterMode.fromString(null))
        assertEquals(CountryFilterMode.INCLUDE_ONLY, CountryFilterMode.fromString("unknown"))
        assertEquals(CountryFilterMode.EXCLUDE_SELECTED, CountryFilterMode.fromString("exclude_selected"))

        val usCh = ChannelEntity(channelId = "1", sourceId = "s1", streamRef = "x", title = "US| ESPN HD", rawGroup = "US| SPORTS")
        val ukCh = ChannelEntity(channelId = "2", sourceId = "s1", streamRef = "x", title = "UK| Sky Sports", rawGroup = "UK| SPORTS")
        val untaggedCh = ChannelEntity(channelId = "3", sourceId = "s1", streamRef = "x", title = "Local Stream", rawGroup = "General")
        val hdhrUk = ChannelEntity(channelId = "4", sourceId = "hdhr", streamRef = "x", title = "UK| BBC One", rawGroup = "UK| TV")
        val dspUk = ChannelEntity(channelId = "5", sourceId = "dsp", streamRef = "x", title = "UK| ITV 1", rawGroup = "UK| TV")

        val excludeUk = CountryFilterConfig(
            allowedCountries = setOf("UK"),
            includeUntagged = false, // Must be ignored in EXCLUDE_SELECTED mode!
            mode = CountryFilterMode.EXCLUDE_SELECTED,
        )

        assertTrue(CountryChannelFilter.matches(usCh, excludeUk))
        assertFalse(CountryChannelFilter.matches(ukCh, excludeUk))
        assertTrue(CountryChannelFilter.matches(untaggedCh, excludeUk))
        assertTrue(CountryChannelFilter.matches(hdhrUk, excludeUk, SourceType.HDHOMERUN.name))
        assertTrue(CountryChannelFilter.matches(dspUk, excludeUk, SourceType.DISPATCHARR.name))
    }

    @Test
    fun `catalog sort promotes eligible standby peer when visible winner is excluded by country blocklist`() {
        val ukWinner = ChannelEntity(
            channelId = "ch_uk",
            sourceId = "s1",
            streamRef = "x1",
            title = "UK| ESPN 4K",
            rawGroup = "UK| SPORTS",
            bucket = "Sports",
            canonicalKey = "lin:ESPN",
            visibility = "visible",
        )
        val ukStandby = ChannelEntity(
            channelId = "ch_uk_b",
            sourceId = "s2",
            streamRef = "x2",
            title = "UK| ESPN FHD",
            rawGroup = "UK| SPORTS",
            bucket = "Sports",
            canonicalKey = "lin:ESPN",
            visibility = "standby",
        )
        val usStandby = ChannelEntity(
            channelId = "ch_us_b",
            sourceId = "s3",
            streamRef = "x3",
            title = "US| ESPN FHD",
            rawGroup = "US| SPORTS",
            bucket = "Sports",
            canonicalKey = "lin:ESPN",
            visibility = "standby",
        )
        val frOnly = ChannelEntity(
            channelId = "ch_fr",
            sourceId = "s1",
            streamRef = "x4",
            title = "FR| Canal+",
            rawGroup = "FR| SPORTS",
            bucket = "Sports",
            canonicalKey = "lin:CANAL PLUS",
            visibility = "visible",
        )

        val (visible, _) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = listOf(ukWinner, ukStandby, usStandby, frOnly),
            hiddenGroups = emptySet(),
            groupPrefs = emptyMap(),
            channelPrefs = emptyMap(),
            countryFilter = CountryFilterConfig(
                allowedCountries = setOf("UK", "FR"),
                includeUntagged = false,
                mode = CountryFilterMode.EXCLUDE_SELECTED,
            ),
            sourcePriorityById = emptyMap(),
        )
        assertEquals(listOf("ch_us_b"), visible.map { it.channelId })
    }

    @Test
    fun `backup codec round-trips countryFilterMode and defaults older backups to INCLUDE_ONLY`() {
        val src = PlaylistSourceEntity(
            id = "src1",
            name = "M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
        val secrets = InMemorySecretStore()
        val settings = BackupPlaybackSettings(
            allowedCountries = listOf("UK", "FR"),
            countryFilterIncludeUntagged = false,
            countryFilterMode = CountryFilterMode.EXCLUDE_SELECTED.name,
        )
        val exported = ConfigBackupCodec.exportJson(
            sources = listOf(src),
            secretProvider = secrets,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = emptyList(),
            myTeams = emptyList(),
            settings = settings,
            includeCredentials = false,
        )
        val decoded = ConfigBackupCodec.decodeJson(exported)
        assertEquals(listOf("UK", "FR"), decoded.settings.allowedCountries)
        assertFalse(decoded.settings.countryFilterIncludeUntagged)
        assertEquals(CountryFilterMode.EXCLUDE_SELECTED.name, decoded.settings.countryFilterMode)

        // Older v7 backup JSON without countryFilterMode decodes cleanly as INCLUDE_ONLY
        val legacyV7Json = """{"app":"Dialbird","schemaVersion":7,"exportedAtEpochSec":1700000000,"includesCredentials":false,"sources":[],"favoriteChannelIds":[],"settings":{"allowedCountries":["US"],"countryFilterIncludeUntagged":true}}"""
        val decodedLegacy = ConfigBackupCodec.decodeJson(legacyV7Json)
        assertEquals(listOf("US"), decodedLegacy.settings.allowedCountries)
        assertEquals(CountryFilterMode.INCLUDE_ONLY.name, decodedLegacy.settings.countryFilterMode)
    }
}
