package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.lang.ref.Reference
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal interface MpvRenderUpdateCallback : Callback {
    fun invoke(ctx: Pointer?)
}

internal interface MpvGlGetProcAddressCallback : Callback {
    fun invoke(ctx: Pointer?, name: String): Pointer?
}

@Structure.FieldOrder("event_id", "error", "reply_userdata", "data")
internal open class MpvEvent : Structure() {
    @JvmField var event_id: Int = 0
    @JvmField var error: Int = 0
    @JvmField var reply_userdata: Long = 0L
    @JvmField var data: Pointer? = null

    class ByReference : MpvEvent(), Structure.ByReference
}

@Structure.FieldOrder("name", "format", "data")
internal open class MpvEventProperty : Structure() {
    @JvmField var name: String? = null
    @JvmField var format: Int = 0
    @JvmField var data: Pointer? = null

    class ByReference(p: Pointer) : MpvEventProperty(), Structure.ByReference {
        init {
            useMemory(p)
            read()
        }
    }
}

@Structure.FieldOrder("reason", "error", "playlistEntryId")
internal open class MpvEventEndFile(p: Pointer) : Structure(p) {
    @JvmField var reason: Int = 0
    @JvmField var error: Int = 0
    @JvmField var playlistEntryId: Long = 0L

    init {
        read()
    }
}

@Structure.FieldOrder("prefix", "level", "text")
internal open class MpvEventLogMessage(p: Pointer) : Structure(p) {
    @JvmField var prefix: String? = null
    @JvmField var level: String? = null
    @JvmField var text: String? = null

    init {
        read()
    }
}

internal interface LibMpvApi : Library {
    fun mpv_create(): Pointer?
    fun mpv_initialize(ctx: Pointer): Int
    fun mpv_destroy(ctx: Pointer)
    fun mpv_terminate_destroy(ctx: Pointer)
    fun mpv_set_option_string(ctx: Pointer, name: String, data: String): Int
    fun mpv_set_property_string(ctx: Pointer, name: String, data: String): Int
    fun mpv_get_property_string(ctx: Pointer, name: String): Pointer?
    fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_set_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_observe_property(ctx: Pointer, replyUserdata: Long, name: String, format: Int): Int
    fun mpv_request_log_messages(ctx: Pointer, minLevel: String): Int
    fun mpv_command(ctx: Pointer, args: StringArray): Int
    fun mpv_command_async(ctx: Pointer, replyUserdata: Long, args: StringArray): Int
    fun mpv_wait_event(ctx: Pointer, timeout: Double): MpvEvent.ByReference?
    fun mpv_wakeup(ctx: Pointer)
    fun mpv_free(data: Pointer)
    fun mpv_error_string(error: Int): String

    fun mpv_render_context_create(res: PointerByReference, mpv: Pointer, params: Pointer): Int
    fun mpv_render_context_set_update_callback(ctx: Pointer, callback: MpvRenderUpdateCallback?, callbackCtx: Pointer?)
    fun mpv_render_context_update(ctx: Pointer): Long
    fun mpv_render_context_render(ctx: Pointer, params: Pointer): Int
    fun mpv_render_context_report_swap(ctx: Pointer)
    fun mpv_render_context_free(ctx: Pointer)
}

/**
 * Loads Dialbird's LGPL `libmpv` safely across Windows (`libmpv-2.dll`), macOS (`libmpv.2.dylib` /
 * `libmpv.dylib`), and Linux (`libmpv.so.2` / `libmpv.so`) across packaged installs, `jpackage`
 * app-images, Homebrew/system libraries, Gradle runs, and automated tests.
 */
internal object LibMpvNative {
    const val DLL_NAME = "libmpv-2.dll"
    val MACOS_LIB_NAMES = listOf("libmpv.2.dylib", "libmpv.dylib")
    val LINUX_LIB_NAMES = listOf("libmpv.so.2", "libmpv.so")

    // mpv_format
    const val MPV_FORMAT_STRING = 1
    const val MPV_FORMAT_FLAG = 3
    const val MPV_FORMAT_INT64 = 4
    const val MPV_FORMAT_DOUBLE = 5
    const val MPV_FORMAT_NODE = 6
    const val MPV_FORMAT_NODE_ARRAY = 7

    // mpv_event_id
    const val MPV_EVENT_NONE = 0
    const val MPV_EVENT_SHUTDOWN = 1
    const val MPV_EVENT_LOG_MESSAGE = 2
    const val MPV_EVENT_START_FILE = 6
    const val MPV_EVENT_END_FILE = 7
    const val MPV_EVENT_FILE_LOADED = 8
    const val MPV_EVENT_VIDEO_RECONFIG = 17
    const val MPV_EVENT_AUDIO_RECONFIG = 18
    const val MPV_EVENT_SEEK = 20
    const val MPV_EVENT_PLAYBACK_RESTART = 21
    const val MPV_EVENT_PROPERTY_CHANGE = 22

    // mpv_end_file_reason
    const val MPV_END_FILE_REASON_EOF = 0
    const val MPV_END_FILE_REASON_ERROR = 4
    const val MPV_ERROR_UNKNOWN_FORMAT = -17

    // mpv_render_param_type
    const val MPV_RENDER_PARAM_INVALID = 0
    const val MPV_RENDER_PARAM_API_TYPE = 1
    const val MPV_RENDER_PARAM_OPENGL_INIT_PARAMS = 2
    const val MPV_RENDER_PARAM_OPENGL_FBO = 3
    const val MPV_RENDER_PARAM_FLIP_Y = 4
    const val MPV_RENDER_PARAM_ADVANCED_CONTROL = 10
    const val MPV_RENDER_PARAM_SW_SIZE = 17
    const val MPV_RENDER_PARAM_SW_FORMAT = 18
    const val MPV_RENDER_PARAM_SW_STRIDE = 19
    const val MPV_RENDER_PARAM_SW_POINTER = 20

    const val MPV_RENDER_UPDATE_FRAME = 1L

    data class LgplVerificationResult(
        val file: File,
        val isLgplVerified: Boolean,
        val gplMarkersFound: List<String>,
        val detail: String,
    )

