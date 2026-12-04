package com.dialbird.app.windows.desktop.player

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.Structure
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.io.File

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
 * Loads Dialbird's cached/packaged LGPL `libmpv-2.dll` safely across MSIX packaged installs,
 * `jpackage` app-images, Gradle runs, and automated tests.
 */
internal object LibMpvNative {
    const val DLL_NAME = "libmpv-2.dll"

    // mpv_format
    const val MPV_FORMAT_NONE = 0
    const val MPV_FORMAT_STRING = 1
    const val MPV_FORMAT_FLAG = 3
    const val MPV_FORMAT_INT64 = 4
    const val MPV_FORMAT_DOUBLE = 5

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

    @Volatile
    var resolvedDllFile: File? = null
        private set

    val api: LibMpvApi by lazy { loadApi() }

    fun isAvailable(): Boolean = runCatching { api }.isSuccess

    fun findLibMpvDirectory(): File? {
        val candidates = ArrayList<File>()
        System.getProperty("dialbird.mpv.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates.add(File(it)) }
        System.getenv("DIALBIRD_MPV_DIR")?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates.add(File(it)) }

        val selfCmd = ProcessHandle.current().info().command().orElse(null)?.let(::File)
        selfCmd?.parentFile?.let { exeDir ->
            candidates.add(exeDir)
            candidates.add(File(exeDir, "app"))
            candidates.add(File(exeDir, "bin"))
        }

        val cwd = File(System.getProperty("user.dir")).absoluteFile
        var cursor: File? = cwd
        repeat(4) {
            if (cursor != null) {
                candidates.add(cursor!!)
                candidates.add(File(cursor, "windows/.tools/mpv-lgpl"))
                candidates.add(File(cursor, "spikes/windows-mpv-dvr/.tools/mpv-lgpl"))
                cursor = cursor!!.parentFile
            }
        }
        return candidates.firstOrNull { dir -> File(dir, DLL_NAME).isFile }
    }

    private fun loadApi(): LibMpvApi {
        val dir = findLibMpvDirectory()
        if (dir != null) {
            val dll = File(dir, DLL_NAME)
            resolvedDllFile = dll
            NativeLibrary.addSearchPath("mpv-2", dir.absolutePath)
            NativeLibrary.addSearchPath(DLL_NAME, dir.absolutePath)
            Kernel32DllDir.INSTANCE?.SetDllDirectoryW((dir.absolutePath + "\u0000").toCharArray())
            return Native.load(dll.absolutePath, LibMpvApi::class.java)
        }
        return Native.load("mpv-2", LibMpvApi::class.java)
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
        val rc = api.mpv_get_property(mpv, name, MPV_FORMAT_INT64, mem)
        return if (rc == 0) mem.getLong(0) else null
    }

    fun getDoubleProp(mpv: Pointer, name: String): Double? {
        val mem = Memory(8)
        mem.clear()
        val rc = api.mpv_get_property(mpv, name, MPV_FORMAT_DOUBLE, mem)
        return if (rc == 0) mem.getDouble(0) else null
    }

    fun setDoubleProp(mpv: Pointer, name: String, value: Double): Int {
        val mem = Memory(8)
        mem.setDouble(0, value)
        return api.mpv_set_property(mpv, name, MPV_FORMAT_DOUBLE, mem)
    }

    fun setFlagProp(mpv: Pointer, name: String, value: Boolean): Int {
        val mem = Memory(4)
        mem.setInt(0, if (value) 1 else 0)
        return api.mpv_set_property(mpv, name, MPV_FORMAT_FLAG, mem)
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
        private val entrySize = 16L
        val memory = Memory(maxEntries.toLong() * entrySize)
        private val refs = ArrayList<Any>()
        private var count = 0

        fun clear() {
            count = 0
            refs.clear()
            memory.clear()
        }

        fun addPointer(type: Int, ptr: Pointer?) {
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
