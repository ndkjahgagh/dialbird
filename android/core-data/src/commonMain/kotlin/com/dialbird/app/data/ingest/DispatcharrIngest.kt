package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.MappedChannelCandidate
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okio.BufferedSource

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
    private val HEX = "0123456789abcdef".toCharArray()

    /** "102" -> 102; "102.5" -> 102 (Int column; decimal part dropped); non-numeric / < 1 -> null. */
    fun parseChannelNumber(raw: String?): Int? {
        val t = raw?.trim().orEmpty()
        if (t.isEmpty() || t.length > 16 || !CHANNEL_NUMBER_RE.matches(t)) return null
        return t.substringBefore('.').toIntOrNull()?.takeIf { it >= 1 }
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
        val lanPin = if (allowPrivateLan) DispatcharrUrls.originPin(cfg) else null
        var skippedForeign = 0
        val xcBuffer: ArrayList<MappedChannelCandidate>? = if (cfg.usesXcAuth) ArrayList() else null
        val stats = M3uStreamParser.parseStreamingAsync(
            source = source,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = false,
            allowPrivateLan = allowPrivateLan,
            logoSanitizer = { StreamUrlResolver.sanitizeSourceScopedLogoUrl(it, lanPin) },
            channelNumberParser = ::parseChannelNumber,
            acceptStreamUrl = { url ->
                val ok = url.toParsedHttpUrlOrNull()?.let { DispatcharrUrls.isSameOrigin(cfg, it) } == true
                if (!ok) skippedForeign++
                ok
            },
            rewriteStreamUrl = { url -> DispatcharrUrls.upgradeToBaseScheme(cfg, url) },
            detectVodEntries = false,
        ) { cand ->
            val key = DispatcharrUrls.channelKeyFromStreamUrl(cand.streamRef) ?: cand.streamRef
            val keyed = cand.copy(identityKey = "dsp:$key")
            if (xcBuffer != null) xcBuffer.add(keyed) else onCandidate(keyed)
        }
        if (xcBuffer != null) {
            val remapped = remapXcEpgChannelIds(xcBuffer)
            for (cand in remapped) onCandidate(cand)
        }
        return Stats(
            parsedCount = stats.parsedCount,
            skippedForeignOrigin = skippedForeign,
            skippedInsecureEntries = stats.insecureLiveEntries,
            truncated = stats.truncated,
            validHeader = stats.validHeader,
        )
    }

    fun parsePlaylist(
        source: BufferedSource,
        cfg: DispatcharrConfig,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onCandidate: (MappedChannelCandidate) -> Unit,
    ): Stats {
        val lanPin = if (allowPrivateLan) DispatcharrUrls.originPin(cfg) else null
        var skippedForeign = 0
        val xcBuffer: ArrayList<MappedChannelCandidate>? = if (cfg.usesXcAuth) ArrayList() else null
        val stats = M3uStreamParser.parseStreaming(
            source = source,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = false,
            allowPrivateLan = allowPrivateLan,
            logoSanitizer = { StreamUrlResolver.sanitizeSourceScopedLogoUrl(it, lanPin) },
            channelNumberParser = ::parseChannelNumber,
            acceptStreamUrl = { url ->
                val ok = url.toParsedHttpUrlOrNull()?.let { DispatcharrUrls.isSameOrigin(cfg, it) } == true
                if (!ok) skippedForeign++
                ok
            },
            rewriteStreamUrl = { url -> DispatcharrUrls.upgradeToBaseScheme(cfg, url) },
            detectVodEntries = false,
        ) { cand ->
            val key = DispatcharrUrls.channelKeyFromStreamUrl(cand.streamRef) ?: cand.streamRef
            val keyed = cand.copy(identityKey = "dsp:$key")
            if (xcBuffer != null) xcBuffer.add(keyed) else onCandidate(keyed)
        }
        if (xcBuffer != null) {
            val remapped = remapXcEpgChannelIds(xcBuffer)
            for (cand in remapped) onCandidate(cand)
        }
        return Stats(
            parsedCount = stats.parsedCount,
            skippedForeignOrigin = skippedForeign,
            skippedInsecureEntries = stats.insecureLiveEntries,
            truncated = stats.truncated,
            validHeader = stats.validHeader,
        )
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
        val combined = ByteArray(prefix.size + 1 + playlistBytes.size)
        prefix.copyInto(combined, destinationOffset = 0)
        combined[prefix.size] = 0
        playlistBytes.copyInto(combined, destinationOffset = prefix.size + 1)
        val digest = PlatformCrypto.sha256(combined)
        val hex = buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
        return "dsp1:$hex"
    }
}
