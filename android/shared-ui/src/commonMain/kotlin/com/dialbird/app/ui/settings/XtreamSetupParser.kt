package com.dialbird.app.ui.settings

import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.net.toParsedHttpUrlOrNull

internal class XtreamSetup(
    val server: String,
    val username: String,
    val password: String,
    val backup: String,
    val fallbacks: List<String> = emptyList(),
) {
    override fun toString() = "XtreamSetup([redacted])"
}

private val INLINE_SEMICOLON_SPLIT_RE = Regex(
    """;(?=\s*(?:account|username|user|login|password|pass|host\s*/\s*url|host\s+url|host|server\s+url|server|url|dns|private\s+domain\s+url|alternate\s+(?:private\s+domain\s+)?url|m3u\s+url|m3u|backup\s+(?:dns|url|server)|additional\s+information)\*?\s*:)""",
    RegexOption.IGNORE_CASE,
)
private val TRAILING_PAREN_NOTE_RE = Regex("""\s*\([^)]*\)\s*$""")
private val MULTI_SPACE_RE = Regex("""\s+""")
private val NUMBERED_LINK_LABEL_RE = Regex("""^link\s*\d+$""")
private val HEADER_PLACEHOLDER_RE = Regex("""^(?:xtrem[e]?\s*codes?\s*:?|premium\s+urls?)$""", RegexOption.IGNORE_CASE)
private fun orderLabel(name: String) = """(?:\*\*$name\*\*\\?\*?|$name\*?):"""
private val INLINE_ORDER_RE = Regex(
    orderLabel("username") + """ +(\S+) +""" + orderLabel("password") + """ (\S+) +""" +
        orderLabel("url") + """ +(\S+) +m3u +url: +(\S+)""",
    RegexOption.IGNORE_CASE,
)

// Pasting a formatted receipt can put all four fields on one line. Only unwrap a complete,
// unambiguous order. Never rewrite a password in a standalone label or follow a hidden link.
private fun splitInlineOrder(line: String): List<String>? {
    val trimmed = line.trim()
    if (!trimmed.startsWith("**Username", true) && !trimmed.startsWith("Username", true)) return null
    val (user, pass, server, playlist) = INLINE_ORDER_RE.matchEntire(trimmed)?.destructured ?: return null
    return listOf("Username: $user", "Password: $pass", "URL: $server", "M3U URL: $playlist")
}

private fun visibleOrderAddress(value: String): String? {
    if (!value.startsWith('[')) return value
    val separator = value.indexOf("](")
    if (separator <= 1 || !value.endsWith(')')) return null
    val visible = value.substring(1, separator)
    val target = value.substring(separator + 2, value.lastIndex).replace("\\&", "&")
    return visible.takeIf { it == target }
}

