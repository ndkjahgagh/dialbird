package com.dialbird.app.data.config

import com.dialbird.app.data.BoundedLruCache
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.datetime.FixedOffsetTimeZone
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.UtcOffset
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Catch-up template expansion, timezone resolution, and O(1) feed-indexed programme catchup-id
 * & channel time-offset registry extracted from [StreamUrlResolver] (`P1-47`, `P2-22`, `P2-31`, `P3-1`).
 */
object CatchupTemplateEngine {
    private val CATCHUP_PLACEHOLDER_RE = Regex(
        """\$?\{(utc|start|timestamp|utcend|end|lutc|now|offset|duration|duration_minutes|catchup-id)(?::([^}]+))?\}""",
        RegexOption.IGNORE_CASE,
    )
    private val HOUR_COLON_MIN_RE = Regex("""^([+-])?(\d{1,2}):(\d{2})$""")
    private val NUMERIC_TZ_RE = Regex("""^(?:UTC|GMT)?\s*([+-])\s*(\d{1,2})(?::?(\d{2}))?$""", RegexOption.IGNORE_CASE)
    private val SAFE_CATCHUP_ID_RE = Regex("""^[A-Za-z0-9_.\-:]+$""")

    private val CATCHUP_ID_PLACEHOLDER_RE = Regex("""\$?\{catchup-id(?::[^}]*)?\}""", RegexOption.IGNORE_CASE)

    private const val MAX_IDS_PER_FEED_BUCKET = 30_000
    private const val MAX_FEED_BUCKETS = 16

    const val PREF_XTREAM_TIMESHIFT_FORMATS_JSON = "xtream_timeshift_formats_json"
    const val DEFAULT_XTREAM_TIMESHIFT_FORMAT = "yyyy-MM-dd:HH-mm"
    private const val PHP_TIMESHIFT_PREFIX = "php|"
    val XTREAM_TIMESHIFT_FORMAT_CANDIDATES: List<String> = listOf(
        DEFAULT_XTREAM_TIMESHIFT_FORMAT,
        "yyyy-MM-dd-HH-mm",
        "yyyy-MM-dd_HH-mm",
        "yyyy-MM-dd'T'HH:mm",
        PHP_TIMESHIFT_PREFIX + DEFAULT_XTREAM_TIMESHIFT_FORMAT,
    )

    private val timeshiftPrefJson = Json { ignoreUnknownKeys = true }
    private val timeshiftFormatLock = SynchronizedObject()
    private val xtreamTimeshiftFormats = BoundedLruCache<String, String>(16, 128)

    fun isXtreamTimeshiftUrl(url: String): Boolean =
        url.contains("/timeshift/", ignoreCase = true) || url.contains("/timeshift.php", ignoreCase = true)

    /** [user] and [pass] are already percent-encoded for a path. [query] holds any extra parameters. */
    internal fun xtreamTimeshiftUrl(
        base: String,
        user: String,
        pass: String,
        streamId: String,
        startSec: Long,
        durationMin: Long,
        tz: TimeZone,
        format: String,
        query: String = "",
    ): String {
        val start = formatCatchupTimestamp(startSec, format.removePrefix(PHP_TIMESHIFT_PREFIX), tz)
        if (!format.startsWith(PHP_TIMESHIFT_PREFIX)) {
            return appendUrlSuffix("$base/timeshift/$user/$pass/$durationMin/$start/$streamId.ts", query)
        }
        fun param(value: String) = value.replace("&", "%26").replace("+", "%2B")
        return appendUrlSuffix(
            "$base/streaming/timeshift.php?username=${param(user)}&password=${param(pass)}" +
                "&stream=$streamId&start=$start&duration=$durationMin",
            query,
        )
    }

