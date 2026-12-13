package com.dialbird.app.vm.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.security.SecureRandom
import java.util.Locale

internal actual val vmIoDispatcher: CoroutineDispatcher = Dispatchers.IO

internal actual fun platformActiveLocaleTag(): String = Locale.getDefault().toLanguageTag()

internal actual val runtimePlatformName: String = System.getProperty("os.name").orEmpty().ifBlank { "JVM" }

private val linuxProcBootToken: Int? by lazy {
    val bootIdFile = File("/proc/sys/kernel/random/boot_id")
    val uptimeFile = File("/proc/uptime")
    if (!bootIdFile.isFile || !uptimeFile.isFile) return@lazy null
    val bootId = runCatching { bootIdFile.readText(Charsets.UTF_8).trim() }.getOrNull().orEmpty()
    val uptimeMs = readLinuxProcUptimeMs()
    if (bootId.isEmpty() || uptimeMs == null) return@lazy null
    var hash = 0x811C9DC5.toInt()
    for (ch in bootId) {
        hash = (hash xor ch.code) * 0x01000193
    }
    (hash and 0x7FFF_FFFF).let { if (it == 0) 1 else it }
}

private val jvmProcessBootToken: Int by lazy {
    SecureRandom().nextInt(Int.MAX_VALUE - 1) + 1
}

private fun readLinuxProcUptimeMs(): Long? = runCatching {
    val text = File("/proc/uptime").readText(Charsets.UTF_8).trim()
    val seconds = text.substringBefore(' ').toDoubleOrNull() ?: return@runCatching null
    if (!seconds.isFinite() || seconds < 0.0) return@runCatching null
    (seconds * 1000.0).toLong()
}.getOrNull()

internal actual fun platformOsElapsedRealtimeMs(): Long {
    if (linuxProcBootToken != null) {
        readLinuxProcUptimeMs()?.let { return it }
    }
    return vmElapsedRealtimeMs()
}

internal actual fun platformOsBootCount(): Int =
    linuxProcBootToken ?: jvmProcessBootToken
