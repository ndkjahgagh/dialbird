package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UrlSecurityPolicy
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.NormalizedEpgIdentity
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import okio.BufferedSource
import okio.buffer
import okio.use
import kotlin.concurrent.Volatile
import kotlin.time.Instant

/**
 * Parse summary for a single XMLTV stream.
 *
 * - [programsParsedRaw]: raw `<programme>` elements encountered in the input.
 * - [programsSkipped]: raw `<programme>` elements that produced zero emitted rows.
 * - [programsKept]: total [EpgProgramEntity] rows emitted across matched channel targets.
 * - [programsFanoutExtra]: additional rows emitted beyond the first target when a single
 *   `<programme>` fans out to multiple alias targets
 *   (`programsKept - programsFanoutExtra + programsSkipped == programsParsedRaw`).
 */
data class XmltvParseStats(
    val programsKept: Int,
    val programsSkipped: Int,
    val programsParsedRaw: Int = programsKept + programsSkipped,
    val programsUnmatchedChannel: Int = 0,
    val catchupIdsByProgramKey: Map<String, String> = emptyMap(),
    val programsFanoutExtra: Int = 0,
)

/** Channel metadata for normalized XMLTV `<channel id>` / `<display-name>` fallback matching. */
data class XmltvFallbackTarget(
    val tvgIdLower: String,
    val rawTvgId: String = "",
    val title: String = "",
    val tvgName: String = "",
    val rawGroup: String = "",
)

/**
 * Low-RAM, streaming XMLTV parser (100% pure Kotlin across Android, Desktop, and Apple):
 * - Auto-detects GZIP (`.xml.gz`) and XZ (`.xml.xz`) via magic bytes with bounded decompression
 * - Sniffs BOM, XML declaration encoding, and HTTP Content-Type charset
 * - Ignores DTD / external entities to prevent XXE / SSRF
 * - Preserves `<![CDATA[...]]>` and comments, drops illegal XML 1.0 chars/numeric refs, and keeps bare `&` / `&&`
 * - Validates Gregorian calendar dates and timezone bounds via Howard Hinnant civil-day math
 */
object XmltvStreamParser {
    internal const val MAX_DECOMPRESSED_BYTES = 2L * 1024L * 1024L * 1024L
    internal const val MAX_KEPT_PROGRAMMES_PER_FEED = 3_000_000
    private const val MAX_CATEGORY_CHARS = 128
    // Minutes east of UTC.
    private val ZONE_ABBREVIATIONS = mapOf(
        "Z" to 0, "UTC" to 0, "GMT" to 0, "WET" to 0, "WEST" to 60, "BST" to 60, "CET" to 60, "CEST" to 120,
        "EET" to 120, "EEST" to 180, "MSK" to 180, "HKT" to 480, "SGT" to 480, "AWST" to 480, "JST" to 540, "KST" to 540,
        "ACST" to 570, "AEST" to 600, "AEDT" to 660, "NZST" to 720, "NZDT" to 780,
        "EDT" to -240, "EST" to -300, "CDT" to -300, "CST" to -360, "MDT" to -360, "MST" to -420, "PDT" to -420, "PST" to -480,
    )
    private val ZONE_NAME_RE = Regex("[A-Za-z][A-Za-z0-9_/+-]*")
    @Volatile
    private var lastNamedZone: Pair<String, TimeZone> = "" to TimeZone.UTC
    private val ONSCREEN_SE_RE = Regex("""\bS\s*(\d{1,3})\s*E\s*(\d{1,4})\b""", RegexOption.IGNORE_CASE)
    private val ONSCREEN_X_RE = Regex("""\b(\d{1,3})\s*[xX]\s*(\d{1,4})\b""")
    private val PROGRAMME_TEXT_TAGS = setOf("title", "sub-title", "desc", "category", "episode-num", "value")

    fun programCatchupKey(sourceId: String, tvgIdLower: String, startEpochSec: Long): String =
        "$sourceId|${tvgIdLower.trim().lowercase()}|$startEpochSec"

