package com.dialbird.app.player

import android.content.Context
import android.content.Intent
import androidx.annotation.StringRes
import androidx.core.net.toUri
import com.dialbird.app.R
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.i18n.AppLocaleContext

/**
 * Safely hands off a resolved IPTV / catch-up / replay stream URL + headers to an installed
 * third-party video player (VLC, MX Player, Nova, Just Player, etc.) when requested by the user.
 */
object ExternalPlayerLauncher {
    enum class Result(@StringRes val messageRes: Int?) {
        LAUNCHED(null),
        INVALID_STREAM(R.string.err_external_invalid_stream),
        INSECURE_CREDENTIALS(R.string.err_external_insecure_creds),
        UNAVAILABLE(R.string.err_external_unavailable);

        fun resolveMessage(context: Context): String? =
            messageRes?.let { AppLocaleContext.wrap(context).getString(it) }
    }

    fun launchExternalPlayer(
        context: Context,
        request: ResolvedPlaybackRequest,
        title: String,
    ): Result {
        val uri = runCatching { request.url.toUri() }.getOrNull() ?: return Result.INVALID_STREAM
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return Result.INVALID_STREAM
        if (!StreamUrlResolver.isCredentialSafeTransport(request.url, request.headers.isNotEmpty())) {
            return Result.INSECURE_CREDENTIALS
        }

        val headerPairs = ArrayList<String>()
        val ua = request.userAgent.ifBlank { StreamUrlResolver.DEFAULT_USER_AGENT }
        headerPairs.add("User-Agent")
        headerPairs.add(ua)
        for ((k, v) in request.headers) {
            if (k.isNotBlank() && v.isNotBlank()) {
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
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooserTitle = AppLocaleContext.wrap(context).getString(R.string.player_external_chooser_title)
        val chooser = Intent.createChooser(viewIntent, chooserTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(chooser)
            Result.LAUNCHED
        }.getOrDefault(Result.UNAVAILABLE)
    }
}
