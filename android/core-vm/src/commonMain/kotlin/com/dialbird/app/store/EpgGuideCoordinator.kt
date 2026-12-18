package com.dialbird.app.store

import com.dialbird.app.DialbirdStore
import com.dialbird.app.DialbirdStoreKeys
import com.dialbird.app.EpgSearchResult
import com.dialbird.app.GuideProgramFilter
import com.dialbird.app.LiveNowSearchHit
import com.dialbird.app.LiveSearchMatchKind
import com.dialbird.app.MainUiState
import com.dialbird.app.SavedGuideSearch
import com.dialbird.app.SavedGuideSearches
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.EpgChannelOption
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.sports.EpgSelectionPolicy
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.sports.GameScorecardPolicy
import com.dialbird.app.data.ingest.GuideHealthPolicy
import com.dialbird.app.sports.GuideSummaryCache
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.db.FtsQuerySanitizer
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.sports.ProviderEvents
import com.dialbird.app.sports.SportsChannelMatcher
import com.dialbird.app.vm.core.VmAtomicLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * Owns EPG summary refresh, window/catch-up program queries, guide health, directory search,
 * and EPG program/saved search (`P2-03`, `P2-04`):
 * - Passes `buildFtsPrefixQuery(query)` directly to FTS queries without double-sanitizing (`P2-03`).
 * - Expands duplicate-`tvgIdLower` visible channels via `flatMap` instead of dropping sibling feeds (`P2-03`).
 * - Throttles EPG boundary rebuilds with a floor delay (`>= 5_000L` ms) and monotonic next-boundary clamping (`P2-04`).
 */
