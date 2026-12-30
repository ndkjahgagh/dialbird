package com.dialbird.app.localmedia

import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.recording.MultipartTimeline
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Parsed title, cut/edition, release metadata, and optional multipart suffix for a local video filename. */
data class ParsedVideoIdentity(
    val title: String,
    val normalizedWorkKey: String,
    val cutLabel: String = "",
    val resolutionTag: String = "",
    val year: Int? = null,
    val partKind: String? = null,
    val partNumber: Int? = null,
)

/** Resolved logical local edition produced by [LocalMultipartResolver] before Room persistence. */
data class ResolvedLocalEdition(
    val title: String,
    val workGroupKey: String,
    val cutLabel: String,
    val year: Int?,
    val orderedParts: List<LocalMediaAssetEntity>,
    val matchConfidence: String,
    val availabilityStatus: String,
)

/**
 * Thread-safe wrapper over Dialbird's existing [MultipartTimeline] mapping between
 * `(partAssetId, partPositionMs)` and logical title time for multi-file local editions (G01).
 */
class LocalMultipartTimeline(
    val partAssetIds: List<String>,
    initialPartDurationsMs: LongArray = LongArray(partAssetIds.size.coerceAtLeast(1)) { -1L },
) {
    private val timeline = MultipartTimeline(
        if (initialPartDurationsMs.size == partAssetIds.size && initialPartDurationsMs.isNotEmpty()) {
            initialPartDurationsMs
        } else {
            LongArray(partAssetIds.size.coerceAtLeast(1)) { idx ->
                if (idx < initialPartDurationsMs.size) initialPartDurationsMs[idx] else -1L
            }
        },
    )

    val partCount: Int
        get() = partAssetIds.size

    fun indexOfPart(partAssetId: String): Int = partAssetIds.indexOf(partAssetId)

    fun updatePartDuration(partAssetId: String, durationMs: Long) {
        val idx = indexOfPart(partAssetId)
        if (idx >= 0) timeline.updatePartDuration(idx, durationMs)
    }

    fun updatePartDuration(partIndex: Int, durationMs: Long) {
        timeline.updatePartDuration(partIndex, durationMs)
    }

    fun syncFromPartDurations(partDurationsMs: List<Long>) {
        timeline.syncFromPartDurations(partDurationsMs)
    }

    fun knownTitlePositionMsOrNull(partAssetId: String, partPositionMs: Long): Long? {
        val idx = indexOfPart(partAssetId)
        if (idx < 0) return null
        return timeline.cumulativePositionMsOrNull(idx, partPositionMs)
    }

    fun totalDurationMs(): Long = timeline.totalDurationMs()

    fun resolvePartAndOffset(titlePositionMs: Long): Pair<String, Long>? {
        val (idx, offset) = timeline.resolvePartAndOffset(titlePositionMs) ?: return null
        val assetId = partAssetIds.getOrNull(idx) ?: return null
        return assetId to offset
    }

    fun resolveRelativeJump(
        currentPartAssetId: String,
        currentPartPosMs: Long,
        deltaMs: Long,
    ): Pair<String, Long>? {
        val curIdx = indexOfPart(currentPartAssetId)
        if (curIdx < 0) return null
        val (nextIdx, nextPos) = timeline.resolveRelativeJump(curIdx, currentPartPosMs, deltaMs)
        val nextAssetId = partAssetIds.getOrNull(nextIdx) ?: return null
        return nextAssetId to nextPos
    }
}

/**
 * Kodi-inspired verified multi-file stacking and cut/edition separator (G01).
 *
 * - Stacks verified sequential parts (`CD1`/`CD2`, `Part 1`/`Part 2`, `Pt1`/`Pt2`, `Disc 1`/`Disc 2`, `Disk 1`/`Disk 2`)
 *   within the same directory, base title, cut, and resolution into ONE logical edition.
 * - Keeps distinct cuts (`Theatrical`, `Extended`, `Director's Cut`, `Unrated`, `IMAX`, `Remastered`,
 *   and distinct resolution cuts such as `2160p` vs `1080p`) as separate editions.
 */
