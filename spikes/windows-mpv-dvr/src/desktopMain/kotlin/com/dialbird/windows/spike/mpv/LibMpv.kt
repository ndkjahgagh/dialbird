package com.dialbird.windows.spike.mpv

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.Structure
import com.sun.jna.ptr.DoubleByReference
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import java.io.File

object MpvConstants {
    const val MPV_FORMAT_NONE = 0
    const val MPV_FORMAT_STRING = 1
    const val MPV_FORMAT_OSD_STRING = 2
    const val MPV_FORMAT_FLAG = 3
    const val MPV_FORMAT_INT64 = 4
    const val MPV_FORMAT_DOUBLE = 5

    const val MPV_EVENT_NONE = 0
    const val MPV_EVENT_SHUTDOWN = 1
    const val MPV_EVENT_LOG_MESSAGE = 2
    const val MPV_EVENT_START_FILE = 6
    const val MPV_EVENT_END_FILE = 7
    const val MPV_EVENT_FILE_LOADED = 8
    const val MPV_EVENT_VIDEO_RECONFIG = 17
    const val MPV_EVENT_PLAYBACK_RESTART = 21
    const val MPV_EVENT_PROPERTY_CHANGE = 22

    const val MPV_RENDER_PARAM_INVALID = 0
    const val MPV_RENDER_PARAM_API_TYPE = 1
    const val MPV_RENDER_PARAM_OPENGL_INIT_PARAMS = 2
    const val MPV_RENDER_PARAM_OPENGL_FBO = 3
    const val MPV_RENDER_PARAM_FLIP_Y = 4
    const val MPV_RENDER_PARAM_DEPTH = 5
    const val MPV_RENDER_PARAM_ADVANCED_CONTROL = 10
    const val MPV_RENDER_PARAM_NEXT_FRAME_INFO = 11
    const val MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME = 12
    const val MPV_RENDER_PARAM_SKIP_RENDERING = 13
    const val MPV_RENDER_PARAM_SW_SIZE = 17
    const val MPV_RENDER_PARAM_SW_FORMAT = 18
    const val MPV_RENDER_PARAM_SW_STRIDE = 19
    const val MPV_RENDER_PARAM_SW_POINTER = 20
    const val MPV_RENDER_PARAM_RENDERER = 23

    const val MPV_RENDER_API_TYPE_OPENGL = "opengl"
    const val MPV_RENDER_API_TYPE_SW = "sw"
    const val MPV_RENDER_UPDATE_FRAME = 1L shl 0

    const val MPV_RENDER_FRAME_INFO_PRESENT = 1L shl 0
    const val MPV_RENDER_FRAME_INFO_REDRAW = 1L shl 1
    const val MPV_RENDER_FRAME_INFO_REPEAT = 1L shl 2
}

@Structure.FieldOrder("type", "data")
open class MpvRenderParam : Structure() {
    @JvmField var type: Int = 0
    @JvmField var data: Pointer? = null

    class ByValue : MpvRenderParam(), Structure.ByValue
}

@Structure.FieldOrder("get_proc_address", "get_proc_address_ctx")
class MpvOpenGlInitParams : Structure() {
    @JvmField var get_proc_address: MpvGetProcAddressFn? = null
    @JvmField var get_proc_address_ctx: Pointer? = null
}

@Structure.FieldOrder("fbo", "w", "h", "internal_format")
class MpvOpenGlFbo : Structure() {
    @JvmField var fbo: Int = 0
    @JvmField var w: Int = 0
    @JvmField var h: Int = 0
    @JvmField var internal_format: Int = 0
}

@Structure.FieldOrder("flags", "target_time")
class MpvRenderFrameInfo : Structure() {
    @JvmField var flags: Long = 0
    @JvmField var target_time: Long = 0
}

@Structure.FieldOrder("event_id", "error", "reply_userdata", "data")
class MpvEvent(p: Pointer? = null) : Structure(p) {
    @JvmField var event_id: Int = 0
    @JvmField var error: Int = 0
    @JvmField var reply_userdata: Long = 0
    @JvmField var data: Pointer? = null

    init {
        if (p != null) read()
    }
}

@Structure.FieldOrder("prefix", "level", "text", "log_level")
class MpvEventLogMessage(p: Pointer) : Structure(p) {
    @JvmField var prefix: Pointer? = null
    @JvmField var level: Pointer? = null
    @JvmField var text: Pointer? = null
    @JvmField var log_level: Int = 0

    init {
        read()
    }
}

fun interface MpvRenderUpdateFn : Callback {
    fun invoke(cbCtx: Pointer?)
}

fun interface MpvGetProcAddressFn : Callback {
    fun invoke(ctx: Pointer?, name: String?): Pointer?
}

fun interface MpvWakeupFn : Callback {
    fun invoke(d: Pointer?)
}

