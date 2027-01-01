package com.dialbird.app.recording

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.player.MultiViewBudgetPolicy

/** Stream numbers are provider-local. Keep the primary account fixed across admission, tuning and mirrors. */
internal class RecordingProvider(
    val channel: ChannelEntity,
    sources: List<PlaylistSourceEntity>,
    private val readSecrets: (String) -> SourceSecrets,
) {
    val source = sources.single { it.enabled && it.id == channel.sourceId }
    val secrets = readSecrets(source.id)
    val groups = MultiViewBudgetPolicy.groupAccounts(sources, ::secretsFor)
    val quota = ProviderQuota.forSource(source.id, sources, groups)

    fun secretsFor(id: String) = if (id == source.id) secrets else readSecrets(id)

    fun playbackRequest(userAgent: String) =
        StreamUrlResolver.resolveLivePlayback(channel, source, secrets, userAgent)
}
