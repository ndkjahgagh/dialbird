package com.dialbird.app.data.desktop

import com.dialbird.app.DialbirdBuildConstants
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import java.io.Closeable
import java.io.File
import java.io.OutputStream
import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.Charset
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.logging.ConsoleHandler
import java.util.logging.FileHandler
import java.util.logging.Formatter
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger

/**
 * Persistent diagnostics for the packaged desktop app and the DVR agent.
 *
 * jpackage launchers are GUI-subsystem executables, so stdout/stderr go nowhere. [install] wires:
 * - a size-rotating `java.util.logging` [FileHandler] at `<dataDir>/Logs/<baseName>-<generation>.log`
 *   (generation 0 is the newest file) on the root logger, which also receives SLF4J output through
 *   the desktop-only `slf4j-jdk14` binding;
 * - a tee of [System.err] so the existing `System.err.println` diagnostics reach the log file while
 *   still reaching a console when one is attached. The tee forwards redacted, line-buffered text: for the DVR agent
 *   the "console" is a persistent sink (the launcher's redirect file, launchd's `StandardErrorPath`, journald);
 * - a default uncaught-exception handler that records crashes (with stack traces) before delegating.
 *
 * Every formatted line passes through the credential redactor before it is written, to the log file and to the
 * original stderr alike.
 */
object DesktopDiagnosticsLogging {
    const val DESKTOP_LOG_BASE_NAME = "desktop"
    /** Prefix shared by every DVR agent log family (see [AGENT_DAEMON_LOG_BASE_NAME], [agentWorkerLogBaseName]). */
    const val AGENT_LOG_BASE_NAME = "dvr-agent"

    /**
     * The long-lived `--daemon` gets its own log family so the short-lived `--record` / `--recover` workers it and
     * the OS scheduler spawn never contend for (and fork `.log.1` copies of) the daemon's rotating files.
     */
    const val AGENT_DAEMON_LOG_BASE_NAME = "$AGENT_LOG_BASE_NAME-daemon"
    const val DEFAULT_LIMIT_BYTES = 2 * 1024 * 1024
    const val DEFAULT_FILE_COUNT = 5

    /** Workers are short-lived and may run concurrently (one per capture): smaller, bounded rotation. */
    const val WORKER_LIMIT_BYTES = 1024 * 1024
    const val WORKER_FILE_COUNT = 3

