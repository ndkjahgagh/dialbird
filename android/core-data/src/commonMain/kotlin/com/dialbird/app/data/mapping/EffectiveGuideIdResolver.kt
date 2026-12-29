package com.dialbird.app.data.mapping

import com.dialbird.app.data.UnicodeTextUtils
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.SourceType

/**
 * A3: Single authoritative rule mapping a channel to its effective guide ID.
 * Never writes into manual `channel_prefs`, leaves Dispatcharr channels untouched,
 * refuses West/+1/country mismatches and ambiguous schedules, and never borrows a
 * guide ID belonging exclusively to a parental-blocked channel.
 */
object EffectiveGuideIdResolver {
    data class ProposedMapping(
        val channelId: String,
        val channelTitle: String,
        val suggestedTvgId: String,
        val score: Double,
    )

    private val TIME_SHIFT_RE = Regex(
        """(?:\b(west|pacific|mountain)\b|(?:^|[^0-9+])(\+\s*[12])(?!\d))""",
        RegexOption.IGNORE_CASE,
    )
    private val GENERIC_COMPACT_STOP = setOf(
        "news", "sports", "sport", "movies", "movie", "kids", "music", "live", "tv", "hd", "fhd",
        "uhd", "4k", "entertainment", "cinema", "local", "channel", "network", "event", "events",
        "radio", "usa", "uk", "canada", "france", "germany", "spain", "italy", "ppv",
    )
    private val LOOP_24_7_RE = Regex("""(?:^|\s)24\s*/\s*7\b""")
    private val CALL_SIGN_IN_ID_RE = Regex("""(?<![a-z])([kw][a-z]{3})(?![a-z])""")
    private val KNOWN_CALLSIGN_STOP = setOf(
        "west", "kids", "king", "kpop", "work", "wild", "week", "wide", "word", "with", "will",
        "well", "wood", "wall", "keep", "kiss", "know", "wear", "what", "when", "wife", "wise", "wine",
    )
    private val NETWORK_HINT_RE = Regex("""\b(abc|cbs|nbc|fox|cw|pbs|mytv|metv|telemundo|univision|unimas|ion)\b""", RegexOption.IGNORE_CASE)
    private val ID_NETWORK_HINT_RE = Regex("""(?:^|[^a-z])(abc|cbs|nbc|fox|cw|pbs|mytv|metv|telemundo|univision|unimas|ion)(?:[^a-z]|$)""", RegexOption.IGNORE_CASE)

    private data class CandidateInfo(
        val tvgIdLower: String,
        val country: String?,
        val compactName: String,
        val shiftTag: String,
        val callSign: String,
        val networkHint: String,
    )

    private fun extractShiftTag(raw: String): String {
        val norm = SmartChannelMapper.normalizeProviderText(raw).lowercase()
        val match = TIME_SHIFT_RE.find(norm) ?: return ""
        val m = match.groupValues[1].ifEmpty { match.groupValues[2] }.replace(" ", "")
        return when (m) {
            "west", "pacific" -> "west"
            "mountain" -> "mountain"
            "+1" -> "+1"
            "+2" -> "+2"
            else -> ""
        }
    }

    private fun compactKey(raw: String): String {
        val id = SmartChannelMapper.normalizeEpgIdentity(raw) ?: return ""
        return id.baseKey.replace(" ", "")
    }

    private fun extractIdCallSign(tvgIdLower: String): String {
        val head = tvgIdLower.substringBefore('.')
        for (m in CALL_SIGN_IN_ID_RE.findAll(head)) {
            val cs = m.groupValues[1]
            if (cs !in KNOWN_CALLSIGN_STOP) return cs.uppercase()
        }
        return ""
    }

    private fun extractNetworkHint(raw: String): String =
        NETWORK_HINT_RE.find(SmartChannelMapper.normalizeProviderText(raw))?.groupValues?.get(1)?.uppercase().orEmpty()

    private fun buildCandidateInfo(tvgIdLower: String): CandidateInfo? {
        if (tvgIdLower.isBlank() || tvgIdLower.startsWith("dialbird-name:")) return null
        val normId = SmartChannelMapper.normalizeEpgIdentity(tvgIdLower)
        val country = normId?.countryCode ?: CountryChannelFilter.detectFromTvgId(tvgIdLower)
        val compact = normId?.baseKey?.replace(" ", "").orEmpty()
        val shift = extractShiftTag(tvgIdLower.replace('.', ' ').replace('_', ' ').replace('-', ' '))
        val cs = extractIdCallSign(tvgIdLower)
        val net = ID_NETWORK_HINT_RE.find(tvgIdLower.substringBefore('.').replace('_', ' ').replace('-', ' '))
            ?.groupValues?.get(1)?.uppercase().orEmpty()
        return CandidateInfo(tvgIdLower, country, compact, shift, cs, net)
    }