internal class EpgGuideCoordinator(
    private val store: DialbirdStore,
) {
    private val searchTokenSplitRe = Regex("[\\s_./:-]+")
    val epgIndexGen = VmAtomicLong(0L)
    val savedGuideSearches = SavedGuideSearches(store.prefs) { store.uiStateHolder.value }

    fun rebuildEpgAndSportsIndex() {
        if (!store.uiStateHolder.value.enabledModules.iptvLive) return
        refreshGuideHealth()
        if (store.uiStateHolder.value.tvGuideReplaysOnly) {
            loadReplayWindowProgramsAsync()
        }
        store.jobs.cancel(ParentalSessionCoordinator.JOB_EPG_RELOAD)
        if (!store.hostLifecycle.isHostForeground) return
        val expectedEpgGen = epgIndexGen.incrementAndGet()
        store.jobs.launchKeyed(store.parentScope, ParentalSessionCoordinator.JOB_EPG_RELOAD, store.ioDispatcher) {
            val state = store.uiStateHolder.value
            val effParent = state.effectiveParentRules
            val enabledSources = state.sources.filter { it.enabled }
            val sourcesById = enabledSources.associateBy { it.id }
            val allSourcesById = state.sources.associateBy { it.id }
            val index = SportsChannelMatcher.CatalogIndex(
                channels = state.allEnabledChannels,
                sourcesById = sourcesById,
                epgBySourceAndTvgIdLower = emptyMap(),
                epgByTvgIdLower = emptyMap(),
                replays = state.sportsReplays,
                queryProgramsOnDemand = true,
            )
            withContext(store.mainImmediate) {
                if (epgIndexGen.get() != expectedEpgGen ||
                    store.uiStateHolder.value.activeProfile.id != state.activeProfile.id ||
                    store.uiStateHolder.value.effectiveParentRules != effParent
                ) return@withContext
                store.sports.catalogIndex = index
                store.sports.recomputeMatchedSports()
            }
            val prioritySummaryIds = HashSet<String>(state.favoriteChannelIds).apply {
                state.multiView.tileChannels.forEach { add(it.channelId) }
                if (state.singlePlayer.activeChannelId.isNotEmpty()) add(state.singlePlayer.activeChannelId)
            }
            val safeChPrefs = store.parentalSession.sanitizeChannelPrefsForParental(state.channelPrefs, effParent)
            val epgChannels = state.visibleChannels.filterTo(ArrayList(state.visibleChannels.size)) { ch ->
                ch.tvgIdLower.isNotEmpty() || !safeChPrefs[ch.channelId]?.customEpgTvgId.isNullOrBlank()
            }.also { list ->
                val seen = list.mapTo(HashSet(list.size)) { it.channelId }
                for (ch in state.allEnabledChannels) {
                    if (ch.channelId in prioritySummaryIds && ch.channelId !in seen &&
                        (ch.tvgIdLower.isNotEmpty() || !safeChPrefs[ch.channelId]?.customEpgTvgId.isNullOrBlank())
                    ) {
                        list.add(ch)
                        seen.add(ch.channelId)
                    }
                }
            }
            var revision = SyncRepository.epgRevision.value
            var cache = GuideSummaryCache(epgChannels)
            val epgChannelIdSet = epgChannels.mapTo(HashSet(epgChannels.size)) { it.channelId }
            val summaryRefreshTimes = HashMap<String, Long>((epgChannels.size * 4) / 3 + 1)
            var nextSummaryRefresh = Long.MIN_VALUE
            var lastSummaryClock = Long.MIN_VALUE
            var nextEventRefresh = 0L
            val sportsChannels = state.visibleChannels.filter(ProviderEvents::candidate)
            val maxSrcOff = enabledSources.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
            while (true) {
                val published = SyncRepository.epgRevision.value
                if (published != revision) {
                    revision = published
                    cache = GuideSummaryCache(epgChannels)
                    summaryRefreshTimes.clear()
                    nextSummaryRefresh = Long.MIN_VALUE
                    lastSummaryClock = Long.MIN_VALUE
                    nextEventRefresh = 0L
                }
                val now = store.storePlatform.currentTimeMs() / 1000L
                val clockMovedBack = now < lastSummaryClock
                lastSummaryClock = now
                val summaries = if (clockMovedBack || now >= nextSummaryRefresh) {
                    val dueChannels = if (clockMovedBack || nextSummaryRefresh == Long.MIN_VALUE) {
                        epgChannels
                    } else {
                        epgChannels.filter { (summaryRefreshTimes[it.channelId] ?: Long.MIN_VALUE) <= now }
                    }
                    val prefetched = HashMap<String, List<EpgProgramEntity>>(dueChannels.size * 2)
                    val chunks = dueChannels.chunked(96)
                    for ((chunkIdx, batch) in chunks.withIndex()) {
                        ensureActive()
                        val rows = queryChannelPrograms(
                            channels = batch,
                            windowStartSec = now,
                            windowEndSec = now + GuideSummaryCache.SEARCH_HORIZON,
                            sourcesByIdOverride = allSourcesById,
                            maxSrcOffOverride = maxSrcOff,
                        )
                        prefetched.putAll(rows)
                        for (ch in batch) {
                            val (cur, nxt) = EpgSelectionPolicy.selectCurrentAndNext(rows[ch.channelId].orEmpty(), now)
                            val boundary = cur?.endEpochSec ?: nxt?.startEpochSec ?: Long.MAX_VALUE
                            val rawNext = if (nxt == null) minOf(now + 3600L, boundary) else boundary
                            summaryRefreshTimes[ch.channelId] = if (rawNext == Long.MAX_VALUE) {
                                Long.MAX_VALUE
                            } else {
                                rawNext.coerceAtLeast(now + MIN_BOUNDARY_STEP_SEC)
                            }
                        }
                        if (chunkIdx < chunks.lastIndex) {
                            delay(CHUNK_YIELD_MS)
                        }
                    }
                    nextSummaryRefresh = summaryRefreshTimes.values.minOrNull() ?: Long.MAX_VALUE
                    cache.refresh(now) { _, _, _ -> prefetched }
                } else {
                    null
                }
                if (summaries != null) withContext(store.mainImmediate) {
                    if (epgIndexGen.get() != expectedEpgGen ||
                        store.uiStateHolder.value.activeProfile.id != state.activeProfile.id ||
                        store.uiStateHolder.value.effectiveParentRules != effParent
                    ) return@withContext
                    val enabledById = store.catalogProjection.enabledChannelsById
                    store.uiStateHolder.update { cur ->
                        val preservedShortEpg = cur.epgByChannelId.filter { (chId, progs) ->
                            chId !in epgChannelIdSet &&
                                chId in enabledById &&
                                progs.any { p -> p.endEpochSec > now }
                        }
                        val mergedSummaries = if (preservedShortEpg.isEmpty()) summaries else preservedShortEpg + summaries
                        val updatedSp = if (cur.singlePlayer.isSinglePlayerOpen && cur.singlePlayer.isLiveStream) {
                            val chId = cur.singlePlayer.activeChannelId
                            val ch = enabledById[chId]
                            val (nowProg, nextProg) = EpgSelectionPolicy.selectCurrentAndNext(mergedSummaries[chId].orEmpty(), now)
                            val canStartOver = ch != null && ch.hasCatchup && nowProg != null &&
                                StreamUrlResolver.isCatchupAvailable(ch, nowProg, now) &&
                                !(cur.effectiveParentRules.restricted && cur.effectiveParentRules.lockReplays)
                            cur.singlePlayer.copy(
                                subtitle = nowProg?.title.orEmpty(),
                                currentProgramTitle = nowProg?.title.orEmpty(),
                                currentProgramStartSec = nowProg?.startEpochSec ?: 0L,
                                currentProgramEndSec = nowProg?.endEpochSec ?: 0L,
                                nextProgramTitle = nextProg?.title.orEmpty(),
                                canStartOverCurrentProgram = canStartOver,
                            )
                        } else {
                            cur.singlePlayer
                        }
                        cur.copy(epgByChannelId = mergedSummaries, epgSummaryEpochSec = now, singlePlayer = updatedSp)
                    }
                    store.uxPersonalization.evaluateFollowedProgrammesAsync()
                }
                if (now >= nextEventRefresh) {
                    val programs = mutableMapOf<String, List<EpgProgramEntity>>()
                    for ((days, members) in sportsChannels.groupBy { if (it.hasCatchup) it.catchupDays.coerceIn(0, 14) else 0 }) {
                        for (chunk in members.chunked(160)) {
                            ensureActive()
                            queryChannelPrograms(
                                chunk,
                                now - days * 86_400L,
                                now + 86_400L,
                                sourcesByIdOverride = allSourcesById,
                                maxSrcOffOverride = maxSrcOff,
                            ).forEach { (channelId, rows) ->
                                val relevant = rows.filter {
                                    now in it.startEpochSec until it.endEpochSec ||
                                        SmartChannelMapper.isNamedProviderEvent(it.title) ||
                                        SmartChannelMapper.isNamedProviderEvent(it.subtitle)
                                }
                                if (relevant.isNotEmpty()) programs[channelId] = relevant
                            }
                        }
                    }
                    val listings = ProviderEvents.discover(sportsChannels, programs, now)
                    withContext(store.mainImmediate) {
                        if (epgIndexGen.get() == expectedEpgGen &&
                            store.uiStateHolder.value.activeProfile.id == state.activeProfile.id &&
                            store.uiStateHolder.value.effectiveParentRules == effParent
                        ) {
                            store.uiStateHolder.update { it.copy(providerEvents = listings) }
                        }
                    }
                    nextEventRefresh = now + 300L
                }
                if (epgChannels.isEmpty() && sportsChannels.isEmpty()) break
                val waitMs = cache.delayMillis(store.storePlatform.currentTimeMs() / 1000L)
                    .coerceAtLeast(MIN_EPG_REFRESH_POLL_MS)
                withTimeoutOrNull(waitMs) {
                    SyncRepository.epgRevision.first { it != revision }
                }
            }
        }
    }

    suspend fun loadProgramsForWindow(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
    ): Map<String, List<EpgProgramEntity>> = withContext(store.ioDispatcher) {
        queryChannelPrograms(channels, windowStartSec, windowEndSec)
    }

    suspend fun queryChannelPrograms(
        channels: List<ChannelEntity>,
        windowStartSec: Long,
        windowEndSec: Long,
        sourcesByIdOverride: Map<String, PlaylistSourceEntity>? = null,
        maxSrcOffOverride: Int? = null,
    ): Map<String, List<EpgProgramEntity>> {
        if (channels.isEmpty()) return emptyMap()
        val st = store.uiStateHolder.value
        val safeChPrefs = store.parentalSession.sanitizeChannelPrefsForParental(st.channelPrefs, st.effectiveParentRules)
        val allSourcesById = sourcesByIdOverride ?: st.sources.associateBy { it.id }
        val maxSrcOff = maxSrcOffOverride
            ?: allSourcesById.values.filter { it.enabled }.maxOfOrNull { abs(it.epgOffsetMinutes) }
            ?: 0
        var maxChOff = 0
        val tvgs = LinkedHashSet<String>(channels.size)
        for (ch in channels) {
            val pref = safeChPrefs[ch.channelId]
            val effTvg = pref?.customEpgTvgId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: ch.tvgIdLower
            if (effTvg.isNotEmpty()) tvgs.add(effTvg)
            val off = abs((pref?.epgOffsetMinutes ?: 0) + ch.tvgShiftMinutes)
            if (off > maxChOff) maxChOff = off
        }
        if (tvgs.isEmpty()) return emptyMap()
        val padSec = (maxSrcOff + maxChOff) * 60L
        val allTvgs = tvgs.toList()
        val rows = if (allTvgs.size <= 450) {
            store.db.epgProgramDao().getProgramsForTvgsInWindow(
                tvgIdsLower = allTvgs,
                windowStartSec = windowStartSec - padSec,
                windowEndSec = windowEndSec + padSec,
            )
        } else {
            val acc = ArrayList<EpgProgramEntity>()
            for (chunk in allTvgs.chunked(450)) {
                acc.addAll(
                    store.db.epgProgramDao().getProgramsForTvgsInWindow(
                        tvgIdsLower = chunk,
                        windowStartSec = windowStartSec - padSec,
                        windowEndSec = windowEndSec + padSec,
                    ),
                )
            }
            acc
        }
        if (rows.isEmpty()) return emptyMap()
        return GuideSummaryCache.resolveProgramsByChannel(
            channels = channels,
            programs = rows,
            channelPrefs = safeChPrefs,
            sourcesById = allSourcesById,
            windowStartSec = windowStartSec,
            windowEndSec = windowEndSec,
        )
    }

    suspend fun loadChannelCatchupPrograms(channel: ChannelEntity): List<EpgProgramEntity> =
        withContext(store.ioDispatcher) {
            val nowSec = store.storePlatform.currentTimeMs() / 1000L
            val days = channel.catchupDays.coerceIn(1, 14)
            queryChannelPrograms(
                channels = listOf(channel),
                windowStartSec = nowSec - (days * 86_400L) - 3600L,
                windowEndSec = nowSec + 3600L,
            )[channel.channelId].orEmpty()
        }

    fun refreshGuideHealth() {
        if (!store.uiStateHolder.value.enabledModules.iptvLive) return
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_GUIDE_HEALTH, store.ioDispatcher) {
            val snapshot = runSuspendCatching { store.sync.readGuideHealthSnapshot() }.getOrDefault(emptyMap())
            val st = store.uiStateHolder.value
            val enabledSources = st.sources.filter { it.enabled }
            val extraSources = runSuspendCatching { store.db.extraEpgSourceDao().getAll() }.getOrDefault(st.extraEpgSources)
            val totalPrograms = (enabledSources.sumOf { it.lastSyncEpgCount.coerceAtLeast(0) } +
                extraSources.filter { it.enabled }.sumOf { it.programCount.coerceAtLeast(0) })
                .coerceAtLeast(snapshot.values.sumOf { it.programsKept.coerceAtLeast(0) })
            val summary = GuideHealthPolicy.evaluate(
                enabledSources = enabledSources,
                entriesBySourceId = snapshot,
                extraEpgSources = extraSources,
                totalVisibleChannels = st.visibleChannels.size,
                totalGuidePrograms = totalPrograms,
                isSyncing = st.isSyncing,
            )
            withContext(store.mainImmediate) {
                store.uiStateHolder.update { it.copy(guideHealth = summary, guideHealthBySource = snapshot) }
            }
        }
    }

    fun setTvGuideReplaysOnly(replaysOnly: Boolean) {
        store.uiStateHolder.update {
            it.copy(
                tvGuideReplaysOnly = replaysOnly,
                replayWindowProgramsByChannelId = if (!replaysOnly) emptyMap() else it.replayWindowProgramsByChannelId,
            )
        }
        if (replaysOnly) {
            loadReplayWindowProgramsAsync()
        } else {
            store.jobs.cancel(SettingsCoordinator.JOB_REPLAY_GUIDE_LOAD)
        }
    }

    fun loadReplayWindowProgramsAsync() {
        store.jobs.launchKeyed(store.parentScope, SettingsCoordinator.JOB_REPLAY_GUIDE_LOAD, store.ioDispatcher) {
            val st = store.uiStateHolder.value
            val catchupChannels = st.visibleChannels.filter { it.hasCatchup }
            if (catchupChannels.isEmpty()) {
                withContext(store.mainImmediate) {
                    store.uiStateHolder.update { it.copy(replayWindowProgramsByChannelId = emptyMap()) }
                }
                return@launchKeyed
            }
            val nowSec = store.storePlatform.currentTimeMs() / 1000L
            val maxDays = catchupChannels.maxOfOrNull { it.catchupDays.coerceIn(1, 14) } ?: 7
            val winStart = nowSec - (maxDays * 86_400L) - 3600L
            val winEnd = nowSec + 1800L
            val loaded = queryChannelPrograms(catchupChannels, winStart, winEnd)
            ensureActive()
            withContext(store.mainImmediate) {
                if (store.uiStateHolder.value.tvGuideReplaysOnly) {
                    store.uiStateHolder.update { it.copy(replayWindowProgramsByChannelId = loaded) }
                }
            }
        }
    }

    internal fun buildFtsPrefixQuery(raw: String): String? {
        if (raw.length < 2 || raw.any {
                it in charArrayOf('"', '*', '(', ')', '-', '+', '^', ':', '{', '}', '[', ']', '~') ||
                    it.code < 0x20 || it.code == 0x7F
            }
        ) {
            return null
        }
        val terms = FtsQuerySanitizer.sanitize(raw)?.split(' ')?.filter { it.isNotEmpty() } ?: return null
        if (terms.isEmpty() || terms.any { it.length < 2 }) return null
        return terms.joinToString(" ") { "$it*" }
    }

    private fun matchesQueryTerm(candidate: String?, rawTrimmed: String, normTrimmed: String): Boolean {
        if (candidate.isNullOrEmpty()) return false
        if (candidate.contains(rawTrimmed, ignoreCase = true)) return true
        if (normTrimmed.isEmpty()) return false
        return SmartChannelMapper.normalizeProviderText(candidate).uppercase().contains(normTrimmed)
    }

    private fun matchesDirectoryToken(
        ch: ChannelEntity,
        pref: ChannelPrefEntity?,
        token: String,
        normToken: String,
    ): Boolean {
        if (ch.title.contains(token, ignoreCase = true) ||
            ch.tvgName.contains(token, ignoreCase = true) ||
            ch.callSign.contains(token, ignoreCase = true) ||
            ch.network.contains(token, ignoreCase = true) ||
            ch.bucket.contains(token, ignoreCase = true) ||
            ch.rawGroup.contains(token, ignoreCase = true) ||
            ch.channelNumber?.toString()?.contains(token, ignoreCase = true) == true ||
            pref?.customTitle?.contains(token, ignoreCase = true) == true ||
            pref?.customGroup?.contains(token, ignoreCase = true) == true
        ) {
            return true
        }
        if (normToken.isEmpty()) return false
        if (ch.normBlob.contains(normToken, ignoreCase = true)) return true
        return matchesQueryTerm(pref?.customTitle, token, normToken) ||
            matchesQueryTerm(pref?.customGroup, token, normToken)
    }

    private fun matchesDirectoryQuery(
        ch: ChannelEntity,
        pref: ChannelPrefEntity?,
        trimmed: String,
        normTrimmed: String,
        rawTokens: List<String>,
        normTokens: List<String>,
    ): Boolean {
        if (ch.channelNumber?.toString() == trimmed) return true
        if (rawTokens.isEmpty()) {
            return matchesDirectoryToken(ch, pref, trimmed, normTrimmed)
        }
        return rawTokens.indices.all { idx ->
            val rawTok = rawTokens[idx]
            val normTok = normTokens.getOrElse(idx) { "" }
            matchesDirectoryToken(ch, pref, rawTok, normTok)
        }
    }

    fun setDirectorySearchQuery(q: String) {
        store.storePlatform.savedStateSetString(DialbirdStoreKeys.KEY_DIRECTORY_SEARCH, q)
        store.jobs.cancel(ParentalSessionCoordinator.JOB_SEARCH)
        store.uiStateHolder.update {
            it.copy(
                directorySearchQuery = q,
                ftsSearchChannelIds = null,
                epgSearchResults = emptyList(),
                liveNowSearchResults = emptyList(),
            )
        }
        val trimmed = q.trim()
        if (trimmed.isBlank()) return
        store.jobs.launchKeyed(store.parentScope, ParentalSessionCoordinator.JOB_SEARCH, store.ioDispatcher) {
            delay(180L)
            ensureActive()
            val stSnap = store.uiStateHolder.value
            val chPrefs = stSnap.channelPrefs
            val safeChPrefs = store.parentalSession.sanitizeChannelPrefsForParental(chPrefs, stSnap.effectiveParentRules)
            val visibleIds = stSnap.visibleChannels.mapTo(HashSet()) { it.channelId }
            val ftsExpr = buildFtsPrefixQuery(trimmed)
            val ftsHits = if (ftsExpr != null) {
                runSuspendCatching { store.db.channelDao().searchAllVisibleFtsIds(ftsExpr, visibleIds) }.getOrNull()
            } else null
            ensureActive()
            val normTrimmed = SmartChannelMapper.normalizeProviderText(trimmed).uppercase()
            val rawTokens = trimmed.split(searchTokenSplitRe).map { it.trim() }.filter { it.isNotEmpty() }
            val normTokens = rawTokens.map { SmartChannelMapper.normalizeProviderText(it).uppercase() }
            val directAndPrefHits = HashSet<String>()
            for ((chId, pref) in safeChPrefs) {
                if (chId !in visibleIds) continue
                if (rawTokens.size <= 1) {
                    if (matchesQueryTerm(pref.customTitle, trimmed, normTrimmed) || matchesQueryTerm(pref.customGroup, trimmed, normTrimmed)) {
                        directAndPrefHits.add(chId)
                    }
                }
            }
            for (ch in stSnap.visibleChannels) {
                val pref = safeChPrefs[ch.channelId]
                if (matchesDirectoryQuery(ch, pref, trimmed, normTrimmed, rawTokens, normTokens)) {
                    directAndPrefHits.add(ch.channelId)
                }
            }
            val likeHits = if (directAndPrefHits.isEmpty() && ftsHits.isNullOrEmpty()) {
                runSuspendCatching { store.db.channelDao().searchChannelsLike(trimmed, limit = 250).map { it.channelId }.toSet() }.getOrDefault(emptySet())
            } else emptySet()
            ensureActive()
            val mergedHits: Set<String> = directAndPrefHits + ftsHits.orEmpty() + likeHits
            val epgMatched = collectEligibleGuideMatches(stSnap, trimmed, includeCatchupDays = 0, limit = 30)
            val liveNowMatched = collectLiveNowMatches(
                state = stSnap,
                trimmed = trimmed,
                limit = 40,
                precomputedEpg = epgMatched,
                precomputedChannelIds = mergedHits,
            )
            ensureActive()
            store.uiStateHolder.update { current ->
                if (current.directorySearchQuery == q) {
                    current.copy(
                        ftsSearchChannelIds = mergedHits,
                        epgSearchResults = epgMatched,
                        liveNowSearchResults = liveNowMatched,
                    )
                } else current
            }
        }
    }

    private fun buildChannelByTvgIndex(
        channels: List<ChannelEntity>,
        safeChPrefs: Map<String, ChannelPrefEntity>,
    ): Map<String, List<ChannelEntity>> {
        val chByTvg = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in channels) {
            val customTvg = safeChPrefs[ch.channelId]?.customEpgTvgId?.trim()?.lowercase().orEmpty()
            val effTvg = customTvg.ifEmpty { ch.tvgIdLower }
            if (effTvg.isNotEmpty()) chByTvg.getOrPut(effTvg) { mutableListOf() }.add(ch)
        }
        return chByTvg
    }

    suspend fun runSavedGuideSearch(owner: String, search: SavedGuideSearch, limit: Int = 150): List<EpgSearchResult> =
        withContext(store.ioDispatcher) {
            val state = store.uiStateHolder.value
            if (state.activeProfile.id != owner || !savedGuideSearches.allowed(owner) || !search.valid()) {
                return@withContext emptyList()
            }
            val zone = store.localeHost.displayTimeZone(state.useDeviceLocalTimezone, state.manualTimezoneId)
            val filter = GuideProgramFilter(
                search,
                zone,
                state,
                localAllowed = store::canAccessRecording,
                serverAllowed = store::canAccessDispatcharrRecording,
            )
            val hits = collectEligibleGuideMatches(state, search.query.trim(), 7, limit.coerceIn(1, 150), filter)
            val current = store.uiStateHolder.value
            if (!savedGuideSearches.allowed(owner) || current.activeProfile != state.activeProfile ||
                current.effectiveParentRules != state.effectiveParentRules || current.visibleChannels != state.visibleChannels
            ) emptyList() else hits
        }

    suspend fun searchGuidePrograms(
        query: String,
        includeCatchupDays: Int = 7,
        limit: Int = 150,
    ): List<EpgSearchResult> = withContext(store.ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        collectEligibleGuideMatches(store.uiStateHolder.value, trimmed, includeCatchupDays, limit.coerceIn(1, 150))
    }

    suspend fun searchLiveNowMatches(
        query: String,
        limit: Int = 60,
    ): List<LiveNowSearchHit> = withContext(store.ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        collectLiveNowMatches(store.uiStateHolder.value, trimmed, limit.coerceIn(1, 150))
    }

    private fun gameMatchesLiveQuery(
        game: GameEventItem,
        rawTokens: List<String>,
        normTokens: List<String>,
    ): Boolean {
        if (rawTokens.isEmpty()) return false
        val hayRaw = buildString {
            append(game.title).append(' ')
            append(game.shortTitle).append(' ')
            append(game.leagueLabel).append(' ')
            append(game.homeTeam.name).append(' ')
            append(game.homeTeam.shortName).append(' ')
            append(game.homeTeam.abbreviation).append(' ')
            append(game.awayTeam.name).append(' ')
            append(game.awayTeam.shortName).append(' ')
            append(game.awayTeam.abbreviation)
        }
        val hayNorm = SmartChannelMapper.normalizeProviderText(hayRaw).uppercase()
        return rawTokens.indices.all { i ->
            val raw = rawTokens[i]
            val norm = normTokens.getOrElse(i) { "" }
            hayRaw.contains(raw, ignoreCase = true) || (norm.isNotEmpty() && hayNorm.contains(norm))
        }
    }

    internal suspend fun collectLiveNowMatches(
        state: MainUiState,
        trimmed: String,
        limit: Int,
        precomputedEpg: List<EpgSearchResult>? = null,
        precomputedChannelIds: Set<String>? = null,
    ): List<LiveNowSearchHit> {
        if (trimmed.isEmpty() || state.visibleChannels.isEmpty()) return emptyList()
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val visibleById = HashMap<String, ChannelEntity>(state.visibleChannels.size)
        for (ch in state.visibleChannels) {
            if (ch.channelId !in visibleById) visibleById[ch.channelId] = ch
        }
        val byChannelId = LinkedHashMap<String, LiveNowSearchHit>()

        // 1. Live EPG matches (every distinct HD/SD/alternate feed stays its own row).
        val epgHits = precomputedEpg ?: collectEligibleGuideMatches(state, trimmed, includeCatchupDays = 0, limit = limit)
        for (hit in epgHits) {
            if (nowSec !in hit.program.startEpochSec until hit.program.endEpochSec) continue
            val ch = visibleById[hit.channel.channelId] ?: continue
            if (ch.channelId !in byChannelId) {
                byChannelId[ch.channelId] = LiveNowSearchHit(
                    channel = ch,
                    program = hit.program,
                    matchKind = LiveSearchMatchKind.EPG_LIVE,
                )
            }
        }

        // 2. Local Sports Hub corroboration (zero network calls; strictly filtered by visibleById / parental rules).
        val rawTokens = trimmed.split(searchTokenSplitRe).map { it.trim() }.filter { it.isNotEmpty() }
        val normTokens = rawTokens.map { SmartChannelMapper.normalizeProviderText(it).uppercase() }
        for (game in state.games) {
            if (!game.isLive || game.isCompleted) continue
            if (!gameMatchesLiveQuery(game, rawTokens, normTokens)) continue
            val gameLabel = game.shortTitle.ifBlank { game.title }
            for (feed in game.feeds) {
                if (!GameScorecardPolicy.isVerifiedLiveBroadcast(feed)) continue
                val ch = visibleById[feed.channelId] ?: continue
                val existing = byChannelId[ch.channelId]
                if (existing != null) {
                    byChannelId[ch.channelId] = existing.copy(
                        verifiedGameLabel = existing.verifiedGameLabel.ifBlank { gameLabel },
                        isVerifiedLiveGame = true,
                    )
                } else {
                    val liveProg = EpgSelectionPolicy.selectCurrentAndNext(
                        state.epgByChannelId[ch.channelId].orEmpty(),
                        nowSec,
                    ).first
                    byChannelId[ch.channelId] = LiveNowSearchHit(
                        channel = ch,
                        program = liveProg,
                        matchKind = LiveSearchMatchKind.SPORTS_VERIFIED_LIVE,
                        verifiedGameLabel = gameLabel,
                        isVerifiedLiveGame = true,
                    )
                }
            }
        }

        // 3. Matching station names not already surfaced via live EPG or Sports Hub.
        val matchingChannels: List<ChannelEntity> = if (precomputedChannelIds != null) {
            precomputedChannelIds.mapNotNull { visibleById[it] }
        } else {
            searchGuideChannels(trimmed, limit = limit)
        }
        for (ch in matchingChannels) {
            if (ch.channelId in byChannelId) continue
            val liveProg = EpgSelectionPolicy.selectCurrentAndNext(
                state.epgByChannelId[ch.channelId].orEmpty(),
                nowSec,
            ).first
            byChannelId[ch.channelId] = LiveNowSearchHit(
                channel = ch,
                program = liveProg,
                matchKind = LiveSearchMatchKind.CHANNEL_NAME,
            )
        }

        return byChannelId.values.sortedWith(
            compareBy<LiveNowSearchHit>(
                {
                    when {
                        it.isVerifiedLiveGame -> 0
                        it.matchKind == LiveSearchMatchKind.EPG_LIVE -> 1
                        it.matchKind == LiveSearchMatchKind.SPORTS_VERIFIED_LIVE -> 1
                        else -> 2
                    }
                },
                { -it.channel.heightPx },
                { it.channel.title.lowercase() },
                { it.channel.channelId },
            ),
        ).take(limit.coerceIn(1, 150))
    }

    suspend fun searchGuideChannels(query: String, limit: Int = 80): List<ChannelEntity> = withContext(store.ioDispatcher) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val state = store.uiStateHolder.value
        val safePrefs = store.parentalSession.sanitizeChannelPrefsForParental(state.channelPrefs, state.effectiveParentRules)
        val normalized = SmartChannelMapper.normalizeProviderText(trimmed).uppercase()
        val tokens = trimmed.split(searchTokenSplitRe).filter { it.isNotBlank() }
        val normalizedTokens = tokens.map { SmartChannelMapper.normalizeProviderText(it).uppercase() }
        state.visibleChannels.mapNotNull { channel ->
            val pref = safePrefs[channel.channelId]
            if (!matchesDirectoryQuery(channel, pref, trimmed, normalized, tokens, normalizedTokens)) {
                return@mapNotNull null
            }
            val title = pref?.customTitle?.takeIf { it.isNotBlank() } ?: channel.title
            val rank = when {
                channel.channelNumber?.toString() == trimmed -> 0
                title.equals(trimmed, ignoreCase = true) || channel.callSign.equals(trimmed, ignoreCase = true) -> 1
                channel.callSign.startsWith(trimmed, ignoreCase = true) -> 2
                title.startsWith(trimmed, ignoreCase = true) || channel.tvgName.startsWith(trimmed, ignoreCase = true) -> 3
                matchesQueryTerm(title, trimmed, normalized) ||
                    matchesQueryTerm(channel.tvgName, trimmed, normalized) -> 4
                else -> 5
            }
            Triple(rank, title, channel)
        }.sortedWith(
            compareBy({ it.first }, { it.second.lowercase() }, { it.third.channelId }),
        ).take(limit.coerceIn(1, 150)).map { it.third }
    }

    suspend fun searchEpgChannels(query: String, limit: Int = 80): List<EpgChannelOption> {
        val st = store.uiStateHolder.value
        if (st.isMutationRestricted || st.effectiveParentRules.restricted) return emptyList()
        return withContext(store.ioDispatcher) {
            runSuspendCatching {
                store.db.epgProgramDao().searchDistinctEpgChannels(query.trim(), limit.coerceIn(1, 200))
            }.getOrDefault(emptyList())
        }
    }

    internal suspend fun collectEligibleGuideMatches(
        state: MainUiState,
        query: String,
        includeCatchupDays: Int,
        limit: Int,
        savedFilter: GuideProgramFilter? = null,
    ): List<EpgSearchResult> {
        val nowSec = store.storePlatform.currentTimeMs() / 1000L
        val allSources = state.sources.associateBy { it.id }
        val enabledSources = allSources.filterValues { it.enabled }
        val channelPrefs = state.channelPrefs
        val safePrefs = store.parentalSession.sanitizeChannelPrefsForParental(channelPrefs, state.effectiveParentRules)
        val channelsByTvg = buildChannelByTvgIndex(state.visibleChannels, safePrefs)
        if (channelsByTvg.isEmpty()) return emptyList()
        val sourceOffset = enabledSources.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0
        val channelOffset = (channelPrefs.values.maxOfOrNull { abs(it.epgOffsetMinutes) } ?: 0) +
            (state.visibleChannels.maxOfOrNull { abs(it.tvgShiftMinutes) } ?: 0)
        val offsetPaddingSec = ((sourceOffset + channelOffset).coerceAtMost(24 * 60)) * 60L
        val lockReplays = state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays
        val catchupDays = if (lockReplays) 0 else includeCatchupDays.coerceIn(0, 14)
        val minDisplayEnd = nowSec - catchupDays * 86_400L
        val minDatabaseEnd = minDisplayEnd - offsetPaddingSec
        val epgDao = store.db.epgProgramDao()
        val availablePairs = runSuspendCatching {
            epgDao.getAvailableTvgSourcePairs(channelsByTvg.keys.toList(), minDatabaseEnd)
        }.getOrDefault(emptyList())
        val winnerByChannel = GuideSummaryCache.resolveWinningSourceByChannel(
            channels = state.visibleChannels,
            availableTvgSources = availablePairs,
            channelPrefs = safePrefs,
            sourcesById = allSources,
        )
        val selectedChannels = linkedMapOf<String, MutableMap<String, MutableList<ChannelEntity>>>()
        for ((tvgId, channels) in channelsByTvg) {
            for (channel in channels) {
                val sourceId = winnerByChannel[channel.channelId] ?: continue
                val tvgs = selectedChannels.getOrPut(sourceId) { linkedMapOf() }
                tvgs.getOrPut(tvgId) { mutableListOf() }.add(channel)
            }
        }
        val order = compareBy<EpgSearchResult>(
            {
                when {
                    nowSec in it.program.startEpochSec until it.program.endEpochSec -> 0
                    it.program.startEpochSec >= nowSec -> 1
                    else -> 2
                }
            },
            { if (it.program.endEpochSec <= nowSec) -it.program.startEpochSec else it.program.startEpochSec },
            { it.channel.channelId },
            { it.program.id },
        )
        suspend fun collect(ftsQuery: String?): List<EpgSearchResult> {
            var best: List<EpgSearchResult> = emptyList()
            val pageSize = 512
            for ((sourceId, tvgs) in selectedChannels) {
                val channelOptions = tvgs.mapValues { (_, channels) -> channels.sortedBy { it.sourceId != sourceId } }
                for (tvgsChunk in channelOptions.keys.chunked(900)) {
                    var afterId = Long.MIN_VALUE
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val page = runSuspendCatching {
                            if (ftsQuery != null) {
                                epgDao.searchWinningProgramsFtsPage(ftsQuery, sourceId, tvgsChunk, minDatabaseEnd, afterId, pageSize)
                            } else {
                                epgDao.searchWinningProgramsLikePage(query, sourceId, tvgsChunk, minDatabaseEnd, afterId, pageSize)
                            }
                        }.getOrDefault(emptyList())
                        // P2-03: expand all eligible sibling channels sharing tvgIdLower instead of dropping after the first.
                        val matches = page.flatMap { rawProgram ->
                            channelOptions[rawProgram.tvgIdLower].orEmpty().mapNotNull { channel ->
                                val sourceShift = enabledSources[sourceId]?.epgOffsetMinutes ?: 0
                                val channelShift = (channelPrefs[channel.channelId]?.epgOffsetMinutes ?: 0) + channel.tvgShiftMinutes
                                val display = rawProgram.withDisplayOffset(sourceShift + channelShift)
                                val eligible = display.endEpochSec > nowSec ||
                                    (catchupDays > 0 && display.endEpochSec >= minDisplayEnd &&
                                        StreamUrlResolver.isCatchupAvailable(channel, display, nowSec))
                                if (eligible && savedFilter?.accepts(channel, display) != false) EpgSearchResult(channel, display) else null
                            }
                        }
                        if (matches.isNotEmpty()) {
                            best = (best + matches).sortedWith(order)
                                .distinctBy { savedFilter?.airingKey(it) ?: (it.channel.channelId to it.program.startEpochSec) }
                                .take(limit)
                        }
                        if (page.size < pageSize) break
                        afterId = page.last().id
                    }
                }
            }
            return best
        }

        // P2-03: buildFtsPrefixQuery already invokes FtsQuerySanitizer.sanitize; do NOT double-sanitize its `*` tokens.
        val fts = buildFtsPrefixQuery(query)
        if (fts != null) {
            val matches = collect(fts)
            if (matches.isNotEmpty()) return matches
        }
        return collect(ftsQuery = null)
    }

    private companion object {
        const val MIN_EPG_REFRESH_POLL_MS = 5_000L
        const val MIN_BOUNDARY_STEP_SEC = 5L
        const val CHUNK_YIELD_MS = 10L
    }
}