    /** `dvr-agent-worker-<mode>` (`record`, `recover`). */
    fun agentWorkerLogBaseName(mode: String): String {
        val safeMode = mode.lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '-' }.ifEmpty { "worker" }
        return "$AGENT_LOG_BASE_NAME-worker-$safeMode"
    }

    private const val STDERR_LOGGER_NAME = "System.err"
    private const val LOGGER_NAME = "com.dialbird.app"

    private val lock = Any()

    @Volatile
    private var active: Installation? = null

    /** Library loggers that are chatty at INFO; kept at WARNING so the bounded log keeps useful history. */
    private val quietLibraryLoggers = listOf("com.hierynomus", "net.engio", "okhttp3", "javax.jmdns")

    /** The currently installed logging session, if any. */
    fun current(): Installation? = active

    /**
     * Installs file logging, stderr capture and the crash handler. Idempotent: a second call returns the
     * existing installation. Returns null (and keeps the process running) when the log directory or file
     * cannot be opened.
     */
    fun install(
        logsDir: File,
        baseName: String,
        limitBytes: Int = DEFAULT_LIMIT_BYTES,
        fileCount: Int = DEFAULT_FILE_COUNT,
        captureStderr: Boolean = true,
        installCrashHandler: Boolean = true,
    ): Installation? {
        synchronized(lock) {
            active?.let { return it }
            return installLocked(logsDir, baseName, limitBytes, fileCount, captureStderr, installCrashHandler)
        }
    }

    private fun installLocked(
        logsDir: File,
        baseName: String,
        limitBytes: Int,
        fileCount: Int,
        captureStderr: Boolean,
        installCrashHandler: Boolean,
    ): Installation? {
        require(baseName.isNotBlank() && baseName.none { it == '/' || it == '\\' || it == '%' }) {
            "Invalid log base name: $baseName"
        }
        val originalErr: PrintStream = System.err
        val fileHandler = runCatching {
            if (!logsDir.isDirectory && !logsDir.mkdirs() && !logsDir.isDirectory) {
                error("Cannot create ${logsDir.absolutePath}")
            }
            val pattern = logsDir.absolutePath.replace("%", "%%") + File.separator + "$baseName-%g.log"
            FileHandler(pattern, limitBytes.coerceAtLeast(16 * 1024), fileCount.coerceAtLeast(1), true).apply {
                encoding = Charsets.UTF_8.name()
                level = Level.ALL
                formatter = RedactingLogFormatter()
                errorManager = ConsoleOnlyErrorManager(originalErr)
            }
        }.getOrElse { err ->
            System.err.println(redactLogText("Dialbird: file logging disabled (${err.javaClass.simpleName}: ${err.message})"))
            return null
        }

        val root = Logger.getLogger("")
        val consoleFormatters = root.handlers.filterIsInstance<ConsoleHandler>().associateWith { it.formatter }
        consoleFormatters.keys.forEach { it.formatter = RedactingLogFormatter() }
        root.addHandler(fileHandler)
        val pinnedLoggers = quietLibraryLoggers.map { name ->
            Logger.getLogger(name).also { if (it.level == null) it.level = Level.WARNING }
        }
        val appLogger = Logger.getLogger(LOGGER_NAME)

        var teeStream: StderrLineTee? = null
        var teeErr: PrintStream? = null
        if (captureStderr) {
            val charset = stderrCharset()
            val tee = StderrLineTee(originalErr, charset) { line ->
                val record = LogRecord(Level.INFO, line).apply { loggerName = STDERR_LOGGER_NAME }
                fileHandler.publish(record)
            }
            teeStream = tee
            teeErr = PrintStream(tee, true, charset.name())
            System.setErr(teeErr)
        }

        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        var crashHandler: Thread.UncaughtExceptionHandler? = null
        if (installCrashHandler) {
            crashHandler = Thread.UncaughtExceptionHandler { thread, error ->
                runCatching {
                    appLogger.log(Level.SEVERE, "Uncaught exception in thread \"${thread.name}\"", error)
                    fileHandler.flush()
                }
                if (previousCrashHandler != null) {
                    previousCrashHandler.uncaughtException(thread, error)
                } else {
                    runCatching {
                        val trace = StringWriter()
                        PrintWriter(trace).use { error.printStackTrace(it) }
                        originalErr.print(redactLogText("Exception in thread \"${thread.name}\" $trace"))
                        originalErr.flush()
                    }
                }
            }
            Thread.setDefaultUncaughtExceptionHandler(crashHandler)
        }

        val installation = Installation(
            logsDir = logsDir,
            baseName = baseName,
            fileHandler = fileHandler,
            originalErr = originalErr,
            teeErr = teeErr,
            teeStream = teeStream,
            previousCrashHandler = previousCrashHandler,
            crashHandler = crashHandler,
            pinnedLoggers = pinnedLoggers + appLogger,
            consoleFormatters = consoleFormatters,
        )
        active = installation
        appLogger.info(
            "Dialbird $baseName ${DialbirdBuildConstants.VERSION_NAME} (${DialbirdBuildConstants.VERSION_CODE}) started; " +
                "java=${System.getProperty("java.version")} os=${System.getProperty("os.name")} " +
                "${System.getProperty("os.version")} arch=${System.getProperty("os.arch")}",
        )
        return installation
    }

    private fun stderrCharset(): Charset {
        val name = System.getProperty("stderr.encoding")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("sun.stderr.encoding")?.takeIf { it.isNotBlank() }
        return name?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charset.defaultCharset()
    }

    /**
     * Redacts credentials: configured source secrets (registered through
     * [StreamUrlResolver.updateActiveConfiguredSecrets] by the GUI and the DVR agent), URL userinfo, token
     * query/header values, and, as a fallback for secrets that were never registered, username/password/pin query
     * parameters, quoted/JSON passwords, Xtream path credentials (`/live/<user>/<pass>/` and `/<user>/<pass>/<id>`),
     * and `Cookie` / `Set-Cookie` / `Authorization` / `X-Plex-Token` / `X-Emby-Token` / `X-MediaBrowser-Token` /
     * `X-Api-Key` header values.
     */
    internal fun redactLogText(text: String): String = runCatching {
        var redacted = StreamUrlResolver.redactSecretsForLog(text, SourceSecrets())
        redacted = XTREAM_PATH_CREDENTIALS_RE.replace(redacted) { m -> "/${m.groupValues[1]}/***/***/" }
        redacted = XTREAM_ROOT_PATH_CREDENTIALS_RE.replace(redacted) { m -> "${m.groupValues[1]}/***/***/${m.groupValues[2]}" }
        redacted = QUERY_CREDENTIAL_RE.replace(redacted) { m -> "${m.groupValues[1]}***" }
        redacted = PASSWORD_ASSIGNMENT_RE.replace(redacted) { m ->
            val raw = m.groupValues[2]
            val replacement = when {
                raw.startsWith('"') -> "\"***\""
                raw.startsWith('\'') -> "'***'"
                else -> "***"
            }
            "${m.groupValues[1]}$replacement"
        }
        redacted = CREDENTIAL_HEADER_RE.replace(redacted) { m ->
            "${m.groupValues[1]}${if (m.groupValues[2].startsWith('"')) "\"***\"" else "***"}"
        }
        redacted = CREDENTIAL_HEADER_ASSIGNMENT_RE.replace(redacted) { m -> "${m.groupValues[1]}***" }
        PIPE_COOKIE_RE.replace(redacted) { m -> "${m.groupValues[1]}***" }
    }.getOrElse { "[log text withheld: redaction failed]" }

    private val XTREAM_PATH_CREDENTIALS_RE = Regex("""/(live|movie|series|timeshift)/[^/\s]+/[^/\s]+/""", RegexOption.IGNORE_CASE)

    /**
     * Xtream short live form `scheme://host[:port]/<user>/<pass>/<streamId>[.ext]` (exactly three path segments). The
     * stream id ends at any character that cannot continue a path segment, so ffmpeg/mpv `<url>: <error>`, a URL
     * ending a sentence (`.../123.`) and Kodi pipe headers (`.../123.ts|User-Agent=...`) are covered as well.
     */
    private val XTREAM_ROOT_PATH_CREDENTIALS_RE = Regex(
        """(https?://[^/\s?#"'<>]+)/(?!(?:live|movie|series|timeshift)/)[^/\s?#"'<>|]+/[^/\s?#"'<>|]+/(\d+(?:\.[A-Za-z0-9]{1,5})?)(?![\w/\-]|\.\w)""",
        RegexOption.IGNORE_CASE,
    )

    /** Credential query parameters including short names and provider token/PIN params. */
    private val QUERY_CREDENTIAL_RE = Regex(
        """([?&](?:username|user|u|password|passwd|pass|pwd|p|mac|pin|x-plex-token|x-emby-token|x-mediabrowser-token|x-api-key|api_key|apikey)=)([^&#\s"'<>]+)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Password/PIN assignments outside a URL query: bare (`password=x`), single/double quoted
     * (`password="x"`, `password='x'`), and JSON (`"password": "x"`, `"pw": "x"`, `"pin": "1234"`).
     */
    private val PASSWORD_ASSIGNMENT_RE = Regex(
        """((?<![A-Za-z0-9_\-])"?(?:password|passwd|pwd|pw|pin)"?\s*[:=]\s*)("(?:[^"\\\r\n]|\\.)*"|'(?:[^'\\\r\n]|\\.)*'|[^&#\s"',;}\]]+)""",
        RegexOption.IGNORE_CASE,
    )

    private const val SENSITIVE_HEADER_NAMES =
        """Set-Cookie|Cookie|Proxy-Authorization|Authorization|X-Plex-Token|X-Emby-Token|X-MediaBrowser-Token|X-Api-Key"""

    /**
     * Whole-value redaction of credential-bearing HTTP headers: `Cookie: a=b; c=d`, `Authorization: Basic ...` (rest of
     * the line), `X-Plex-Token: ...`, and the JSON form `{"Authorization":"Basic ..."}` (only the quoted value).
     */
    private val CREDENTIAL_HEADER_RE = Regex(
        """((?<![A-Za-z0-9_\-|&?])(?:$SENSITIVE_HEADER_NAMES)"?\s*:\s*)("(?:[^"\\\r\n]|\\.)*"|[^\r\n]+)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Header maps rendered with `=` (Kotlin/Java `Map.toString()`: `{Cookie=sid=1, X-Plex-Token=abc}`). The value
     * ends at the next `, Name=` entry, `}` or the end of the line. Pipe/query forms (`|Cookie=`, `&cookie=`) are left
     * to [PIPE_COOKIE_RE] so the other pipe headers stay readable.
     */
    private val CREDENTIAL_HEADER_ASSIGNMENT_RE = Regex(
        """((?<![A-Za-z0-9_\-|&?])(?:$SENSITIVE_HEADER_NAMES)\s*=\s*)(?!\*\*\*)([^\r\n]+?)(?=,\s*[A-Za-z][A-Za-z0-9_\-]*=|[}\r\n]|$)""",
        RegexOption.IGNORE_CASE,
    )

    /** Kodi/mpv pipe-style request headers appended to stream URLs (`|Cookie=...&User-Agent=...`). */
    private val PIPE_COOKIE_RE = Regex(
        """([|&](?:cookie|cookies|authorization|x-plex-token|x-emby-token|x-mediabrowser-token|x-api-key)=)([^&\s"'<>]+)""",
        RegexOption.IGNORE_CASE,
    )

    class Installation internal constructor(
        val logsDir: File,
        val baseName: String,
        internal val fileHandler: FileHandler,
        private val originalErr: PrintStream,
        private val teeErr: PrintStream?,
        private val teeStream: StderrLineTee? = null,
        private val previousCrashHandler: Thread.UncaughtExceptionHandler?,
        private val crashHandler: Thread.UncaughtExceptionHandler?,
        @Suppress("unused") private val pinnedLoggers: List<Logger>,
        private val consoleFormatters: Map<ConsoleHandler, Formatter?> = emptyMap(),
    ) : Closeable {
        /** Newest log file (generation 0) when this process owns the default log file name. */
        val currentLogFile: File get() = File(logsDir, "$baseName-0.log")

        fun flush() {
            runCatching { teeErr?.flush() }
            fileHandler.flush()
        }

        /** Restores stderr, the previous crash handler and the root handlers. Used by tests; production never closes. */
        override fun close() {
            synchronized(lock) {
                runCatching { teeErr?.flush() }
                runCatching { teeStream?.flushPendingOnClose() }
                if (teeErr != null && System.err === teeErr) {
                    System.setErr(originalErr)
                }
                if (crashHandler != null && Thread.getDefaultUncaughtExceptionHandler() === crashHandler) {
                    Thread.setDefaultUncaughtExceptionHandler(previousCrashHandler)
                }
                Logger.getLogger("").removeHandler(fileHandler)
                consoleFormatters.forEach { (handler, formatter) -> runCatching { handler.formatter = formatter } }
                runCatching { fileHandler.close() }
                if (active === this) active = null
            }
        }
    }
}

