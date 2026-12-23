package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.CatchupTemplateEngine
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Local lookup only. Neither the signed playback URL nor the provider's catch-up ID is persisted. */
@Serializable
internal data class CatchupRef(
    val channelId: String,
    val feedKey: Long,
    val tvgId: String,
    val start: Long,
    val end: Long,
) {
    fun encode(): String = Json.encodeToString(this)

    fun downloadId(profile: String, source: String): String {
        val bytes = PlatformCrypto.sha256(Json.encodeToString(listOf(profile, source, encode())).encodeToByteArray())
        return "archive_" + bytes.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    companion object {
        fun decode(text: String): CatchupRef? = runCatching { Json.decodeFromString<CatchupRef>(text) }.getOrNull()
        fun from(channel: ChannelEntity, program: EpgProgramEntity) = CatchupRef(
            channel.channelId, program.feedKey, program.tvgIdLower,
            program.providerStartEpochSec(), program.providerEndEpochSec(),
        )
    }
}

internal object CatchupDownload {
    // Emergency release switch. It never blocks replay of previously completed downloads.
    const val ENABLED = true

    fun allowed(channel: ChannelEntity, state: MainUiState): Boolean {
        val source = state.sources.firstOrNull { it.id == channel.sourceId && it.enabled } ?: return false
        val group = state.channelPrefs[channel.channelId]?.customGroup
        return !state.isProfileSelectionRequired &&
            ParentalGate.allowsChannel(channel, state.effectiveParentRules, group) &&
            ProfileController.allowsChannel(channel, state.activeProfile, group, source.sourceType)
    }

    fun resolve(
        channel: ChannelEntity,
        program: EpgProgramEntity,
        source: PlaylistSourceEntity,
        secrets: SourceSecrets,
        offsetMinutes: Int,
        now: Long,
        userAgent: String,
    ): ResolvedPlaybackRequest? {
        if (!ENABLED || !source.enabled || source.id != channel.sourceId || program.sourceId != source.id ||
            source.sourceType !in setOf(SourceType.M3U_PLAYLIST.name, SourceType.XTREAM.name) ||
            channel.drmScheme.isNotBlank() || channel.drmLicenseRef.isNotBlank() ||
            program.feedKey == 0L || program.tvgIdLower.isBlank() || program.tvgIdLower == "__manual_archive__" ||
            !StreamUrlResolver.isCatchupAvailable(channel, program, now)
        ) return null
        val userOffsetSec = offsetMinutes.coerceIn(-1440, 1440) * 60L
        val adjustment = (offsetMinutes - StreamUrlResolver.effectiveCatchupCorrectionMinutes(channel, null))
            .coerceIn(-1440, 1440) * 60L
        val end = program.providerEndEpochSec()
        if (end > now || end + userOffsetSec > now || program.providerStartEpochSec() + adjustment <= 0L ||
            (channel.catchupDays > 0 && now - end - userOffsetSec > channel.catchupDays * 86_400L)
        ) return null
        val template = StreamFieldCipher.open(channel.catchupSource, secrets).lowercase()
        val needsId = "{catchup-id" in template
        if (needsId && StreamUrlResolver.resolveProgrammeCatchupId(program).isNullOrBlank()) return null
        if (template.isNotBlank() && !needsId &&
            listOf("{duration", "{end", "{utcend").none { it in template }
        ) return null
        val request = StreamUrlResolver.resolveCatchupPlayback(
            channel, program, source, secrets, globalDefaultUserAgent = userAgent,
            nowEpochSec = now, catchupOffsetMinutes = offsetMinutes,
        ) ?: return null
        val url = request.url.toParsedHttpUrlOrNull() ?: return null
        if (request.drmConfig != null || listOf(".ts", "/timeshift.php").none { url.encodedPath.endsWith(it, ignoreCase = true) } ||
            (template.isBlank() && !CatchupTemplateEngine.isXtreamTimeshiftUrl(url.encodedPath)) ||
            request.url.contains(".m3u8", true) || request.url.contains(".mpd", true) ||
            url.queryParameter("output").orEmpty().lowercase() in setOf("m3u8", "hls", "dash")
        ) return null
        return request
    }
}
