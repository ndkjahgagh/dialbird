package com.dialbird.app

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.ingest.M3uStreamParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * T02 regression tests converted from the `DialbirdReviewArchive` fixture:
 * a channel that explicitly sets `catchup-days="0"` (`catchupDisabled = true`) must NEVER inherit
 * synthetic archive capability from an archive-capable sibling channel on the same source,
 * while an unspecified sibling (`catchupDisabled = false`) continues to support synthetic catch-up.
 */
class T02ArchiveDisabledInheritanceTest {
    @Test
    fun explicitCatchupDaysZeroNeverInheritsSiblingArchiveCapabilityWhileUnspecifiedSiblingStillWorks() =
        runIsolatedStoreTest { store, _, _, _, _, _ ->
            val m3u = """
                #EXTM3U catchup="append" catchup-days="7" catchup-source="&cutv={Y}-{m}-{d}"
                #EXTINF:-1 tvg-id="ch0" catchup-days="0" group-title="News",Disabled
                https://example.com/live/0.ts
                #EXTINF:-1 tvg-id="ch1" group-title="News",Enabled
                https://example.com/live/1.ts
            """.trimIndent()
            val entries = M3uStreamParser.parse(
                text = m3u,
                redactionCtx = UrlRedactionContext(sourceId = "s1"),
                includeSportsReplayVod = false,
            ).candidates
            assertEquals(listOf(false, true), entries.map { it.hasCatchup })
            assertEquals(listOf(true, false), entries.map { it.catchupDisabled })

            val disabledCh = ChannelEntity(
                channelId = entries[0].tvgId,
                sourceId = "s1",
                title = entries[0].title,
                streamRef = entries[0].streamRef,
                hasCatchup = entries[0].hasCatchup,
                catchupDisabled = entries[0].catchupDisabled,
                catchupType = entries[0].catchupType,
                catchupDays = entries[0].catchupDays,
                catchupSource = entries[0].catchupSource,
            )
            val enabledSibling = ChannelEntity(
                channelId = entries[1].tvgId,
                sourceId = "s1",
                title = entries[1].title,
                streamRef = entries[1].streamRef,
                hasCatchup = entries[1].hasCatchup,
                catchupDisabled = entries[1].catchupDisabled,
                catchupType = entries[1].catchupType,
                catchupDays = entries[1].catchupDays,
                catchupSource = entries[1].catchupSource,
            )
            // Unspecified Xtream sibling (no catchup tags on channel, catchupDisabled=false).
            val unspecifiedXtreamSibling = ChannelEntity(
                channelId = "ch2",
                sourceId = "s1",
                title = "Unspecified",
                streamRef = "https://example.com/live/2.ts",
                hasCatchup = false,
                catchupDisabled = false,
            )
            val src = PlaylistSourceEntity(
                id = "s1",
                name = "Archive",
                sourceType = "M3U_PLAYLIST",
                classificationMode = "CURATED_PASSTHROUGH",
                enabled = true,
            )
            val now = 1_796_500_000L
            val progDisabled = EpgProgramEntity(
                sourceId = "s1",
                tvgIdLower = "ch0",
                startEpochSec = now - 7_200L,
                endEpochSec = now - 3_600L,
                title = "Earlier",
            )
            val progUnspecified = EpgProgramEntity(
                sourceId = "s1",
                tvgIdLower = "ch2",
                startEpochSec = now - 7_200L,
                endEpochSec = now - 3_600L,
                title = "Earlier Unspecified",
            )

            // Both solo and with an enabled archive sibling on the same source, explicit catchup-days="0" stays disabled.
            for (channels in listOf(listOf(disabledCh), listOf(disabledCh, enabledSibling, unspecifiedXtreamSibling))) {
                store.uiStateAccess.update {
                    it.copy(
                        sources = listOf(src),
                        allEnabledChannels = channels,
                        visibleChannels = channels,
                    )
                }
                assertFalse(
                    store.isChannelOrSourceCatchupCapable(disabledCh),
                    "Explicit catchup-days=0 channel must stay ineligible even when sibling count=${channels.size}",
                )
                assertNull(
                    store.resolveCatchupWithSyntheticFallbackAtDnsIndex(disabledCh, progDisabled, src, SourceSecrets(), now),
                    "Explicit catchup-days=0 channel must never resolve synthetic catchup",
                )
            }

            // Preserve existing invariant: an unspecified sibling (catchupDisabled=false) still supports synthetic fallback.
            assertTrue(store.isChannelOrSourceCatchupCapable(unspecifiedXtreamSibling))
            assertNotNull(
                store.resolveCatchupWithSyntheticFallbackAtDnsIndex(
                    unspecifiedXtreamSibling,
                    progUnspecified,
                    src,
                    SourceSecrets(),
                    now,
                ),
            )
        }
}
