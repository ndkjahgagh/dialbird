package com.dialbird.app.data.mapping

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.SourceType

/**
 * Shared zero-boxing catalog filtering & sorting used by both MainViewModel and PeriodicSyncWorker.
 * Pre-extracts integer sort keys once in O(N) instead of performing O(N log N) HashMap lookups
 * and Integer boxing inside chained compareBy lambdas.
 */
object CatalogSortPolicy {
    private class SortableChannel(
        val channel: ChannelEntity,
        val groupOrder: Int,
        val customOrder: Int,
        val channelNum: Int,
        val sortOrder: Int,
    )

    private val SORTABLE_COMPARATOR = Comparator<SortableChannel> { a, b ->
        var c = a.groupOrder.compareTo(b.groupOrder)
        if (c != 0) return@Comparator c
        c = a.customOrder.compareTo(b.customOrder)
        if (c != 0) return@Comparator c
        c = a.channelNum.compareTo(b.channelNum)
        if (c != 0) return@Comparator c
        c = a.sortOrder.compareTo(b.sortOrder)
        if (c != 0) return@Comparator c
        a.channel.title.compareTo(b.channel.title)
    }

    const val DEFAULT_GROUP_SORT_ORDER: Int = Int.MAX_VALUE / 2

    /** A1: Single folded group key used everywhere for matching hidden/ordered group preferences. */
    fun foldGroupKey(raw: String): String = SmartChannelMapper.normalizeProviderText(raw).uppercase()

    /** P16-02: True only when hidden groups actually mask enabled channels (stale hiddenGroups never hide failing-source sync errors). */
    fun hiddenCausesEmpty(
        hiddenGroups: Set<String>,
        allEnabledChannels: List<ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        countryFilter: CountryFilterConfig = CountryFilterConfig(),
        parent: ParentRules? = null,
        sourceTypeBySourceId: Map<String, String> = emptyMap(),
        favoriteChannelIds: Set<String> = emptySet(),
    ): Boolean {
        if (hiddenGroups.isEmpty()) return false
        val folded = hiddenGroups.mapTo(hashSetOf()) { foldGroupKey(it) }
        return allEnabledChannels.any { ch ->
            val pref = channelPrefs[ch.channelId]
            val custom = pref?.customGroup?.trim()?.takeIf { it.isNotEmpty() }
            ch.visibility == "visible" && pref?.hidden != true && ch.channelId !in favoriteChannelIds &&
                foldGroupKey(custom ?: ch.bucket) in folded &&
                (parent == null || ParentalGate.allowsChannel(ch, parent, custom)) &&
                (!countryFilter.isActive || CountryChannelFilter.matches(ch, countryFilter, sourceTypeBySourceId[ch.sourceId]))
        }
    }