    fun parseEpisodeNum(system: String?, rawValue: String): String? {
        val clean = SmartChannelMapper.sanitizeMetadataField(rawValue)
        if (clean.isEmpty()) return null
        val sys = system?.trim()?.lowercase().orEmpty()
        if (sys == "xmltv_ns") {
            val parts = clean.split('.')
            val seasonIdx = parts.getOrNull(0)?.trim()?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
            val epIdx = parts.getOrNull(1)?.trim()?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
            return when {
                seasonIdx != null && epIdx != null -> {
                    val s = (seasonIdx + 1).toString().padStart(2, '0')
                    val e = (epIdx + 1).toString().padStart(2, '0')
                    "S${s}E$e"
                }
                epIdx != null -> "E${(epIdx + 1).toString().padStart(2, '0')}"
                seasonIdx != null -> "S${(seasonIdx + 1).toString().padStart(2, '0')}"
                else -> null
            }
        }
        ONSCREEN_SE_RE.find(clean)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) {
                return "S${s.toString().padStart(2, '0')}E${e.toString().padStart(2, '0')}"
            }
        }
        ONSCREEN_X_RE.find(clean)?.let { m ->
            val s = m.groupValues[1].toIntOrNull()
            val e = m.groupValues[2].toIntOrNull()
            if (s != null && e != null) {
                return "S${s.toString().padStart(2, '0')}E${e.toString().padStart(2, '0')}"
            }
        }
        return if (sys == "onscreen" || sys.isEmpty()) clean.take(32) else null
    }

    fun parseAndStreamBatches(
        source: BufferedSource,
        sourceId: String,
        activeTvgIdsLower: Set<String>,
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        epgOffsetMinutes: Int = 0,
        displayNameToTvgIdLower: Map<String, String> = emptyMap(),
        batchSize: Int = 500,
        fallbackCharsetName: String? = null,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        canonicalSourceId: String? = null,
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        onBatch: (List<EpgProgramEntity>) -> Unit,
    ): XmltvParseStats {
        if (activeTvgIdsLower.isEmpty() && displayNameToTvgIdLower.isEmpty() && fallbackTargets.isEmpty()) {
            return XmltvParseStats(programsKept = 0, programsSkipped = 0)
        }
        val state = XmltvStreamState(
            source = source,
            sourceId = sourceId,
            activeTvgIdsLower = activeTvgIdsLower,
            windowStartEpochSec = windowStartEpochSec,
            windowEndEpochSec = windowEndEpochSec,
            epgOffsetMinutes = epgOffsetMinutes,
            displayNameToTvgIdLower = displayNameToTvgIdLower,
            batchSize = batchSize,
            fallbackCharsetName = fallbackCharsetName,
            fallbackTargets = fallbackTargets,
            explicitCanonicalSourceId = canonicalSourceId,
            lanOrigin = lanOrigin,
        )
        return state.parseAll { emitBatch -> onBatch(emitBatch) }
    }

    suspend fun parseAndStreamBatchesAsync(
        source: BufferedSource,
        sourceId: String,
        activeTvgIdsLower: Set<String>,
        windowStartEpochSec: Long,
        windowEndEpochSec: Long,
        epgOffsetMinutes: Int = 0,
        displayNameToTvgIdLower: Map<String, String> = emptyMap(),
        batchSize: Int = 500,
        fallbackCharsetName: String? = null,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        sourceLocalIds: Map<String, String> = emptyMap(),
        deferCatchupPublication: Boolean = false,
        canonicalSourceId: String? = null,
        lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        catchupDaysById: Map<String, Int> = emptyMap(),
        nowEpochSec: Long = 0L,
        lowMemory: Boolean = false,
        onBatch: suspend (List<EpgProgramEntity>) -> Unit,
    ): XmltvParseStats {
        if (activeTvgIdsLower.isEmpty() && displayNameToTvgIdLower.isEmpty() && fallbackTargets.isEmpty()) {
            return XmltvParseStats(programsKept = 0, programsSkipped = 0)
        }
        val state = XmltvStreamState(
            source = source,
            sourceId = sourceId,
            activeTvgIdsLower = activeTvgIdsLower,
            windowStartEpochSec = windowStartEpochSec,
            windowEndEpochSec = windowEndEpochSec,
            epgOffsetMinutes = epgOffsetMinutes,
            displayNameToTvgIdLower = displayNameToTvgIdLower,
            batchSize = batchSize,
            fallbackCharsetName = fallbackCharsetName,
            fallbackTargets = fallbackTargets,
            explicitCanonicalSourceId = canonicalSourceId,
            lanOrigin = lanOrigin,
            sourceLocalIds = sourceLocalIds,
            catchupDaysById = catchupDaysById,
            nowEpochSec = nowEpochSec,
            lowMemory = lowMemory,
        )
        state.deferCatchupPublication = deferCatchupPublication
        return state.parseAllAsync { emitBatch -> onBatch(emitBatch) }
    }

    private class XmltvStreamState(
        private val source: BufferedSource,
        private val sourceId: String,
        activeTvgIdsLower: Set<String>,
        private val windowStartEpochSec: Long,
        private val windowEndEpochSec: Long,
        epgOffsetMinutes: Int,
        displayNameToTvgIdLower: Map<String, String>,
        private val batchSize: Int,
        private val fallbackCharsetName: String?,
        fallbackTargets: List<XmltvFallbackTarget>,
        explicitCanonicalSourceId: String? = null,
        private val lanOrigin: LanArtworkOriginPolicy.Pin? = null,
        sourceLocalIds: Map<String, String> = emptyMap(),
        private val catchupDaysById: Map<String, Int> = emptyMap(),
        private val nowEpochSec: Long = 0L,
        lowMemory: Boolean = false,
    ) {
        /** A7: Compact per-target overlap resolver (same spelling clips filler/skips dup starts; other spelling fills gaps only). */
        private class TargetSlots(val firstRawSpelling: String) {
            var starts = LongArray(8)
            var ends = LongArray(8)
            var count = 0
            var minStart = Long.MAX_VALUE
            var maxStart = Long.MIN_VALUE
            var maxEnd = Long.MIN_VALUE
            var heldRow: EpgProgramEntity? = null

            fun hasStart(start: Long): Boolean {
                if (count == 0 || start > maxStart || start < minStart) return false
                if (starts[count - 1] == start) return true
                for (i in 0 until count - 1) if (starts[i] == start) return true
                return false
            }

            fun overlapsAny(start: Long, end: Long): Boolean {
                if (count == 0 || start >= maxEnd || end <= minStart) return false
                for (i in 0 until count) {
                    if (starts[i] < end && ends[i] > start) return true
                }
                return false
            }

            fun isMostlyCovered(start: Long, end: Long): Boolean {
                val dur = end - start
                if (dur <= 0L) return true
                if (count == 0 || start >= maxEnd || end <= minStart) return false
                var covered = 0L
                for (i in 0 until count) {
                    val os = maxOf(starts[i], start)
                    val oe = minOf(ends[i], end)
                    if (oe > os) covered += (oe - os)
                }
                return covered * 2L >= dur
            }

            fun record(start: Long, end: Long) {
                if (count == starts.size) {
                    starts = starts.copyOf(count * 2)
                    ends = ends.copyOf(count * 2)
                }
                starts[count] = start
                ends[count] = end
                count++
                if (start < minStart) minStart = start
                if (start > maxStart) maxStart = start
                if (end > maxEnd) maxEnd = end
            }
        }

        private class OpenGroup(var remainingKept: Int)

        private class OpenRow(
            val row: EpgProgramEntity,
            val rawSpelling: String,
            val group: OpenGroup? = null,
        )

        private val maxTrackedSlots = if (lowMemory) 100_000 else 350_000
        private var trackedSlots = 0
        private val targetSlotsById = HashMap<String, TargetSlots>()
        private var curRawChanId = ""
        private val pendingRawSpellings = HashMap<String, String>()
        private val pendingBatches = ArrayDeque<List<EpgProgramEntity>>()
        private val batch = ArrayList<EpgProgramEntity>(batchSize)
        private var kept = 0
        private var fanoutExtra = 0
        private var invalidStarts = 0
        private var validStarts = 0
        private val openRows = LinkedHashMap<String, OpenRow>()
        private var skipped = 0
        private var parsedRaw = 0
        private var unmatchedChannel = 0
        private val offsetSec = epgOffsetMinutes.toLong() * 60L

        private val aliasIndex = XmltvChannelAliasIndex(
            activeTvgIdsLower, displayNameToTvgIdLower, fallbackTargets, sourceLocalIds,
        )
        private val pendingProgrammes = PendingProgrammeBuffer()

        private var inChannelTag = false
        private var curChanIdLower = ""
        private var readingDisplayName = false
        private val curChanDisplay = StringBuilder()

        private var inWantedProgram = false
        private var curTargetTvgIds: List<String> = emptyList()
        private var curPendingChannelId = ""
        private var curStartSec = 0L
        private var curStopSec = 0L
        private var curIsEndTimeInferred = false
        private val curTitle = StringBuilder()
        private val curSubTitle = StringBuilder()
        private val curDesc = StringBuilder()
        private val curCategory = StringBuilder()
        private val categoryText = StringBuilder()
        private var hasLockedTitle = false
        private var hasLockedSubTitle = false
        private var hasLockedDesc = false
        private var curIconUrl = ""
        private var curIsLive = false
        private var curIsNew = false
        private var curIsPreviouslyShown = false
        private var curIsPremiere = false
        private var curContentRating = ""
        private var curRatingPriority = -1
        private var inStarRatingTag = false
        private var inRatingTag = false
        private var curRatingSystem = ""
        private val curRatingValue = StringBuilder()
        private var curCatchupId = ""
        private var curEpisodeTag = ""
        private var curEpisodeTagPriority = -1
        private var curEpisodeSystem = ""
        private val curEpisodeRaw = StringBuilder()
        private val catchupIdsByProgramKey = LinkedHashMap<String, String>()
        private val pendingCatchupIds = HashMap<String, String>()
        private var activeField: StringBuilder? = null
        private var activeTag = ""

        private fun prepareDecompressedCharReader(): Pair<BufferedSource, StreamingXmlCharReader> {
            source.request(6)
            val bufferedSize = minOf(source.buffer.size, 6L).toInt()
            fun byteAt(i: Int): Int = if (i < bufferedSize) source.buffer[i.toLong()].toInt() and 0xFF else -1
            val isGzip = bufferedSize >= 2 && byteAt(0) == 0x1F && byteAt(1) == 0x8B
            val isXz = bufferedSize >= 6 &&
                byteAt(0) == 0xFD && byteAt(1) == 0x37 && byteAt(2) == 0x7A &&
                byteAt(3) == 0x58 && byteAt(4) == 0x5A && byteAt(5) == 0x00
            val countingCompressed = if (isGzip || isXz) CountingSource(source) else null
            val rawEffective: BufferedSource = try {
                when {
                    isGzip -> wrapGzipBufferedSource(countingCompressed!!.buffer())
                    isXz -> wrapXzBufferedSource(countingCompressed!!.buffer())
                    else -> source
                }
            } catch (failure: Throwable) {
                // JVM codecs may read the entire header during construction.
                runCatching { source.close() }
                throw failure
            }
            val effective = BoundedBufferedSource(
                delegate = rawEffective,
                maxBytes = MAX_DECOMPRESSED_BYTES,
                compressedBytesRead = countingCompressed?.let { counter -> { counter.bytesRead } },
            ).buffer()
            try {
                val encoding = XmlCharsetSniffer.sniffAndSkipBom(effective, fallbackCharsetName)
                return effective to StreamingXmlCharReader(effective, encoding)
            } catch (failure: Throwable) {
                // No caller owns the inflater yet when the header read fails.
                runCatching { effective.close() }
                throw failure
            }
        }

        private val canonicalSourceId = explicitCanonicalSourceId?.takeIf { it.isNotBlank() }
            ?: sourceId.removeSuffix("__staging_feed").removeSuffix("__staging")
        var deferCatchupPublication = false

        private fun pendingCatchupKey(channelIdLower: String, template: EpgProgramEntity): String =
            "$channelIdLower|${template.startEpochSec}|${template.title}"

        private fun emitDeduplicatedRow(row: EpgProgramEntity, rawSpelling: String): Boolean {
            val target = row.tvgIdLower
            val tracker = targetSlotsById[target] ?: if (trackedSlots < maxTrackedSlots) {
                TargetSlots(rawSpelling).also { targetSlotsById[target] = it }
            } else {
                emitRow(row)
                return true
            }
            val sameSpelling = rawSpelling == tracker.firstRawSpelling ||
                aliasIndex.isDeclaredDisplayNameOf(tracker.firstRawSpelling.lowercase(), rawSpelling) ||
                aliasIndex.isDeclaredDisplayNameOf(rawSpelling.lowercase(), tracker.firstRawSpelling)
            val held = tracker.heldRow
            if (sameSpelling) {
                if (tracker.hasStart(row.startEpochSec) || (held != null && row.startEpochSec == held.startEpochSec)) {
                    return false
                }
                if (held != null && row.startEpochSec > held.startEpochSec) {
                    val clippedEnd = if (held.endEpochSec > row.startEpochSec) row.startEpochSec else held.endEpochSec
                    if (clippedEnd > held.startEpochSec) {
                        val finalized = if (clippedEnd == held.endEpochSec) held else held.copy(endEpochSec = clippedEnd)
                        if (tracker.count > 0 && tracker.starts[tracker.count - 1] == held.startEpochSec) {
                            tracker.ends[tracker.count - 1] = clippedEnd
                        }
                        emitRow(finalized)
                    }
                    tracker.heldRow = row
                    if (trackedSlots < maxTrackedSlots) {
                        tracker.record(row.startEpochSec, row.endEpochSec)
                        trackedSlots++
                    }
                    return true
                }
                if (held != null && row.startEpochSec < held.startEpochSec) {
                    // Out-of-order row: skip if mostly covered by an already-kept slot.
                    if (tracker.isMostlyCovered(row.startEpochSec, row.endEpochSec)) {
                        return false
                    }
                    if (trackedSlots < maxTrackedSlots) {
                        tracker.record(row.startEpochSec, row.endEpochSec)
                        trackedSlots++
                    }
                    emitRow(row)
                    return true
                }
                tracker.heldRow = row
                if (trackedSlots < maxTrackedSlots) {
                    tracker.record(row.startEpochSec, row.endEpochSec)
                    trackedSlots++
                }
                return true
            } else {
                if (tracker.overlapsAny(row.startEpochSec, row.endEpochSec) ||
                    (held != null && held.startEpochSec < row.endEpochSec && held.endEpochSec > row.startEpochSec)
                ) {
                    return false
                }
                if (held != null && row.startEpochSec >= held.endEpochSec) {
                    emitRow(held)
                    tracker.heldRow = null
                }
                if (trackedSlots < maxTrackedSlots) {
                    tracker.record(row.startEpochSec, row.endEpochSec)
                    trackedSlots++
                }
                emitRow(row)
                return true
            }
        }

        private fun onOpenRowRejected(open: OpenRow) {
            kept--
            val group = open.group
            if (group == null) {
                skipped++
            } else if (group.remainingKept > 1) {
                group.remainingKept--
                fanoutExtra--
            } else {
                group.remainingKept = 0
                skipped++
            }
        }

        private fun queueProgramme(
            template: EpgProgramEntity,
            targets: List<String>,
            catchupId: String = "",
            rawSpelling: String = curRawChanId,
        ) {
            val cleanCatchupId = UrlSecurityPolicy.sanitizeHeaderValue(catchupId.ifEmpty { template.catchupId }).take(256)
            var keptForThisRaw = 0
            var openGroup: OpenGroup? = null
            for (targetTvg in targets) {
                if (kept >= MAX_KEPT_PROGRAMMES_PER_FEED) {
                    throw XmltvLimitExceededException("XMLTV feed exceeded $MAX_KEPT_PROGRAMMES_PER_FEED kept programmes limit")
                }
                // A7: Per-channel past guide window (only when catchupDaysById & nowEpochSec supplied).
                if (nowEpochSec > 0L && catchupDaysById.isNotEmpty() && template.endEpochSec > template.startEpochSec) {
                    val days = (catchupDaysById[targetTvg] ?: 1).coerceIn(1, 30)
                    val minEnd = nowEpochSec - (days * 86_400L) - 14L * 3600L
                    if (template.endEpochSec <= minEnd) {
                        continue
                    }
                }
                val row = if (targets.size == 1 && cleanCatchupId == template.catchupId && targetTvg == template.tvgIdLower) {
                    template
                } else {
                    template.copy(tvgIdLower = targetTvg, catchupId = cleanCatchupId)
                }
                val previous = openRows[targetTvg]
                var stored = false
                if (previous != null && row.startEpochSec > previous.row.startEpochSec) {
                    openRows.remove(targetTvg)
                    // Keep the 1-hour fallback without stretching an open-ended entry across a multi-hour gap,
                    // while still clipping to an earlier next start when one arrives within the hour.
                    if (!emitDeduplicatedRow(
                            previous.row.copy(
                                endEpochSec = minOf(row.startEpochSec, previous.row.startEpochSec + 3600L),
                                isEndTimeInferred = true,
                            ),
                            previous.rawSpelling,
                        )
                    ) {
                        onOpenRowRejected(previous)
                    }
                }
                if (row.endEpochSec > row.startEpochSec) {
                    stored = emitDeduplicatedRow(row, rawSpelling)
                } else if (targetTvg in openRows || openRows.size >= 8192) {
                    stored = emitDeduplicatedRow(
                        row.copy(endEpochSec = row.startEpochSec + 3600L, isEndTimeInferred = true),
                        rawSpelling,
                    )
                } else {
                    val grp = if (targets.size > 1) openGroup ?: OpenGroup(0).also { openGroup = it } else null
                    openRows[targetTvg] = OpenRow(row, rawSpelling, grp)
                    stored = true
                }
                if (!stored) continue
                if (cleanCatchupId.isNotEmpty()) {
                    if (catchupIdsByProgramKey.size < 50_000) {
                        catchupIdsByProgramKey[programCatchupKey(canonicalSourceId, targetTvg, template.startEpochSec)] = cleanCatchupId
                    }
                    if (!deferCatchupPublication) StreamUrlResolver.registerProgrammeCatchupId(
                        sourceId = canonicalSourceId,
                        tvgIdLower = targetTvg,
                        startEpochSec = template.startEpochSec,
                        catchupId = cleanCatchupId,
                    )
                }
                kept++
                keptForThisRaw++
            }
            if (keptForThisRaw == 0) {
                skipped++
            } else {
                if (keptForThisRaw > 1) fanoutExtra += (keptForThisRaw - 1)
                openGroup?.remainingKept = keptForThisRaw
            }
        }

        private fun buildCallbacks(): XmltvPullCallbacks = object : XmltvPullCallbacks {
            override fun wantsText(): Boolean = readingDisplayName || (inWantedProgram && activeField != null)

            override fun shouldSkipElement(tagLower: String): Boolean =
                (tagLower == "programme" && !inWantedProgram) ||
                    (tagLower == "channel" && !inChannelTag)

            override fun onStartElement(
                tagLower: String,
                attrId: String?,
                attrChannel: String?,
                attrStart: String?,
                attrStop: String?,
                attrSrc: String?,
                attrCatchupId: String?,
                attrSystem: String?,
            ) {
                if (tagLower == "channel") {
                    inWantedProgram = false
                    activeField = null
                    val chId = attrId?.trim()?.lowercase().orEmpty()
                    if (chId.isNotEmpty()) aliasIndex.declareChannel(chId)
                    curChanIdLower = chId
                    inChannelTag = aliasIndex.hasAliasesOrFallbacks && chId.isNotEmpty()
                    readingDisplayName = false
                    curChanDisplay.setLength(0)
                    return
                }
                if (inChannelTag && tagLower == "display-name") {
                    readingDisplayName = true
                    curChanDisplay.setLength(0)
                    return
                }
                if (tagLower == "programme") {
                    inChannelTag = false
                    readingDisplayName = false
                    parsedRaw++
                    aliasIndex.finalizeAliases()
                    val chRaw = attrChannel?.trim().orEmpty()
                    val chAttr = chRaw.lowercase()
                    curRawChanId = chRaw
                    val targets = if (chAttr.isEmpty()) null else aliasIndex.targetsForProgramme(chAttr)
                    val pendingChannelId = if (
                        targets.isNullOrEmpty() &&
                        aliasIndex.mayResolveLater(chAttr) &&
                        !pendingProgrammes.isFull()
                    ) {
                        chAttr
                    } else {
                        ""
                    }
                    if (chAttr.isEmpty() || (targets.isNullOrEmpty() && pendingChannelId.isEmpty())) {
                        inWantedProgram = false
                        skipped++
                        unmatchedChannel++
                        return
                    }
                    val startRaw = parseXmltvTimestampOrNull(attrStart)
                    if (startRaw == null) {
                        invalidStarts++
                        inWantedProgram = false
                        skipped++
                        return
                    }
                    validStarts++
                    val rawStop = parseXmltvTimestampOrNull(attrStop)
                    val hasValidExplicitStop = rawStop != null && rawStop > startRaw
                    val stopRaw = if (hasValidExplicitStop) rawStop!! else startRaw + 3600L
                    val startEff = startRaw + offsetSec
                    val stopEff = stopRaw + offsetSec
                    if (stopEff <= windowStartEpochSec || startEff >= windowEndEpochSec) {
                        inWantedProgram = false
                        skipped++
                        return
                    }
                    inWantedProgram = true
                    curTargetTvgIds = targets.orEmpty()
                    curPendingChannelId = pendingChannelId
                    curStartSec = startEff
                    curStopSec = if (attrStop.isNullOrBlank()) startEff else stopEff
                    curIsEndTimeInferred = !hasValidExplicitStop
                    curTitle.setLength(0)
                    curSubTitle.setLength(0)
                    curDesc.setLength(0)
                    curCategory.setLength(0)
                    hasLockedTitle = false
                    hasLockedSubTitle = false
                    hasLockedDesc = false
                    curIconUrl = ""
                    curIsLive = false
                    curIsNew = false
                    curIsPreviouslyShown = false
                    curIsPremiere = false
                    curContentRating = ""
                    curRatingPriority = -1
                    inRatingTag = false
                    inStarRatingTag = false
                    curRatingSystem = ""
                    curRatingValue.setLength(0)
                    curCatchupId = StreamUrlResolver.sanitizeHeaderValue(attrCatchupId.orEmpty()).take(256)
                    curEpisodeTag = ""
                    curEpisodeTagPriority = -1
                    curEpisodeSystem = ""
                    curEpisodeRaw.setLength(0)
                    activeField = null
                    activeTag = ""
                    return
                }
                if (!inWantedProgram) return
                activeTag = tagLower
                when (tagLower) {
                    "title" -> activeField = if (!hasLockedTitle) curTitle else null
                    "sub-title" -> activeField = if (!hasLockedSubTitle) curSubTitle else null
                    "desc" -> activeField = if (!hasLockedDesc) curDesc else null
                    "category" -> {
                        // Separators belong only between complete, non-empty category values.
                        categoryText.setLength(0)
                        activeField = if (curCategory.length + 2 < MAX_CATEGORY_CHARS) categoryText else null
                    }
                    "episode-num" -> {
                        curEpisodeSystem = attrSystem?.trim()?.lowercase().orEmpty()
                        curEpisodeRaw.setLength(0)
                        activeField = curEpisodeRaw
                    }
                    "icon" -> {
                        if (!inStarRatingTag && !inRatingTag && curIconUrl.isEmpty()) {
                            val src = attrSrc?.trim().orEmpty()
                            val safeIcon = StreamUrlResolver.sanitizeSourceScopedLogoUrl(src, lanOrigin)
                            if (safeIcon.isNotEmpty() && safeIcon.length <= 512) {
                                curIconUrl = safeIcon
                            }
                        }
                    }
                    "live" -> curIsLive = true
                    "new" -> curIsNew = true
                    "previously-shown" -> curIsPreviouslyShown = true
                    "premiere" -> curIsPremiere = true
                    "star-rating" -> inStarRatingTag = true
                    "rating" -> {
                        inRatingTag = true
                        curRatingSystem = attrSystem?.trim().orEmpty()
                        curRatingValue.setLength(0)
                        activeField = null
                    }
                    "value" -> {
                        if (inRatingTag) {
                            curRatingValue.setLength(0)
                            activeField = curRatingValue
                        } else {
                            activeField = null
                        }
                    }
                    else -> activeField = null
                }
            }

            override fun onCharacters(text: String) {
                if (text.isEmpty()) return
                if (inChannelTag && readingDisplayName) {
                    if (curChanDisplay.length < 256) {
                        curChanDisplay.append(text, 0, minOf(text.length, 256 - curChanDisplay.length))
                    }
                    return
                }
                val target = activeField ?: return
                if (!inWantedProgram) return
                if (target.length < 4096) {
                    val remaining = 4096 - target.length
                    target.append(text, 0, minOf(text.length, remaining))
                }
            }

            override fun onDiscardEntry() {
                if (inWantedProgram) skipped++
                inWantedProgram = false
                inChannelTag = false
                readingDisplayName = false
                activeField = null
            }

            override fun onEndElement(tagLower: String) {
                if (inChannelTag) {
                    if (tagLower == "display-name" && readingDisplayName) {
                        readingDisplayName = false
                        aliasIndex.addDisplayName(curChanIdLower, curChanDisplay.toString())
                    } else if (tagLower == "channel") {
                        inChannelTag = false
                        readingDisplayName = false
                        val held = pendingProgrammes.drain(curChanIdLower)
                        if (held != null) {
                            val targets = aliasIndex.aliasTargets(curChanIdLower)
                            if (targets.isNullOrEmpty()) {
                                for (template in held) {
                            val key = pendingCatchupKey(curChanIdLower, template)
                            pendingCatchupIds.remove(key)
                            pendingRawSpellings.remove(key)
                        }
                                skipped += held.size
                                unmatchedChannel += held.size
                            } else {
                                for (template in held) {
                                    val pk = pendingCatchupKey(curChanIdLower, template)
                                    val cid = pendingCatchupIds.remove(pk).orEmpty()
                                    val rawSpell = pendingRawSpellings.remove(pk) ?: curChanIdLower
                                    queueProgramme(template, targets, cid, rawSpell)
                                }
                            }
                        }
                    }
                    return
                }
                if (tagLower == "programme") {
                    if (inWantedProgram) {
                        val title = SmartChannelMapper.sanitizeMetadataField(curTitle.toString())
                        if (title.isNotEmpty()) {
                            val rawSub = SmartChannelMapper.sanitizeMetadataField(curSubTitle.toString())
                            val sub = when {
                                curEpisodeTag.isEmpty() -> rawSub
                                rawSub.isEmpty() -> curEpisodeTag
                                rawSub.contains(curEpisodeTag, ignoreCase = true) -> rawSub
                                else -> "$curEpisodeTag · $rawSub"
                            }
                            val desc = SmartChannelMapper.sanitizeMetadataField(curDesc.toString()).take(1200)
                            val cat = curCategory.toString().trimEnd()
                            val isMatchup = IngestRegexes.MATCHUP_HINT_RE.containsMatchIn("$title $sub")
                            val template = EpgProgramEntity(
                                sourceId = sourceId,
                                tvgIdLower = curTargetTvgIds.firstOrNull().orEmpty(),
                                startEpochSec = curStartSec,
                                endEpochSec = curStopSec,
                                title = title,
                                subtitle = sub,
                                description = desc,
                                category = cat,
                                isLive = curIsLive,
                                isNew = curIsNew,
                                iconUrl = curIconUrl,
                                isSpecificMatchup = isMatchup,
                                catchupId = UrlSecurityPolicy.sanitizeHeaderValue(curCatchupId).take(256),
                                contentRating = curContentRating,
                                isPreviouslyShown = curIsPreviouslyShown,
                                isPremiere = curIsPremiere,
                                isEndTimeInferred = curIsEndTimeInferred,
                            )
                            if (curTargetTvgIds.isNotEmpty()) {
                                queueProgramme(template, curTargetTvgIds, curCatchupId)
                            } else if (curPendingChannelId.isEmpty() ||
                                !pendingProgrammes.add(curPendingChannelId, template)
                            ) {
                                skipped++
                            } else {
                                val pk = pendingCatchupKey(curPendingChannelId, template)
                                pendingRawSpellings[pk] = curRawChanId
                                if (curCatchupId.isNotEmpty()) pendingCatchupIds[pk] = curCatchupId
                            }
                        } else {
                            skipped++
                        }
                    }
                    inWantedProgram = false
                    curIsEndTimeInferred = false
                    curPendingChannelId = ""
                    curCatchupId = ""
                    curEpisodeTag = ""
                    curEpisodeTagPriority = -1
                    curEpisodeSystem = ""
                    curEpisodeRaw.setLength(0)
                    curIsPreviouslyShown = false
                    curIsPremiere = false
                    curContentRating = ""
                    curRatingPriority = -1
                    inRatingTag = false
                    inStarRatingTag = false
                    curRatingSystem = ""
                    curRatingValue.setLength(0)
                    activeField = null
                    activeTag = ""
                    return
                }
                if (tagLower == "star-rating") inStarRatingTag = false
                if (tagLower == "rating" && inRatingTag) {
                    val rawVal = SmartChannelMapper.sanitizeMetadataField(curRatingValue.toString()).take(32)
                    if (rawVal.isNotEmpty()) {
                        val sysLower = curRatingSystem.lowercase()
                        val prio = when {
                            "vchip" in sysLower || "usa" in sysLower || "us" == sysLower -> 3
                            "mpaa" in sysLower -> 2
                            "bbfc" in sysLower || "fsk" in sysLower || "cbbfc" in sysLower -> 1
                            else -> 0
                        }
                        if (prio >= curRatingPriority) {
                            curContentRating = rawVal
                            curRatingPriority = prio
                        }
                    }
                    inRatingTag = false
                    inStarRatingTag = false
                    curRatingSystem = ""
                    curRatingValue.setLength(0)
                    activeField = null
                    activeTag = ""
                    return
                }
                if (tagLower in PROGRAMME_TEXT_TAGS) {
                    when (tagLower) {
                        "title" -> if (curTitle.isNotBlank()) hasLockedTitle = true else curTitle.setLength(0)
                        "sub-title" -> if (curSubTitle.isNotBlank()) hasLockedSubTitle = true else curSubTitle.setLength(0)
                        "desc" -> if (curDesc.isNotBlank()) hasLockedDesc = true else curDesc.setLength(0)
                        "category" -> if (inWantedProgram && activeField === categoryText && categoryText.isNotEmpty()) {
                            val value = SmartChannelMapper.sanitizeMetadataField(categoryText.toString())
                            if (value.isNotEmpty()) {
                                if (curCategory.isNotEmpty()) curCategory.append(", ")
                                curCategory.append(value, 0, minOf(value.length, MAX_CATEGORY_CHARS - curCategory.length))
                            }
                        }
                        "episode-num" -> {
                            val parsedEp = parseEpisodeNum(curEpisodeSystem, curEpisodeRaw.toString())
                            val prio = when (curEpisodeSystem) {
                                "xmltv_ns" -> 2
                                "onscreen" -> 1
                                else -> 0
                            }
                            if (!parsedEp.isNullOrEmpty() && prio >= curEpisodeTagPriority) {
                                curEpisodeTag = parsedEp
                                curEpisodeTagPriority = prio
                            }
                            curEpisodeRaw.setLength(0)
                        }
                    }
                    if (activeTag == tagLower) {
                        activeField = null
                        activeTag = ""
                    }
                }
            }
        }

        private fun emitRow(row: EpgProgramEntity) {
            batch.add(row)
            if (batch.size >= batchSize) {
                pendingBatches.addLast(ArrayList(batch))
                batch.clear()
            }
        }

        private fun finishAndStats(): XmltvParseStats {
            if (invalidStarts > 0 && validStarts == 0) throw okio.IOException("Invalid XMLTV programme timestamps")
            for (open in openRows.values) {
                if (!emitDeduplicatedRow(
                        open.row.copy(endEpochSec = open.row.startEpochSec + 3600L, isEndTimeInferred = true),
                        open.rawSpelling,
                    )
                ) {
                    onOpenRowRejected(open)
                }
            }
            openRows.clear()
            for (tracker in targetSlotsById.values) {
                tracker.heldRow?.let { emitRow(it) }
                tracker.heldRow = null
            }
            targetSlotsById.clear()
            pendingRawSpellings.clear()
            pendingCatchupIds.clear()
            val orphanedUnmatched = pendingProgrammes.clearAndCount()
            skipped += orphanedUnmatched
            unmatchedChannel += orphanedUnmatched
            if (batch.isNotEmpty()) {
                pendingBatches.addLast(ArrayList(batch))
                batch.clear()
            }
            return XmltvParseStats(
                programsKept = kept,
                programsSkipped = skipped,
                programsParsedRaw = parsedRaw,
                programsUnmatchedChannel = unmatchedChannel,
                catchupIdsByProgramKey = catchupIdsByProgramKey,
                programsFanoutExtra = fanoutExtra,
            )
        }

        inline fun parseAll(crossinline onBatch: (List<EpgProgramEntity>) -> Unit): XmltvParseStats {
            val (effective, charReader) = prepareDecompressedCharReader()
            val innerCallbacks = buildCallbacks()
            val streamingCallbacks = object : XmltvPullCallbacks {
                override fun wantsText(): Boolean = innerCallbacks.wantsText()

                override fun shouldSkipElement(tagLower: String): Boolean = innerCallbacks.shouldSkipElement(tagLower)

                override fun onStartElement(
                    tagLower: String,
                    attrId: String?,
                    attrChannel: String?,
                    attrStart: String?,
                    attrStop: String?,
                    attrSrc: String?,
                    attrCatchupId: String?,
                    attrSystem: String?,
                ) = innerCallbacks.onStartElement(
                    tagLower,
                    attrId,
                    attrChannel,
                    attrStart,
                    attrStop,
                    attrSrc,
                    attrCatchupId,
                    attrSystem,
                )

                override fun onCharacters(text: String) = innerCallbacks.onCharacters(text)

                override fun onDiscardEntry() = innerCallbacks.onDiscardEntry()

                override fun onEndElement(tagLower: String) {
                    innerCallbacks.onEndElement(tagLower)
                    while (pendingBatches.isNotEmpty()) {
                        onBatch(pendingBatches.removeFirst())
                    }
                }
            }
            effective.use {
                PureXmltvPullParser(charReader).parse(streamingCallbacks)
            }
            val stats = finishAndStats()
            while (pendingBatches.isNotEmpty()) {
                onBatch(pendingBatches.removeFirst())
            }
            return stats
        }

        suspend fun parseAllAsync(onBatch: suspend (List<EpgProgramEntity>) -> Unit): XmltvParseStats {
            val (effective, charReader) = prepareDecompressedCharReader()
            val innerCallbacks = buildCallbacks()
            val stats = effective.use {
                val parser = PureXmltvPullParser(charReader)
                while (parser.parseStep(innerCallbacks)) {
                    while (pendingBatches.isNotEmpty()) {
                        onBatch(pendingBatches.removeFirst())
                    }
                }
                finishAndStats()
            }
            while (pendingBatches.isNotEmpty()) {
                onBatch(pendingBatches.removeFirst())
            }
            return stats
        }
    }

    fun parseXmltvTimestampOrNull(raw: String?): Long? {
        val text = raw?.trim().orEmpty()
        var length = 0
        while (length < text.length && text[length] in '0'..'9') length++
        if (length != 12 && length != 14) return null
        val year = parseIntFast(text, 0, 4)
        val month = parseIntFast(text, 4, 6)
        val day = parseIntFast(text, 6, 8)
        val hour = parseIntFast(text, 8, 10)
        val minute = parseIntFast(text, 10, 12)
        val second = if (length == 14) parseIntFast(text, 12, 14) else 0
        if (year < 1970 || month !in 1..12 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
            return null
        }
        val maxDay = daysInMonth(year, month)
        if (day !in 1..maxDay) return null

        val epochDays = civilDaysFromUnixEpoch(year, month, day)
        val baseUtcSec = (epochDays * 86_400L) + (hour * 3_600L) + (minute * 60L) + second

        val zone = text.substring(length).trimStart()
        if (zone.isEmpty()) return baseUtcSec
        if (zone[0] == '+' || zone[0] == '-') {
            val offset = if (zone.length == 6 && zone[3] == ':') zone.removeRange(3, 4) else zone
            if (offset.length != 5) return null
            val hh = parseIntFast(offset, 1, 3)
            val mm = parseIntFast(offset, 3, 5)
            if (hh !in 0..14 || mm !in 0..59 || (hh == 14 && mm > 0)) return null
            val offsetSec = (hh * 60L + mm) * 60L
            return if (zone[0] == '-') baseUtcSec + offsetSec else baseUtcSec - offsetSec
        }
        ZONE_ABBREVIATIONS[zone.uppercase()]?.let { return baseUtcSec - it * 60L }
        if (!ZONE_NAME_RE.matches(zone)) return null
        val named = lastNamedZone.takeIf { it.first == zone }
            ?: (zone to CatchupTemplateEngine.resolveCatchupServerTimeZone(zone)).also { lastNamedZone = it }
        return Instant.fromEpochSeconds(baseUtcSec).toLocalDateTime(TimeZone.UTC).toInstant(named.second).epochSeconds
    }

    fun parseXmltvTimestamp(raw: String?): Long = parseXmltvTimestampOrNull(raw) ?: Long.MIN_VALUE

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if ((year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)) 29 else 28
        else -> 0
    }

    private fun parseIntFast(s: String, start: Int, end: Int): Int {
        var acc = 0
        for (i in start until end) {
            val d = s[i] - '0'
            if (d !in 0..9) return -1
            acc = acc * 10 + d
        }
        return acc
    }

    /** Howard Hinnant civil-from-days inverse algorithm (exact Proleptic Gregorian, zero alloc). */
    private fun civilDaysFromUnixEpoch(yIn: Int, mIn: Int, d: Int): Long {
        val y = (if (mIn <= 2) yIn - 1 else yIn).toLong()
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153L * (if (mIn > 2) mIn - 3 else mIn + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146_097 + doe - 719_468
    }
}