    private class ReverseGuideIndex(
        val byCallSignNet: HashMap<String, MutableSet<String>>,
        val byCountryCompact: HashMap<String, MutableSet<String>>,
        val infoById: HashMap<String, CandidateInfo>,
    )

    private fun buildReverseGuideIndex(
        availableTvgIds: Set<String>,
        effectiveBlockedGuideIds: Set<String>,
    ): ReverseGuideIndex {
        val byCallSignNet = HashMap<String, MutableSet<String>>()
        val byCountryCompact = HashMap<String, MutableSet<String>>()
        val infoById = HashMap<String, CandidateInfo>(availableTvgIds.size)
        for (rawId in availableTvgIds) {
            val id = rawId.lowercase()
            if (id in effectiveBlockedGuideIds || id.startsWith("dialbird-name:")) continue
            val info = buildCandidateInfo(id) ?: continue
            infoById[id] = info
            if (info.callSign.isNotEmpty() && info.networkHint.isNotEmpty()) {
                byCallSignNet.getOrPut("${info.callSign}\u0000${info.networkHint}") { LinkedHashSet() }.add(id)
            }
            if (info.country != null && info.compactName.length >= 3 && info.compactName !in GENERIC_COMPACT_STOP) {
                byCountryCompact.getOrPut("${info.country}\u0000${info.compactName}") { LinkedHashSet() }.add(id)
            }
        }
        return ReverseGuideIndex(byCallSignNet, byCountryCompact, infoById)
    }

    /**
     * Builds `channelId -> effectiveTvgIdLower` across [channels].
     *
     * Priority:
     * 1. Manual `customEpgTvgId` (unless parental-blocked)
     * 2. Own `tvgIdLower` (if present in [availableTvgIds])
     * 3. Same `canonicalKey` copy with programmes (same source first; rejects conflicting/blocked copies)
     * 4. US call sign + network match in [availableTvgIds]
     * 5. Country + compact name match in [availableTvgIds] (strict West/+1 check, skips headings/24-7/events)
     */
    fun resolveAll(
        channels: List<ChannelEntity>,
        channelPrefs: Map<String, ChannelPrefEntity>,
        availableTvgIds: Set<String>,
        sourceTypeById: Map<String, String> = emptyMap(),
        parentRules: ParentRules = ParentRules(),
        blockedGuideIds: Set<String> = emptySet(),
    ): Map<String, String> {
        if (channels.isEmpty()) return emptyMap()
        val result = HashMap<String, String>(channels.size)
        if (availableTvgIds.isEmpty()) {
            val externalBlocked = if (blockedGuideIds.isEmpty()) emptySet() else {
                blockedGuideIds.mapTo(HashSet(blockedGuideIds.size)) { it.lowercase() }
            }
            for (ch in channels) {
                val manual = channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase().orEmpty()
                result[ch.channelId] = if (manual.isNotEmpty() && manual !in externalBlocked) manual else ch.tvgIdLower
            }
            return result
        }

        // Determine guide IDs belonging exclusively to parental-blocked channels so we never borrow them.
        val localBlockedIds: Set<String> = if (!parentRules.restricted) emptySet() else {
            val allowedIds = HashSet<String>()
            val blockedIds = HashSet<String>()
            for (ch in channels) {
                val own = ch.tvgIdLower
                if (own.isBlank() || own.startsWith("dialbird-name:")) continue
                if (parentRules.allows(ch)) allowedIds.add(own) else blockedIds.add(own)
            }
            blockedIds - allowedIds
        }
        val effectiveBlockedGuideIds: Set<String> = if (blockedGuideIds.isEmpty()) {
            localBlockedIds
        } else {
            val merged = HashSet<String>(localBlockedIds.size + blockedGuideIds.size)
            merged.addAll(localBlockedIds)
            for (id in blockedGuideIds) {
                val norm = id.lowercase()
                if (norm.isNotEmpty()) merged.add(norm)
            }
            merged
        }

        // Index copies by canonicalKey that carry a live guide ID.
        val copiesByCanon = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in channels) {
            if (sourceTypeById[ch.sourceId] == SourceType.DISPATCHARR.name) continue
            if (ch.canonicalKey.isBlank()) continue
            val own = ch.tvgIdLower
            if (own.isNotBlank() && own in availableTvgIds && own !in effectiveBlockedGuideIds) {
                copiesByCanon.getOrPut(ch.canonicalKey) { ArrayList(2) }.add(ch)
            }
        }