    internal data class LgplAuditCacheKey(
        val canonicalPath: String,
        val fileSize: Long,
        val lastModifiedMillis: Long,
        val sha256: String,
    )

    internal data class RenderParamLayout(
        val pointerSize: Int,
        val dataOffset: Long,
        val entrySize: Long,
    )

    internal fun computeRenderParamLayout(pointerSize: Int = Native.POINTER_SIZE): RenderParamLayout {
        val ptrSize = pointerSize.coerceAtLeast(4)
        val dataOffset = maxOf(4, ptrSize).toLong()
        val entrySize = dataOffset + ptrSize.toLong()
        return RenderParamLayout(
            pointerSize = ptrSize,
            dataOffset = dataOffset,
            entrySize = entrySize,
        )
    }

    data class PreflightDiagnostics(
        val os: DesktopOs,
        val available: Boolean,
        val resolvedFile: File?,
        val lgplVerified: Boolean,
        val gplMarkersFound: List<String>,
        val candidateNames: List<String>,
        val searchedDirectories: List<File>,
        val summary: String,
        val remediationHint: String?,
    )

    private const val GPL_MARKERS_RESOURCE_PATH = "dialbird/gpl-prohibited-markers.json"

    internal val FORBIDDEN_GPL_MARKERS: List<String> by lazy { loadCanonicalGplMarkers() }

    private fun loadCanonicalGplMarkers(): List<String> {
        val rawJson = readCanonicalGplMarkersJson()
            ?: error("Missing canonical GPL marker configuration ($GPL_MARKERS_RESOURCE_PATH)")
        val root = Json.parseToJsonElement(rawJson).jsonObject
        val markers = root["forbidden_gpl_markers"]?.jsonArray
            ?.map { it.jsonPrimitive.content }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        check(markers.isNotEmpty()) { "Canonical GPL marker configuration has empty forbidden_gpl_markers" }
        return markers
    }

    private fun readCanonicalGplMarkersJson(): String? {
        LibMpvNative::class.java.classLoader.getResourceAsStream(GPL_MARKERS_RESOURCE_PATH)?.use { stream ->
            val text = stream.bufferedReader(StandardCharsets.UTF_8).readText()
            if (text.isNotBlank()) return text
        }
        // Development/IDE test-runner fallback when running without packaged processResources staging.
        var cursor: File? = File(System.getProperty("user.dir")).absoluteFile
        repeat(5) {
            val dir = cursor ?: return@repeat
            for (rel in arrayOf("scripts/gpl-prohibited-markers.json", "android/scripts/gpl-prohibited-markers.json")) {
                val candidate = File(dir, rel)
                if (candidate.isFile) {
                    val text = runCatching { candidate.readText(StandardCharsets.UTF_8) }.getOrNull()
                    if (!text.isNullOrBlank()) return text
                }
            }
            cursor = dir.parentFile
        }
        return null
    }

    private const val POSITIVE_DGPL_FALSE_MARKER = "-Dgpl=false"
    private const val ENABLED_FEATURES_HEADER = "List of enabled features:"
    private val ENABLED_FEATURES_RE = Regex("List of enabled features:\\s*([^\\u0000\\r\\n]+)")

    private const val SCAN_BUFFER_BYTES = 256 * 1024
    private const val MAX_AUDIT_CACHE_ENTRIES = 64

    private data class CachedLgplAudit(
        val key: LgplAuditCacheKey,
        val lastModifiedNanos: Long,
        val result: LgplVerificationResult,
    )

    private val lgplAuditCache = ConcurrentHashMap<String, CachedLgplAudit>()
    internal val lgplScanCountForTest = AtomicInteger(0)

    internal fun clearLgplAuditCacheForTest() {
        lgplAuditCache.clear()
        lgplScanCountForTest.set(0)
    }

    internal fun cachedAuditKeyForTest(file: File): LgplAuditCacheKey? {
        val canon = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        return lgplAuditCache[canon]?.key
    }

    /**
     * Compiled single-pass Aho-Corasick DFA over ASCII-lowercased [FORBIDDEN_GPL_MARKERS].
     * Inspects each input byte exactly once with zero backtracking and zero cross-chunk carry buffers.
     */
    private class AhoCorasickByteScanner(val patterns: List<String>) {
        private val lowerByte = IntArray(256) { b ->
            if (b in 'A'.code..'Z'.code) b + 32 else b
        }
        private val transitions: IntArray
        private val outputMasks: LongArray

        init {
            require(patterns.size <= 62) { "At most 62 patterns supported in Long bitmask" }
            val nextList = ArrayList<IntArray>()
            val failList = ArrayList<Int>()
            val outList = ArrayList<Long>()
            fun newNode(): Int {
                val id = nextList.size
                nextList.add(IntArray(256) { -1 })
                failList.add(0)
                outList.add(0L)
                return id
            }
            newNode() // root = 0
            patterns.forEachIndexed { patternIdx, pattern ->
                var node = 0
                for (rawByte in pattern.toByteArray(Charsets.US_ASCII)) {
                    val b = lowerByte[rawByte.toInt() and 0xFF]
                    var next = nextList[node][b]
                    if (next == -1) {
                        next = newNode()
                        nextList[node][b] = next
                    }
                    node = next
                }
                outList[node] = outList[node] or (1L shl patternIdx)
            }
            val queue = ArrayDeque<Int>()
            for (c in 0 until 256) {
                val child = nextList[0][c]
                if (child != -1) {
                    failList[child] = 0
                    queue.add(child)
                } else {
                    nextList[0][c] = 0
                }
            }
            while (queue.isNotEmpty()) {
                val u = queue.removeFirst()
                val failU = failList[u]
                for (c in 0 until 256) {
                    val v = nextList[u][c]
                    if (v != -1) {
                        val failV = nextList[failU][c]
                        failList[v] = failV
                        outList[v] = outList[v] or outList[failV]
                        queue.add(v)
                    } else {
                        nextList[u][c] = nextList[failU][c]
                    }
                }
            }
            val flat = IntArray(nextList.size * 256)
            for (i in nextList.indices) {
                System.arraycopy(nextList[i], 0, flat, i * 256, 256)
            }
            transitions = flat
            outputMasks = outList.toLongArray()
        }

