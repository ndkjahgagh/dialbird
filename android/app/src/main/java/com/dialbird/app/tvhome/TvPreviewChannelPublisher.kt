package com.dialbird.app.tvhome

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import androidx.core.content.edit
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.ChannelLogoUtils
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.TvContractCompat
import com.dialbird.app.R
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.i18n.AndroidLocaleStrings
import com.dialbird.app.i18n.AppLocaleContext
import com.dialbird.app.sports.GameEventItem
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Manages Dialbird's Android TV Home Preview Channel (live sports event cards, projected favorites,
 * live-card expiry alarms, and `INITIALIZE_PROGRAMS` flood rate limiting).
 */
@SuppressLint("RestrictedApi")
internal object TvPreviewChannelPublisher {
    private const val PREF_TV_HOME_LIVE_EXPIRY_MAP = "tv_home_live_expiry_map"
    internal const val PREF_LAST_INIT_BROADCAST_MS = "tv_home_last_init_broadcast_ms"
    internal const val INITIALIZE_PROGRAMS_COOLDOWN_MS = 60_000L
    private const val LIVE_EXPIRY_REQUEST_CODE = 31029
    private const val MAX_HOME_PROGRAMS = 20

    @Volatile private var lastHomeHash: String = ""
    @Volatile private var lastHomeDisplayName: String = ""

    fun invalidateHomeHash() {
        lastHomeHash = ""
    }

    fun invalidateAll() {
        lastHomeHash = ""
        lastHomeDisplayName = ""
    }

    /**
     * Rate-limits unauthenticated exported `INITIALIZE_PROGRAMS` broadcasts (`P0-12`) once the
     * preview channel already exists, preventing DoS spam by third-party apps.
     */
    internal fun shouldThrottleInitializePrograms(
        prefs: SharedPreferences,
        nowMs: Long = System.currentTimeMillis(),
        cooldownMs: Long = INITIALIZE_PROGRAMS_COOLDOWN_MS,
    ): Boolean {
        val hasChannel = prefs.getLong(TvHomeChannelPublisher.PREF_TV_HOME_CHANNEL_ID, -1L) > 0L
        if (!hasChannel) return false
        val lastMs = prefs.getLong(PREF_LAST_INIT_BROADCAST_MS, 0L)
        return lastMs > 0L && nowMs >= lastMs && (nowMs - lastMs) < cooldownMs
    }

    internal fun recordInitializeProgramsAttempt(
        prefs: SharedPreferences,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        prefs.edit { putLong(PREF_LAST_INIT_BROADCAST_MS, nowMs) }
    }

    /**
     * Pure helper determining whether an existing `game:*` preview row should be preserved during
     * an `INITIALIZE_PROGRAMS` sync that supplies no fresh `liveGames` list (`P0-12`).
     */
    internal fun shouldPreserveExistingLiveProviderRow(
        providerId: String,
        preserveExistingLiveCards: Boolean,
        storedExpiries: Map<String, Long>,
        nowMs: Long,
    ): Boolean {
        if (!preserveExistingLiveCards || !providerId.startsWith("game:")) return false
        val expiresAt = storedExpiries[providerId] ?: return false
        return expiresAt > nowMs
    }