interface LibMpvNative : Library {
    fun mpv_client_api_version(): Long
    fun mpv_error_string(error: Int): String
    fun mpv_free(data: Pointer?)
    fun mpv_create(): Pointer?
    fun mpv_initialize(ctx: Pointer): Int
    fun mpv_destroy(ctx: Pointer)
    fun mpv_terminate_destroy(ctx: Pointer)
    fun mpv_set_option(ctx: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_set_option_string(ctx: Pointer, name: String, data: String): Int
    fun mpv_command(ctx: Pointer, args: StringArray): Int
    fun mpv_command_async(ctx: Pointer, replyUserdata: Long, args: StringArray): Int
    fun mpv_set_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_set_property_string(ctx: Pointer, name: String, data: String): Int
    fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int
    fun mpv_get_property_string(ctx: Pointer, name: String): Pointer?
    fun mpv_request_log_messages(ctx: Pointer, minLevel: String): Int
    fun mpv_wait_event(ctx: Pointer, timeout: Double): Pointer
    fun mpv_wakeup(ctx: Pointer)
    fun mpv_set_wakeup_callback(ctx: Pointer, cb: MpvWakeupFn?, d: Pointer?)

    fun mpv_render_context_create(res: PointerByReference, mpv: Pointer, params: MpvRenderParam): Int
    fun mpv_render_context_set_parameter(ctx: Pointer, param: MpvRenderParam.ByValue): Int
    fun mpv_render_context_get_info(ctx: Pointer, param: MpvRenderParam.ByValue): Int
    fun mpv_render_context_set_update_callback(ctx: Pointer, callback: MpvRenderUpdateFn?, callbackCtx: Pointer?)
    fun mpv_render_context_update(ctx: Pointer): Long
    fun mpv_render_context_render(ctx: Pointer, params: MpvRenderParam): Int
    fun mpv_render_context_report_swap(ctx: Pointer)
    fun mpv_render_context_free(ctx: Pointer)
}

object LibMpvLoader {
    @Volatile
    private var instance: LibMpvNative? = null

    @Volatile
    var loadedPath: String? = null
        private set

    fun load(): LibMpvNative {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val resolved = resolveDllPath()
            loadedPath = resolved ?: "libmpv-2"
            val lib = if (resolved != null) {
                Native.load(resolved, LibMpvNative::class.java)
            } else {
                Native.load("libmpv-2", LibMpvNative::class.java)
            }
            instance = lib
            return lib
        }
    }

    fun resolveDllPath(): String? {
        val candidates = buildList {
            System.getProperty("dialbird.libmpv.path")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            System.getenv("DIALBIRD_LIBMPV_PATH")?.takeIf { it.isNotBlank() }?.let { add(File(it)) }
            val cwd = File(System.getProperty("user.dir"))
            add(File(cwd, ".tools/mpv-lgpl/libmpv-2.dll"))
            add(File(cwd, "libmpv-2.dll"))
            add(File(cwd, "app/libmpv-2.dll"))
            val appDir = runCatching {
                File(LibMpvLoader::class.java.protectionDomain.codeSource.location.toURI()).parentFile
            }.getOrNull()
            if (appDir != null) {
                add(File(appDir, "libmpv-2.dll"))
                add(File(appDir.parentFile, "libmpv-2.dll"))
            }
            add(File("spikes/windows-mpv-dvr/.tools/mpv-lgpl/libmpv-2.dll"))
            add(File("dialbird/spikes/windows-mpv-dvr/.tools/mpv-lgpl/libmpv-2.dll"))
        }
        return candidates.firstOrNull { it.isFile }?.absolutePath
    }
}

/**
 * Helper to allocate a C null-terminated UTF-8 string in JNA Memory.
 */
fun cStringMemory(value: String): Memory {
    val bytes = value.toByteArray(Charsets.UTF_8)
    val mem = Memory((bytes.size + 1).toLong())
    mem.write(0, bytes, 0, bytes.size)
    mem.setByte(bytes.size.toLong(), 0.toByte())
    return mem
}

fun LibMpvNative.checkErr(code: Int, op: String) {
    if (code < 0) {
        error("libmpv $op failed ($code): ${mpv_error_string(code)}")
    }
}

fun LibMpvNative.getDoubleProp(ctx: Pointer, name: String): Double? {
    val ref = DoubleByReference()
    val rc = mpv_get_property(ctx, name, MpvConstants.MPV_FORMAT_DOUBLE, ref.pointer)
    return if (rc >= 0) ref.value else null
}

fun LibMpvNative.getLongProp(ctx: Pointer, name: String): Long? {
    val ref = LongByReference()
    val rc = mpv_get_property(ctx, name, MpvConstants.MPV_FORMAT_INT64, ref.pointer)
    return if (rc >= 0) ref.value else null
}

fun LibMpvNative.getStringProp(ctx: Pointer, name: String): String? {
    val ptr = mpv_get_property_string(ctx, name) ?: return null
    return try {
        ptr.getString(0, "UTF-8")
    } finally {
        mpv_free(ptr)
    }
}

fun LibMpvNative.setInt64Option(ctx: Pointer, name: String, value: Long): Int {
    val mem = Memory(8)
    mem.setLong(0, value)
    return mpv_set_option(ctx, name, MpvConstants.MPV_FORMAT_INT64, mem)
}

fun LibMpvNative.setFlagOption(ctx: Pointer, name: String, value: Boolean): Int {
    val ref = IntByReference(if (value) 1 else 0)
    return mpv_set_option(ctx, name, MpvConstants.MPV_FORMAT_FLAG, ref.pointer)
}