        fun scanAndHash(file: File): Pair<List<String>, String> {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(SCAN_BUFFER_BYTES)
            var state = 0
            var foundMask = 0L
            val fullMask = (1L shl patterns.size) - 1L
            file.inputStream().use { inp ->
                while (true) {
                    val read = inp.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                    if (foundMask != fullMask) {
                        var s = state
                        var mask = foundMask
                        for (i in 0 until read) {
                            val b = lowerByte[buf[i].toInt() and 0xFF]
                            s = transitions[(s shl 8) or b]
                            val out = outputMasks[s]
                            if (out != 0L) {
                                mask = mask or out
                            }
                        }
                        state = s
                        foundMask = mask
                    }
                }
            }
            val found = ArrayList<String>()
            for (idx in patterns.indices) {
                if ((foundMask and (1L shl idx)) != 0L) {
                    found.add(patterns[idx])
                }
            }
            val sha256 = md.digest().joinToString("") { "%02x".format(it) }
            return found to sha256
        }
    }

    private val gplScanner: AhoCorasickByteScanner by lazy {
        AhoCorasickByteScanner(FORBIDDEN_GPL_MARKERS + listOf(POSITIVE_DGPL_FALSE_MARKER, ENABLED_FEATURES_HEADER))
    }

    private fun hasGplEnabledFeatureToken(file: File): Boolean {
        // Bounded streaming scan for 'List of enabled features: ...' line to detect standalone 'gpl' token (L223).
        val header = ENABLED_FEATURES_HEADER.toByteArray(Charsets.US_ASCII)
        val tailLen = header.size + 2048
        val buf = ByteArray(SCAN_BUFFER_BYTES + tailLen)
        var carry = 0
        file.inputStream().use { inp ->
            while (true) {
                val read = inp.read(buf, carry, SCAN_BUFFER_BYTES)
                if (read <= 0) break
                val total = carry + read
                val text = String(buf, 0, total, Charsets.ISO_8859_1)
                for (match in ENABLED_FEATURES_RE.findAll(text)) {
                    val tokens = match.groupValues[1].trim().split(Regex("\\s+"))
                    if ("gpl" in tokens) return true
                }
                carry = minOf(tailLen, total)
                System.arraycopy(buf, total - carry, buf, 0, carry)
            }
        }
        return false
    }

    @Volatile
    var resolvedDllFile: File? = null
        private set

    val resolvedLibraryFile: File?
        get() = resolvedDllFile

    @Volatile
    var lastLoadDiagnostic: String? = null
        private set

    private interface CLibrary : Library {
        fun setlocale(category: Int, locale: String?): String?
        fun setenv(name: String, value: String, overwrite: Int): Int
    }

    private interface WinCrtEnv : Library {
        fun _putenv_s(name: String, value: String): Int
    }

    private val winUcrtEnv: WinCrtEnv? by lazy {
        if (detectDesktopOs() != DesktopOs.WINDOWS) null
        else runCatching { Native.load("ucrtbase", WinCrtEnv::class.java) }.getOrNull()
    }

    private val winMsvcrtEnv: WinCrtEnv? by lazy {
        if (detectDesktopOs() != DesktopOs.WINDOWS) null
        else runCatching { Native.load("msvcrt", WinCrtEnv::class.java) }.getOrNull()
    }

    private val defaultEnvGetter: (String) -> String? = System::getenv
    private val defaultLoopbackNoProxyApplied = AtomicBoolean(false)

    /** M189: Pure helper ensuring literal `127.0.0.1`, `localhost`, and `::1` are in `no_proxy`. */
    internal fun mergeLoopbackNoProxy(existing: String?): String {
        val entries = existing.orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()
        val seenLower = entries.mapTo(HashSet()) { it.lowercase() }
        for (req in LOOPBACK_NO_PROXY_ENTRIES) {
            if (seenLower.add(req.lowercase())) {
                entries.add(req)
            }
        }
        return entries.joinToString(",")
    }

    private val LOOPBACK_NO_PROXY_ENTRIES = listOf("127.0.0.1", "localhost", "::1")

    /**
     * M189 / DSK-14: FFmpeg's HTTP protocol reads `http_proxy` / `all_proxy` from the CRT environment and
     * does not treat `localhost` or CIDR ranges as matching `127.0.0.1`. Patch `no_proxy` (and `NO_PROXY`)
     * once during single-threaded startup (before spawning UI/playback threads so POSIX `setenv` is never
     * called multi-threaded), updating `ucrtbase`, `msvcrt`, and Win32 `SetEnvironmentVariableW` on Windows.
     */
    fun ensureLoopbackNoProxy(
        envGetter: (String) -> String? = defaultEnvGetter,
        envSetter: ((String, String) -> Unit)? = null,
    ) {
        val isDefaultEnv = envSetter == null && envGetter === defaultEnvGetter
        if (isDefaultEnv && !defaultLoopbackNoProxyApplied.compareAndSet(false, true)) return
        val hasProxy = !envGetter("http_proxy").isNullOrBlank() ||
            !envGetter("HTTP_PROXY").isNullOrBlank() ||
            !envGetter("all_proxy").isNullOrBlank() ||
            !envGetter("ALL_PROXY").isNullOrBlank()
        if (!hasProxy) return
        val setter = envSetter ?: { name, value ->
            if (detectDesktopOs() == DesktopOs.WINDOWS) {
                runCatching { winUcrtEnv?._putenv_s(name, value) }
                runCatching { winMsvcrtEnv?._putenv_s(name, value) }
                runCatching { com.sun.jna.platform.win32.Kernel32.INSTANCE.SetEnvironmentVariable(name, value) }
            } else {
                runCatching { cLibrary?.setenv(name, value, 1) }
            }
        }
        val curLower = envGetter("no_proxy")
        val mergedLower = mergeLoopbackNoProxy(curLower)
        if (mergedLower != curLower?.trim()) {
            setter("no_proxy", mergedLower)
        }
        val curUpper = envGetter("NO_PROXY")
        val hasUpperProxy = !envGetter("HTTP_PROXY").isNullOrBlank() || !envGetter("ALL_PROXY").isNullOrBlank()
        if (curUpper != null || hasUpperProxy) {
            val mergedUpper = mergeLoopbackNoProxy(curUpper)
            if (mergedUpper != curUpper?.trim()) {
                setter("NO_PROXY", mergedUpper)
            }
        }
    }