object LocalMultipartResolver {
    private val json = Json { ignoreUnknownKeys = true }

    private val MULTIPART_SUFFIX_RE = Regex(
        """^(.*?)[\s._\-(\[]+(cd|part|pt|disc|disk)[\s._\-]?0*([1-9]\d?)[\])]?$""",
        RegexOption.IGNORE_CASE,
    )

    private val TRAILING_RELEASE_RE = Regex(
        """^(.*?)[\s._\-(\[]+(2160p|1080p|720p|576p|480p|4k|uhd|hdr10plus|hdr10|hdr|dv|bluray|blu-ray|bdrip|brrip|remux|webrip|web-dl|webdl|hdtv|dvdrip|x264|x265|h264|h265|hevc|av1|10bit|aac|ac3|eac3|dts|truehd|atmos)[\])]?$""",
        RegexOption.IGNORE_CASE,
    )

    private val YEAR_BRACKET_RE = Regex("""^(.*?)[\s._\-]+[\[(]((?:19|20)\d{2})[\])]\s*$""")
    private val YEAR_TRAIL_RE = Regex("""^(.*?)[\s._\-]+((?:19|20)\d{2})\s*$""")

    private data class CutRule(val label: String, val regex: Regex)

    private val CUT_RULES: List<CutRule> = listOf(
        CutRule("Director's Cut", Regex("""(?:^|[\s._\-(\[])(director'?s[\s._\-]+cut|director[\s._\-]+cut)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Theatrical", Regex("""(?:^|[\s._\-(\[])(theatrical(?:[\s._\-]+(?:cut|edition|version))?)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Extended", Regex("""(?:^|[\s._\-(\[])(extended(?:[\s._\-]+(?:cut|edition|version))?)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Unrated", Regex("""(?:^|[\s._\-(\[])(unrated(?:[\s._\-]+(?:cut|edition|version))?)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("IMAX", Regex("""(?:^|[\s._\-(\[])(imax(?:[\s._\-]+(?:enhanced|edition|version))?)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Remastered", Regex("""(?:^|[\s._\-(\[])((?:4k[\s._\-]+)?remastered)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Final Cut", Regex("""(?:^|[\s._\-(\[])(final[\s._\-]+cut)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Ultimate Cut", Regex("""(?:^|[\s._\-(\[])(ultimate[\s._\-]+(?:cut|edition))(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Special Edition", Regex("""(?:^|[\s._\-(\[])(special[\s._\-]+edition)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Open Matte", Regex("""(?:^|[\s._\-(\[])(open[\s._\-]+matte)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
        CutRule("Redux", Regex("""(?:^|[\s._\-(\[])(redux)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)),
    )

    private val RESOLUTION_RE = Regex("""(?:^|[\s._\-(\[])(2160p|1080p|720p|4k)(?:[\])]|[\s._\-]|$)""", RegexOption.IGNORE_CASE)

    fun encodePartAssetIds(partAssetIds: List<String>): String =
        json.encodeToString(partAssetIds)

    fun decodePartAssetIds(rawJson: String): List<String> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || trimmed == "[]") return emptyList()
        return runCatching { json.decodeFromString<List<String>>(trimmed) }.getOrDefault(emptyList())
    }

    /** Creates a [LocalMultipartTimeline] for an edition's ordered parts and optional known part durations. */
    fun createTimeline(
        partAssetIds: List<String>,
        partDurationsMs: LongArray = LongArray(partAssetIds.size.coerceAtLeast(1)) { -1L },
    ): LocalMultipartTimeline = LocalMultipartTimeline(partAssetIds, partDurationsMs)

    /** Parses a video filename into display title, normalized work key, cut label, resolution, year, and part index. */
    fun parseVideoIdentity(fileName: String): ParsedVideoIdentity {
        val rawStem = LocalMediaPathUtils.stemOf(fileName).ifBlank { fileName.trim() }
        var working = rawStem.trim()

        // Step 1: Strip trailing release/codec metadata while capturing resolution tag.
        var resolutionTag = ""
        RESOLUTION_RE.find(working)?.let { m ->
            val rawRes = m.groupValues[1].lowercase()
            resolutionTag = if (rawRes == "4k") "2160p" else rawRes
        }

        // Step 2: Detect multipart marker at the end of stem (optionally preceded by stripping trailing release tags).
        var partKind: String? = null
        var partNumber: Int? = null
        val directPart = MULTIPART_SUFFIX_RE.matchEntire(working)
        if (directPart != null && directPart.groupValues[1].isNotBlank()) {
            working = directPart.groupValues[1].trimEnd(' ', '.', '_', '-', '(', '[')
            partKind = normalizePartKind(directPart.groupValues[2])
            partNumber = directPart.groupValues[3].toIntOrNull()
        } else {
            val strippedForPart = stripTrailingReleaseTags(working)
            val strippedPart = MULTIPART_SUFFIX_RE.matchEntire(strippedForPart)
            if (strippedPart != null && strippedPart.groupValues[1].isNotBlank()) {
                working = strippedPart.groupValues[1].trimEnd(' ', '.', '_', '-', '(', '[')
                partKind = normalizePartKind(strippedPart.groupValues[2])
                partNumber = strippedPart.groupValues[3].toIntOrNull()
            } else {
                working = strippedForPart
            }
        }

        // Also strip any trailing release tags exposed after removing the multipart suffix (e.g. Movie.1080p.CD1).
        working = stripTrailingReleaseTags(working)

        // Step 3: Extract explicit cut/edition labels (keeping remaining text for title).
        val foundCuts = ArrayList<String>()
        for (rule in CUT_RULES) {
            val m = rule.regex.find(working)
            if (m != null) {
                val matchedGroup = m.groups[1] ?: continue
                val before = working.substring(0, matchedGroup.range.first)
                val after = working.substring(matchedGroup.range.last + 1)
                val candidateRemainder = cleanDelimiters("$before $after")
                // Only extract cut label if non-empty title remains (so a movie literally titled "Unrated.mkv" keeps its title).
                if (candidateRemainder.isNotBlank()) {
                    foundCuts.add(rule.label)
                    working = candidateRemainder
                }
            }
        }

        // Step 4: Extract trailing year when non-empty title precedes it.
        var year: Int? = null
        YEAR_BRACKET_RE.matchEntire(working)?.let { m ->
            if (m.groupValues[1].isNotBlank()) {
                year = m.groupValues[2].toIntOrNull()
                working = m.groupValues[1]
            }
        }
        if (year == null) {
            YEAR_TRAIL_RE.matchEntire(working)?.let { m ->
                if (m.groupValues[1].isNotBlank()) {
                    year = m.groupValues[2].toIntOrNull()
                    working = m.groupValues[1]
                }
            }
        }

        val cleanTitle = cleanTitleDisplay(working).ifBlank { cleanTitleDisplay(rawStem).ifBlank { fileName } }
        val normWork = LocalMediaPathUtils.normalizeMatchKey(cleanTitle)
        val workGroupKey = buildString {
            append(normWork)
            if (year != null) {
                append(':')
                append(year)
            }
        }
        return ParsedVideoIdentity(
            title = cleanTitle,
            normalizedWorkKey = workGroupKey,
            cutLabel = foundCuts.joinToString(" · "),
            resolutionTag = resolutionTag,
            year = year,
            partKind = partKind,
            partNumber = partNumber,
        )
    }

    /**
     * Resolves video assets across one or more directories into logical [ResolvedLocalEdition]s.
     * Assets in different directories are NEVER stacked together.
     */
    fun resolveEditions(videoAssets: List<LocalMediaAssetEntity>): List<ResolvedLocalEdition> {
        if (videoAssets.isEmpty()) return emptyList()
        val byDir = videoAssets.groupBy { LocalMediaPathUtils.parentDirectoryOf(it.relativePath) }
        val out = ArrayList<ResolvedLocalEdition>()
        for ((_, dirAssets) in byDir.entries.sortedBy { it.key }) {
            out.addAll(resolveDirectoryEditions(dirAssets))
        }
        return out
    }

    /** Resolves video assets within a single parent directory into stacked multipart or single-file editions. */
    fun resolveDirectoryEditions(videosInDir: List<LocalMediaAssetEntity>): List<ResolvedLocalEdition> {
        if (videosInDir.isEmpty()) return emptyList()

        val parsedItems = videosInDir.map { asset ->
            ParsedAsset(asset = asset, identity = parseVideoIdentity(asset.fileName))
        }

        // Determine which (workGroupKey, explicitCutLabel) groups have multiple distinct resolution cuts
        // (e.g., Movie 2160p.mkv vs Movie 1080p.mkv) so resolution is promoted into cutLabel cleanly.
        val resolutionsByWorkAndCut = HashMap<Pair<String, String>, MutableSet<String>>()
        for (item in parsedItems) {
            if (item.identity.resolutionTag.isNotEmpty()) {
                resolutionsByWorkAndCut
                    .getOrPut(item.identity.normalizedWorkKey to item.identity.cutLabel) { LinkedHashSet() }
                    .add(item.identity.resolutionTag)
            }
        }

        fun effectiveCutLabel(id: ParsedVideoIdentity): String {
            val distinctResolutions = resolutionsByWorkAndCut[id.normalizedWorkKey to id.cutLabel].orEmpty()
            val includeResolution = distinctResolutions.size > 1 && id.resolutionTag.isNotEmpty()
            return when {
                id.cutLabel.isNotEmpty() && includeResolution -> "${id.cutLabel} · ${id.resolutionTag}"
                id.cutLabel.isNotEmpty() -> id.cutLabel
                includeResolution -> id.resolutionTag
                else -> ""
            }
        }

        // Group potential multipart candidates strictly by (workGroupKey, cutLabel, resolutionTag, partKind).
        // Ambiguous assets never auto-stack with others.
        val multipartBuckets = LinkedHashMap<MultipartBucketKey, MutableList<ParsedAsset>>()
        val standalone = ArrayList<ParsedAsset>()

        for (item in parsedItems) {
            val id = item.identity
            val isAmbiguousAsset = item.asset.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS
            if (!isAmbiguousAsset && id.partKind != null && id.partNumber != null) {
                val key = MultipartBucketKey(
                    workGroupKey = id.normalizedWorkKey,
                    cutLabel = effectiveCutLabel(id),
                    resolutionTag = id.resolutionTag,
                    partKind = id.partKind,
                )
                multipartBuckets.getOrPut(key) { ArrayList() }.add(item)
            } else {
                standalone.add(item)
            }
        }

        val editions = ArrayList<ResolvedLocalEdition>()

        for ((key, bucket) in multipartBuckets) {
            val sorted = bucket.sortedWith(compareBy<ParsedAsset> { it.identity.partNumber ?: Int.MAX_VALUE }.thenBy { it.asset.relativePath })
            val partNumbers = sorted.mapNotNull { it.identity.partNumber }
            val hasUniqueSequentialParts = sorted.size >= 2 &&
                partNumbers.size == sorted.size &&
                partNumbers == (1..sorted.size).toList()

            if (hasUniqueSequentialParts) {
                val first = sorted.first().identity
                val parts = sorted.map { it.asset }
                editions.add(
                    ResolvedLocalEdition(
                        title = first.title,
                        workGroupKey = first.normalizedWorkKey,
                        cutLabel = key.cutLabel,
                        year = first.year,
                        orderedParts = parts,
                        matchConfidence = LocalMediaEditionEntity.CONFIDENCE_MULTIPART,
                        availabilityStatus = aggregateAvailability(parts),
                    ),
                )
            } else {
                // Non-sequential or single-part or duplicate part number: do not silently stack!
                val duplicatePartNumbers = partNumbers.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
                for (item in sorted) {
                    val isDupPart = item.identity.partNumber in duplicatePartNumbers
                    val availability = if (isDupPart) {
                        LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS
                    } else {
                        item.asset.availabilityStatus
                    }
                    val confidence = if (isDupPart || availability == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS) {
                        LocalMediaEditionEntity.CONFIDENCE_AMBIGUOUS
                    } else {
                        LocalMediaEditionEntity.CONFIDENCE_EXACT
                    }
                    editions.add(
                        ResolvedLocalEdition(
                            title = item.identity.title,
                            workGroupKey = item.identity.normalizedWorkKey,
                            cutLabel = key.cutLabel,
                            year = item.identity.year,
                            orderedParts = listOf(item.asset),
                            matchConfidence = confidence,
                            availabilityStatus = availability,
                        ),
                    )
                }
            }
        }

        for (item in standalone) {
            val isAmbiguous = item.asset.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS
            editions.add(
                ResolvedLocalEdition(
                    title = item.identity.title,
                    workGroupKey = item.identity.normalizedWorkKey,
                    cutLabel = effectiveCutLabel(item.identity),
                    year = item.identity.year,
                    orderedParts = listOf(item.asset),
                    matchConfidence = if (isAmbiguous) {
                        LocalMediaEditionEntity.CONFIDENCE_AMBIGUOUS
                    } else {
                        LocalMediaEditionEntity.CONFIDENCE_EXACT
                    },
                    availabilityStatus = item.asset.availabilityStatus,
                ),
            )
        }

        return editions.sortedWith(
            compareBy<ResolvedLocalEdition>({ it.title.lowercase() }, { it.cutLabel.lowercase() }, { it.orderedParts.firstOrNull()?.relativePath ?: "" }),
        )
    }

    private fun aggregateAvailability(parts: List<LocalMediaAssetEntity>): String {
        if (parts.any { it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS }) {
            return LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS
        }
        if (parts.any { it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED }) {
            return LocalMediaAssetEntity.AVAILABILITY_DISCONNECTED
        }
        if (parts.any { it.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_MISSING }) {
            return LocalMediaAssetEntity.AVAILABILITY_MISSING
        }
        return LocalMediaAssetEntity.AVAILABILITY_AVAILABLE
    }

    private fun normalizePartKind(raw: String): String = when (raw.lowercase()) {
        "cd" -> "cd"
        "part", "pt" -> "part"
        "disc", "disk" -> "disc"
        else -> raw.lowercase()
    }

    private fun stripTrailingReleaseTags(stem: String): String {
        var cur = stem.trim()
        while (true) {
            val m = TRAILING_RELEASE_RE.matchEntire(cur) ?: break
            val head = m.groupValues[1].trimEnd(' ', '.', '_', '-', '(', '[')
            if (head.isBlank()) break
            cur = head
        }
        return cur
    }

    private fun cleanDelimiters(text: String): String {
        val sb = StringBuilder(text.length)
        var prevSpace = false
        for (c in text) {
            if (c == '(' || c == ')' || c == '[' || c == ']') {
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else if (c.isWhitespace()) {
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else {
                sb.append(c)
                prevSpace = false
            }
        }
        return sb.toString().trim().trim('-', '.', '_', ' ')
    }

    private fun cleanTitleDisplay(raw: String): String {
        val sb = StringBuilder(raw.length)
        var prevSpace = false
        for (i in raw.indices) {
            val c = raw[i]
            val isDelimiter = c == '.' || c == '_' || c == ' ' || c == '\t' ||
                c == '(' || c == ')' || c == '[' || c == ']' ||
                (c == '-' && (i == 0 || i == raw.lastIndex || raw[i - 1].isWhitespace() || raw[i + 1].isWhitespace()))
            if (isDelimiter) {
                if (!prevSpace && sb.isNotEmpty()) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else {
                sb.append(c)
                prevSpace = false
            }
        }
        return sb.toString().trim()
    }

    private data class ParsedAsset(
        val asset: LocalMediaAssetEntity,
        val identity: ParsedVideoIdentity,
    )

    private data class MultipartBucketKey(
        val workGroupKey: String,
        val cutLabel: String,
        val resolutionTag: String,
        val partKind: String,
    )
}