        // C4: Truly lazy reverse indices over non-blocked availableTvgIds — only built on the first channel
        // that actually reaches Rule 4 (callsign+network) or Rule 5 (country+compactName).
        val reverseIndex by lazy(LazyThreadSafetyMode.NONE) {
            buildReverseGuideIndex(availableTvgIds, effectiveBlockedGuideIds)
        }
        val shiftTagCache = HashMap<String, String>()
        fun shiftTagOf(title: String): String = shiftTagCache.getOrPut(title) { extractShiftTag(title) }
        val groupCountryCache = HashMap<String, String>()
        fun countryOf(ch: ChannelEntity): String? {
            val grpCountry = groupCountryCache.getOrPut(ch.rawGroup) {
                CountryChannelFilter.detectFromGroup(ch.rawGroup).orEmpty()
            }
            if (grpCountry.isNotEmpty()) return grpCountry
            CountryChannelFilter.detectFromTitle(ch.title)?.let { return it }
            CountryChannelFilter.detectFromTvgId(ch.tvgIdLower)?.let { return it }
            return null
        }

        for (ch in channels) {
            val manual = channelPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase().orEmpty()
            if (manual.isNotEmpty() && manual !in effectiveBlockedGuideIds) {
                result[ch.channelId] = manual
                continue
            }
            val own = ch.tvgIdLower
            if (own.isNotBlank() && own in availableTvgIds) {
                result[ch.channelId] = own
                continue
            }
            if (sourceTypeById[ch.sourceId] == SourceType.DISPATCHARR.name) {
                result[ch.channelId] = own
                continue
            }

            var cachedChShift: String? = null
            fun chShift(): String = cachedChShift ?: shiftTagOf(ch.title).also { cachedChShift = it }

            // Rule 3: Borrow from same canonicalKey copy with programmes (same source first; refuse disagreements).
            val rawCopies = copiesByCanon[ch.canonicalKey]
            if (!rawCopies.isNullOrEmpty()) {
                val shift = chShift()
                val copies = rawCopies.filter { copy ->
                    shiftTagOf(copy.title) == shift &&
                        SmartChannelMapper.networksCompatibleForSameCallSign(ch, copy)
                }
                if (copies.isNotEmpty()) {
                    val sameSrcIds = copies.filter { it.sourceId == ch.sourceId }.mapTo(LinkedHashSet()) { it.tvgIdLower }
                    val allIds = copies.mapTo(LinkedHashSet()) { it.tvgIdLower }
                    when {
                        sameSrcIds.size == 1 -> {
                            result[ch.channelId] = sameSrcIds.first()
                            continue
                        }
                        allIds.size == 1 -> {
                            result[ch.channelId] = allIds.first()
                            continue
                        }
                    }
                }
            }

            if (ch.bucket == "Live Events" ||
                LOOP_24_7_RE.containsMatchIn(ch.title) ||
                SmartChannelMapper.isDividerOrPlaceholder(ch.title)
            ) {
                result[ch.channelId] = own
                continue
            }

            val shift = chShift()
            // Rule 4: US call sign + network match.
            val cs = ch.callSign.trim().uppercase().ifEmpty {
                SmartChannelMapper.resolveCallSign(ch.title, ch.tvgName, ch.rawGroup, allowAmbiguous = false, marketMatcher = null)
            }
            val netHint = SmartChannelMapper.detectSubchannelNetwork(ch.title)
                .ifEmpty { extractNetworkHint(ch.network) }
                .ifEmpty { extractNetworkHint(ch.title) }
            if (cs.isNotEmpty() && netHint.isNotEmpty()) {
                val idx = reverseIndex
                val csHits = idx.byCallSignNet["$cs\u0000$netHint"]?.filter { cid ->
                    val ci = idx.infoById[cid] ?: return@filter false
                    val country = countryOf(ch)
                    ci.shiftTag == shift && (ci.country == null || country == null || ci.country == country)
                }.orEmpty()
                if (csHits.size == 1) {
                    result[ch.channelId] = csHits.first()
                    continue
                }
            }

            // Rule 5: Country + compact name match (must agree on country & West/+1 shift tag; unique match only).
            val chCountry = countryOf(ch)
            val chCompact = compactKey(ch.title)
            if (chCountry != null && chCompact.length >= 3 && chCompact !in GENERIC_COMPACT_STOP) {
                val idx = reverseIndex
                val nameHits = idx.byCountryCompact["$chCountry\u0000$chCompact"]?.filter { cid ->
                    val ci = idx.infoById[cid] ?: return@filter false
                    ci.shiftTag == shift
                }.orEmpty()
                if (nameHits.size == 1) {
                    result[ch.channelId] = nameHits.first()
                    continue
                }
            }

            result[ch.channelId] = own
        }
        return result
    }

    /**
     * Replacement for the deleted `FuzzyEpgRemapper.dryRun`, using the exact same A3 rules:
     * requires unique country/shift-compatible call sign + network or exact compact name match,
     * never treats arbitrary 4-letter K/W English words as FCC call signs, and never matches across countries.
     */
    fun suggestMappings(
        unmappedChannels: List<Pair<String, String>>,
        epgCandidates: List<Pair<String, String>>,
    ): List<ProposedMapping> {
        if (unmappedChannels.isEmpty() || epgCandidates.isEmpty()) return emptyList()
        val parsedCandidates = epgCandidates.mapNotNull { (tvgId, label) ->
            if (tvgId.isBlank() || tvgId.startsWith("dialbird-name:")) return@mapNotNull null
            val info = buildCandidateInfo(tvgId.lowercase()) ?: return@mapNotNull null
            val labelNorm = SmartChannelMapper.normalizeEpgIdentity(label, fallbackCountry = info.country)
            val compact = labelNorm?.baseKey?.replace(" ", "").orEmpty().ifEmpty { info.compactName }
            val shift = info.shiftTag.ifEmpty { extractShiftTag(label) }
            Triple(tvgId to label, info.copy(compactName = compact, shiftTag = shift), info.country ?: labelNorm?.countryCode)
        }
        val byExact = HashMap<String, MutableList<Pair<Pair<String, String>, CandidateInfo>>>()
        val byCallSign = HashMap<String, MutableList<Pair<Pair<String, String>, CandidateInfo>>>()
        for ((pair, info, _) in parsedCandidates) {
            if (info.compactName.length >= 2 && info.compactName !in GENERIC_COMPACT_STOP) {
                byExact.getOrPut(info.compactName) { ArrayList() }.add(pair to info)
            }
            val cs = info.callSign.ifEmpty {
                SmartChannelMapper.extractCallSign(pair.second, "", allowAmbiguous = false)
            }
            if (cs.isNotEmpty()) {
                byCallSign.getOrPut(cs.uppercase()) { ArrayList() }.add(pair to info)
            }
        }

        val out = ArrayList<ProposedMapping>()
        for ((chId, title) in unmappedChannels) {
            if (title.isBlank() || SmartChannelMapper.isDividerOrPlaceholder(title)) continue
            val chCountry = CountryChannelFilter.detectFromTitle(title)
                ?: SmartChannelMapper.normalizeEpgIdentity(title)?.countryCode
            val chShift = extractShiftTag(title)
            val chCompact = compactKey(title)
            val chCs = SmartChannelMapper.resolveCallSign(title, "", "", allowAmbiguous = false, marketMatcher = null)
            val chNet = SmartChannelMapper.detectSubchannelNetwork(title).ifEmpty { extractNetworkHint(title) }

            fun compatible(info: CandidateInfo): Boolean {
                if (info.shiftTag != chShift) return false
                if (chCountry != null && info.country != null && chCountry != info.country) return false
                if (chCountry == null && info.country != null && byExact[chCompact]?.size ?: 0 > 1) return false
                return true
            }

            if (chCompact.isNotEmpty()) {
                val hits = byExact[chCompact]?.filter { compatible(it.second) }.orEmpty()
                val distinctIds = hits.map { it.first.first }.distinct()
                if (distinctIds.size == 1) {
                    val match = hits.first().first
                    out.add(ProposedMapping(chId, title, match.first, 1.0))
                    continue
                }
            }

            if (chCs.isNotEmpty()) {
                val hits = byCallSign[chCs.uppercase()]?.filter { (_, info) ->
                    compatible(info) && (chNet.isEmpty() || info.networkHint.isEmpty() || info.networkHint == chNet)
                }.orEmpty()
                val distinctIds = hits.map { it.first.first }.distinct()
                if (distinctIds.size == 1) {
                    val match = hits.first().first
                    out.add(ProposedMapping(chId, title, match.first, 0.95))
                    continue
                }
            }
        }
        return out
    }
}