    fun filterAndSortVisible(
        allEnabled: List<ChannelEntity>,
        hiddenGroups: Set<String>,
        groupPrefs: Map<String, GroupPrefEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        parent: ParentRules? = null,
        countryFilter: CountryFilterConfig = CountryFilterConfig(),
        titleOptimizer: TitleOptimizerConfig = TitleOptimizerConfig(),
        sourceTypeBySourceId: Map<String, String> = emptyMap(),
        sourcePriorityById: Map<String, Int>,
        favoriteChannelIds: Set<String> = emptySet(),
    ): Pair<List<ChannelEntity>, List<String>> {
        if (allEnabled.isEmpty()) return emptyList<ChannelEntity>() to emptyList()
        val sortable = ArrayList<SortableChannel>(allEnabled.size)
        val defaultOrder = DEFAULT_GROUP_SORT_ORDER
        val countryActive = countryFilter.isActive
        val compiledTitleOptimizer = if (titleOptimizer.enabled) TitleOptimizer.compile(titleOptimizer) else null
        val foldedBucketCache = HashMap<String, String>(64)
        val groupCountryCache = if (countryActive) HashMap<String, String?>(64) else null
        fun foldBucket(raw: String): String = foldedBucketCache.getOrPut(raw) {
            foldGroupKey(raw)
        }
        val foldedGroupPrefs = HashMap<String, GroupPrefEntity>(groupPrefs.size)
        for ((k, v) in groupPrefs) {
            val fk = foldBucket(k); if (fk !in foldedGroupPrefs) foldedGroupPrefs[fk] = v
        }
        val foldedHiddenGroups = hiddenGroups.mapTo(HashSet(hiddenGroups.size)) { foldBucket(it) }
        val standbyByCanonKey = HashMap<String, MutableList<ChannelEntity>>()
        val representedCanonKeys = HashSet<String>()
        val fallbackCanonKeys = LinkedHashSet<String>()

        fun tryBuildSortable(ch: ChannelEntity): SortableChannel? {
            val pref = channelPrefs[ch.channelId]
            val customGrp = pref?.customGroup?.trim()?.takeIf { it.isNotEmpty() }
            if (parent != null && !ParentalGate.allowsChannel(ch, parent, customGrp)) {
                return null
            }
            if (pref?.hidden == true) {
                if (ch.visibility == "visible" && ch.canonicalKey.isNotEmpty()) fallbackCanonKeys.add(ch.canonicalKey)
                return null
            }
            val effectiveBucket = customGrp ?: ch.bucket
            val hidden = effectiveBucket in hiddenGroups ||
                (foldedHiddenGroups.isNotEmpty() && foldBucket(effectiveBucket) in foldedHiddenGroups)
            if (hidden && ch.channelId !in favoriteChannelIds) {
                if (ch.visibility == "visible" && ch.canonicalKey.isNotEmpty()) fallbackCanonKeys.add(ch.canonicalKey)
                return null
            }
            if (countryActive) {
                val grpCountry = if (groupCountryCache!!.containsKey(ch.rawGroup)) {
                    groupCountryCache[ch.rawGroup]
                } else {
                    CountryChannelFilter.detectFromGroup(ch.rawGroup).also { groupCountryCache[ch.rawGroup] = it }
                }
                if (!CountryChannelFilter.matches(ch, countryFilter, sourceTypeBySourceId[ch.sourceId], grpCountry, hasGroupCountry = true)) {
                    if (ch.visibility == "visible" && ch.canonicalKey.isNotEmpty()) fallbackCanonKeys.add(ch.canonicalKey)
                    return null
                }
            }
            val customTitle = pref?.customTitle?.trim()?.takeIf { it.isNotEmpty() }
            val effectiveTitle = when {
                customTitle != null -> customTitle
                compiledTitleOptimizer != null && sourceTypeBySourceId[ch.sourceId] != SourceType.DISPATCHARR.name ->
                    compiledTitleOptimizer.clean(ch.title)
                else -> ch.title
            }
            val effectiveCh = if (effectiveBucket != ch.bucket || effectiveTitle != ch.title) {
                ch.copy(bucket = effectiveBucket, title = effectiveTitle)
            } else {
                ch
            }
            val groupOrder = (groupPrefs[effectiveBucket]
                ?: if (foldedGroupPrefs.isNotEmpty()) foldedGroupPrefs[foldBucket(effectiveBucket)] else null)
                ?.sortOrder ?: defaultOrder
            val rawCustomOrder = pref?.customSortOrder ?: 0
            val customOrder = if (rawCustomOrder != 0) rawCustomOrder else defaultOrder
            val channelNum = effectiveCh.channelNumber ?: Int.MAX_VALUE
            return SortableChannel(effectiveCh, groupOrder, customOrder, channelNum, effectiveCh.sortOrder)
        }

        for (ch in allEnabled) {
            if (ch.visibility == "standby") {
                if (ch.canonicalKey.isNotEmpty()) {
                    standbyByCanonKey.getOrPut(ch.canonicalKey) { ArrayList(2) }.add(ch)
                }
                continue
            }
            if (ch.visibility != "visible") continue
            val built = tryBuildSortable(ch) ?: continue
            sortable.add(built)
            if (ch.canonicalKey.isNotEmpty()) representedCanonKeys.add(ch.canonicalKey)
        }

        // P1-SYNC-02 / P2-31: If a visible winner was filtered out by user hide/country mask,
        // promote the highest-ranked eligible standby peer (source priority -> quality -> order).
        if (fallbackCanonKeys.isNotEmpty()) {
            val standbyRank = compareBy<ChannelEntity>(
                { sourcePriorityById[it.sourceId] ?: 100 },
                { -it.fpsTier },
                { -it.heightPx },
                { it.channelNumber ?: Int.MAX_VALUE },
                { it.sortOrder },
                { it.title.uppercase() },
            )
            for (canonKey in fallbackCanonKeys) {
                if (canonKey in representedCanonKeys) continue
                val peers = standbyByCanonKey[canonKey] ?: continue
                var bestPeer: ChannelEntity? = null
                var bestBuilt: SortableChannel? = null
                for (peer in peers) {
                    val built = tryBuildSortable(peer) ?: continue
                    val currentBest = bestPeer
                    if (currentBest == null || standbyRank.compare(peer, currentBest) < 0) {
                        bestPeer = peer
                        bestBuilt = built
                    }
                }
                if (bestBuilt != null) {
                    sortable.add(bestBuilt)
                    representedCanonKeys.add(canonKey)
                }
            }
        }

        sortable.sortWith(SORTABLE_COMPARATOR)
        val visible = ArrayList<ChannelEntity>(sortable.size)
        val orderedBuckets = LinkedHashSet<String>()
        for (item in sortable) {
            val ch = item.channel
            visible.add(ch)
            val bucketHidden = ch.bucket in hiddenGroups ||
                (foldedHiddenGroups.isNotEmpty() && foldBucket(ch.bucket) in foldedHiddenGroups)
            if (ch.bucket.isNotEmpty() && !bucketHidden) orderedBuckets.add(ch.bucket)
        }
        return visible to orderedBuckets.toList()
    }
}
