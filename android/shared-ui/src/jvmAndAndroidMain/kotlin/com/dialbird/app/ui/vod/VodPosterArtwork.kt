package com.dialbird.app.ui.vod

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.Extras
import coil3.ImageLoader
import coil3.compose.AsyncImagePainter
import androidx.compose.ui.platform.LocalDensity
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.memory.MemoryCache
import coil3.network.HttpException
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Precision
import com.dialbird.app.data.ingest.NonImageArtworkResponseException
import com.dialbird.app.ui.PlatformLogging
import com.dialbird.app.ui.configureVodPosterBitmapPolicy
import com.dialbird.app.ui.extractBadgeCode
import com.dialbird.app.ui.rememberPlatformArtworkHost
import com.dialbird.app.ui.settings.FeedbackEvents
import com.dialbird.app.ui.theme.CinemaGlassDarkPalette
import com.dialbird.app.ui.theme.DialbirdActionPill
import com.dialbird.app.ui.theme.DialbirdDoubleRingCard
import com.dialbird.app.ui.theme.DialbirdRose
import com.dialbird.app.ui.theme.DialbirdTextMuted
import com.dialbird.app.ui.theme.DialbirdWhite
import com.dialbird.app.ui.theme.LocalDialbirdColors
import com.dialbird.app.ui.theme.LocalIsTvDevice
import com.dialbird.app.ui.theme.TALL_SCRIPT_LANGS
import com.dialbird.app.ui.theme.rememberActiveDialbirdLocale
import com.dialbird.app.ui.theme.TabularTextStyle
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import java.security.MessageDigest
import java.util.Collections
import java.util.Locale

internal val RETRY_EXTRA_KEY: Extras.Key<Int> = Extras.Key(default = 0)

internal fun remainingPlaybackMs(durationMs: Long, positionMs: Long): Long? =
    if (positionMs > 0 && durationMs > positionMs) durationMs - positionMs else null

private val HEX_CHARS = charArrayOf(
    '0', '1', '2', '3', '4', '5', '6', '7',
    '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
)

internal fun buildJellyfinCacheAccountKey(
    profileId: String,
    serverUrl: String,
    username: String,
): String {
    val payload = listOf(profileId, serverUrl, username)
        .joinToString("|") { "${it.length}:$it" }
    val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
    return buildString(digest.size * 2) {
        for (b in digest) {
            val v = b.toInt() and 0xFF
            append(HEX_CHARS[v ushr 4])
            append(HEX_CHARS[v and 0x0F])
        }
    }
}

private val ALLOWED_ARTWORK_MIME_TYPES = setOf("text", "application", "image", "audio", "video", "multipart")
private val ALLOWED_ARTWORK_MIME_SUBTYPE_RE = Regex("^[a-z][a-z0-9.+_-]{0,31}$")
private const val MAX_TRACKED_ARTWORK_OUTCOMES = 64
private val reportedArtworkBannerKeys = Collections.synchronizedSet(LinkedHashSet<String>())

internal fun sanitizeMimeToken(raw: String): String {
    val normalized = raw.substringBefore(';').trim().lowercase(Locale.US)
    if (normalized == "empty") return "empty"
    val slash = normalized.indexOf('/')
    if (slash <= 0 || slash != normalized.lastIndexOf('/')) return "unknown"
    val type = normalized.substring(0, slash)
    val subtype = normalized.substring(slash + 1)
    return if (type in ALLOWED_ARTWORK_MIME_TYPES && ALLOWED_ARTWORK_MIME_SUBTYPE_RE.matches(subtype)) {
        "$type/$subtype"
    } else {
        "unknown"
    }
}