/** One line per record: `<ISO local time> <LEVEL> [<thread>] <logger>: <message>` plus any stack trace, redacted. */
internal class RedactingLogFormatter : Formatter() {
    private val timeFormat: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME

    override fun format(record: LogRecord): String {
        val sb = StringBuilder(160)
        sb.append(timeFormat.format(record.instant.atZone(ZoneId.systemDefault())))
        sb.append(' ').append(record.level.name)
        val current = Thread.currentThread()
        @Suppress("DEPRECATION")
        val threadLabel = if (record.longThreadID == current.id) current.name else "tid=${record.longThreadID}"
        sb.append(" [").append(threadLabel).append("] ")
        sb.append(record.loggerName ?: "root").append(": ")
        sb.append(formatMessage(record) ?: "")
        sb.append(System.lineSeparator())
        record.thrown?.let { thrown ->
            val sw = StringWriter()
            PrintWriter(sw).use { thrown.printStackTrace(it) }
            sb.append(sw.toString())
        }
        return DesktopDiagnosticsLogging.redactLogText(sb.toString())
    }
}

/**
 * Reports [java.util.logging.Handler] failures (write/open/flush/format errors, e.g. disk full or a log file
 * locked by antivirus during rotation) on the real console captured before the stderr tee was installed.
 */