    fun getXtreamTimeshiftFormat(sourceId: String): String {
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty()) return DEFAULT_XTREAM_TIMESHIFT_FORMAT
        return synchronized(timeshiftFormatLock) {
            xtreamTimeshiftFormats[cleanId]?.takeIf { it in XTREAM_TIMESHIFT_FORMAT_CANDIDATES }
                ?: DEFAULT_XTREAM_TIMESHIFT_FORMAT
        }
    }

    fun setXtreamTimeshiftFormat(sourceId: String, pattern: String, prefs: PreferencesStore? = null) {
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty() || pattern !in XTREAM_TIMESHIFT_FORMAT_CANDIDATES) return
        val snapshot = synchronized(timeshiftFormatLock) {
            if (pattern == DEFAULT_XTREAM_TIMESHIFT_FORMAT) {
                xtreamTimeshiftFormats.remove(cleanId)
            } else {
                xtreamTimeshiftFormats[cleanId] = pattern
            }
            xtreamTimeshiftFormats.entriesSnapshot().toMap()
        }
        persistXtreamTimeshiftFormats(snapshot, prefs)
    }

    fun removeXtreamTimeshiftFormat(sourceId: String, prefs: PreferencesStore? = null) {
        removeXtreamTimeshiftFormat(sourceId) { encoded ->
            if (prefs != null) {
                runCatching {
                    prefs.edit(commit = false) {
                        if (encoded == null) remove(PREF_XTREAM_TIMESHIFT_FORMATS_JSON)
                        else putString(PREF_XTREAM_TIMESHIFT_FORMATS_JSON, encoded)
                    }
                }
            }
        }
    }

    fun removeXtreamTimeshiftFormat(sourceId: String, persistJson: (String?) -> Unit) {
        val cleanId = sourceId.trim()
        if (cleanId.isEmpty()) return
        val (removed, snapshot) = synchronized(timeshiftFormatLock) {
            val had = xtreamTimeshiftFormats.remove(cleanId) != null
            had to xtreamTimeshiftFormats.entriesSnapshot().toMap()
        }
        if (removed) {
            persistJson(if (snapshot.isEmpty()) null else timeshiftPrefJson.encodeToString(snapshot))
        }
    }

    fun hydrateXtreamTimeshiftFormats(prefs: PreferencesStore) {
        val raw = runCatching {
            prefs.getString(PREF_XTREAM_TIMESHIFT_FORMATS_JSON, null)
        }.getOrNull()?.takeIf { it.isNotBlank() }
        val decoded = raw?.let {
            runCatching { timeshiftPrefJson.decodeFromString<Map<String, String>>(it) }.getOrNull()
        }.orEmpty()
        synchronized(timeshiftFormatLock) {
            xtreamTimeshiftFormats.clear()
            for ((srcId, fmt) in decoded) {
                if (srcId.isNotBlank() && fmt in XTREAM_TIMESHIFT_FORMAT_CANDIDATES && fmt != DEFAULT_XTREAM_TIMESHIFT_FORMAT) {
                    xtreamTimeshiftFormats[srcId.trim()] = fmt
                }
            }
        }
    }

    fun nextCandidateXtreamTimeshiftFormat(currentFormat: String, triedFormats: Set<String>): String? =
        XTREAM_TIMESHIFT_FORMAT_CANDIDATES.firstOrNull { it != currentFormat && it !in triedFormats }

    private fun persistXtreamTimeshiftFormats(snapshot: Map<String, String>, prefs: PreferencesStore?) {
        if (prefs == null) return
        runCatching {
            prefs.edit(commit = false) {
                if (snapshot.isEmpty()) {
                    remove(PREF_XTREAM_TIMESHIFT_FORMATS_JSON)
                } else {
                    putString(PREF_XTREAM_TIMESHIFT_FORMATS_JSON, timeshiftPrefJson.encodeToString(snapshot))
                }
            }
        }
    }

    fun requiresCatchupId(template: String): Boolean =
        template.isNotBlank() && CATCHUP_ID_PLACEHOLDER_RE.containsMatchIn(template)

    private val catchupMetaLock = SynchronizedObject()
    // Indexed by (feedKey, sourceId) for O(1) per-feed eviction on publish (fixes P2-22 linear scan).
    private val feedCatchupBuckets = BoundedLruCache<Pair<Long, String>, BoundedLruCache<String, String>>(16, MAX_FEED_BUCKETS)
    // Unscoped registrations from registerProgrammeCatchupId(sourceId, tvgIdLower, startEpochSec, catchupId).
    private val directCatchupIdsBySource = BoundedLruCache<String, BoundedLruCache<String, String>>(16, MAX_FEED_BUCKETS)
    private val channelTimeOffsets = BoundedLruCache<String, Pair<Int, Int>>(128, 8_192)

    fun parseTvgShiftMinutes(raw: String?): Int = parseHoursOffsetToMinutes(raw)

    fun parseCatchupCorrectionMinutes(raw: String?): Int = parseHoursOffsetToMinutes(raw)

    private fun parseHoursOffsetToMinutes(raw: String?): Int {
        val clean = raw?.trim().orEmpty()
        if (clean.isEmpty()) return 0
        HOUR_COLON_MIN_RE.matchEntire(clean)?.let { m ->
            val sign = if (m.groupValues[1] == "-") -1 else 1
            val h = m.groupValues[2].toIntOrNull() ?: return 0
            val min = m.groupValues[3].toIntOrNull()?.coerceIn(0, 59) ?: 0
            return (sign * (h * 60 + min)).coerceIn(-1440, 1440)
        }
        val hours = clean.toDoubleOrNull() ?: return 0
        if (!hours.isFinite()) return 0
        return kotlin.math.round(hours * 60.0).toInt().coerceIn(-1440, 1440)
    }

    fun registerProgrammeCatchupId(
        sourceId: String,
        tvgIdLower: String,
        startEpochSec: Long,
        catchupId: String,
    ) {
        val cleanId = UrlSecurityPolicy.sanitizeHeaderValue(catchupId)
        val cleanTvg = tvgIdLower.trim().lowercase()
        if (cleanId.isEmpty() || cleanTvg.isEmpty() || startEpochSec <= 0L) return
        val entryKey = "$cleanTvg|$startEpochSec"
        synchronized(catchupMetaLock) {
            val bucket = directCatchupIdsBySource.getOrPut(sourceId) {
                BoundedLruCache(256, MAX_IDS_PER_FEED_BUCKET)
            }
            bucket[entryKey] = cleanId
        }
    }

    internal fun publishProgrammeIds(sourceId: String, published: Map<Long, Map<String, String>>) {
        synchronized(catchupMetaLock) {
            val sourcePrefix = "$sourceId|"
            for ((feedKey, ids) in published) {
                val bucketKey = feedKey to sourceId
                if (ids.isEmpty()) {
                    feedCatchupBuckets.remove(bucketKey)
                    continue
                }
                val nextBucket = BoundedLruCache<String, String>(
                    initialCapacity = minOf(ids.size, 1024).coerceAtLeast(16),
                    maxEntries = MAX_IDS_PER_FEED_BUCKET,
                )
                for ((rawKey, id) in ids) {
                    val clean = UrlSecurityPolicy.sanitizeHeaderValue(id)
                    if (clean.isEmpty()) continue
                    val normalizedKey = if (rawKey.startsWith(sourcePrefix)) rawKey.removePrefix(sourcePrefix) else rawKey
                    nextBucket[normalizedKey] = clean
                }
                if (nextBucket.isEmpty()) {
                    feedCatchupBuckets.remove(bucketKey)
                } else {
                    feedCatchupBuckets[bucketKey] = nextBucket
                }
            }
        }
    }

    /**
     * Resolves a cached `${catchup-id}` for [program] across both feedKey-scoped published feeds
     * (including `feedKey == 0L`) and directly registered entries (`P1-47`).
     */
    fun resolveProgrammeCatchupId(program: EpgProgramEntity): String? {
        val cleanTvg = program.tvgIdLower.trim().lowercase()
        if (cleanTvg.isEmpty()) return null
        val provStart = program.providerStartEpochSec()
        val dispStart = program.startEpochSec
        val provKey = "$cleanTvg|$provStart"
        val dispKey = if (dispStart != provStart) "$cleanTvg|$dispStart" else null

        fun lookupIn(bucket: BoundedLruCache<String, String>?): String? {
            if (bucket == null) return null
            return bucket[provKey] ?: dispKey?.let { bucket[it] }
        }

        val fromCache = synchronized(catchupMetaLock) {
            lookupIn(feedCatchupBuckets[program.feedKey to program.sourceId])
                ?: lookupIn(directCatchupIdsBySource[program.sourceId])
                ?: if (program.feedKey == 0L) {
                    feedCatchupBuckets.entriesSnapshot()
                        .firstOrNull { (k, _) -> k.second == program.sourceId && lookupIn(feedCatchupBuckets[k]) != null }
                        ?.let { (_, bucket) -> lookupIn(bucket) }
                } else {
                    null
                }
        }
        if (!fromCache.isNullOrEmpty()) return fromCache
        // M02: fall back to DB-persisted catchupId for committed live rows so replays survive restart / HTTP 304 / LRU eviction.
        if (program.id != 0L && !program.sourceId.contains("__staging")) {
            return UrlSecurityPolicy.sanitizeHeaderValue(program.catchupId).takeIf { it.isNotEmpty() }
        }
        return null
    }

    fun clearProgrammeCatchupIds() {
        synchronized(catchupMetaLock) {
            feedCatchupBuckets.clear()
            directCatchupIdsBySource.clear()
        }
    }

    fun clearAllForTest() {
        synchronized(catchupMetaLock) {
            feedCatchupBuckets.clear()
            directCatchupIdsBySource.clear()
            channelTimeOffsets.clear()
        }
    }

    fun registerChannelTimeOffsets(
        channelId: String,
        tvgShiftMinutes: Int = 0,
        catchupCorrectionMinutes: Int = 0,
    ) {
        val cleanId = channelId.trim()
        if (cleanId.isEmpty()) return
        val shift = tvgShiftMinutes.coerceIn(-1440, 1440)
        val corr = catchupCorrectionMinutes.coerceIn(-1440, 1440)
        synchronized(catchupMetaLock) {
            if (shift == 0 && corr == 0) {
                channelTimeOffsets.remove(cleanId)
            } else {
                channelTimeOffsets[cleanId] = shift to corr
            }
        }
    }

    fun getChannelTvgShiftMinutes(channelId: String): Int = synchronized(catchupMetaLock) {
        channelTimeOffsets[channelId.trim()]?.first ?: 0
    }

    fun getChannelCatchupCorrectionMinutes(channelId: String): Int = synchronized(catchupMetaLock) {
        channelTimeOffsets[channelId.trim()]?.second ?: 0
    }

    fun effectiveCatchupCorrectionMinutes(channel: ChannelEntity, explicit: Int?): Int =
        explicit
            ?: channel.catchupCorrectionMinutes.takeIf { it != 0 }?.coerceIn(-1440, 1440)
            ?: getChannelCatchupCorrectionMinutes(channel.channelId)

    enum class ChannelArchiveCapability {
        EXPLICITLY_DISABLED,
        DECLARED_SUPPORTED,
        UNSPECIFIED,
    }

    fun classifyArchiveCapability(channel: ChannelEntity): ChannelArchiveCapability = when {
        channel.catchupDisabled -> ChannelArchiveCapability.EXPLICITLY_DISABLED
        channel.hasCatchup -> ChannelArchiveCapability.DECLARED_SUPPORTED
        else -> ChannelArchiveCapability.UNSPECIFIED
    }

    fun canUseSourceCatchupFallback(channel: ChannelEntity): Boolean =
        classifyArchiveCapability(channel) == ChannelArchiveCapability.UNSPECIFIED

    fun isCatchupAvailable(channel: ChannelEntity, program: EpgProgramEntity, nowSec: Long): Boolean =
        !channel.catchupDisabled && channel.hasCatchup && program.providerStartEpochSec() > 0 && program.endEpochSec > program.startEpochSec &&
            program.startEpochSec < nowSec && program.providerStartEpochSec() < nowSec &&
            (channel.catchupDays <= 0 || nowSec - program.providerEndEpochSec() <= channel.catchupDays * 86_400L)

    fun resolveCatchupServerTimeZone(rawTz: String?, fallbackToSystemDefault: Boolean = false): TimeZone {
        val fallback = if (fallbackToSystemDefault) TimeZone.currentSystemDefault() else TimeZone.UTC
        val clean = rawTz?.trim().orEmpty()
        if (clean.isEmpty()) return fallback
        NUMERIC_TZ_RE.matchEntire(clean)?.let { m ->
            val sign = m.groupValues[1]
            val h = m.groupValues[2].toIntOrNull()?.coerceIn(0, 14) ?: 0
            val min = m.groupValues[3].toIntOrNull()?.coerceIn(0, 59) ?: 0
            val offsetStr = "$sign${h.toString().padStart(2, '0')}:${min.toString().padStart(2, '0')}"
            return runCatching { FixedOffsetTimeZone(UtcOffset.parse(offsetStr)) }.getOrElse { fallback }
        }
        return runCatching { TimeZone.of(clean) }.getOrElse { fallback }
    }

    fun applyCatchupTemplate(
        template: String,
        startSec: Long,
        endSec: Long,
        durationSec: Long,
        durationMin: Long,
        nowSec: Long,
        tz: TimeZone,
        catchupId: String = "",
    ): String {
        val yr = formatInZone(startSec, "yyyy", tz)
        val mo = formatInZone(startSec, "MM", tz)
        val dy = formatInZone(startSec, "dd", tz)
        val hr = formatInZone(startSec, "HH", tz)
        val mn = formatInZone(startSec, "mm", tz)
        val sc = formatInZone(startSec, "ss", tz)
        val yrEnd = formatInZone(endSec, "yyyy", tz)
        val moEnd = formatInZone(endSec, "MM", tz)
        val dyEnd = formatInZone(endSec, "dd", tz)
        val hrEnd = formatInZone(endSec, "HH", tz)
        val mnEnd = formatInZone(endSec, "mm", tz)
        val scEnd = formatInZone(endSec, "ss", tz)
        val offsetSec = (nowSec - startSec).coerceAtLeast(0L)
        val safeCatchupId = catchupId.trim().let { rawId ->
            when {
                rawId.isEmpty() -> ""
                SAFE_CATCHUP_ID_RE.matches(rawId) -> rawId
                else -> UrlSecurityPolicy.urlEncodePreservingAt(rawId)
            }
        }

        val dynamicExpanded = CATCHUP_PLACEHOLDER_RE.replace(template) { mr ->
            val key = mr.groupValues[1].lowercase()
            val arg = mr.groupValues[2]
            when (key) {
                "utc", "start" -> if (arg.isEmpty()) startSec.toString() else formatCatchupTimestamp(startSec, arg, tz)
                "utcend", "end" -> if (arg.isEmpty()) endSec.toString() else formatCatchupTimestamp(endSec, arg, tz)
                "lutc", "now", "timestamp" -> if (arg.isEmpty()) nowSec.toString() else formatCatchupTimestamp(nowSec, arg, tz)
                "offset" -> {
                    val divisor = arg.trim().toLongOrNull()?.takeIf { it > 0L }
                    if (divisor != null) (offsetSec / divisor).toString() else offsetSec.toString()
                }
                "duration" -> {
                    val divisor = arg.trim().toLongOrNull()?.takeIf { it > 0L }
                    if (divisor != null) (durationSec / divisor).toString() else durationSec.toString()
                }
                "duration_minutes" -> durationMin.toString()
                "catchup-id" -> safeCatchupId
                else -> mr.value
            }
        }

        return dynamicExpanded
            .replace("{(b)yyyy}", yr)
            .replace("{(b)MM}", mo)
            .replace("{(b)dd}", dy)
            .replace("{(b)HH}", hr)
            .replace("{(b)mm}", mn)
            .replace("{(b)ss}", sc)
            .replace("{Y}", yr)
            .replace("{m}", mo)
            .replace("{d}", dy)
            .replace("{H}", hr)
            .replace("{M}", mn)
            .replace("{S}", sc)
            .replace("{Ye}", yrEnd)
            .replace("{me}", moEnd)
            .replace("{de}", dyEnd)
            .replace("{He}", hrEnd)
            .replace("{Me}", mnEnd)
            .replace("{Se}", scEnd)
    }

    internal fun formatCatchupTimestamp(epochSec: Long, format: String, tz: TimeZone): String {
        val dt = Instant.fromEpochSeconds(epochSec).toLocalDateTime(tz)
        val yyyy = dt.year.toString().padStart(4, '0')
        val yy = yyyy.takeLast(2)
        val mm = dt.month.number.toString().padStart(2, '0')
        val dd = dt.day.toString().padStart(2, '0')
        val hh = dt.hour.toString().padStart(2, '0')
        val min = dt.minute.toString().padStart(2, '0')
        val ss = dt.second.toString().padStart(2, '0')

        val sb = StringBuilder(format.length + 8)
        var i = 0
        while (i < format.length) {
            val ch = format[i]
            if (ch == '\'') {
                val close = format.indexOf('\'', i + 1)
                if (close > i) {
                    sb.append(format, i + 1, close)
                    i = close + 1
                    continue
                }
            }
            when {
                format.startsWith("yyyy", i) || format.startsWith("YYYY", i) -> { sb.append(yyyy); i += 4 }
                format.startsWith("yy", i) || format.startsWith("YY", i) -> { sb.append(yy); i += 2 }
                format.startsWith("MM", i) -> { sb.append(mm); i += 2 }
                format.startsWith("dd", i) || format.startsWith("DD", i) -> { sb.append(dd); i += 2 }
                format.startsWith("HH", i) -> { sb.append(hh); i += 2 }
                format.startsWith("mm", i) -> { sb.append(min); i += 2 }
                format.startsWith("ss", i) -> { sb.append(ss); i += 2 }
                ch == 'Y' -> { sb.append(yyyy); i++ }
                ch == 'y' -> { sb.append(yy); i++ }
                ch == 'm' -> { sb.append(mm); i++ }
                ch == 'd' -> { sb.append(dd); i++ }
                ch == 'H' -> { sb.append(hh); i++ }
                ch == 'M' -> { sb.append(min); i++ }
                ch == 'S' -> { sb.append(ss); i++ }
                else -> { sb.append(ch); i++ }
            }
        }
        return sb.toString()
    }

    internal fun appendUrlSuffix(base: String, suffix: String): String {
        val cleanSuffix = suffix.trimStart('?', '&')
        if (cleanSuffix.isEmpty()) return base
        val sep = if ('?' in base) "&" else "?"
        return "$base$sep$cleanSuffix"
    }

    internal fun formatInZone(epochSec: Long, pattern: String, tz: TimeZone): String {
        val dt = Instant.fromEpochSeconds(epochSec).toLocalDateTime(tz)
        val yyyy = dt.year.toString().padStart(4, '0')
        val mm = dt.month.number.toString().padStart(2, '0')
        val dd = dt.day.toString().padStart(2, '0')
        val hh = dt.hour.toString().padStart(2, '0')
        val min = dt.minute.toString().padStart(2, '0')
        val ss = dt.second.toString().padStart(2, '0')
        return when (pattern) {
            "yyyy" -> yyyy
            "MM" -> mm
            "dd" -> dd
            "HH" -> hh
            "mm" -> min
            "ss" -> ss
            "yyyy-MM-dd:HH-mm" -> "$yyyy-$mm-$dd:$hh-$min"
            else -> "$yyyy-$mm-$dd:$hh-$min"
        }
    }

    internal fun resolveRelativeCatchupUrl(
        baseLiveUrl: String,
        relative: String,
        shield: (String) -> String,
        unshield: (String) -> String,
    ): String {
        if (relative.startsWith("?")) {
            val cleanBase = baseLiveUrl.substringBefore('?')
            return "$cleanBase$relative"
        }
        val parsed = shield(baseLiveUrl).toParsedHttpUrlOrNull()
        val resolved = parsed?.resolve(shield(relative))?.toString()
        return if (resolved != null) unshield(resolved) else appendUrlSuffix(baseLiveUrl, relative)
    }
}