private fun classifySingleArtworkThrowable(t: Throwable): String? = when (t) {
    is HttpException -> when (val code = t.response.code) {
        504 -> "HTTP 504 (offline)"
        401 -> "HTTP 401"
        403 -> "HTTP 403"
        404 -> "HTTP 404"
        500 -> "HTTP 500"
        else -> "HTTP $code"
    }
    is NonImageArtworkResponseException -> "non-image (${sanitizeMimeToken(t.mimeType)})"
    is okhttp3.internal.http2.StreamResetException,
    is okhttp3.internal.http2.ConnectionShutdownException,
    -> "http2-reset"
    is java.io.EOFException -> "stream-eof"
    is javax.net.ssl.SSLException -> "tls-error"
    is java.net.SocketTimeoutException -> "timeout"
    is java.net.UnknownHostException -> "dns-error"
    is IllegalStateException -> "decode-failed"
    is java.io.IOException -> {
        val msg = t.message.orEmpty()
        when {
            msg.contains("cross-origin", ignoreCase = true) -> "cross-origin-blocked"
            msg.contains("private LAN", ignoreCase = true) || msg.contains("LAN-only", ignoreCase = true) -> "lan-zone-blocked"
            msg.contains("special address", ignoreCase = true) -> "special-ip-blocked"
            msg.contains("Too many redirects", ignoreCase = true) -> "too-many-redirects"
            msg.contains("redirect", ignoreCase = true) -> "redirect-blocked"
            msg.contains("unsafe", ignoreCase = true) -> "unsafe-url-blocked"
            msg.contains("NXDOMAIN", ignoreCase = true) -> "dns-nxdomain"
            else -> null
        }
    }
    else -> null
}

fun classifyArtworkFailure(t: Throwable): String {
    var cur: Throwable? = t
    var depth = 0
    while (cur != null && depth < 4) {
        classifySingleArtworkThrowable(cur)?.let { return it }
        val next = cur.cause
        cur = if (next === cur) null else next
        depth++
    }
    return "load-error"
}

private fun mapArtworkFailureToFeedbackReason(code: String): FeedbackEvents.ArtworkFailureReason = when {
    code == "HTTP 504 (offline)" -> FeedbackEvents.ArtworkFailureReason.HTTP_504_OFFLINE
    code == "HTTP 401" -> FeedbackEvents.ArtworkFailureReason.HTTP_401
    code == "HTTP 403" -> FeedbackEvents.ArtworkFailureReason.HTTP_403
    code == "HTTP 404" -> FeedbackEvents.ArtworkFailureReason.HTTP_404
    code == "HTTP 500" -> FeedbackEvents.ArtworkFailureReason.HTTP_500
    code.startsWith("HTTP ") -> FeedbackEvents.ArtworkFailureReason.HTTP_OTHER
    code.startsWith("non-image") -> FeedbackEvents.ArtworkFailureReason.NON_IMAGE
    code == "http2-reset" -> FeedbackEvents.ArtworkFailureReason.HTTP2_RESET
    code == "stream-eof" -> FeedbackEvents.ArtworkFailureReason.STREAM_EOF
    code == "tls-error" -> FeedbackEvents.ArtworkFailureReason.TLS_ERROR
    code == "timeout" -> FeedbackEvents.ArtworkFailureReason.TIMEOUT
    code == "dns-error" -> FeedbackEvents.ArtworkFailureReason.DNS_ERROR
    code == "decode-failed" -> FeedbackEvents.ArtworkFailureReason.DECODE_FAILED
    code == "cross-origin-blocked" -> FeedbackEvents.ArtworkFailureReason.CROSS_ORIGIN_BLOCKED
    code == "lan-zone-blocked" -> FeedbackEvents.ArtworkFailureReason.LAN_ZONE_BLOCKED
    code == "special-ip-blocked" -> FeedbackEvents.ArtworkFailureReason.SPECIAL_IP_BLOCKED
    code == "too-many-redirects" -> FeedbackEvents.ArtworkFailureReason.TOO_MANY_REDIRECTS
    code == "redirect-blocked" -> FeedbackEvents.ArtworkFailureReason.REDIRECT_BLOCKED
    code == "unsafe-url-blocked" -> FeedbackEvents.ArtworkFailureReason.UNSAFE_URL_BLOCKED
    code == "dns-nxdomain" -> FeedbackEvents.ArtworkFailureReason.DNS_NXDOMAIN
    else -> FeedbackEvents.ArtworkFailureReason.LOAD_ERROR
}