internal class ConsoleOnlyErrorManager(private val console: PrintStream) : java.util.logging.ErrorManager() {
    @Volatile
    private var reported = false

    override fun error(msg: String?, ex: Exception?, code: Int) {
        if (reported) return
        reported = true
        runCatching {
            val detail = ex?.let { " (${it.javaClass.simpleName}: ${it.message.orEmpty()})" }.orEmpty()
            console.println(DesktopDiagnosticsLogging.redactLogText("Dialbird log handler error $code: ${msg.orEmpty()}$detail"))
        }
    }
}

/**
 * Hands each completed line to [onLine] and forwards it, redacted, to [original]. Output is line-buffered: a line
 * reaches [original] only once it is complete (or [MAX_LINE_BYTES] long), because a credential split across two raw
 * writes could not be redacted. When flushing an oversized line at [MAX_LINE_BYTES], splits on a whitespace/UTF-8
 * boundary so secrets straddling the 16 KiB mark are kept intact for redaction in the next chunk.
 */
internal class StderrLineTee(
    private val original: OutputStream,
    private val charset: Charset,
    private val onLine: (String) -> Unit,
) : OutputStream() {
    private val buffer = java.io.ByteArrayOutputStream(256)
    private var omitUnboundedTail = false
    private val inSink = ThreadLocal.withInitial { false }

    @Synchronized
    override fun write(b: Int) {
        if (b == '\n'.code) {
            emitLine(terminated = true)
        } else {
            buffer.write(b)
            if (buffer.size() >= MAX_LINE_BYTES) emitOversizedChunk()
        }
    }

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        var start = off
        val end = off + len
        for (i in off until end) {
            if (b[i] == '\n'.code.toByte()) {
                buffer.write(b, start, i - start)
                emitLine(terminated = true)
                start = i + 1
            } else if (buffer.size() + (i - start + 1) >= MAX_LINE_BYTES) {
                buffer.write(b, start, i - start + 1)
                emitOversizedChunk()
                start = i + 1
            }
        }
        if (start < end) buffer.write(b, start, end - start)
    }

    @Synchronized
    override fun flush() {
        runCatching { original.flush() }
    }

    @Synchronized
    internal fun flushPendingOnClose() {
        if (buffer.size() > 0 || omitUnboundedTail) {
            emitLine(terminated = false)
        }
        runCatching { original.flush() }
    }

    private fun emitOversizedChunk() {
        val raw = buffer.toByteArray()
        buffer.reset()
        if (omitUnboundedTail) return
        val splitIndex = findSafeSplitIndex(raw)
        if (splitIndex in 1 until raw.size) {
            emitBytes(raw, 0, splitIndex, terminated = false)
            buffer.write(raw, splitIndex, raw.size - splitIndex)
        } else {
            // Without a token boundary even an apparently safe suffix may be part of a credential.
            omitUnboundedTail = true
        }
    }

    private fun findSafeSplitIndex(raw: ByteArray): Int {
        val minKeep = (raw.size - BOUNDARY_LOOKBACK_BYTES).coerceAtLeast(raw.size / 2)
        // Prefer splitting immediately AFTER whitespace so URLs / key=value / header tokens remain unbroken.
        for (i in raw.size - 1 downTo minKeep) {
            val c = raw[i].toInt() and 0xFF
            if (c == ' '.code || c == '\t'.code || c == '\r'.code) {
                val split = i + 1
                if (split < raw.size) return split
            }
        }
        // Fallback for unbroken 16 KiB tokens under UTF-8: avoid splitting inside a multi-byte code point.
        return -1
    }

    private fun emitLine(terminated: Boolean) {
        val raw = buffer.toByteArray()
        buffer.reset()
        if (omitUnboundedTail) {
            omitUnboundedTail = false
            val notice = "[overlong field omitted]".toByteArray(charset)
            emitBytes(notice, 0, notice.size, terminated)
        } else emitBytes(raw, 0, raw.size, terminated)
    }

    private fun emitBytes(raw: ByteArray, off: Int, len: Int, terminated: Boolean) {
        var line = String(raw, off, len, charset)
        if (terminated && line.endsWith('\r')) line = line.dropLast(1)
        val redacted = if (line.isEmpty()) line else DesktopDiagnosticsLogging.redactLogText(line)
        runCatching {
            original.write((if (terminated) redacted + LINE_SEPARATOR else redacted).toByteArray(charset))
        }
        if (redacted.isEmpty() || inSink.get()) return
        inSink.set(true)
        try {
            runCatching { onLine(redacted) }
        } finally {
            inSink.set(false)
        }
    }

    private companion object {
        const val MAX_LINE_BYTES = 16 * 1024
        const val BOUNDARY_LOOKBACK_BYTES = 1024
        val LINE_SEPARATOR: String = System.lineSeparator()
    }
}
