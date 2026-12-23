package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.DispatcharrClient
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrIngest
import com.dialbird.app.data.ingest.DispatcharrUrls
import com.dialbird.app.data.ingest.fromSecrets
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.XmltvStreamParser
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Live smoke test against a real Dispatcharr server. Skipped unless DIALBIRD_DISPATCHARR_URL is set
 * (system property or environment variable); optional DIALBIRD_DISPATCHARR_PROFILE / _USER / _PASS.
 * Assertion messages report counts only: never names, URLs or IPs.
 */
class DispatcharrLiveSmokeTest {
    private fun setting(name: String): String =
        (System.getProperty(name) ?: System.getenv(name)).orEmpty().trim()

    @After
    fun tearDown() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
    }

    private data class Expected(val chno: String, val name: String, val group: String)

    /** Minimal independent M3U reader (EXTINF attributes + display name after the last unquoted comma). */
    private fun expectedEntries(text: String): List<Expected> {
        val out = ArrayList<Expected>()
        var pending: Expected? = null
        val attrRe = Regex("""([A-Za-z0-9_-]+)="([^"]*)"""")
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                var inQuote = false
                var comma = -1
                for ((i, ch) in line.withIndex()) {
                    if (ch == '"') inQuote = !inQuote
                    if (ch == ',' && !inQuote) comma = i
                }
                val attrs = attrRe.findAll(if (comma >= 0) line.substring(0, comma) else line)
                    .associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                val name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                pending = Expected(attrs["tvg-chno"].orEmpty(), name.ifBlank { attrs["tvg-name"].orEmpty() }, attrs["group-title"].orEmpty())
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                pending?.let(out::add)
                pending = null
            }
        }
        return out
    }

    @Test
    fun liveServerRoundTrip() {
        val rawUrl = setting("DIALBIRD_DISPATCHARR_URL")
        assumeTrue("DIALBIRD_DISPATCHARR_URL not set", rawUrl.isNotBlank())
        val profile = setting("DIALBIRD_DISPATCHARR_PROFILE")
        val user = setting("DIALBIRD_DISPATCHARR_USER")
        val pass = setting("DIALBIRD_DISPATCHARR_PASS")

        val normalized = DispatcharrUrls.normalizeBaseUrl(rawUrl)
        assertNotNull("base URL did not normalize", normalized)
        val secrets = SourceSecrets(
            dispatcharrUrl = normalized!!.baseUrl,
            dispatcharrProfile = profile,
            xtreamUsername = user,
            xtreamPassword = pass,
        )
        StreamUrlResolver.updateActiveConfiguredSecrets(listOf(secrets))
        val http = IptvHttpClient()
        val client = DispatcharrClient(http)
        val probe = runBlocking { client.probeAsync(rawUrl, profile, user, pass) }
        assertTrue("probe failed: ${probe.error}", probe.ok)

        val cfg = DispatcharrConfig.fromSecrets(secrets)!!
        val bytes = runBlocking { client.fetchPlaylistBytesAsync(cfg) }
        val expected = expectedEntries(String(bytes, Charsets.UTF_8))
        val lan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(com.dialbird.app.data.db.SourceType.DISPATCHARR, secrets)

        val source = PlaylistSourceEntity(
            id = "live-dsp",
            name = "live",
            sourceType = "DISPATCHARR",
            classificationMode = "CURATED_PASSTHROUGH",
            includeUnmatchedGroups = true,
        )
        val rows = ArrayList<com.dialbird.app.data.db.ChannelEntity>()
        val stats = DispatcharrIngest.parsePlaylist(
            Buffer().write(bytes),
            cfg,
            UrlRedactionContext(source.id, xtreamUsername = user, xtreamPassword = pass),
            allowPrivateLan = lan,
        ) { rows.add(SmartChannelMapper.mapDispatcharrCandidate(source, it)) }

        assertEquals("foreign-origin entries skipped: ${stats.skippedForeignOrigin}", 0, stats.skippedForeignOrigin)
        assertEquals("channel count", expected.size, rows.size)
        var titleMismatches = 0
        var groupMismatches = 0
        var numberMismatches = 0
        for ((i, row) in rows.withIndex()) {
            val exp = expected[i]
            if (row.title != SmartChannelMapper.sanitizeMetadataField(exp.name).ifBlank { row.title }) titleMismatches++
            if (row.bucket != SmartChannelMapper.sanitizeMetadataField(exp.group).ifBlank { "Uncategorized" }) groupMismatches++
            if (row.channelNumber != DispatcharrIngest.parseChannelNumber(exp.chno)) numberMismatches++
        }
        assertEquals("title mismatches", 0, titleMismatches)
        assertEquals("group mismatches", 0, groupMismatches)
        assertEquals("number mismatches", 0, numberMismatches)

        val now = System.currentTimeMillis() / 1000L
        val active = rows.map { it.tvgIdLower }.filter { !it.startsWith("dialbird-name:") }.toSet()
        val programmesByChannel = HashMap<String, Int>()
        val req = Request.Builder().url(DispatcharrUrls.epgUrl(cfg))
            .tag(IptvHttpClient.OriginZonePolicy::class.java, IptvHttpClient.OriginZonePolicy(allowPrivateLan = lan, lanOnly = lan))
            .build()
        http.client.newCall(req).execute().use { resp ->
            assertTrue("EPG HTTP ${resp.code}", resp.isSuccessful)
            XmltvStreamParser.parseAndStreamBatches(
                source = resp.body!!.source(),
                sourceId = source.id,
                activeTvgIdsLower = active,
                windowStartEpochSec = now - 14 * 3600,
                windowEndEpochSec = now + 62 * 3600,
            ) { batch -> batch.forEach { programmesByChannel.merge(it.tvgIdLower, 1, Int::plus) } }
        }
        val total = programmesByChannel.values.sum()
        assertTrue("no programmes mapped", total > 0)
        val covered = active.count { (programmesByChannel[it] ?: 0) > 0 }
        assertTrue("guide coverage $covered of ${active.size}", active.isEmpty() || covered * 2 >= active.size)
        // Counts only (never names, URLs or IPs).
        println(
            "DispatcharrLiveSmoke: channels=${rows.size} groups=${rows.map { it.bucket }.distinct().size} " +
                "numbered=${rows.count { it.channelNumber != null }} programmes=$total channelsWithGuide=$covered/${active.size}",
        )
    }
}