/** Parse one explicitly pasted order. Conflicting fields fail as a unit, with no partial fill. */
internal fun parseXtreamSetup(text: String): XtreamSetup? {
    if (text.length !in 1..16_384) return null
    val servers = mutableSetOf<String>()
    val explicitBackups = mutableSetOf<String>()
    val noVpnMirrors = LinkedHashSet<String>()
    val generalMirrors = LinkedHashSet<String>()
    val vpnOnlyMirrors = LinkedHashSet<String>()
    val usernames = mutableSetOf<String>()
    val passwords = mutableSetOf<String>()

    val logicalLines = ArrayList<String>()
    for (rawLine in text.lineSequence()) {
        val line = rawLine.trimStart().removePrefix("&#x20;")
        logicalLines += splitInlineOrder(line) ?: line.split(INLINE_SEMICOLON_SPLIT_RE)
    }

    val fields = ArrayList<Pair<String, String>>(logicalLines.size)
    for (raw in logicalLines) {
        val line = raw.dropWhile { !it.isLetterOrDigit() }
        if (':' !in line) continue
        val rawLabel = line.substringBefore(':')
        val label = MULTI_SPACE_RE.replace(rawLabel.trimEnd().trimEnd('*').trimEnd().lowercase(), " ")
        if (label == "additional information") break
        val value = when {
            label in setOf("http", "https", "http\\", "https\\") -> line
            label in setOf(
                "username", "user", "account", "login",
                "password", "pass",
                "url", "server", "server url", "dns",
                "host", "host url", "host/url",
                "private domain url",
                "m3u", "m3u url",
                "backup dns", "backup url", "backup server",
                "alternate url", "alternate private domain url",
                "url without vpn", "url work only with vpn", "url only with vpn",
            ) || NUMBERED_LINK_LABEL_RE.matches(label) -> line.substringAfter(':').removePrefix(" ")
            else -> continue
        }
        fields += label to value
    }

    // A single trailing backslash can be part of the password. Only interpret repeated
    // end-of-line markers on recognized fields as Markdown breaks.
    val markdownBreaks = fields.count { it.second.endsWith('\\') } >= 2
    for ((label, raw) in fields) {
        val value = if (markdownBreaks) raw.removeSuffix("\\") else raw
        when (label) {
            "username", "user", "account", "login" -> {
                usernames += value.trim()
                continue
            }
            "password", "pass" -> {
                if (value != value.trim()) return null
                passwords += value
                continue
            }
        }
        val trimmedValue = value.trim()
        // Reseller messages frequently place "Host/Url:XTREM CODE :" or "Host/Url:Premium URLs"
        // right before a list of LINK / URL lines; skip those empty section headers only.
        if (label in setOf("host", "host url", "host/url") &&
            (trimmedValue.isEmpty() || HEADER_PLACEHOLDER_RE.matches(trimmedValue))
        ) {
            continue
        }
        var address = (visibleOrderAddress(trimmedValue) ?: return null).let {
            if (it.startsWith("http\\://", true) || it.startsWith("https\\://", true)) it.replaceFirst("\\://", "://")
            else it
        }
        // Strip trailing parenthetical reseller notes such as "(avoid sharing with others please)".
        if (address.contains("://")) {
            address = TRAILING_PAREN_NOTE_RE.replace(address, "")
        }
        // Collapse repeated identical schemes (e.g. "https://https://example.invalid") while
        // still rejecting mixed schemes such as "http://https://...".
        address = StreamUrlResolver.collapseDuplicateHttpScheme(address)
        if (address.any { it.isWhitespace() } || '@' in address.substringBefore('?')) return null
        val url = address.toParsedHttpUrlOrNull() ?: return null
        if (url.fragment != null) return null
        val isExplicitBackup = label.startsWith("backup ")
        val isNoVpnMirror = label == "url without vpn"
        val isVpnOnlyMirror = label == "url work only with vpn" || label == "url only with vpn"
        val isMultiMirror = isNoVpnMirror || isVpnOnlyMirror ||
            label == "alternate url" || label == "alternate private domain url" ||
            NUMBERED_LINK_LABEL_RE.matches(label)
        if (url.encodedQuery != null || label.startsWith("m3u")) {
            val isXtreamCredEndpoint = url.encodedPath.endsWith("/get.php", ignoreCase = true) ||
                url.encodedPath.endsWith("/player_api.php", ignoreCase = true)
            if (isExplicitBackup || isMultiMirror || !isXtreamCredEndpoint) return null
            usernames += url.queryParameterValues("username").singleOrNull() ?: return null
            passwords += url.queryParameterValues("password").singleOrNull() ?: return null
        }
        val base = StreamUrlResolver.normalizeXtreamBaseUrl(url.newBuilder().query(null).build().toString())
        // Both fields are displayed in clear text. Reject unsafe hosts and embedded media logins.
        if (ConfigBackupCodec.urlMayContainCredentials(base)) return null
        when {
            isExplicitBackup -> {
                if (StreamUrlResolver.parseXtreamEditorFallbackUrls(base).singleOrNull() != base) return null
                explicitBackups += base
            }
            isNoVpnMirror -> {
                if (StreamUrlResolver.parseXtreamEditorFallbackUrls(base).singleOrNull() != base) return null
                noVpnMirrors += base
            }
            isVpnOnlyMirror -> {
                if (StreamUrlResolver.parseXtreamEditorFallbackUrls(base).singleOrNull() != base) return null
                vpnOnlyMirrors += base
            }
            isMultiMirror -> {
                if (StreamUrlResolver.parseXtreamEditorFallbackUrls(base).singleOrNull() != base) return null
                generalMirrors += base
            }
            else -> servers += base
        }
    }
    if (servers.size > 1 || explicitBackups.size > 1) return null
    val server = servers.singleOrNull()
        ?: noVpnMirrors.firstOrNull()
        ?: generalMirrors.firstOrNull()
        ?: vpnOnlyMirrors.firstOrNull()
        ?: return null
    val username = usernames.singleOrNull() ?: return null
    val password = passwords.singleOrNull() ?: return null
    if (username != username.trim() || username.isBlank() || password.isBlank()) return null
    if (username.any { it.isISOControl() } || password.any { it.isISOControl() }) return null
    val orderedMirrors = buildList {
        addAll(noVpnMirrors)
        addAll(explicitBackups)
        addAll(generalMirrors)
        addAll(vpnOnlyMirrors)
    }.filter { it != server }.distinct()
    return XtreamSetup(
        server = server,
        username = username,
        password = password,
        backup = orderedMirrors.firstOrNull().orEmpty(),
        fallbacks = orderedMirrors.drop(1),
    )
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