/**
 * Incremental XMLTV channel-id -> playlist tvg-id alias resolution.
 */
class XmltvChannelAliasIndex(
    private val activeTvgIdsLower: Set<String>,
    private val displayNameToTvgIdLower: Map<String, String>,
    fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
    private val sourceLocalIds: Map<String, String> = emptyMap(),
) {
    private data class FallbackBinding(
        val targetTvgIdLower: String,
        val key: String,
        val rank: Int,
        val targetCountry: String?,
    )

    private val aliasMap = HashMap<String, MutableList<String>>()
    private val declaredChannelIds = HashSet<String>()
    private val candidateAliasesByXmltvId = HashMap<String, MutableSet<String>>()
    private val claimantsByTarget = HashMap<String, MutableSet<String>>()
    private val fallbackOwnerByTarget = HashMap<String, String>()
    private val tier1GrantedTargets = HashSet<String>()

    private val targetsByFallbackKey = HashMap<String, MutableList<FallbackBinding>>()
    private val bindingsByTarget = HashMap<String, List<FallbackBinding>>()
    private val xmltvClaimantsByKey = HashMap<String, MutableSet<String>>()
    private val xmltvCountryByClaimantKey = HashMap<Pair<String, String>, String?>()
    private val xmltvDeclaredCountryById = HashMap<String, String?>()
    private val tier2GrantByTarget = HashMap<String, String>()
    private val pendingFallbackTargets = HashSet<String>()
    private val negativeProgrammeCache = HashSet<String>()
    private val positiveProgrammeCache = HashMap<String, List<String>>()

    private companion object {
        const val MAX_NEGATIVE_CACHE_ENTRIES = 32_768
        const val MAX_POSITIVE_CACHE_ENTRIES = 32_768
    }

    private fun clearProgrammeCaches() {
        negativeProgrammeCache.clear()
        positiveProgrammeCache.clear()
    }

    val hasAliasesOrFallbacks: Boolean
        get() = displayNameToTvgIdLower.isNotEmpty() || targetsByFallbackKey.isNotEmpty()

    var isFinalized: Boolean = false
        private set

    init {
        for (id in activeTvgIdsLower) {
            aliasMap[id] = mutableListOf(id)
        }
        val representedTargets = HashSet<String>(fallbackTargets.size + activeTvgIdsLower.size)
        for (target in fallbackTargets) {
            if (target.tvgIdLower.isNotBlank() && representedTargets.add(target.tvgIdLower)) {
                registerFallbackTarget(target)
            }
        }
        for (id in activeTvgIdsLower) {
            if (id.isNotBlank() && !id.startsWith("dialbird-name:") && representedTargets.add(id)) {
                registerFallbackTarget(XmltvFallbackTarget(tvgIdLower = id, rawTvgId = id))
            }
        }
    }

    private fun registerFallbackTarget(target: XmltvFallbackTarget) {
        val groupCountry = CountryChannelFilter.detectFromGroup(target.rawGroup)
        val hasRealTvgId = !target.tvgIdLower.startsWith("dialbird-name:") &&
            !target.rawTvgId.startsWith("dialbird-name:", ignoreCase = true) &&
            (target.rawTvgId.isNotBlank() || target.tvgIdLower.isNotBlank())
        val rawIdSource = target.rawTvgId.ifBlank { target.tvgIdLower }
        val idNorm = if (hasRealTvgId) SmartChannelMapper.normalizeEpgIdentity(rawIdSource, groupCountry) else null
        val tvgNameNorm = if (target.tvgName.isNotBlank()) {
            SmartChannelMapper.normalizeEpgIdentity(target.tvgName, idNorm?.countryCode ?: groupCountry)
        } else {
            null
        }
        val titleNorm = if (target.title.isNotBlank()) {
            SmartChannelMapper.normalizeEpgIdentity(target.title, idNorm?.countryCode ?: tvgNameNorm?.countryCode ?: groupCountry)
        } else {
            null
        }
        val targetCountry = idNorm?.countryCode ?: tvgNameNorm?.countryCode ?: titleNorm?.countryCode ?: groupCountry

        val bestRankByKey = LinkedHashMap<String, Int>(6)
        fun recordKey(key: String?, rank: Int) {
            if (key.isNullOrEmpty()) return
            val prev = bestRankByKey[key]
            if (prev == null || rank < prev) bestRankByKey[key] = rank
        }
        recordKey(idNorm?.qualifiedKey, 1)
        recordKey(idNorm?.baseKey, 2)
        recordKey(tvgNameNorm?.qualifiedKey, 3)
        recordKey(titleNorm?.qualifiedKey, 3)
        recordKey(tvgNameNorm?.baseKey, 4)
        recordKey(titleNorm?.baseKey, 4)
        if (bestRankByKey.isEmpty()) return

        val list = bestRankByKey.entries
            .sortedBy { it.value }
            .map { (key, rank) ->
                FallbackBinding(
                    targetTvgIdLower = target.tvgIdLower,
                    key = key,
                    rank = rank,
                    targetCountry = targetCountry,
                )
            }
        bindingsByTarget[target.tvgIdLower] = list
        for (binding in list) {
            targetsByFallbackKey.getOrPut(binding.key) { ArrayList(2) }.add(binding)
        }
    }

    /** Records a `<channel id>`; after finalization a newly declared id revokes aliases that pointed at it. */
    fun declareChannel(idLower: String) {
        if (idLower.isEmpty()) return
        val newlyDeclared = declaredChannelIds.add(idLower)
        if (newlyDeclared) {
            clearProgrammeCaches()
        }
        if (isFinalized && newlyDeclared) {
            revokeTarget(idLower)
        }
        sourceLocalIds[idLower]?.let { target ->
            // The feed names this channel by its number, so a display-name guess must not add another.
            if (declaredChannelIds.add(target) && isFinalized) revokeTarget(target)
        }
        if (targetsByFallbackKey.isNotEmpty() && newlyDeclared) {
            val idNorm = SmartChannelMapper.normalizeEpgIdentity(idLower)
            xmltvDeclaredCountryById[idLower] = idNorm?.countryCode
            if (idNorm != null) {
                if (isFinalized) {
                    val affected = LinkedHashSet<String>()
                    recordXmltvFallbackIdentity(idLower, idNorm, affected)
                    if (affected.isNotEmpty()) {
                        for (t in affected) reconcileFallbackTarget(t)
                    }
                } else {
                    recordXmltvFallbackIdentity(idLower, idNorm, pendingFallbackTargets)
                }
            }
        }
    }

    /** Records one `<display-name>` of channel [channelIdLower]; resolves it immediately once finalized. */
    private val declaredDisplayNamesByChannelId = HashMap<String, MutableSet<String>>()

    fun isDeclaredDisplayNameOf(channelIdLower: String, rawSpelling: String): Boolean {
        val names = declaredDisplayNamesByChannelId[channelIdLower] ?: return false
        val rawLower = rawSpelling.trim().lowercase()
        return rawLower.isNotEmpty() && rawLower in names
    }

    fun addDisplayName(channelIdLower: String, displayName: String) {
        if (channelIdLower.isEmpty()) return
        val isActiveId = channelIdLower in activeTvgIdsLower
        val normDisp = if (isActiveId || displayNameToTvgIdLower.isNotEmpty()) {
            SmartChannelMapper.normalizeSearchBlob(displayName)
        } else {
            ""
        }
        if (isActiveId) {
            val rawLower = displayName.trim().lowercase()
            val set = declaredDisplayNamesByChannelId.getOrPut(channelIdLower) { HashSet(4) }
            if (rawLower.isNotEmpty()) set.add(rawLower)
            if (normDisp.isNotEmpty()) set.add(normDisp)
        } else if (displayNameToTvgIdLower.isNotEmpty()) {
            val mappedId = displayNameToTvgIdLower[normDisp]
            if (mappedId != null && mappedId != channelIdLower) {
                clearProgrammeCaches()
                candidateAliasesByXmltvId.getOrPut(channelIdLower) { LinkedHashSet() }.add(mappedId)
                val claimants = claimantsByTarget.getOrPut(mappedId) { HashSet() }
                claimants.add(channelIdLower)
                if (isFinalized) {
                    if (claimants.size > 1) {
                        revokeTarget(mappedId)
                    } else {
                        val fallbackOwner = fallbackOwnerByTarget[mappedId]
                        if (mappedId !in declaredChannelIds && (fallbackOwner == null || fallbackOwner == channelIdLower)) {
                            revokeTier2Target(mappedId)
                            tier1GrantedTargets.add(mappedId)
                            grant(channelIdLower, mappedId)
                        }
                    }
                }
            }
        }
        if (targetsByFallbackKey.isNotEmpty()) {
            val xmlIdCountry = xmltvDeclaredCountryById[channelIdLower]
            val dispNorm = SmartChannelMapper.normalizeEpgIdentity(displayName, fallbackCountry = xmlIdCountry)
            if (dispNorm != null) {
                if (isFinalized) {
                    val affected = LinkedHashSet<String>()
                    recordXmltvFallbackIdentity(channelIdLower, dispNorm, affected)
                    if (affected.isNotEmpty()) {
                        clearProgrammeCaches()
                        for (t in affected) reconcileFallbackTarget(t)
                    }
                } else {
                    val beforeSize = pendingFallbackTargets.size
                    recordXmltvFallbackIdentity(channelIdLower, dispNorm, pendingFallbackTargets)
                    if (pendingFallbackTargets.size != beforeSize) clearProgrammeCaches()
                }
            }
        }
    }

    private fun recordXmltvFallbackIdentity(
        xmltvIdLower: String,
        identity: NormalizedEpgIdentity,
        affectedTargetsOut: MutableSet<String>,
    ) {
        fun recordKey(key: String?) {
            if (key.isNullOrEmpty()) return
            val bindings = targetsByFallbackKey[key] ?: return
            val claimants = xmltvClaimantsByKey.getOrPut(key) { HashSet(2) }
            claimants.add(xmltvIdLower)
            val pair = xmltvIdLower to key
            val existingCountry = xmltvCountryByClaimantKey[pair]
            if (existingCountry == null && identity.countryCode != null) {
                xmltvCountryByClaimantKey[pair] = identity.countryCode
            } else if (!xmltvCountryByClaimantKey.containsKey(pair)) {
                xmltvCountryByClaimantKey[pair] = identity.countryCode
            }
            for (b in bindings) affectedTargetsOut.add(b.targetTvgIdLower)
        }
        recordKey(identity.qualifiedKey)
        recordKey(identity.baseKey)
    }

    /** Grants every unambiguous alias collected so far. Idempotent; called at the first `<programme>`. */
    fun finalizeAliases() {
        if (isFinalized) return
        isFinalized = true
        clearProgrammeCaches()
        for ((xmltvId, targets) in candidateAliasesByXmltvId) {
            for (target in targets) {
                if (target !in declaredChannelIds && claimantsByTarget[target]?.size == 1) {
                    tier1GrantedTargets.add(target)
                    grant(xmltvId, target)
                }
            }
        }
        if (pendingFallbackTargets.isNotEmpty()) {
            for (target in pendingFallbackTargets) {
                reconcileFallbackTarget(target)
            }
            pendingFallbackTargets.clear()
        }
    }

    private fun reconcileFallbackTarget(targetTvgIdLower: String) {
        if (targetTvgIdLower in declaredChannelIds || targetTvgIdLower in tier1GrantedTargets) {
            revokeTier2Target(targetTvgIdLower)
            return
        }
        val existingFallbackOwner = fallbackOwnerByTarget[targetTvgIdLower]
        val bindings = bindingsByTarget[targetTvgIdLower] ?: return

        var i = 0
        while (i < bindings.size) {
            val rank = bindings[i].rank
            val candidates = LinkedHashSet<String>(2)
            while (i < bindings.size && bindings[i].rank == rank) {
                val b = bindings[i]
                i++
                val claimants = xmltvClaimantsByKey[b.key] ?: continue
                if (claimants.size != 1) continue
                val xmltvId = claimants.first()
                if (xmltvId == targetTvgIdLower) continue
                val xmlCountry = xmltvCountryByClaimantKey[xmltvId to b.key]
                if (xmlCountry != null && b.targetCountry != null && xmlCountry != b.targetCountry) continue
                candidates.add(xmltvId)
            }
            if (candidates.size == 1) {
                val winner = candidates.first()
                if (existingFallbackOwner != null && existingFallbackOwner != winner) return
                val prev = tier2GrantByTarget[targetTvgIdLower]
                if (prev != winner) {
                    revokeTier2Target(targetTvgIdLower)
                    tier2GrantByTarget[targetTvgIdLower] = winner
                    grant(winner, targetTvgIdLower)
                }
                return
            }
            if (candidates.size > 1) {
                revokeTier2Target(targetTvgIdLower)
                return
            }
        }
        revokeTier2Target(targetTvgIdLower)
    }

    /** Alias targets granted for a declared XMLTV id (or the id itself when it is a playlist tvg-id). */
    fun aliasTargets(xmltvIdLower: String): List<String>? {
        val granted = aliasMap[xmltvIdLower]?.takeIf { it.isNotEmpty() }
        val local = sourceLocalIds[xmltvIdLower] ?: return granted
        return listOf(local)
    }

    private fun recordNegativeProgramme(chAttrLower: String): List<String>? {
        if (negativeProgrammeCache.size < MAX_NEGATIVE_CACHE_ENTRIES) {
            negativeProgrammeCache.add(chAttrLower)
        }
        return null
    }

    fun targetsForProgramme(chAttrLower: String): List<String>? {
        aliasTargets(chAttrLower)?.let { return it }
        if (chAttrLower.isEmpty() || chAttrLower in declaredChannelIds || chAttrLower in negativeProgrammeCache) return null
        positiveProgrammeCache[chAttrLower]?.let { return it }
        val candTarget = displayNameToTvgIdLower[chAttrLower]
            ?: displayNameToTvgIdLower[SmartChannelMapper.normalizeSearchBlob(chAttrLower)]
        if (candTarget != null) {
            // Allow an undeclared programme channel attribute that matches a declared active channel's
            // own <display-name> (e.g. <channel id="wfaa.us"><display-name>WFAA ABC 8</display-name></channel>
            // followed by <programme channel="WFAA ABC 8">), while still blocking unrelated hijack attempts
            // against declared or Tier-1-granted channels (P1-44).
            val ownNames = declaredDisplayNamesByChannelId[candTarget]
            if (ownNames != null &&
                (chAttrLower in ownNames || SmartChannelMapper.normalizeSearchBlob(chAttrLower) in ownNames)
            ) {
                return recordPositiveProgramme(chAttrLower, listOf(candTarget))
            }
            if (candTarget in declaredChannelIds || candTarget in tier1GrantedTargets) {
                return recordNegativeProgramme(chAttrLower)
            }
            val owner = fallbackOwnerByTarget[candTarget]
            if (owner == chAttrLower) return recordPositiveProgramme(chAttrLower, listOf(candTarget))
            if (owner == null && claimantsByTarget[candTarget].isNullOrEmpty()) {
                revokeTier2Target(candTarget)
                fallbackOwnerByTarget[candTarget] = chAttrLower
                return recordPositiveProgramme(chAttrLower, listOf(candTarget))
            }
            return recordNegativeProgramme(chAttrLower)
        }
        if (targetsByFallbackKey.isEmpty()) return recordNegativeProgramme(chAttrLower)
        val chNorm = SmartChannelMapper.normalizeEpgIdentity(chAttrLower) ?: return recordNegativeProgramme(chAttrLower)
        val matched = ArrayList<String>(2)
        val seen = HashSet<String>(4)
        for (key in listOfNotNull(chNorm.qualifiedKey, chNorm.baseKey)) {
            val bindings = targetsByFallbackKey[key] ?: continue
            for (b in bindings) {
                val t = b.targetTvgIdLower
                if (!seen.add(t)) continue
                if (t in declaredChannelIds || t in tier1GrantedTargets || t in tier2GrantByTarget) continue
                if (chNorm.countryCode != null && b.targetCountry != null && chNorm.countryCode != b.targetCountry) continue
                if (!claimantsByTarget[t].isNullOrEmpty()) continue
                val owner = fallbackOwnerByTarget[t]
                if (owner == chAttrLower) {
                    matched.add(t)
                } else if (owner == null) {
                    fallbackOwnerByTarget[t] = chAttrLower
                    matched.add(t)
                }
            }
            if (matched.isNotEmpty()) break
        }
        return matched.takeIf { it.isNotEmpty() }?.let { recordPositiveProgramme(chAttrLower, it) }
            ?: recordNegativeProgramme(chAttrLower)
    }

    /** True when an unresolved programme channel id could still gain an alias from a later `<channel>`. */
    fun mayResolveLater(chAttrLower: String): Boolean =
        chAttrLower.isNotEmpty() &&
            hasAliasesOrFallbacks &&
            chAttrLower !in declaredChannelIds &&
            chAttrLower !in activeTvgIdsLower

    private fun grant(xmltvId: String, target: String) {
        val list = aliasMap.getOrPut(xmltvId) { mutableListOf() }
        if (target !in list) list.add(target)
    }

    private fun recordPositiveProgramme(chAttrLower: String, targets: List<String>): List<String> {
        if (positiveProgrammeCache.size >= MAX_POSITIVE_CACHE_ENTRIES) positiveProgrammeCache.clear()
        positiveProgrammeCache[chAttrLower] = targets
        return targets
    }

    private fun revokeTier2Target(target: String) {
        val prevXmltvId = tier2GrantByTarget.remove(target) ?: return
        positiveProgrammeCache.clear()
        aliasMap[prevXmltvId]?.remove(target)
    }

    private fun revokeTarget(target: String) {
        clearProgrammeCaches()
        tier1GrantedTargets.remove(target)
        fallbackOwnerByTarget.remove(target)
        val claimants = claimantsByTarget[target]
        if (claimants != null) {
            for (claimant in claimants) {
                aliasMap[claimant]?.remove(target)
            }
        }
        revokeTier2Target(target)
    }
}

