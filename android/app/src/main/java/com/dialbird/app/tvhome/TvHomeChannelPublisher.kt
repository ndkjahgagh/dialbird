package com.dialbird.app.tvhome

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.ChannelLogoUtils
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.dialbird.app.R
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.sports.GameEventItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Publishes Dialbird's Android TV Home Preview Channel and Watch Next shelf.
 * Strictly guarded on TV devices (`FEATURE_LEANBACK`) and wrapped in `runCatching` so it safely
 * no-ops on phones, tablets, and OEM TV launchers without Home Channels support.
 */
@SuppressLint("RestrictedApi") // androidx.tvprovider 1.0.0 marks BasePreviewProgram.Builder & PreviewProgramColumns @RestrictTo
object TvHomeChannelPublisher {
    const val DEEP_LINK_SCHEME = "dialbird"
    const val HOST_CHANNEL = "channel"
    const val HOST_REPLAY = "replay"
    const val HOST_RECORDING = "recording"
    const val HOST_HOME = "home"

    private const val PREFS_NAME = "dialbird_prefs"
    private const val PREF_TV_HOME_CHANNEL_ID = "tv_home_channel_id"
    private const val HOME_CHANNEL_PROVIDER_ID = "dialbird_live_home"
    private const val MAX_HOME_PROGRAMS = 20
    private const val MAX_WATCH_NEXT = 12
    private const val WATCH_NEXT_COMPLETE_PERCENT = 95L
    private const val WATCH_NEXT_MIN_POSITION_MS = 15_000L

    private val SENSITIVE_QUERY_KEYS = setOf("token", "password", "pass", "pwd", "username", "user", "key", "auth", "apikey")

    sealed interface DeepLinkTarget {
        data class Channel(val channelId: String) : DeepLinkTarget
        data class Replay(val replayId: String) : DeepLinkTarget
        data class Recording(val recordingId: String) : DeepLinkTarget
        data object Home : DeepLinkTarget
    }

    fun channelDeepLink(channelId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_CHANNEL).appendPath(channelId).build()

    fun replayDeepLink(replayId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_REPLAY).appendPath(replayId).build()

    fun recordingDeepLink(recordingId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_RECORDING).appendPath(recordingId).build()