internal data class JellyfinArtworkBannerState(
    val reason: String,
    val failedCount: Int,
)

@Stable
internal class JellyfinArtworkHealthState {
    private val loadedKeys = LinkedHashSet<String>()
    private val failedByKey = LinkedHashMap<String, String>()
    private val failedCacheKeys = LinkedHashSet<String>()
    var bannerState by mutableStateOf<JellyfinArtworkBannerState?>(null)
        private set

    fun recordResult(itemKey: String, success: Boolean, errorCode: String?, cacheKey: String?) {
        if (success) {
            failedByKey.remove(itemKey)
            if (!cacheKey.isNullOrBlank()) {
                failedCacheKeys.remove(cacheKey)
            }
            if (loadedKeys.size < MAX_TRACKED_ARTWORK_OUTCOMES) {
                loadedKeys.add(itemKey)
            }
        } else if (itemKey !in loadedKeys) {
            if (failedByKey.size < MAX_TRACKED_ARTWORK_OUTCOMES || itemKey in failedByKey) {
                failedByKey[itemKey] = errorCode ?: "load-error"
            }
            if (!cacheKey.isNullOrBlank() && failedCacheKeys.size < MAX_TRACKED_ARTWORK_OUTCOMES) {
                failedCacheKeys.add(cacheKey)
            }
        }
        val loadedCount = loadedKeys.size
        val failedCount = failedByKey.size
        val non404FailedCount = failedByKey.values.count { it != "HTTP 404" }
        val next = if (loadedCount == 0 && (non404FailedCount >= 2 || failedCount >= 3)) {
            val non404Counts = failedByKey.values.filter { it != "HTTP 404" }.groupingBy { it }.eachCount()
            val counts = if (non404Counts.isNotEmpty()) non404Counts else failedByKey.values.groupingBy { it }.eachCount()
            val primaryReason = counts.maxByOrNull { it.value }?.key ?: "load-error"
            JellyfinArtworkBannerState(reason = primaryReason, failedCount = failedCount)
        } else {
            null
        }
        if (bannerState != next) {
            bannerState = next
        }
    }

