package com.dialbird.app.vm.ux

import com.dialbird.app.ContinueWatchingSource
import com.dialbird.app.MainUiState
import com.dialbird.app.UnifiedContinueWatchingItem
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexRouteTier
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.data.db.LocalMediaEditionEntity
import com.dialbird.app.data.db.LocalMediaRootEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.WorkCopyGroupingDao
import com.dialbird.app.data.db.WorkCopyGroupingOverrideEntity
import com.dialbird.app.localmedia.LocalMediaEditionWithDetails
import com.dialbird.app.localmedia.decodeExternalIdsJson
import com.dialbird.app.player.PlaybackConstants
import com.dialbird.app.recording.Recording
import com.dialbird.app.vm.OfflineDownloadPolicy
import com.dialbird.app.vm.ProfileController
import kotlin.math.abs

/** Playable copy provider categories unified above provider-specific keys (G02). */
enum class WorkCopySourceKind {
    PLEX,
    JELLYFIN,
    LOCAL_FILE,
    OFFLINE_DOWNLOAD,
    SAVED_RECORDING,
    IPTV_VOD,
}

/** Confirmed availability status for a copy option in the work chooser (G02). */
enum class WorkCopyAvailability {
    AVAILABLE,
    OFFLINE_ONLY,
    UNAVAILABLE,
    RESTRICTED,
}

/**
 * Immutable playable copy representation preserving its own provider ownership, edition,
 * route availability, conversion state, and independent resume position (G02).
 */
data class WorkCopyOption(
    val copyKey: String,
    val workGroupKey: String,
    val sourceKind: WorkCopySourceKind,
    val accountScope: String,
    val itemId: String,
    val mediaSourceId: String = "",
    val editionLabel: String = "",
    val title: String,
    val durationMs: Long = 0L,
    val resumePositionMs: Long = 0L,
    val available: WorkCopyAvailability = WorkCopyAvailability.AVAILABLE,
    val requiresConversion: Boolean = false,
    val conversionSummary: String = "",
    val connectionCostRank: Int = 2,
    val qualityRank: Int = 0,
    val isPreferredSource: Boolean = false,
    val exclusionReason: String = "",
    val timelineVerifiedCompatible: Boolean = false,
    val isManualGrouped: Boolean = false,
    val lastVerifiedEpochMs: Long = 0L,
    val externalIds: Map<String, String> = emptyMap(),
    val underlyingItem: UnifiedContinueWatchingItem? = null,
    val posterUrl: String = "",
    val profileId: String = "",
    val hasCaptions: Boolean = false,
    val hasAudioDescription: Boolean = false,
    val availableCapacity: Boolean = true,
)

/**
 * Grouped logical work containing one or more copies ranked deterministically with an explanation
 * of the strongest constraint that excluded a more desirable copy (G02).
 */
data class UnifiedWorkCopyGroup(
    val workGroupKey: String,
    val title: String,
    val editionLabel: String = "",
    val primaryCopy: WorkCopyOption,
    val copies: List<WorkCopyOption>,
    val highestExcludedReason: String = "",
    val hasMultipleCopies: Boolean = copies.size > 1,
    val isManuallyGrouped: Boolean = false,
    val posterUrl: String = primaryCopy.posterUrl,
)

/**
 * Pure, KMP-safe grouping, deterministic ranking, timeline-compatibility verification, and
 * reversible manual override persistence for the cross-provider Work Copy Chooser (G02).
 */
object WorkCopyGroupingService {
    private const val TIMELINE_COMPAT_TOLERANCE_MS: Long = 5_000L

