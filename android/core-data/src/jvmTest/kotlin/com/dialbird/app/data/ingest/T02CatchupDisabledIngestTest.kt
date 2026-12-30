package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.toStaging
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.sports.UserMarketPrefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okio.Buffer

/**
 * Permanent regression suite for T02-data:
 * - M3U explicit zero (`catchup-days="0"`, `tvg-rec="0"`, `timeshift="0"`) and `catchup="none"`
 *   set `catchupDisabled = true` while preserving `hasCatchup = false, catchupDays = 0, catchupType = "", catchupSource = ""`.
 * - Unspecified M3U/Xtream entries keep `catchupDisabled = false` so source fallback remains allowed.
 * - Xtream explicit `tv_archive = 0` + `tv_archive_duration = 0` sets `catchupDisabled = true` while omitted/null duration keeps `false`.
 * - `catchupDisabled` round-trips cleanly through SmartChannelMapper, Room v23 staging/live, and StartupCatalogCache.
 * - CatchupTemplateEngine and StreamUrlResolver strictly refuse disabled channels.
 */
class T02CatchupDisabledIngestTest {

    @Test
    fun m3uExplicitZeroAndNoneSetCatchupDisabledWhilePreservingExistingFields() {
        val m3uWithHeader = """
            #EXTM3U catchup="append" catchup-days="7" catchup-source="&cutv={Y}-{m}-{d}"
            #EXTINF:-1 tvg-id="c0" catchup-days="0" group-title="News",Zero Days
            https://cdn.example.com/live/0.ts
            #EXTINF:-1 tvg-id="c1" tvg-rec="0" group-title="News",Zero Rec
            https://cdn.example.com/live/1.ts
            #EXTINF:-1 tvg-id="c2" timeshift="0" group-title="News",Zero Timeshift
            https://cdn.example.com/live/2.ts
            #EXTINF:-1 tvg-id="c3" catchup="none" group-title="News",Catchup None
            https://cdn.example.com/live/3.ts
            #EXTINF:-1 tvg-id="c4" group-title="News",Inherits Header
            https://cdn.example.com/live/4.ts
            #EXTINF:-1 tvg-id="c5" catchup-days="0" catchup="append" group-title="News",Explicit Append
            https://cdn.example.com/live/5.ts
        """.trimIndent()
        val headerRows = M3uStreamParser.parse(m3uWithHeader, UrlRedactionContext(sourceId = "s1")).candidates
        assertEquals(6, headerRows.size)

        for (i in 0..3) {
            val disabled = headerRows[i]
            assertFalse(disabled.hasCatchup, "Row $i must have hasCatchup=false")
            assertEquals(0, disabled.catchupDays, "Row $i must keep catchupDays=0")
            assertEquals("", disabled.catchupType, "Row $i must keep catchupType blank")
            assertEquals("", disabled.catchupSource, "Row $i must keep catchupSource blank")
            assertTrue(disabled.catchupDisabled, "Row $i must set catchupDisabled=true")
        }
        assertTrue(headerRows[4].hasCatchup)
        assertEquals(7, headerRows[4].catchupDays)
        assertFalse(headerRows[4].catchupDisabled)

        assertTrue(headerRows[5].hasCatchup)
        assertEquals("append", headerRows[5].catchupType)
        assertFalse(headerRows[5].catchupDisabled)

        // Plain M3U without header default: unspecified keeps catchupDisabled=false, explicit 0 sets true.
        val plainM3u = """
            #EXTM3U
            #EXTINF:-1 tvg-id="u0" group-title="News",Unspecified
            https://cdn.example.com/live/u0.ts
            #EXTINF:-1 tvg-id="u1" catchup-days="0" group-title="News",Explicitly Disabled
            https://cdn.example.com/live/u1.ts
        """.trimIndent()
        val plainRows = M3uStreamParser.parse(plainM3u, UrlRedactionContext(sourceId = "s2")).candidates
        assertFalse(plainRows[0].hasCatchup)
        assertFalse(plainRows[0].catchupDisabled)
        assertFalse(plainRows[1].hasCatchup)
        assertTrue(plainRows[1].catchupDisabled)
    }