/**
 * Bounded holding area for in-window programmes whose `channel` id has not been declared yet.
 */
class PendingProgrammeBuffer(
    private val maxEntries: Int = 2_000,
    private val maxChars: Int = 2_000_000,
) {
    private val byChannel = HashMap<String, MutableList<EpgProgramEntity>>()
    private var entries = 0
    private var chars = 0

    fun isFull(): Boolean = entries >= maxEntries || chars >= maxChars

    fun add(channelIdLower: String, template: EpgProgramEntity): Boolean {
        val size = weight(template)
        if (entries + 1 > maxEntries || chars + size > maxChars) return false
        byChannel.getOrPut(channelIdLower) { ArrayList() }.add(template)
        entries++
        chars += size
        return true
    }

    fun drain(channelIdLower: String): List<EpgProgramEntity>? {
        val held = byChannel.remove(channelIdLower) ?: return null
        entries -= held.size
        for (p in held) chars -= weight(p)
        return held
    }

    fun clearAndCount(): Int {
        val n = entries
        byChannel.clear()
        entries = 0
        chars = 0
        return n
    }

    private fun weight(p: EpgProgramEntity): Int =
        p.title.length + p.subtitle.length + p.description.length + p.category.length +
            p.iconUrl.length + p.contentRating.length
}
