package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okio.Buffer
import okio.BufferedSource
import okio.HashingSink
import okio.blackholeSink
import okio.use

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect open class DispatcharrIngestBase()

/** Pure Dispatcharr playlist ingest helpers (no Android, no network). */
object DispatcharrIngest : DispatcharrIngestBase() {
    data class Stats(
        val parsedCount: Int,
        val skippedForeignOrigin: Int,
        val skippedInsecureEntries: Int,
        val truncated: Boolean,
        val validHeader: Boolean,
    ) {
        val isGenuinelyEmptyValidExport: Boolean
            get() = validHeader && parsedCount == 0 && skippedForeignOrigin == 0 && skippedInsecureEntries == 0 && !truncated
    }

    private val CHANNEL_NUMBER_RE = Regex("""^\d+(\.\d+)?$""")

    /** "102" -> 102; "102.5" -> 102 (Int column; decimal part dropped); non-numeric / < 1 -> null. */
    fun parseChannelNumber(raw: String?): Int? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty() || t.length > 16 || !CHANNEL_NUMBER_RE.matches(t)) return null
        return t.substringBefore('.').toIntOrNull()?.takeIf { it >= 1 }
    }

    private class PlaylistParseContext(
        private val cfg: DispatcharrConfig,
        allowPrivateLan: Boolean,
    ) {
        val lanPin: LanArtworkOriginPolicy.Pin? = if (allowPrivateLan) DispatcharrUrls.originPin(cfg) else null
        var skippedForeign: Int = 0
            private set
        val xcBuffer: ArrayList<MappedChannelCandidate>? = if (cfg.usesXcAuth) ArrayList() else null

        fun sanitizeLogo(raw: String?): String = StreamUrlResolver.sanitizeSourceScopedLogoUrl(raw, lanPin)

        fun acceptStreamUrl(url: String): Boolean {
            val ok = url.toParsedHttpUrlOrNull()?.let { DispatcharrUrls.isSameOrigin(cfg, it) } == true
            if (!ok) skippedForeign++
            return ok
        }

        fun rewriteStreamUrl(url: String): String = DispatcharrUrls.upgradeToBaseScheme(cfg, url)

        fun withDispatcharrIdentity(cand: MappedChannelCandidate): MappedChannelCandidate {
            val key = DispatcharrUrls.channelKeyFromStreamUrl(cand.streamRef) ?: cand.streamRef
            return cand.copy(identityKey = "dsp:$key")
        }

        fun toStats(stats: M3uStreamStats): Stats = Stats(
            parsedCount = stats.parsedCount,
            skippedForeignOrigin = skippedForeign,
            skippedInsecureEntries = stats.insecureLiveEntries,
            truncated = stats.truncated,
            validHeader = stats.validHeader,
        )
    }

    /**
     * Streams Dispatcharr's M3U output into [onCandidate] without any smart rewriting. Only streams on the
     * Dispatcharr origin (host + port key) are accepted; private-LAN logos are kept only on that origin.
     * Each candidate's identityKey is "dsp:<channel uuid | xc:id>" so channel ids stay stable across syncs.
     */
    suspend fun parsePlaylistAsync(
        source: BufferedSource,
        cfg: DispatcharrConfig,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onCandidate: suspend (MappedChannelCandidate) -> Unit,
    ): Stats {
        val ctx = PlaylistParseContext(cfg, allowPrivateLan)
        val stats = M3uStreamParser.parseStreamingAsync(
            source = source,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = false,
            allowPrivateLan = allowPrivateLan,
            logoSanitizer = ctx::sanitizeLogo,
            channelNumberParser = ::parseChannelNumber,
            acceptStreamUrl = ctx::acceptStreamUrl,
            rewriteStreamUrl = ctx::rewriteStreamUrl,
            detectVodEntries = false,
        ) { cand ->
            val keyed = ctx.withDispatcharrIdentity(cand)
            if (ctx.xcBuffer != null) ctx.xcBuffer.add(keyed) else onCandidate(keyed)
        }
        if (ctx.xcBuffer != null) {
            for (cand in remapXcEpgChannelIds(ctx.xcBuffer)) onCandidate(cand)
        }
        return ctx.toStats(stats)
    }

    fun parsePlaylist(
        source: BufferedSource,
        cfg: DispatcharrConfig,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onCandidate: (MappedChannelCandidate) -> Unit,
    ): Stats {
        val ctx = PlaylistParseContext(cfg, allowPrivateLan)
        val stats = M3uStreamParser.parseStreaming(
            source = source,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = false,
            allowPrivateLan = allowPrivateLan,
            logoSanitizer = ctx::sanitizeLogo,
            channelNumberParser = ::parseChannelNumber,
            acceptStreamUrl = ctx::acceptStreamUrl,
            rewriteStreamUrl = ctx::rewriteStreamUrl,
            detectVodEntries = false,
        ) { cand ->
            val keyed = ctx.withDispatcharrIdentity(cand)
            if (ctx.xcBuffer != null) ctx.xcBuffer.add(keyed) else onCandidate(keyed)
        }
        if (ctx.xcBuffer != null) {
            for (cand in remapXcEpgChannelIds(ctx.xcBuffer)) onCandidate(cand)
        }
        return ctx.toStats(stats)
    }

    private val INT_ID_RE = Regex("""^\d{1,9}$""")
    private val DECIMAL_ID_RE = Regex("""^(\d{1,9})\.\d+$""")

    /**
     * XC mode only. Re-derives xmltv.php integer channel id mapping for decimal/unnumbered channels.
     */
    fun remapXcEpgChannelIds(cands: List<MappedChannelCandidate>): List<MappedChannelCandidate> {
        val used = HashSet<Int>()
        val deferred = ArrayList<Pair<Int, Int?>>() // (index, int part or null for unnumbered)
        cands.forEachIndexed { i, c ->
            val id = c.tvgId.trim()
            val num = c.channelNumber
            when {
                num != null && INT_ID_RE.matches(id) && id.toIntOrNull() == num -> used.add(num)
                num != null && DECIMAL_ID_RE.matchEntire(id)?.groupValues?.get(1)?.toIntOrNull() == num -> deferred.add(i to num)
                num == null && INT_ID_RE.matches(id) -> deferred.add(i to null)
            }
        }
        if (deferred.isEmpty()) return cands
        val out = cands.toMutableList()
        var nextUnnumberedCursor = 1
        val nextDecimalCursorByFloor = HashMap<Int, Int>()
        for (idx in deferred.indices) {
            if (idx and 255 == 255) {
                SyncRequests.checkActive()
            }
            val (itemIndex, start) = deferred[idx]
            var candidate = if (start == null) {
                nextUnnumberedCursor
            } else {
                maxOf(start, nextDecimalCursorByFloor[start] ?: start)
            }
            while (candidate in used) candidate++
            used.add(candidate)
            if (start == null) {
                nextUnnumberedCursor = candidate + 1
            } else {
                nextDecimalCursorByFloor[start] = candidate + 1
            }
            out[itemIndex] = out[itemIndex].copy(tvgId = candidate.toString())
        }
        return out
    }

    /** "dsp1:" + sha256hex(fingerprintScope + '\u0000' + bytes). */
    fun fingerprint(cfg: DispatcharrConfig, playlistBytes: ByteArray): String {
        val prefix = DispatcharrUrls.fingerprintScope(cfg).encodeToByteArray()
        val hashingSink = HashingSink.sha256(blackholeSink())
        val buf = Buffer()
        hashingSink.use { sink ->
            buf.write(prefix)
            buf.writeByte(0)
            sink.write(buf, buf.size)
            var offset = 0
            while (offset < playlistBytes.size) {
                val chunk = minOf(65_536, playlistBytes.size - offset)
                buf.write(playlistBytes, offset, chunk)
                sink.write(buf, buf.size)
                offset += chunk
            }
        }
        return "dsp1:${hashingSink.hash.hex()}"
    }
}