    @Test
    fun xtreamDistinguishesExplicitZeroArchiveFromOmittedOrNullDuration() {
        val json = """
            [
              {"stream_id": 101, "name": "Explicit Zero Int", "category_id": "1", "tv_archive": 0, "tv_archive_duration": 0},
              {"stream_id": 102, "name": "Explicit Zero Str", "category_id": "1", "tv_archive": "0", "tv_archive_duration": "0"},
              {"stream_id": 103, "name": "Omitted Duration", "category_id": "1", "tv_archive": 0},
              {"stream_id": 104, "name": "Null Duration", "category_id": "1", "tv_archive": 0, "tv_archive_duration": null},
              {"stream_id": 105, "name": "Enabled Archive", "category_id": "1", "tv_archive": 1, "tv_archive_duration": 7}
            ]
        """.trimIndent()
        val rows = XtreamClient.parseLiveStreams(
            source = Buffer().writeUtf8(json),
            categoriesById = mapOf("1" to "News"),
        )
        assertEquals(5, rows.size)

        assertFalse(rows[0].hasCatchup)
        assertTrue(rows[0].catchupDisabled)

        assertFalse(rows[1].hasCatchup)
        assertTrue(rows[1].catchupDisabled)

        assertFalse(rows[2].hasCatchup)
        assertFalse(rows[2].catchupDisabled)

        assertFalse(rows[3].hasCatchup)
        assertFalse(rows[3].catchupDisabled)

        assertTrue(rows[4].hasCatchup)
        assertEquals(7, rows[4].catchupDays)
        assertFalse(rows[4].catchupDisabled)
    }

    @Test
    fun mapperRoomAndStartupCatalogCacheRoundTripCatchupDisabled() = runBlocking {
        val src = PlaylistSourceEntity(
            id = "s-t02",
            name = "M3U",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val dspSrc = src.copy(id = "dsp-t02", sourceType = SourceType.DISPATCHARR.name)
        val parsed = M3uStreamParser.parse(
            """
            #EXTM3U
            #EXTINF:-1 tvg-id="d1" catchup-days="0" group-title="News",Disabled One
            https://cdn.example.com/live/d1.ts
            #EXTINF:-1 tvg-id="u1" group-title="News",Unspecified One
            https://cdn.example.com/live/u1.ts
            #EXTINF:-1 tvg-id="e1" catchup="append" catchup-days="5" catchup-source="?start={utc}" group-title="News",Enabled One
            https://cdn.example.com/live/e1.ts
            """.trimIndent(),
            UrlRedactionContext(sourceId = src.id),
        ).candidates

        val mapper = SmartChannelMapper.streamingMapper(src, 1_700_000_000L, UserMarketPrefs())
        val mapped = parsed.mapNotNull(mapper)
        assertEquals(listOf(true, false, false), mapped.map { it.catchupDisabled })
        assertEquals(listOf(false, false, true), mapped.map { it.hasCatchup })

        val dspMapped = parsed.map { SmartChannelMapper.mapDispatcharrCandidate(dspSrc, it) }
        assertEquals(listOf(true, false, false), dspMapped.map { it.catchupDisabled })

        // Room v23 staging -> live + readCatalogPage round-trip.
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(src)
            db.channelDao().insertStagingBatch(mapped.map { it.toStaging("${src.id}__staging") })
            db.channelDao().commitStagingChannels("${src.id}__staging", src.id)

            val fromDb = db.channelDao().getBySource(src.id).sortedBy { it.sortOrder }
            assertEquals(listOf(true, false, false), fromDb.map { it.catchupDisabled })

            val fromPage = db.channelDao().readCatalogPage(Long.MIN_VALUE, 100).map { it.channel }.sortedBy { it.sortOrder }
            assertEquals(listOf(true, false, false), fromPage.map { it.catchupDisabled })

            // StartupCatalogCache round-trip preserves catchupDisabled.
            val snap = StartupCatalogCache.buildSnapshot(
                sources = listOf(src),
                visibleChannels = fromDb,
                buckets = listOf("News"),
                favoriteOrderIds = emptyList(),
                recentChannelIds = emptyList(),
            )
            val encoded = StartupCatalogCache.encode(snap)
            val decoded = assertNotNull(StartupCatalogCache.decode(encoded))
            val restored = StartupCatalogCache.toChannelEntities(decoded).sortedBy { it.sortOrder }
            assertEquals(listOf(true, false, false), restored.map { it.catchupDisabled })

            // Older cached snapshots lacking catchupDisabled field default to false.
            val strippedLegacy = encoded.replace(",\"catchupDisabled\":true", "")
            val legacyDecoded = assertNotNull(StartupCatalogCache.decode(strippedLegacy))
            assertTrue(StartupCatalogCache.toChannelEntities(legacyDecoded).all { !it.catchupDisabled })
        } finally {
            db.close()
        }
    }

