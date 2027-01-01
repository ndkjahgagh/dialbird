package com.dialbird.app.data.ingest

import androidx.room.useReaderConnection
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelGuideAliasRow
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.EpgProgramCoverageRow
import com.dialbird.app.data.db.EpgProgramDepthRow
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.db.UnchangedRows
import com.dialbird.app.data.db.commitStagedGuide
import com.dialbird.app.data.db.stageAgainstLive
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.Clock
import okio.HashingSink
import okio.IOException
import okio.blackholeSink
import okio.buffer
import okio.use
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

internal data class EpgSyncOutcome(
    val keptCount: Int,
    val etag: String,
    val lastModified: String,
    val errorMessage: String = "",
    val parsedRawCount: Int = 0,
    val unmatchedChannelCount: Int = 0,
    val epgConfigured: Boolean = false,
    val emptyFeedReturned: Boolean = false,
    /** New rows were published. [keptCount] alone cannot tell, because a failure reports the retained rows. */
    val committedNewPrograms: Boolean = false,
    /** T01: True when at least one refreshed feed was held back for severe coverage contraction. */
    val heldContraction: Boolean = false,
) {
    /** One broken secondary feed must not keep a source permanently due. */
    val guideAdvanced: Boolean get() = errorMessage.isBlank() || committedNewPrograms
}

internal data class FeedCoverageMetrics(
    val distinctStations: Int,
    val stationHours: Double,
    val programCount: Int,
    val fingerprint: String,
    val bodyDigest: String,
    val stationDigest: String = "",
    val stationIds: List<String> = emptyList(),
    val stationSketch: String = "",
)

/**
 * Streaming coverage accumulator measuring incoming breadth (distinct mapped stations) and horizon
 * coverage (clamped station-hours in the rolling guide window) BEFORE diffing against live rows,
 * so single-programme corrections on large feeds never look like contractions (`T01`).
 */
internal class IncomingCoverageAccumulator(
    private val windowStartSec: Long,
    private val windowEndSec: Long,
) {
    private val perStationClampedSec = HashMap<String, Long>()
    private var programCountInWindow: Int = 0
    private var totalProgramCount: Int = 0
    private var xorHash: Long = 0L
    private var sumHash: Long = 0L

    fun addBatch(batch: List<EpgProgramEntity>) {
        for (p in batch) {
            totalProgramCount++
            val rowHash = rowContentHash(p.tvgIdLower, p.startEpochSec, p.endEpochSec, p.title)
            xorHash = xorHash xor rowHash
            sumHash += rowHash
            val clampedStart = maxOf(p.startEpochSec, windowStartSec)
            val clampedEnd = minOf(p.endEpochSec, windowEndSec)
            if (clampedEnd > clampedStart) {
                programCountInWindow++
                val dur = clampedEnd - clampedStart
                perStationClampedSec[p.tvgIdLower] = (perStationClampedSec[p.tvgIdLower] ?: 0L) + dur
            }
        }
    }

    fun snapshot(): FeedCoverageMetrics {
        val maxStationSec = (windowEndSec - windowStartSec).coerceAtLeast(1L)
        val hours = perStationClampedSec.values.sumOf { sec ->
            sec.coerceAtMost(maxStationSec).toDouble() / 3600.0
        }
        val stations = perStationClampedSec.size
        val tenths = (hours * 10.0).roundToLong()
        val fp = "$stations:$programCountInWindow:$tenths"
        val digest = "${xorHash.toULong().toString(16)}:${sumHash.toULong().toString(16)}:$totalProgramCount"
        val sortedStations = perStationClampedSec.keys.sorted()
        val stationDigest = GuideCoverageGuard.computeStationDigest(sortedStations)
        val stationSketch = StationOverlapSketch.encode(sortedStations)
        return FeedCoverageMetrics(
            distinctStations = stations,
            stationHours = hours,
            programCount = programCountInWindow,
            fingerprint = fp,
            bodyDigest = digest,
            stationDigest = stationDigest,
            stationIds = if (stations <= StationOverlapSketch.EXACT_HASH_MAX_STATIONS) {
                sortedStations
            } else {
                emptyList()
            },
            stationSketch = stationSketch,
        )
    }

    companion object {
        private fun rowContentHash(tvgIdLower: String, startSec: Long, endSec: Long, title: String): Long {
            var h = -3750763034362895579L
            for (ch in tvgIdLower) {
                h = (h xor ch.code.toLong()) * 1099511628211L
            }
            h = (h xor 0x1FL) * 1099511628211L
            h = (h xor startSec) * 1099511628211L
            h = (h xor endSec) * 1099511628211L
            for (ch in title) {
                h = (h xor ch.code.toLong()) * 1099511628211L
            }
            return h
        }
    }
}

/**
 * Compact, fixed-size deterministic station-set overlap sketch (`T01`, B-H6):
 * - For `<= 64` distinct stations: stores `"e1:"` + Base64 of sorted distinct 64-bit hashes (<= 687 chars, 100% exact).
 * - For `> 64` distinct stations: stores `"m1:"` + Base64 of a 128-lane 32-bit MinHash over the **full**
 *   station universe (fixed 687 chars regardless of whether there are 100 or 100,000 stations).
 *
 * Eliminates both the alphabetical `.take(256)` prefix bias (false confirm & false hold) and the
 * `guide_health_v1.json` 256 KiB disk cliff.
 */
@OptIn(ExperimentalEncodingApi::class)
internal object StationOverlapSketch {
    const val EXACT_HASH_MAX_STATIONS: Int = 64
    const val MINHASH_LANES: Int = 128
    private const val EXACT_PREFIX = "e1:"
    private const val MINHASH_PREFIX = "m1:"

    private val LANE_SEEDS: LongArray = LongArray(MINHASH_LANES) { idx ->
        splitMix64((idx.toLong() + 1L) * -7046029254386353131L)
    }

    private fun splitMix64(x: Long): Long {
        var z = x + -7046029254386353131L
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    private fun stationHash64(stationId: String): Long {
        var h = -3750763034362895579L
        for (ch in stationId) {
            h = (h xor ch.code.toLong()) * 1099511628211L
        }
        return splitMix64(h)
    }

    private fun laneHash32(baseHash: Long, laneSeed: Long): Int {
        val mixed = splitMix64(baseHash xor laneSeed)
        return (mixed xor (mixed ushr 32)).toInt()
    }

    fun encode(distinctStations: Collection<String>): String {
        if (distinctStations.isEmpty()) return ""
        val hashes = HashSet<Long>(distinctStations.size.coerceAtLeast(1))
        for (id in distinctStations) {
            val clean = id.trim()
            if (clean.isNotEmpty()) hashes.add(stationHash64(clean))
        }
        if (hashes.isEmpty()) return ""
        return if (hashes.size <= EXACT_HASH_MAX_STATIONS) {
            val sorted = hashes.toLongArray().also { it.sort() }
            val bytes = ByteArray(sorted.size * 8)
            var off = 0
            for (v in sorted) {
                for (shift in 56 downTo 0 step 8) {
                    bytes[off++] = ((v ushr shift) and 0xFFL).toByte()
                }
            }
            EXACT_PREFIX + Base64.encode(bytes)
        } else {
            val lanes = computeMinHashFromBaseHashes(hashes)
            encodeMinHash(lanes)
        }
    }

    private fun computeMinHashFromBaseHashes(baseHashes: Iterable<Long>): IntArray {
        val mins = IntArray(MINHASH_LANES) { -1 } // 0xFFFFFFFF unsigned max
        for (h in baseHashes) {
            for (lane in 0 until MINHASH_LANES) {
                val v = laneHash32(h, LANE_SEEDS[lane])
                if (v.toUInt() < mins[lane].toUInt()) {
                    mins[lane] = v
                }
            }
        }
        return mins
    }

    private fun encodeMinHash(lanes: IntArray): String {
        val bytes = ByteArray(MINHASH_LANES * 4)
        var off = 0
        for (v in lanes) {
            bytes[off++] = ((v ushr 24) and 0xFF).toByte()
            bytes[off++] = ((v ushr 16) and 0xFF).toByte()
            bytes[off++] = ((v ushr 8) and 0xFF).toByte()
            bytes[off++] = (v and 0xFF).toByte()
        }
        return MINHASH_PREFIX + Base64.encode(bytes)
    }

    private fun decodeExact(sketch: String): LongArray? {
        if (!sketch.startsWith(EXACT_PREFIX)) return null
        val bytes = runCatching { Base64.decode(sketch.removePrefix(EXACT_PREFIX)) }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size % 8 != 0) return null
        val out = LongArray(bytes.size / 8)
        var off = 0
        for (i in out.indices) {
            var v = 0L
            for (shift in 56 downTo 0 step 8) {
                v = v or ((bytes[off++].toLong() and 0xFFL) shl shift)
            }
            out[i] = v
        }
        return out
    }