    fun snapshotFailedCacheKeys(): List<String> = failedCacheKeys.toList()
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun JellyfinArtworkBannerSlot(
    artworkHealth: JellyfinArtworkHealthState,
    sessionRevision: Int,
    onRetryArtwork: () -> Unit,
) {
    val banner = artworkHealth.bannerState ?: return
    val artworkHost = rememberPlatformArtworkHost()
    LaunchedEffect(sessionRevision, banner.reason) {
        val reason = mapArtworkFailureToFeedbackReason(banner.reason)
        val dedupeKey = "$sessionRevision:${reason.name}"
        val shouldRecord = synchronized(reportedArtworkBannerKeys) {
            if (reportedArtworkBannerKeys.size >= 32) {
                reportedArtworkBannerKeys.clear()
            }
            reportedArtworkBannerKeys.add(dedupeKey)
        }
        if (shouldRecord) {
            FeedbackEvents.recordArtworkFailure(reason)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite }
            .clip(VodBannerShape)
            .background(DialbirdRose.copy(alpha = 0.14f))
            .border(1.dp, DialbirdRose.copy(alpha = 0.5f), VodBannerShape)
            .padding(10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = pluralStringResource(Res.plurals.jellyfin_artwork_load_failed, banner.failedCount, banner.reason, banner.failedCount),
            color = DialbirdWhite,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        DialbirdActionPill(
            label = stringResource(Res.string.jellyfin_retry_artwork),
            modifier = Modifier.focusProperties {
                start = FocusRequester.Cancel
                end = FocusRequester.Cancel
            },
            onClick = {
                val keys = artworkHealth.snapshotFailedCacheKeys()
                if (keys.isNotEmpty()) {
                    artworkHost.evictJellyfinDiskCacheKeysAsync(keys)
                }
                onRetryArtwork()
            },
        )
    }
}

@Composable
private fun PosterMonogramPlaceholder(title: String) {
    val palette = LocalDialbirdColors.current
    val monogram = remember(title) { extractBadgeCode(title, maxGraphemes = 2, fallback = "TV") }
    val topColor = palette.pillIdle
    val botColor = palette.card
    val rimColor = palette.cardDivider
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawWithCache {
                val bgBrush = Brush.linearGradient(
                    colors = listOf(topColor, botColor),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                )
                val sw = 1.dp.toPx()
                val inset = 6.dp.toPx()
                val frameSize = Size((size.width - inset * 2f).coerceAtLeast(0f), (size.height - inset * 2f).coerceAtLeast(0f))
                val frameCr = CornerRadius(6.dp.toPx())
                val stroke = Stroke(width = sw)
                onDrawBehind {
                    drawRect(bgBrush)
                    if (frameSize.width > 0f && frameSize.height > 0f) {
                        drawRoundRect(rimColor, Offset(inset, inset), frameSize, frameCr, style = stroke)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = monogram,
            modifier = Modifier.clearAndSetSemantics { },
            color = DialbirdTextMuted,
            // Decorative initials stay inside a 52 dp download thumbnail, even at 200% text.
            fontSize = (22f / LocalDensity.current.fontScale.coerceAtLeast(1f)).sp,
            maxLines = 1,
            softWrap = false,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
internal fun VodPosterArtwork(
    title: String,
    posterUrl: String,
    imageLoader: ImageLoader?,
    decodeWidthPx: Int,
    decodeHeightPx: Int,
    cacheKey: String?,
    modifier: Modifier = Modifier,
    rawOriginalUrl: String = "",
    forceJpgUrl: String = "",
    rawOriginalUrlProvider: (() -> String)? = null,
    forceJpgUrlProvider: (() -> String)? = null,
    retryGeneration: Int = 0,
    itemKey: String? = null,
    onTerminalLoadResult: ((itemKey: String, success: Boolean, errorCode: String?, cacheKey: String?) -> Unit)? = null,
    isJellyfinArtwork: Boolean = cacheKey?.startsWith("jf4:") == true,
) {
    val platformCtx = LocalPlatformContext.current
    val artworkHost = rememberPlatformArtworkHost()
    // 0 = primary, 1 = rawOriginal (on HTTP 500), 2 = forceJpg (on decode failure); max 1 automatic fallback step per card.
    var fallbackMode by remember(posterUrl, cacheKey, imageLoader, retryGeneration) { mutableIntStateOf(0) }
    var resolvedFallbackUrl by remember(posterUrl, cacheKey, imageLoader, retryGeneration) { mutableStateOf("") }
    val latestItemKey by rememberUpdatedState(itemKey)
    val latestOnTerminalResult by rememberUpdatedState(onTerminalLoadResult)
    val latestIsJellyfin by rememberUpdatedState(isJellyfinArtwork)
    val latestRawOriginalUrl by rememberUpdatedState(rawOriginalUrl)
    val latestForceJpgUrl by rememberUpdatedState(forceJpgUrl)
    val latestRawOriginalProvider by rememberUpdatedState(rawOriginalUrlProvider)
    val latestForceJpgProvider by rememberUpdatedState(forceJpgUrlProvider)
    val activeUrl = if (fallbackMode == 0) posterUrl else resolvedFallbackUrl.ifBlank { posterUrl }
    val activeCacheKey = remember(cacheKey, fallbackMode) {
        if (cacheKey.isNullOrBlank()) {
            null
        } else {
            when (fallbackMode) {
                1 -> "$cacheKey:raw"
                2 -> "$cacheKey:jpg"
                else -> cacheKey
            }
        }
    }
    val latestActiveCacheKey by rememberUpdatedState(activeCacheKey)
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (activeUrl.isNotBlank() && (!isJellyfinArtwork || imageLoader != null)) {
            val effectiveLoader = imageLoader ?: artworkHost.defaultImageLoader()
            val req = remember(platformCtx, activeUrl, decodeWidthPx, decodeHeightPx, activeCacheKey, retryGeneration) {
                ImageRequest.Builder(platformCtx)
                    .data(activeUrl)
                    .size(decodeWidthPx, decodeHeightPx)
                    .placeholderMemoryCacheKey(activeCacheKey?.takeIf { it.isNotBlank() } ?: activeUrl)
                    .precision(Precision.INEXACT)
                    .configureVodPosterBitmapPolicy()
                    .apply {
                        extras[RETRY_EXTRA_KEY] = retryGeneration
                        if (!activeCacheKey.isNullOrBlank()) {
                            memoryCacheKey(activeCacheKey)
                            diskCacheKey(activeCacheKey)
                        }
                    }
                    .crossfade(false)
                    .build()
            }
            key(effectiveLoader, activeUrl, activeCacheKey, retryGeneration) {
                var loaded by remember(req) {
                    val memoryKey = activeCacheKey?.takeIf { it.isNotBlank() } ?: activeUrl
                    mutableStateOf(effectiveLoader.memoryCache?.get(MemoryCache.Key(memoryKey)) != null)
                }
                val painter = rememberAsyncImagePainter(
                    model = req,
                    imageLoader = effectiveLoader,
                    contentScale = ContentScale.Crop,
                    onState = { painterState ->
                        when (painterState) {
                            is AsyncImagePainter.State.Success -> {
                                loaded = true
                                latestItemKey?.let { keyId ->
                                    latestOnTerminalResult?.invoke(keyId, true, null, latestActiveCacheKey)
                                }
                            }
                            is AsyncImagePainter.State.Error -> {
                                loaded = false
                                val t = painterState.result.throwable
                                val httpCode = (t as? HttpException)?.response?.code
                                val code = classifyArtworkFailure(t)
                                val isDecodeFailure = t is IllegalStateException
                                val failedKey = latestActiveCacheKey
                                if (isDecodeFailure && latestIsJellyfin && !failedKey.isNullOrBlank()) {
                                    artworkHost.evictJellyfinDiskCacheKeysAsync(listOf(failedKey))
                                }
                                // AND-PERF-5: Compute fallback URLs lazily only on failure instead of eagerly per card.
                                val rawCandidate = if (fallbackMode == 0 && httpCode == 500) {
                                    latestRawOriginalUrl.ifBlank { latestRawOriginalProvider?.invoke().orEmpty() }
                                } else ""
                                val jpgCandidate = if (fallbackMode == 0 && isDecodeFailure && rawCandidate.isBlank()) {
                                    latestForceJpgUrl.ifBlank { latestForceJpgProvider?.invoke().orEmpty() }
                                } else ""
                                if (rawCandidate.isNotBlank() && rawCandidate != activeUrl) {
                                    PlatformLogging.warn("DialbirdArtwork", "Poster load failed ($code); retrying raw original")
                                    resolvedFallbackUrl = rawCandidate
                                    fallbackMode = 1
                                } else if (jpgCandidate.isNotBlank() && jpgCandidate != activeUrl) {
                                    PlatformLogging.warn("DialbirdArtwork", "Poster load failed ($code); retrying jpg fallback")
                                    resolvedFallbackUrl = jpgCandidate
                                    fallbackMode = 2
                                } else {
                                    PlatformLogging.warn("DialbirdArtwork", "Poster load failed ($code)")
                                    latestItemKey?.let { keyId ->
                                        latestOnTerminalResult?.invoke(keyId, false, code, failedKey)
                                    }
                                }
                            }
                            is AsyncImagePainter.State.Loading -> loaded = painterState.painter != null
                            AsyncImagePainter.State.Empty -> Unit
                        }
                    },
                )
                if (loaded) {
                    Image(
                        painter = painter,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    PosterMonogramPlaceholder(title)
                }
            }
        } else {
            PosterMonogramPlaceholder(title)
        }
    }
}

@Composable
private fun BookmarkRibbonGlyph(tint: Color, size: Dp = 12.dp) {
    Spacer(
        modifier = Modifier
            .size(size)
            .drawWithCache {
                val w = this.size.width
                val h = this.size.height
                val path = Path().apply {
                    moveTo(w * 0.22f, h * 0.10f)
                    lineTo(w * 0.78f, h * 0.10f)
                    lineTo(w * 0.78f, h * 0.90f)
                    lineTo(w * 0.50f, h * 0.68f)
                    lineTo(w * 0.22f, h * 0.90f)
                    close()
                }
                onDrawBehind {
                    drawPath(path, color = tint)
                }
            },
    )
}

@Composable
internal fun VodPosterCardBase(
    title: String,
    subtitle: String,
    rating: String,
    posterUrl: String,
    imageLoader: ImageLoader?,
    progressFraction: Float,
    modifier: Modifier = Modifier,
    decodeWidthPx: Int = 280,
    decodeHeightPx: Int = 420,
    cacheKey: String? = null,
    rawOriginalUrl: String = "",
    forceJpgUrl: String = "",
    rawOriginalUrlProvider: (() -> String)? = null,
    forceJpgUrlProvider: (() -> String)? = null,
    retryGeneration: Int = 0,
    itemKey: String? = null,
    isInWatchlist: Boolean = false,
    onToggleWatchlist: (() -> Unit)? = null,
    onTerminalLoadResult: ((itemKey: String, success: Boolean, errorCode: String?, cacheKey: String?) -> Unit)? = null,
    isJellyfinArtwork: Boolean = cacheKey?.startsWith("jf4:") == true,
    landscape: Boolean = false,
    remainingMs: Long? = null,
    showWatchedTick: Boolean = false,
    showNextUpBadge: Boolean = false,
    badgeText: String? = null,
    onClick: () -> Unit,
) {
    val isTv = LocalIsTvDevice.current
    val tallScript = rememberActiveDialbirdLocale().language in TALL_SCRIPT_LANGS
    val palette = LocalDialbirdColors.current
    val wide = landscape
    val showProgressBar = !showWatchedTick && (progressFraction > 0.01f || (wide && progressFraction > 0f))
    val remainingMinutesText = if (!showWatchedTick && remainingMs != null && remainingMs > 0L) {
        val minutes = ((remainingMs - 1L) / 60_000L + 1L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        pluralStringResource(Res.plurals.library_minutes_left, minutes, minutes)
    } else {
        null
    }
    val watchlistActionLabel = if (onToggleWatchlist != null) {
        stringResource(if (isInWatchlist) Res.string.vod_watchlist_remove else Res.string.vod_watchlist_add)
    } else {
        null
    }
    val watchlistStateLabel = if (isInWatchlist) stringResource(Res.string.vod_watchlist_title) else null
    val progressPercentLabel = if (showProgressBar && remainingMinutesText == null) {
        stringResource(Res.string.common_percent_value, (progressFraction.coerceIn(0f, 1f) * 100f).toInt())
    } else {
        null
    }
    val cardStateDescription = listOfNotNull(
        if (showWatchedTick) stringResource(Res.string.vod_watched) else null,
        watchlistStateLabel,
        remainingMinutesText ?: progressPercentLabel,
    ).joinToString(", ")
    val cardModifier = if (cardStateDescription.isNotEmpty()) {
        modifier.semantics { stateDescription = cardStateDescription }
    } else {
        modifier
    }
    DialbirdDoubleRingCard(
        modifier = cardModifier,
        onLongClick = onToggleWatchlist,
        longClickLabel = watchlistActionLabel,
        onClick = onClick,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(if (wide) 16f / 9f else 2f / 3f),
                contentAlignment = Alignment.Center,
            ) {
                VodPosterArtwork(
                    title = title,
                    posterUrl = posterUrl,
                    rawOriginalUrl = rawOriginalUrl,
                    forceJpgUrl = forceJpgUrl,
                    rawOriginalUrlProvider = rawOriginalUrlProvider,
                    forceJpgUrlProvider = forceJpgUrlProvider,
                    imageLoader = imageLoader,
                    retryGeneration = retryGeneration,
                    decodeWidthPx = decodeWidthPx,
                    decodeHeightPx = decodeHeightPx,
                    cacheKey = cacheKey,
                    itemKey = itemKey,
                    onTerminalLoadResult = onTerminalLoadResult,
                    isJellyfinArtwork = isJellyfinArtwork,
                    modifier = Modifier.fillMaxSize(),
                )
                // The ribbon and rating share one measured row. A translated
                // count occupies its own line instead of competing for a corner.
                if (isInWatchlist || showNextUpBadge || !badgeText.isNullOrBlank() || showWatchedTick || (!isTv && rating.isNotBlank())) {
                    Column(
                        modifier = Modifier.align(Alignment.TopStart).fillMaxWidth().padding(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (isInWatchlist || showWatchedTick || (!isTv && rating.isNotBlank())) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                if (isInWatchlist) {
                                    Box(
                                        modifier = Modifier
                                            .clip(VodRatingBadgeShape)
                                            .background(VodScrimBadgeFill)
                                            .padding(horizontal = 5.dp, vertical = 4.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        BookmarkRibbonGlyph(
                                            tint = CinemaGlassDarkPalette.accent,
                                            size = 12.dp,
                                        )
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                if (showWatchedTick) {
                                    Text(
                                        text = "✓",
                                        color = CinemaGlassDarkPalette.accent,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        modifier = Modifier.clearAndSetSemantics { }
                                            .clip(VodRatingBadgeShape).background(VodScrimBadgeFill)
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                } else if (!isTv && rating.isNotBlank()) {
                                    Text(
                                        text = "★ $rating",
                                        color = VodScrimRatingGold,
                                        style = TabularTextStyle,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.clip(VodRatingBadgeShape).background(VodScrimBadgeFill)
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                        val label = if (showNextUpBadge) stringResource(Res.string.vod_next_up_badge) else badgeText
                        if (!label.isNullOrBlank()) {
                            Text(
                                text = label,
                                color = CinemaGlassDarkPalette.overlayText,
                                style = TabularTextStyle,
                                fontSize = if (isTv) 12.sp else 11.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clip(VodRatingBadgeShape).background(VodScrimBadgeFill)
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                if (wide && remainingMinutesText != null) {
                    Text(
                        text = remainingMinutesText,
                        color = CinemaGlassDarkPalette.overlayText,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                            .clip(VodRatingBadgeShape).background(VodScrimBadgeFill)
                            .padding(horizontal = 6.dp, vertical = 3.dp),
                    )
                }
                if (showProgressBar) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(4.dp)
                            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(progressFraction.coerceIn(0f, 1f), 0f..1f) }
                            .drawBehind {
                                drawRect(VodScrimTrack)
                                val w = (size.width * progressFraction.coerceIn(0f, 1f)).coerceAtLeast(0f)
                                if (w > 0f) {
                                    // Playback progress fills left-to-right to match Home and PlayerTimeline across locales.
                                    drawRect(
                                        color = CinemaGlassDarkPalette.accent,
                                        topLeft = Offset.Zero,
                                        size = Size(w, size.height),
                                    )
                                }
                            },
                    )
                }
            }
            // Transparent over DialbirdDoubleRingCard's own surface so TV cardFocused elevation shines through with zero overdraw.
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    color = palette.textPrimary,
                    fontSize = 14.sp,
                    lineHeight = if (tallScript) 21.sp else 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    minLines = if (isTv && !wide) 2 else 1,
                    maxLines = if (isTv && !wide) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (isTv && rating.isNotBlank()) {
                        listOfNotNull(subtitle.takeIf { it.isNotBlank() }, "★ $rating").joinToString(" · ")
                    } else subtitle.ifBlank { " " },
                    color = palette.textMuted,
                    fontSize = 12.sp,
                    lineHeight = if (tallScript) 18.sp else 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
