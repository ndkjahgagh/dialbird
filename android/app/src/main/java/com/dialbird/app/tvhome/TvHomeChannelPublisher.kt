package com.dialbird.app.tvhome

import com.dialbird.app.data.config.runSuspendCatching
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
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.i18n.AndroidLocaleStrings
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexMediaItem
import com.dialbird.app.recording.Recording
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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
    const val HOST_PLEX = "plex"

    private const val PREFS_NAME = "dialbird_prefs"
    private const val PREF_TV_HOME_CHANNEL_ID = "tv_home_channel_id"
    private const val PREF_TV_HOME_LIVE_EXPIRY_MAP = "tv_home_live_expiry_map"
    private const val PREF_WATCH_NEXT_DISMISSED_MAP = "tv_home_watch_next_dismissed_map"
    private const val PREF_PREVIEW_DISMISSED_MAP = "tv_home_preview_dismissed_map"
    private const val PREF_WATCH_NEXT_ID_MAP = "tv_home_watch_next_id_map"
    private const val PREF_PREVIEW_ID_MAP = "tv_home_preview_id_map"
    internal const val MAX_DISMISSED_ENTRIES = 128
    internal const val MAX_PROGRAM_ID_MAP_ENTRIES = 128
    internal const val DISMISSED_RETENTION_MS = 90L * 24L * 60L * 60L * 1000L
    private const val LIVE_EXPIRY_REQUEST_CODE = 31029
    private const val HOME_CHANNEL_PROVIDER_ID = "dialbird_live_home"
    private const val PLEX_WATCH_NEXT_PREFIX = "plex:"
    private val expiryJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    private const val MAX_HOME_PROGRAMS = 20
    private const val MAX_WATCH_NEXT = 12
    private const val WATCH_NEXT_COMPLETE_PERCENT = 95L
    private const val WATCH_NEXT_MIN_POSITION_MS = 15_000L

    private val SENSITIVE_QUERY_KEYS = setOf("token", "password", "pass", "pwd", "username", "user", "key", "auth", "apikey")
    private const val POSTER_FAILURE_TTL_MS = 6L * 60L * 60L * 1000L
    private val failedPosterUrls = ConcurrentHashMap<String, Long>()
    private val syncMutex = Mutex()
    private val publisherScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastHomeHash: String = ""
    @Volatile private var lastWatchNextHash: String = ""
    @Volatile private var lastPlexWatchNextHash: String = ""
    @Volatile private var tvHomeSupportedCache: Boolean? = null
    @Volatile private var lastHomeDisplayName: String = ""

    sealed interface DeepLinkTarget {
        data class Channel(val channelId: String) : DeepLinkTarget
        data class Replay(val replayId: String) : DeepLinkTarget
        data class Recording(val recordingId: String) : DeepLinkTarget
        data class Catchup(val channelId: String, val startEpochSec: Long) : DeepLinkTarget
        data class Plex(val serverMachineId: String, val ratingKey: String) : DeepLinkTarget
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

    fun plexDeepLink(serverMachineId: String, ratingKey: String): Uri =
        Uri.Builder()
            .scheme(DEEP_LINK_SCHEME)
            .authority(HOST_PLEX)
            .appendPath(serverMachineId.trim().ifBlank { "default" })
            .appendPath(ratingKey.trim())
            .build()

    fun parseDeepLink(uri: Uri?): DeepLinkTarget? {
        if (uri == null) return null
        return parseDeepLinkParts(uri.scheme, uri.authority, uri.pathSegments)
    }

    internal fun parseDeepLinkParts(
        scheme: String?,
        authority: String?,
        pathSegments: List<String>,
    ): DeepLinkTarget? {
        if (!scheme.equals(DEEP_LINK_SCHEME, ignoreCase = true)) return null
        val host = authority?.lowercase(Locale.ROOT) ?: return null
        val id = pathSegments.firstOrNull()?.takeIf { it.isNotBlank() }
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
            HOST_PLEX -> {
                val segments = pathSegments.filter { it.isNotBlank() }
                when {
                    segments.size >= 2 -> DeepLinkTarget.Plex(segments[0], segments[1])
                    segments.size == 1 -> DeepLinkTarget.Plex("", segments[0])
                    else -> null
                }
            }
            HOST_HOME -> DeepLinkTarget.Home
            else -> null
        }
    }

    fun invalidateCache() {
        lastHomeHash = ""
        lastWatchNextHash = ""
        lastPlexWatchNextHash = ""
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

    private suspend fun resolveActiveProfile(appContext: Context): UserProfileEntity? {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: UserProfileEntity.DEFAULT_ID
        return runSuspendCatching {
            val db = DialbirdDatabase.getInstance(appContext)
            db.userProfileDao().getById(savedId)
        }.getOrNull()
    }

    private fun resolveExternalRules(
        appContext: Context,
        activeProfile: UserProfileEntity?,
    ): com.dialbird.app.data.config.ParentRules {
        val raw = ParentalControls(appContext).rules()
        val safeProfile = activeProfile ?: UserProfileEntity(
            id = UserProfileEntity.DEFAULT_ID,
            name = "Restricted",
            isKidsProfile = true,
        )
        val effective = ParentalGate.effectiveRules(raw, safeProfile)
        return ParentalGate.forExternalLauncher(effective)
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
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val iptvLiveEnabled = PeriodicSyncWorker.readModuleFlags(prefs).iptvLive
        val preResolvedPosters = if (iptvLiveEnabled) {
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
            preResolvePosterUris(appContext, candidatePosterUrls, fallbackPosterPre)
        } else {
            emptyMap()
        }
        syncMutex.withLock {
            runSuspendCatching {
                ensureActive()
                val currentFlags = PeriodicSyncWorker.readModuleFlags(prefs)
                val resolver = appContext.contentResolver
                if (!currentFlags.iptvLive) {
                    val existingChannelId = findExistingChannelId(resolver)
                    if (existingChannelId != null) {
                        val existingPrograms = queryPreviewProgramsForChannel(resolver, existingChannelId)
                        for ((_, rowIds) in existingPrograms) {
                            for (rowId in rowIds) {
                                safeProviderDelete(resolver, TvContractCompat.buildPreviewProgramUri(rowId))
                            }
                        }
                    }
                    lastHomeHash = ""
                    persistAndScheduleLiveExpiries(appContext, emptyMap())
                    return@runSuspendCatching
                }
                val activeProfile = resolveActiveProfile(appContext)
                val sourceTypes = DialbirdDatabase.getInstance(appContext).playlistSourceDao().getEnabled().associate { it.id to it.sourceType }
                val rules = resolveExternalRules(appContext, activeProfile)
                val channelId = getOrCreateHomeChannelId(appContext) ?: return@runSuspendCatching
                val fallbackPoster = defaultBannerUri(appContext)

                val allById = allEnabledChannels.associateBy { it.channelId }
                val allowedFavorites = favoriteChannels.filter { ch ->
                    val canonical = allById[ch.channelId] ?: ch
                    val pref = channelPrefs[ch.channelId]
                    if (pref?.hidden == true) return@filter false
                    val customGrp = pref?.customGroup ?: ch.bucket.takeIf { it != canonical.bucket }
                    ParentalGate.allowsChannel(canonical, rules, customGrp) &&
                        (activeProfile != null && ProfileController.allowsChannel(canonical, activeProfile, customGrp, sourceTypes[canonical.sourceId]))
                }
                val favoritesById = allowedFavorites.associateBy { it.channelId }
                val allowedLiveGames = ParentalGate.filterLiveGames(liveGames, allById, rules, channelPrefs)
                    .filter { game ->
                        if (activeProfile == null) return@filter false
                        val targetCh = game.primaryChannelId?.let { allById[it] } ?: return@filter false
                        ProfileController.allowsChannel(targetCh, activeProfile, channelPrefs[targetCh.channelId]?.customGroup, sourceTypes[targetCh.sourceId])
                    }

                val dismissedPreviewKeys = readDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP).keys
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
                    if (normalizeDismissalKey(providerId) in dismissedPreviewKeys) continue
                    val baseEndMs = if (game.startTs > 0L) game.startTs * 1000L + 3L * 60L * 60L * 1000L else nowMsSync + 3L * 60L * 60L * 1000L
                    liveExpiries[providerId] = baseEndMs.coerceIn(nowMsSync + 30L * 60_000L, nowMsSync + 4L * 60L * 60_000L)
                    val title = game.shortTitle.ifBlank { game.title }
                    if (title.isBlank()) continue
                    val description = listOfNotNull(
                        AndroidLocaleStrings.leagueDisplayLabel(appContext, game.league, game.leagueLabel).takeIf { it.isNotBlank() },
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
                    if (providerId in desired || normalizeDismissalKey(providerId) in dismissedPreviewKeys) continue
                    val description = channel.bucket.takeIf { it.isNotBlank() }
                        ?.let { AndroidLocaleStrings.bucketDisplayLabel(appContext, it) }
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
                    return@runSuspendCatching
                }

                ensureActive()
                val existing = queryPreviewProgramsForChannel(resolver, channelId)
                val previewIdUpdates = LinkedHashMap<String, String>()
                existing.forEach { (providerId, rowIds) ->
                    rowIds.firstOrNull()?.let { rowId -> previewIdUpdates[rowId.toString()] = providerId }
                }
                var allSucceeded = true
                for ((providerId, rowIds) in existing) {
                    ensureActive()
                    if (providerId !in desired) {
                        for (rowId in rowIds) {
                            if (!safeProviderDelete(resolver, TvContractCompat.buildPreviewProgramUri(rowId))) {
                                allSucceeded = false
                            }
                        }
                    } else if (rowIds.size > 1) {
                        // Clean up duplicate rows created by prior overlapping syncs
                        for (dupId in rowIds.drop(1)) {
                            if (!safeProviderDelete(resolver, TvContractCompat.buildPreviewProgramUri(dupId))) {
                                allSucceeded = false
                            }
                        }
                    }
                }
                for ((providerId, values) in desired) {
                    ensureActive()
                    val existingRowId = existing[providerId]?.firstOrNull()
                    if (existingRowId != null) {
                        if (!safeProviderUpdate(resolver, TvContractCompat.buildPreviewProgramUri(existingRowId), values)) {
                            allSucceeded = false
                        }
                    } else {
                        val insertedId = safeProviderInsertAndParseId(resolver, TvContractCompat.PreviewPrograms.CONTENT_URI, values)
                        if (insertedId == null) {
                            allSucceeded = false
                        } else if (insertedId > 0L) {
                            previewIdUpdates[insertedId.toString()] = providerId
                        }
                    }
                }
                if (previewIdUpdates.isNotEmpty()) {
                    recordProgramIdMappings(appContext, PREF_PREVIEW_ID_MAP, previewIdUpdates)
                }
                if (allSucceeded) {
                    lastHomeHash = contentHash
                } else {
                    lastHomeHash = ""
                }
                persistAndScheduleLiveExpiries(appContext, liveExpiries)
            }
        }
    }

    internal fun computeExpiredProviderIds(
        expiryByProviderId: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ): Set<String> = TvHomeLiveExpiryPolicy.expiredIds(expiryByProviderId, nowMs)

    suspend fun pruneExpiredLivePrograms(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext 0
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!PeriodicSyncWorker.readModuleFlags(prefs).iptvLive) return@withContext 0
        syncMutex.withLock {
            runSuspendCatching {
                val stored = readStoredLiveExpiries(appContext)
                val plan = TvHomeLiveExpiryPolicy.plan(stored, nowMs)
                if (plan.expired.isEmpty()) {
                    // Nothing past due: (re-)arm the alarm for the earliest pending expiry (or cancel
                    // it when the map is empty). This also restores alarms lost across a reboot.
                    scheduleNextExpiryAlarm(appContext, plan.remaining, nowMs)
                    return@runSuspendCatching 0
                }
                val expired = plan.expired
                var deleted = 0
                val channelId = findExistingChannelId(appContext.contentResolver)
                if (channelId != null) {
                    val existing = queryPreviewProgramsForChannel(appContext.contentResolver, channelId)
                    for (providerId in expired) {
                        val rowIds = existing[providerId].orEmpty()
                        for (rowId in rowIds) {
                            if (safeProviderDelete(appContext.contentResolver, TvContractCompat.buildPreviewProgramUri(rowId))) {
                                deleted++
                            }
                        }
                    }
                }
                if (deleted > 0) lastHomeHash = ""
                persistAndScheduleLiveExpiries(appContext, plan.remaining, nowMs)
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

    private fun persistAndScheduleLiveExpiries(
        context: Context,
        expiries: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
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
        scheduleNextExpiryAlarm(context, expiries, nowMs)
    }

    private fun scheduleNextExpiryAlarm(
        context: Context,
        expiries: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, TvHomeLiveExpiryReceiver::class.java).apply {
            action = TvHomeLiveExpiryReceiver.ACTION_PRUNE_EXPIRED_LIVE
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val triggerAt = TvHomeLiveExpiryPolicy.nextTriggerAt(expiries, nowMs)
        if (triggerAt == null) {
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
        val pi = PendingIntent.getBroadcast(context, LIVE_EXPIRY_REQUEST_CODE, intent, piFlags)
        runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC, triggerAt, pi) }
    }

    internal fun isWatchNextItemModuleEnabled(
        itemType: String,
        iptvLiveEnabled: Boolean,
        sportsEnabled: Boolean,
        dvrEnabled: Boolean,
    ): Boolean = when (itemType.trim().lowercase(Locale.ROOT)) {
        "recording", "dvr" -> iptvLiveEnabled && dvrEnabled
        "replay", "vod" -> iptvLiveEnabled && sportsEnabled
        "catchup", "channel", "live" -> iptvLiveEnabled
        "iptv_vod", "offline_vod" -> true
        else -> iptvLiveEnabled
    }

    internal fun selectEligibleWatchNextItems(
        items: List<PlaybackProgressEntity>,
        iptvLiveEnabled: Boolean = true,
        sportsEnabled: Boolean = true,
        dvrEnabled: Boolean = true,
        maxItems: Int = MAX_WATCH_NEXT,
        dismissedAtByKey: Map<String, Long> = emptyMap(),
    ): List<PlaybackProgressEntity> {
        if (maxItems <= 0) return emptyList()
        val seenKeys = HashSet<String>()
        val seenTargets = HashSet<String>()
        val selected = ArrayList<PlaybackProgressEntity>(minOf(items.size, maxItems))
        for (item in items.sortedByDescending { it.updatedAtEpochMs }) {
            val normKey = item.itemKey.trim()
            if (normKey.isEmpty() || item.itemId.isBlank() || item.title.isBlank()) continue
            if (!isWatchNextItemModuleEnabled(item.itemType, iptvLiveEnabled, sportsEnabled, dvrEnabled)) continue
            if (item.positionMs <= 0L) continue
            if (item.durationMs > 0L) {
                val clampedPos = item.positionMs.coerceIn(0L, item.durationMs)
                val pct = (clampedPos * 100L) / item.durationMs
                if (pct >= WATCH_NEXT_COMPLETE_PERCENT) continue
                if (item.durationMs > 60_000L && clampedPos < WATCH_NEXT_MIN_POSITION_MS) continue
            } else if (item.positionMs < WATCH_NEXT_MIN_POSITION_MS) {
                continue
            }
            val lowerKey = normKey.lowercase(Locale.ROOT)
            val targetIdentity = resolveWatchNextTargetKey(item)
            if (isWatchNextItemDismissed(item, targetIdentity, dismissedAtByKey)) continue
            if (!seenKeys.add(lowerKey) || !seenTargets.add(targetIdentity)) continue
            selected.add(item)
            if (selected.size >= maxItems) break
        }
        return selected
    }

    internal fun isPlexEpisodeItem(item: PlexMediaItem): Boolean =
        item.type.equals("episode", ignoreCase = true) || item.grandparentTitle.isNotBlank()

    internal fun selectEligiblePlexWatchNextItems(
        items: List<PlexMediaItem>,
        rules: com.dialbird.app.data.config.ParentRules,
        maxItems: Int = MAX_WATCH_NEXT,
        dismissedAtByKey: Map<String, Long> = emptyMap(),
        serverMachineId: String = "",
        activeProfile: UserProfileEntity? = null,
    ): List<PlexMediaItem> {
        if (maxItems <= 0) return emptyList()
        val seenRatingKeys = HashSet<String>()
        val selected = ArrayList<PlexMediaItem>(minOf(items.size, maxItems))
        for (item in items) {
            if (!ParentalGate.allowsVodCategory(item.librarySectionTitle, rules, contentRating = item.contentRating)) continue
            if (activeProfile != null && !ProfileController.allowsVodCategory(item.librarySectionTitle, activeProfile)) continue
            if (item.isWatched) continue
            val cleanKey = item.ratingKey.trim()
            if (cleanKey.isEmpty() || item.title.isBlank()) continue
            val isEpisode = isPlexEpisodeItem(item)
            if (item.viewOffsetMs <= 0L && !isEpisode) continue
            if (item.durationMs > 0L && item.viewOffsetMs > 0L) {
                val clampedOffset = item.viewOffsetMs.coerceIn(0L, item.durationMs)
                val pct = (clampedOffset * 100L) / item.durationMs
                if (pct >= WATCH_NEXT_COMPLETE_PERCENT) continue
            }
            if (isPlexItemDismissed(cleanKey, serverMachineId, dismissedAtByKey)) continue
            if (!seenRatingKeys.add(cleanKey)) continue
            selected.add(item)
            if (selected.size >= maxItems) break
        }
        return selected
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
            runSuspendCatching {
                ensureActive()
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val flags = PeriodicSyncWorker.readModuleFlags(prefs)
                val iptvLiveEnabled = flags.iptvLive
                val sportsEnabled = flags.sportsEnabled
                val dvrEnabled = flags.dvrEnabled
                val plexEnabled = flags.plexEnabled

                val activeProfile = resolveActiveProfile(appContext)
                val sourceTypes = DialbirdDatabase.getInstance(appContext).playlistSourceDao().getEnabled().associate { it.id to it.sourceType }
                val rules = resolveExternalRules(appContext, activeProfile)
                val resolver = appContext.contentResolver
                val fallbackPoster = defaultBannerUri(appContext)
                val profileProgressItems = progressItems.filter { activeProfile != null && it.profileId == activeProfile.id }
                val byIdForProfile = channelsByIdOverride ?: allEnabledChannels.associateBy { it.channelId }

                val parentSafe = ParentalGate.filterContinueWatching(
                    items = profileProgressItems,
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
                ).filter { item ->
                    val chId = item.channelId?.takeIf { it.isNotBlank() } ?: return@filter true
                    val ch = byIdForProfile[chId] ?: return@filter true
                    activeProfile != null && ProfileController.allowsChannel(ch, activeProfile, channelPrefs[ch.channelId]?.customGroup, sourceTypes[ch.sourceId])
                }
                val dismissedMap = readDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP)
                val eligible = selectEligibleWatchNextItems(
                    items = parentSafe,
                    iptvLiveEnabled = iptvLiveEnabled,
                    sportsEnabled = sportsEnabled,
                    dvrEnabled = dvrEnabled,
                    maxItems = MAX_WATCH_NEXT,
                    dismissedAtByKey = dismissedMap,
                )
                if (dismissedMap.isNotEmpty() && eligible.isNotEmpty()) {
                    val replayedKeys = eligible.flatMap { item ->
                        listOf(
                            normalizeDismissalKey(item.itemKey),
                            normalizeDismissalKey(resolveWatchNextTargetKey(item)),
                        )
                    }.filter { it in dismissedMap }
                    if (replayedKeys.isNotEmpty()) {
                        writeDismissedMap(
                            appContext,
                            PREF_WATCH_NEXT_DISMISSED_MAP,
                            pruneAndMergeDismissedMap(dismissedMap, keysToRemove = replayedKeys),
                        )
                    }
                }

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
                    } else if (item.positionMs > 0L) {
                        val posMs = item.positionMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        builder.setLastPlaybackPositionMillis(posMs)
                    }
                    desired[item.itemKey] = builder.build().toContentValues()
                }

                val contentHash = hashDesiredContent(desired)
                if (contentHash == lastWatchNextHash) return@runSuspendCatching

                ensureActive()
                val existing = queryWatchNextPrograms(resolver)
                val watchNextIdUpdates = LinkedHashMap<String, String>()
                existing.forEach { (providerId, rowIds) ->
                    rowIds.firstOrNull()?.let { rowId -> watchNextIdUpdates[rowId.toString()] = providerId }
                }
                var allSucceeded = true
                for ((providerId, rowIds) in existing) {
                    ensureActive()
                    if (providerId !in desired && !(plexEnabled && providerId.startsWith(PLEX_WATCH_NEXT_PREFIX))) {
                        for (rowId in rowIds) {
                            if (!safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(rowId))) {
                                allSucceeded = false
                            }
                        }
                    } else if (rowIds.size > 1 && !(plexEnabled && providerId.startsWith(PLEX_WATCH_NEXT_PREFIX))) {
                        for (dupId in rowIds.drop(1)) {
                            if (!safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(dupId))) {
                                allSucceeded = false
                            }
                        }
                    }
                }
                for ((providerId, values) in desired) {
                    ensureActive()
                    val existingRowId = existing[providerId]?.firstOrNull()
                    if (existingRowId != null) {
                        if (!safeProviderUpdate(resolver, TvContractCompat.buildWatchNextProgramUri(existingRowId), values)) {
                            allSucceeded = false
                        }
                    } else {
                        val insertedId = safeProviderInsertAndParseId(resolver, TvContractCompat.WatchNextPrograms.CONTENT_URI, values)
                        if (insertedId == null) {
                            allSucceeded = false
                        } else if (insertedId > 0L) {
                            watchNextIdUpdates[insertedId.toString()] = providerId
                        }
                    }
                }
                if (watchNextIdUpdates.isNotEmpty()) {
                    recordProgramIdMappings(appContext, PREF_WATCH_NEXT_ID_MAP, watchNextIdUpdates)
                }
                lastWatchNextHash = if (allSucceeded) contentHash else ""
            }
        }
    }

    private fun clearPlexWatchNextLocked(resolver: ContentResolver) {
        val existing = queryWatchNextPrograms(resolver)
        for ((providerId, rowIds) in existing) {
            if (providerId.startsWith(PLEX_WATCH_NEXT_PREFIX)) {
                for (rowId in rowIds) {
                    safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(rowId))
                }
            }
        }
        lastPlexWatchNextHash = ""
    }

    suspend fun clearPlexWatchNext(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext
        syncMutex.withLock {
            runSuspendCatching {
                clearPlexWatchNextLocked(appContext.contentResolver)
            }
        }
    }

    internal fun isPlexWatchNextSessionAuthorized(
        plexConfig: PlexConfig,
        latestCfg: PlexConfig?,
        hasActiveProfile: Boolean,
        plexModuleEnabled: Boolean,
        rulesRestrictedLockedReplays: Boolean,
    ): Boolean {
        val effectiveToken = plexConfig.effectiveTokenForUser(strict = plexConfig.hasTrackedHomeUsers)
        val latestToken = latestCfg?.effectiveTokenForUser(strict = latestCfg.hasTrackedHomeUsers).orEmpty()
        return hasActiveProfile &&
            plexModuleEnabled &&
            plexConfig.isConfigured &&
            !plexConfig.homeSessionLocked &&
            effectiveToken.isNotBlank() &&
            !rulesRestrictedLockedReplays &&
            latestCfg?.isConfigured == true &&
            !latestCfg.homeSessionLocked &&
            latestCfg.serverMachineId == plexConfig.serverMachineId &&
            latestCfg.activeHomeUserUuid.trim().equals(plexConfig.activeHomeUserUuid.trim(), ignoreCase = true) &&
            latestToken.isNotBlank()
    }

    suspend fun publishPlexWatchNext(
        context: Context,
        items: List<PlexMediaItem>,
        plexConfig: PlexConfig,
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext

        syncMutex.withLock {
            runSuspendCatching {
                ensureActive()
                val resolver = appContext.contentResolver
                val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val plexModuleEnabled = PeriodicSyncWorker.readModuleFlags(prefs).plexEnabled
                val activeProfile = resolveActiveProfile(appContext)
                val rules = resolveExternalRules(appContext, activeProfile)
                val effectiveToken = plexConfig.effectiveTokenForUser(strict = plexConfig.hasTrackedHomeUsers)
                val latestCfg = runCatching { CredentialStore.getInstance(appContext).getPlexConfig() }.getOrNull()
                val samePlexSession = isPlexWatchNextSessionAuthorized(
                    plexConfig = plexConfig,
                    latestCfg = latestCfg,
                    hasActiveProfile = activeProfile != null,
                    plexModuleEnabled = plexModuleEnabled,
                    rulesRestrictedLockedReplays = rules.restricted && rules.lockReplays,
                )
                if (!samePlexSession) {
                    clearPlexWatchNextLocked(resolver)
                    return@runSuspendCatching
                }

                val plexBase = plexConfig.lanBaseUrls.firstOrNull()
                    ?: plexConfig.tailscaleBaseUrls.firstOrNull()
                    ?: plexConfig.wanBaseUrls.firstOrNull()
                    ?: ""
                LanArtworkOriginPolicy.updateFromPlexConfig(plexConfig)
                if (plexBase.isNotBlank() && effectiveToken.isNotBlank()) {
                    IptvHttpClient.setPlexArtworkAuth(plexBase, effectiveToken)
                }

                val serverId = plexConfig.serverMachineId.ifBlank { "default" }
                val dismissedWatchNext = readDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP)
                val stillEligible = selectEligiblePlexWatchNextItems(
                    items = items,
                    rules = rules,
                    maxItems = MAX_WATCH_NEXT,
                    dismissedAtByKey = dismissedWatchNext,
                    serverMachineId = serverId,
                    activeProfile = activeProfile,
                )

                val fallbackPoster = defaultBannerUri(appContext)
                val artworkUrls = if (plexBase.isNotBlank()) {
                    stillEligible.mapNotNull { item ->
                        val rawThumb = item.thumb.ifBlank { item.grandparentThumb }.ifBlank { item.art }
                        if (rawThumb.isBlank()) null else PlexClient.buildImageUrl(plexBase, rawThumb, token = "")
                    }
                } else {
                    emptyList()
                }
                val preResolvedPosters = if (artworkUrls.isNotEmpty()) {
                    preResolvePosterUris(appContext, artworkUrls, fallbackPoster)
                } else {
                    emptyMap()
                }
                val baseTimeMs = System.currentTimeMillis()
                val desired = LinkedHashMap<String, ContentValues>()
                stillEligible.forEachIndexed { idx, item ->
                    val providerId = "$PLEX_WATCH_NEXT_PREFIX$serverId:${item.ratingKey}"
                    val isEpisode = isPlexEpisodeItem(item)
                    val programType = if (isEpisode) {
                        TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE
                    } else {
                        TvContractCompat.PreviewPrograms.TYPE_MOVIE
                    }
                    val title = if (isEpisode && item.grandparentTitle.isNotBlank()) {
                        val epCode = if (item.parentIndex != null && item.index != null) {
                            "S${item.parentIndex}E${item.index} · "
                        } else {
                            ""
                        }
                        "${item.grandparentTitle}: $epCode${item.title}"
                    } else {
                        item.title
                    }
                    val rawThumb = item.thumb.ifBlank { item.grandparentThumb }.ifBlank { item.art }
                    val redactedPosterUrl = if (plexBase.isNotBlank() && rawThumb.isNotBlank()) {
                        PlexClient.buildImageUrl(plexBase, rawThumb, token = "")
                    } else {
                        null
                    }
                    val posterUri = resolveCachedPosterUri(
                        context = appContext,
                        rawUrl = redactedPosterUrl,
                        fallback = fallbackPoster,
                        preResolved = preResolvedPosters,
                        cacheOnly = true,
                    )
                    val watchNextType = if (item.viewOffsetMs > 0L) {
                        TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
                    } else {
                        TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
                    }
                    val builder = WatchNextProgram.Builder()
                        .setType(programType)
                        .setWatchNextType(watchNextType)
                        .setLastEngagementTimeUtcMillis((baseTimeMs - idx * 1_000L).coerceAtLeast(1L))
                        .setTitle(title)
                        .setDescription(item.summary.ifBlank { item.librarySectionTitle })
                        .setPosterArtUri(posterUri)
                        .setPosterArtAspectRatio(TvContractCompat.PreviewPrograms.ASPECT_RATIO_16_9)
                        .setIntentUri(plexDeepLink(serverId, item.ratingKey))
                        .setInternalProviderId(providerId)

                    if (item.durationMs > 0L) {
                        val durMs = item.durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        builder.setDurationMillis(durMs)
                        if (item.viewOffsetMs > 0L) {
                            val posMs = item.viewOffsetMs.coerceIn(0L, item.durationMs).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            builder.setLastPlaybackPositionMillis(posMs)
                        }
                    } else if (item.viewOffsetMs > 0L) {
                        val posMs = item.viewOffsetMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        builder.setLastPlaybackPositionMillis(posMs)
                    }
                    desired[providerId] = builder.build().toContentValues()
                }

                val scopedHash = "${hashDesiredContent(desired)}|${plexConfig.activeHomeUserUuid.trim()}|${activeProfile?.id.orEmpty()}"
                if (scopedHash == lastPlexWatchNextHash) return@runSuspendCatching

                ensureActive()
                val existing = queryWatchNextPrograms(resolver)
                val watchNextIdUpdates = LinkedHashMap<String, String>()
                existing.forEach { (providerId, rowIds) ->
                    rowIds.firstOrNull()?.let { rowId -> watchNextIdUpdates[rowId.toString()] = providerId }
                }
                var allSucceeded = true
                for ((providerId, rowIds) in existing) {
                    ensureActive()
                    if (!providerId.startsWith(PLEX_WATCH_NEXT_PREFIX)) continue
                    if (providerId !in desired) {
                        for (rowId in rowIds) {
                            if (!safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(rowId))) {
                                allSucceeded = false
                            }
                        }
                    } else if (rowIds.size > 1) {
                        for (dupId in rowIds.drop(1)) {
                            if (!safeProviderDelete(resolver, TvContractCompat.buildWatchNextProgramUri(dupId))) {
                                allSucceeded = false
                            }
                        }
                    }
                }
                for ((providerId, values) in desired) {
                    ensureActive()
                    val existingRowId = existing[providerId]?.firstOrNull()
                    if (existingRowId != null) {
                        if (!safeProviderUpdate(resolver, TvContractCompat.buildWatchNextProgramUri(existingRowId), values)) {
                            allSucceeded = false
                        }
                    } else {
                        val insertedId = safeProviderInsertAndParseId(resolver, TvContractCompat.WatchNextPrograms.CONTENT_URI, values)
                        if (insertedId == null) {
                            allSucceeded = false
                        } else if (insertedId > 0L) {
                            watchNextIdUpdates[insertedId.toString()] = providerId
                        }
                    }
                }
                if (watchNextIdUpdates.isNotEmpty()) {
                    recordProgramIdMappings(appContext, PREF_WATCH_NEXT_ID_MAP, watchNextIdUpdates)
                }
                lastPlexWatchNextHash = if (allSucceeded) scopedHash else ""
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

    private fun resolveWatchNextTargetKey(item: PlaybackProgressEntity): String {
        val type = item.itemType.lowercase(Locale.ROOT)
        return when (type) {
            "recording", "dvr" -> "recording:${item.itemId}"
            "replay", "vod" -> "replay:${item.itemId}"
            "catchup" -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() }
                val startSec = item.itemId.substringAfterLast(':').toLongOrNull()
                if (chId != null && startSec != null && startSec > 0L) {
                    "catchup:$chId:$startSec"
                } else if (chId != null) {
                    "channel:$chId"
                } else {
                    "replay:${item.itemId}"
                }
            }
            "channel", "live" -> {
                val targetId = item.channelId?.takeIf { it.isNotBlank() } ?: item.itemId
                "channel:$targetId"
            }
            else -> {
                val chId = item.channelId?.takeIf { it.isNotBlank() }
                if (chId != null) "channel:$chId" else "replay:${item.itemId}"
            }
        }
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

    private fun safeProviderInsertAndParseId(resolver: ContentResolver, uri: Uri, values: ContentValues): Long? =
        runCatching {
            val inserted = resolver.insert(uri, values) ?: return@runCatching null
            ContentUris.parseId(inserted)
        }.getOrNull()

    private fun safeProviderUpdate(resolver: ContentResolver, uri: Uri, values: ContentValues): Boolean =
        runCatching { resolver.update(uri, values, null, null) >= 0 }.getOrDefault(false)

    private fun safeProviderDelete(resolver: ContentResolver, uri: Uri): Boolean =
        runCatching { resolver.delete(uri, null, null) >= 0 }.getOrDefault(false)

    internal fun normalizeDismissalKey(key: String?): String =
        key?.trim()?.lowercase(Locale.ROOT).orEmpty()

    internal fun pruneAndMergeDismissedMap(
        existing: Map<String, Long>,
        keysToAdd: Collection<String> = emptyList(),
        keysToRemove: Collection<String> = emptyList(),
        dismissedAtMs: Long = System.currentTimeMillis(),
        maxEntries: Int = MAX_DISMISSED_ENTRIES,
        maxAgeMs: Long = DISMISSED_RETENTION_MS,
        nowMs: Long = dismissedAtMs,
    ): Map<String, Long> {
        if (maxEntries <= 0) return emptyMap()
        val removeSet = keysToRemove.mapNotNullTo(HashSet()) { k -> normalizeDismissalKey(k).takeIf { it.isNotEmpty() } }
        val merged = LinkedHashMap<String, Long>()
        for ((rawKey, ts) in existing) {
            val k = normalizeDismissalKey(rawKey)
            if (k.isEmpty() || k in removeSet) continue
            if (ts <= 0L) continue
            if (ts != Long.MAX_VALUE && maxAgeMs > 0L && nowMs - ts > maxAgeMs) continue
            val prev = merged[k]
            if (prev == null || ts > prev) {
                merged[k] = ts
            }
        }
        for (rawKey in keysToAdd) {
            val k = normalizeDismissalKey(rawKey)
            if (k.isEmpty() || k in removeSet) continue
            val prev = merged[k]
            if (prev == null || dismissedAtMs >= prev) {
                merged[k] = dismissedAtMs
            }
        }
        if (merged.size <= maxEntries) return merged
        return merged.entries
            .sortedByDescending { it.value }
            .take(maxEntries)
            .associateTo(LinkedHashMap(maxEntries)) { it.key to it.value }
    }

    internal fun pruneProgramIdMap(
        existing: Map<String, String>,
        updates: Map<String, String> = emptyMap(),
        maxEntries: Int = MAX_PROGRAM_ID_MAP_ENTRIES,
    ): Map<String, String> {
        if (maxEntries <= 0) return emptyMap()
        val merged = LinkedHashMap<String, String>()
        for ((k, v) in existing) {
            val ck = k.trim()
            val cv = v.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) merged[ck] = cv
        }
        for ((k, v) in updates) {
            val ck = k.trim()
            val cv = v.trim()
            if (ck.isNotEmpty() && cv.isNotEmpty()) {
                // Re-insert so updated mappings move to the most-recent tail.
                merged.remove(ck)
                merged[ck] = cv
            }
        }
        if (merged.size <= maxEntries) return merged
        val dropCount = merged.size - maxEntries
        val iter = merged.entries.iterator()
        repeat(dropCount) {
            if (iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        return merged
    }

    internal fun resolveProviderIdFromIntentUri(uri: Uri?): String? {
        val target = parseDeepLink(uri) ?: return null
        return resolveProviderIdFromDeepLinkTarget(target)
    }

    internal fun resolveProviderIdFromDeepLinkTarget(target: DeepLinkTarget): String? = when (target) {
        is DeepLinkTarget.Channel -> "channel:${target.channelId}"
        is DeepLinkTarget.Replay -> "replay:${target.replayId}"
        is DeepLinkTarget.Recording -> "recording:${target.recordingId}"
        is DeepLinkTarget.Catchup -> "catchup:${target.channelId}:${target.startEpochSec}"
        is DeepLinkTarget.Plex -> {
            val srv = target.serverMachineId.ifBlank { "default" }
            "$PLEX_WATCH_NEXT_PREFIX$srv:${target.ratingKey}"
        }
        DeepLinkTarget.Home -> null
    }

    internal fun isWatchNextItemDismissed(
        item: PlaybackProgressEntity,
        targetIdentity: String,
        dismissedAtByKey: Map<String, Long>,
    ): Boolean {
        if (dismissedAtByKey.isEmpty()) return false
        val keyNorm = normalizeDismissalKey(item.itemKey)
        val targetNorm = normalizeDismissalKey(targetIdentity)
        val dismissedAt = maxOf(
            dismissedAtByKey[keyNorm] ?: Long.MIN_VALUE,
            dismissedAtByKey[targetNorm] ?: Long.MIN_VALUE,
        )
        if (dismissedAt == Long.MIN_VALUE) return false
        return item.updatedAtEpochMs <= dismissedAt
    }

    internal fun isPlexItemDismissed(
        ratingKey: String,
        serverMachineId: String,
        dismissedAtByKey: Map<String, Long>,
    ): Boolean {
        if (dismissedAtByKey.isEmpty()) return false
        val cleanKey = normalizeDismissalKey(ratingKey)
        if (cleanKey.isEmpty()) return false
        if (cleanKey in dismissedAtByKey) return true
        val cleanServer = normalizeDismissalKey(serverMachineId)
        if (cleanServer.isNotEmpty() && "$PLEX_WATCH_NEXT_PREFIX$cleanServer:$cleanKey" in dismissedAtByKey) {
            return true
        }
        val suffix = ":$cleanKey"
        return if (cleanServer.isEmpty()) {
            dismissedAtByKey.keys.any { it.startsWith(PLEX_WATCH_NEXT_PREFIX) && it.endsWith(suffix) }
        } else {
            false
        }
    }

    internal fun matchingDismissalKeysForPlaybackId(
        playedId: String,
        existingKeys: Set<String>,
    ): Set<String> {
        val normId = normalizeDismissalKey(playedId)
        if (normId.isEmpty() || existingKeys.isEmpty()) return emptySet()
        val exactCandidates = setOf(
            normId,
            "channel:$normId",
            "replay:$normId",
            "recording:$normId",
            "dvr:$normId",
            "catchup:$normId",
            "live:$normId",
            "vod:$normId",
            "ch:$normId",
            "game:$normId",
        )
        val catchupPrefix = "catchup:$normId:"
        val plexSuffix = ":$normId"
        return existingKeys.filterTo(HashSet()) { k ->
            k in exactCandidates ||
                k.startsWith(catchupPrefix) ||
                (k.startsWith(PLEX_WATCH_NEXT_PREFIX) && k.endsWith(plexSuffix))
        }
    }

    private fun readDismissedMap(context: Context, prefKey: String): Map<String, Long> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(prefKey, null)
            ?.takeIf { it.isNotBlank() }
            ?: return emptyMap()
        val parsed = runCatching { expiryJson.decodeFromString<Map<String, Long>>(raw) }.getOrDefault(emptyMap())
        return pruneAndMergeDismissedMap(parsed)
    }

    private fun writeDismissedMap(context: Context, prefKey: String, map: Map<String, Long>) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (map.isEmpty()) {
            prefs.edit().remove(prefKey).apply()
        } else {
            val encoded = expiryJson.encodeToString(
                kotlinx.serialization.builtins.MapSerializer(
                    kotlinx.serialization.serializer<String>(),
                    kotlinx.serialization.serializer<Long>(),
                ),
                map,
            )
            prefs.edit().putString(prefKey, encoded).apply()
        }
    }

    private fun readProgramIdMap(context: Context, prefKey: String): Map<String, String> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(prefKey, null)
            ?.takeIf { it.isNotBlank() }
            ?: return emptyMap()
        return runCatching { expiryJson.decodeFromString<Map<String, String>>(raw) }.getOrDefault(emptyMap())
    }

    private fun recordProgramIdMappings(context: Context, prefKey: String, updates: Map<String, String>) {
        if (updates.isEmpty()) return
        val existing = readProgramIdMap(context, prefKey)
        val pruned = pruneProgramIdMap(existing, updates)
        if (pruned == existing) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encoded = expiryJson.encodeToString(
            kotlinx.serialization.builtins.MapSerializer(
                kotlinx.serialization.serializer<String>(),
                kotlinx.serialization.serializer<String>(),
            ),
            pruned,
        )
        prefs.edit().putString(prefKey, encoded).apply()
    }

    private data class QueriedProgramRow(
        val providerId: String?,
        val browsable: Int?,
    )

    private fun queryProgramRowInfo(
        resolver: ContentResolver,
        programUri: Uri,
        isWatchNext: Boolean,
    ): QueriedProgramRow? = runCatching {
        val idCol = if (isWatchNext) {
            TvContractCompat.WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID
        } else {
            TvContractCompat.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID
        }
        val intentCol = if (isWatchNext) {
            TvContractCompat.WatchNextPrograms.COLUMN_INTENT_URI
        } else {
            TvContractCompat.PreviewPrograms.COLUMN_INTENT_URI
        }
        val browsableCol = if (isWatchNext) {
            TvContractCompat.WatchNextPrograms.COLUMN_BROWSABLE
        } else {
            TvContractCompat.PreviewPrograms.COLUMN_BROWSABLE
        }
        resolver.query(programUri, arrayOf(idCol, intentCol, browsableCol), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@runCatching null
            val browsable = if (cursor.isNull(2)) null else cursor.getInt(2)
            val providerId = if (cursor.isNull(0)) "" else cursor.getString(0).orEmpty().trim()
            val resolvedId = if (providerId.isNotEmpty()) {
                providerId
            } else {
                val intentUriStr = if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty().trim()
                if (intentUriStr.isNotEmpty()) {
                    resolveProviderIdFromIntentUri(Uri.parse(intentUriStr))
                } else {
                    null
                }
            }
            QueriedProgramRow(providerId = resolvedId, browsable = browsable)
        }
    }.getOrNull()

    suspend fun handleWatchNextBrowsableDisabled(
        context: Context,
        programId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        if (programId <= 0L) return@withContext
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext
        syncMutex.withLock {
            runCatching {
                val resolver = appContext.contentResolver
                val programUri = TvContractCompat.buildWatchNextProgramUri(programId)
                val rowInfo = queryProgramRowInfo(resolver, programUri, isWatchNext = true)
                if (rowInfo?.browsable != null && rowInfo.browsable != 0) {
                    return@runCatching
                }
                val providerId = rowInfo?.providerId
                    ?: readProgramIdMap(appContext, PREF_WATCH_NEXT_ID_MAP)[programId.toString()]
                if (!providerId.isNullOrBlank()) {
                    val existing = readDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP)
                    val updated = pruneAndMergeDismissedMap(
                        existing = existing,
                        keysToAdd = listOf(providerId),
                        dismissedAtMs = nowMs,
                    )
                    writeDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP, updated)
                }
                safeProviderDelete(resolver, programUri)
                lastWatchNextHash = ""
                lastPlexWatchNextHash = ""
            }
        }
    }

    suspend fun handlePreviewProgramBrowsableDisabled(
        context: Context,
        programId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        if (programId <= 0L) return@withContext
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext
        syncMutex.withLock {
            runCatching {
                val resolver = appContext.contentResolver
                val programUri = TvContractCompat.buildPreviewProgramUri(programId)
                val rowInfo = queryProgramRowInfo(resolver, programUri, isWatchNext = false)
                if (rowInfo?.browsable != null && rowInfo.browsable != 0) {
                    return@runCatching
                }
                val providerId = rowInfo?.providerId
                    ?: readProgramIdMap(appContext, PREF_PREVIEW_ID_MAP)[programId.toString()]
                if (!providerId.isNullOrBlank()) {
                    val existing = readDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP)
                    val updated = pruneAndMergeDismissedMap(
                        existing = existing,
                        keysToAdd = listOf(providerId),
                        dismissedAtMs = nowMs,
                    )
                    writeDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP, updated)
                }
                safeProviderDelete(resolver, programUri)
                lastHomeHash = ""
            }
        }
    }

    suspend fun handlePreviewProgramAddedToWatchNext(
        context: Context,
        previewProgramId: Long,
        watchNextProgramId: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext
        syncMutex.withLock {
            runCatching {
                val resolver = appContext.contentResolver
                val watchNextProviderId = if (watchNextProgramId > 0L) {
                    queryProgramRowInfo(
                        resolver,
                        TvContractCompat.buildWatchNextProgramUri(watchNextProgramId),
                        isWatchNext = true,
                    )?.providerId ?: readProgramIdMap(appContext, PREF_WATCH_NEXT_ID_MAP)[watchNextProgramId.toString()]
                } else {
                    null
                }
                val previewProviderId = if (previewProgramId > 0L) {
                    queryProgramRowInfo(
                        resolver,
                        TvContractCompat.buildPreviewProgramUri(previewProgramId),
                        isWatchNext = false,
                    )?.providerId ?: readProgramIdMap(appContext, PREF_PREVIEW_ID_MAP)[previewProgramId.toString()]
                } else {
                    null
                }
                val resolvedId = watchNextProviderId ?: previewProviderId ?: return@runCatching
                if (watchNextProgramId > 0L) {
                    recordProgramIdMappings(
                        appContext,
                        PREF_WATCH_NEXT_ID_MAP,
                        mapOf(watchNextProgramId.toString() to resolvedId),
                    )
                }
                val normId = normalizeDismissalKey(resolvedId)
                val channelId = if (normId.startsWith("ch:")) normId.removePrefix("ch:") else normId
                val wnDismissed = readDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP)
                val wnMatches = matchingDismissalKeysForPlaybackId(channelId, wnDismissed.keys) + normId
                if (wnMatches.any { it in wnDismissed }) {
                    writeDismissedMap(
                        appContext,
                        PREF_WATCH_NEXT_DISMISSED_MAP,
                        pruneAndMergeDismissedMap(wnDismissed, keysToRemove = wnMatches, nowMs = nowMs),
                    )
                    lastWatchNextHash = ""
                    lastPlexWatchNextHash = ""
                }
                val pvDismissed = readDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP)
                val pvMatches = matchingDismissalKeysForPlaybackId(channelId, pvDismissed.keys) + normId
                if (pvMatches.any { it in pvDismissed }) {
                    writeDismissedMap(
                        appContext,
                        PREF_PREVIEW_DISMISSED_MAP,
                        pruneAndMergeDismissedMap(pvDismissed, keysToRemove = pvMatches, nowMs = nowMs),
                    )
                    lastHomeHash = ""
                }
            }
        }
    }

    /**
     * Automatically clears any prior Watch Next or Preview dismissal for [playedId] when the user
     * plays that item again.
     */
    fun unDismissItemOnPlayback(context: Context, playedId: String) {
        if (playedId.isBlank()) return
        val appContext = context.applicationContext ?: context
        if (!isTvHomeSupported(appContext)) return
        publisherScope.launch {
            syncMutex.withLock {
                runCatching {
                    val wnDismissed = readDismissedMap(appContext, PREF_WATCH_NEXT_DISMISSED_MAP)
                    val wnMatches = matchingDismissalKeysForPlaybackId(playedId, wnDismissed.keys)
                    if (wnMatches.isNotEmpty()) {
                        writeDismissedMap(
                            appContext,
                            PREF_WATCH_NEXT_DISMISSED_MAP,
                            pruneAndMergeDismissedMap(wnDismissed, keysToRemove = wnMatches),
                        )
                        lastWatchNextHash = ""
                        lastPlexWatchNextHash = ""
                    }
                    val pvDismissed = readDismissedMap(appContext, PREF_PREVIEW_DISMISSED_MAP)
                    val pvMatches = matchingDismissalKeysForPlaybackId(playedId, pvDismissed.keys)
                    if (pvMatches.isNotEmpty()) {
                        writeDismissedMap(
                            appContext,
                            PREF_PREVIEW_DISMISSED_MAP,
                            pruneAndMergeDismissedMap(pvDismissed, keysToRemove = pvMatches),
                        )
                        lastHomeHash = ""
                    }
                }
            }
        }
    }

    private fun findExistingChannelId(resolver: ContentResolver): Long? {
        val projection = arrayOf(
            TvContractCompat.Channels._ID,
            TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID,
        )
        return runCatching {
            resolver.query(TvContractCompat.Channels.CONTENT_URI, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.isNull(0)) continue
                    val id = cursor.getLong(0)
                    val providerId = if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty()
                    if (providerId == HOME_CHANNEL_PROVIDER_ID) return@runCatching id
                }
            }
            null
        }.getOrNull()
    }

    private fun channelExists(resolver: ContentResolver, channelId: Long): Boolean =
        runCatching {
            resolver.query(
                TvContractCompat.buildChannelUri(channelId),
                arrayOf(TvContractCompat.Channels._ID),
                null,
                null,
                null,
            )?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)

    private fun queryPreviewProgramsForChannel(resolver: ContentResolver, channelId: Long): Map<String, List<Long>> {
        val result = LinkedHashMap<String, MutableList<Long>>()
        val projection = arrayOf(
            TvContractCompat.PreviewPrograms._ID,
            TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID,
            TvContractCompat.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID,
        )
        runCatching {
            resolver.query(TvContractCompat.PreviewPrograms.CONTENT_URI, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.isNull(0) || cursor.isNull(1)) continue
                    val rowId = cursor.getLong(0)
                    val rowChannelId = cursor.getLong(1)
                    val providerId = if (cursor.isNull(2)) "" else cursor.getString(2).orEmpty()
                    if (rowChannelId == channelId && providerId.isNotBlank()) {
                        result.getOrPut(providerId) { ArrayList(1) }.add(rowId)
                    }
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
        runCatching {
            resolver.query(TvContractCompat.WatchNextPrograms.CONTENT_URI, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (cursor.isNull(0)) continue
                    val rowId = cursor.getLong(0)
                    val providerId = if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty()
                    if (providerId.isNotBlank()) {
                        result.getOrPut(providerId) { ArrayList(1) }.add(rowId)
                    }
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
            .addNetworkInterceptor { chain ->
                val req = chain.request()
                if (!req.header("X-Plex-Token").isNullOrBlank()) {
                    val trusted = IptvHttpClient.resolvePlexArtworkToken(req.url.toString()) != null &&
                        (req.url.isHttps || !StreamUrlResolver.isStrictHttpsCredentialsEnabled())
                    if (!trusted) {
                        throw IOException("Blocked unauthorized cross-origin Plex artwork token")
                    }
                }
                chain.proceed(req)
            }
            // LAN-pinned poster requests (tagged with a LanArtworkOriginPolicy.Pin) may only touch a
            // private-LAN socket on their own configured source origin; untagged requests are unaffected.
            .addNetworkInterceptor(LanArtworkOriginPolicy.hopGuardNetworkInterceptor())
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    // Per-install HMAC key for poster file names. Lives in its own app-private prefs file;
    // sharedprefs are excluded from cloud backup and device transfer (data_extraction_rules.xml,
    // allowBackup=false), so the key never leaves this install.
    private const val POSTER_SECRET_PREFS_NAME = "dialbird_tvhome_private"
    private const val PREF_POSTER_NAME_SECRET = "tv_poster_name_hmac_key"
    @Volatile private var posterNameSecret: ByteArray? = null
    private val posterSecretLock = Any()
    private val posterDiskLock = Any()

    /**
     * Ensures the per-install poster naming key exists. When it is created (first run after upgrading
     * from unsalted sha256 poster names, or after the key was lost) every cached poster is purged,
     * so stale guessable names stop resolving, and the home-row hash is reset so the next sync
     * republishes all preview programs with new provider URIs. Safe to call repeatedly.
     */
    internal fun ensurePosterNamingMigrated(context: Context): Boolean {
        val appContext = context.applicationContext
        if (posterNameSecret != null) return false
        val hadKey = TvPosterFileNaming.decodeSecret(
            appContext.getSharedPreferences(POSTER_SECRET_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_POSTER_NAME_SECRET, null),
        ) != null
        return posterNamingSecret(appContext) != null && !hadKey
    }

    /**
     * Returns the channel IDs of `ch:<channelId>` preview programs currently published on
     * Dialbird's Android TV Home channel so background receivers can fetch only those rows via
     * targeted `getByIds` queries instead of loading the entire channel catalog.
     */
    internal fun queryPublishedChannelIds(context: Context): Set<String> {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return emptySet()
        return runCatching {
            val resolver = appContext.contentResolver
            val channelId = findExistingChannelId(resolver) ?: return@runCatching emptySet()
            queryPreviewProgramsForChannel(resolver, channelId).keys
                .asSequence()
                .filter { it.startsWith("ch:") }
                .map { it.removePrefix("ch:") }
                .filter { it.isNotBlank() }
                .toSet()
        }.getOrDefault(emptySet())
    }

    /**
     * Re-points the poster art of already-published channel cards (`ch:<channelId>`) at freshly
     * keyed poster files. Used after [ensurePosterNamingMigrated] generated a new key from a
     * background broadcast, so the home row does not keep stale URIs (served as the fallback
     * banner) until the UI next syncs. Live event cards keep their URI until the next full sync.
     */
    suspend fun refreshPublishedPosterArt(
        context: Context,
        allEnabledChannels: List<ChannelEntity>,
    ): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isTvHomeSupported(appContext)) return@withContext 0
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!PeriodicSyncWorker.readModuleFlags(prefs).iptvLive) return@withContext 0
        runSuspendCatching {
            val resolver = appContext.contentResolver
            val channelId = findExistingChannelId(resolver) ?: return@runSuspendCatching 0
            val byId = allEnabledChannels.associateBy { it.channelId }
            val logoByProviderId = queryPreviewProgramsForChannel(resolver, channelId).keys
                .filter { it.startsWith("ch:") }
                .associateWith { byId[it.removePrefix("ch:")]?.logoUrl }
            if (logoByProviderId.isEmpty()) return@runSuspendCatching 0
            val fallback = defaultBannerUri(appContext)
            val preResolved = preResolvePosterUris(appContext, logoByProviderId.values.toList(), fallback)
            syncMutex.withLock {
                var updated = 0
                val existing = queryPreviewProgramsForChannel(resolver, channelId)
                for ((providerId, logoUrl) in logoByProviderId) {
                    ensureActive()
                    val rowId = existing[providerId]?.firstOrNull() ?: continue
                    val posterUri = resolveCachedPosterUri(
                        context = appContext,
                        rawUrl = logoUrl,
                        fallback = fallback,
                        preResolved = preResolved,
                        cacheOnly = true,
                    )
                    val values = ContentValues().apply {
                        put(TvContractCompat.PreviewPrograms.COLUMN_POSTER_ART_URI, posterUri.toString())
                    }
                    if (safeProviderUpdate(resolver, TvContractCompat.buildPreviewProgramUri(rowId), values)) {
                        updated++
                    }
                }
                lastHomeHash = ""
                updated
            }
        }.getOrDefault(0)
    }

    private fun posterNamingSecret(context: Context): ByteArray? {
        posterNameSecret?.let { return it }
        return synchronized(posterSecretLock) {
            posterNameSecret?.let { return@synchronized it }
            val prefs = context.getSharedPreferences(POSTER_SECRET_PREFS_NAME, Context.MODE_PRIVATE)
            TvPosterFileNaming.decodeSecret(prefs.getString(PREF_POSTER_NAME_SECRET, null))?.let { stored ->
                posterNameSecret = stored
                return@synchronized stored
            }
            val fresh = TvPosterFileNaming.newSecret()
            // Purge before persisting the key: if the purge is interrupted, the key is still absent
            // and the purge is retried on the next call.
            purgeCachedPosterFiles(context)
            if (!prefs.edit().putString(PREF_POSTER_NAME_SECRET, TvPosterFileNaming.encodeSecret(fresh)).commit()) {
                return@synchronized null
            }
            posterNameSecret = fresh
            lastHomeHash = ""
            fresh
        }
    }

    private fun purgeCachedPosterFiles(context: Context) {
        val cacheDir = TvPosterContentProvider.posterCacheDir(context)
        val names = cacheDir.list()?.toList().orEmpty()
        for (name in TvPosterFileNaming.namesToPurgeOnRekey(names)) {
            val f = File(cacheDir, name)
            if (f.isFile) runCatching { f.delete() }
        }
    }

    /**
     * An admitted poster URL: the sanitized URL, its keyed poster file name (`<hmac-hex>.webp`) and,
     * for artwork served by a configured private-LAN source (e.g. a LAN Dispatcharr's
     * `/api/channels/logos/<id>/cache/`), the source origin the download is pinned to.
     */
    private data class PosterCandidate(
        val clean: String,
        val fileName: String,
        val lanPin: LanArtworkOriginPolicy.Pin?,
    )

    /**
     * Pure admission decision for a poster URL. Returns the sanitized URL plus the LAN origin pin when
     * the artwork lives on a configured private-LAN source origin (host + port key, see
     * [LanArtworkOriginPolicy.pinnedLanOriginFor]); public artwork is returned with a `null` pin.
     * Any other private-LAN URL, credential-bearing URL or URL with a [SENSITIVE_QUERY_KEYS] query key
     * is rejected (`null`).
     *
     * The LAN registry ([LanArtworkOriginPolicy.configuredLanOrigins]) is hydrated from the configured
     * source secrets. In a cold background process (e.g. the TV-home broadcast receiver running before
     * secrets are loaded) it can be empty: LAN logos are then rejected here and the card falls back to
     * the default poster until the next sync with hydrated secrets. That is intentional (fail closed).
     */
    internal fun posterUrlAdmission(
        rawUrl: String?,
        configured: Set<LanArtworkOriginPolicy.Pin>,
    ): Pair<String, LanArtworkOriginPolicy.Pin?>? {
        val trimmed = rawUrl?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val rawParsed = trimmed.toHttpUrlOrNull()
        val lanPin = rawParsed
            ?.takeIf { StreamUrlResolver.isPrivateLanHostString(it.host) }
            ?.let { LanArtworkOriginPolicy.pinnedLanOriginFor(it.host, it.port, configured) }
        val clean = if (lanPin != null) {
            StreamUrlResolver.sanitizeSourceScopedLogoUrl(trimmed, lanPin)
        } else {
            StreamUrlResolver.sanitizePublicLogoUrl(trimmed)
        }
        if (clean.isEmpty()) return null
        val httpUrl = clean.toHttpUrlOrNull() ?: return null
        val host = httpUrl.host.trim()
        if (host.isEmpty()) return null
        if (lanPin == null) {
            if (StreamUrlResolver.isPrivateLanHostString(host)) return null
        } else if (LanArtworkOriginPolicy.pinOf(host, httpUrl.port) != lanPin) {
            return null
        }
        val hasSensitiveParam = (0 until httpUrl.querySize).any { idx ->
            httpUrl.queryParameterName(idx).lowercase(Locale.ROOT) in SENSITIVE_QUERY_KEYS
        }
        if (hasSensitiveParam) return null
        return clean to lanPin
    }

    private fun preCheckPosterSyntaxAndFileName(context: Context, rawUrl: String?): PosterCandidate? {
        val (clean, lanPin) = posterUrlAdmission(rawUrl, LanArtworkOriginPolicy.configuredLanOrigins()) ?: return null
        val secret = runCatching { posterNamingSecret(context) }.getOrNull() ?: return null
        val fileName = runCatching { TvPosterFileNaming.fileNameFor(secret, clean) }.getOrNull() ?: return null
        return PosterCandidate(clean, fileName, lanPin)
    }

    /**
     * Validates the download target of an admitted poster. Public artwork goes through [safePosterUri]
     * (DNS-checked, public-only). LAN-pinned artwork is not DNS-checked here: the request is tagged
     * LAN-only and pinned to its origin, and the guarded client plus the hop guard enforce that at
     * connect time. Returns `null` when the poster must not be fetched.
     */
    private fun posterDownloadUrl(candidate: PosterCandidate, fallback: Uri): String? {
        if (candidate.lanPin != null) return candidate.clean
        val validated = safePosterUri(candidate.clean, fallback)
        return if (validated == fallback) null else validated.toString()
    }

    private fun buildPosterRequest(urlStr: String, lanPin: LanArtworkOriginPolicy.Pin?): Request {
        val builder = Request.Builder()
            .url(urlStr)
            .header("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
        val parsedUrl = urlStr.toHttpUrlOrNull()
        val plexToken = IptvHttpClient.resolvePlexArtworkToken(urlStr)
        if (plexToken != null && parsedUrl != null && (parsedUrl.isHttps || !StreamUrlResolver.isStrictHttpsCredentialsEnabled())) {
            builder.header("X-Plex-Token", plexToken)
        }
        if (lanPin != null) {
            val host = parsedUrl?.host.orEmpty()
            builder.tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(allowPrivateLan = true, lanOnly = true, rootOriginHost = host),
            )
            builder.tag(LanArtworkOriginPolicy.Pin::class.java, lanPin)
        } else {
            builder.tag(
                IptvHttpClient.OriginZonePolicy::class.java,
                IptvHttpClient.OriginZonePolicy(allowPrivateLan = false),
            )
        }
        return builder.build()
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

    private suspend fun fetchPosterBytesCancellable(
        urlStr: String,
        lanPin: LanArtworkOriginPolicy.Pin?,
    ): ByteArray? =
        suspendCancellableCoroutine { cont ->
            val req = buildPosterRequest(urlStr, lanPin)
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
        val missing = LinkedHashMap<String, PosterCandidate>()
        val result = HashMap<String, Uri>()
        for (raw in rawUrls) {
            val candidate = preCheckPosterSyntaxAndFileName(context, raw) ?: continue
            val (clean, fileName) = candidate
            if (clean in result || clean in missing) continue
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
            missing[clean] = candidate
        }
        if (missing.isEmpty()) return result
        val flags = PeriodicSyncWorker.readModuleFlags(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        )
        if (!flags.iptvLive && !flags.plexEnabled) return result
        withTimeoutOrNull(15_000L) {
            coroutineScope {
                missing.entries.chunked(4).forEach { batch ->
                    batch.map { (clean, candidate) ->
                        async {
                            val downloadUrl = posterDownloadUrl(candidate, fallback)
                            if (downloadUrl == null) {
                                recordPosterFailure(clean)
                                return@async clean to fallback
                            }
                            val bytes = fetchPosterBytesCancellable(downloadUrl, candidate.lanPin)
                            if (bytes == null || bytes.isEmpty()) {
                                recordPosterFailure(clean)
                                return@async clean to fallback
                            }
                            val resolved = resolveCachedPosterUri(
                                context = context,
                                rawUrl = clean,
                                fallback = fallback,
                                preDownloadedBytes = bytes,
                                preValidatedUrl = downloadUrl,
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
     * Fetches remote poster art strictly through Dialbird's guarded OkHttp client (public-only, except
     * artwork pinned to a configured private-LAN source origin, see [posterUrlAdmission]),
     * decodes and re-encodes to bounded WebP in app cache, and returns a local read-only
     * TvPosterContentProvider URI so the Android TV launcher never makes remote HTTP requests
     * (and never learns a LAN URL).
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
        val candidate = preCheckPosterSyntaxAndFileName(context, rawUrl) ?: return fallback
        val (clean, fileName) = candidate
        preResolved[clean]?.let { return it }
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
            posterDownloadUrl(candidate, fallback) ?: run {
                recordPosterFailure(clean)
                return fallback
            }
        }
        val bytes = preDownloadedBytes ?: runCatching {
            val req = buildPosterRequest(urlStr, candidate.lanPin)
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
            val tmp = File.createTempFile("$fileName.", ".tmp", cacheDir)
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
                synchronized(posterDiskLock) {
                    if (target.isFile && target.length() > 0L) {
                        runCatching { target.setLastModified(System.currentTimeMillis()) }
                        return@synchronized true
                    }
                    val moved = runCatching {
                        java.nio.file.Files.move(
                            tmp.toPath(),
                            target.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        )
                        true
                    }.getOrElse {
                        runCatching {
                            java.nio.file.Files.move(
                                tmp.toPath(),
                                target.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            )
                            true
                        }.getOrDefault(false)
                    }
                    if (!moved) {
                        tmp.delete()
                        return@synchronized false
                    }
                    prunePosterCacheLru(cacheDir)
                    true
                }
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

    /**
     * Public-only validation of a poster URL (DNS-checked). Deliberately never admits a private-LAN
     * URL, even a configured source origin: anything returned here may be handed to another process,
     * and LAN artwork must only ever reach the launcher as a TvPosterContentProvider `content://` URI.
     */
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
