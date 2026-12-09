package com.dialbird.app.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.core.net.toUri
import com.dialbird.app.R
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.i18n.AppLocaleContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.InetAddress
import java.util.Locale

/**
 * Safely hands off a resolved IPTV / catch-up / replay stream URL + headers to an installed
 * third-party video player (VLC, MX Player, Nova, Just Player, etc.) when requested by the user.
 */
object ExternalPlayerLauncher {
    /**
     * Implemented by [com.dialbird.app.MainActivity] so external player handoffs can be launched
     * via `ActivityResultContracts.StartActivityForResult` without `FLAG_ACTIVITY_NEW_TASK`.
     */
    interface ExternalPlayerResultHost {
        fun launchExternalPlayerForResult(intent: Intent): Boolean
    }

    data class ExternalPlayerPlaybackResult(
        val positionMs: Long,
        val durationMs: Long,
        val completed: Boolean,
        val endBy: String = "",
    )

    enum class Result(@StringRes val messageRes: Int?) {
        LAUNCHED(null),
        INVALID_STREAM(R.string.err_external_invalid_stream),
        INSECURE_CREDENTIALS(R.string.err_external_insecure_creds),
        BLOCKED_DESTINATION(R.string.cast_reject_dns_blocked),
        UNAVAILABLE(R.string.err_external_unavailable),
        DISCLOSURE_REQUIRED(R.string.err_external_disclosure_required);

        fun resolveMessage(context: Context): String? =
            messageRes?.let { AppLocaleContext.wrap(context).getString(it) }
    }

    /**
     * Persisted "don't show again" flag (in `dialbird_prefs`) set when the user accepts the one-time
     * disclosure that the chosen app receives the full stream address, including provider logins.
     */
    const val PREF_DISCLOSURE_ACK = "external_player_warning_ack"

    /**
     * Pure gate: the stream URL (which for Xtream providers embeds username/password in the path) and
     * headers may only be handed to a third-party app after the disclosure was acknowledged.
     */
    fun disclosureGate(acknowledged: Boolean): Result? =
        if (acknowledged) null else Result.DISCLOSURE_REQUIRED

    fun isDisclosureAcknowledged(context: Context): Boolean = runCatching {
        context.applicationContext
            .getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
            .getBoolean(PREF_DISCLOSURE_ACK, false)
    }.getOrDefault(false)

