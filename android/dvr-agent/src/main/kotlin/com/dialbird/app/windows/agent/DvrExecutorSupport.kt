package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.Native
import com.sun.jna.win32.StdCallLibrary
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Redacts provider credentials, URL userinfo, query tokens, opaque path tokens, and Xtream
 * credential paths from DVR agent diagnostics and logs.
 */
internal object DvrSecretRedactor {
    private val BASIC_AUTH_URL_RE = Regex("""(https?://)([^/@\s]+)@""", RegexOption.IGNORE_CASE)
    private val SENSITIVE_QUERY_PARAM_RE = Regex(
        """([?&](?:username|user|u|password|pass|pwd|token|tok|access_token|auth_token|auth|apikey|api_key|key|secret|mac|session|session_id|sessionid|sid|jwt|signature|sig|x-plex-token|x-emby-token|x-auth-token)=)([^&#\s"']+)""",
        RegexOption.IGNORE_CASE,
    )
    private val OPAQUE_PATH_TOKEN_RE = Regex(
        """(https?://[^\s"'?#]+?/)([A-Fa-f0-9]{16,}|(?=[^\s/]*[A-Za-z])(?=[^\s/]*\d)[A-Za-z0-9_\-]{16,})(?=/|\?|$)""",
        RegexOption.IGNORE_CASE,
    )
    private val XTREAM_CREDENTIAL_PATH = Regex("""(?i)/(?:live|movie|series|timeshift)/[^/\s]+/[^/\s]+/""")

    fun redactUrlAndSecrets(text: String, secrets: SourceSecrets? = null): String {
        if (text.isEmpty()) return ""
        var out = if (secrets != null) {
            StreamUrlResolver.redactSecretsForLog(text, secrets)
        } else {
            text
        }
        out = BASIC_AUTH_URL_RE.replace(out) { mr -> "${mr.groupValues[1]}***@" }
        out = SENSITIVE_QUERY_PARAM_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
        out = OPAQUE_PATH_TOKEN_RE.replace(out) { mr -> "${mr.groupValues[1]}***" }
        return XTREAM_CREDENTIAL_PATH.replace(out, "/[redacted]/")
    }
}

/**
 * Prevents system idle sleep while a headless DVR recording capture is running on
 * Windows (`SetThreadExecutionState`), Linux (`systemd-inhibit`), or macOS (`caffeinate`).
 */
internal object DvrSleepInhibitor {
    private const val WIN_ES_SYSTEM_REQUIRED = 0x00000001
    private const val WIN_ES_CONTINUOUS = 0x80000000.toInt()

    private interface Kernel32SleepLibrary : StdCallLibrary {
        fun SetThreadExecutionState(esFlags: Int): Int
    }

    private fun destroyProcessTreeForcibly(process: Process) {
        val descendants = runCatching { process.toHandle().descendants().toList() }.getOrElse { emptyList() }
        for (child in descendants.asReversed()) {
            if (child.isAlive) runCatching { child.destroyForcibly() }
        }
        runCatching { process.destroyForcibly() }
        val wasInterrupted = Thread.interrupted()
        try {
            process.waitFor(500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun acquire(recordingId: String): Closeable? = runCatching {
        when (detectDesktopOs()) {
            DesktopOs.WINDOWS -> {
                val kernel32 = Native.load("kernel32", Kernel32SleepLibrary::class.java)
                val ready = CountDownLatch(1)
                val release = CountDownLatch(1)
                val thread = Thread({
                    try {
                        kernel32.SetThreadExecutionState(WIN_ES_CONTINUOUS or WIN_ES_SYSTEM_REQUIRED)
                    } finally {
                        ready.countDown()
                    }
                    try {
                        release.await()
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    } finally {
                        runCatching { kernel32.SetThreadExecutionState(WIN_ES_CONTINUOUS) }
                    }
                }, "dialbird-sleep-inhibit-$recordingId").apply {
                    isDaemon = true
                    start()
                }
                try {
                    ready.await(500L, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                Closeable {
                    release.countDown()
                    try {
                        thread.join(500L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                }
            }
            DesktopOs.LINUX -> {
                val process = ProcessBuilder(
                    "systemd-inhibit",
                    "--what=idle:sleep",
                    "--who=Dialbird DVR",
                    "--why=DVR recording in progress",
                    "--mode=block",
                    "cat",
                )
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                Closeable {
                    runCatching { process.outputStream.close() }
                    val exited = try {
                        process.waitFor(500L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        false
                    }
                    if (!exited) {
                        destroyProcessTreeForcibly(process)
                    }
                    runCatching { process.inputStream.close() }
                    runCatching { process.errorStream.close() }
                }
            }
            DesktopOs.MACOS -> {
                val pid = ProcessHandle.current().pid().toString()
                val process = ProcessBuilder("caffeinate", "-i", "-w", pid)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                runCatching { process.outputStream.close() }
                Closeable {
                    runCatching { process.destroy() }
                    val exited = try {
                        process.waitFor(500L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        false
                    }
                    if (!exited) {
                        destroyProcessTreeForcibly(process)
                    }
                    runCatching { process.inputStream.close() }
                    runCatching { process.errorStream.close() }
                }
            }
        }
    }.getOrNull()
}
