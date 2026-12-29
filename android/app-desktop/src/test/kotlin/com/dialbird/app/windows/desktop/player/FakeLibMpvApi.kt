package com.dialbird.app.windows.desktop.player

import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.StringArray
import com.sun.jna.ptr.PointerByReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * In-memory `libmpv` for slot tests. It keeps property values, records every `loadfile`, and hands out only the
 * events a test delivers, so the order of engine calls and player events is fixed.
 */
internal class FakeLibMpvApi : LibMpvApi {

    class Load(val url: String, val paused: Boolean, val vid: String?)

    private class QueuedEvent(val id: Int, val data: Pointer?, val handled: CountDownLatch)

    val loads = CopyOnWriteArrayList<Load>()
    val strings = ConcurrentHashMap<String, String>()
    val options = ConcurrentHashMap<String, String>()

    /** Ends every load at once with this mpv error. */
    @Volatile
    var loadError: Int? = null
    var commandFailure = false
    var entryId: Long? = null
    private val flags = ConcurrentHashMap<String, Boolean>()
    private val events = LinkedBlockingQueue<QueuedEvent>()
    // JNA frees native memory once its Java owner is collected.
    private val retained = CopyOnWriteArrayList<Any>()

    @Volatile
    private var inFlight: CountDownLatch? = null

    /** Returns once the engine has finished handling the event. */
    fun deliver(eventId: Int, data: Pointer? = null) {
        val handled = CountDownLatch(1)
        events.put(QueuedEvent(eventId, data, handled))
        check(handled.await(5, TimeUnit.SECONDS)) { "mpv event $eventId was not handled" }
    }

    fun deliverIntProperty(name: String, value: Long) {
        val property = MpvEventProperty()
        val memory = Memory(8).apply { setLong(0, value) }
        property.name = name
        property.format = LibMpvNative.MPV_FORMAT_INT64
        property.data = memory
        property.write()
        retained.add(property)
        retained.add(memory)
        deliver(LibMpvNative.MPV_EVENT_PROPERTY_CHANGE, property.pointer)
    }

    private fun allocate(bytes: Long = 8L): Memory = Memory(bytes).also {
        it.clear()
        retained.add(it)
    }

    override fun mpv_create(): Pointer {
        strings.clear()
        options.clear()
        flags.clear()
        events.clear()
        return allocate()
    }

    override fun mpv_initialize(ctx: Pointer): Int = 0
    override fun mpv_destroy(ctx: Pointer) = Unit
    override fun mpv_terminate_destroy(ctx: Pointer) = Unit
    override fun mpv_set_option_string(ctx: Pointer, name: String, data: String): Int {
        options[name] = data
        return 0
    }

    override fun mpv_set_property_string(ctx: Pointer, name: String, data: String): Int {
        strings[name] = data
        return 0
    }

    override fun mpv_get_property_string(ctx: Pointer, name: String): Pointer? {
        val bytes = strings[name]?.toByteArray(Charsets.UTF_8) ?: return null
        return allocate(bytes.size + 1L).also { it.write(0L, bytes, 0, bytes.size) }
    }

    override fun mpv_get_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int {
        if (name == "playlist/0/id" && format == LibMpvNative.MPV_FORMAT_INT64) {
            data.setLong(0, entryId ?: return -1)
            return 0
        }
        val flag = flags[name]
        if (format != LibMpvNative.MPV_FORMAT_FLAG || flag == null) return -1
        data.setInt(0, if (flag) 1 else 0)
        return 0
    }

    override fun mpv_set_property(ctx: Pointer, name: String, format: Int, data: Pointer): Int {
        if (format == LibMpvNative.MPV_FORMAT_FLAG) flags[name] = data.getInt(0) != 0
        return 0
    }

    override fun mpv_observe_property(ctx: Pointer, replyUserdata: Long, name: String, format: Int): Int = 0
    override fun mpv_request_log_messages(ctx: Pointer, minLevel: String): Int = 0

    override fun mpv_command(ctx: Pointer, args: StringArray): Int {
        val command = args.getStringArray(0L, "UTF-8")
        if (command.firstOrNull() == "loadfile") {
            if (commandFailure) return -1
            loads.add(Load(url = command[1], paused = flags["pause"] == true, vid = strings["vid"]))
            loadError?.let { error ->
                val end = allocate(16).apply {
                    setInt(0, LibMpvNative.MPV_END_FILE_REASON_ERROR)
                    setInt(4, error)
                }
                events.put(QueuedEvent(LibMpvNative.MPV_EVENT_START_FILE, allocate(), CountDownLatch(1)))
                events.put(QueuedEvent(LibMpvNative.MPV_EVENT_END_FILE, end, CountDownLatch(1)))
            }
        }
        return 0
    }

    override fun mpv_command_async(ctx: Pointer, replyUserdata: Long, args: StringArray): Int = 0

    override fun mpv_wait_event(ctx: Pointer, timeout: Double): MpvEvent.ByReference? {
        inFlight?.countDown()
        inFlight = null
        val next = events.poll((timeout * 1000.0).toLong(), TimeUnit.MILLISECONDS) ?: return null
        inFlight = next.handled
        return MpvEvent.ByReference().apply {
            event_id = next.id
            data = next.data
        }
    }

    override fun mpv_wakeup(ctx: Pointer) {
        events.put(QueuedEvent(LibMpvNative.MPV_EVENT_NONE, null, CountDownLatch(1)))
    }

    override fun mpv_free(data: Pointer) = Unit
    override fun mpv_error_string(error: Int): String = "error $error"

    override fun mpv_render_context_create(res: PointerByReference, mpv: Pointer, params: Pointer): Int {
        res.value = allocate()
        return 0
    }

    override fun mpv_render_context_set_update_callback(
        ctx: Pointer,
        callback: MpvRenderUpdateCallback?,
        callbackCtx: Pointer?,
    ) = Unit

    override fun mpv_render_context_update(ctx: Pointer): Long = 0L
    override fun mpv_render_context_render(ctx: Pointer, params: Pointer): Int = 0
    override fun mpv_render_context_report_swap(ctx: Pointer) = Unit
    override fun mpv_render_context_free(ctx: Pointer) = Unit
}
