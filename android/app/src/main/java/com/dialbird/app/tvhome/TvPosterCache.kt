package com.dialbird.app.tvhome

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import androidx.core.net.toUri
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.ingest.LanArtworkOriginPolicy
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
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
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * Guarded poster fetching, WebP re-encoding, per-install HMAC filename derivation, and LRU cache
 * management for Android TV Home and Watch Next cards.
 */
internal object TvPosterCache {
    private val SENSITIVE_QUERY_KEYS = setOf("token", "password", "pass", "pwd", "username", "user", "key", "auth", "apikey")
    private const val POSTER_FAILURE_TTL_MS = 6L * 60L * 60L * 1000L
    private const val MAX_POSTER_DOWNLOAD_BYTES = 2L * 1024L * 1024L
    private const val MAX_ENCODED_POSTER_BYTES = 512L * 1024L
    // F7: Keep Android TV Home cards sharp (16:9 wide backgrounds/stills) instead of 256 px thumbnails.
    private const val MAX_POSTER_WIDTH = 640
    private const val MAX_POSTER_HEIGHT = 360
    private const val MAX_CACHED_POSTERS = 160
    private const val MAX_POSTER_CACHE_TOTAL_BYTES = 8L * 1024L * 1024L

    // Per-install HMAC key for poster file names. Lives in its own app-private prefs file;
    // sharedprefs are excluded from cloud backup and device transfer (data_extraction_rules.xml,
    // allowBackup=false), so the key never leaves this install.
    private const val POSTER_SECRET_PREFS_NAME = "dialbird_tvhome_private"
    private const val PREF_POSTER_NAME_SECRET = "tv_poster_name_hmac_key"

    private val failedPosterUrls = ConcurrentHashMap<String, Long>()
    @Volatile private var posterNameSecret: ByteArray? = null
    private val posterDiskLock = Any()

    private val posterHttpClient by lazy { buildPosterClient() }

