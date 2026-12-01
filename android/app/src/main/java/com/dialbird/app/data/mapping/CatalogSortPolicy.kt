package com.dialbird.app.data.mapping

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.GroupPrefEntity
import com.dialbird.app.data.db.SourceType
import java.util.Locale

/**
 * Shared zero-boxing catalog filtering & sorting used by both MainViewModel and PeriodicSyncWorker.
 * Pre-extracts integer sort keys once in O(N) instead of performing O(N log N) HashMap lookups
 * and Integer boxing inside chained compareBy lambdas.
 */
internal object CatalogSortPolicy {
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

    fun filterAndSortVisible(
        allEnabled: List<ChannelEntity>,
        hiddenGroups: Set<String>,
        groupPrefs: Map<String, GroupPrefEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        parent: ParentRules? = null,
        countryFilter: CountryFilterConfig = CountryFilterConfig(),
        titleOptimizer: TitleOptimizerConfig = TitleOptimizerConfig(),
        sourceTypeBySourceId: Map<String, String> = emptyMap(),
    ): Pair<List<ChannelEntity>, List<String>> {
        if (allEnabled.isEmpty()) return emptyList<ChannelEntity>() to emptyList()
        val sortable = ArrayList<SortableChannel>(allEnabled.size)
        val defaultOrder = Int.MAX_VALUE / 2
        val countryActive = countryFilter.isActive
        val compiledTitleOptimizer = if (titleOptimizer.enabled) TitleOptimizer.compile(titleOptimizer) else null
        val foldedGroupPrefs = HashMap<String, GroupPrefEntity>(groupPrefs.size)
        for ((k, v) in groupPrefs) {
            foldedGroupPrefs.putIfAbsent(SmartChannelMapper.normalizeProviderText(k).uppercase(Locale.US), v)
        }
        val foldedHiddenGroups = hiddenGroups.mapTo(HashSet(hiddenGroups.size)) {
            SmartChannelMapper.normalizeProviderText(it).uppercase(Locale.US)
        }
        val standbyByCanonKey = HashMap<String, MutableList<ChannelEntity>>()
        val representedCanonKeys = HashSet<String>()
        val fallbackCanonKeys = LinkedHashSet<String>()

        fun tryBuildSortable(ch: ChannelEntity): SortableChannel? {
            val pref = channelPrefs[ch.channelId]
            val customGrp = pref?.customGroup?.trim()?.takeIf { it.isNotEmpty() }
            if (parent != null && (!parent.allows(ch) || (parent.restricted && customGrp != null && customGrp in parent.groups))) {
                return null
            }
            if (pref?.hidden == true) {
                if (ch.visibility == "visible" && ch.canonicalKey.isNotEmpty()) fallbackCanonKeys.add(ch.canonicalKey)
                return null
            }
            val effectiveBucket = customGrp ?: ch.bucket
            val hidden = effectiveBucket in hiddenGroups ||
                SmartChannelMapper.normalizeProviderText(effectiveBucket).uppercase(Locale.US) in foldedHiddenGroups
            if (hidden) {
                if (ch.visibility == "visible" && ch.canonicalKey.isNotEmpty()) fallbackCanonKeys.add(ch.canonicalKey)
                return null
            }
            if (countryActive && !CountryChannelFilter.matches(ch, countryFilter, sourceTypeBySourceId[ch.sourceId])) {
                if (ch.visibility == "visible" && ch.canonicalKey.isNotEmpty()) fallbackCanonKeys.add(ch.canonicalKey)
                return null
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
                ?: foldedGroupPrefs[SmartChannelMapper.normalizeProviderText(effectiveBucket).uppercase(Locale.US)])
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

        // P1-SYNC-02: If a visible winner was filtered out by user hide/country mask, promote the best eligible standby peer.
        for (canonKey in fallbackCanonKeys) {
            if (canonKey in representedCanonKeys) continue
            val peers = standbyByCanonKey[canonKey] ?: continue
            for (peer in peers) {
                val built = tryBuildSortable(peer) ?: continue
                sortable.add(built)
                representedCanonKeys.add(canonKey)
                break
            }
        }

        sortable.sortWith(SORTABLE_COMPARATOR)
        val visible = ArrayList<ChannelEntity>(sortable.size)
        val orderedBuckets = LinkedHashSet<String>()
        for (item in sortable) {
            val ch = item.channel
            visible.add(ch)
            if (ch.bucket.isNotEmpty()) orderedBuckets.add(ch.bucket)
        }
        return visible to orderedBuckets.toList()
    }
}
