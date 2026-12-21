package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.ingest.DispatcharrFailoverPolicy
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.recording.CaptureError
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import com.dialbird.app.recording.forSource
import com.dialbird.app.vm.ExternalProfilePolicy
import com.dialbird.app.vm.ProfileController
import java.util.Locale

/**
 * Resolves live stream capture requests and ordered backup failover queues for [WindowsDvrExecutor].
 *
 * Enforces [CompanionStreamFallbackPolicy] (`VP0-03`) when falling back to a companion-provided
 * `streamUrl` so capture never connects to an unconfigured origin or grants `allowPrivateLan`
 * solely from a client-supplied host string.
 */
internal class DvrStreamRequestResolver(
    private val paths: WindowsPlatformPaths,
    private val allowLoopbackStreams: Boolean,
) {
    data class ResolvedCaptureRequests(
        val primary: ResolvedPlaybackRequest,
        val backupProvider: () -> ResolvedPlaybackRequest?,
        val usesLoopback: Boolean,
    )

    suspend fun resolveMatchedChannel(rec: Recording, db: DialbirdDatabase): ChannelEntity? {
        db.channelDao().getById(rec.channelId)?.let { return it }
        // Opt #2: check indexed canonicalKey in SQL before falling back to full enabled-channel title scan.
        val feed = rec.feedKey.trim()
        if (feed.isNotEmpty()) {
            db.channelDao().getFirstEnabledByCanonicalKey(feed)?.let { return it }
        }
        val title = rec.channelTitle.trim()
        if (title.isEmpty()) return null
        val enabled = db.channelDao().getAllEnabledChannels()
        if (enabled.isEmpty()) return null
        val exact = enabled.filter { it.title.trim().equals(title, ignoreCase = true) }
        if (exact.isNotEmpty()) {
            val preferred = exact.filter { it.sourceId == rec.sourceId }.ifEmpty { exact }
            // Source priority breaks ties only among copies of the same feed.
            return preferred.first().takeIf {
                preferred.distinctBy { row -> row.canonicalKey.ifBlank { row.channelId } }.size == 1
            }
        }
        val normTarget = normalizeChannelTitle(title)
        if (normTarget.isNotEmpty()) {
            val fuzzy = enabled.filter { normalizeChannelTitle(it.title) == normTarget }
            // M99: Accept fuzzy match only when unambiguous (all matches represent one canonical channel).
            if (fuzzy.isNotEmpty() && fuzzy.distinctBy { it.canonicalKey.ifBlank { it.channelId } }.size == 1) {
                return fuzzy.first()
            }
        }
        return null
    }

    suspend fun resolveRequest(
        rec: Recording,
        db: DialbirdDatabase,
        creds: DesktopCredentialStore,
        prefs: WindowsPreferencesStore,
        captureSecrets: (SourceSecrets) -> Unit,
    ): ResolvedCaptureRequests? {
        val defaultUa = prefs.getString("default_user_agent").orEmpty()
        val channel = resolveMatchedChannel(rec, db)
        if (channel == null) {
            return resolveCompanionFallbackRequest(rec, db, creds, defaultUa, captureSecrets)
        }
        val effectiveSourceId = channel.sourceId
        val source = db.playlistSourceDao().getById(effectiveSourceId)
        if (source != null && !source.enabled) {
            throw CaptureError("Source is disabled.", RecordingDetailCodes.SOURCE_DISABLED)
        }
        val secretsCache = HashMap<String, SourceSecrets>()
        val secretsForSource: (String) -> SourceSecrets = { srcId ->
            secretsCache.getOrPut(srcId) { creds.getSecrets(srcId) }
        }
        val secrets = secretsForSource(effectiveSourceId).also(captureSecrets)
        val rawReq = StreamUrlResolver.resolveLivePlaybackAtDnsIndex(
            channel = channel,
            source = source,
            secrets = secrets,
            globalDefaultUserAgent = defaultUa,
            backupDnsIndex = 0,
        )
        val primary = if (allowLoopbackStreams && StreamUrlResolver.isLoopbackHttpUrl(rawReq.url)) {
            rawReq.copy(allowPrivateLan = true)
        } else {
            rawReq
        }

        val enabledSources = db.playlistSourceDao().getEnabled()
        val enabledById = enabledSources.associateBy { it.id }
        val sourceTypeBySourceId = enabledSources.associate { it.id to it.sourceType }
        val parental = ParentalControls(prefs.openParentalStore(paths))
        val policy = ExternalProfilePolicy.load(
            db,
            prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID),
            parental,
        )
        val channelPrefsById = db.channelPrefDao().getAll().associateBy { it.channelId }
        val seenPeerIds = HashSet<String>().apply { add(channel.channelId) }
        val peers = ArrayList<Pair<ChannelEntity, PlaylistSourceEntity>>(4)

        val explicitId = channelPrefsById[channel.channelId]?.backupChannelId?.trim()
        if (!explicitId.isNullOrEmpty() && seenPeerIds.add(explicitId)) {
            val explicitCh = db.channelDao().getById(explicitId)
            val explicitSrc = explicitCh?.let { enabledById[it.sourceId] }
            if (explicitCh != null &&
                explicitSrc != null &&
                !DispatcharrFailoverPolicy.isRedundantHop(channel, explicitCh, sourceTypeBySourceId) &&
                policy.allowsChannel(explicitCh)
            ) {
                peers.add(explicitCh to explicitSrc)
            }
        }
        if (channel.canonicalKey.isNotBlank()) {
            // Opt #2: select backup peer IDs via indexed SQL query instead of loading all 50k DedupRows.
            val candidateIds = db.channelDao().getBackupCandidateIdsByCanonicalKey(
                canonicalKey = channel.canonicalKey,
                excludeSourceId = channel.sourceId,
                limit = 16,
            ).filter { it !in seenPeerIds }
            if (candidateIds.isNotEmpty()) {
                val candidatesById = db.channelDao().getByIds(candidateIds).associateBy { it.channelId }
                var addedCross = 0
                for (cid in candidateIds) {
                    if (addedCross >= 2) break
                    val peer = candidatesById[cid] ?: continue
                    val peerSrc = enabledById[peer.sourceId] ?: continue
                    if (!DispatcharrFailoverPolicy.isRedundantHop(channel, peer, sourceTypeBySourceId) &&
                        policy.allowsChannel(peer) &&
                        seenPeerIds.add(peer.channelId)
                    ) {
                        peers.add(peer to peerSrc)
                        addedCross++
                    }
                }
            }
        }

        // H06: track sourceId per failover candidate and enforce target account quota before opening cross-source backups.
        val accountGroups = com.dialbird.app.player.MultiViewBudgetPolicy.groupAccounts(enabledSources) { srcId ->
            secretsForSource(srcId)
        }
        val (primaryAccount, _) = com.dialbird.app.recording.ProviderQuota.forSource(effectiveSourceId, enabledSources, accountGroups)
        val failoverSpecsWithSource = LiveCapture.buildOrderedDvrFailoverSpecsWithSource(
            primaryChannel = channel,
            primarySource = source,
            primarySecrets = secrets,
            primaryUrl = primary.url,
            peers = peers,
            secretsForSource = secretsForSource,
            globalDefaultUserAgent = defaultUa,
            allowLoopbackStreams = allowLoopbackStreams,
            primaryDnsIndex = 0,
        )
        // M110: Keep the owning sourceId attached to every failover spec across all Xtream mirror DNS indices.
        val failoverQueue = ArrayDeque(failoverSpecsWithSource)
        val seenUrls = HashSet<String>().apply { add(primary.url) }
        val backupProvider: () -> ResolvedPlaybackRequest? = provider@{
            synchronized(failoverQueue) {
                while (failoverQueue.isNotEmpty()) {
                    val spec = failoverQueue.removeFirst()
                    val next = spec.request
                    if (!seenUrls.add(next.url)) continue
                    val targetSourceId = spec.sourceId ?: effectiveSourceId
                    if (targetSourceId != effectiveSourceId) {
                        val (targetAccount, targetLimit) = com.dialbird.app.recording.ProviderQuota.forSource(
                            targetSourceId,
                            enabledSources,
                            accountGroups,
                        )
                        if (targetAccount != primaryAccount && targetLimit > 0) {
                            val nowMs = System.currentTimeMillis()
                            val activeOnTarget = kotlinx.coroutines.runBlocking {
                                db.recordingDao().pending().count { other ->
                                    other.id != rec.id &&
                                        other.startMs <= nowMs && other.endMs > nowMs &&
                                        ProviderQuota.forSource(
                                            other.sourceId,
                                            enabledSources,
                                            accountGroups,
                                        ).component1() == targetAccount
                                }
                            }
                            if (activeOnTarget >= targetLimit) {
                                // Target backup account is saturated; skip without exceeding provider connection limit.
                                continue
                            }
                        }
                        runCatching {
                            kotlinx.coroutines.runBlocking {
                                db.recordingDao().updateActiveSourceId(rec.id, targetSourceId)
                            }
                        }
                    }
                    return@provider next
                }
                null
            }
        }
        val usesLoopback = StreamUrlResolver.isLoopbackHttpUrl(primary.url) ||
            failoverSpecsWithSource.any { StreamUrlResolver.isLoopbackHttpUrl(it.request.url) }
        return ResolvedCaptureRequests(
            primary = primary,
            backupProvider = backupProvider,
            usesLoopback = usesLoopback,
        )
    }

    private suspend fun resolveCompanionFallbackRequest(
        rec: Recording,
        db: DialbirdDatabase,
        creds: DesktopCredentialStore,
        defaultUa: String,
        captureSecrets: (SourceSecrets) -> Unit,
    ): ResolvedCaptureRequests? {
        val fallback = WindowsRecordingStorage.readCompanionStreamFallback(paths, rec.id) ?: return null
        val fallbackSourceId = fallback.sourceId.trim().ifEmpty { rec.sourceId.trim() }
        val source = if (fallbackSourceId.isNotEmpty()) db.playlistSourceDao().getById(fallbackSourceId) else null
        val secrets = if (source != null) creds.getSecrets(source.id).also(captureSecrets) else SourceSecrets()
        val validated = when (
            val check = CompanionStreamFallbackPolicy.validateFallbackUrl(
                rawUrl = fallback.streamUrl,
                source = source,
                secrets = secrets,
                allowLoopback = allowLoopbackStreams,
            )
        ) {
            is CompanionStreamFallbackPolicy.ValidationResult.Allowed -> check
            is CompanionStreamFallbackPolicy.ValidationResult.Rejected -> {
                throw CaptureError(check.message, check.detailCode)
            }
        }
        val ua = StreamUrlResolver.sanitizeHeaderValue(fallback.userAgent)
            .ifBlank { StreamUrlResolver.sanitizeHeaderValue(source?.userAgent.orEmpty()) }
            .ifBlank { StreamUrlResolver.sanitizeHeaderValue(defaultUa) }
            .ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        val primary = ResolvedPlaybackRequest(
            url = validated.url,
            userAgent = ua,
            allowPrivateLan = validated.allowPrivateLan,
        )
        return ResolvedCaptureRequests(
            primary = primary,
            backupProvider = { null },
            usesLoopback = StreamUrlResolver.isLoopbackHttpUrl(primary.url),
        )
    }

    companion object {
        // M99: Unicode-aware normalizer preserving non-Latin letters and '+' (e.g. 'Россия 1', 'Canal+').
        private val NON_ALNUM_RE = Regex("[^\\p{L}\\p{N}+]+")

        internal fun normalizeChannelTitle(raw: String): String =
            raw.trim().lowercase(Locale.ROOT).replace(NON_ALNUM_RE, " ").trim()
    }
}
