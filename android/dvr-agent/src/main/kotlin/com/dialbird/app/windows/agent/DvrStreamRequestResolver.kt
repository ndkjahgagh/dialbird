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
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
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
        val enabled = db.channelDao().getAllEnabledChannels()
        if (enabled.isEmpty()) return null
        val feed = rec.feedKey.trim()
        if (feed.isNotEmpty()) {
            enabled.firstOrNull { it.canonicalKey == feed }?.let { return it }
        }
        val title = rec.channelTitle.trim()
        if (title.isNotEmpty()) {
            enabled.firstOrNull { it.title.trim().equals(title, ignoreCase = true) }?.let { return it }
            val normTarget = normalizeChannelTitle(title)
            if (normTarget.isNotEmpty()) {
                enabled.firstOrNull { normalizeChannelTitle(it.title) == normTarget }?.let { return it }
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
            val candidateIds = db.channelDao().getDedupRowsForEnabledSources()
                .asSequence()
                .filter {
                    it.channelId !in seenPeerIds &&
                        it.canonicalKey == channel.canonicalKey &&
                        it.sourceId != channel.sourceId
                }
                .map { it.channelId }
                .take(16)
                .toList()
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

        val failoverSpecs = LiveCapture.buildOrderedDvrFailoverSpecs(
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
        val failoverQueue = ArrayDeque(failoverSpecs)
        val seenUrls = HashSet<String>().apply { add(primary.url) }
        val backupProvider: () -> ResolvedPlaybackRequest? = provider@{
            synchronized(failoverQueue) {
                while (failoverQueue.isNotEmpty()) {
                    val next = failoverQueue.removeFirst()
                    if (seenUrls.add(next.url)) {
                        return@provider next
                    }
                }
                null
            }
        }
        val usesLoopback = StreamUrlResolver.isLoopbackHttpUrl(primary.url) ||
            failoverSpecs.any { StreamUrlResolver.isLoopbackHttpUrl(it.url) }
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
        private val NON_ALNUM_RE = Regex("[^a-z0-9]+")

        private fun normalizeChannelTitle(raw: String): String =
            raw.trim().lowercase(Locale.ROOT).replace(NON_ALNUM_RE, " ").trim()
    }
}