    private fun decodeMinHash(sketch: String): IntArray? {
        if (!sketch.startsWith(MINHASH_PREFIX)) return null
        val bytes = runCatching { Base64.decode(sketch.removePrefix(MINHASH_PREFIX)) }.getOrNull() ?: return null
        if (bytes.size != MINHASH_LANES * 4) return null
        val out = IntArray(MINHASH_LANES)
        var off = 0
        for (i in out.indices) {
            out[i] = ((bytes[off].toInt() and 0xFF) shl 24) or
                ((bytes[off + 1].toInt() and 0xFF) shl 16) or
                ((bytes[off + 2].toInt() and 0xFF) shl 8) or
                (bytes[off + 3].toInt() and 0xFF)
            off += 4
        }
        return out
    }

    /**
     * Returns `true` when estimated or exact overlap satisfies `|A ∩ B| >= 0.5 * max(|A|, |B|)`.
     * Uses exact sorted hash intersection for `e1:` vs `e1:`, and full-universe 128-lane MinHash
     * Jaccard conversion `|A ∩ B| = J * (|A| + |B|) / (1 + J)` for `m1:` comparisons.
     */
    fun hasMaterialOverlap(
        sketchA: String,
        countA: Int,
        sketchB: String,
        countB: Int,
    ): Boolean {
        if (countA <= 0 || countB <= 0 || sketchA.isBlank() || sketchB.isBlank()) return false
        val exactA = decodeExact(sketchA)
        val exactB = decodeExact(sketchB)
        if (exactA != null && exactB != null) {
            var i = 0
            var j = 0
            var overlap = 0
            while (i < exactA.size && j < exactB.size) {
                when {
                    exactA[i] == exactB[j] -> {
                        overlap++
                        i++
                        j++
                    }
                    exactA[i] < exactB[j] -> i++
                    else -> j++
                }
            }
            val denom = maxOf(exactA.size, exactB.size)
            return denom > 0 && overlap * 2 >= denom
        }
        val minA = decodeMinHash(sketchA) ?: exactA?.let { computeMinHashFromBaseHashes(it.asIterable()) } ?: return false
        val minB = decodeMinHash(sketchB) ?: exactB?.let { computeMinHashFromBaseHashes(it.asIterable()) } ?: return false
        var matches = 0
        for (lane in 0 until MINHASH_LANES) {
            if (minA[lane] == minB[lane]) matches++
        }
        if (matches <= 0) return false
        val jHat = matches.toDouble() / MINHASH_LANES.toDouble()
        val estOverlap = (jHat * (countA.toDouble() + countB.toDouble())) / (1.0 + jHat)
        return estOverlap * 2.0 >= maxOf(countA, countB).toDouble()
    }
}

/**
 * Pre-commit XMLTV / inline guide coverage invariant (`T01`).
 * Protects active listings and HTTP validators when a well-formed but severely incomplete guide
 * collapses either distinct mapped stations or populated station-hours by >50%, while allowing
 * legitimate single-programme corrections, group-filter/mapping changes, backup feed takeovers,
 * explicit user acceptance, and genuinely confirmed permanent contractions.
 */
internal object GuideCoverageGuard {
    const val MIN_BASELINE_STATIONS: Int = 10
    const val MIN_BASELINE_STATION_HOURS: Double = 24.0
    const val HELD_CONFIRMATION_MIN_AGE_MS: Long = 6L * 3_600_000L
    const val MAX_TRACKED_STATION_IDS: Int = 256

    sealed class Decision {
        data object Accept : Decision()
        data class Hold(
            val prevStations: Int,
            val prevStationHours: Double,
            val prevProgramCount: Int,
            val reason: String,
        ) : Decision()
    }

