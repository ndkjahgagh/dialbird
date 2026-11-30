package com.dialbird.app.tvhome

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.ChannelLogoUtils
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.dialbird.app.R
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.SmbRecordingStorage
import com.dialbird.app.sports.GameEventItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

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
    const val HOST_CATCHUP = "catchup"
    const val HOST_HOME = "home"

    private const val PREFS_NAME = "dialbird_prefs"
    private const val PREF_TV_HOME_CHANNEL_ID = "tv_home_channel_id"
    private const val PREF_TV_HOME_LIVE_EXPIRY_MAP = "tv_home_live_expiry_map"
    private const val LIVE_EXPIRY_REQUEST_CODE = 31029
    private const val HOME_CHANNEL_PROVIDER_ID = "dialbird_live_home"
    private val expiryJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private const val MAX_HOME_PROGRAMS = 20
    private const val MAX_WATCH_NEXT = 12
    private const val WATCH_NEXT_COMPLETE_PERCENT = 95L
    private const val WATCH_NEXT_MIN_POSITION_MS = 15_000L

    private val SENSITIVE_QUERY_KEYS = setOf("token", "password", "pass", "pwd", "username", "user", "key", "auth", "apikey")
    private const val POSTER_FAILURE_TTL_MS = 6L * 60L * 60L * 1000L
    private val failedPosterUrls = ConcurrentHashMap<String, Long>()
    private val syncMutex = Mutex()
    @Volatile private var lastHomeHash: String = ""
    @Volatile private var lastWatchNextHash: String = ""
    @Volatile private var tvHomeSupportedCache: Boolean? = null
    @Volatile private var lastHomeDisplayName: String = ""

    sealed interface DeepLinkTarget {
        data class Channel(val channelId: String) : DeepLinkTarget
        data class Replay(val replayId: String) : DeepLinkTarget
        data class Recording(val recordingId: String) : DeepLinkTarget
        data class Catchup(val channelId: String, val startEpochSec: Long) : DeepLinkTarget
        data object Home : DeepLinkTarget
    }

    fun channelDeepLink(channelId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_CHANNEL).appendPath(channelId).build()

    fun replayDeepLink(replayId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_REPLAY).appendPath(replayId).build()

    fun recordingDeepLink(recordingId: String): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_RECORDING).appendPath(recordingId).build()

    fun catchupDeepLink(channelId: String, startEpochSec: Long): Uri =
        Uri.Builder().scheme(DEEP_LINK_SCHEME).authority(HOST_CATCHUP).appendPath("$channelId:$startEpochSec").build()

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
            HOST_CATCHUP -> id?.let { raw ->
                val colon = raw.lastIndexOf(':')
                if (colon > 0 && colon + 1 < raw.length) {
                    val chId = raw.substring(0, colon)
                    val startSec = raw.substring(colon + 1).toLongOrNull()
                    if (chId.isNotBlank() && startSec != null && startSec > 0L) {
                        DeepLinkTarget.Catchup(chId, startSec)
                    } else null
                } else null
            }
            HOST_HOME -> DeepLinkTarget.Home
            else -> null
        }
    }

    fun invalidateCache() {
        lastHomeHash = ""
        lastWatchNextHash = ""
        lastHomeDisplayName = ""
    }

    fun isTvHomeSupported(context: Context): Boolean {
        tvHomeSupportedCache?.let { return it }
        val supported = runCatching {
            context.applicationContext.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
        }.getOrDefault(false)
        tvHomeSupportedCache = supported
        return supported
    }

    suspend fun syncHomeChannel(
        context: Context,
        favoriteChannels: List<ChannelEntity>,
        liveGames: List<GameEventItem>,
        allEnabledChannels: List<ChannelEntity> = favoriteChannels,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext
        val allByIdPre = allEnabledChannels.associateBy { it.channelId }
        val fallbackPosterPre = defaultBannerUri(appContext)
        val candidatePosterUrls = buildList {
            for (game in liveGames) {
                if (size >= MAX_HOME_PROGRAMS * 2) break
                val chId = game.primaryChannelId?.takeIf { it.isNotBlank() } ?: continue
                if (!game.isLive) continue
                allByIdPre[chId]?.logoUrl?.let(::add)
            }
            for (channel in favoriteChannels.take(MAX_HOME_PROGRAMS)) {
                add(channel.logoUrl)
            }
        }
        val preResolvedPosters = preResolvePosterUris(appContext, candidatePosterUrls, fallbackPosterPre)
        syncMutex.withLock {
            runCatching {
                ensureActive()
                val rules = ParentalGate.forExternalLauncher(ParentalControls(appContext).rules())
                val channelId = getOrCreateHomeChannelId(appContext) ?: return@runCatching
                val resolver = appContext.contentResolver
                val fallbackPoster = defaultBannerUri(appContext)

                val allById = allEnabledChannels.associateBy { it.channelId }
                val allowedFavorites = favoriteChannels.filter { ch ->
                    val canonical = allById[ch.channelId] ?: ch
                    val pref = channelPrefs[ch.channelId]
                    if (pref?.hidden == true) return@filter false
                    val customGrp = pref?.customGroup ?: ch.bucket.takeIf { it != canonical.bucket }
                    ParentalGate.allowsChannel(canonical, rules, customGrp)
                }
                val favoritesById = allowedFavorites.associateBy { it.channelId }
                val allowedLiveGames = ParentalGate.filterLiveGames(liveGames, allById, rules, channelPrefs)

                val desired = LinkedHashMap<String, ContentValues>()
                val liveExpiries = LinkedHashMap<String, Long>()
                val nowMsSync = System.currentTimeMillis()
                var weight = 100

                for (game in allowedLiveGames) {
                    if (desired.size >= MAX_HOME_PROGRAMS) break
                    val targetChannelId = game.primaryChannelId?.takeIf { it.isNotBlank() } ?: continue
                    if (!game.isLive) continue
                    val matchedFav = favoritesById[targetChannelId]

                    val providerId = "game:${game.gameId}"
                    val baseEndMs = if (game.startTs > 0L) game.startTs * 1000L + 3L * 60L * 60L * 1000L else nowMsSync + 3L * 60L * 60L * 1000L
                    liveExpiries[providerId] = baseEndMs.coerceIn(nowMsSync + 30L * 60_000L, nowMsSync + 4L * 60L * 60_000L)
                    val title = game.shortTitle.ifBlank { game.title }
                    if (title.isBlank()) continue
                    val description = listOfNotNull(
                        DialbirdStringMappers.leagueDisplayLabel(appContext, game.league, game.leagueLabel).takeIf { it.isNotBlank() },
                        game.statusDetail.takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                    val posterUrlRaw = matchedFav?.logoUrl ?: allById[targetChannelId]?.logoUrl
                    val posterUri = resolveCachedPosterUri(
                        context = appContext,
                        rawUrl = posterUrlRaw,
                        fallback = fallbackPoster,
                        preResolved = preResolvedPosters,
                        cacheOnly = true,
                    )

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
                    val posterUri = resolveCachedPosterUri(
                        context = appContext,
                        rawUrl = channel.logoUrl,
                        fallback = fallbackPoster,
                        preResolved = preResolvedPosters,
                        cacheOnly = true,
                    )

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

                val contentHash = hashDesiredContent(desired)
                if (contentHash == lastHomeHash) {
                    persistAndScheduleLiveExpiries(appContext, liveExpiries)
                    return@runCatching
                }

                ensureActive()
                val existing = queryPreviewProgramsForChannel(resolver, channelId)
                for ((providerId, rowIds) in existing) {
                    ensureActive()
                    if (providerId !in desired) {
                        for (rowId in rowIds) {
                            resolver.delete(TvContractCompat.buildPreviewProgramUri(rowId), null, null)
                        }
                    } else if (rowIds.size > 1) {
                        // Clean up duplicate rows created by prior overlapping syncs
                        for (dupId in rowIds.drop(1)) {
                            resolver.delete(TvContractCompat.buildPreviewProgramUri(dupId), null, null)
                        }
                    }
                }
                for ((providerId, values) in desired) {
                    ensureActive()
                    val existingRowId = existing[providerId]?.firstOrNull()
                    if (existingRowId != null) {
                        resolver.update(TvContractCompat.buildPreviewProgramUri(existingRowId), values, null, null)
                    } else {
                        resolver.insert(TvContractCompat.PreviewPrograms.CONTENT_URI, values)
                    }
                }
                lastHomeHash = contentHash
                persistAndScheduleLiveExpiries(appContext, liveExpiries)
            }
        }
    }

    internal fun computeExpiredProviderIds(
        expiryByProviderId: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ): Set<String> = expiryByProviderId.filterValues { it <= nowMs }.keys

    suspend fun pruneExpiredLivePrograms(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext 0
        syncMutex.withLock {
            runCatching {
                val stored = readStoredLiveExpiries(appContext)
                if (stored.isEmpty()) {
                    scheduleNextExpiryAlarm(appContext, emptyMap())
                    return@runCatching 0
                }
                val expired = computeExpiredProviderIds(stored, nowMs)
                if (expired.isEmpty()) {
                    scheduleNextExpiryAlarm(appContext, stored)
                    return@runCatching 0
                }
                var deleted = 0
                val channelId = findExistingChannelId(appContext.contentResolver)
                if (channelId != null) {
                    val existing = queryPreviewProgramsForChannel(appContext.contentResolver, channelId)
                    for (providerId in expired) {
                        val rowIds = existing[providerId].orEmpty()
                        for (rowId in rowIds) {
                            deleted += appContext.contentResolver.delete(
                                TvContractCompat.buildPreviewProgramUri(rowId),
                                null,
                                null,
                            )
                        }
                    }
                }
                val remaining = stored.filterKeys { it !in expired }
                if (deleted > 0) lastHomeHash = ""
                persistAndScheduleLiveExpiries(appContext, remaining)
                deleted
            }.getOrDefault(0)
        }
    }

    private fun readStoredLiveExpiries(context: Context): Map<String, Long> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_TV_HOME_LIVE_EXPIRY_MAP, null)
            ?.takeIf { it.isNotBlank() }
            ?: return emptyMap()
        return runCatching { expiryJson.decodeFromString<Map<String, Long>>(raw) }.getOrDefault(emptyMap())
    }

    private fun persistAndScheduleLiveExpiries(context: Context, expiries: Map<String, Long>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (expiries.isEmpty()) {
            prefs.edit().remove(PREF_TV_HOME_LIVE_EXPIRY_MAP).apply()
        } else {
            val encoded = expiryJson.encodeToString(
                kotlinx.serialization.builtins.MapSerializer(
                    kotlinx.serialization.serializer<String>(),
                    kotlinx.serialization.serializer<Long>(),
                ),
                expiries,
            )
            prefs.edit().putString(PREF_TV_HOME_LIVE_EXPIRY_MAP, encoded).apply()
        }
        scheduleNextExpiryAlarm(context, expiries)
    }

    private fun scheduleNextExpiryAlarm(context: Context, expiries: Map<String, Long>) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, TvHomeLiveExpiryReceiver::class.java).apply {
            action = TvHomeLiveExpiryReceiver.ACTION_PRUNE_EXPIRED_LIVE
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val nextAt = expiries.values.minOrNull()
        if (nextAt == null) {
            PendingIntent.getBroadcast(
                context,
                LIVE_EXPIRY_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )?.let { existing ->
                runCatching { am.cancel(existing) }
                existing.cancel()
            }
            return
        }
        val triggerAt = maxOf(nextAt, System.currentTimeMillis() + 60_000L)
        val pi = PendingIntent.getBroadcast(context, LIVE_EXPIRY_REQUEST_CODE, intent, piFlags)
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC, triggerAt, pi) }
    }

    suspend fun publishWatchNext(
        context: Context,
        progressItems: List<PlaybackProgressEntity>,
        recordings: List<Recording> = emptyList(),
        allEnabledChannels: List<ChannelEntity> = emptyList(),
        liveReplayIds: Set<String>? = null,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        channelsByIdOverride: Map<String, ChannelEntity>? = null,
        channelsByFeedKey: Map<String, List<ChannelEntity>>? = null,
        channelsByNormTitle: Map<String, List<ChannelEntity>>? = null,
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext
        syncMutex.withLock {
            runCatching {
                ensureActive()
                val rules = ParentalGate.forExternalLauncher(ParentalControls(appContext).rules())
                val resolver = appContext.contentResolver
                val fallbackPoster = defaultBannerUri(appContext)

                val parentSafe = ParentalGate.filterContinueWatching(
                    items = progressItems,
                    rules = rules,
                    recordings = recordings,
                    allEnabledChannels = allEnabledChannels,
                    liveReplayIds = liveReplayIds,
                    pruneMissingTargets = allEnabledChannels.isNotEmpty() || recordings.isNotEmpty() || liveReplayIds != null,
                    excludeIptvVod = true,
                    channelPrefs = channelPrefs,
                    channelsByIdOverride = channelsByIdOverride,
                    channelsByFeedKey = channelsByFeedKey,
                    channelsByNormTitle = channelsByNormTitle,
                )
                val eligible = parentSafe
                    .sortedByDescending { it.updatedAtEpochMs }
                    .filter { item ->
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

                val contentHash = hashDesiredContent(desired)
                if (contentHash == lastWatchNextHash) return@runCatching

                ensureActive()
                val existing = queryWatchNextPrograms(resolver)
                for ((providerId, rowIds) in existing) {
                    ensureActive()
                    if (providerId !in desired) {
                        for (rowId in rowIds) {
                            resolver.delete(TvContractCompat.buildWatchNextProgramUri(rowId), null, null)
                        }
                    } else if (rowIds.size > 1) {
                        for (dupId in rowIds.drop(1)) {
                            resolver.delete(TvContractCompat.buildWatchNextProgramUri(dupId), null, null)
                        }
                    }
                }
                for ((providerId, values) in desired) {
                    ensureActive()
                    val existingRowId = existing[providerId]?.firstOrNull()
                    if (existingRowId != null) {
                        resolver.update(TvContractCompat.buildWatchNextProgramUri(existingRowId), values, null, null)
                    } else {
                        resolver.insert(TvContractCompat.WatchNextPrograms.CONTENT_URI, values)
                    }
                }
                lastWatchNextHash = contentHash
            }
        }
    }

    private fun hashDesiredContent(desired: Map<String, ContentValues>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for ((k, v) in desired) {
            md.update(k.toByteArray(Charsets.UTF_8))
            md.update(0)
            for (key in v.keySet().sorted()) {
                md.update(key.toByteArray(Charsets.UTF_8))
                md.update('='.code.toByte())
                md.update((v.get(key)?.toString() ?: "").toByteArray(Charsets.UTF_8))
                md.update(';'.code.toByte())
            }
            md.update('\n'.code.toByte())
        }
        return md.digest().joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    private fun resolveWatchNextTarget(item: PlaybackProgressEntity): Pair<Int, Uri> {
        return when (item.itemType.lowercase(Locale.ROOT)) {
            "recording", "dvr" -> TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE to recordingDeepLink(item.itemId)
            "replay", "vod" -> TvContractCompat.PreviewPrograms.TYPE_EVENT to replayDeepLink(item.itemId)
            "catchup" -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() }
                val startSec = item.itemId.substringAfterLast(':').toLongOrNull()
                if (chId != null && startSec != null && startSec > 0L) {
                    TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE to catchupDeepLink(chId, startSec)
                } else if (chId != null) {
                    TvContractCompat.PreviewPrograms.TYPE_CHANNEL to channelDeepLink(chId)
                } else {
                    TvContractCompat.PreviewPrograms.TYPE_EVENT to replayDeepLink(item.itemId)
                }
            }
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

        val existingId = prefs.getLong(PREF_TV_HOME_CHANNEL_ID, -1L).takeIf { id ->
            id > 0L && channelExists(resolver, id)
        } ?: findExistingChannelId(resolver)
        if (existingId != null) {
            if (prefs.getLong(PREF_TV_HOME_CHANNEL_ID, -1L) != existingId) {
                prefs.edit().putLong(PREF_TV_HOME_CHANNEL_ID, existingId).apply()
            }
            if (lastHomeDisplayName != displayName) {
                val updated = Channel.Builder()
                    .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                    .setDisplayName(displayName)
                    .setAppLinkIntentUri(homeDeepLink())
                    .setInternalProviderId(HOME_CHANNEL_PROVIDER_ID)
                    .build()
                    .toContentValues()
                runCatching { resolver.update(TvContractCompat.buildChannelUri(existingId), updated, null, null) }
                lastHomeDisplayName = displayName
            }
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
        lastHomeDisplayName = displayName
        runCatching {
            val logo = BitmapFactory.decodeResource(context.resources, R.drawable.dialbird_mark)
            if (logo != null) {
                try {
                    ChannelLogoUtils.storeChannelLogo(context, newChannelId, logo)
                } finally {
                    logo.recycle()
                }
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

    private fun queryPreviewProgramsForChannel(resolver: ContentResolver, channelId: Long): Map<String, List<Long>> {
        val result = LinkedHashMap<String, MutableList<Long>>()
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
                    result.getOrPut(providerId) { ArrayList(1) }.add(rowId)
                }
            }
        }
        return result
    }

    private fun queryWatchNextPrograms(resolver: ContentResolver): Map<String, List<Long>> {
        val result = LinkedHashMap<String, MutableList<Long>>()
        val projection = arrayOf(
            TvContractCompat.WatchNextPrograms._ID,
            TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
        )
        resolver.query(TvContractCompat.WatchNextPrograms.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val rowId = cursor.getLong(0)
                val providerId = cursor.getString(1).orEmpty()
                if (providerId.isNotBlank()) {
                    result.getOrPut(providerId) { ArrayList(1) }.add(rowId)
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

    private const val MAX_POSTER_DOWNLOAD_BYTES = 2L * 1024L * 1024L
    private const val MAX_ENCODED_POSTER_BYTES = 512L * 1024L
    private const val MAX_POSTER_WIDTH = 256
    private const val MAX_POSTER_HEIGHT = 256
    private const val MAX_CACHED_POSTERS = 160
    private const val MAX_POSTER_CACHE_TOTAL_BYTES = 8L * 1024L * 1024L

    private val posterHttpClient by lazy {
        com.dialbird.app.data.ingest.IptvHttpClient.createGuardedClient(
            defaultAllowPrivateLan = false,
            blockHttpsToHttpDowngrade = false,
        ).newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private fun preCheckPosterSyntaxAndDigest(rawUrl: String?): Pair<String, String>? {
        val clean = StreamUrlResolver.sanitizePublicLogoUrl(rawUrl)
        if (clean.isEmpty()) return null
        val httpUrl = clean.toHttpUrlOrNull() ?: return null
        val host = httpUrl.host.trim()
        if (host.isEmpty() || StreamUrlResolver.isPrivateLanHostString(host)) return null
        val hasSensitiveParam = (0 until httpUrl.querySize).any { idx ->
            httpUrl.queryParameterName(idx).lowercase(Locale.ROOT) in SENSITIVE_QUERY_KEYS
        }
        if (hasSensitiveParam) return null
        val digestHex = runCatching {
            MessageDigest.getInstance("SHA-256")
                .digest(clean.toByteArray(Charsets.UTF_8))
                .joinToString("") { String.format(Locale.US, "%02x", it) }
        }.getOrNull() ?: return null
        return clean to digestHex
    }

    private fun isNegativeCachedPoster(cleanUrl: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val failedAt = failedPosterUrls[cleanUrl] ?: return false
        if (nowMs - failedAt < POSTER_FAILURE_TTL_MS) return true
        failedPosterUrls.remove(cleanUrl, failedAt)
        return false
    }

    private fun recordPosterFailure(cleanUrl: String, nowMs: Long = System.currentTimeMillis()) {
        if (failedPosterUrls.size > 512) {
            failedPosterUrls.entries.removeIf { nowMs - it.value >= POSTER_FAILURE_TTL_MS }
            if (failedPosterUrls.size > 512) failedPosterUrls.clear()
        }
        failedPosterUrls[cleanUrl] = nowMs
    }

    private suspend fun fetchPosterBytesCancellable(urlStr: String): ByteArray? =
        suspendCancellableCoroutine { cont ->
            val req = Request.Builder()
                .url(urlStr)
                .header("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                .tag(
                    com.dialbird.app.data.ingest.IptvHttpClient.OriginZonePolicy::class.java,
                    com.dialbird.app.data.ingest.IptvHttpClient.OriginZonePolicy(allowPrivateLan = false),
                )
                .build()
            val call = posterHttpClient.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val data = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) return@use null
                            val src = resp.body?.source() ?: return@use null
                            if (src.request(MAX_POSTER_DOWNLOAD_BYTES + 1L)) return@use null
                            src.readByteArray()
                        }
                    }.getOrNull()
                    if (cont.isActive) cont.resume(data)
                }
            })
        }

    private suspend fun preResolvePosterUris(
        context: Context,
        rawUrls: List<String?>,
        fallback: Uri,
    ): Map<String, Uri> {
        val cacheDir = TvPosterContentProvider.posterCacheDir(context)
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val nowMs = System.currentTimeMillis()
        val missing = LinkedHashMap<String, String>()
        val result = HashMap<String, Uri>()
        for (raw in rawUrls) {
            val (clean, digestHex) = preCheckPosterSyntaxAndDigest(raw) ?: continue
            if (clean in result || clean in missing) continue
            val fileName = "$digestHex.webp"
            val target = File(cacheDir, fileName)
            if (target.isFile && target.length() > 0L) {
                runCatching { target.setLastModified(nowMs) }
                result[clean] = TvPosterContentProvider.uriFor(context, fileName)
                continue
            }
            if (isNegativeCachedPoster(clean, nowMs)) {
                result[clean] = fallback
                continue
            }
            missing[clean] = fileName
        }
        if (missing.isEmpty()) return result
        withTimeoutOrNull(15_000L) {
            coroutineScope {
                missing.entries.chunked(4).forEach { batch ->
                    batch.map { (clean, _) ->
                        async {
                            val validated = safePosterUri(clean, fallback)
                            if (validated == fallback) {
                                recordPosterFailure(clean)
                                return@async clean to fallback
                            }
                            val bytes = fetchPosterBytesCancellable(validated.toString())
                            if (bytes == null || bytes.isEmpty()) {
                                recordPosterFailure(clean)
                                return@async clean to fallback
                            }
                            val resolved = resolveCachedPosterUri(
                                context = context,
                                rawUrl = clean,
                                fallback = fallback,
                                preDownloadedBytes = bytes,
                                preValidatedUrl = validated.toString(),
                            )
                            if (resolved == fallback) recordPosterFailure(clean)
                            clean to resolved
                        }
                    }.awaitAll().forEach { (k, v) -> result[k] = v }
                }
            }
        }
        return result
    }

    /**
     * Fetches remote poster art strictly through Dialbird's public-only guarded OkHttp client,
     * decodes and re-encodes to bounded WebP in app cache, and returns a local read-only
     * TvPosterContentProvider URI so the Android TV launcher never makes remote HTTP requests.
     */
    private fun resolveCachedPosterUri(
        context: Context,
        rawUrl: String?,
        fallback: Uri,
        preResolved: Map<String, Uri> = emptyMap(),
        cacheOnly: Boolean = false,
        preDownloadedBytes: ByteArray? = null,
        preValidatedUrl: String? = null,
    ): Uri {
        val (clean, digestHex) = preCheckPosterSyntaxAndDigest(rawUrl) ?: return fallback
        preResolved[clean]?.let { return it }
        val fileName = "$digestHex.webp"
        val cacheDir = TvPosterContentProvider.posterCacheDir(context)
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val target = File(cacheDir, fileName)
        if (target.isFile && target.length() > 0L) {
            runCatching { target.setLastModified(System.currentTimeMillis()) }
            return TvPosterContentProvider.uriFor(context, fileName)
        }
        if (isNegativeCachedPoster(clean)) return fallback
        if (cacheOnly && preDownloadedBytes == null) return fallback
        val urlStr = preValidatedUrl ?: run {
            val validated = safePosterUri(clean, fallback)
            if (validated == fallback) {
                recordPosterFailure(clean)
                return fallback
            }
            validated.toString()
        }
        val bytes = preDownloadedBytes ?: runCatching {
            val req = Request.Builder()
                .url(urlStr)
                .header("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
                .tag(
                    com.dialbird.app.data.ingest.IptvHttpClient.OriginZonePolicy::class.java,
                    com.dialbird.app.data.ingest.IptvHttpClient.OriginZonePolicy(allowPrivateLan = false),
                )
                .build()
            posterHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val src = resp.body?.source() ?: return@use null
                if (src.request(MAX_POSTER_DOWNLOAD_BYTES + 1L)) return@use null
                src.readByteArray()
            }
        }.getOrNull() ?: run {
            recordPosterFailure(clean)
            return fallback
        }
        if (bytes.isEmpty()) return fallback
        val written = runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching false
            var sample = 1
            while (bounds.outWidth / sample > MAX_POSTER_WIDTH * 2 || bounds.outHeight / sample > MAX_POSTER_HEIGHT * 2) {
                sample *= 2
            }
            val decoded = BitmapFactory.decodeByteArray(
                bytes,
                0,
                bytes.size,
                BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return@runCatching false
            val finalBmp = try {
                if (decoded.width > MAX_POSTER_WIDTH || decoded.height > MAX_POSTER_HEIGHT) {
                    val scale = minOf(
                        MAX_POSTER_WIDTH.toFloat() / decoded.width.toFloat(),
                        MAX_POSTER_HEIGHT.toFloat() / decoded.height.toFloat(),
                    )
                    val w = (decoded.width * scale).toInt().coerceAtLeast(1)
                    val h = (decoded.height * scale).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(decoded, w, h, true).also {
                        if (it !== decoded) decoded.recycle()
                    }
                } else {
                    decoded
                }
            } catch (e: Throwable) {
                decoded.recycle()
                throw e
            }
            val tmp = File(cacheDir, "$fileName.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    val fmt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Bitmap.CompressFormat.WEBP_LOSSY
                    } else {
                        @Suppress("DEPRECATION")
                        Bitmap.CompressFormat.WEBP
                    }
                    if (!finalBmp.compress(fmt, 82, out)) return@runCatching false
                }
                if (tmp.length() <= 0L || tmp.length() > MAX_ENCODED_POSTER_BYTES) {
                    tmp.delete()
                    return@runCatching false
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.delete()
                    return@runCatching false
                }
                prunePosterCacheLru(cacheDir)
                true
            } finally {
                finalBmp.recycle()
                if (tmp.exists()) tmp.delete()
            }
        }.getOrDefault(false)
        return if (written) TvPosterContentProvider.uriFor(context, fileName) else fallback
    }

    private fun prunePosterCacheLru(cacheDir: File) {
        val files = cacheDir.listFiles { f ->
            f.isFile && f.name.endsWith(".webp") && f.name != "fallback_banner.webp"
        }.orEmpty()
        if (files.isEmpty()) return
        val sorted = files.sortedByDescending { it.lastModified() }
        var keptCount = 0
        var keptBytes = 0L
        for (file in sorted) {
            val size = file.length().coerceAtLeast(0L)
            if (keptCount < MAX_CACHED_POSTERS && keptBytes + size <= MAX_POSTER_CACHE_TOTAL_BYTES) {
                keptCount++
                keptBytes += size
            } else {
                runCatching { file.delete() }
            }
        }
    }

    internal fun safePosterUri(
        rawUrl: String?,
        fallback: Uri,
        dnsLookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): Uri {
        val clean = StreamUrlResolver.sanitizePublicLogoUrl(rawUrl)
        if (clean.isEmpty()) return fallback
        val httpUrl = clean.toHttpUrlOrNull() ?: return fallback
        val host = httpUrl.host.trim()
        if (host.isEmpty() || StreamUrlResolver.isPrivateLanHostString(host)) return fallback
        val resolved = runCatching { dnsLookup(host) }.getOrNull()
        if (resolved == null || resolved.isEmpty()) return fallback
        if (resolved.any { StreamUrlResolver.isBlockedSpecialAddress(it) || StreamUrlResolver.isPrivateLanAddress(it) }) {
            return fallback
        }
        val hasSensitiveParam = (0 until httpUrl.querySize).any { idx ->
            httpUrl.queryParameterName(idx).lowercase(Locale.ROOT) in SENSITIVE_QUERY_KEYS
        }
        if (hasSensitiveParam) return fallback
        return runCatching { Uri.parse(clean) }.getOrDefault(fallback)
    }
}