    /**
     * Sender-side transport & DNS destination verification before delegating a materialized stream
     * URL to an external player app. Call on [kotlinx.coroutines.Dispatchers.IO].
     */
    fun validateDestination(
        request: ResolvedPlaybackRequest,
        dnsLookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ): Result? {
        val trimmed = request.url.trim()
        if (!StreamUrlResolver.isSafeHttpUrl(trimmed)) return Result.INVALID_STREAM
        val parsed = trimmed.toHttpUrlOrNull() ?: return Result.INVALID_STREAM
        val canonicalUrl = parsed.toString()
        val hasPrivateHeaders = StreamUrlResolver.headersContainSensitiveMaterial(request.headers)
        if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(
                raw = canonicalUrl,
                hasPrivateHeaders = hasPrivateHeaders,
            )
        ) {
            return Result.INSECURE_CREDENTIALS
        }
        val addrs = try {
            dnsLookup(parsed.host)
        } catch (t: Throwable) {
            if (t is java.util.concurrent.CancellationException ||
                t.javaClass.name == "android.os.NetworkOnMainThreadException"
            ) {
                throw t
            }
            null
        }
        if (addrs == null || addrs.isEmpty()) return Result.BLOCKED_DESTINATION
        if (addrs.any { StreamUrlResolver.isBlockedSpecialAddress(it) || StreamUrlResolver.isEmbeddedIpv4Address(it) }) {
            return Result.BLOCKED_DESTINATION
        }
        if (!request.allowPrivateLan && addrs.any { StreamUrlResolver.isPrivateLanAddress(it) }) {
            return Result.BLOCKED_DESTINATION
        }
        return null
    }

    fun launchExternalPlayer(
        context: Context,
        request: ResolvedPlaybackRequest,
        title: String,
        dnsPreValidated: Boolean = false,
    ): Result {
        // Defence in depth: every UI entry point shows the one-time disclosure first; refuse to hand
        // credentials to another app if a caller ever skips it.
        disclosureGate(isDisclosureAcknowledged(context))?.let { return it }
        StreamUrlResolver.hydrateStrictHttpsPref(context)
        val trimmed = request.url.trim()
        if (!StreamUrlResolver.isSafeHttpUrl(trimmed)) return Result.INVALID_STREAM
        val parsedHttp = trimmed.toHttpUrlOrNull() ?: return Result.INVALID_STREAM
        val canonicalUrl = parsedHttp.toString()
        val uri = runCatching { canonicalUrl.toUri() }.getOrNull() ?: return Result.INVALID_STREAM
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "http" && scheme != "https") return Result.INVALID_STREAM
        val uriHost = uri.host.orEmpty().removeSurrounding("[", "]")
        if (!uriHost.equals(parsedHttp.host, ignoreCase = true)) return Result.INVALID_STREAM
        val hasPrivateHeaders = StreamUrlResolver.headersContainSensitiveMaterial(request.headers)
        if (!StreamUrlResolver.isSafePlaybackOrProviderTransport(canonicalUrl, hasPrivateHeaders = hasPrivateHeaders)) {
            return Result.INSECURE_CREDENTIALS
        }
        if (!dnsPreValidated) {
            validateDestination(request.copy(url = canonicalUrl))?.let { return it }
        }

        val headerPairs = ArrayList<String>()
        val ua = request.headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }
            ?: request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        headerPairs.add("User-Agent")
        headerPairs.add(ua)
        for ((k, v) in request.headers) {
            if (k.isNotBlank() && v.isNotBlank() && !k.equals("User-Agent", ignoreCase = true)) {
                headerPairs.add(k)
                headerPairs.add(v)
            }
        }
        val headersArray = headerPairs.toTypedArray()

        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/*")
            putExtra("title", title)
            putExtra("headers", headersArray)
            putExtra("secure_uri", true)
            putExtra("return_result", true)
            putExtra("from_start", false)
            if (context !is ExternalPlayerResultHost) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        if (viewIntent.resolveActivity(context.packageManager) == null) {
            return Result.UNAVAILABLE
        }
        val chooserTitle = AppLocaleContext.wrap(context).getString(R.string.player_external_chooser_title)
        val chooser = Intent.createChooser(viewIntent, chooserTitle).apply {
            if (context !is ExternalPlayerResultHost) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
            } else {
                addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
            }
        }
        if (context is ExternalPlayerResultHost) {
            if (context.launchExternalPlayerForResult(chooser)) {
                return Result.LAUNCHED
            }
        }
        return runCatching {
            viewIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            Result.LAUNCHED
        }.getOrDefault(Result.UNAVAILABLE)
    }

    /**
     * Parses playback position/duration/completion extras returned by MX Player, VLC, Kodi, Nova,
     * and Just Player when launched for result.
     */
    fun parseActivityResult(resultCode: Int, data: Intent?): ExternalPlayerPlaybackResult? {
        if (data == null) return null
        @Suppress("DEPRECATION")
        val extras = data.extras ?: return null
        val endBy = extras.getString("end_by")
        val positionRaw = extras.get("position")
            ?: extras.get("extra_position")
            ?: extras.get("playback_position")
        val durationRaw = extras.get("duration")
            ?: extras.get("extra_duration")
            ?: extras.get("playback_duration")
        return parseResultExtras(
            resultCode = resultCode,
            endBy = endBy,
            positionRaw = positionRaw,
            durationRaw = durationRaw,
        )
    }

    internal fun parseResultExtras(
        resultCode: Int,
        endBy: String?,
        positionRaw: Any?,
        durationRaw: Any?,
    ): ExternalPlayerPlaybackResult? {
        val cleanEndBy = endBy?.trim().orEmpty()
        val parsedPos = parseMillisValue(positionRaw)
        val parsedDur = parseMillisValue(durationRaw) ?: 0L
        if (cleanEndBy.equals("error", ignoreCase = true) && parsedPos == null) {
            return null
        }
        val completedByFlag = cleanEndBy.equals("playback_completion", ignoreCase = true) ||
            cleanEndBy.equals("completed", ignoreCase = true) ||
            cleanEndBy.equals("complete", ignoreCase = true)
        if (parsedPos == null && !completedByFlag && cleanEndBy.isEmpty()) {
            return null
        }
        val effectivePos = (parsedPos ?: if (completedByFlag) parsedDur else 0L).coerceAtLeast(0L)
        val safeDur = parsedDur.coerceAtLeast(0L)
        val completed = completedByFlag ||
            (safeDur > 0L && (effectivePos.coerceIn(0L, safeDur) * 100L) / safeDur >= 95L)
        return ExternalPlayerPlaybackResult(
            positionMs = if (completed && safeDur > 0L) safeDur else effectivePos,
            durationMs = safeDur,
            completed = completed,
            endBy = cleanEndBy,
        )
    }

    private fun parseMillisValue(raw: Any?): Long? = when (raw) {
        is Number -> raw.toLong().takeIf { it >= 0L }
        is String -> raw.trim().toLongOrNull()?.takeIf { it >= 0L }
        else -> null
    }
}
