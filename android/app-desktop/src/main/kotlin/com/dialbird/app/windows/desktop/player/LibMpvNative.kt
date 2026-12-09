package com.dialbird.app.windows.desktop.player

import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.detectDesktopOs
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.Structure
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.File
import java.lang.ref.Reference

internal interface MpvWakeupCallback : Callback {
    fun invoke(d: Pointer?)
}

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

@Structure.FieldOrder("reason", "error")
internal open class MpvEventEndFile(p: Pointer) : Structure(p) {
    @JvmField var reason: Int = 0
    @JvmField var error: Int = 0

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
    fun mpv_set_wakeup_callback(ctx: Pointer, cb: MpvWakeupCallback?, d: Pointer?)
    fun mpv_free(data: Pointer)
    fun mpv_error_string(error: Int): String

    fun mpv_render_context_create(res: PointerByReference, mpv: Pointer, params: Pointer): Int
    fun mpv_render_context_set_update_callback(ctx: Pointer, callback: MpvRenderUpdateCallback?, callbackCtx: Pointer?)
    fun mpv_render_context_update(ctx: Pointer): Long
    fun mpv_render_context_render(ctx: Pointer, params: Pointer): Int
    fun mpv_render_context_report_swap(ctx: Pointer)
    fun mpv_render_context_free(ctx: Pointer)
}

internal interface Kernel32DllDir : StdCallLibrary {
    fun SetDllDirectoryW(lpPathName: CharArray?): Boolean

    companion object {
        val INSTANCE: Kernel32DllDir? by lazy {
            if (!Platform.isWindows()) null
            else runCatching { Native.load("kernel32", Kernel32DllDir::class.java) }.getOrNull()
        }
    }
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
    const val MPV_FORMAT_NONE = 0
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
    const val MPV_EVENT_IDLE = 11
    const val MPV_EVENT_VIDEO_RECONFIG = 17
    const val MPV_EVENT_AUDIO_RECONFIG = 18
    const val MPV_EVENT_SEEK = 20
    const val MPV_EVENT_PLAYBACK_RESTART = 21
    const val MPV_EVENT_PROPERTY_CHANGE = 22

    // mpv_end_file_reason
    const val MPV_END_FILE_REASON_EOF = 0
    const val MPV_END_FILE_REASON_STOP = 2
    const val MPV_END_FILE_REASON_QUIT = 3
    const val MPV_END_FILE_REASON_ERROR = 4

    // mpv_render_param_type
    const val MPV_RENDER_PARAM_INVALID = 0
    const val MPV_RENDER_PARAM_API_TYPE = 1
    const val MPV_RENDER_PARAM_OPENGL_INIT_PARAMS = 2
    const val MPV_RENDER_PARAM_OPENGL_FBO = 3
    const val MPV_RENDER_PARAM_FLIP_Y = 4
    const val MPV_RENDER_PARAM_ADVANCED_CONTROL = 10
    const val MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME = 12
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

    private val FORBIDDEN_GPL_MARKERS = listOf(
        "libx264",
        "x264_encoder_open",
        "libx265",
        "x265_encoder_open",
        "This build of mpv is licensed under the GPL",
        "--enable-gpl",
        "--enable-nonfree",
        "-Dgpl=true",
    )

    @Volatile
    var resolvedDllFile: File? = null
        private set

    val resolvedLibraryFile: File?
        get() = resolvedDllFile

    @Volatile
    var lastLoadDiagnostic: String? = null
        private set

    val api: LibMpvApi by lazy { loadApi() }

