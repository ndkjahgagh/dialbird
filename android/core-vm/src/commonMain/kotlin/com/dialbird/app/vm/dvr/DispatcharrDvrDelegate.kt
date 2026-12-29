package com.dialbird.app.vm.dvr

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.DispatcharrChannelMatcher
import com.dialbird.app.data.ingest.DispatcharrConfig
import com.dialbird.app.data.ingest.DispatcharrDvrClient
import com.dialbird.app.data.ingest.DispatcharrDvrPrivilege
import com.dialbird.app.data.ingest.DispatcharrHttpException
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.data.ingest.fromSecrets
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.store.CatalogIndex
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.DispatcharrPlayback
import com.dialbird.app.vm.DispatcharrProgress
import com.dialbird.app.vm.DispatcharrRefreshGate
import com.dialbird.app.vm.core.SynchronizedVmMap
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/** Dispatcharr server DVR refresh, scheduling/mutation, and scoped playback bookmark management. */
internal class DispatcharrDvrDelegate(
    private val ctx: DvrSharedContext,
) {
    @Volatile private var rawDispatcharrRecordings: List<DispatcharrServerRecording> = emptyList()
    private val dispatcharrRefreshGate = DispatcharrRefreshGate()
    private val dispatcharrConfiguredCache = SynchronizedVmMap<String, Boolean>()
    private val bookmarkLock = Mutex()
    private val scheduleLock = Mutex()
    private data class Booking(val account: String, val channelId: Int, val from: Long, val to: Long)
    private val pendingWindows = LinkedHashMap<Booking, Pair<Long, Long>>()
    private val openPlaybackGen = VmAtomicLong(0L)
    @Volatile private var currentPlayback: Pair<String, Any>? = null
    @Volatile private var dispatcharrRefreshJob: Job? = null

    fun visibleDispatcharrRecordings(state: MainUiState): List<DispatcharrServerRecording> =
        rawDispatcharrRecordings.filter { canAccessDispatcharrRecording(it, state) }

    fun shutdownAndClear() {
        dispatcharrRefreshGate.reset()
        dispatcharrRefreshJob?.cancel()
        dispatcharrRefreshJob = null
        rawDispatcharrRecordings = emptyList()
        dispatcharrConfiguredCache.clear()
        ctx.dispatcharrDvrClient.clearCachedLogins()
        currentPlayback = null
        openPlaybackGen.incrementAndGet()
        ctx.ui.update {
            it.copy(
                dispatcharrRecordings = emptyList(),
                dispatcharrDvrPrivilegesBySource = emptyMap(),
                isSyncingDispatcharrDvr = false,
            )
        }
    }

    private fun sameDispatcharrIdentity(a: SourceSecrets, b: SourceSecrets): Boolean =
        a.dispatcharrUrl.trim() == b.dispatcharrUrl.trim() &&
            a.dispatcharrProfile.trim() == b.dispatcharrProfile.trim() &&
            a.dispatcharrApiUsername.trim() == b.dispatcharrApiUsername.trim() &&
            a.dispatcharrApiPassword == b.dispatcharrApiPassword

    /**
     * Persists a newly refreshed JWT under [DvrSharedContext.configMutex] if credentials haven't concurrently changed.
     * Returns `true` only when the secret store is confirmed to hold [newToken].
     */
    private suspend fun persistRefreshedDispatcharrToken(
        sourceId: String,
        newToken: String,
        expectedSecrets: SourceSecrets,
    ): Boolean {
        val provider = ctx.sourceSecretProvider ?: return false
        return ctx.configMutex.withLock {
            val existing = try {
                provider.getSecrets(sourceId)
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                null
            } ?: return@withLock false
            if (!sameDispatcharrIdentity(expectedSecrets, existing)) return@withLock false
            // A parallel call may have stored the shared token already.
            if (existing.dispatcharrApiToken == newToken) return@withLock true
            if (expectedSecrets.dispatcharrApiToken != existing.dispatcharrApiToken) return@withLock false
            try {
                provider.setSecrets(sourceId, existing.copy(dispatcharrApiToken = newToken))
                ctx.host.refreshActiveConfiguredSecrets()
                true
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                false
            }
        }
    }

    private inner class TokenRefreshTracker(
        private val sourceId: String,
        initialSecrets: SourceSecrets,
    ) {
        var requestSecrets: SourceSecrets = initialSecrets
            private set
        var persistedToken: String = initialSecrets.dispatcharrApiToken
            private set

        val onTokenRefreshed: suspend (String) -> Unit = { newToken ->
            val expected = requestSecrets.copy(dispatcharrApiToken = persistedToken)
            if (persistRefreshedDispatcharrToken(sourceId, newToken, expectedSecrets = expected)) {
                persistedToken = newToken
            }
            requestSecrets = requestSecrets.copy(dispatcharrApiToken = newToken)
        }
    }

    private fun tokenRefreshCallback(sourceId: String, initialSecrets: SourceSecrets): TokenRefreshTracker =
        TokenRefreshTracker(sourceId, initialSecrets)

    fun evictCachedLogins(baseUrl: String) = ctx.dispatcharrDvrClient.evictCachedLogins(baseUrl)

    fun invalidateDispatcharrCredentialCache(sourceId: String? = null) {
        if (sourceId == null) ctx.dispatcharrDvrClient.clearCachedLogins()
        val stateSources = ctx.ui.value.sources
        val candidateIds = buildSet {
            if (sourceId != null) {
                add(sourceId)
            } else {
                rawDispatcharrRecordings.forEach { add(it.sourceId) }
                addAll(ctx.ui.value.dispatcharrRecordings.map { it.sourceId })
                addAll(ctx.ui.value.dispatcharrDvrPrivilegesBySource.keys)
            }
        }
        val droppedIds = HashSet<String>()
        for (key in candidateIds) {
            val src = stateSources.firstOrNull { it.id == key }
            val activeDispatcharr = src != null && src.enabled &&
                SourceType.fromString(src.sourceType) == SourceType.DISPATCHARR
            val current = if (activeDispatcharr) {
                runCatching { ctx.sourceSecretProvider?.getSecrets(key) }.getOrNull()
            } else {
                null
            }
            val oldScope = rawDispatcharrRecordings.firstOrNull { it.sourceId == key }?.accountScope
            val scopeChanged = oldScope != null && current != null &&
                oldScope != DispatcharrProgress.scope(key, current)
            if (!activeDispatcharr || current == null || !DispatcharrDvrClient.hasDvrCredentials(current) || scopeChanged) {
                // Recording IDs repeat across servers, so rows from the old/disabled/deleted one must not stay actionable.
                droppedIds.add(key)
            }
        }
        if (sourceId != null || droppedIds.isNotEmpty()) {
            // A multi-server batch may already contain rows read before this edit.
            dispatcharrRefreshGate.reset()
            dispatcharrRefreshJob?.cancel()
            ctx.ui.update { it.copy(isSyncingDispatcharrDvr = false) }
        }
        if (droppedIds.isNotEmpty()) {
            dropDispatcharrSources(droppedIds)
        }
        if (sourceId == null) {
            dispatcharrConfiguredCache.clear()
        } else {
            dispatcharrConfiguredCache.remove(sourceId)
        }
    }

    private fun dropDispatcharrSources(sourceIds: Set<String>) {
        rawDispatcharrRecordings = rawDispatcharrRecordings.filterNot { it.sourceId in sourceIds }
        ctx.ui.update { cur ->
            val nextRecs = cur.dispatcharrRecordings.filterNot { it.sourceId in sourceIds }
            val nextPrivs = cur.dispatcharrDvrPrivilegesBySource.filterKeys { it !in sourceIds }
            if (nextRecs.size == cur.dispatcharrRecordings.size &&
                nextPrivs.size == cur.dispatcharrDvrPrivilegesBySource.size
            ) {
                cur
            } else {
                cur.copy(
                    dispatcharrRecordings = nextRecs,
                    dispatcharrDvrPrivilegesBySource = nextPrivs,
                )
            }
        }
    }

    fun hasDispatcharrDvrConfigured(sourceId: String): Boolean {
        val provider = ctx.sourceSecretProvider ?: return false
        val src = ctx.ui.value.sources.firstOrNull { it.id == sourceId && it.enabled } ?: return false
        if (SourceType.fromString(src.sourceType) != SourceType.DISPATCHARR) return false
        dispatcharrConfiguredCache[sourceId]?.let { return it }
        val configured = runCatching { provider.getSecrets(sourceId) }.getOrNull()?.let {
            DispatcharrDvrClient.hasDvrCredentials(it)
        } ?: return false
        dispatcharrConfiguredCache[sourceId] = configured
        return configured
    }

    fun canRecordOnDispatcharr(channel: ChannelEntity): Boolean {
        if (!hasDispatcharrDvrConfigured(channel.sourceId)) return false
        val priv = ctx.ui.value.dispatcharrDvrPrivilegesBySource[channel.sourceId] ?: DispatcharrDvrPrivilege.UNKNOWN
        return priv != DispatcharrDvrPrivilege.NONE && priv != DispatcharrDvrPrivilege.VIEW
    }

    fun canAccessDispatcharrRecording(
        rec: DispatcharrServerRecording,
        state: MainUiState = ctx.ui.value,
        catalog: CatalogIndex? = null,
    ): Boolean {
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && !ParentalGate.allowsVodCategory(rec.title, effRules)) {
            return false
        }
        val hasProfileFilters = !state.activeProfile.allowedGroupsJson.isNullOrBlank() ||
            !state.activeProfile.countryFilterJson.isNullOrBlank()
        if (!effRules.restricted && !hasProfileFilters) return true
        val index = catalog ?: ctx.host.catalogIndex().ifEmpty(state.allEnabledChannels)
        val normName = ParentalGate.normalizeTitleForMatch(rec.channelName)
        val matches = if (normName.isNotEmpty()) {
            index.byNormTitle[normName]?.filter { it.sourceId == rec.sourceId }.orEmpty()
        } else if (rec.channelId > 0) {
            val detXcId = SmartChannelMapper.makeDeterministicChannelId(rec.sourceId, "dsp:xc:${rec.channelId}")
            val expectedXcKey = "xc:${rec.channelId}"
            val byDet = index.byId[detXcId]?.takeIf { it.sourceId == rec.sourceId }
            if (byDet != null) {
                listOf(byDet)
            } else {
                index.dispatcharrChannels(rec.sourceId, expectedXcKey)
            }
        } else {
            emptyList()
        }
        if (matches.isEmpty()) return false
        return matches.all { ch ->
            ctx.channelAllowedForState(ch, state, effRules)
        }
    }

    fun refreshDispatcharrDvr(silent: Boolean = true) {
        if (!ctx.ui.value.enabledModules.effectiveDvr) return
        if (ctx.sourceSecretProvider == null) return
        val token = dispatcharrRefreshGate.claim(silent) ?: return
        launchDispatcharrRefresh(silent, token)
    }

    private fun launchDispatcharrRefresh(silent: Boolean, token: Long) {
        if (!dispatcharrRefreshGate.isCurrent(token)) return
        val provider = ctx.sourceSecretProvider ?: return
        dispatcharrRefreshJob = ctx.launchDvr(ctx.ioDispatcher, silent = silent) {
            try {
                if (!dispatcharrRefreshGate.isCurrent(token) || !ctx.ui.value.enabledModules.effectiveDvr) return@launchDvr
                ctx.ui.update { it.copy(isSyncingDispatcharrDvr = true) }
                val priorRaw = rawDispatcharrRecordings
                val priorPrivs = ctx.ui.value.dispatcharrDvrPrivilegesBySource
                val sources = ctx.ui.value.sources.filter {
                    it.enabled && SourceType.fromString(it.sourceType) == SourceType.DISPATCHARR
                }
                val privMap = LinkedHashMap<String, DispatcharrDvrPrivilege>()
                val recs = ArrayList<DispatcharrServerRecording>()
                val transientFailedSourceIds = HashSet<String>()
                var firstError: String? = null
                for (src in sources) {
                    val secrets = runCatching { provider.getSecrets(src.id) }.getOrNull()
                    if (secrets == null) {
                        dispatcharrConfiguredCache.remove(src.id)
                        continue
                    }
                    val hasCreds = DispatcharrDvrClient.hasDvrCredentials(secrets)
                    dispatcharrConfiguredCache[src.id] = hasCreds
                    val cfg = DispatcharrConfig.fromSecrets(secrets) ?: continue
                    if (!hasCreds) continue
                    val tokenTracker = tokenRefreshCallback(src.id, secrets)
                    val cap = try {
                        ctx.dispatcharrDvrClient.authenticateAndCheckCapability(
                            cfg,
                            tokenTracker.requestSecrets,
                            ctx.ui.value.defaultUserAgent,
                            tokenTracker.onTokenRefreshed,
                        )
                    } catch (exc: Exception) {
                        if (exc is CancellationException) throw exc
                        if (firstError == null) firstError = ctx.str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE)
                        val authRevoked = exc is DispatcharrHttpException && (exc.code == 401 || exc.code == 403)
                        if (authRevoked) {
                            privMap[src.id] = DispatcharrDvrPrivilege.NONE
                        } else {
                            val latest = runCatching { provider.getSecrets(src.id) }.getOrNull()
                            if (latest != null && sameDispatcharrIdentity(tokenTracker.requestSecrets, latest) &&
                                latest.dispatcharrApiToken == tokenTracker.persistedToken
                            ) {
                                transientFailedSourceIds.add(src.id)
                                privMap[src.id] = priorPrivs[src.id] ?: DispatcharrDvrPrivilege.UNKNOWN
                            }
                        }
                        null
                    } ?: continue
                    val currentSecrets = runCatching { provider.getSecrets(src.id) }.getOrNull() ?: continue
                    if (!sameDispatcharrIdentity(tokenTracker.requestSecrets, currentSecrets) ||
                        currentSecrets.dispatcharrApiToken != tokenTracker.persistedToken
                    ) continue
                    privMap[src.id] = cap.privilege
                    if (cap.privilege == DispatcharrDvrPrivilege.VIEW || cap.privilege == DispatcharrDvrPrivilege.MANAGE) {
                        runSuspendCatching {
                            ctx.dispatcharrDvrClient.listRecordings(
                                cfg = cfg,
                                secrets = tokenTracker.requestSecrets,
                                sourceId = src.id,
                                sourceName = src.name,
                                userAgent = ctx.ui.value.defaultUserAgent,
                                onTokenRefreshed = tokenTracker.onTokenRefreshed,
                            )
                        }.onSuccess { rows ->
                            val latest = runCatching { provider.getSecrets(src.id) }.getOrNull()
                            if (latest != null && sameDispatcharrIdentity(tokenTracker.requestSecrets, latest) &&
                                latest.dispatcharrApiToken == tokenTracker.persistedToken
                            ) {
                                val account = DispatcharrProgress.scope(src.id, latest)
                                rows.mapTo(recs) { it.copy(accountScope = account) }
                            } else {
                                privMap.remove(src.id)
                            }
                        }.onFailure { exc ->
                            if (exc is CancellationException) throw exc
                            if (firstError == null) firstError = ctx.str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE)
                            val authRevoked = exc is DispatcharrHttpException && (exc.code == 401 || exc.code == 403)
                            if (authRevoked) {
                                privMap[src.id] = DispatcharrDvrPrivilege.NONE
                            } else {
                                val latest = runCatching { provider.getSecrets(src.id) }.getOrNull()
                                if (latest != null && sameDispatcharrIdentity(tokenTracker.requestSecrets, latest) &&
                                    latest.dispatcharrApiToken == tokenTracker.persistedToken
                                ) {
                                    transientFailedSourceIds.add(src.id)
                                } else {
                                    privMap.remove(src.id)
                                }
                            }
                        }
                    }
                }
                if (transientFailedSourceIds.isNotEmpty()) {
                    val carriedSourceIds = transientFailedSourceIds.filterTo(HashSet()) { id ->
                        val latest = runCatching { provider.getSecrets(id) }.getOrNull()
                        latest != null && priorRaw.firstOrNull { it.sourceId == id }?.accountScope == DispatcharrProgress.scope(id, latest)
                    }
                    for (existing in priorRaw) {
                        if (existing.sourceId in carriedSourceIds) {
                            recs.add(existing)
                        }
                    }
                }
                val sorted = recs.sortedByDescending { it.startEpochSec }
                while (dispatcharrRefreshGate.isCurrent(token)) {
                    val snapshot = ctx.ui.value
                    val index = ctx.host.catalogIndex().ifEmpty(snapshot.allEnabledChannels)
                    val filtered = sorted.filter { canAccessDispatcharrRecording(it, snapshot, index) }
                    val published = withContext(ctx.mainImmediate) {
                        val cur = ctx.ui.value
                        if (!dispatcharrRefreshGate.isCurrent(token) || !cur.enabledModules.effectiveDvr) return@withContext true
                        if (cur.activeProfile != snapshot.activeProfile || cur.parent != snapshot.parent ||
                            cur.catalogRevision != snapshot.catalogRevision || cur.sources !== snapshot.sources ||
                            cur.channelPrefs !== snapshot.channelPrefs) return@withContext false
                        rawDispatcharrRecordings = sorted
                        ctx.ui.update { state ->
                            state.copy(
                                dispatcharrDvrPrivilegesBySource = privMap,
                                dispatcharrRecordings = filtered,
                                isSyncingDispatcharrDvr = false,
                            )
                        }
                        if (!silent && firstError != null) ctx.showToast(firstError!!)
                        true
                    }
                    if (published) break
                }
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                if (!silent) ctx.showToast(ctx.str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_UNREACHABLE))
            } finally {
                try {
                    withContext(NonCancellable + ctx.mainImmediate) {
                        if (dispatcharrRefreshGate.isCurrent(token) && ctx.ui.value.isSyncingDispatcharrDvr) {
                            ctx.ui.update { it.copy(isSyncingDispatcharrDvr = false) }
                        }
                    }
                } finally {
                    val nextSilent = dispatcharrRefreshGate.finish(token, ctx.ui.value.enabledModules.effectiveDvr)
                    if (nextSilent != null) {
                        launchDispatcharrRefresh(nextSilent, token)
                    }
                }
            }
        }
    }

    suspend fun scheduleDispatcharrRecording(
        channel: ChannelEntity,
        title: String,
        startMs: Long,
        endMs: Long,
        prePaddingMin: Int,
        postPaddingMin: Int,
    ): String? {
        val state = ctx.ui.value
        if (!state.enabledModules.effectiveDvr) {
            return ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
        }
        if (ControllerAccessPolicy.isMutationBlocked(state)) {
            return ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED)
        }
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        val rawChannel = ctx.host.resolveAuthoritativeChannel(channel)
        if (!ctx.channelAllowedForState(rawChannel, state, effRules) ||
            !ctx.channelAllowedForState(channel, state, effRules) ||
            (effRules.restricted && !ParentalGate.allowsVodCategory(title, effRules))
        ) {
            return ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED_CHANNEL)
        }
        val provider = ctx.sourceSecretProvider ?: return ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED)
        val secrets = runCatching { provider.getSecrets(rawChannel.sourceId) }.getOrNull()
            ?: return ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED)
        val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED)
        if (!DispatcharrDvrClient.hasDvrCredentials(secrets)) {
            return ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_NOT_CONFIGURED)
        }
        val srcName = state.sources.firstOrNull { it.id == rawChannel.sourceId }?.name.orEmpty()
        return withContext(ctx.ioDispatcher) {
            try {
                var tokenTracker = tokenRefreshCallback(rawChannel.sourceId, secrets)
                val cap = ctx.dispatcharrDvrClient.authenticateAndCheckCapability(
                    cfg,
                    tokenTracker.requestSecrets,
                    state.defaultUserAgent,
                    tokenTracker.onTokenRefreshed,
                )
                withContext(ctx.mainImmediate) {
                    ctx.ui.update {
                        it.copy(dispatcharrDvrPrivilegesBySource = it.dispatcharrDvrPrivilegesBySource + (rawChannel.sourceId to cap.privilege))
                    }
                }
                if (cap.privilege != DispatcharrDvrPrivilege.MANAGE) {
                    return@withContext ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_PERMISSION)
                }
                val latestSecrets = runCatching { provider.getSecrets(rawChannel.sourceId) }.getOrDefault(tokenTracker.requestSecrets)
                if (!sameDispatcharrIdentity(secrets, latestSecrets)) {
                    return@withContext ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
                }
                if (latestSecrets.dispatcharrApiToken != tokenTracker.persistedToken) {
                    tokenTracker = tokenRefreshCallback(rawChannel.sourceId, latestSecrets)
                }
                val serverChannels = ctx.dispatcharrDvrClient.fetchServerChannels(
                    cfg,
                    tokenTracker.requestSecrets,
                    state.defaultUserAgent,
                    onTokenRefreshed = tokenTracker.onTokenRefreshed,
                )
                val serverChannelId = DispatcharrChannelMatcher.resolveServerChannelId(rawChannel, serverChannels)
                    ?: DispatcharrChannelMatcher.resolveServerChannelId(rawChannel, ctx.dispatcharrDvrClient.fetchServerChannels(
                        cfg, tokenTracker.requestSecrets, state.defaultUserAgent, forceRefresh = true,
                        onTokenRefreshed = tokenTracker.onTokenRefreshed,
                    ))
                    ?: return@withContext ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_CHANNEL_MATCH)
                scheduleLock.withLock {
                    // The previous booking can spend several seconds waiting for a server response.
                    // Re-check the owner, account and policy after acquiring the lock.
                    val currentSecrets = runCatching { provider.getSecrets(rawChannel.sourceId) }.getOrNull()
                        ?: return@withContext ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
                    val latestState = ctx.ui.value
                    val latestEff = latestState.effectiveParentRules
                    val account = DispatcharrProgress.scope(rawChannel.sourceId, secrets)
                    if (!sameDispatcharrIdentity(secrets, currentSecrets) ||
                        account != DispatcharrProgress.scope(rawChannel.sourceId, currentSecrets) ||
                        latestState.activeProfile.id != state.activeProfile.id ||
                        latestState.sources.none { it.id == rawChannel.sourceId && it.enabled && it.sourceType == SourceType.DISPATCHARR.name } ||
                        !ControllerAccessPolicy.allowsDvrMutation(latestState) ||
                        !ctx.channelAllowedForState(rawChannel, latestState, latestEff) ||
                        (latestEff.restricted && !ParentalGate.allowsVodCategory(title, latestEff))
                    ) {
                        return@withContext ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
                    }
                    if (currentSecrets.dispatcharrApiToken != tokenTracker.persistedToken) {
                        tokenTracker = tokenRefreshCallback(rawChannel.sourceId, currentSecrets)
                    }
                    val key = Booking(
                        account, serverChannelId,
                        startMs - prePaddingMin.coerceAtLeast(0) * 60_000L,
                        endMs + postPaddingMin.coerceAtLeast(0) * 60_000L,
                    )
                    val now = ctx.nowMs()
                    pendingWindows.keys.removeAll { it.to < now }
                    if (pendingWindows.size >= 128 && key !in pendingWindows) pendingWindows.remove(pendingWindows.keys.first())
                    val window = pendingWindows.getOrPut(key) {
                        val paddedStartMs = key.from.coerceAtLeast(now - 10_000L)
                        val paddedEndMs = key.to.coerceAtLeast(paddedStartMs + 60_000L)
                        paddedStartMs / 1000L to paddedEndMs / 1000L
                    }
                    ctx.dispatcharrDvrClient.scheduleRecording(
                        cfg = cfg,
                        secrets = tokenTracker.requestSecrets,
                        channelId = serverChannelId,
                        title = title.ifBlank { channel.title },
                        startEpochSec = window.first,
                        endEpochSec = window.second,
                        sourceId = rawChannel.sourceId,
                        sourceName = srcName,
                        userAgent = state.defaultUserAgent,
                        onTokenRefreshed = tokenTracker.onTokenRefreshed,
                    )
                    pendingWindows.remove(key)
                }
                refreshDispatcharrDvr(silent = true)
                ctx.showToast(ctx.str(VmStringKey.DISPATCHARR_DVR_SCHEDULED_TOAST))
                null
            } catch (c: CancellationException) {
                throw c
            } catch (e: DispatcharrHttpException) {
                when (e.code) {
                    401 -> ctx.str(VmStringKey.SOURCE_DISPATCHARR_DVR_ERR_AUTH)
                    403 -> ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_PERMISSION)
                    else -> ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
                }
            } catch (_: Exception) {
                ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_SCHEDULE_FAILED)
            }
        }
    }

    fun stopDispatcharrRecording(rec: DispatcharrServerRecording) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) || !canAccessDispatcharrRecording(rec)) {
            ctx.host.openSettings()
            return
        }
        val provider = ctx.sourceSecretProvider ?: return
        val owner = ctx.ui.value.activeProfile.id
        val expected = dispatcharrProgressId(rec)
        if (expected == null || rec !in ctx.ui.value.dispatcharrRecordings) {
            ctx.showToast(ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
            return
        }
        ctx.launchDvr(ctx.ioDispatcher) {
            if (owner != ctx.ui.value.activeProfile.id || rec !in ctx.ui.value.dispatcharrRecordings ||
                ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) || !canAccessDispatcharrRecording(rec)) return@launchDvr
            val secrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@launchDvr
            if (DispatcharrProgress.id(DispatcharrProgress.scope(rec.sourceId, secrets), rec) != expected) {
                ctx.showToast(ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
                return@launchDvr
            }
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@launchDvr
            val tokenTracker = tokenRefreshCallback(rec.sourceId, secrets)
            runSuspendCatching {
                ctx.dispatcharrDvrClient.stopRecording(
                    cfg,
                    tokenTracker.requestSecrets,
                    rec.id,
                    ctx.ui.value.defaultUserAgent,
                    tokenTracker.onTokenRefreshed,
                )
            }.onSuccess {
                refreshDispatcharrDvr(silent = true)
                ctx.showToast(ctx.str(VmStringKey.DISPATCHARR_DVR_STOPPED_TOAST))
            }.onFailure {
                ctx.showToast(ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
            }
        }
    }

    fun deleteDispatcharrRecording(rec: DispatcharrServerRecording) {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) || !canAccessDispatcharrRecording(rec)) {
            ctx.host.openSettings()
            return
        }
        val provider = ctx.sourceSecretProvider ?: return
        val owner = ctx.ui.value.activeProfile.id
        val expected = dispatcharrProgressId(rec) ?: return
        ctx.launchDvr(ctx.ioDispatcher) {
            if (ctx.ui.value.activeProfile.id != owner || ControllerAccessPolicy.isMutationBlocked(ctx.ui.value) ||
                !canAccessDispatcharrRecording(rec) || rec !in ctx.ui.value.dispatcharrRecordings
            ) return@launchDvr
            val secrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@launchDvr
            if (DispatcharrProgress.id(DispatcharrProgress.scope(rec.sourceId, secrets), rec) != expected) return@launchDvr
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@launchDvr
            val tokenTracker = tokenRefreshCallback(rec.sourceId, secrets)
            runSuspendCatching {
                ctx.dispatcharrDvrClient.deleteRecording(
                    cfg,
                    tokenTracker.requestSecrets,
                    rec.id,
                    ctx.ui.value.defaultUserAgent,
                    tokenTracker.onTokenRefreshed,
                )
            }.onSuccess {
                bookmarkLock.withLock {
                    if (currentPlayback?.first == expected) {
                        currentPlayback = null
                        openPlaybackGen.incrementAndGet()
                    }
                    runSuspendCatching {
                        ctx.db.playbackProgressDao().deleteDispatcharrRecording(
                            PlaybackProgressEntity.buildKey(DispatcharrProgress.TYPE, expected),
                        )
                    }
                }
                refreshDispatcharrDvr(silent = true)
                ctx.showToast(ctx.str(VmStringKey.DISPATCHARR_DVR_DELETED_TOAST))
            }.onFailure {
                ctx.showToast(ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
            }
        }
    }

    fun observeDispatcharrProgress(profileId: String) = ctx.db.playbackProgressDao().observeDispatcharr(profileId)

    fun dispatcharrProgressId(rec: DispatcharrServerRecording): String? =
        rec.accountScope.takeIf { it.isNotEmpty() }?.let { DispatcharrProgress.id(it, rec) }

    fun visibleDispatcharrProgressId(rec: DispatcharrServerRecording, profileId: String): String? =
        dispatcharrProgressId(rec)?.takeIf { stillAllowed(rec, profileId, it) }

    private fun stillAllowed(rec: DispatcharrServerRecording, profileId: String, id: String): Boolean {
        val state = ctx.ui.value
        val privilege = state.dispatcharrDvrPrivilegesBySource[rec.sourceId]
        return state.activeProfile.id == profileId && !state.isProfileSelectionRequired &&
            !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays) &&
            (privilege == DispatcharrDvrPrivilege.MANAGE || privilege == DispatcharrDvrPrivilege.VIEW) &&
            state.sources.any { it.id == rec.sourceId && it.enabled && it.sourceType == SourceType.DISPATCHARR.name } &&
            state.dispatcharrRecordings.any {
                it.sourceId == rec.sourceId && it.id == rec.id && it.accountScope == rec.accountScope &&
                    it.channelId == rec.channelId && it.startEpochSec == rec.startEpochSec && DispatcharrProgress.canPlay(it)
            } &&
            dispatcharrProgressId(rec) == id && canAccessDispatcharrRecording(rec, state) &&
            ParentalGate.allowsVodCategory(rec.title, state.effectiveParentRules)
    }

    fun isDispatcharrPlaybackCurrent(session: DispatcharrPlayback): Boolean =
        currentPlayback?.second === session.identity && stillAllowed(session.recording, session.profileId, session.progressId)

    suspend fun openDispatcharrPlayback(
        rec: DispatcharrServerRecording,
        profileId: String,
        restart: Boolean,
    ): DispatcharrPlayback? = withContext(ctx.ioDispatcher) {
        val provider = ctx.sourceSecretProvider ?: return@withContext null
        val id = dispatcharrProgressId(rec) ?: return@withContext null
        if (!stillAllowed(rec, profileId, id)) return@withContext null
        // Advance generation without clobbering any active playback session until the new session succeeds.
        val myOpenGen = openPlaybackGen.incrementAndGet()
        val session = runSuspendCatching {
            val secrets = provider.getSecrets(rec.sourceId)
            if (DispatcharrProgress.id(DispatcharrProgress.scope(rec.sourceId, secrets), rec) != id) return@runSuspendCatching null
            val cfg = DispatcharrConfig.fromSecrets(secrets) ?: return@runSuspendCatching null
            val tokenTracker = tokenRefreshCallback(rec.sourceId, secrets)
            val agent = ctx.ui.value.defaultUserAgent
            val cap = ctx.dispatcharrDvrClient.authenticateAndCheckCapability(
                cfg,
                tokenTracker.requestSecrets,
                agent,
                tokenTracker.onTokenRefreshed,
            )
            if (!cap.authenticated || (cap.privilege != DispatcharrDvrPrivilege.VIEW &&
                    cap.privilege != DispatcharrDvrPrivilege.MANAGE)
            ) return@runSuspendCatching null
            val fresh = ctx.dispatcharrDvrClient.fetchRecordingForPlayback(
                cfg,
                tokenTracker.requestSecrets,
                rec,
                agent,
                tokenTracker.onTokenRefreshed,
            )?.copy(accountScope = rec.accountScope) ?: return@runSuspendCatching null
            if (!DispatcharrProgress.canPlay(fresh) || !stillAllowed(fresh, profileId, id)) return@runSuspendCatching null
            val media = resolveDispatcharrRecordingPlaybackInternal(
                rec = fresh,
                preferredSecrets = tokenTracker.requestSecrets,
                expectedPersistedToken = tokenTracker.persistedToken,
            ) ?: return@runSuspendCatching null
            bookmarkLock.withLock {
                if (openPlaybackGen.get() != myOpenGen) return@withLock null
                val row = ctx.db.playbackProgressDao().getByKey(
                    PlaybackProgressEntity.buildKey(DispatcharrProgress.TYPE, id),
                    profileId,
                )
                val latest = provider.getSecrets(rec.sourceId)
                if (!sameDispatcharrIdentity(tokenTracker.requestSecrets, latest) ||
                    latest.dispatcharrApiToken != tokenTracker.persistedToken ||
                    !stillAllowed(fresh, profileId, id)
                ) return@withLock null
                val available = DispatcharrProgress.available(fresh, row?.durationMs ?: 0L, ctx.nowMs())
                val start = if (restart) 0L else DispatcharrProgress.resume(
                    row?.copy(durationMs = available),
                    profileId,
                    id,
                    ctx.ui.value.rewindOnResumeSec,
                )
                DispatcharrPlayback(fresh, media, profileId, id, start, restart).also {
                    currentPlayback = id to it.identity
                }
            }
        }.getOrNull()
        if (session == null && openPlaybackGen.get() == myOpenGen) {
            ctx.showToast(ctx.str(VmStringKey.DISPATCHARR_DVR_ERR_ACTION_FAILED))
        }
        session
    }

    fun saveDispatcharrProgress(
        session: DispatcharrPlayback,
        positionMs: Long,
        durationMs: Long,
        ended: Boolean,
        restart: Boolean = false,
    ) {
        // Start Over may be requested during a resumed session as well as on
        // its card. Only explicit requests use the zero-position restart flag.
        if (!isDispatcharrPlaybackCurrent(session) || (restart && positionMs != 0L)) return
        ctx.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            bookmarkLock.withLock {
                withContext(ctx.ioDispatcher) {
                    if (!isDispatcharrPlaybackCurrent(session)) return@withContext
                    val rec = session.latestRecording(ctx.ui.value.dispatcharrRecordings)
                    val now = ctx.nowMs()
                    val duration = DispatcharrProgress.available(rec, durationMs, now)
                    val row = DispatcharrProgress.row(session.progressId, session.profileId, positionMs, duration, now)
                    if (restart || (rec.errorMessage.isBlank() && DispatcharrProgress.finished(rec.status, ended, positionMs, duration))) {
                        ctx.db.playbackProgressDao().deleteByKey(row.itemKey, row.profileId)
                    } else if (row.positionMs > 0) {
                        ctx.db.playbackProgressDao().upsert(row)
                    }
                }
            }
        }
    }

    suspend fun resolveDispatcharrRecordingPlayback(
        rec: DispatcharrServerRecording,
    ): Triple<String, Map<String, String>, String>? =
        resolveDispatcharrRecordingPlaybackInternal(
            rec = rec,
            preferredSecrets = null,
            expectedPersistedToken = null,
        )

    private suspend fun resolveDispatcharrRecordingPlaybackInternal(
        rec: DispatcharrServerRecording,
        preferredSecrets: SourceSecrets?,
        expectedPersistedToken: String?,
    ): Triple<String, Map<String, String>, String>? {
        val profile = ctx.ui.value.activeProfile
        fun canPlay(): Boolean {
            val state = ctx.ui.value
            return state.activeProfile == profile &&
                !(state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays) &&
                ParentalGate.allowsVodCategory(rec.title, state.effectiveParentRules) &&
                canAccessDispatcharrRecording(rec, state)
        }
        if (!canPlay()) return null
        val provider = ctx.sourceSecretProvider ?: return null
        return withContext(ctx.ioDispatcher) {
            if (!canPlay()) return@withContext null
            val storedSecrets = runCatching { provider.getSecrets(rec.sourceId) }.getOrNull() ?: return@withContext null
            var effectiveSecrets = if (preferredSecrets != null) {
                if (!sameDispatcharrIdentity(preferredSecrets, storedSecrets)) return@withContext null
                if (storedSecrets.dispatcharrApiToken == expectedPersistedToken &&
                    preferredSecrets.dispatcharrApiToken.isNotBlank()
                ) {
                    preferredSecrets
                } else {
                    storedSecrets
                }
            } else {
                storedSecrets
            }
            val cfg = DispatcharrConfig.fromSecrets(effectiveSecrets) ?: return@withContext null
            if (effectiveSecrets.dispatcharrApiToken.isBlank() &&
                DispatcharrDvrClient.hasDvrCredentials(effectiveSecrets)
            ) {
                val tokenTracker = tokenRefreshCallback(rec.sourceId, effectiveSecrets)
                runSuspendCatching {
                    ctx.dispatcharrDvrClient.authenticateAndCheckCapability(
                        cfg,
                        tokenTracker.requestSecrets,
                        ctx.ui.value.defaultUserAgent,
                        tokenTracker.onTokenRefreshed,
                    )
                }
                val refreshed = runCatching { provider.getSecrets(rec.sourceId) }.getOrDefault(effectiveSecrets)
                if (!sameDispatcharrIdentity(effectiveSecrets, refreshed)) return@withContext null
                effectiveSecrets = if (refreshed.dispatcharrApiToken == tokenTracker.persistedToken &&
                    tokenTracker.requestSecrets.dispatcharrApiToken.isNotBlank()
                ) {
                    tokenTracker.requestSecrets
                } else {
                    refreshed
                }
            }
            val headers = DispatcharrDvrClient.buildAuthorizedPlaybackHeaders(cfg, rec.fileUrl, effectiveSecrets)
            val url = rec.fileUrl.trim().takeIf { it.toParsedHttpUrlOrNull() != null } ?: return@withContext null
            if (canPlay()) Triple(url, headers, cfg.baseUrl) else null
        }
    }
}