    fun computeMetricsFromRows(
        rows: List<EpgProgramCoverageRow>,
        windowStartSec: Long,
        windowEndSec: Long,
        activeTvgIdsLower: Set<String> = emptySet(),
    ): FeedCoverageMetrics {
        val perStationClampedSec = HashMap<String, Long>()
        var countInWindow = 0
        for (row in rows) {
            if (activeTvgIdsLower.isNotEmpty() && row.tvgIdLower !in activeTvgIdsLower) continue
            val clampedStart = maxOf(row.startEpochSec, windowStartSec)
            val clampedEnd = minOf(row.endEpochSec, windowEndSec)
            if (clampedEnd > clampedStart) {
                countInWindow++
                val dur = clampedEnd - clampedStart
                perStationClampedSec[row.tvgIdLower] = (perStationClampedSec[row.tvgIdLower] ?: 0L) + dur
            }
        }
        val maxStationSec = (windowEndSec - windowStartSec).coerceAtLeast(1L)
        val hours = perStationClampedSec.values.sumOf { sec ->
            sec.coerceAtMost(maxStationSec).toDouble() / 3600.0
        }
        val stations = perStationClampedSec.size
        val tenths = (hours * 10.0).roundToLong()
        val sortedStations = perStationClampedSec.keys.sorted()
        return FeedCoverageMetrics(
            distinctStations = stations,
            stationHours = hours,
            programCount = countInWindow,
            fingerprint = "$stations:$countInWindow:$tenths",
            bodyDigest = "",
            stationDigest = computeStationDigest(sortedStations),
            stationIds = if (stations <= StationOverlapSketch.EXACT_HASH_MAX_STATIONS) sortedStations else emptyList(),
            stationSketch = StationOverlapSketch.encode(sortedStations),
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun computeMappingSignature(
        includedGroupsJson: String?,
        activeTvgIdsLower: Collection<String>,
    ): String {
        val hashingSink = HashingSink.sha256(blackholeSink())
        hashingSink.buffer().use { sink ->
            sink.writeUtf8("t01-map-v1")
            sink.writeByte(0)
            sink.writeUtf8(includedGroupsJson.orEmpty())
            sink.writeByte(0)
            activeTvgIdsLower.asSequence().distinct().sorted().forEach { id ->
                sink.writeUtf8(id)
                sink.writeByte(0)
            }
            sink.flush()
        }
        return Base64.encode(hashingSink.hash.toByteArray())
    }

    fun isSevereContraction(
        prevStations: Int,
        prevStationHours: Double,
        incomingStations: Int,
        incomingStationHours: Double,
    ): Boolean {
        val stationContraction = prevStations >= MIN_BASELINE_STATIONS && incomingStations * 2 < prevStations
        val horizonContraction = prevStationHours >= MIN_BASELINE_STATION_HOURS && incomingStationHours * 2.0 < prevStationHours
        return stationContraction || horizonContraction
    }

    @OptIn(ExperimentalEncodingApi::class)
    fun computeStationDigest(sortedDistinctStations: Collection<String>): String {
        if (sortedDistinctStations.isEmpty()) return ""
        val hashingSink = HashingSink.sha256(blackholeSink())
        hashingSink.buffer().use { sink ->
            sink.writeUtf8("t01-stations-v1")
            sink.writeByte(0)
            for (id in sortedDistinctStations) {
                sink.writeUtf8(id)
                sink.writeByte(0)
            }
            sink.flush()
        }
        return Base64.encode(hashingSink.hash.toByteArray())
    }

    /**
     * T01: Requires non-empty tracked station identity and >= 50% station-set overlap between the
     * newly proposed reduction and the previously held candidate so disjoint partial feeds (e.g.
     * `news1` followed by `news2`) can never confirm each other.
     */
    fun hasMaterialStationOverlap(
        held: FeedGuideBaseline,
        incoming: FeedCoverageMetrics,
    ): Boolean {
        if (held.heldCandidateStations <= 0 || incoming.distinctStations <= 0) return false
        val hasHeldIdentity = held.heldCandidateStationSketch.isNotBlank() || held.heldCandidateStationIds.isNotEmpty()
        val hasIncomingIdentity = incoming.stationSketch.isNotBlank() || incoming.stationIds.isNotEmpty()
        if (!hasHeldIdentity || !hasIncomingIdentity) return false
        if (held.heldCandidateStationDigest.isNotBlank() &&
            incoming.stationDigest.isNotBlank() &&
            held.heldCandidateStationDigest == incoming.stationDigest
        ) {
            return true
        }
        if (held.heldCandidateStationSketch.isNotBlank() && incoming.stationSketch.isNotBlank()) {
            return StationOverlapSketch.hasMaterialOverlap(
                sketchA = held.heldCandidateStationSketch,
                countA = held.heldCandidateStations,
                sketchB = incoming.stationSketch,
                countB = incoming.distinctStations,
            )
        }
        val prevIds = held.heldCandidateStationIds
        val currIds = incoming.stationIds
        if (prevIds.isEmpty() || currIds.isEmpty()) return false
        // Legacy stationIds fallback only when untruncated; fail closed above MAX_TRACKED_STATION_IDS.
        if (maxOf(held.heldCandidateStations, incoming.distinctStations) > MAX_TRACKED_STATION_IDS) return false
        val prevSet = prevIds.toHashSet()
        var overlapCount = 0
        for (id in currIds) {
            if (id in prevSet) overlapCount++
        }
        val denom = maxOf(prevIds.size, currIds.size)
        return denom > 0 && overlapCount * 2 >= denom
    }

    fun isCompatibleHeldConfirmation(
        held: FeedGuideBaseline,
        incoming: FeedCoverageMetrics,
        incomingValidator: String,
        nowMs: Long,
    ): Boolean {
        if (!held.isHeld || held.heldCandidateFingerprint.isBlank()) return false
        if (held.heldCandidateStations > 0 &&
            held.heldCandidateStationSketch.isBlank() &&
            held.heldCandidateStationIds.isEmpty()
        ) {
            return false
        }
        if (!hasMaterialStationOverlap(held, incoming)) return false
        val ageElapsed = nowMs >= held.heldAtEpochMs && (nowMs - held.heldAtEpochMs) >= HELD_CONFIRMATION_MIN_AGE_MS
        val stationTol = maxOf(1, (held.heldCandidateStations * 0.10).toInt())
        val stationMatch = abs(incoming.distinctStations - held.heldCandidateStations) <= stationTol
        val hoursTol = maxOf(1.0, held.heldCandidateStationHours * 0.10)
        val hoursMatch = abs(incoming.stationHours - held.heldCandidateStationHours) <= hoursTol ||
            (ageElapsed && incoming.stationHours <= held.heldCandidateStationHours + hoursTol)
        if (!stationMatch || !hoursMatch) return false

        val validatorChanged = incomingValidator.isNotBlank() &&
            held.heldCandidateValidator.isNotBlank() &&
            incomingValidator != held.heldCandidateValidator
        val bodyChanged = incoming.bodyDigest.isNotBlank() &&
            held.heldCandidateBodyDigest.isNotBlank() &&
            incoming.bodyDigest != held.heldCandidateBodyDigest
        return ageElapsed || validatorChanged || bodyChanged
    }

    suspend fun evaluateFeedBeforeCommit(
        db: DialbirdDatabase,
        guideHealthStore: GuideHealthStore?,
        healthKey: String,
        liveSourceId: String,
        feedKey: Long,
        singleFeedSource: Boolean,
        activeTvgIdsLower: Set<String>,
        mappingSignature: String,
        covWinStartSec: Long,
        covWinEndSec: Long,
        windowHours: Int,
        incoming: FeedCoverageMetrics,
        incomingValidator: String,
        nowMs: Long,
    ): Decision {
        val feedKeyStr = feedKey.toString()
        if (guideHealthStore?.isFeedAcceptedByUser(healthKey, feedKeyStr) == true) {
            return Decision.Accept
        }
        val baseline = guideHealthStore?.getFeedBaseline(healthKey, feedKeyStr)
        if (baseline != null &&
            baseline.mappingSignature.isNotBlank() &&
            mappingSignature.isNotBlank() &&
            baseline.mappingSignature != mappingSignature
        ) {
            // Group filters, source config, or mapped lineup changed: invalidate baseline comparison.
            return Decision.Accept
        }
        var liveRows = db.epgProgramDao().listLiveWindowForFeed(liveSourceId, feedKey, covWinStartSec, covWinEndSec)
        if (liveRows.isEmpty() && singleFeedSource) {
            liveRows = db.epgProgramDao().listLiveWindowForSource(liveSourceId, covWinStartSec, covWinEndSec)
        }
        val liveMetrics = computeMetricsFromRows(liveRows, covWinStartSec, covWinEndSec, activeTvgIdsLower)
        val hasStoredBaseline = baseline != null &&
            (baseline.acceptedDistinctStations > 0 || baseline.acceptedStationHours > 0.0)
        val sameWindow = baseline == null || baseline.windowHours <= 0 || baseline.windowHours == windowHours
        val prevStations = if (hasStoredBaseline) {
            maxOf(liveMetrics.distinctStations, baseline!!.acceptedDistinctStations)
        } else {
            liveMetrics.distinctStations
        }
        val prevStationHours = if (hasStoredBaseline && sameWindow) {
            maxOf(liveMetrics.stationHours, baseline!!.acceptedStationHours)
        } else {
            liveMetrics.stationHours
        }
        val prevProgramCount = if (hasStoredBaseline && sameWindow) {
            maxOf(liveMetrics.programCount, baseline!!.acceptedProgramCount)
        } else {
            liveMetrics.programCount
        }
        if (!isSevereContraction(prevStations, prevStationHours, incoming.distinctStations, incoming.stationHours)) {
            return Decision.Accept
        }
        if (baseline != null && isCompatibleHeldConfirmation(baseline, incoming, incomingValidator, nowMs)) {
            return Decision.Accept
        }
        val reason = "Held guide contraction (${incoming.distinctStations}/$prevStations stations, " +
            "${incoming.stationHours.roundToLong()}h/${prevStationHours.roundToLong()}h)"
        return Decision.Hold(
            prevStations = prevStations,
            prevStationHours = prevStationHours,
            prevProgramCount = prevProgramCount,
            reason = reason,
        )
    }
}

/**
 * Coordinates per-URL origin-zone EPG security policy (`P0-08`), O(1)-RAM scope hashing (`P2-21`),
 * priority-aware multi-feed XMLTV commits (`P1-39`), and shared Stalker inline guide ingestion
 * (`P3-1`, `P3-2`).
 */
internal object EpgSyncCoordinator {

    private const val GUIDE_SEAM_TOLERANCE_SEC: Long = 60L
    private const val GUIDE_24H_HORIZON_SEC: Long = 86_400L
    private const val GUIDE_7D_HORIZON_SEC: Long = 7L * 86_400L
    private const val SINGLE_BLOCK_MIN_DURATION_SEC: Long = 12L * 3_600L
    internal const val MAX_NARROW_INVALIDATION_IDS: Int = 512

    @Volatile
    private var guideTvgIdsChangedListener: ((Set<String>) -> Unit)? = null

    private val _guideTvgIdsInvalidations = MutableSharedFlow<Set<String>>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Hot stream emitting changed `tvgIdLower` sets after guide commits (empty set = full refresh, Sec 8). */
    val guideTvgIdsInvalidations: SharedFlow<Set<String>> = _guideTvgIdsInvalidations.asSharedFlow()

    /** Registers a callback invoked with changed `tvgIdLower` sets after guide commits (empty set = full refresh). */
    fun setGuideTvgIdsChangedListener(listener: ((Set<String>) -> Unit)?) {
        guideTvgIdsChangedListener = listener
    }

    internal fun emitGuideTvgIdsChanged(changedTvgIds: Set<String>) {
        val normalized = if (changedTvgIds.isEmpty() || changedTvgIds.size > MAX_NARROW_INVALIDATION_IDS) {
            emptySet()
        } else {
            changedTvgIds
        }
        _guideTvgIdsInvalidations.tryEmit(normalized)
        guideTvgIdsChangedListener?.invoke(normalized)
    }

    /**
     * Collects distinct staged `tvgIdLower` values before commit when no rows were deleted/dropped
     * and the change set fits within [MAX_NARROW_INVALIDATION_IDS]; returns `emptySet()` to force a
     * full guide refresh whenever deletions or wide replacements occurred (Sec 8).
     */
    internal suspend fun collectNarrowChangedTvgIds(
        db: DialbirdDatabase,
        stagingSourceId: String,
        existingCount: Int,
        unchangedCount: Int,
    ): Set<String> {
        if (existingCount <= 0 || unchangedCount < existingCount) return emptySet()
        val out = LinkedHashSet<String>()
        db.useReaderConnection { conn ->
            conn.usePrepared(
                "SELECT DISTINCT tvgIdLower FROM epg_programs_staging WHERE sourceId = ? LIMIT ?",
            ) { stmt ->
                stmt.bindText(1, stagingSourceId)
                stmt.bindLong(2, (MAX_NARROW_INVALIDATION_IDS + 1).toLong())
                while (stmt.step()) {
                    val id = stmt.getText(0).trim().lowercase()
                    if (id.isNotEmpty()) out.add(id)
                    if (out.size > MAX_NARROW_INVALIDATION_IDS) return@usePrepared
                }
            }
        }
        return if (out.isEmpty() || out.size > MAX_NARROW_INVALIDATION_IDS) emptySet() else out
    }

    /**
     * Pure schedule-depth, single-block, and inferred-end classifier for Live Dispatcharr diagnostics.
     * Separates raw import row counts from on-now availability, immediate successor presence
     * (bridging <= 60s broadcast seams like Ch 35/313 without excusing 2h holes like Ch 181),
     * 24h continuous coverage, single-block placeholder stations, and inferred stop counts.
     */
    internal fun computeGuideDepthMetrics(
        rows: List<EpgProgramDepthRow>,
        nowEpochSec: Long,
    ): GuideDepthMetrics {
        if (rows.isEmpty()) return GuideDepthMetrics()
        val windowEndSec = nowEpochSec + GUIDE_7D_HORIZON_SEC
        val horizon24hSec = nowEpochSec + GUIDE_24H_HORIZON_SEC
        val byStation = HashMap<String, MutableList<EpgProgramDepthRow>>()
        var inferredEndCount = 0
        for (row in rows) {
            val station = row.tvgIdLower.trim()
            if (station.isEmpty() || row.endEpochSec <= row.startEpochSec) continue
            if (row.endEpochSec <= nowEpochSec || row.startEpochSec >= windowEndSec) continue
            if (row.isEndTimeInferred) inferredEndCount++
            byStation.getOrPut(station) { ArrayList(4) }.add(row)
        }
        var onNowCount = 0
        var hasImmediateNextCount = 0
        var continuous24hCount = 0
        var singleBlockStationCount = 0
        for (stationRows in byStation.values) {
            val sorted = if (stationRows.size > 1) {
                stationRows.sortedWith(compareBy<EpgProgramDepthRow> { it.startEpochSec }.thenBy { it.endEpochSec })
            } else {
                stationRows
            }
            val onNowRows = sorted.filter { it.startEpochSec <= nowEpochSec && nowEpochSec < it.endEpochSec }
            if (onNowRows.isNotEmpty()) {
                onNowCount++
                val hasImmediateNext = onNowRows.any { cur ->
                    val tEnd = cur.endEpochSec
                    val minNextStart = tEnd - GUIDE_SEAM_TOLERANCE_SEC
                    val maxNextStart = tEnd + GUIDE_SEAM_TOLERANCE_SEC
                    sorted.any { next ->
                        next !== cur &&
                            next.startEpochSec > cur.startEpochSec &&
                            next.endEpochSec > tEnd &&
                            next.startEpochSec in minNextStart..maxNextStart
                    }
                }
                if (hasImmediateNext) hasImmediateNextCount++
            }
            var coveredUntil = Long.MIN_VALUE
            for (row in sorted) {
                if (coveredUntil == Long.MIN_VALUE) {
                    if (row.startEpochSec <= nowEpochSec && row.endEpochSec > nowEpochSec) {
                        coveredUntil = row.endEpochSec
                    }
                } else if (row.startEpochSec <= coveredUntil + GUIDE_SEAM_TOLERANCE_SEC) {
                    if (row.endEpochSec > coveredUntil) coveredUntil = row.endEpochSec
                } else {
                    break
                }
                if (coveredUntil >= horizon24hSec) break
            }
            if (coveredUntil >= horizon24hSec) continuous24hCount++

            val isSingleBlock = sorted.size == 1 &&
                (sorted[0].endEpochSec - sorted[0].startEpochSec) >= SINGLE_BLOCK_MIN_DURATION_SEC
            if (isSingleBlock) singleBlockStationCount++
        }
        return GuideDepthMetrics(
            onNowCount = onNowCount,
            hasImmediateNextCount = hasImmediateNextCount,
            continuous24hCount = continuous24hCount,
            singleBlockStationCount = singleBlockStationCount,
            inferredEndCount = inferredEndCount,
        )
    }

    private fun isXmltvLimitExceeded(t: Throwable): Boolean {
        var cur: Throwable? = t
        var hops = 0
        while (cur != null && hops < 16) {
            if (cur is XmltvLimitExceededException) return true
            cur = cur.cause
            hops++
        }
        return false
    }

    /**
     * Computes a strict per-URL [IptvHttpClient.OriginZonePolicy] for an EPG fetch (`P0-08`):
     * - Public hostnames NEVER inherit `allowPrivateLan = true` from a LAN/local source, blocking
     *   DNS-rebinding and 302 cross-zone escapes onto the user's private LAN.
     * - Private-LAN hostnames require [allowLanForExplicitSource] == `true` and are pinned with
     *   `lanOnly = true` and `rootOriginHost = normalizedHost`.
     * - Returns `null` (fail-closed) when [candidateUrl] is unsafe or an unauthorized LAN address.
     */
    internal fun originZonePolicyForEpgUrl(
        candidateUrl: String,
        allowLanForExplicitSource: Boolean,
    ): IptvHttpClient.OriginZonePolicy? {
        val trimmed = candidateUrl.trim()
        if (trimmed.isEmpty() || !StreamUrlResolver.isSafeHttpUrl(trimmed)) return null
        val parsed = trimmed.toParsedHttpUrlOrNull() ?: return null
        val normHost = StreamUrlResolver.normalizeHost(parsed.host)
        val isLanHost = StreamUrlResolver.isPrivateLanHostString(normHost)
        return if (isLanHost) {
            if (!allowLanForExplicitSource) return null
            IptvHttpClient.OriginZonePolicy(
                allowPrivateLan = true,
                lanOnly = true,
                rootOriginHost = normHost,
            )
        } else {
            IptvHttpClient.OriginZonePolicy(
                allowPrivateLan = false,
                lanOnly = false,
                rootOriginHost = null,
            )
        }
    }

    internal fun guideAliases(channels: List<ChannelGuideAliasRow>): Map<String, String> {
        val aliases = hashMapOf<String, String>()
        val ambiguous = hashSetOf<String>()
        fun recordAlias(label: String, tvgIdLower: String) {
            val name = SmartChannelMapper.normalizeSearchBlob(label)
            if (name.none(Char::isLetter) || name.count(Char::isLetterOrDigit) < 2) return
            val previous = aliases[name]
            if (previous == null) {
                aliases[name] = tvgIdLower
            } else if (previous != tvgIdLower) {
                ambiguous.add(name)
            }
        }
        for (channel in channels) {
            if (channel.tvgIdLower.isEmpty()) continue
            recordAlias(channel.title, channel.tvgIdLower)
            if (channel.tvgName.isNotEmpty() && channel.tvgName != channel.title) {
                recordAlias(channel.tvgName, channel.tvgIdLower)
            }
        }
        ambiguous.forEach(aliases::remove)
        return aliases
    }

    /** XMLTV channel IDs that name a channel only within feeds belonging to its own source. */
    internal fun sourceLocalGuideIds(channels: List<ChannelGuideAliasRow>): Map<String, String> = buildMap {
        for (channel in channels) {
            val id = channel.sourceLocalId.trim().lowercase()
            if (id.isNotEmpty()) put(id, channel.tvgIdLower)
        }
    }

    internal fun guideFallbackTargets(channels: List<ChannelGuideAliasRow>): List<XmltvFallbackTarget> {
        if (channels.isEmpty()) return emptyList()
        val out = ArrayList<XmltvFallbackTarget>(channels.size)
        for (channel in channels) {
            if (channel.tvgIdLower.isEmpty()) continue
            val rawId = if (channel.tvgIdLower.startsWith("dialbird-name:")) "" else channel.tvgIdLower
            out.add(
                XmltvFallbackTarget(
                    tvgIdLower = channel.tvgIdLower,
                    rawTvgId = rawId,
                    title = channel.title,
                    tvgName = channel.tvgName,
                    rawGroup = channel.rawGroup,
                ),
            )
        }
        return out
    }

    /**
     * Streams the catalog portion of the EPG cache-scope digest directly through [HashingSink.sha256] (`P2-21`)
     * in O(1) memory, allowing callers (e.g. `syncExtraEpgSources`) to compute the 150k-ID/alias sort+hash once
     * and combine it per feed URL via [computeEpgScopeForCatalogHash].
     */
    @OptIn(ExperimentalEncodingApi::class)
    internal fun computeEpgCatalogScopeHash(
        day: Long,
        catchupDays: Int,
        ids: Set<String>,
        displayNameToTvgLower: Map<String, String>,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        catchupDaysById: Map<String, Int> = emptyMap(),
    ): String {
        val hashingSink = HashingSink.sha256(blackholeSink())
        hashingSink.buffer().use { sink ->
            fun add(s: String) {
                sink.writeUtf8(s)
                sink.writeByte(0)
            }
            add("v4-a7-cat")
            add(day.toString())
            if (catchupDaysById.isEmpty()) {
                add(catchupDays.toString())
            } else {
                add("per-id")
                catchupDaysById.entries.sortedBy { it.key }.forEach { (id, days) ->
                    add(id)
                    add(days.toString())
                }
            }
            ids.sorted().forEach(::add)
            displayNameToTvgLower.entries.sortedBy { it.key }.forEach { (name, id) ->
                add(name)
                add(id)
            }
            fallbackTargets
                .sortedBy { it.tvgIdLower }
                .forEach { t ->
                    add(t.tvgIdLower)
                    add(t.title)
                    add(t.tvgName)
                    add(t.rawGroup)
                }
            sink.flush()
        }
        return Base64.encode(hashingSink.hash.toByteArray())
    }

    @OptIn(ExperimentalEncodingApi::class)
    internal fun computeEpgScopeForCatalogHash(
        url: String,
        catalogScopeHash: String,
    ): String {
        val hashingSink = HashingSink.sha256(blackholeSink())
        hashingSink.buffer().use { sink ->
            sink.writeUtf8("v4-a7-url")
            sink.writeByte(0)
            sink.writeUtf8(url)
            sink.writeByte(0)
            sink.writeUtf8(catalogScopeHash)
            sink.writeByte(0)
            sink.flush()
        }
        return Base64.encode(hashingSink.hash.toByteArray())
    }

    /**
     * Streams the EPG cache-scope digest directly through [HashingSink.sha256] (`P2-21`) in O(1)
     * memory instead of materializing a 20–30 MiB intermediate `okio.Buffer` + `ByteArray`.
     */
    internal fun computeEpgScope(
        url: String,
        day: Long,
        catchupDays: Int,
        ids: Set<String>,
        displayNameToTvgLower: Map<String, String>,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        catchupDaysById: Map<String, Int> = emptyMap(),
    ): String = computeEpgScopeForCatalogHash(
        url = url,
        catalogScopeHash = computeEpgCatalogScopeHash(
            day = day,
            catchupDays = catchupDays,
            ids = ids,
            displayNameToTvgLower = displayNameToTvgLower,
            fallbackTargets = fallbackTargets,
            catchupDaysById = catchupDaysById,
        ),
    )

    private class GuideContractionHeldException(
        val decision: GuideCoverageGuard.Decision.Hold,
        val metrics: FeedCoverageMetrics,
        val validator: String,
        val feedUrl: String,
    ) : Exception(decision.reason)

    internal class GuideFeedHeldErrorException(message: String) : IOException(message)

    /**
     * Shared ingestion of a guide that comes from the server's own API, used by both EPG-only refresh and full
     * playlist sync (`P3-2`). [read] hands over rows of the staging source and returns how many there were.
     */
    internal suspend fun syncInlineGuideLocked(
        db: DialbirdDatabase,
        source: PlaylistSourceEntity,
        read: suspend (stagingId: String, onBatch: suspend (List<EpgProgramEntity>) -> Unit) -> Int,
        onFailure: () -> Unit = {},
        unavailableMessage: () -> String,
        guideHealthStore: GuideHealthStore? = null,
        activeTvgIdsLower: Set<String> = emptySet(),
        mappingSignature: String = "",
        futureHours: Int = 48,
        nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        guideShrankMessage: () -> String = { "Guide feed shrank unexpectedly. Existing guide retained." },
    ): EpgSyncOutcome {
        val stagingId = "${source.id}__staging"
        val unchanged = UnchangedRows()
        val nowEpochMs = nowMs()
        val nowSec = nowEpochMs / 1000L
        val covWinStart = nowSec - 3600L
        val covWinEnd = nowSec + futureHours.coerceAtLeast(1) * 3600L
        val covAcc = IncomingCoverageAccumulator(covWinStart, covWinEnd)
        return try {
            val existingCount = db.epgProgramDao().countForSource(source.id)
            db.epgProgramDao().deleteStagingBySource(stagingId)
            val totalInserted = read(stagingId) { chunk ->
                covAcc.addBatch(chunk)
                db.stageAgainstLive(source.id, stagingId, chunk, unchanged, liveEmpty = existingCount == 0)
            }
            if (totalInserted > 0) {
                val incomingMetrics = covAcc.snapshot()
                val decision = GuideCoverageGuard.evaluateFeedBeforeCommit(
                    db = db,
                    guideHealthStore = guideHealthStore,
                    healthKey = source.id,
                    liveSourceId = source.id,
                    feedKey = 0L,
                    singleFeedSource = true,
                    activeTvgIdsLower = activeTvgIdsLower,
                    mappingSignature = mappingSignature,
                    covWinStartSec = covWinStart,
                    covWinEndSec = covWinEnd,
                    windowHours = futureHours,
                    incoming = incomingMetrics,
                    incomingValidator = "",
                    nowMs = nowEpochMs,
                )
                if (decision is GuideCoverageGuard.Decision.Hold) {
                    db.epgProgramDao().deleteStagingBySource(stagingId)
                    guideHealthStore?.recordFeedHeld(
                        sourceId = source.id,
                        sourceName = source.name,
                        feedKey = "0",
                        prevAcceptedStations = decision.prevStations,
                        prevAcceptedStationHours = decision.prevStationHours,
                        prevAcceptedProgramCount = decision.prevProgramCount,
                        prevMappingSignature = mappingSignature,
                        prevWindowHours = futureHours,
                        candidateStations = incomingMetrics.distinctStations,
                        candidateStationHours = incomingMetrics.stationHours,
                        candidateProgramCount = incomingMetrics.programCount,
                        candidateFingerprint = incomingMetrics.fingerprint,
                        candidateValidator = "",
                        candidateBodyDigest = incomingMetrics.bodyDigest,
                        feedUrl = "",
                        reason = decision.reason,
                        candidateStationDigest = incomingMetrics.stationDigest,
                        candidateStationIds = incomingMetrics.stationIds,
                        candidateStationSketch = incomingMetrics.stationSketch,
                        nowMs = nowEpochMs,
                    )
                    return EpgSyncOutcome(
                        keptCount = existingCount,
                        etag = source.epgEtag,
                        lastModified = source.epgLastModified,
                        parsedRawCount = totalInserted,
                        epgConfigured = true,
                        errorMessage = guideShrankMessage(),
                        committedNewPrograms = false,
                        heldContraction = true,
                    )
                }
                val narrowChangedIds = collectNarrowChangedTvgIds(
                    db = db,
                    stagingSourceId = stagingId,
                    existingCount = existingCount,
                    unchangedCount = unchanged.count,
                )
                val committedChanged = db.commitStagedGuide(stagingId, source.id, mapOf(0L to unchanged)) {
                    db.epgProgramDao().commitStagingPrograms(stagingId, source.id, mapOf(0L to unchanged))
                }
                if (committedChanged) emitGuideTvgIdsChanged(narrowChangedIds)
                guideHealthStore?.recordFeedBaselineAccepted(
                    sourceId = source.id,
                    sourceName = source.name,
                    feedKey = "0",
                    distinctStations = incomingMetrics.distinctStations,
                    stationHours = incomingMetrics.stationHours,
                    programCount = incomingMetrics.programCount,
                    fingerprint = incomingMetrics.fingerprint,
                    mappingSignature = mappingSignature,
                    windowHours = futureHours,
                    nowMs = nowEpochMs,
                )
                EpgSyncOutcome(
                    keptCount = totalInserted,
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    parsedRawCount = totalInserted,
                    epgConfigured = true,
                    committedNewPrograms = true,
                )
            } else {
                db.epgProgramDao().deleteStagingBySource(stagingId)
                EpgSyncOutcome(
                    keptCount = db.epgProgramDao().countForSource(source.id),
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    parsedRawCount = 0,
                    epgConfigured = true,
                    emptyFeedReturned = true,
                    errorMessage = if (existingCount > 0 || source.lastSyncEpgCount > 0) unavailableMessage() else "",
                )
            }
        } catch (e: Exception) {
            withContext(NonCancellable) {
                runCatching { db.epgProgramDao().deleteStagingBySource(stagingId) }
                runCatching { db.epgProgramDao().deleteBySource(stagingId) }
            }
            if (e is CancellationException) throw e
            onFailure()
            EpgSyncOutcome(
                keptCount = db.epgProgramDao().countForSource(source.id),
                etag = source.epgEtag,
                lastModified = source.epgLastModified,
                epgConfigured = true,
                errorMessage = unavailableMessage(),
            )
        }
    }

    internal suspend fun syncEpgForSourceLocked(
        db: DialbirdDatabase,
        secretProvider: SourceSecretProvider,
        httpClient: IptvHttpClient,
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        epgUrls: List<String>,
        ua: String,
        activeTvgIdsLower: Set<String>,
        displayNameToTvgIdLower: Map<String, String>,
        fallbackTargets: List<XmltvFallbackTarget> = emptyList(),
        sourceLocalIds: Map<String, String>,
        maxCatchupDays: Int,
        futureHours: Int,
        preferredXtreamDnsIndex: Int = 0,
        catchupDaysById: Map<String, Int> = emptyMap(),
        lowMemoryDevice: Boolean = false,
        sharedScope: String? = null,
        retryOnTransientAbort: suspend (maxRetries: Int, block: suspend () -> Unit) -> Unit,
        providerError: (Throwable, SourceSecrets) -> String,
        emptyXmltvPreservedMessage: () -> String,
        readFeedValidators: () -> String,
        saveFeedValidators: (String) -> Unit,
        guideHealthStore: GuideHealthStore? = null,
        mappingSignature: String = "",
        nowMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
        guideShrankMessage: () -> String = { "Guide feed shrank unexpectedly. Existing guide retained." },
    ): EpgSyncOutcome {
        val existingCount = db.epgProgramDao().countForSource(source.id)
        if (epgUrls.isEmpty()) {
            return EpgSyncOutcome(
                keptCount = existingCount,
                etag = source.epgEtag,
                lastModified = source.epgLastModified,
                epgConfigured = false,
            )
        }
        if (activeTvgIdsLower.isEmpty() && displayNameToTvgIdLower.isEmpty() && fallbackTargets.isEmpty()) {
            return EpgSyncOutcome(
                keptCount = existingCount,
                etag = source.epgEtag,
                lastModified = source.epgLastModified,
                epgConfigured = true,
            )
        }

        val nowEpochMs = nowMs()
        val nowSec = nowEpochMs / 1000L
        val winStart = nowSec - (maxCatchupDays.coerceAtLeast(1) * 86_400L) - 14L * 3600L
        val winEnd = nowSec + futureHours * 3600L + 14L * 3600L
        val covWinStart = nowSec - 3600L
        val covWinEnd = nowSec + futureHours.coerceAtLeast(1) * 3600L
        val stagingId = "${source.id}__staging"
        val feedStagingId = "${source.id}__staging_feed"
        val keys = GuideFeedKeys.forSource(source.id, epgUrls)
        val pendingIds = LinkedHashMap<Long, Map<String, String>>()
        val unchanged = HashMap<Long, UnchangedRows>()
        val refreshedBodyKeys = LinkedHashSet<Long>()
        val succeededFeedKeys = LinkedHashSet<Long>()
        val acceptedBaselines = LinkedHashMap<Long, FeedCoverageMetrics>()
        var anyFeedHeld = false

        return runCatching {
            val singleFeed = epgUrls.size == 1
            val requestScope = computeEpgScope(
                url = epgUrls.joinToString("\n") + sharedScope?.let { "\ncontext=" + it }.orEmpty(),
                day = nowSec / 86_400L,
                catchupDays = maxCatchupDays,
                ids = if (sharedScope == null) activeTvgIdsLower else emptySet(),
                displayNameToTvgLower = displayNameToTvgIdLower,
                fallbackTargets = fallbackTargets,
                catchupDaysById = if (sharedScope == null) catchupDaysById else emptyMap(),
            ) + ":retention=$futureHours"
            val scope = if (singleFeed) requestScope else ""
            // Several feeds: the scope, then a "key, ETag, Last-Modified" line for each feed.
            val savedFeeds = if (singleFeed) emptyList() else readFeedValidators().split('\n')
            var reuseValidators = existingCount > 0 && requestScope == (if (singleFeed) secrets.epgCacheScope else savedFeeds[0])
            val feedValidators = LinkedHashMap<Long, String>()
            var latestEtag = source.epgEtag
            var latestLastMod = source.epgLastModified
            var totalKept = 0
            var totalParsedRaw = 0
            var totalUnmatchedChannel = 0
            var emptyXmltvFeedCount = 0
            var anyModified = false
            var anyFeedSucceeded = false
            val feedErrors = mutableListOf<String>()

            val baseSourceAllowsLan = StreamUrlResolver.isSourceConfiguredOnPrivateLan(
                SourceType.fromString(source.sourceType),
                secrets,
            )
            val explicitConfiguredEpgUrl = secrets.epgUrl.trim()

            suspend fun ingestModifiedFeed(
                condRes: ConditionalBufferedResult.Modified,
                targetStaging: String,
                promoteToParentStaging: Boolean,
                feedKey: Long,
                feedUrl: String,
                allowPrivateLan: Boolean,
            ): Pair<XmltvParseStats, FeedCoverageMetrics> {
                val lanPin = if (allowPrivateLan) {
                    feedUrl.toParsedHttpUrlOrNull()?.let { LanArtworkOriginPolicy.pinOf(it.host, it.port) }
                } else null
                val same = UnchangedRows()
                val covAcc = IncomingCoverageAccumulator(covWinStart, covWinEnd)
                val stats = condRes.response.use { resp ->
                    XmltvStreamParser.parseAndStreamBatchesAsync(
                        source = resp.source,
                        sourceId = targetStaging,
                        activeTvgIdsLower = activeTvgIdsLower,
                        windowStartEpochSec = winStart,
                        windowEndEpochSec = winEnd,
                        epgOffsetMinutes = 0, // Applied dynamically so offset tweaks don't need re-download
                        displayNameToTvgIdLower = displayNameToTvgIdLower,
                        batchSize = 500,
                        fallbackCharsetName = resp.charsetName,
                        fallbackTargets = fallbackTargets,
                        sourceLocalIds = sourceLocalIds,
                        deferCatchupPublication = true,
                        lanOrigin = lanPin,
                        catchupDaysById = catchupDaysById,
                        nowEpochSec = nowSec,
                        lowMemory = lowMemoryDevice,
                    ) { batch ->
                        covAcc.addBatch(batch)
                        db.stageAgainstLive(source.id, targetStaging, batch, same, feedKey, liveEmpty = existingCount == 0)
                    }
                }
                val incomingMetrics = covAcc.snapshot()
                val incomingValidator = "${condRes.etag.trim()}|${condRes.lastModified.trim()}"
                if (existingCount > 0) {
                    val decision = GuideCoverageGuard.evaluateFeedBeforeCommit(
                        db = db,
                        guideHealthStore = guideHealthStore,
                        healthKey = source.id,
                        liveSourceId = source.id,
                        feedKey = feedKey,
                        singleFeedSource = singleFeed,
                        activeTvgIdsLower = activeTvgIdsLower,
                        mappingSignature = mappingSignature,
                        covWinStartSec = covWinStart,
                        covWinEndSec = covWinEnd,
                        windowHours = futureHours,
                        incoming = incomingMetrics,
                        incomingValidator = incomingValidator,
                        nowMs = nowEpochMs,
                    )
                    if (decision is GuideCoverageGuard.Decision.Hold) {
                        db.epgProgramDao().deleteStagingBySource(targetStaging)
                        throw GuideContractionHeldException(
                            decision = decision,
                            metrics = incomingMetrics,
                            validator = incomingValidator,
                            feedUrl = feedUrl,
                        )
                    }
                }
                val validNonEmptyFeed = stats.programsKept > 0 || (existingCount == 0 && (stats.programsParsedRaw > 0 || stats.programsSkipped > 0))
                if (promoteToParentStaging) {
                    if (stats.programsKept > 0) {
                        // With a stored guide, a staged row can still lose its slot. The commit settles those overlaps.
                        if (existingCount == 0) db.epgProgramDao().removeLowerPriorityStagedListings(feedStagingId, stagingId)
                        db.epgProgramDao().promoteStagingFeed(feedStagingId, stagingId)
                    } else {
                        db.epgProgramDao().deleteStagingBySource(feedStagingId)
                    }
                }
                if (validNonEmptyFeed) {
                    succeededFeedKeys.add(feedKey)
                    refreshedBodyKeys.add(feedKey)
                }
                if (stats.programsKept > 0) {
                    pendingIds[feedKey] = stats.catchupIdsByProgramKey
                    unchanged[feedKey] = same
                }
                return stats to incomingMetrics
            }

            suspend fun commitStagedEpgLocked(stagedCount: Int): Int {
                if (stagedCount == 0) {
                    db.epgProgramDao().deleteStagingBySource(stagingId)
                    db.epgProgramDao().deleteStagingBySource(feedStagingId)
                    return 0
                }
                val narrowChangedIds = if (succeededFeedKeys.size == keys.size && !anyFeedHeld) {
                    collectNarrowChangedTvgIds(
                        db = db,
                        stagingSourceId = stagingId,
                        existingCount = existingCount,
                        unchangedCount = unchanged.values.sumOf { it.count },
                    )
                } else {
                    emptySet()
                }
                val committedChanged = db.commitStagedGuide(stagingId, source.id, unchanged, winStart, keys.values - refreshedBodyKeys) {
                    if (existingCount > 0) {
                        db.epgProgramDao().commitStagingProgramsPreservingUnrefreshed(
                            stagingSourceId = stagingId,
                            liveSourceId = source.id,
                            winStart = winStart,
                            winEnd = winEnd,
                            configuredKeys = keys.values.toList(),
                            partialRefresh = succeededFeedKeys.size < keys.size,
                            refreshedBodyKeys = refreshedBodyKeys.toList(),
                            unchanged = unchanged,
                        )
                    } else {
                        db.epgProgramDao().commitStagingPrograms(stagingId, source.id)
                    }
                }
                if (committedChanged) emitGuideTvgIdsChanged(narrowChangedIds)
                return db.epgProgramDao().countForSource(source.id)
            }

            suspend fun fetchAndStageFeedWithFallback(
                epgUrl: String,
                promoteToParentStaging: Boolean,
                commitSingleFeed: Boolean,
            ) {
                val targetStaging = if (promoteToParentStaging) feedStagingId else stagingId
                val feedKey = keys.getValue(epgUrl)
                val isExplicitUserUrl = explicitConfiguredEpgUrl.isNotEmpty() && epgUrl.trim() == explicitConfiguredEpgUrl
                val candidateUrls = buildList {
                    add(epgUrl)
                    if (SourceType.fromString(source.sourceType) == SourceType.XTREAM) {
                        val candidates = StreamUrlResolver.resolveXtreamBaseCandidates(secrets)
                        val fallbackIndices = if (preferredXtreamDnsIndex >= 0) {
                            (preferredXtreamDnsIndex + 1 until candidates.size) +
                                (0 until preferredXtreamDnsIndex.coerceAtMost(candidates.size))
                        } else {
                            candidates.indices.toList()
                        }
                        for (idx in fallbackIndices) {
                            if (idx != preferredXtreamDnsIndex) {
                                val alt = StreamUrlResolver.resolveEffectiveEpgUrlAtDnsIndex(source, secrets, idx)
                                // P0-08: Gate Xtream alt EPG URLs strictly by source LAN authorization.
                                val altAllowed = if (baseSourceAllowsLan || isExplicitUserUrl) {
                                    StreamUrlResolver.isSafeHttpUrl(alt)
                                } else {
                                    StreamUrlResolver.isPublicNonLanHttpUrl(alt)
                                }
                                if (alt.isNotBlank() && alt != epgUrl && altAllowed) {
                                    add(alt)
                                }
                            }
                        }
                    }
                }.distinct()

                val saved = savedFeeds.drop(1).map { it.split('\t') }.firstOrNull { it[0] == feedKey.toString() }
                val savedEtag = if (singleFeed) source.epgEtag else saved?.getOrNull(1).orEmpty()
                val savedLastModified = if (singleFeed) source.epgLastModified else saved?.getOrNull(2).orEmpty()
                // A feed that fails keeps its rows, so what is known about them still holds.
                if (reuseValidators) feedValidators[feedKey] = "$feedKey\t$savedEtag\t$savedLastModified"
                var lastErr: Exception? = null
                var heldCandidate: GuideContractionHeldException? = null
                for ((candIdx, candidateUrl) in candidateUrls.withIndex()) {
                    val usedBackup = candIdx > 0 || preferredXtreamDnsIndex > 0
                    val zonePolicy = originZonePolicyForEpgUrl(
                        candidateUrl = candidateUrl,
                        allowLanForExplicitSource = isExplicitUserUrl || baseSourceAllowsLan,
                    )
                    if (zonePolicy == null) {
                        lastErr = IOException("Blocked unsafe or unauthorized private-LAN EPG URL")
                        continue
                    }
                    val headers = StreamUrlResolver.safeCustomHeadersForUrl(candidateUrl, secrets)
                    val sendValidators = reuseValidators && !usedBackup
                    try {
                        retryOnTransientAbort(if (candIdx == 0) 2 else 1) {
                            db.epgProgramDao().deleteStagingBySource(targetStaging)
                            when (val condRes = httpClient.openStreamConditionalBufferedAsync(
                                url = candidateUrl,
                                userAgent = ua,
                                headers = headers,
                                etag = if (sendValidators) savedEtag else "",
                                lastModified = if (sendValidators) savedLastModified else "",
                                longGuideImport = true,
                                allowPrivateLan = zonePolicy.allowPrivateLan,
                                zonePolicy = zonePolicy,
                            )) {
                                ConditionalBufferedResult.NotModified -> {
                                    anyFeedSucceeded = true
                                    succeededFeedKeys.add(feedKey)
                                }
                                is ConditionalBufferedResult.Modified -> {
                                    val (stats, incomingMetrics) = ingestModifiedFeed(
                                        condRes,
                                        targetStaging,
                                        promoteToParentStaging,
                                        feedKey,
                                        feedUrl = candidateUrl,
                                        allowPrivateLan = zonePolicy.allowPrivateLan,
                                    )
                                    val kept = if (commitSingleFeed) {
                                        commitStagedEpgLocked(stats.programsKept)
                                    } else {
                                        stats.programsKept
                                    }
                                    if (stats.programsKept > 0) {
                                        acceptedBaselines[feedKey] = incomingMetrics
                                    }
                                    anyFeedSucceeded = true
                                    anyModified = true
                                    // Lower feeds only hold what this one left free, so they are read again too.
                                    reuseValidators = false
                                    if (!usedBackup && feedKey in refreshedBodyKeys) {
                                        feedValidators[feedKey] = "$feedKey\t${condRes.etag}\t${condRes.lastModified}"
                                    } else if (stats.programsKept > 0) {
                                        feedValidators.remove(feedKey)
                                    }
                                    latestEtag = if (singleFeed && !usedBackup) condRes.etag else ""
                                    latestLastMod = if (singleFeed && !usedBackup) condRes.lastModified else ""
                                    if (stats.programsKept == 0 && stats.programsParsedRaw == 0 && stats.programsSkipped == 0) {
                                        emptyXmltvFeedCount++
                                    }
                                    totalParsedRaw += stats.programsParsedRaw
                                    totalUnmatchedChannel += stats.programsUnmatchedChannel
                                    totalKept += kept
                                }
                            }
                        }
                        return
                    } catch (held: GuideContractionHeldException) {
                        runCatching { withContext(NonCancellable) { db.epgProgramDao().deleteStagingBySource(targetStaging) } }
                        if (heldCandidate == null) heldCandidate = held
                        lastErr = held
                    } catch (exc: Exception) {
                        runCatching { withContext(NonCancellable) { db.epgProgramDao().deleteStagingBySource(targetStaging) } }
                        if (exc is CancellationException) throw exc
                        if (isXmltvLimitExceeded(exc)) throw exc
                        lastErr = exc
                    }
                }
                if (heldCandidate != null) {
                    // Record held state only after backup candidate URLs also failed to deliver healthy coverage.
                    anyFeedHeld = true
                    guideHealthStore?.recordFeedHeld(
                        sourceId = source.id,
                        sourceName = source.name,
                        feedKey = feedKey.toString(),
                        prevAcceptedStations = heldCandidate.decision.prevStations,
                        prevAcceptedStationHours = heldCandidate.decision.prevStationHours,
                        prevAcceptedProgramCount = heldCandidate.decision.prevProgramCount,
                        prevMappingSignature = mappingSignature,
                        prevWindowHours = futureHours,
                        candidateStations = heldCandidate.metrics.distinctStations,
                        candidateStationHours = heldCandidate.metrics.stationHours,
                        candidateProgramCount = heldCandidate.metrics.programCount,
                        candidateFingerprint = heldCandidate.metrics.fingerprint,
                        candidateValidator = heldCandidate.validator,
                        candidateBodyDigest = heldCandidate.metrics.bodyDigest,
                        feedUrl = heldCandidate.feedUrl,
                        reason = heldCandidate.decision.reason,
                        candidateStationDigest = heldCandidate.metrics.stationDigest,
                        candidateStationIds = heldCandidate.metrics.stationIds,
                        candidateStationSketch = heldCandidate.metrics.stationSketch,
                        nowMs = nowEpochMs,
                    )
                    throw GuideFeedHeldErrorException(guideShrankMessage())
                }
                if (lastErr != null) throw lastErr
            }

            if (singleFeed) {
                val feedRes = runCatching {
                    fetchAndStageFeedWithFallback(
                        epgUrl = epgUrls.single(),
                        promoteToParentStaging = false,
                        commitSingleFeed = true,
                    )
                }
                feedRes.onFailure { exc ->
                    runCatching { withContext(NonCancellable) { db.epgProgramDao().deleteStagingBySource(stagingId) } }
                    if (exc is CancellationException) throw exc
                    feedErrors.add(providerError(exc, secrets))
                }
                // This commit removed the rows of any other feed.
                if (totalKept > 0 && readFeedValidators().isNotEmpty()) saveFeedValidators("")
            } else {
                try {
                    db.epgProgramDao().deleteStagingBySource(stagingId)
                    db.epgProgramDao().deleteStagingBySource(feedStagingId)
                    for (epgUrl in keys.keys) {
                        val feedRes = runCatching {
                            fetchAndStageFeedWithFallback(
                                epgUrl = epgUrl,
                                promoteToParentStaging = true,
                                commitSingleFeed = false,
                            )
                        }
                        feedRes.onFailure { exc ->
                            runCatching { withContext(NonCancellable) { db.epgProgramDao().deleteStagingBySource(feedStagingId) } }
                            if (exc is CancellationException) throw exc
                            feedErrors.add(providerError(exc, secrets))
                        }
                    }
                    totalKept = commitStagedEpgLocked(totalKept)
                    if (totalKept > 0) saveFeedValidators((listOf(requestScope) + feedValidators.values).joinToString("\n"))
                } catch (c: CancellationException) {
                    runCatching {
                        withContext(NonCancellable) {
                            db.epgProgramDao().deleteStagingBySource(stagingId)
                            db.epgProgramDao().deleteStagingBySource(feedStagingId)
                        }
                    }
                    throw c
                }
            }

            if (totalKept > 0) {
                for ((fk, metrics) in acceptedBaselines) {
                    guideHealthStore?.recordFeedBaselineAccepted(
                        sourceId = source.id,
                        sourceName = source.name,
                        feedKey = fk.toString(),
                        distinctStations = metrics.distinctStations,
                        stationHours = metrics.stationHours,
                        programCount = metrics.programCount,
                        fingerprint = metrics.fingerprint,
                        mappingSignature = mappingSignature,
                        windowHours = futureHours,
                        nowMs = nowEpochMs,
                    )
                }
                // Publish in reverse feed-priority order so higher-priority feeds win any legacy fallback lookup (P1-39).
                val orderedPendingIds = LinkedHashMap<Long, Map<String, String>>(pendingIds.size)
                for (fk in keys.values.reversed()) {
                    pendingIds[fk]?.let { orderedPendingIds[fk] = it }
                }
                StreamUrlResolver.publishProgrammeIds(source.id, orderedPendingIds)
                val partialSuccess = emptyXmltvFeedCount > 0 || feedErrors.isNotEmpty() || anyFeedHeld
                val latestEpgSecrets = secretProvider.getSecrets(source.id)
                if (!partialSuccess && scope != latestEpgSecrets.epgCacheScope) {
                    secretProvider.setSecrets(source.id, latestEpgSecrets.copy(epgCacheScope = scope))
                }
                val warnMsg = feedErrors.firstOrNull()
                    ?: if (emptyXmltvFeedCount > 0 && existingCount > 0) emptyXmltvPreservedMessage() else ""
                EpgSyncOutcome(
                    keptCount = totalKept,
                    committedNewPrograms = true,
                    etag = if (partialSuccess) source.epgEtag else latestEtag,
                    lastModified = if (partialSuccess) source.epgLastModified else latestLastMod,
                    errorMessage = warnMsg,
                    parsedRawCount = totalParsedRaw,
                    unmatchedChannelCount = totalUnmatchedChannel,
                    epgConfigured = true,
                    emptyFeedReturned = emptyXmltvFeedCount > 0,
                    heldContraction = anyFeedHeld,
                )
            } else if (!anyModified && anyFeedSucceeded && feedErrors.isEmpty() && !anyFeedHeld) {
                EpgSyncOutcome(
                    keptCount = existingCount,
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    epgConfigured = true,
                )
            } else {
                val warnMsg = feedErrors.firstOrNull()
                    ?: if (existingCount > 0) emptyXmltvPreservedMessage() else ""
                EpgSyncOutcome(
                    keptCount = existingCount,
                    etag = source.epgEtag,
                    lastModified = source.epgLastModified,
                    errorMessage = warnMsg,
                    parsedRawCount = totalParsedRaw,
                    unmatchedChannelCount = totalUnmatchedChannel,
                    epgConfigured = true,
                    emptyFeedReturned = emptyXmltvFeedCount > 0,
                    heldContraction = anyFeedHeld,
                )
            }
        }.getOrElse { exc ->
            withContext(NonCancellable) {
                runCatching { db.epgProgramDao().deleteStagingBySource(feedStagingId) }
                runCatching { db.epgProgramDao().deleteStagingBySource(stagingId) }
                runCatching { db.epgProgramDao().deleteBySource(feedStagingId) }
                runCatching { db.epgProgramDao().deleteBySource(stagingId) }
            }
            if (exc is CancellationException) throw exc
            val safeErr = providerError(exc, secrets)
            EpgSyncOutcome(
                keptCount = existingCount,
                etag = source.epgEtag,
                lastModified = source.epgLastModified,
                errorMessage = safeErr,
                epgConfigured = true,
            )
        }
    }
}