    private val cLibrary: CLibrary? by lazy {
        if (detectDesktopOs() == DesktopOs.WINDOWS) null
        else runCatching { Native.load("c", CLibrary::class.java) }.getOrNull()
    }

    /**
     * H21: Forces C `LC_NUMERIC` to `"C"` on Linux (category 1) and macOS (category 4) so `mpv_create()`
     * succeeds under regional UTF-8 desktop locales. Safe for JVM formatting, which does not use C `setlocale`.
     */
    fun ensureCLocaleNumeric() {
        val category = when (detectDesktopOs()) {
            DesktopOs.LINUX -> 1
            DesktopOs.MACOS -> 4
            DesktopOs.WINDOWS -> return
        }
        runCatching { cLibrary?.setlocale(category, "C") }
    }

    /** Test-only stand-in for the native library, used to drive slot behaviour without real media. */
    @Volatile
    internal var apiForTest: LibMpvApi? = null

    private val nativeApi: LibMpvApi by lazy { loadApi() }

    val api: LibMpvApi get() = apiForTest ?: nativeApi

    fun isAvailable(): Boolean = runCatching { api }.isSuccess

    /** H21: Verifies both library loading and `mpv_create()` succeed (used by `--probe`). */
    fun probeCreateAndDestroy(): Boolean = runCatching {
        ensureCLocaleNumeric()
        ensureLoopbackNoProxy()
        val handle = api.mpv_create() ?: return@runCatching false
        try {
            true
        } finally {
            runCatching { api.mpv_terminate_destroy(handle) }
        }
    }.getOrDefault(false)

    internal fun candidateLibraryNames(os: DesktopOs = detectDesktopOs()): List<String> = when (os) {
        DesktopOs.WINDOWS -> listOf(DLL_NAME)
        DesktopOs.MACOS -> MACOS_LIB_NAMES
        DesktopOs.LINUX -> LINUX_LIB_NAMES
    }

    internal fun fallbackJnaLibraryNames(os: DesktopOs = detectDesktopOs()): List<String> = when (os) {
        DesktopOs.WINDOWS -> listOf("mpv-2")
        DesktopOs.MACOS, DesktopOs.LINUX -> listOf("mpv.2", "mpv")
    }

    internal fun isPackagedRuntime(
        jpackageAppPath: String? = System.getProperty("jpackage.app-path"),
    ): Boolean = !jpackageAppPath.isNullOrBlank()

    internal fun allowCwdLibmpv(
        propValue: String? = System.getProperty("dialbird.dev.allowCwdLibmpv"),
    ): Boolean = propValue?.trim()?.equals("true", ignoreCase = true) == true

