package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlRedactionContext
import com.dialbird.app.data.mapping.MappedChannelCandidate
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.InputStream
import java.security.MessageDigest

/** Pure Dispatcharr playlist ingest helpers (no Android, no network). */
object DispatcharrIngest {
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
    fun parsePlaylist(
        stream: InputStream,
        cfg: DispatcharrConfig,
        redactionCtx: UrlRedactionContext,
        allowPrivateLan: Boolean,
        maxEntries: Int = M3uStreamParser.DEFAULT_MAX_ENTRIES,
        onCandidate: (MappedChannelCandidate) -> Unit,
    ): Stats {
        val lanPin = if (allowPrivateLan) DispatcharrUrls.originPin(cfg) else null
        var skippedForeign = 0
        // XC mode: xmltv.php ids differ from get.php tvg-ids for decimal/unnumbered channels (see remapXcEpgChannelIds),
        // which needs the whole lineup, so candidates are buffered (bounded by maxEntries).
        val xcBuffer: ArrayList<MappedChannelCandidate>? = if (cfg.usesXcAuth) ArrayList() else null
        val stats = M3uStreamParser.parseStreaming(
            rawStream = stream,
            redactionCtx = redactionCtx,
            maxEntries = maxEntries,
            includeSportsReplayVod = false,
            allowPrivateLan = allowPrivateLan,
            logoSanitizer = { StreamUrlResolver.sanitizeSourceScopedLogoUrl(it, lanPin) },
            channelNumberParser = ::parseChannelNumber,
            acceptStreamUrl = { url ->
                val ok = url.toHttpUrlOrNull()?.let { DispatcharrUrls.isSameOrigin(cfg, it) } == true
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
        xcBuffer?.let { buffered -> remapXcEpgChannelIds(buffered).forEach(onCandidate) }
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
     * XC mode only. Dispatcharr's get.php writes tvg-id = the formatted channel number ("205.1"), or the internal
     * channel id when the channel has no number, but xmltv.php for an XC user (apps/output/epg.py) writes ids
     * from a collision-free integer map: integer numbers keep their value; decimal and unnumbered channels are
     * deferred (in lineup order) and take int(number) (or 1 when unnumbered), bumped up to the next unused
     * integer. This re-derives that map so those channels match their guide. Integer channels and any tvg-id
     * that is not the default number-based id are left unchanged. Order is preserved.
     */
    internal fun remapXcEpgChannelIds(cands: List<MappedChannelCandidate>): List<MappedChannelCandidate> {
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
        val md = MessageDigest.getInstance("SHA-256")
        md.update(DispatcharrUrls.fingerprintScope(cfg).toByteArray(Charsets.UTF_8))
        md.update(0.toByte())
        md.update(playlistBytes)
        val digest = md.digest()
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return "dsp1:" + String(out)
    }
}