    suspend fun syncHomeChannel(
        context: Context,
        favoriteChannels: List<ChannelEntity>,
        liveGames: List<GameEventItem>,
        allEnabledChannels: List<ChannelEntity> = favoriteChannels,
        channelPrefs: Map<String, ChannelPrefEntity> = emptyMap(),
        preserveExistingLiveCards: Boolean = false,
        channelsByIdOverride: Map<String, ChannelEntity>? = null,
        // Launcher initialization must compare against the actual shelf even if the in-memory
        // content hash matches. A launcher reset can remove rows without restarting Dialbird.
        initializeForProfile: String? = null,
    ) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext
        val prefs = appContext.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
        val iptvLiveEnabled = PeriodicSyncWorker.readModuleFlags(prefs).iptvLive
        val sharedAllById by lazy(LazyThreadSafetyMode.NONE) {
            channelsByIdOverride ?: allEnabledChannels.associateBy { it.channelId }
        }
        val preResolvedPosters = if (iptvLiveEnabled) {
            val allByIdPre = sharedAllById
            val fallbackPosterPre = TvPosterCache.defaultBannerUri(appContext)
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
            TvPosterCache.preResolvePosterUris(appContext, candidatePosterUrls, fallbackPosterPre)
        } else {
            emptyMap()
        }
        TvHomeChannelPublisher.syncMutex.withLock {
            val result = runSuspendCatching {
                ensureActive()
                val currentFlags = PeriodicSyncWorker.readModuleFlags(prefs)
                val resolver = appContext.contentResolver
                if (!currentFlags.iptvLive) {
                    var removedAll = true
                    val retry = mutableMapOf<String, Long>()
                    val existingChannelId = findExistingChannelId(resolver)
                    if (existingChannelId != null) {
                        val existingPrograms = queryPreviewProgramsForChannel(resolver, existingChannelId)
                        for ((providerId, rowIds) in existingPrograms) {
                            for (rowId in rowIds) {
                                val removed = TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildPreviewProgramUri(rowId))
                                if (!removed) {
                                    removedAll = false
                                    if (providerId.startsWith("game:")) retry[providerId] = System.currentTimeMillis()
                                }
                            }
                        }
                    }
                    lastHomeHash = ""
                    persistAndScheduleLiveExpiries(appContext, retry)
                    if (initializeForProfile != null) check(removedAll) { "Preview shelf cleanup incomplete" }
                    return@runSuspendCatching
                }
                val activeProfile = TvHomeChannelPublisher.resolveActiveProfile(appContext)
                if (initializeForProfile != null) {
                    val currentId = prefs.getString(ProfileController.PREF_ACTIVE_PROFILE_ID, null)
                        ?.trim()?.takeIf { it.isNotEmpty() } ?: com.dialbird.app.data.db.UserProfileEntity.DEFAULT_ID
                    check(currentId == initializeForProfile && (activeProfile == null || activeProfile.id == currentId)) {
                        "Active profile changed during launcher initialization"
                    }
                }
                val sourceTypes = DialbirdDatabase.getInstance(appContext).playlistSourceDao().getEnabled().associate { it.id to it.sourceType }
                val rules = TvHomeChannelPublisher.resolveExternalRules(appContext, activeProfile)
                val channelId = getOrCreateHomeChannelId(appContext) ?: error("Unable to create preview channel")
                val fallbackPoster = TvPosterCache.defaultBannerUri(appContext)

                val allById = sharedAllById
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

                val dismissedPreviewKeys = TvHomeDismissalStore.readDismissedMap(
                    appContext,
                    TvHomeDismissalStore.PREF_PREVIEW_DISMISSED_MAP,
                ).keys
                val desired = LinkedHashMap<String, ContentValues>()
                val liveExpiries = LinkedHashMap<String, Long>()
                val nowMsSync = System.currentTimeMillis()
                val storedExpiries = if (preserveExistingLiveCards && liveGames.isEmpty()) {
                    readStoredLiveExpiries(appContext)
                } else {
                    emptyMap()
                }
                var weight = 100

                for (game in allowedLiveGames) {
                    if (desired.size >= MAX_HOME_PROGRAMS) break
                    val targetChannelId = game.primaryChannelId?.takeIf { it.isNotBlank() } ?: continue
                    if (!game.isLive) continue
                    val matchedFav = favoritesById[targetChannelId]

                    val providerId = "game:${game.gameId}"
                    if (TvHomeDismissalStore.normalizeDismissalKey(providerId) in dismissedPreviewKeys) continue
                    val baseEndMs = if (game.startTs > 0L) game.startTs * 1000L + 3L * 60L * 60L * 1000L else nowMsSync + 3L * 60L * 60L * 1000L
                    liveExpiries[providerId] = baseEndMs.coerceIn(nowMsSync + 30L * 60_000L, nowMsSync + 4L * 60L * 60_000L)
                    val title = game.shortTitle.ifBlank { game.title }
                    if (title.isBlank()) continue
                    val description = listOfNotNull(
                        AndroidLocaleStrings.leagueDisplayLabel(appContext, game.league, game.leagueLabel).takeIf { it.isNotBlank() },
                        game.statusDetail.takeIf { it.isNotBlank() },
                    ).joinToString(" · ")
                    val posterUrlRaw = matchedFav?.logoUrl ?: allById[targetChannelId]?.logoUrl
                    val posterUri = TvPosterCache.resolveCachedPosterUri(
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
                        .setIntentUri(TvDeepLinkParser.channelDeepLink(targetChannelId))
                        .setInternalProviderId(providerId)
                        .setLive(true)
                        .setWeight(weight--)
                        .build()
                    desired[providerId] = program.toContentValues()
                }

                for (channel in allowedFavorites) {
                    if (desired.size >= MAX_HOME_PROGRAMS) break
                    val providerId = "ch:${channel.channelId}"
                    if (providerId in desired || TvHomeDismissalStore.normalizeDismissalKey(providerId) in dismissedPreviewKeys) continue
                    val description = channel.bucket.takeIf { it.isNotBlank() }
                        ?.let { AndroidLocaleStrings.bucketDisplayLabel(appContext, it) }
                        ?: channel.rawGroup
                    val posterUri = TvPosterCache.resolveCachedPosterUri(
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
                        .setIntentUri(TvDeepLinkParser.channelDeepLink(channel.channelId))
                        .setInternalProviderId(providerId)
                        .setLive(true)
                        .setWeight(weight--)
                        .build()
                    desired[providerId] = program.toContentValues()
                }

                val preserveLive = preserveExistingLiveCards && liveGames.isEmpty() &&
                    TvHomeChannelPublisher.mayKeepUnresolvedCard(activeProfile, rules)
                if (preserveLive) {
                    for ((providerId, expiresAt) in storedExpiries) {
                        if (expiresAt > nowMsSync && providerId !in liveExpiries) {
                            liveExpiries[providerId] = expiresAt
                        }
                    }
                }

                val contentHash = TvHomeChannelPublisher.hashDesiredContent(desired)
                if (initializeForProfile == null && !preserveLive && contentHash == lastHomeHash) {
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
                    val keepLiveRow = shouldPreserveExistingLiveProviderRow(
                        providerId = providerId,
                        preserveExistingLiveCards = preserveLive,
                        storedExpiries = storedExpiries,
                        nowMs = nowMsSync,
                    )
                    if (providerId !in desired && !keepLiveRow) {
                        for (rowId in rowIds) {
                            if (!TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildPreviewProgramUri(rowId))) {
                                allSucceeded = false
                                if (providerId.startsWith("game:")) liveExpiries[providerId] = nowMsSync
                            }
                        }
                    } else if (rowIds.size > 1) {
                        for (dupId in rowIds.drop(1)) {
                            if (!TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildPreviewProgramUri(dupId))) {
                                allSucceeded = false
                            }
                        }
                    }
                }
                for ((providerId, values) in desired) {
                    ensureActive()
                    val existingRowId = existing[providerId]?.firstOrNull()
                    if (existingRowId != null) {
                        if (!TvHomeChannelPublisher.safeProviderUpdate(resolver, TvContractCompat.buildPreviewProgramUri(existingRowId), values)) {
                            allSucceeded = false
                        }
                    } else {
                        val insertedId = TvHomeChannelPublisher.safeProviderInsertAndParseId(
                            resolver,
                            TvContractCompat.PreviewPrograms.CONTENT_URI,
                            values,
                        )
                        if (insertedId == null) {
                            allSucceeded = false
                        } else {
                            previewIdUpdates[insertedId.toString()] = providerId
                        }
                    }
                }
                if (previewIdUpdates.isNotEmpty()) {
                    TvHomeDismissalStore.recordProgramIdMappings(
                        appContext,
                        TvHomeDismissalStore.PREF_PREVIEW_ID_MAP,
                        previewIdUpdates,
                    )
                }
                lastHomeHash = if (allSucceeded && !preserveLive) contentHash else ""
                persistAndScheduleLiveExpiries(appContext, liveExpiries)
                if (initializeForProfile != null) check(allSucceeded) { "Preview shelf refresh incomplete" }
            }
            if (initializeForProfile != null) result.getOrThrow()
        }
    }

    suspend fun pruneExpiredLivePrograms(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext 0
        // M181: Always prune expired LIVE game cards even if the Live TV module was subsequently turned off.
        TvHomeChannelPublisher.syncMutex.withLock {
            runSuspendCatching {
                val stored = readStoredLiveExpiries(appContext)
                val plan = TvHomeLiveExpiryPolicy.plan(stored, nowMs)
                if (plan.expired.isEmpty()) {
                    scheduleNextExpiryAlarm(appContext, plan.remaining, nowMs)
                    return@runSuspendCatching 0
                }
                val resolver = appContext.contentResolver
                val existing = runCatching {
                    val channelId = findExistingChannelId(resolver)
                    if (channelId == null) emptyMap() else queryPreviewProgramsForChannel(resolver, channelId)
                }.getOrNull()
                val result = TvHomeLiveExpiryPolicy.prune(stored, plan, existing) { id ->
                    TvHomeChannelPublisher.safeProviderDelete(resolver, TvContractCompat.buildPreviewProgramUri(id))
                }
                lastHomeHash = ""
                persistAndScheduleLiveExpiries(appContext, result.remaining, nowMs)
                result.deleted
            }.getOrDefault(0)
        }
    }

    fun queryPublishedChannelIds(context: Context): Set<String> {
        val appContext = context.applicationContext
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return emptySet()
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

    suspend fun refreshPublishedPosterArt(
        context: Context,
        allEnabledChannels: List<ChannelEntity>,
    ): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!TvHomeChannelPublisher.isTvHomeSupported(appContext)) return@withContext 0
        val prefs = appContext.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
        if (!PeriodicSyncWorker.readModuleFlags(prefs).iptvLive) return@withContext 0
        runSuspendCatching {
            val resolver = appContext.contentResolver
            val channelId = findExistingChannelId(resolver) ?: return@runSuspendCatching 0
            val byId = allEnabledChannels.associateBy { it.channelId }
            val logoByProviderId = queryPreviewProgramsForChannel(resolver, channelId).keys
                .filter { it.startsWith("ch:") }
                .associateWith { byId[it.removePrefix("ch:")]?.logoUrl }
            if (logoByProviderId.isEmpty()) return@runSuspendCatching 0
            val fallback = TvPosterCache.defaultBannerUri(appContext)
            val preResolved = TvPosterCache.preResolvePosterUris(appContext, logoByProviderId.values.toList(), fallback)
            TvHomeChannelPublisher.syncMutex.withLock {
                var updated = 0
                val existing = queryPreviewProgramsForChannel(resolver, channelId)
                for ((providerId, logoUrl) in logoByProviderId) {
                    ensureActive()
                    val rowId = existing[providerId]?.firstOrNull() ?: continue
                    val posterUri = TvPosterCache.resolveCachedPosterUri(
                        context = appContext,
                        rawUrl = logoUrl,
                        fallback = fallback,
                        preResolved = preResolved,
                        cacheOnly = true,
                    )
                    val values = ContentValues().apply {
                        put(TvContractCompat.PreviewPrograms.COLUMN_POSTER_ART_URI, posterUri.toString())
                    }
                    if (TvHomeChannelPublisher.safeProviderUpdate(resolver, TvContractCompat.buildPreviewProgramUri(rowId), values)) {
                        updated++
                    }
                }
                lastHomeHash = ""
                updated
            }
        }.getOrDefault(0)
    }

    private fun readStoredLiveExpiries(context: Context): Map<String, Long> {
        val raw = context.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_TV_HOME_LIVE_EXPIRY_MAP, null)
            ?.takeIf { it.isNotBlank() }
            ?: return emptyMap()
        return runCatching {
            TvHomeChannelPublisher.tvHomeJson.decodeFromString<Map<String, Long>>(raw)
        }.getOrDefault(emptyMap())
    }

    private fun persistAndScheduleLiveExpiries(
        context: Context,
        expiries: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val prefs = context.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)
        if (expiries.isEmpty()) {
            prefs.edit { remove(PREF_TV_HOME_LIVE_EXPIRY_MAP) }
        } else {
            val encoded = TvHomeChannelPublisher.tvHomeJson.encodeToString(
                kotlinx.serialization.builtins.MapSerializer(
                    kotlinx.serialization.serializer<String>(),
                    kotlinx.serialization.serializer<Long>(),
                ),
                expiries,
            )
            prefs.edit { putString(PREF_TV_HOME_LIVE_EXPIRY_MAP, encoded) }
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

    private fun getOrCreateHomeChannelId(context: Context): Long? {
        val localized = AppLocaleContext.wrap(context)
        val displayName = localized.getString(R.string.app_name)
        val resolver = context.contentResolver
        val prefs = context.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE)

        val existingId = prefs.getLong(TvHomeChannelPublisher.PREF_TV_HOME_CHANNEL_ID, -1L).takeIf { id ->
            id > 0L && channelExists(resolver, id)
        } ?: findExistingChannelId(resolver)
        if (existingId != null) {
            if (prefs.getLong(TvHomeChannelPublisher.PREF_TV_HOME_CHANNEL_ID, -1L) != existingId) {
                lastHomeHash = ""
                prefs.edit { putLong(TvHomeChannelPublisher.PREF_TV_HOME_CHANNEL_ID, existingId) }
            }
            if (lastHomeDisplayName != displayName) {
                val updated = Channel.Builder()
                    .setType(TvContractCompat.Channels.TYPE_PREVIEW)
                    .setDisplayName(displayName)
                    .setAppLinkIntentUri(TvDeepLinkParser.homeDeepLink())
                    .setInternalProviderId(TvHomeChannelPublisher.HOME_CHANNEL_PROVIDER_ID)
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
            .setAppLinkIntentUri(TvDeepLinkParser.homeDeepLink())
            .setInternalProviderId(TvHomeChannelPublisher.HOME_CHANNEL_PROVIDER_ID)
            .build()
            .toContentValues()

        val insertedUri = resolver.insert(TvContractCompat.Channels.CONTENT_URI, channelValues) ?: return null
        val newChannelId = TvHomeChannelPublisher.validProviderId(ContentUris.parseId(insertedUri)) ?: return null

        lastHomeHash = ""
        prefs.edit { putLong(TvHomeChannelPublisher.PREF_TV_HOME_CHANNEL_ID, newChannelId) }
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

    // A launcher reset can recycle a stored numeric ID for a different provider channel.
    internal fun matchesHomeChannel(rowId: Long, providerId: String?, expectedRowId: Long? = null): Boolean =
        TvHomeChannelPublisher.validProviderId(rowId) != null &&
            (expectedRowId == null || rowId == expectedRowId) &&
            providerId == TvHomeChannelPublisher.HOME_CHANNEL_PROVIDER_ID

    internal fun findExistingChannelId(resolver: ContentResolver): Long? {
        val projection = arrayOf(
            TvContractCompat.Channels._ID,
            TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID,
        )
        resolver.query(TvContractCompat.Channels.CONTENT_URI, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.isNull(0)) continue
                val id = cursor.getLong(0)
                val providerId = if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty()
                if (matchesHomeChannel(id, providerId)) return id
            }
        } ?: error("TV provider query returned no cursor")
        return null
    }

    private fun channelExists(resolver: ContentResolver, channelId: Long): Boolean =
        runCatching {
            resolver.query(
                TvContractCompat.buildChannelUri(channelId),
                arrayOf(TvContractCompat.Channels._ID, TvContractCompat.Channels.COLUMN_INTERNAL_PROVIDER_ID),
                null,
                null,
                null,
            )?.use { cursor ->
                cursor.moveToFirst() && !cursor.isNull(0) && !cursor.isNull(1) &&
                    matchesHomeChannel(cursor.getLong(0), cursor.getString(1), channelId)
            } ?: false
        }.getOrDefault(false)

    internal fun queryPreviewProgramsForChannel(resolver: ContentResolver, channelId: Long): Map<String, List<Long>> {
        val result = LinkedHashMap<String, MutableList<Long>>()
        val projection = arrayOf(
            TvContractCompat.PreviewPrograms._ID,
            TvContractCompat.PreviewPrograms.COLUMN_CHANNEL_ID,
            TvContractCompat.PreviewPrograms.COLUMN_INTERNAL_PROVIDER_ID,
        )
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
        } ?: error("TV provider query returned no cursor")
        return result
    }
}
