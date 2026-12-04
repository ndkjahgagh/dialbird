package com.dialbird.app.data.db

import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SmbDvrConfig
import kotlinx.datetime.Clock

internal actual fun currentEpochMillis(): Long = Clock.System.now().toEpochMilliseconds()

internal actual fun generateUuid(): String = PlatformCrypto.generateUuid()

internal actual fun computeSmbTargetId(config: SmbDvrConfig): String? =
    computeSmbTargetIdCommon(config)

private val SMB_FORBIDDEN_PATH_CHARS = Regex("""[*?"<>|:\u0000-\u001F]""")
private const val SMB_HEX = "0123456789abcdef"

internal fun computeSmbTargetIdCommon(config: SmbDvrConfig): String? {
    var trimmedHost = config.host.trim()
    if (trimmedHost.isEmpty()) return null
    if (trimmedHost.any { it.isWhitespace() || it.code < 0x20 } ||
        '/' in trimmedHost || '\\' in trimmedHost || '@' in trimmedHost || '?' in trimmedHost || '#' in trimmedHost
    ) {
        return null
    }
    var port = 445
    if (trimmedHost.startsWith("[")) {
        val closeIdx = trimmedHost.indexOf(']')
        if (closeIdx <= 1) return null
        val inside = trimmedHost.substring(1, closeIdx)
        val tail = trimmedHost.substring(closeIdx + 1)
        if (tail.isNotEmpty()) {
            if (!tail.startsWith(":")) return null
            port = tail.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        }
        trimmedHost = inside
    } else {
        val firstColon = trimmedHost.indexOf(':')
        val lastColon = trimmedHost.lastIndexOf(':')
        if (firstColon > 0 && firstColon == lastColon) {
            val parsedPort = trimmedHost.substring(lastColon + 1).toIntOrNull()
            if (parsedPort != null && parsedPort in 1..65535) {
                port = parsedPort
                trimmedHost = trimmedHost.substring(0, lastColon)
            } else {
                return null
            }
        }
    }
    val zoneIdx = trimmedHost.indexOf('%')
    if (zoneIdx >= 0) trimmedHost = trimmedHost.substring(0, zoneIdx)
    while (trimmedHost.endsWith('.')) trimmedHost = trimmedHost.dropLast(1)
    val canonicalHost = trimmedHost.lowercase()
    if (canonicalHost.isEmpty()) return null

    val cleanShare = config.share.trim().trim('/', '\\')
    if (cleanShare.isEmpty() || cleanShare.length > 80) return null
    if (cleanShare == "." || cleanShare == ".." || ".." in cleanShare) return null
    if ('/' in cleanShare || '\\' in cleanShare) return null
    if (SMB_FORBIDDEN_PATH_CHARS.containsMatchIn(cleanShare)) return null

    val canonical = "$canonicalHost:$port/${cleanShare.lowercase()}"
    val digest = PlatformCrypto.sha256(canonical.encodeToByteArray())
    return buildString(32) {
        for (i in 0 until 16) {
            val v = digest[i].toInt() and 0xFF
            append(SMB_HEX[v ushr 4])
            append(SMB_HEX[v and 0x0F])
        }
    }
}