    private fun defaultExeDir(): File? =
        System.getProperty("jpackage.app-path")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)?.parentFile
            ?: ProcessHandle.current().info().command().orElse(null)?.let(::File)?.parentFile

    internal fun candidateSearchDirectories(
        os: DesktopOs = detectDesktopOs(),
        propertyDir: String? = System.getProperty("dialbird.mpv.dir"),
        envDir: String? = System.getenv("DIALBIRD_MPV_DIR"),
        exeDir: File? = defaultExeDir(),
        cwd: File = File(System.getProperty("user.dir")).absoluteFile,
        isPackaged: Boolean = isPackagedRuntime(),
        allowCwdSearch: Boolean = allowCwdLibmpv(),
    ): List<File> {
        val candidates = ArrayList<File>()
        if (!isPackaged || allowCwdSearch) {
            propertyDir?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates.add(File(it)) }
            envDir?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates.add(File(it)) }
        }

        exeDir?.let { dir ->
            candidates.add(dir)
            candidates.add(File(dir, "app"))
            candidates.add(File(dir, "app/resources"))
            candidates.add(File(dir, "bin"))
            candidates.add(File(dir, "resources"))
            when (os) {
                DesktopOs.MACOS -> {
                    candidates.add(File(dir, "Frameworks"))
                    candidates.add(File(dir, "Resources"))
                    dir.parentFile?.let { parent ->
                        candidates.add(File(parent, "Frameworks"))
                        candidates.add(File(parent, "Resources"))
                        candidates.add(File(parent, "app"))
                        candidates.add(File(parent, "app/resources"))
                        candidates.add(File(parent, "runtime/Contents/Home/lib"))
                    }
                }
                DesktopOs.LINUX -> {
                    candidates.add(File(dir, "lib"))
                    dir.parentFile?.let { parent ->
                        candidates.add(File(parent, "lib"))
                        candidates.add(File(parent, "lib/app"))
                        candidates.add(File(parent, "lib/app/resources"))
                        candidates.add(File(parent, "lib/runtime/lib"))
                    }
                }
                DesktopOs.WINDOWS -> Unit
            }
        }

        if (!isPackaged || allowCwdSearch) {
            var cursor: File? = cwd
            repeat(4) {
                val dir = cursor
                if (dir != null) {
                    if (allowCwdSearch) {
                        candidates.add(dir)
                    }
                    when (os) {
                        DesktopOs.WINDOWS -> candidates.add(File(dir, "windows/.tools/mpv-lgpl"))
                        DesktopOs.MACOS -> candidates.add(File(dir, "macos/.tools/mpv-lgpl"))
                        DesktopOs.LINUX -> candidates.add(File(dir, "linux/.tools/mpv-lgpl"))
                    }
                    cursor = dir.parentFile
                }
            }
        }

        when (os) {
            DesktopOs.MACOS -> {
                candidates.add(File("/opt/homebrew/opt/mpv/lib"))
                candidates.add(File("/opt/homebrew/lib"))
                candidates.add(File("/usr/local/opt/mpv/lib"))
                candidates.add(File("/usr/local/lib"))
                candidates.add(File("/opt/local/lib"))
            }
            DesktopOs.LINUX -> {
                candidates.add(File("/usr/lib/x86_64-linux-gnu"))
                candidates.add(File("/usr/lib/aarch64-linux-gnu"))
                candidates.add(File("/usr/local/lib"))
                candidates.add(File("/usr/lib"))
                candidates.add(File("/usr/lib64"))
                candidates.add(File("/lib/x86_64-linux-gnu"))
                candidates.add(File("/lib/aarch64-linux-gnu"))
                candidates.add(File("/lib64"))
                candidates.add(File("/lib"))
            }
            DesktopOs.WINDOWS -> Unit
        }
        return candidates.distinctBy { it.absolutePath }
    }

    internal fun findLibMpvFile(
        os: DesktopOs = detectDesktopOs(),
        propertyDir: String? = System.getProperty("dialbird.mpv.dir"),
        envDir: String? = System.getenv("DIALBIRD_MPV_DIR"),
        exeDir: File? = defaultExeDir(),
        cwd: File = File(System.getProperty("user.dir")).absoluteFile,
        isPackaged: Boolean = isPackagedRuntime(),
        allowCwdSearch: Boolean = allowCwdLibmpv(),
    ): File? {
        val names = candidateLibraryNames(os)
        val dirs = candidateSearchDirectories(os, propertyDir, envDir, exeDir, cwd, isPackaged, allowCwdSearch)
        for (dir in dirs) {
            for (name in names) {
                val candidate = File(dir, name)
                if (candidate.isFile) return candidate
            }
        }
        return null
    }

    fun findLibMpvDirectory(): File? = findLibMpvFile()?.parentFile

    /**
     * Scans a resolved `libmpv` binary in a single streaming pass (Aho-Corasick DFA + simultaneous
     * SHA-256) for forbidden GPL markers (`libx264`, `libx265`, `--enable-gpl`, `-Dgpl=true`, etc.)
     * and caches verdicts keyed by `(canonicalPath, fileSize, lastModified, sha256)`.
     */
    fun verifyLgplBinary(file: File): LgplVerificationResult =
        verifyLgplBinaryWithCache(file = file, stampFile = configuredAuditStampFile())

    internal fun verifyLgplBinaryWithCache(
        file: File,
        stampFile: File? = null,
    ): LgplVerificationResult {
        if (!file.isFile) {
            return LgplVerificationResult(
                file = file,
                isLgplVerified = false,
                gplMarkersFound = emptyList(),
                detail = "Library file does not exist: ${file.absolutePath}",
            )
        }
        val canonPath = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        val fileSize = file.length()
        val lastModMillis = file.lastModified()
        val lastModNanos = readLastModifiedNanos(file, lastModMillis)

        val memHit = lgplAuditCache[canonPath]
        if (memHit != null &&
            memHit.key.fileSize == fileSize &&
            memHit.key.lastModifiedMillis == lastModMillis &&
            memHit.lastModifiedNanos == lastModNanos
        ) {
            return memHit.result.copy(file = file)
        }

        if (stampFile != null) {
            val stampHit = readMatchingAuditStamp(stampFile, canonPath, fileSize, lastModMillis)
            if (stampHit != null) {
                val actualSha256 = runCatching { computeFileSha256(file) }.getOrNull()
                if (actualSha256 != null && actualSha256.equals(stampHit.key.sha256, ignoreCase = true)) {
                    val restored = buildVerificationResult(file, stampHit.result.gplMarkersFound)
                    storeAuditCache(canonPath, stampHit.key, lastModNanos, restored)
                    return restored
                }
            }
        }

        lgplScanCountForTest.incrementAndGet()
        val (rawMatched, sha256) = runCatching {
            gplScanner.scanAndHash(file)
        }.getOrElse { err ->
            return LgplVerificationResult(
                file = file,
                isLgplVerified = false,
                gplMarkersFound = emptyList(),
                detail = "Failed reading library for LGPL verification (${file.absolutePath}): ${err.message}",
            )
        }
        val hasPositiveLgpl = POSITIVE_DGPL_FALSE_MARKER in rawMatched
        val hasEnabledFeaturesHeader = ENABLED_FEATURES_HEADER in rawMatched
        val markersList = rawMatched.filterTo(ArrayList()) {
            it != POSITIVE_DGPL_FALSE_MARKER && it != ENABLED_FEATURES_HEADER
        }
        if (hasEnabledFeaturesHeader && runCatching { hasGplEnabledFeatureToken(file) }.getOrDefault(true)) {
            markersList.add("mpv-feature:gpl")
        }
        if (file.name.lowercase().startsWith("libmpv") && !hasPositiveLgpl) {
            markersList.add("missing:-Dgpl=false")
        }
        val result = buildVerificationResult(file, markersList)
        val cacheKey = LgplAuditCacheKey(
            canonicalPath = canonPath,
            fileSize = fileSize,
            lastModifiedMillis = lastModMillis,
            sha256 = sha256,
        )
        storeAuditCache(canonPath, cacheKey, lastModNanos, result)
        if (stampFile != null) {
            runCatching { writeAuditStamp(stampFile, cacheKey, result) }
        }
        return result
    }

    private fun buildVerificationResult(file: File, markersList: List<String>): LgplVerificationResult =
        if (markersList.isEmpty()) {
            LgplVerificationResult(
                file = file,
                isLgplVerified = true,
                gplMarkersFound = emptyList(),
                detail = "LGPL verified: ${file.absolutePath}",
            )
        } else {
            LgplVerificationResult(
                file = file,
                isLgplVerified = false,
                gplMarkersFound = markersList,
                detail = "GPL marker(s) detected in ${file.absolutePath}: ${markersList.joinToString(", ")}",
            )
        }

    private fun storeAuditCache(
        canonPath: String,
        key: LgplAuditCacheKey,
        lastModNanos: Long,
        result: LgplVerificationResult,
    ) {
        if (lgplAuditCache.size >= MAX_AUDIT_CACHE_ENTRIES && !lgplAuditCache.containsKey(canonPath)) {
            lgplAuditCache.clear()
        }
        lgplAuditCache[canonPath] = CachedLgplAudit(key = key, lastModifiedNanos = lastModNanos, result = result)
    }

    private fun configuredAuditStampFile(): File? =
        System.getProperty("dialbird.lgpl.auditCacheFile")?.trim()?.takeIf { it.isNotEmpty() }?.let(::File)

    private fun readLastModifiedNanos(file: File, fallbackMillis: Long): Long = runCatching {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            .lastModifiedTime()
            .to(TimeUnit.NANOSECONDS)
    }.getOrDefault(fallbackMillis * 1_000_000L)

    private fun computeFileSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(SCAN_BUFFER_BYTES)
        file.inputStream().use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readMatchingAuditStamp(
        stampFile: File,
        canonPath: String,
        fileSize: Long,
        lastModMillis: Long,
    ): CachedLgplAudit? {
        if (!stampFile.isFile || stampFile.length() !in 1L..256_000L) return null
        val lines = runCatching { stampFile.readLines(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        for (line in lines) {
            val parts = line.split('\t')
            if (parts.size < 6) continue
            if (parts[0] != canonPath) continue
            val size = parts[1].toLongOrNull() ?: continue
            val mtime = parts[2].toLongOrNull() ?: continue
            val sha = parts[3].trim()
            if (size != fileSize || mtime != lastModMillis || sha.length != 64) continue
            val verified = parts[4] == "1"
            val markers = if (parts[5].isBlank()) emptyList() else parts[5].split(',').filter { it.isNotEmpty() }
            if (verified && markers.isNotEmpty()) continue
            if (!verified && markers.isEmpty()) continue
            val key = LgplAuditCacheKey(canonPath, size, mtime, sha)
            val result = buildVerificationResult(File(canonPath), markers)
            return CachedLgplAudit(key = key, lastModifiedNanos = mtime * 1_000_000L, result = result)
        }
        return null
    }

    private fun writeAuditStamp(
        stampFile: File,
        key: LgplAuditCacheKey,
        result: LgplVerificationResult,
    ) {
        val parent = stampFile.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val existingLines = if (stampFile.isFile && stampFile.length() <= 256_000L) {
            runCatching { stampFile.readLines(StandardCharsets.UTF_8) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val kept = existingLines
            .filter { it.isNotBlank() && !it.startsWith("${key.canonicalPath}\t") }
            .takeLast(MAX_AUDIT_CACHE_ENTRIES - 1)
        val encodedMarkers = result.gplMarkersFound.joinToString(",")
        val newLine = listOf(
            key.canonicalPath.replace('\t', ' ').replace('\r', ' ').replace('\n', ' '),
            key.fileSize.toString(),
            key.lastModifiedMillis.toString(),
            key.sha256,
            if (result.isLgplVerified) "1" else "0",
            encodedMarkers,
        ).joinToString("\t")
        val content = (kept + newLine).joinToString("\n") + "\n"
        val tmp = Files.createTempFile((parent ?: File(".")).toPath(), ".${stampFile.name}.", ".tmp").toFile()
        try {
            tmp.writeText(content, StandardCharsets.UTF_8)
            try {
                Files.move(tmp.toPath(), stampFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Throwable) {
                Files.move(tmp.toPath(), stampFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    fun diagnosePreflight(
        os: DesktopOs = detectDesktopOs(),
        propertyDir: String? = System.getProperty("dialbird.mpv.dir"),
        envDir: String? = System.getenv("DIALBIRD_MPV_DIR"),
        exeDir: File? = defaultExeDir(),
        cwd: File = File(System.getProperty("user.dir")).absoluteFile,
        isPackaged: Boolean = isPackagedRuntime(),
        allowCwdSearch: Boolean = allowCwdLibmpv(),
    ): PreflightDiagnostics {
        val names = candidateLibraryNames(os)
        val dirs = candidateSearchDirectories(os, propertyDir, envDir, exeDir, cwd, isPackaged, allowCwdSearch)
        val resolved = findLibMpvFile(os, propertyDir, envDir, exeDir, cwd, isPackaged, allowCwdSearch)
        if (resolved == null) {
            val hint = when (os) {
                DesktopOs.MACOS ->
                    "Bundle LGPL libmpv.2.dylib/libmpv.dylib into Contents/Frameworks or Contents/app (or macos/.tools/mpv-lgpl), install LGPL mpv in /opt/homebrew/lib, or set DIALBIRD_MPV_DIR."
                DesktopOs.LINUX ->
                    "Bundle LGPL libmpv.so.2/libmpv.so into lib/app (or linux/.tools/mpv-lgpl), install distro libmpv2 (/usr/lib/x86_64-linux-gnu or aarch64), or set DIALBIRD_MPV_DIR."
                DesktopOs.WINDOWS ->
                    "Bundle LGPL libmpv-2.dll into windows/.tools/mpv-lgpl or the app directory, or set DIALBIRD_MPV_DIR."
            }
            val searchedPreview = dirs.take(8).joinToString(", ") { it.path }
            return PreflightDiagnostics(
                os = os,
                available = false,
                resolvedFile = null,
                lgplVerified = false,
                gplMarkersFound = emptyList(),
                candidateNames = names,
                searchedDirectories = dirs,
                summary = "Missing LGPL libmpv for $os (expected ${names.joinToString(" or ")}; searched: $searchedPreview)",
                remediationHint = hint,
            )
        }
        val lgpl = verifyLgplBinaryWithCompanions(resolved)
        if (!lgpl.isLgplVerified) {
            return PreflightDiagnostics(
                os = os,
                available = false,
                resolvedFile = resolved,
                lgplVerified = false,
                gplMarkersFound = lgpl.gplMarkersFound,
                candidateNames = names,
                searchedDirectories = dirs,
                summary = "Refusing non-LGPL libmpv for $os at ${resolved.absolutePath}: ${lgpl.detail}",
                remediationHint = "Replace ${resolved.name} with an LGPL build compiled without --enable-gpl, libx264, or libx265.",
            )
        }
        return PreflightDiagnostics(
            os = os,
            available = true,
            resolvedFile = resolved,
            lgplVerified = true,
            gplMarkersFound = emptyList(),
            candidateNames = names,
            searchedDirectories = dirs,
            summary = "LGPL libmpv ready for $os: ${resolved.absolutePath}",
            remediationHint = null,
        )
    }

    // On glibc a native library may register thread-local destructors. dlclose from
    // JNA's shutdown hook can unmap those callbacks before the JVM thread exits.
    // Hold only the library mapping for process lifetime. Every playback session
    // still tears down its own render context, threads and mpv handle normally.
    internal fun openLibrary(file: File, os: DesktopOs = detectDesktopOs()): LibMpvApi {
        if (os == DesktopOs.WINDOWS) {
            // Resolve dependencies beside the verified DLL and in System32 for this load only.
            // SetDllDirectoryW also affects unrelated libraries and child processes.
            val searchDllLoadDir = 0x00000100
            val searchSystem32 = 0x00000800
            return Native.load(
                file.absolutePath,
                LibMpvApi::class.java,
                mapOf(Library.OPTION_OPEN_FLAGS to (searchDllLoadDir or searchSystem32)),
            )
        }
        if (os != DesktopOs.LINUX) return Native.load(file.absolutePath, LibMpvApi::class.java)
        val rtldNow = 2
        val rtldNodelete = 0x1000
        return Native.load(
            file.absolutePath,
            LibMpvApi::class.java,
            mapOf(Library.OPTION_OPEN_FLAGS to (rtldNow or rtldNodelete)),
        )
    }

    private fun loadApi(): LibMpvApi {
        ensureLoopbackNoProxy()
        val os = detectDesktopOs()
        val libFile = findLibMpvFile(os = os)
        if (libFile != null) {
            val lgpl = verifyLgplBinaryWithCompanions(libFile)
            if (!lgpl.isLgplVerified) {
                val msg = "Refusing to load non-LGPL libmpv binary (${lgpl.detail})"
                lastLoadDiagnostic = msg
                throw UnsatisfiedLinkError(msg)
            }
            val dir = libFile.parentFile
            resolvedDllFile = libFile
            if (dir != null && os != DesktopOs.WINDOWS) {
                for (jnaName in fallbackJnaLibraryNames(os)) {
                    NativeLibrary.addSearchPath(jnaName, dir.absolutePath)
                }
                NativeLibrary.addSearchPath(libFile.name, dir.absolutePath)
            }
            return try {
                openLibrary(libFile, os).also {
                    lastLoadDiagnostic = "Loaded LGPL libmpv from ${libFile.absolutePath}"
                }
            } catch (failure: Throwable) {
                resolvedDllFile = null
                lastLoadDiagnostic = failure.message ?: "Could not load libmpv"
                throw failure
            }
        }
        var lastError: Throwable? = null
        val checkedFallbacks = HashSet<String>()
        for (fallbackName in fallbackJnaLibraryNames(os)) {
            val fallbackFile = findSystemFallbackLibraryFile(fallbackName, os)
            if (fallbackFile != null && checkedFallbacks.add(fallbackFile.absolutePath)) {
                val lgpl = verifyLgplBinaryWithCompanions(fallbackFile)
                if (!lgpl.isLgplVerified) {
                    val msg = "Refusing to load non-LGPL system libmpv binary (${lgpl.detail})"
                    lastLoadDiagnostic = msg
                    lastError = UnsatisfiedLinkError(msg)
                    continue
                }
                val loaded = runCatching {
                    resolvedDllFile = fallbackFile
                    openLibrary(fallbackFile, os)
                }
                if (loaded.isSuccess) {
                    lastLoadDiagnostic = "Loaded LGPL system libmpv from ${fallbackFile.absolutePath}"
                    return loaded.getOrThrow()
                }
                resolvedDllFile = null
                lastError = loaded.exceptionOrNull()
            }
        }
        val diag = diagnosePreflight(os = os)
        val fullMsg = "${diag.summary}. ${diag.remediationHint.orEmpty()}".trim()
        lastLoadDiagnostic = fullMsg
        throw UnsatisfiedLinkError(fullMsg).apply {
            if (lastError != null) initCause(lastError)
        }
    }

    internal fun candidateFallbackFileNames(fallbackName: String, os: DesktopOs = detectDesktopOs()): List<String> =
        when (os) {
            DesktopOs.WINDOWS -> listOf("$fallbackName.dll", "lib$fallbackName.dll", DLL_NAME).distinct()
            DesktopOs.MACOS -> listOf("lib$fallbackName.dylib", "$fallbackName.dylib").plus(MACOS_LIB_NAMES).distinct()
            DesktopOs.LINUX -> listOf("lib$fallbackName.so", "$fallbackName.so").plus(LINUX_LIB_NAMES).distinct()
        }

    internal fun findSystemFallbackLibraryFile(
        fallbackName: String,
        os: DesktopOs = detectDesktopOs(),
        jnaLibPath: String? = System.getProperty("jna.library.path"),
        javaLibPath: String? = System.getProperty("java.library.path"),
        envPath: String? = when (os) {
            DesktopOs.WINDOWS -> System.getenv("PATH")
            DesktopOs.MACOS -> listOfNotNull(
                System.getenv("DYLD_LIBRARY_PATH"),
                System.getenv("DYLD_FALLBACK_LIBRARY_PATH"),
            ).joinToString(File.pathSeparator)
            DesktopOs.LINUX -> System.getenv("LD_LIBRARY_PATH")
        },
        isPackaged: Boolean = isPackagedRuntime(),
        allowCwdSearch: Boolean = allowCwdLibmpv(),
    ): File? {
        val searchDirs = ArrayList<File>()
        fun addSplitDirs(raw: String?) {
            if (raw.isNullOrBlank()) return
            for (entry in raw.split(File.pathSeparatorChar)) {
                val trimmed = entry.trim()
                if (trimmed.isEmpty()) continue
                val dir = File(trimmed)
                if (!dir.isAbsolute && !allowCwdSearch) continue
                searchDirs.add(dir)
            }
        }
        if (!isPackaged || allowCwdSearch) {
            addSplitDirs(jnaLibPath)
            addSplitDirs(javaLibPath)
            addSplitDirs(envPath)
        }
        if (os == DesktopOs.WINDOWS) {
            System.getenv("SystemRoot")?.trim()?.takeIf { it.isNotEmpty() }?.let { sysRoot ->
                searchDirs.add(File(sysRoot, "System32"))
            }
        }
        searchDirs.addAll(
            candidateSearchDirectories(
                os = os,
                isPackaged = isPackaged,
                allowCwdSearch = allowCwdSearch,
            ),
        )

        val fileNames = candidateFallbackFileNames(fallbackName, os)
        for (dir in searchDirs.distinctBy { it.absolutePath }) {
            if (!dir.isDirectory) continue
            for (name in fileNames) {
                val candidate = File(dir, name)
                if (candidate.isFile) return candidate
            }
        }
        return null
    }

    fun getStringProp(mpv: Pointer, name: String): String? {
        val ptr = api.mpv_get_property_string(mpv, name) ?: return null
        return try {
            ptr.getString(0, "UTF-8")
        } finally {
            api.mpv_free(ptr)
        }
    }

    /**
     * Reusable 8-byte native scratch buffer per calling thread for synchronous scalar mpv property
     * reads/writes (`int64`, `double`, `flag`), avoiding per-call native `malloc`/`free`/`Cleaner`
     * churn on hot event/diagnostics loops.
     */
    private val scalarPropScratch: ThreadLocal<Memory> = ThreadLocal.withInitial { Memory(8) }

    fun getIntProp(mpv: Pointer, name: String): Long? {
        val mem = scalarPropScratch.get()
        mem.setLong(0, 0L)
        return try {
            val rc = api.mpv_get_property(mpv, name, MPV_FORMAT_INT64, mem)
            if (rc == 0) mem.getLong(0) else null
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun getFlagProp(mpv: Pointer, name: String): Boolean? {
        val mem = scalarPropScratch.get()
        mem.setLong(0, 0L)
        return try {
            val rc = api.mpv_get_property(mpv, name, MPV_FORMAT_FLAG, mem)
            if (rc == 0) mem.getInt(0) != 0 else null
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun getDoubleProp(mpv: Pointer, name: String): Double? {
        val mem = scalarPropScratch.get()
        mem.setLong(0, 0L)
        return try {
            val rc = api.mpv_get_property(mpv, name, MPV_FORMAT_DOUBLE, mem)
            if (rc == 0) mem.getDouble(0) else null
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun setIntProp(mpv: Pointer, name: String, value: Long): Int {
        val mem = scalarPropScratch.get()
        mem.setLong(0, value)
        return try {
            api.mpv_set_property(mpv, name, MPV_FORMAT_INT64, mem)
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun setDoubleProp(mpv: Pointer, name: String, value: Double): Int {
        val mem = scalarPropScratch.get()
        mem.setDouble(0, value)
        return try {
            api.mpv_set_property(mpv, name, MPV_FORMAT_DOUBLE, mem)
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun setFlagProp(mpv: Pointer, name: String, value: Boolean): Int {
        val mem = scalarPropScratch.get()
        mem.setLong(0, 0L)
        mem.setInt(0, if (value) 1 else 0)
        return try {
            api.mpv_set_property(mpv, name, MPV_FORMAT_FLAG, mem)
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    private fun verifyLgplBinaryWithCompanions(mainLib: File): LgplVerificationResult {
        val mainResult = verifyLgplBinary(mainLib)
        if (!mainResult.isLgplVerified) return mainResult
        val parent = mainLib.parentFile ?: return mainResult
        val companions = parent.listFiles { f ->
            if (!f.isFile || f == mainLib) return@listFiles false
            val low = f.name.lowercase()
            val isSharedLib = low.endsWith(".dll") || ".so" in low || low.endsWith(".dylib")
            isSharedLib && COMPANION_FFMPEG_PREFIXES.any { low.startsWith(it) }
        } ?: return mainResult
        for (companion in companions) {
            val res = verifyLgplBinary(companion)
            if (!res.isLgplVerified) return res
        }
        return mainResult
    }

    private val COMPANION_FFMPEG_PREFIXES = listOf(
        "avcodec", "libavcodec",
        "avformat", "libavformat",
        "avutil", "libavutil",
        "swresample", "libswresample",
        "swscale", "libswscale",
        "postproc", "libpostproc",
        "avfilter", "libavfilter",
        "libplacebo",
        "libass",
    )

    internal fun stripCrlfAndControl(raw: String): String =
        com.dialbird.app.data.playback.stripPlaybackHeaderControls(raw)

    fun command(mpv: Pointer, vararg args: String): Int =
        api.mpv_command(mpv, StringArray(args, "UTF-8"))

    fun commandAsync(mpv: Pointer, replyUserData: Long, vararg args: String): Int =
        api.mpv_command_async(mpv, replyUserData, StringArray(args, "UTF-8"))

    /**
     * Reusable contiguous `mpv_render_param` C array (`int type` + aligned `void *data`,
     * computed dynamically from `Native.POINTER_SIZE`: 8 bytes/entry +4 offset on 32-bit,
     * 16 bytes/entry +8 offset on 64-bit). Zero per-frame heap allocation once prepared.
     */
    class RenderParamList(maxEntries: Int) {
        private val capacity = maxEntries.also { require(it > 0) { "maxEntries must be positive" } }
        private val layout = computeRenderParamLayout(Native.POINTER_SIZE)
        internal val entrySize: Long get() = layout.entrySize
        internal val dataOffset: Long get() = layout.dataOffset
        val memory = Memory(capacity.toLong() * layout.entrySize)
        private val refs = ArrayList<Any>()
        private var count = 0

        fun clear() {
            count = 0
            refs.clear()
            memory.clear()
        }

        fun addPointer(type: Int, ptr: Pointer?) {
            check(count < capacity) { "RenderParamList overflow: count=$count, maxEntries=$capacity" }
            val offset = count * layout.entrySize
            memory.setInt(offset, type)
            memory.setPointer(offset + layout.dataOffset, ptr)
            count++
        }

        fun addCString(type: Int, value: String): Memory {
            val bytes = value.toByteArray(Charsets.UTF_8)
            val mem = Memory(bytes.size.toLong() + 1L)
            mem.write(0, bytes, 0, bytes.size)
            mem.setByte(bytes.size.toLong(), 0)
            refs.add(mem)
            addPointer(type, mem)
            return mem
        }

        fun addInt(type: Int, value: Int): Memory {
            val mem = Memory(4)
            mem.setInt(0, value)
            refs.add(mem)
            addPointer(type, mem)
            return mem
        }

        fun finish() {
            addPointer(MPV_RENDER_PARAM_INVALID, null)
        }
    }
}
