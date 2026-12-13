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
        // Captured before the stderr tee is installed: handler failures must be reported here, never into the
        // tee (which would re-enter the FileHandler from another thread and can deadlock, see ConsoleOnlyErrorManager).
        val originalErr: PrintStream = System.err
        val fileHandler = runCatching {
            if (!logsDir.isDirectory && !logsDir.mkdirs() && !logsDir.isDirectory) {
                error("Cannot create ${logsDir.absolutePath}")
            }
            // FileHandler patterns treat '%' as an escape; keep literal '%' characters in the directory.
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
        // Force LogManager to build its default (console) handlers now, bound to the real stderr, so a
        // ConsoleHandler created later can never write into the stderr tee installed below.
        // Those console handlers write to the original stderr, which for the agent is a persistent file too: give them
        // the redacting formatter (restored on close).
        val consoleFormatters = root.handlers.filterIsInstance<ConsoleHandler>().associateWith { it.formatter }
        consoleFormatters.keys.forEach { it.formatter = RedactingLogFormatter() }
        root.addHandler(fileHandler)
        val pinnedLoggers = quietLibraryLoggers.map { name ->
            Logger.getLogger(name).also { if (it.level == null) it.level = Level.WARNING }
        }
        val appLogger = Logger.getLogger(LOGGER_NAME)

        var teeErr: PrintStream? = null
        if (captureStderr) {
            val charset = stderrCharset()
            teeErr = PrintStream(
                StderrLineTee(originalErr, charset) { line ->
                    val record = LogRecord(Level.INFO, line).apply { loggerName = STDERR_LOGGER_NAME }
                    fileHandler.publish(record)
                },
                true,
                charset.name(),
            )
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
                    // Mirror the JVM default (ThreadGroup.uncaughtException) on the real console only; the
                    // trace is already in the log file, so do not route it through the stderr tee again. The
                    // original stderr can be a persistent agent log too, so the trace is redacted like the file copy.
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
     * query/header values, and, as a fallback for secrets that were never registered, username/password query
     * parameters, Xtream path credentials (`/live/<user>/<pass>/` and the root `/<user>/<pass>/<id>` form) and
     * `Cookie` / `Set-Cookie` / `Authorization` header values.
     */
    internal fun redactLogText(text: String): String = runCatching {
        var redacted = StreamUrlResolver.redactSecretsForLog(text, SourceSecrets())
        redacted = XTREAM_PATH_CREDENTIALS_RE.replace(redacted) { m -> "/${m.groupValues[1]}/***/***/" }
        redacted = XTREAM_ROOT_PATH_CREDENTIALS_RE.replace(redacted) { m -> "${m.groupValues[1]}/***/***/${m.groupValues[2]}" }
        redacted = QUERY_CREDENTIAL_RE.replace(redacted) { m -> "${m.groupValues[1]}***" }
        redacted = PASSWORD_ASSIGNMENT_RE.replace(redacted) { m -> "${m.groupValues[1]}***" }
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

    /** Credential query parameters the resolver's token pattern does not cover (`username`, `user`, `u`, `p`, ...). */
    private val QUERY_CREDENTIAL_RE = Regex(
        """([?&](?:username|user|u|password|passwd|pass|pwd|p|mac)=)([^&#\s"'<>]+)""",
        RegexOption.IGNORE_CASE,
    )

    /** `password=` outside a URL query (form bodies, `key=value` diagnostics). */
    private val PASSWORD_ASSIGNMENT_RE = Regex(
        """((?<![A-Za-z0-9_\-])(?:password|passwd|pwd)\s*=\s*)([^&#\s"',;]+)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Whole-value redaction of credential-bearing HTTP headers: `Cookie: a=b; c=d`, `Authorization: Basic ...` (rest of
     * the line) and the JSON form `{"Authorization":"Basic ..."}` (only the quoted value).
     */
    private val CREDENTIAL_HEADER_RE = Regex(
        """((?<![A-Za-z0-9_\-|&?])(?:Set-Cookie|Cookie|Proxy-Authorization|Authorization)"?\s*:\s*)("(?:[^"\\\r\n]|\\.)*"|[^\r\n]+)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Header maps rendered with `=` (Kotlin/Java `Map.toString()`: `{Cookie=sid=1, Authorization=Basic x}`). The value
     * ends at the next `, Name=` entry, `}` or the end of the line. Pipe/query forms (`|Cookie=`, `&cookie=`) are left
     * to [PIPE_COOKIE_RE] so the other pipe headers stay readable.
     */
    private val CREDENTIAL_HEADER_ASSIGNMENT_RE = Regex(
        """((?<![A-Za-z0-9_\-|&?])(?:Set-Cookie|Cookie|Proxy-Authorization|Authorization)\s*=\s*)(?!\*\*\*)([^\r\n]+?)(?=,\s*[A-Za-z][A-Za-z0-9_\-]*=|[}\r\n]|$)""",
        RegexOption.IGNORE_CASE,
    )

    /** Kodi/mpv pipe-style request headers appended to stream URLs (`|Cookie=...&User-Agent=...`). */
    private val PIPE_COOKIE_RE = Regex("""([|&](?:cookie|cookies|authorization)=)([^&\s"'<>]+)""", RegexOption.IGNORE_CASE)

    class Installation internal constructor(
        val logsDir: File,
        val baseName: String,
        internal val fileHandler: FileHandler,
        private val originalErr: PrintStream,
        private val teeErr: PrintStream?,
        private val previousCrashHandler: Thread.UncaughtExceptionHandler?,
        private val crashHandler: Thread.UncaughtExceptionHandler?,
        @Suppress("unused") private val pinnedLoggers: List<Logger>,
        private val consoleFormatters: Map<ConsoleHandler, Formatter?> = emptyMap(),
    ) : Closeable {
        /** Newest log file (generation 0) when this process owns the default log file name. */
        val currentLogFile: File get() = File(logsDir, "$baseName-0.log")

        fun flush() = fileHandler.flush()

        /** Restores stderr, the previous crash handler and the root handlers. Used by tests; production never closes. */
        override fun close() {
            synchronized(lock) {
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
 *
 * The JUL default [java.util.logging.ErrorManager] prints to whatever [System.err] currently is, which after
 * [DesktopDiagnosticsLogging.install] is the tee. The FileHandler reports errors while holding its own monitor,
 * and the tee publishes to the FileHandler while the caller holds the stderr [PrintStream] monitor, so two
 * threads could deadlock (lock-order inversion). Writing to the original stream avoids both locks. Like the JUL
 * default, only the first error is reported so a persistently failing disk cannot flood the console.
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
 * writes could not be redacted. Re-entrant writes from the same thread (for example a logging failure reported on
 * stderr) are forwarded but not re-logged.
 */
internal class StderrLineTee(
    private val original: OutputStream,
    private val charset: Charset,
    private val onLine: (String) -> Unit,
) : OutputStream() {
    private val buffer = java.io.ByteArrayOutputStream(256)
    private val inSink = ThreadLocal.withInitial { false }

    @Synchronized
    override fun write(b: Int) {
        if (b == '\n'.code) emitLine(terminated = true) else {
            buffer.write(b)
            if (buffer.size() >= MAX_LINE_BYTES) emitLine(terminated = false)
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
                emitLine(terminated = false)
                start = i + 1
            }
        }
        if (start < end) buffer.write(b, start, end - start)
    }

    @Synchronized
    override fun flush() {
        runCatching { original.flush() }
    }

    private fun emitLine(terminated: Boolean) {
        var line = String(buffer.toByteArray(), charset)
        buffer.reset()
        if (terminated && line.endsWith('\r')) line = line.dropLast(1)
        runCatching {
            val forwarded = if (line.isEmpty()) line else DesktopDiagnosticsLogging.redactLogText(line)
            original.write((if (terminated) forwarded + LINE_SEPARATOR else forwarded).toByteArray(charset))
        }
        if (line.isEmpty() || inSink.get()) return
        inSink.set(true)
        try {
            runCatching { onLine(line) }
        } finally {
            inSink.set(false)
        }
    }

    private companion object {
        const val MAX_LINE_BYTES = 16 * 1024
        val LINE_SEPARATOR: String = System.lineSeparator()
    }
}