    internal fun buildPosterClient(dns: okhttp3.Dns? = null): okhttp3.OkHttpClient {
        return IptvHttpClient.createGuardedClient(
            upstreamDns = dns,
            defaultAllowPrivateLan = false,
            blockHttpsToHttpDowngrade = true,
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

    fun defaultBannerUri(context: Context): Uri =
        Uri.Builder()
            .scheme(ContentResolver.SCHEME_ANDROID_RESOURCE)
            .authority(context.packageName)
            .appendPath("drawable")
            .appendPath("dialbird_banner")
            .build()

    fun ensurePosterNamingMigrated(context: Context): Boolean = synchronized(posterDiskLock) {
        val appContext = context.applicationContext
        if (posterNameSecret != null) return@synchronized false
        val hadKey = TvPosterFileNaming.decodeSecret(
            appContext.getSharedPreferences(POSTER_SECRET_PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_POSTER_NAME_SECRET, null),
        ) != null
        posterNamingSecret(appContext) != null && !hadKey
    }

    private fun posterNamingSecret(context: Context): ByteArray? {
        posterNameSecret?.let { return it }
        return synchronized(posterDiskLock) {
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
            TvPreviewChannelPublisher.invalidateHomeHash()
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

    private data class PosterCandidate(
        val clean: String,
        val fileName: String,
        val lanPin: LanArtworkOriginPolicy.Pin?,
    )

    fun posterUrlAdmission(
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

    private fun posterDownloadUrl(candidate: PosterCandidate, fallback: Uri): String? {
        if (candidate.lanPin != null) return candidate.clean
        val validated = safePosterUri(candidate.clean, fallback)
        return if (validated == fallback) null else validated.toString()
    }

    private fun buildPosterRequest(urlStr: String, lanPin: LanArtworkOriginPolicy.Pin?): Request {
        val builder = Request.Builder()
            .url(urlStr)
            .header("User-Agent", StreamUrlResolver.DEFAULT_USER_AGENT)
            .header("Accept", "image/*")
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

    internal fun readPosterResponse(response: Response): ByteArray? {
        if (response.code != 200 || response.header("Content-Range") != null) return null
        val body = response.body
        val contentType = body.contentType()
        // Some IPTV servers omit MIME or send a generic binary type. The image decoder
        // is still authoritative, and no original network bytes are persisted.
        if (contentType != null && contentType.type != "image" &&
            !(contentType.type == "application" && contentType.subtype == "octet-stream")
        ) return null
        val length = body.contentLength()
        if (length == 0L || length > MAX_POSTER_DOWNLOAD_BYTES) return null
        val source = body.source()
        if (source.request(MAX_POSTER_DOWNLOAD_BYTES + 1L)) return null
        return source.readByteArray().takeIf { it.isNotEmpty() && (length < 0L || length == it.size.toLong()) }
    }

    internal fun posterTargetSize(width: Int, height: Int): Pair<Int, Int> {
        require(width > 0 && height > 0)
        val scale = minOf(1.0, MAX_POSTER_WIDTH.toDouble() / width, MAX_POSTER_HEIGHT.toDouble() / height)
        return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
    }

    internal fun decodePoster(bytes: ByteArray): Bitmap {
        require(bytes.size.toLong() in 1..MAX_POSTER_DOWNLOAD_BYTES)
        // ImageDecoder (API 28+) applies EXIF orientation, including mirrored variants,
        // before reporting the display dimensions. Bound the allocation at decode time.
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            val (w, h) = posterTargetSize(info.size.width, info.size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
            decoder.setTargetSize(w, h)
            decoder.setOnPartialImageListener { false }
        }
    }

    private fun touchCachedPoster(file: File, nowMs: Long): Boolean = synchronized(posterDiskLock) {
        if (!file.isFile || file.length() !in 1..MAX_ENCODED_POSTER_BYTES) return@synchronized false
        file.setLastModified(nowMs)
        true
    }

    fun clearPosterFailures() = failedPosterUrls.clear()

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
                    val data = runCatching { response.use(::readPosterResponse) }.getOrNull()
                    if (cont.isActive) cont.resume(data)
                }
            })
        }

    suspend fun preResolvePosterUris(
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
            if (touchCachedPoster(target, nowMs)) {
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
            context.applicationContext.getSharedPreferences(TvHomeChannelPublisher.PREFS_NAME, Context.MODE_PRIVATE),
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
                                deferPruning = true,
                            )
                            if (resolved == fallback) recordPosterFailure(clean)
                            clean to resolved
                        }
                    }.awaitAll().forEach { (k, v) -> result[k] = v }
                    synchronized(posterDiskLock) { prunePosterCacheLru(cacheDir) }
                }
            }
        }
        return result
    }

    fun resolveCachedPosterUri(
        context: Context,
        rawUrl: String?,
        fallback: Uri,
        preResolved: Map<String, Uri> = emptyMap(),
        cacheOnly: Boolean = false,
        preDownloadedBytes: ByteArray? = null,
        preValidatedUrl: String? = null,
        deferPruning: Boolean = false,
    ): Uri {
        val candidate = preCheckPosterSyntaxAndFileName(context, rawUrl) ?: return fallback
        val (clean, fileName) = candidate
        if (preResolved[clean] == fallback) return fallback
        val cacheDir = TvPosterContentProvider.posterCacheDir(context)
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val target = File(cacheDir, fileName)
        if (touchCachedPoster(target, System.currentTimeMillis())) {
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
            posterHttpClient.newCall(req).execute().use(::readPosterResponse)
        }.getOrNull() ?: run {
            recordPosterFailure(clean)
            return fallback
        }
        if (bytes.isEmpty()) return fallback
        val written = runCatching {
            val tmp = File.createTempFile("$fileName.", ".tmp", cacheDir)
            var bitmap: Bitmap? = null
            try {
                val finalBmp = decodePoster(bytes)
                bitmap = finalBmp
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
                    if (touchCachedPoster(target, System.currentTimeMillis())) {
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
                    if (!deferPruning) prunePosterCacheLru(cacheDir)
                    true
                }
            } finally {
                bitmap?.recycle()
                if (tmp.exists()) tmp.delete()
            }
        }.getOrDefault(false)
        return if (written) TvPosterContentProvider.uriFor(context, fileName) else fallback
    }

    internal fun prunePosterCacheLru(cacheDir: File) {
        val files = cacheDir.listFiles { f ->
            f.isFile && f.name.endsWith(".webp") && f.name != "fallback_banner.webp"
        }.orEmpty()
        if (files.isEmpty()) return
        val sorted = files.map { Triple(it, it.lastModified(), it.length().coerceAtLeast(0L)) }
            .sortedByDescending { it.second }
        var keptCount = 0
        var keptBytes = 0L
        for ((file, _, size) in sorted) {
            if (keptCount < MAX_CACHED_POSTERS && keptBytes + size <= MAX_POSTER_CACHE_TOTAL_BYTES) {
                keptCount++
                keptBytes += size
            } else {
                runCatching { file.delete() }
            }
        }
    }

    fun safePosterUri(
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
        return runCatching { clean.toUri() }.getOrDefault(fallback)
    }
}