    fun homeDeepLink(): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_HOME).build()

    fun parseDeepLink(uri: Uri?): DeepLinkTarget? {
        if (uri == null || !uri.scheme.equals(DEEP_LINK_SCHEME, ignoreCase = true)) return null
        val host = uri.authority?.lowercase(Locale.ROOT) ?: return null
        val id = uri.pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
        return when (host) {
            HOST_CHANNEL -> id?.let(DeepLinkTarget::Channel)
            HOST_REPLAY -> id?.let(DeepLinkTarget::Replay)
            HOST_RECORDING -> id?.let(DeepLinkTarget::Recording)
            HOST_HOME -> DeepLinkTarget.Home
            else -> null
        }
    }

    fun isTvHomeSupported(context: Context): Boolean {
        return runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }.getOrDefault(false)
    }

    suspend fun syncHomeChannel(
        context: Context,
        favoriteChannels: List<ChannelEntity>,
        liveGames: List<GameEventItem>,
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext
        runCatching {
            val rules = ParentalControls(appContext).rules()
            val channelId = getOrCreateHomeChannelId(appContext) ?: return@runCatching
            val resolver = appContext.contentResolver
            val fallbackPoster = defaultBannerUri(appContext)

            val allowedFavorites = if (rules.restricted) {
                favoriteChannels.filter(rules::allows)
            } else {
                favoriteChannels
            }
            val favoritesById = allowedFavorites.associateBy { it.channelId }

            val desired = LinkedHashMap<String, ContentValues>()
            var weight = 100

            for (game in liveGames) {
                if (desired.size >= MAX_HOME_PROGRAMS) break
                val targetChannelId = game.primaryChannelId?.takeIf { it.isNotBlank() } ?: continue
                if (!game.isLive) continue
                if (rules.restricted && rules.blocks(targetChannelId, "Sports", "")) continue
                val matchedFav = favoritesById[targetChannelId]
                if (rules.restricted && matchedFav != null && !rules.allows(matchedFav)) continue

                val providerId = "game:${game.gameId}"
                val title = game.shortTitle.ifBlank { game.title }
                if (title.isBlank()) continue
                val description = listOfNotNull(
                    DialbirdStringMappers.leagueDisplayLabel(appContext, game.league, game.leagueLabel).takeIf { it.isNotBlank() },
                    game.statusDetail.takeIf { it.isNotBlank() },
                ).joinToString(" · ")
                val posterUri = safePosterUri(matchedFav?.logoUrl, fallbackPoster)

                val program = PreviewProgram.Builder()
                    .setChannelId(channelId)
                    .setType(TvContractCompat.PreviewPrograms.TYPE_EVENT)
                    .setTitle(title)
                    .setDescription(description)
                    .setPosterArtUri(posterUri)
                    .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
                    .setIntentUri(channelDeepLink(targetChannelId))
                    .setInternalProviderId(providerId)
                    .setLive(true)
                    .setWeight(weight--)
                    .build()
                desired[providerId] = program.toContentValues()
            }

            for (channel in allowedFavorites) {
                if (desired.size >= MAX_HOME_PROGRAMS) break
                val providerId = "ch:${channel.channelId}"
                if (providerId in desired) continue
                val description = channel.bucket.takeIf { it.isNotBlank() }
                    ?.let { DialbirdStringMappers.bucketDisplayLabel(appContext, it) }
                    ?: channel.rawGroup
                val posterUri = safePosterUri(channel.logoUrl, fallbackPoster)

                val program = PreviewProgram.Builder()
                    .setChannelId(channelId)
                    .setType(TvContractCompat.PreviewPrograms.TYPE_CHANNEL)
                    .setTitle(channel.title)
                    .setDescription(description)
                    .setPosterArtUri(posterUri)
                    .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
                    .setIntentUri(channelDeepLink(channel.channelId))
                    .setInternalProviderId(providerId)
                    .setLive(true)
                    .setWeight(weight--)
                    .build()
                desired[providerId] = program.toContentValues()
            }

            val existing = queryPreviewProgramsForChannel(resolver, channelId)
            for ((providerId, rowId) in existing) {
                if (providerId !in desired) {
                    resolver.delete(TvContractCompat.buildPreviewProgramUri(rowId), null, null)
                }
            }
            for ((providerId, values) in desired) {
                val existingRowId = existing[providerId]
                if (existingRowId != null) {
                    resolver.update(TvContractCompat.buildPreviewProgramUri(existingRowId), values, null, null)
                } else {
                    resolver.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, values)
                }
            }
        }
    }

    suspend fun publishWatchNext(
        context: Context,
        progressItems: List<PlaybackProgressEntity>,
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext
        runCatching {
            val rules = ParentalControls(appContext).rules()
            val resolver = appContext.contentResolver
            val fallbackPoster = defaultBannerUri(appContext)

            val eligible = progressItems
                .sortedByDescending { it.updatedAtEpochMs }
                .filter { item ->
                    if (item.title.isBlank() || item.itemId.isBlank()) return@filter false
                    val typeLower = item.itemType.lowercase(Locale.ROOT)
                    if (rules.restricted) {
                        if ((typeLower == "replay" || typeLower == "vod") && rules.lockReplays) return@filter false
                        val chId = item.channelId
                        if (!chId.isNullOrBlank() && rules.blocks(chId, "", "")) return@filter false
                    }
                    if (item.durationMs > 0L) {
                        val pct = (item.positionMs.coerceAtLeast(0L) * 100L) / item.durationMs
                        if (pct >= WATCH_NEXT_COMPLETE_PERCENT) return@filter false
                        if (item.durationMs > 60_000L && item.positionMs < WATCH_NEXT_MIN_POSITION_MS) return@filter false
                    }
                    true
                }
                .take(MAX_WATCH_NEXT)

            val desired = LinkedHashMap<String, ContentValues>()
            for (item in eligible) {
                val (programType, deepLink) = resolveWatchNextTarget(item)
                val builder = WatchNextProgram.Builder()
                    .setType(programType)
                    .setWatchNextType(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE)
                    .setLastEngagementTimeUtcMillis(item.updatedAtEpochMs.coerceAtLeast(1L))
                    .setTitle(item.title)
                    .setPosterArtUri(fallbackPoster)
                    .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
                    .setIntentUri(deepLink)
                    .setInternalProviderId(item.itemKey)

                if (item.durationMs > 0L) {
                    val durMs = item.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val posMs = item.positionMs.coerceIn(0L, item.durationMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    builder.setDurationMillis(durMs)
                    builder.setLastPlaybackPositionMillis(posMs)
                }
                desired[item.itemKey] = builder.build().toContentValues()
            }

            val existing = queryWatchNextPrograms(resolver)
            for ((providerId, rowId) in existing) {
                if (providerId !in desired) {
                    resolver.delete(TvContractCompat.buildWatchNextProgramUri(rowId), null, null)
                }
            }
            for ((providerId, values) in desired) {
                val existingRowId = existing[providerId]
                if (existingRowId != null) {
                    resolver.update(TvContractCompat.buildWatchNextProgramUri(existingRowId), values, null, null)
                } else {
                    resolver.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, values)
                }
            }
        }
    }

    private fun resolveWatchNextTarget(item: PlaybackProgressEntity): Pair<Int, Uri> {
        return when (item.itemType.lowercase(Locale.ROOT)) {
            "recording", "dvr" -> TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE to recordingDeepLink(item.itemId)
            "replay", "vod" -> TvContractCompat.PreviewPrograms.TYPE_EVENT to replayDeepLink(item.itemId)
            "channel", "live" -> {
                val targetId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                TvContractCompat.PreviewPrograms.TYPE_CHANNEL to channelDeepLink(targetId)
            }
            else -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() }
                if (chId != null) {
                    TvContractCompat.PreviewPrograms.TYPE_CHANNEL to channelDeepLink(chId)
                } else {
                    TvContractCompat.PreviewPrograms.TYPE_EVENT to replayDeepLink(item.itemId)
                }
            }
        }
    }

    private fun getOrCreateHomeChannelId(context: Context): Long? {
        val localized = AppLocaleContext.wrap(context)
        val displayName = localized.getString(R.string.app_name)
        val resolver = context.contentResolver
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val existingId = findExistingChannelId(resolver) ?: prefs.getLong(PREF_TV_HOME_CHANNEL_ID, -1L).takeIf { id ->
            id > 0L && channelExists(resolver, id)
        }
        if (existingId != null) {
            prefs.edit().putLong(PREF_TV_HOME_CHANNEL_ID, existingId).apply()
            val updated = Channel.Builder()
                .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                .setDisplayName(displayName)
                .setAppLinkIntentUri(homeDeepLink())
                .setInternalProviderId(HOME_CHANNEL_PROVIDER_ID)
                .build()
                .toContentValues()
            runCatching { resolver.update(TvContractCompat.buildChannelUri(existingId), updated, null, null) }
            return existingId
        }

        val channelValues = Channel.Builder()
            .setType(TvContractCompat.Channels.TYPE_PREVIEW)
            .setDisplayName(displayName)
            .setAppLinkIntentUri(homeDeepLink())
            .setInternalProviderId(HOME_CHANNEL_PROVIDER_ID)
            .build()
            .toContentValues()

        val insertedUri = resolver.insert(TvContractCompat.Channels.CONTENT_URI, channelValues) ?: return null
        val newChannelId = ContentUris.parseId(insertedUri)
        if (newChannelId <= 0L) return null

        prefs.edit().putLong(PREF_TV_HOME_CHANNEL_ID, newChannelId).apply()
        runCatching {
            val logo = BitmapFactory.decodeResource(context.resources, R.drawable.dialbird_mark)
            if (logo != null) {
                ChannelLogoUtils.storeChannelLogo(context, newChannelId, logo)
            }
        }
        runCatching { TvContractCompat.requestChannelBrowsable(context, newChannelId) }
        return newChannelId
    }

    private fun findExistingChannelId(resolver: ContentResolver): Long? {
        val projection = arrayOf(
            TvContractCompat.Channels._ID,
            TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID,
        )
        resolver.query(TvContractCompat.Channels.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val providerId = cursor.getString(1)
                if (providerId == HOME_CHANNEL_PROVIDER_ID) return id
            }
        }
        return null
    }

    private fun channelExists(resolver: ContentResolver, channelId: Long): Boolean {
        return resolver.query(
            TvContractCompat.buildChannelUri(channelId),
            arrayOf(TvContractCompat.Channels._ID),
            null,
            null,
            null,
        )?.use { it.moveToFirst() } ?: false
    }

    private fun queryPreviewProgramsForChannel(resolver: ContentResolver, channelId: Long): Map<String, Long> {
        val result = LinkedHashMap<String, Long>()
        val projection = arrayOf(
            TvContractCompat.PreviewPrograms._ID,
            TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID,
            TvContractCompat.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID,
        )
        resolver.query(TvContractCompat.PreviewPrograms.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val rowId = cursor.getLong(0)
                val rowChannelId = cursor.getLong(1)
                val providerId = cursor.getString(2).orEmpty()
                if (rowChannelId == channelId && providerId.isNotBlank()) {
                    result[providerId] = rowId
                }
            }
        }
        return result
    }

    private fun queryWatchNextPrograms(resolver: ContentResolver): Map<String, Long> {
        val result = LinkedHashMap<String, Long>()
        val projection = arrayOf(
            TvContractCompat.WatchNextPrograms._ID,
            TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
        )
        resolver.query(TvContractCompat.WatchNextPrograms.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val rowId = cursor.getLong(0)
                val providerId = cursor.getString(1).orEmpty()
                if (providerId.isNotBlank()) {
                    result[providerId] = rowId
                }
            }
        }
        return result
    }

    private fun defaultBannerUri(context: Context): Uri =
        Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName)
            .appendPath("drawable")
            .appendPath("dialbird_banner")
            .build()

    private fun safePosterUri(rawUrl: String?, fallback: Uri): Uri {
        val trimmed = rawUrl?.trim()
        if (trimmed.isNullOrEmpty()) return fallback
        val parsed = runCatching { Uri.parse(trimmed) }.getOrNull() ?: return fallback
        val scheme = parsed.scheme?.lowercase(Locale.ROOT)
        if (scheme != "https" && scheme != "http") return fallback
        if (!parsed.userInfo.isNullOrEmpty()) return fallback
        val hasSensitiveParam = runCatching {
            parsed.queryParameterNames.any { it.lowercase(Locale.ROOT) in SENSITIVE_QUERY_KEYS }
        }.getOrDefault(true)
        return if (hasSensitiveParam) fallback else parsed
    }
}
