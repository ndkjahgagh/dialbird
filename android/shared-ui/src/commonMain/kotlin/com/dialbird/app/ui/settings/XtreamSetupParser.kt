package com.dialbird.app.ui.settings

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.toParsedHttpUrlOrNull

internal class XtreamSetup(
    val server: String,
    val username: String,
    val password: String,
    val backup: String,
) {
    override fun toString() = "XtreamSetup([redacted])"
}

/** Parse one explicitly pasted order. Conflicting fields fail as a unit, with no partial fill. */
internal fun parseXtreamSetup(text: String): XtreamSetup? {
    if (text.length !in 1..16_384) return null
    val servers = mutableSetOf<String>()
    val backups = mutableSetOf<String>()
    val usernames = mutableSetOf<String>()
    val passwords = mutableSetOf<String>()

    val fields = text.lineSequence().mapNotNull { raw ->
        val line = raw.dropWhile { !it.isLetterOrDigit() }
        if (':' !in line) return@mapNotNull null
        val label = line.substringBefore(':').trimEnd().lowercase()
        val value = when (label) {
            "http", "https", "http\\", "https\\" -> line
            "username", "password", "url", "server", "server url", "dns", "m3u", "m3u url",
            "backup dns", "backup url", "backup server" -> line.substringAfter(':').removePrefix(" ")
            else -> return@mapNotNull null
        }
        label to value
    }.toList()
    // A single trailing backslash can be part of the password. Only interpret repeated
    // end-of-line markers on recognized fields as Markdown breaks.
    val markdownBreaks = fields.count { it.second.endsWith('\\') } >= 2
    for ((label, raw) in fields) {
        val value = if (markdownBreaks) raw.removeSuffix("\\") else raw
        when (label) {
            "username" -> { usernames += value.trim(); continue }
            "password" -> {
                if (value != value.trim()) return null
                passwords += value
                continue
            }
        }
        val address = value.trim().let {
            if (it.startsWith("http\\://", true) || it.startsWith("https\\://", true)) it.replaceFirst("\\://", "://")
            else it
        }
        if (address.any { it.isWhitespace() } || '@' in address.substringBefore('?')) return null
        val url = address.toParsedHttpUrlOrNull() ?: return null
        if (url.fragment != null) return null
        val backup = label.startsWith("backup ")
        if (url.encodedQuery != null || label.startsWith("m3u")) {
            val isXtreamCredEndpoint = url.encodedPath.endsWith("/get.php", ignoreCase = true) ||
                url.encodedPath.endsWith("/player_api.php", ignoreCase = true)
            if (backup || !isXtreamCredEndpoint) return null
            usernames += url.queryParameterValues("username").singleOrNull() ?: return null
            passwords += url.queryParameterValues("password").singleOrNull() ?: return null
        }
        val base = StreamUrlResolver.normalizeXtreamBaseUrl(url.newBuilder().query(null).build().toString())
        // Both fields are displayed in clear text. Reject unsafe hosts and embedded media logins.
        if (ConfigBackupCodec.urlMayContainCredentials(base)) return null
        if (backup) {
            if (StreamUrlResolver.parseXtreamEditorFallbackUrls(base).singleOrNull() != base) return null
            backups += base
        } else {
            servers += base
        }
    }
    val server = servers.singleOrNull() ?: return null
    val username = usernames.singleOrNull() ?: return null
    val password = passwords.singleOrNull() ?: return null
    if (backups.size > 1 || username != username.trim() || username.isBlank() || password.isBlank()) return null
    if (username.any { it.isISOControl() } || password.any { it.isISOControl() }) return null
    return XtreamSetup(server, username, password, backups.singleOrNull()?.takeUnless { it == server }.orEmpty())
}

internal fun parseXtreamMirrorInputs(raw: String): List<String> =
    StreamUrlResolver.parseXtreamEditorFallbackUrls(raw)
        .asSequence()
        .map { StreamUrlResolver.normalizeXtreamBaseUrl(it) }
        .filter { it.isNotEmpty() }
        .distinct()
        .toList()

internal fun formatXtreamMirrorInputs(
    backupUrl: String,
    fallbackUrls: List<String>,
): String = buildList {
    add(backupUrl)
    addAll(fallbackUrls)
}
    .asSequence()
    .map { StreamUrlResolver.normalizeXtreamBaseUrl(it) }
    .filter { it.isNotEmpty() }
    .distinct()
    .joinToString(", ")

internal fun resolveCleanXtreamMirrorsForSave(
    rawMirrors: String,
    primaryBaseUrl: String,
): List<String> {
    val cleanPrimary = StreamUrlResolver.normalizeXtreamBaseUrl(primaryBaseUrl)
    return parseXtreamMirrorInputs(rawMirrors)
        .filter { it != cleanPrimary }
        .distinct()
}

internal fun shouldAutoClearUneditedXtreamMirrors(
    hasExistingSource: Boolean,
    xtreamMirrorsEditedByUser: Boolean,
    savedPrimaryUrl: String,
    savedUsername: String,
    savedPassword: String,
    nextPrimaryUrl: String,
    nextUsername: String,
    nextPassword: String,
): Boolean {
    if (!hasExistingSource || xtreamMirrorsEditedByUser) return false
    val prevPrimary = StreamUrlResolver.normalizeXtreamBaseUrl(savedPrimaryUrl)
    val nextPrimary = StreamUrlResolver.normalizeXtreamBaseUrl(nextPrimaryUrl)
    return nextPrimary != prevPrimary ||
        nextUsername.trim() != savedUsername.trim() ||
        nextPassword != savedPassword
}