    @Test
    fun catchupTemplateEngineAndStreamUrlResolverRefuseDisabledChannels() {
        val nowSec = 1_796_500_000L
        val prog = EpgProgramEntity(
            sourceId = "s-t02",
            tvgIdLower = "ch1",
            startEpochSec = nowSec - 7_200L,
            endEpochSec = nowSec - 3_600L,
            title = "Past News",
        )
        val disabledChannel = ChannelEntity(
            channelId = "ch-dis",
            sourceId = "s-t02",
            streamRef = "https://cdn.example.com/live/1.ts",
            title = "Disabled",
            hasCatchup = true, // Even if a stale flag were set, catchupDisabled wins.
            catchupType = "append",
            catchupDays = 7,
            catchupSource = "?utc={utc}",
            catchupDisabled = true,
        )
        val unspecifiedChannel = ChannelEntity(
            channelId = "ch-unspec",
            sourceId = "s-t02",
            streamRef = "https://cdn.example.com/live/2.ts",
            title = "Unspecified",
            hasCatchup = false,
            catchupDisabled = false,
        )
        val enabledChannel = ChannelEntity(
            channelId = "ch-en",
            sourceId = "s-t02",
            streamRef = "https://cdn.example.com/live/3.ts",
            title = "Enabled",
            hasCatchup = true,
            catchupType = "append",
            catchupDays = 7,
            catchupSource = "?utc={utc}",
            catchupDisabled = false,
        )

        assertEquals(
            CatchupTemplateEngine.ChannelArchiveCapability.EXPLICITLY_DISABLED,
            CatchupTemplateEngine.classifyArchiveCapability(disabledChannel),
        )
        assertFalse(CatchupTemplateEngine.canUseSourceCatchupFallback(disabledChannel))
        assertFalse(CatchupTemplateEngine.isCatchupAvailable(disabledChannel, prog, nowSec))
        assertNull(
            StreamUrlResolver.resolveCatchupPlayback(
                channel = disabledChannel,
                program = prog,
                source = null,
                secrets = SourceSecrets(),
                nowEpochSec = nowSec,
            ),
        )

        assertEquals(
            CatchupTemplateEngine.ChannelArchiveCapability.UNSPECIFIED,
            CatchupTemplateEngine.classifyArchiveCapability(unspecifiedChannel),
        )
        assertTrue(CatchupTemplateEngine.canUseSourceCatchupFallback(unspecifiedChannel))
        assertFalse(CatchupTemplateEngine.isCatchupAvailable(unspecifiedChannel, prog, nowSec))

        assertEquals(
            CatchupTemplateEngine.ChannelArchiveCapability.DECLARED_SUPPORTED,
            CatchupTemplateEngine.classifyArchiveCapability(enabledChannel),
        )
        assertFalse(CatchupTemplateEngine.canUseSourceCatchupFallback(enabledChannel))
        assertTrue(CatchupTemplateEngine.isCatchupAvailable(enabledChannel, prog, nowSec))
        val resolved = StreamUrlResolver.resolveCatchupPlayback(
            channel = enabledChannel,
            program = prog,
            source = null,
            secrets = SourceSecrets(),
            nowEpochSec = nowSec,
        )
        assertNotNull(resolved)
        assertTrue("utc=${prog.startEpochSec}" in resolved.url)
    }
}