    private val IMDB_GUID_RE = Regex("""(?:imdb://|agents\.imdb://)(tt\d+)""", RegexOption.IGNORE_CASE)
    private val TMDB_GUID_RE = Regex(
        """(?:tmdb://|themoviedb://|agents\.themoviedb://)(?:(movie|tv)/)?(\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val TVDB_GUID_RE = Regex(
        """(?:tvdb://|thetvdb://|agents\.thetvdb://)(?:(series|movie)/)?(\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val IMDB_VALUE_RE = Regex("""^tt\d+$""", RegexOption.IGNORE_CASE)
    private val NUMERIC_OR_TYPED_ID_RE = Regex("""^(?:(?:movie|tv|series):)?\d+$""", RegexOption.IGNORE_CASE)

    /**
     * Extracts reliable cross-provider external identifiers (`imdb`, `tmdb`, `tvdb`) from a raw
     * provider GUID string (such as a Plex `guid`). Never returns local or title-derived IDs.
     */
    fun extractReliableExternalIds(rawGuid: String): Map<String, String> {
        val trimmed = rawGuid.trim()
        if (trimmed.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(3)
        IMDB_GUID_RE.find(trimmed)?.let { m ->
            out["imdb"] = m.groupValues[1].lowercase()
        }
        TMDB_GUID_RE.find(trimmed)?.let { m ->
            val kindPrefix = m.groupValues[1].lowercase()
            val num = m.groupValues[2]
            out["tmdb"] = if (kindPrefix.isNotEmpty()) "$kindPrefix:$num" else num
        }
        TVDB_GUID_RE.find(trimmed)?.let { m ->
            val kindPrefix = m.groupValues[1].lowercase()
            val num = m.groupValues[2]
            out["tvdb"] = if (kindPrefix.isNotEmpty()) "$kindPrefix:$num" else num
        }
        return out
    }

    /**
     * Sanitizes external identifier maps to verified cross-provider namespaces (`imdb`, `tmdb`, `tvdb`).
     */
    fun normalizeReliableExternalIds(raw: Map<String, String>): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>(raw.size)
        for ((k, v) in raw) {
            val cleanVal = v.trim().substringBefore('?').trim().lowercase()
            if (cleanVal.isEmpty()) continue
            when (k.trim().lowercase()) {
                "imdb", "imdb_id", "imdbid" -> {
                    val matched = if (IMDB_VALUE_RE.matches(cleanVal)) {
                        cleanVal
                    } else {
                        IMDB_GUID_RE.find(cleanVal)?.groupValues?.get(1)?.lowercase()
                    }
                    if (!matched.isNullOrEmpty()) out["imdb"] = matched
                }
                "tmdb", "tmdb_id", "tmdbid" -> {
                    val matched = if (NUMERIC_OR_TYPED_ID_RE.matches(cleanVal)) {
                        cleanVal
                    } else {
                        TMDB_GUID_RE.find(cleanVal)?.let { m ->
                            val kind = m.groupValues[1].lowercase()
                            val num = m.groupValues[2]
                            if (kind.isNotEmpty()) "$kind:$num" else num
                        }
                    }
                    if (!matched.isNullOrEmpty()) out["tmdb"] = matched
                }
                "tvdb", "tvdb_id", "tvdbid" -> {
                    val matched = if (NUMERIC_OR_TYPED_ID_RE.matches(cleanVal)) {
                        cleanVal
                    } else {
                        TVDB_GUID_RE.find(cleanVal)?.let { m ->
                            val kind = m.groupValues[1].lowercase()
                            val num = m.groupValues[2]
                            if (kind.isNotEmpty()) "$kind:$num" else num
                        }
                    }
                    if (!matched.isNullOrEmpty()) out["tvdb"] = matched
                }
            }
        }
        return out
    }

    /**
     * Returns true ONLY when transferring a resume position from [fromCopy] to [toCopy] is
     * timeline-verified safe:
     * - Never transfers to or from a [WorkCopySourceKind.SAVED_RECORDING] (ads / pre-roll / edits).
     * - Never transfers across different editions (e.g. Theatrical vs Extended).
     * - Requires BOTH copies to be explicitly timeline-verified compatible and duration-consistent.
     */
    fun canOfferResumeTransfer(
        fromCopy: WorkCopyOption,
        toCopy: WorkCopyOption,
    ): Boolean {
        if (fromCopy.copyKey == toCopy.copyKey) return false
        if (fromCopy.resumePositionMs <= 0L) return false
        if (fromCopy.sourceKind == WorkCopySourceKind.SAVED_RECORDING ||
            toCopy.sourceKind == WorkCopySourceKind.SAVED_RECORDING
        ) {
            return false
        }
        if (!fromCopy.timelineVerifiedCompatible || !toCopy.timelineVerifiedCompatible) return false
        val fromEdition = fromCopy.editionLabel.trim().lowercase()
        val toEdition = toCopy.editionLabel.trim().lowercase()
        if (fromEdition != toEdition) return false
        if (fromCopy.durationMs > 0L && toCopy.durationMs > 0L) {
            if (abs(fromCopy.durationMs - toCopy.durationMs) > TIMELINE_COMPAT_TOLERANCE_MS) return false
        }
        return true
    }

    /**
     * Projects [copies] into deterministically grouped and ranked [UnifiedWorkCopyGroup]s.
     *
     * Enforces all G02 invariants:
     * 1. Pre-projection isolation: restricted, wrong-profile, or disallowed copies are dropped
     *    BEFORE grouping, title/artwork projection, copy counts, or exclusion hints.
     * 2. Reliable grouping: merges ONLY via explicit non-separated manual override, matching
     *    reliable external ID (`imdb`/`tmdb`/`tvdb`) with compatible copy type, or verified
     *    same-account offline download route for the same provider item. Never merges by title
     *    or duration alone, and always keeps `SAVED_RECORDING` timeline-incompatible.
     * 3. Deterministic ranking with `copyKey` tie-breaker so input list reordering never flips
     *    the winning copy or group order.
     */
    fun projectWorkCopyGroups(
        profileId: String,
        copies: List<WorkCopyOption>,
        overrides: List<WorkCopyGroupingOverrideEntity> = emptyList(),
        preferredSourceOrder: List<WorkCopySourceKind> = emptyList(),
        allowsCopy: (WorkCopyOption) -> Boolean = { true },
        requiredEditionLabel: String = "",
        requireCaptions: Boolean = false,
        requireAudioDescription: Boolean = false,
    ): List<UnifiedWorkCopyGroup> {
        if (copies.isEmpty()) return emptyList()
        val cleanProfileId = profileId.trim()
        val overridesByKey = overrides.associateBy { it.copyKey }

        // 1. Pre-projection isolation + canonical deduplication by copyKey (immune to input order).
        val dedupedByKey = LinkedHashMap<String, WorkCopyOption>()
        for (raw in copies) {
            if (raw.copyKey.isBlank()) continue
            if (raw.available == WorkCopyAvailability.RESTRICTED) continue
            if (cleanProfileId.isNotEmpty() && raw.profileId.isNotBlank() && raw.profileId.trim() != cleanProfileId) {
                continue
            }
            if (!allowsCopy(raw)) continue

            val sanitized = sanitizeCopy(raw, overridesByKey[raw.copyKey])
            val prev = dedupedByKey[sanitized.copyKey]
            if (prev == null || sanitized.lastVerifiedEpochMs > prev.lastVerifiedEpochMs) {
                dedupedByKey[sanitized.copyKey] = sanitized
            }
        }
        if (dedupedByKey.isEmpty()) return emptyList()

        // Sort eligible copies by copyKey first so every subsequent step is 100% order-independent.
        val eligible = dedupedByKey.values.sortedBy { it.copyKey }

        // Partition into separated singletons, manually grouped buckets, and auto-groupable copies.
        val separatedCopies = ArrayList<WorkCopyOption>()
        val manualGroups = LinkedHashMap<String, ArrayList<WorkCopyOption>>()
        val autoCandidates = ArrayList<WorkCopyOption>()

        for (copy in eligible) {
            val ov = overridesByKey[copy.copyKey]
            val manualGroupId = ov?.overrideGroupId?.trim().orEmpty()
            when {
                ov?.separated == true -> separatedCopies.add(copy.copy(isManualGrouped = false))
                manualGroupId.isNotEmpty() -> {
                    manualGroups.getOrPut(manualGroupId) { ArrayList() }.add(copy.copy(isManualGrouped = true))
                }
                else -> autoCandidates.add(copy.copy(isManualGrouped = false))
            }
        }

        val builtGroups = ArrayList<UnifiedWorkCopyGroup>()

        // Separated copies always remain isolated singletons.
        for (copy in separatedCopies) {
            builtGroups.add(
                buildGroup(
                    workGroupKey = "isolated:${copy.copyKey}",
                    members = listOf(copy),
                    isManuallyGrouped = false,
                    overridesByKey = overridesByKey,
                    preferredSourceOrder = preferredSourceOrder,
                    requiredEditionLabel = requiredEditionLabel,
                    requireCaptions = requireCaptions,
                    requireAudioDescription = requireAudioDescription,
                ),
            )
        }

        // Manual groups stay together under the user's explicit targetGroupId.
        for ((manualId, members) in manualGroups.entries.sortedBy { it.key }) {
            builtGroups.add(
                buildGroup(
                    workGroupKey = manualId,
                    members = members,
                    isManuallyGrouped = true,
                    overridesByKey = overridesByKey,
                    preferredSourceOrder = preferredSourceOrder,
                    requiredEditionLabel = requiredEditionLabel,
                    requireCaptions = requireCaptions,
                    requireAudioDescription = requireAudioDescription,
                ),
            )
        }

        // Automatic grouping via deterministic Union-Find over reliable external IDs & compatible copy types.
        if (autoCandidates.isNotEmpty()) {
            val parent = IntArray(autoCandidates.size) { it }
            fun find(x: Int): Int {
                var cur = x
                while (parent[cur] != cur) {
                    parent[cur] = parent[parent[cur]]
                    cur = parent[cur]
                }
                return cur
            }
            fun union(a: Int, b: Int) {
                val ra = find(a)
                val rb = find(b)
                if (ra != rb) {
                    if (ra < rb) parent[rb] = ra else parent[ra] = rb
                }
            }

            val buckets = autoCandidates.map { copyMediaBucket(it) }
            val inferredKinds = autoCandidates.map { inferExternalMediaKind(it) }
            val extIdIndex = HashMap<Pair<String, String>, MutableList<Pair<Int, String>>>()
            val offlineRouteIndex = HashMap<Pair<String, String>, MutableList<Int>>()

            for (i in autoCandidates.indices) {
                val copy = autoCandidates[i]
                val bucket = buckets[i]
                val normExt = normalizeReliableExternalIds(copy.externalIds)
                for ((ns, idVal) in normExt) {
                    val isTypedNs = ns == "tmdb" || ns == "tvdb"
                    val matchVal = if (isTypedNs) idVal.substringAfter(':') else idVal
                    val explicitKind = if (isTypedNs && ':' in idVal) normalizeMediaKindToken(idVal.substringBefore(':')) else ""
                    val effKind = if (isTypedNs) explicitKind.ifEmpty { inferredKinds[i] } else ""
                    val key = bucket to "$ns:$matchVal"
                    val existingList = extIdIndex.getOrPut(key) { ArrayList(2) }
                    for ((prevIdx, prevKind) in existingList) {
                        val compatible = !isTypedNs || prevKind.isEmpty() || effKind.isEmpty() || prevKind == effKind
                        if (compatible) {
                            union(prevIdx, i)
                        }
                    }
                    existingList.add(i to effKind)
                }
                // A verified offline download for the exact same (accountScope, itemId) is a second route
                // to the same known provider version even when external IDs are absent.
                if (copy.accountScope.isNotBlank() && copy.itemId.isNotBlank() &&
                    copy.sourceKind != WorkCopySourceKind.SAVED_RECORDING &&
                    copy.sourceKind != WorkCopySourceKind.LOCAL_FILE
                ) {
                    val routeKey = copy.accountScope.trim() to copy.itemId.trim()
                    val indices = offlineRouteIndex.getOrPut(routeKey) { ArrayList() }
                    for (prevIdx in indices) {
                        val prevCopy = autoCandidates[prevIdx]
                        val involvesOffline = copy.sourceKind == WorkCopySourceKind.OFFLINE_DOWNLOAD ||
                            prevCopy.sourceKind == WorkCopySourceKind.OFFLINE_DOWNLOAD
                        if (involvesOffline && buckets[prevIdx] == bucket) {
                            union(prevIdx, i)
                        }
                    }
                    indices.add(i)
                }
            }

            val clusters = LinkedHashMap<Int, ArrayList<WorkCopyOption>>()
            for (i in autoCandidates.indices) {
                clusters.getOrPut(find(i)) { ArrayList() }.add(autoCandidates[i])
            }

            val usedKeys = builtGroups.mapTo(HashSet()) { it.workGroupKey }
            for ((_, members) in clusters) {
                val baseKey = canonicalAutoGroupKey(members)
                val finalKey = if (baseKey !in usedKeys) {
                    baseKey
                } else {
                    "copy:${members.minOf { it.copyKey }}"
                }
                usedKeys.add(finalKey)
                builtGroups.add(
                    buildGroup(
                        workGroupKey = finalKey,
                        members = members,
                        isManuallyGrouped = false,
                        overridesByKey = overridesByKey,
                        preferredSourceOrder = preferredSourceOrder,
                        requiredEditionLabel = requiredEditionLabel,
                        requireCaptions = requireCaptions,
                        requireAudioDescription = requireAudioDescription,
                    ),
                )
            }
        }

        // Deterministic group ordering (immune to source input order).
        return builtGroups.sortedWith(
            compareByDescending<UnifiedWorkCopyGroup> { group ->
                group.copies.maxOfOrNull { maxOf(it.lastVerifiedEpochMs, it.underlyingItem?.updatedAtEpochMs ?: 0L) } ?: 0L
            }
                .thenByDescending { group -> group.copies.any { it.resumePositionMs > 0L } }
                .thenBy { availabilityRank(it.primaryCopy.available) }
                .thenBy { it.workGroupKey },
        )
    }

    /** Manually groups all [copyKeys] under reversible [targetGroupId]. */
    suspend fun groupWorkCopies(
        dao: WorkCopyGroupingDao,
        copyKeys: List<String>,
        targetGroupId: String,
        nowMs: Long,
    ) {
        val cleanGroupId = targetGroupId.trim()
        if (cleanGroupId.isEmpty()) return
        for (rawKey in copyKeys.distinct()) {
            val key = rawKey.trim()
            if (key.isEmpty()) continue
            val existing = dao.getByCopyKey(key)
            dao.upsert(
                WorkCopyGroupingOverrideEntity(
                    copyKey = key,
                    overrideGroupId = cleanGroupId,
                    separated = false,
                    preferredRank = existing?.preferredRank ?: 0,
                    updatedAtEpochMs = nowMs,
                ),
            )
        }
    }

    /** Separates [copyKey] from both manual and automatic groups (fully reversible). */
    suspend fun ungroupWorkCopy(
        dao: WorkCopyGroupingDao,
        copyKey: String,
        nowMs: Long,
    ) {
        val key = copyKey.trim()
        if (key.isEmpty()) return
        val existing = dao.getByCopyKey(key)
        dao.upsert(
            WorkCopyGroupingOverrideEntity(
                copyKey = key,
                overrideGroupId = "",
                separated = true,
                preferredRank = existing?.preferredRank ?: 0,
                updatedAtEpochMs = nowMs,
            ),
        )
    }

    /** Persists a user-preferred rank (`1` = highest preference, `0` = unranked) for [copyKey]. */
    suspend fun setPreferredCopyRank(
        dao: WorkCopyGroupingDao,
        copyKey: String,
        preferredRank: Int,
        nowMs: Long,
    ) {
        val key = copyKey.trim()
        if (key.isEmpty()) return
        val existing = dao.getByCopyKey(key)
        dao.upsert(
            WorkCopyGroupingOverrideEntity(
                copyKey = key,
                overrideGroupId = existing?.overrideGroupId.orEmpty(),
                separated = existing?.separated ?: false,
                preferredRank = preferredRank.coerceAtLeast(0),
                updatedAtEpochMs = nowMs,
            ),
        )
    }

    /** Clears all manual grouping/separation overrides for [copyKey], restoring automatic grouping. */
    suspend fun resetGroupingOverride(
        dao: WorkCopyGroupingDao,
        copyKey: String,
    ) {
        val key = copyKey.trim()
        if (key.isEmpty()) return
        dao.deleteByCopyKey(key)
    }

    private fun sanitizeCopy(
        raw: WorkCopyOption,
        override: WorkCopyGroupingOverrideEntity?,
    ): WorkCopyOption {
        val safeTimeline = if (raw.sourceKind == WorkCopySourceKind.SAVED_RECORDING) {
            false
        } else {
            raw.timelineVerifiedCompatible
        }
        val normExternalIds = normalizeReliableExternalIds(raw.externalIds)
        val effectivePreferred = raw.isPreferredSource || (override != null && override.preferredRank > 0)
        return raw.copy(
            timelineVerifiedCompatible = safeTimeline,
            externalIds = normExternalIds,
            isPreferredSource = effectivePreferred,
            posterUrl = raw.posterUrl.ifBlank { raw.underlyingItem?.posterUrl.orEmpty() },
        )
    }

    private fun normalizeMediaKindToken(raw: String): String = when (raw.trim().lowercase()) {
        "movie" -> "movie"
        "tv", "series", "show", "season", "episode" -> "tv"
        else -> ""
    }

    private fun inferExternalMediaKind(copy: WorkCopyOption): String {
        copy.underlyingItem?.plexItem?.let { px ->
            val kind = normalizeMediaKindToken(px.type)
            if (kind.isNotEmpty()) return kind
        }
        copy.underlyingItem?.jellyfinItem?.let { jf ->
            val kind = normalizeMediaKindToken(jf.type)
            if (kind.isNotEmpty()) return kind
        }
        val normExt = normalizeReliableExternalIds(copy.externalIds)
        for (ns in listOf("tmdb", "tvdb")) {
            val v = normExt[ns] ?: continue
            if (':' in v) {
                val kind = normalizeMediaKindToken(v.substringBefore(':'))
                if (kind.isNotEmpty()) return kind
            }
        }
        return ""
    }

    private fun copyMediaBucket(copy: WorkCopyOption): String {
        val px = copy.underlyingItem?.plexItem
        if (px != null) {
            return when (px.type.trim().lowercase()) {
                "episode" -> "episode:${px.parentIndex ?: 0}x${px.index ?: 0}"
                "show" -> "series:show"
                "season" -> "series:season"
                else -> "work"
            }
        }
        val jf = copy.underlyingItem?.jellyfinItem
        if (jf != null) {
            return when (jf.type.trim().lowercase()) {
                "episode" -> "episode:${jf.seasonNumber ?: 0}x${jf.episodeNumber ?: 0}"
                "series" -> "series:show"
                "season" -> "series:season"
                else -> "work"
            }
        }
        // Keep typed TV local editions separated from movie/work buckets (C-H6).
        val normExt = normalizeReliableExternalIds(copy.externalIds)
        val tmdbKind = normExt["tmdb"]?.takeIf { ':' in it }?.substringBefore(':')?.let(::normalizeMediaKindToken).orEmpty()
        val tvdbKind = normExt["tvdb"]?.takeIf { ':' in it }?.substringBefore(':')?.let(::normalizeMediaKindToken).orEmpty()
        return if (tmdbKind == "tv" || tvdbKind == "tv") "series:local" else "work"
    }

    private fun canonicalAutoGroupKey(members: List<WorkCopyOption>): String {
        if (members.size == 1) {
            val single = members.single()
            val bestExt = bestReliableExternalKey(single.externalIds)
            return bestExt ?: "copy:${single.copyKey}"
        }
        // Prefer deterministic shared external ID in priority order: imdb > tmdb > tvdb.
        val allExt = members.flatMap { it.externalIds.entries }
        for (ns in listOf("imdb", "tmdb", "tvdb")) {
            val value = allExt.filter { it.key == ns }.map { it.value }.minOrNull()
            if (!value.isNullOrBlank()) return "$ns:$value"
        }
        val first = members.minBy { it.copyKey }
        if (first.accountScope.isNotBlank() && first.itemId.isNotBlank()) {
            return "route:${first.accountScope.trim()}:${first.itemId.trim()}"
        }
        return "copy:${first.copyKey}"
    }

    private fun bestReliableExternalKey(externalIds: Map<String, String>): String? {
        for (ns in listOf("imdb", "tmdb", "tvdb")) {
            val v = externalIds[ns]
            if (!v.isNullOrBlank()) return "$ns:$v"
        }
        return null
    }

    private fun buildGroup(
        workGroupKey: String,
        members: List<WorkCopyOption>,
        isManuallyGrouped: Boolean,
        overridesByKey: Map<String, WorkCopyGroupingOverrideEntity>,
        preferredSourceOrder: List<WorkCopySourceKind>,
        requiredEditionLabel: String,
        requireCaptions: Boolean,
        requireAudioDescription: Boolean,
    ): UnifiedWorkCopyGroup {
        val cleanReqEdition = requiredEditionLabel.trim()

        fun meetsUserRequirements(copy: WorkCopyOption): Boolean {
            if (!copy.availableCapacity) return false
            if (cleanReqEdition.isNotEmpty() && !copy.editionLabel.trim().equals(cleanReqEdition, ignoreCase = true)) {
                return false
            }
            if (requireCaptions && !copy.hasCaptions) return false
            if (requireAudioDescription && !copy.hasAudioDescription) return false
            return true
        }

        fun overridePreferredRank(copy: WorkCopyOption): Int {
            val r = overridesByKey[copy.copyKey]?.preferredRank ?: 0
            return if (r > 0) r else Int.MAX_VALUE
        }

        fun preferredTier(copy: WorkCopyOption): Int = when {
            overridePreferredRank(copy) < Int.MAX_VALUE -> 0
            copy.isPreferredSource -> 1
            preferredSourceOrder.contains(copy.sourceKind) -> 2
            else -> 3
        }

        fun sourceOrderIndex(copy: WorkCopyOption): Int {
            val idx = preferredSourceOrder.indexOf(copy.sourceKind)
            return if (idx >= 0) idx else Int.MAX_VALUE
        }

        val selectionComparator = compareBy<WorkCopyOption>(
            { if (meetsUserRequirements(it)) 0 else 1 },
            { availabilityRank(it.available) },
            { preferredTier(it) },
            { overridePreferredRank(it) },
            { sourceOrderIndex(it) },
            { if (!it.requiresConversion) 0 else 1 },
            { it.connectionCostRank },
        )
            .thenByDescending { it.qualityRank }
            .thenBy { it.copyKey }

        val ranked = members.sortedWith(selectionComparator)
        val primary = ranked.first()

        // Intrinsic desirability order ignores availability, conversion, and transient capacity
        // to identify the strongest constraint that excluded a more desirable copy.
        val desirabilityComparator = compareBy<WorkCopyOption>(
            { preferredTier(it) },
            { overridePreferredRank(it) },
            { sourceOrderIndex(it) },
        )
            .thenByDescending { it.qualityRank }
            .thenBy { it.connectionCostRank }
            .thenBy { it.copyKey }

        fun constraintReasonOf(copy: WorkCopyOption): String {
            if (copy.exclusionReason.isNotBlank()) return copy.exclusionReason.trim()
            if (!copy.availableCapacity) return "Source stream capacity busy"
            if (copy.available == WorkCopyAvailability.UNAVAILABLE) {
                return when (copy.sourceKind) {
                    WorkCopySourceKind.LOCAL_FILE -> "Drive disconnected"
                    WorkCopySourceKind.SAVED_RECORDING -> "Recording storage unavailable"
                    WorkCopySourceKind.OFFLINE_DOWNLOAD -> "Offline download unavailable"
                    WorkCopySourceKind.PLEX, WorkCopySourceKind.JELLYFIN -> "Server unavailable"
                    WorkCopySourceKind.IPTV_VOD -> "Provider stream unavailable"
                }
            }
            if (cleanReqEdition.isNotEmpty() && !copy.editionLabel.trim().equals(cleanReqEdition, ignoreCase = true)) {
                return "Different edition (${copy.editionLabel.ifBlank { "Standard" }})"
            }
            if (requireCaptions && !copy.hasCaptions) return "Required captions unavailable"
            if (requireAudioDescription && !copy.hasAudioDescription) return "Required audio description unavailable"
            if (copy.requiresConversion) return copy.conversionSummary.trim().ifBlank { "Conversion required" }
            return ""
        }

        fun constraintStrength(copy: WorkCopyOption): Int = when {
            copy.available == WorkCopyAvailability.UNAVAILABLE -> 0
            !copy.availableCapacity -> 1
            !meetsUserRequirements(copy) -> 2
            copy.requiresConversion -> 3
            copy.exclusionReason.isNotBlank() -> 4
            else -> 99
        }

        fun isStrictlyMoreDesirable(candidate: WorkCopyOption, than: WorkCopyOption): Boolean {
            val candPref = preferredTier(candidate)
            val thanPref = preferredTier(than)
            if (candPref != thanPref) return candPref < thanPref
            val candOv = overridePreferredRank(candidate)
            val thanOv = overridePreferredRank(than)
            if (candOv != thanOv) return candOv < thanOv
            val candSrc = sourceOrderIndex(candidate)
            val thanSrc = sourceOrderIndex(than)
            if (candSrc != thanSrc) return candSrc < thanSrc
            if (candidate.qualityRank != than.qualityRank) return candidate.qualityRank > than.qualityRank
            return candidate.connectionCostRank < than.connectionCostRank
        }

        fun isAtLeastAsDesirable(candidate: WorkCopyOption, than: WorkCopyOption): Boolean {
            if (isStrictlyMoreDesirable(candidate, than)) return true
            return preferredTier(candidate) == preferredTier(than) &&
                overridePreferredRank(candidate) == overridePreferredRank(than) &&
                sourceOrderIndex(candidate) == sourceOrderIndex(than) &&
                candidate.qualityRank == than.qualityRank
        }

        val otherCopies = ranked.drop(1)
        val strictlyBetterExcluded = otherCopies
            .filter { isStrictlyMoreDesirable(it, primary) && constraintReasonOf(it).isNotEmpty() }
            .sortedWith(desirabilityComparator)
            .firstOrNull()

        val highestExcludedReason = when {
            strictlyBetterExcluded != null -> constraintReasonOf(strictlyBetterExcluded)
            primary.available == WorkCopyAvailability.UNAVAILABLE || !meetsUserRequirements(primary) ->
                constraintReasonOf(primary)
            else -> {
                val peerExcluded = otherCopies
                    .filter { isAtLeastAsDesirable(it, primary) && constraintReasonOf(it).isNotEmpty() }
                    .sortedWith(
                        compareBy<WorkCopyOption> { constraintStrength(it) }
                            .then(desirabilityComparator),
                    )
                    .firstOrNull()
                peerExcluded?.let(::constraintReasonOf).orEmpty()
            }
        }

        val posterUrl = primary.posterUrl.ifBlank {
            ranked.firstNotNullOfOrNull { it.posterUrl.takeIf { url -> url.isNotBlank() } }.orEmpty()
        }

        return UnifiedWorkCopyGroup(
            workGroupKey = workGroupKey,
            title = primary.title,
            editionLabel = primary.editionLabel,
            primaryCopy = primary,
            copies = ranked,
            highestExcludedReason = highestExcludedReason,
            hasMultipleCopies = ranked.size > 1,
            isManuallyGrouped = isManuallyGrouped,
            posterUrl = posterUrl,
        )
    }

    private fun availabilityRank(availability: WorkCopyAvailability): Int = when (availability) {
        WorkCopyAvailability.AVAILABLE -> 0
        WorkCopyAvailability.OFFLINE_ONLY -> 1
        WorkCopyAvailability.UNAVAILABLE -> 2
        WorkCopyAvailability.RESTRICTED -> 3
    }
}

/**
 * Owner-identity snapshot for discarding in-flight or stale Work Copy Chooser projections
 * whenever the active profile, parental rules, enabled modules, or provider session changes (G02).
 */
data class WorkCopyProjectionOwner(
    val profileId: String,
    val parentRules: ParentRules,
    val enabledModules: EnabledAppModules,
    val plexSessionRevision: Int,
    val plexAccountScope: String?,
    val plexActiveHomeUserUuid: String,
    val plexHomeSessionLocked: Boolean,
    val jellyfinSessionRevision: Int,
    val jellyfinServerId: String,
    val jellyfinServerUrl: String,
    val jellyfinUserId: String,
    val isProfileSelectionRequired: Boolean = false,
    val plexServerMachineId: String = "",
    val plexActiveBaseUrl: String = "",
)

/**
 * Fail-closed Unified Continue Watching projection across IPTV VOD, Offline Downloads,
 * DVR Recordings, Replays, Catch-Up, Plex, Jellyfin, and Local Media (G02).
 */
internal class UnifiedContinueWatchingProjector(
    private val ctx: UxSharedContext,
) {
    fun captureProjectionOwner(state: MainUiState = ctx.ui.value): WorkCopyProjectionOwner =
        WorkCopyProjectionOwner(
            profileId = state.activeProfile.id,
            parentRules = state.effectiveParentRules,
            enabledModules = state.enabledModules,
            plexSessionRevision = state.plex.sessionRevision,
            plexAccountScope = state.plex.accountScope,
            plexActiveHomeUserUuid = state.plex.activeHomeUserUuid,
            plexHomeSessionLocked = state.plex.homeSessionLocked,
            jellyfinSessionRevision = state.jellyfin.sessionRevision,
            jellyfinServerId = state.jellyfin.serverId,
            jellyfinServerUrl = state.jellyfin.serverUrl,
            jellyfinUserId = state.jellyfin.userId,
            isProfileSelectionRequired = state.isProfileSelectionRequired,
            plexServerMachineId = state.plex.serverMachineId,
            plexActiveBaseUrl = state.plex.activeBaseUrl,
        )
    fun computeUnifiedContinueWatching(state: MainUiState = ctx.ui.value): List<UnifiedContinueWatchingItem> {
        val threshold = state.watchedThresholdPercent.coerceIn(75, 98)
        val out = ArrayList<UnifiedContinueWatchingItem>()
        val seenKeys = HashSet<String>()

        fun completionPercentOf(posMs: Long, durMs: Long): Int =
            if (durMs > 0L) ((posMs.coerceIn(0L, durMs).toDouble() / durMs.toDouble()) * 100.0).toInt().coerceIn(0, 100) else 0

        val downloads = state.vodDownloads.associateBy { it.downloadId }
        val recordingsById = state.recordings.associateBy { it.id }
        val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
        for (p in state.continueWatching) {
            if (p.durationMs > 0L && hasReachedWatchedThreshold(p.positionMs, p.durationMs, threshold)) continue
            if (!ParentalGate.allowsEpgProgramRating(p.contentRating, state.effectiveParentRules)) continue
            var matchedRecording: Recording? = null
            val src = when (p.itemType.lowercase()) {
                "iptv_vod", "vod" -> {
                    if (replaysLocked) continue
                    if (!state.enabledModules.iptvVod && p.itemType.equals("iptv_vod", true)) continue
                    ContinueWatchingSource.IPTV_VOD
                }
                "offline_vod" -> {
                    val entry = downloads[p.itemId] ?: continue
                    if (!OfflineDownloadPolicy.canAccess(entry, state)) continue
                    ContinueWatchingSource.OFFLINE_VOD
                }
                "recording", "dvr" -> {
                    if (!state.enabledModules.effectiveDvr || replaysLocked) continue
                    // Fail closed: never surface progress for deleted, trashed, or profile-filtered recordings.
                    val rec = recordingsById[p.itemId] ?: continue
                    if (rec.id in state.trashedRecordingIds) continue
                    if (!ctx.host.canAccessRecording(rec)) continue
                    matchedRecording = rec
                    ContinueWatchingSource.DVR_RECORDING
                }
                "replay" -> {
                    if (replaysLocked) continue
                    ContinueWatchingSource.REPLAY
                }
                "catchup" -> {
                    if (!state.enabledModules.iptvLive || replaysLocked) continue
                    ContinueWatchingSource.CATCHUP
                }
                else -> continue
            }
            if (!seenKeys.add(p.itemKey)) continue
            out.add(
                UnifiedContinueWatchingItem(
                    key = p.itemKey,
                    source = src,
                    title = p.title,
                    positionMs = p.positionMs,
                    durationMs = p.durationMs,
                    updatedAtEpochMs = p.updatedAtEpochMs,
                    completionPercent = completionPercentOf(p.positionMs, p.durationMs),
                    progressEntity = p,
                    recording = matchedRecording,
                ),
            )
        }

        if (state.enabledModules.plex && !state.plex.homeSessionLocked && !replaysLocked) {
            val plexItems = state.plex.hubs
                .asSequence()
                .filter { hub ->
                    hub.hubIdentifier.contains("ondeck", ignoreCase = true) ||
                        hub.hubIdentifier.contains("continue", ignoreCase = true) ||
                        hub.title.contains("continue", ignoreCase = true) ||
                        hub.title.contains("on deck", ignoreCase = true)
                }
                .flatMap { it.items.asSequence() }
                .distinctBy { it.ratingKey }
            for (item in plexItems) {
                if (item.viewOffsetMs < 5_000L) continue
                if (item.durationMs > 0L && hasReachedWatchedThreshold(item.viewOffsetMs, item.durationMs, threshold)) continue
                if (!ParentalGate.allowsVodCategory(item.librarySectionTitle, state.effectiveParentRules, item.contentRating) ||
                    !ProfileController.allowsVodCategory(item.librarySectionTitle, state.activeProfile)
                ) continue
                val key = "plex:${item.ratingKey}"
                if (!seenKeys.add(key)) continue
                val title = if (item.grandparentTitle.isNotBlank() && item.parentIndex != null && item.index != null) {
                    "${item.grandparentTitle} · S${item.parentIndex}E${item.index} · ${item.title}"
                } else {
                    item.title
                }
                val localProgMs = state.progressByKey[key]?.updatedAtEpochMs ?: 0L
                val remoteLastViewedMs = if (item.lastViewedAt > 0L) item.lastViewedAt * 1000L else 0L
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.PLEX,
                        title = title,
                        subtitle = item.librarySectionTitle,
                        posterUrl = item.thumb,
                        positionMs = item.viewOffsetMs,
                        durationMs = item.durationMs,
                        updatedAtEpochMs = maxOf(localProgMs, remoteLastViewedMs),
                        completionPercent = completionPercentOf(item.viewOffsetMs, item.durationMs),
                        plexItem = item,
                    ),
                )
            }
        }

        if (state.enabledModules.jellyfin && !replaysLocked) {
            for (item in state.jellyfin.resumeItems) {
                if (item.resumePositionMs < 5_000L) continue
                if (item.durationMs > 0L && hasReachedWatchedThreshold(item.resumePositionMs, item.durationMs, threshold)) continue
                val viewName = ctx.host.resolveJellyfinViewName(item, state)
                if (!ParentalGate.allowsVodCategory(viewName, state.effectiveParentRules, item.officialRating) ||
                    !ProfileController.allowsVodCategory(viewName, state.activeProfile)
                ) continue
                val key = "jellyfin:${item.id}"
                if (!seenKeys.add(key)) continue
                val title = if (item.seriesName.isNotBlank() && item.seasonNumber != null && item.episodeNumber != null) {
                    "${item.seriesName} · S${item.seasonNumber}E${item.episodeNumber} · ${item.name}"
                } else {
                    item.name
                }
                val localProgMs = state.progressByKey[key]?.updatedAtEpochMs ?: 0L
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.JELLYFIN,
                        title = title,
                        subtitle = viewName,
                        positionMs = item.resumePositionMs,
                        durationMs = item.durationMs,
                        updatedAtEpochMs = maxOf(localProgMs, item.lastPlayedEpochMs),
                        completionPercent = completionPercentOf(item.resumePositionMs, item.durationMs),
                        jellyfinItem = item,
                    ),
                )
            }
        }

        if (state.enabledModules.effectiveDvr && !replaysLocked) {
            for (rec in state.recordings) {
                if (rec.status != Recording.COMPLETE && rec.status != Recording.PARTIAL) continue
                if (rec.id in state.trashedRecordingIds) continue
                if (!ctx.host.canAccessRecording(rec)) continue
                val key = PlaybackProgressEntity.buildKey("recording", rec.id)
                if (key in seenKeys) continue
                val prog = state.progressByKey[key] ?: continue
                if (prog.positionMs < 5_000L) continue
                if (prog.durationMs > 0L && hasReachedWatchedThreshold(prog.positionMs, prog.durationMs, threshold)) continue
                if (!ParentalGate.allowsEpgProgramRating(prog.contentRating, state.effectiveParentRules)) continue
                seenKeys.add(key)
                out.add(
                    UnifiedContinueWatchingItem(
                        key = key,
                        source = ContinueWatchingSource.DVR_RECORDING,
                        title = rec.title.ifBlank { rec.channelTitle },
                        subtitle = rec.channelTitle,
                        positionMs = prog.positionMs,
                        durationMs = prog.durationMs,
                        updatedAtEpochMs = prog.updatedAtEpochMs,
                        completionPercent = completionPercentOf(prog.positionMs, prog.durationMs),
                        progressEntity = prog,
                        recording = rec,
                    ),
                )
            }
        }

        return out.sortedWith(
            compareByDescending<UnifiedContinueWatchingItem> { it.updatedAtEpochMs }
                .thenByDescending { it.completionPercent in 1 until threshold }
                .thenByDescending { it.completionPercent },
        )
    }

    /**
     * Converts authorized continue-watching items and optional local media editions into
     * [WorkCopyOption]s ready for cross-provider copy-chooser grouping (G02).
     */
    fun buildWorkCopyOptionsFromState(
        state: MainUiState = ctx.ui.value,
        localEditions: List<LocalMediaEditionWithDetails> = emptyList(),
    ): List<WorkCopyOption> {
        if (state.isProfileSelectionRequired) return emptyList()
        val activeProfileId = state.activeProfile.id
        val replaysLocked = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
        val unifiedItems = computeUnifiedContinueWatching(state)
        val effectiveLocalEditions = when {
            localEditions.isNotEmpty() -> localEditions
            state.enabledModules.localMedia -> state.localMedia.editions
            else -> emptyList()
        }
        val downloadsById = state.vodDownloads.associateBy { it.downloadId }
        val out = ArrayList<WorkCopyOption>(unifiedItems.size + effectiveLocalEditions.size)

        for (item in unifiedItems) {
            when (item.source) {
                ContinueWatchingSource.PLEX -> {
                    val px = item.plexItem ?: continue
                    val routeTier = state.plex.activeRouteTier
                    val cost = when (routeTier) {
                        PlexRouteTier.OFFLINE -> 0
                        PlexRouteTier.LAN_SMB, PlexRouteTier.LAN_HTTP -> 1
                        PlexRouteTier.TAILSCALE, PlexRouteTier.WAN -> 2
                        PlexRouteTier.RELAY -> 3
                        null -> 2
                    }
                    val plexOnline = state.plex.isConfigured && state.plex.activeBaseUrl.isNotBlank()
                    val availability = if (plexOnline) WorkCopyAvailability.AVAILABLE else WorkCopyAvailability.UNAVAILABLE
                    val exclusion = if (!plexOnline) "Plex server unavailable" else ""
                    val extIds = WorkCopyGroupingService.extractReliableExternalIds(px.guid)
                    out.add(
                        WorkCopyOption(
                            copyKey = item.key,
                            workGroupKey = extIds.entries.firstOrNull()?.let { "${it.key}:${it.value}" } ?: item.key,
                            sourceKind = WorkCopySourceKind.PLEX,
                            accountScope = "plex:${state.plex.serverMachineId}:${state.plex.activeHomeUserUuid}",
                            itemId = px.ratingKey,
                            mediaSourceId = px.primaryPart?.id?.takeIf { it > 0L }?.toString().orEmpty(),
                            editionLabel = px.editionTitle,
                            title = item.title,
                            durationMs = item.durationMs,
                            resumePositionMs = item.positionMs,
                            available = availability,
                            connectionCostRank = cost,
                            qualityRank = px.primaryMedia?.height ?: 0,
                            exclusionReason = exclusion,
                            timelineVerifiedCompatible = true,
                            lastVerifiedEpochMs = item.updatedAtEpochMs,
                            externalIds = extIds,
                            underlyingItem = item,
                            posterUrl = item.posterUrl,
                            profileId = activeProfileId,
                            hasCaptions = px.primaryPart?.streams?.any { it.isSubtitle } == true,
                        ),
                    )
                }
                ContinueWatchingSource.JELLYFIN -> {
                    val jf = item.jellyfinItem ?: continue
                    val jfOnline = state.jellyfin.isConfigured && state.jellyfin.serverUrl.isNotBlank()
                    val jfExtIds = WorkCopyGroupingService.normalizeReliableExternalIds(jf.providerIds)
                    val jfGroupKey = jfExtIds.entries.firstOrNull()?.let { "${it.key}:${it.value}" } ?: item.key
                    val jfServerKey = state.jellyfin.serverId.ifBlank { state.jellyfin.serverUrl }
                    out.add(
                        WorkCopyOption(
                            copyKey = item.key,
                            workGroupKey = jfGroupKey,
                            sourceKind = WorkCopySourceKind.JELLYFIN,
                            accountScope = "jellyfin:$jfServerKey:${state.jellyfin.userId}",
                            itemId = jf.id,
                            mediaSourceId = jf.primaryMediaSourceId,
                            title = item.title,
                            durationMs = item.durationMs,
                            resumePositionMs = item.positionMs,
                            available = if (jfOnline) WorkCopyAvailability.AVAILABLE else WorkCopyAvailability.UNAVAILABLE,
                            connectionCostRank = 1,
                            exclusionReason = if (!jfOnline) "Jellyfin server unavailable" else "",
                            timelineVerifiedCompatible = true,
                            lastVerifiedEpochMs = item.updatedAtEpochMs,
                            externalIds = jfExtIds,
                            underlyingItem = item,
                            posterUrl = item.posterUrl,
                            profileId = activeProfileId,
                        ),
                    )
                }
                ContinueWatchingSource.OFFLINE_VOD -> {
                    val dlId = item.progressEntity?.itemId ?: continue
                    val dl = downloadsById[dlId] ?: continue
                    val accountScope = when (dl.sourceId) {
                        "plex" -> "plex:${dl.plexServerMachineId}:${dl.plexUserUuid}"
                        "jellyfin" -> {
                            val meta = com.dialbird.app.vod.OfflineDownloadMetadataCodec.decode(dl.markersJson)
                            val srv = meta.jellyfinServerId.ifBlank { meta.serverIdentity }
                            "jellyfin:$srv:${meta.userIdentity}"
                        }
                        else -> "${dl.sourceId}:${dl.profileId}"
                    }
                    out.add(
                        WorkCopyOption(
                            copyKey = item.key,
                            workGroupKey = item.key,
                            sourceKind = WorkCopySourceKind.OFFLINE_DOWNLOAD,
                            accountScope = accountScope,
                            itemId = dl.itemId,
                            title = item.title,
                            durationMs = item.durationMs,
                            resumePositionMs = item.positionMs,
                            available = WorkCopyAvailability.OFFLINE_ONLY,
                            connectionCostRank = 0,
                            timelineVerifiedCompatible = true,
                            lastVerifiedEpochMs = item.updatedAtEpochMs,
                            underlyingItem = item,
                            posterUrl = item.posterUrl,
                            profileId = dl.profileId,
                        ),
                    )
                }
                ContinueWatchingSource.DVR_RECORDING -> {
                    val rec = item.recording ?: continue
                    out.add(
                        WorkCopyOption(
                            copyKey = item.key,
                            workGroupKey = item.key,
                            sourceKind = WorkCopySourceKind.SAVED_RECORDING,
                            accountScope = "dvr:${rec.sourceId}",
                            itemId = rec.id,
                            title = item.title,
                            durationMs = item.durationMs,
                            resumePositionMs = item.positionMs,
                            available = WorkCopyAvailability.AVAILABLE,
                            connectionCostRank = if (!rec.smbRelativePath.isNullOrBlank()) 1 else 0,
                            // Saved recordings may include ads/pre-roll/edits; never share timelines automatically.
                            timelineVerifiedCompatible = false,
                            lastVerifiedEpochMs = item.updatedAtEpochMs,
                            underlyingItem = item,
                            posterUrl = item.posterUrl,
                            profileId = activeProfileId,
                        ),
                    )
                }
                ContinueWatchingSource.IPTV_VOD,
                ContinueWatchingSource.REPLAY,
                ContinueWatchingSource.CATCHUP,
                -> {
                    out.add(
                        WorkCopyOption(
                            copyKey = item.key,
                            workGroupKey = item.key,
                            sourceKind = WorkCopySourceKind.IPTV_VOD,
                            accountScope = "iptv:${item.progressEntity?.channelId.orEmpty()}",
                            itemId = item.progressEntity?.itemId ?: item.key,
                            title = item.title,
                            durationMs = item.durationMs,
                            resumePositionMs = item.positionMs,
                            available = WorkCopyAvailability.AVAILABLE,
                            connectionCostRank = 2,
                            timelineVerifiedCompatible = false,
                            lastVerifiedEpochMs = item.updatedAtEpochMs,
                            underlyingItem = item,
                            posterUrl = item.posterUrl,
                            profileId = activeProfileId,
                        ),
                    )
                }
            }
        }

        // G02: Project ALL available Local Media editions (including zero-progress signed-out local files)
        // while strictly isolating per-profile resume positions and pre-projection parental rules.
        if (!replaysLocked && state.enabledModules.localMedia && effectiveLocalEditions.isNotEmpty()) {
            val threshold = state.watchedThresholdPercent.coerceIn(75, 98)
            for (ed in effectiveLocalEditions) {
                if (state.effectiveParentRules.restricted &&
                    (!ParentalGate.allowsVodCategory(ed.edition.title, state.effectiveParentRules) ||
                        !ParentalGate.allowsRating("", state.effectiveParentRules))
                ) {
                    continue
                }
                // Scope progress strictly to activeProfileId so another profile's resume never leaks
                // and signed-out / first-play editions with zero progress remain immediately discoverable.
                val prog = ed.progress?.takeIf { it.profileId == activeProfileId }
                if (prog != null && prog.completed) continue
                val posMs = prog?.confirmedPartPositionMs ?: 0L
                val durMs = ed.edition.durationMs.takeIf { it > 0L } ?: (prog?.durationMs ?: 0L)
                if (durMs > 0L && hasReachedWatchedThreshold(posMs, durMs, threshold)) continue

                val isRootGranted = ed.root.permissionStatus == LocalMediaRootEntity.STATUS_GRANTED
                val isEdAvailable = ed.edition.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AVAILABLE
                val availability = if (isRootGranted && isEdAvailable) {
                    WorkCopyAvailability.AVAILABLE
                } else {
                    WorkCopyAvailability.UNAVAILABLE
                }
                val exclusionReason = when {
                    ed.root.permissionStatus == LocalMediaRootEntity.STATUS_REVOKED -> "Folder permission revoked"
                    !isRootGranted -> "Drive disconnected"
                    ed.edition.availabilityStatus == LocalMediaAssetEntity.AVAILABILITY_AMBIGUOUS -> "Ambiguous local file match"
                    !isEdAvailable -> "Local file unavailable"
                    else -> ""
                }
                val rawLocalExtIds = ed.externalIds.ifEmpty {
                    decodeExternalIdsJson(ed.edition.externalIdsJson)
                }
                val localExtIds = WorkCopyGroupingService.normalizeReliableExternalIds(rawLocalExtIds)
                val copyKey = "local:${ed.edition.editionId}"
                val workGroupKey = ed.edition.workGroupKey.ifBlank {
                    localExtIds.entries.firstOrNull()?.let { "${it.key}:${it.value}" } ?: copyKey
                }
                out.add(
                    WorkCopyOption(
                        copyKey = copyKey,
                        workGroupKey = workGroupKey,
                        sourceKind = WorkCopySourceKind.LOCAL_FILE,
                        accountScope = "local:${ed.root.deviceId}:${ed.root.rootId}",
                        itemId = ed.edition.editionId,
                        editionLabel = ed.edition.cutLabel,
                        title = ed.edition.title,
                        durationMs = durMs,
                        resumePositionMs = posMs,
                        available = availability,
                        connectionCostRank = 0,
                        exclusionReason = exclusionReason,
                        timelineVerifiedCompatible = ed.edition.matchConfidence != LocalMediaEditionEntity.CONFIDENCE_AMBIGUOUS,
                        lastVerifiedEpochMs = prog?.updatedAtEpochMs ?: ed.edition.updatedAtEpochMs,
                        externalIds = localExtIds,
                        profileId = activeProfileId,
                        hasCaptions = ed.tracks.any { it.parseStatus == "OK" },
                    ),
                )
            }
        }

        return out
    }

    /**
     * Projects cross-provider copies into [UnifiedWorkCopyGroup]s with fail-closed pre-projection
     * isolation, deterministic ranking, and manual override support (G02).
     */
    fun projectWorkCopyGroups(
        profileId: String,
        copies: List<WorkCopyOption>,
        overrides: List<WorkCopyGroupingOverrideEntity> = emptyList(),
        preferredSourceOrder: List<WorkCopySourceKind> = emptyList(),
        allowsCopy: (WorkCopyOption) -> Boolean = { true },
        requiredEditionLabel: String = "",
        requireCaptions: Boolean = false,
        requireAudioDescription: Boolean = false,
    ): List<UnifiedWorkCopyGroup> = WorkCopyGroupingService.projectWorkCopyGroups(
        profileId = profileId,
        copies = copies,
        overrides = overrides,
        preferredSourceOrder = preferredSourceOrder,
        allowsCopy = allowsCopy,
        requiredEditionLabel = requiredEditionLabel,
        requireCaptions = requireCaptions,
        requireAudioDescription = requireAudioDescription,
    )

    /** Computes grouped Continue Watching copy choices from [state] + optional [localEditions]. */
    fun computeUnifiedWorkCopyGroups(
        state: MainUiState = ctx.ui.value,
        localEditions: List<LocalMediaEditionWithDetails> = emptyList(),
        overrides: List<WorkCopyGroupingOverrideEntity> = emptyList(),
        preferredSourceOrder: List<WorkCopySourceKind> = emptyList(),
        allowsCopy: (WorkCopyOption) -> Boolean = { true },
    ): List<UnifiedWorkCopyGroup> {
        val copies = buildWorkCopyOptionsFromState(state = state, localEditions = localEditions)
        return projectWorkCopyGroups(
            profileId = state.activeProfile.id,
            copies = copies,
            overrides = overrides,
            preferredSourceOrder = preferredSourceOrder,
            allowsCopy = allowsCopy,
        )
    }

    fun refreshUnifiedContinueWatching(): List<UnifiedContinueWatchingItem> {
        val computed = computeUnifiedContinueWatching(ctx.ui.value)
        ctx.ui.update { it.copy(unifiedContinueWatching = computed) }
        return computed
    }

    fun openUnifiedContinueWatchingItem(item: UnifiedContinueWatchingItem, startOver: Boolean = false) {
        when (item.source) {
            ContinueWatchingSource.PLEX -> item.plexItem?.let { ctx.host.openPlexPlayback(it, startOver) }
            ContinueWatchingSource.JELLYFIN -> item.jellyfinItem?.let { ctx.host.openJellyfinPlayback(it, startOver) }
            else -> item.progressEntity?.let { ctx.host.openContinueWatchingItem(it, startOver) }
        }
    }

    /**
     * Opens an explicitly chosen [WorkCopyOption] without silently substituting an unavailable
     * or restricted copy. Returns `true` when playback dispatch succeeded.
     */
    fun openUnifiedContinueWatchingCopy(copy: WorkCopyOption, startOver: Boolean = false): Boolean {
        if (copy.available == WorkCopyAvailability.RESTRICTED || copy.available == WorkCopyAvailability.UNAVAILABLE) {
            return false
        }
        val state = ctx.ui.value
        if (state.isProfileSelectionRequired ||
            (copy.profileId.isNotBlank() && copy.profileId != state.activeProfile.id)
        ) {
            return false
        }
        if (copy.sourceKind == WorkCopySourceKind.LOCAL_FILE) {
            if (copy.itemId.isBlank()) return false
            ctx.host.openLocalMediaEdition(copy.itemId, startOver)
            return true
        }
        val underlying = copy.underlyingItem ?: return false
        openUnifiedContinueWatchingItem(underlying, startOver = startOver)
        return true
    }

    companion object {
        fun hasReachedWatchedThreshold(
            positionMs: Long,
            durationMs: Long,
            thresholdPercent: Int,
        ): Boolean {
            if (durationMs <= 0L || positionMs <= 0L) return false
            val clampedThreshold = thresholdPercent.coerceIn(75, 98)
            return positionMs.toDouble() * 100.0 >= durationMs.toDouble() * clampedThreshold.toDouble()
        }

        fun applyRewindOnResume(
            resumePositionMs: Long,
            rewindSec: Int,
        ): Long {
            if (resumePositionMs <= 0L || resumePositionMs == PlaybackConstants.TIME_UNSET) return resumePositionMs
            val safeRewindSec = rewindSec.coerceIn(0, 30)
            val rewindMs = safeRewindSec * 1000L
            return if (rewindMs > 0L && resumePositionMs > rewindMs) {
                (resumePositionMs - rewindMs).coerceAtLeast(0L)
            } else {
                resumePositionMs
            }
        }
    }
}