    fun isAvailable(): Boolean = runCatching { api }.isSuccess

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
     * Scans a resolved `libmpv` binary in bounded chunks for forbidden GPL markers
     * (`libx264`, `libx265`, `--enable-gpl`, `-Dgpl=true`, etc.) so Dialbird never ships
     * or loads a GPL-contaminated `libmpv` build.
     */
    fun verifyLgplBinary(file: File): LgplVerificationResult {
        if (!file.isFile) {
            return LgplVerificationResult(
                file = file,
                isLgplVerified = false,
                gplMarkersFound = emptyList(),
                detail = "Library file does not exist: ${file.absolutePath}",
            )
        }
        val markerBytes = FORBIDDEN_GPL_MARKERS.map { it to it.toByteArray(Charsets.US_ASCII) }
        val maxMarkerLen = markerBytes.maxOf { it.second.size }
        val found = LinkedHashSet<String>()
        val chunkSize = 64 * 1024
        val buf = ByteArray(chunkSize + maxMarkerLen)
        var carry = 0
        runCatching {
            file.inputStream().buffered().use { inp ->
                while (true) {
                    val read = inp.read(buf, carry, chunkSize)
                    if (read <= 0) break
                    val totalLen = carry + read
                    for ((label, needle) in markerBytes) {
                        if (label !in found && containsBytes(buf, totalLen, needle)) {
                            found.add(label)
                        }
                    }
                    if (found.size == markerBytes.size) break
                    val nextCarry = minOf(maxMarkerLen - 1, totalLen)
                    System.arraycopy(buf, totalLen - nextCarry, buf, 0, nextCarry)
                    carry = nextCarry
                }
            }
        }.onFailure { err ->
            return LgplVerificationResult(
                file = file,
                isLgplVerified = false,
                gplMarkersFound = emptyList(),
                detail = "Failed reading library for LGPL verification (${file.absolutePath}): ${err.message}",
            )
        }
        val markersList = found.toList()
        return if (markersList.isEmpty()) {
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
    }

    private fun containsBytes(haystack: ByteArray, haystackLen: Int, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystackLen < needle.size) return false
        val limit = haystackLen - needle.size
        outer@ for (i in 0..limit) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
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

    private fun loadApi(): LibMpvApi {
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
            if (dir != null) {
                for (jnaName in fallbackJnaLibraryNames(os)) {
                    NativeLibrary.addSearchPath(jnaName, dir.absolutePath)
                }
                NativeLibrary.addSearchPath(libFile.name, dir.absolutePath)
                if (os == DesktopOs.WINDOWS) {
                    Kernel32DllDir.INSTANCE?.SetDllDirectoryW((dir.absolutePath + "\u0000").toCharArray())
                }
            }
            lastLoadDiagnostic = "Loaded LGPL libmpv from ${libFile.absolutePath}"
            return Native.load(libFile.absolutePath, LibMpvApi::class.java)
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
                    Native.load(fallbackFile.absolutePath, LibMpvApi::class.java)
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

    fun getIntProp(mpv: Pointer, name: String): Long? {
        val mem = Memory(8)
        mem.clear()
        return try {
            val rc = api.mpv_get_property(mpv, name, MPV_FORMAT_INT64, mem)
            if (rc == 0) mem.getLong(0) else null
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun getFlagProp(mpv: Pointer, name: String): Boolean? {
        val mem = Memory(4)
        mem.clear()
        return try {
            val rc = api.mpv_get_property(mpv, name, MPV_FORMAT_FLAG, mem)
            if (rc == 0) mem.getInt(0) != 0 else null
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun getDoubleProp(mpv: Pointer, name: String): Double? {
        val mem = Memory(8)
        mem.clear()
        return try {
            val rc = api.mpv_get_property(mpv, name, MPV_FORMAT_DOUBLE, mem)
            if (rc == 0) mem.getDouble(0) else null
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun setIntProp(mpv: Pointer, name: String, value: Long): Int {
        val mem = Memory(8)
        mem.setLong(0, value)
        return try {
            api.mpv_set_property(mpv, name, MPV_FORMAT_INT64, mem)
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun setDoubleProp(mpv: Pointer, name: String, value: Double): Int {
        val mem = Memory(8)
        mem.setDouble(0, value)
        return try {
            api.mpv_set_property(mpv, name, MPV_FORMAT_DOUBLE, mem)
        } finally {
            Reference.reachabilityFence(mem)
        }
    }

    fun setFlagProp(mpv: Pointer, name: String, value: Boolean): Int {
        val mem = Memory(4)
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
    )

    internal fun buildSanitizedHttpHeaderFields(headers: Map<String, String>): List<String> {
        if (headers.isEmpty()) return emptyList()
        val out = ArrayList<String>(headers.size)
        for ((rawKey, rawVal) in headers) {
            val cleanKey = stripCrlfAndControl(rawKey).replace(":", "").trim()
            if (cleanKey.isEmpty()) continue
            val cleanVal = stripCrlfAndControl(rawVal).trim()
            out.add("$cleanKey: $cleanVal")
        }
        return out
    }

    internal fun stripCrlfAndControl(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch == '\r' || ch == '\n' || ch.code < 0x20 || ch.code == 0x7F) continue
            sb.append(ch)
        }
        return sb.toString()
    }

    fun command(mpv: Pointer, vararg args: String): Int =
        api.mpv_command(mpv, StringArray(args, "UTF-8"))

    fun commandAsync(mpv: Pointer, replyUserData: Long, vararg args: String): Int =
        api.mpv_command_async(mpv, replyUserData, StringArray(args, "UTF-8"))

    /**
     * Reusable contiguous `mpv_render_param` C array (`16` bytes per entry on x64:
     * `int type` (+4 pad) + `void *data`). Zero per-frame heap allocation once prepared.
     */
    class RenderParamList(maxEntries: Int) {
        private val capacity = maxEntries.also { require(it > 0) { "maxEntries must be positive" } }
        private val entrySize = 16L
        val memory = Memory(capacity.toLong() * entrySize)
        private val refs = ArrayList<Any>()
        private var count = 0

        fun clear() {
            count = 0
            refs.clear()
            memory.clear()
        }

        fun addPointer(type: Int, ptr: Pointer?) {
            check(count < capacity) { "RenderParamList overflow: count=$count, maxEntries=$capacity" }
            val offset = count * entrySize
            memory.setInt(offset, type)
            memory.setPointer(offset + 8L, ptr)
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

        fun addLong(type: Int, value: Long): Memory {
            val mem = Memory(8)
            mem.setLong(0, value)
            refs.add(mem)
            addPointer(type, mem)
            return mem
        }

        fun addIntPair(type: Int, a: Int, b: Int): Memory {
            val mem = Memory(8)
            mem.setInt(0, a)
            mem.setInt(4, b)
            refs.add(mem)
            addPointer(type, mem)
            return mem
        }

        fun finish() {
            addPointer(MPV_RENDER_PARAM_INVALID, null)
        }
    }
}
