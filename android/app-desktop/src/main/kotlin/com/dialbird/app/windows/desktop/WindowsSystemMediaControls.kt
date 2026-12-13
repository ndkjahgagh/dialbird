package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdStore
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Guid
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Window
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-38: Windows System Media Transport Controls (the OS media session behind the volume / media flyout and the
 * lock screen) for the main window, through the documented Win32 interop
 * `ISystemMediaTransportControlsInterop::GetForWindow`.
 *
 * Shows the current channel / title, reflects play / pause, and routes the flyout's (and Bluetooth headset /
 * keyboard) Play, Pause, Stop, Next and Previous buttons back into the player. All WinRT calls run on one
 * dedicated MTA thread; any native failure disables the bridge for the session instead of affecting playback.
 * Set `-Ddialbird.smtc=false` to turn it off.
 */
class WindowsSystemMediaControls(
    private val onButton: (Button) -> Unit,
    private val backendFactory: () -> Backend? = {
        if (Platform.isWindows() && System.getProperty(PROP_ENABLED, "true") != "false") WinRtSmtcBackend() else null
    },
) : Closeable {

    enum class Button { PLAY, PAUSE, STOP, NEXT, PREVIOUS, OTHER }

    data class MediaState(
        val active: Boolean,
        val title: String = "",
        val subtitle: String = "",
        val isPlaying: Boolean = false,
        val canSkip: Boolean = false,
    )

    interface Backend : Closeable {
        /** Binds to [hwnd] (native window handle) and starts delivering button presses; false when unsupported. */
        fun attach(hwnd: Long, onButton: (Int) -> Unit): Boolean
        fun apply(state: MediaState)
    }

    private val closed = AtomicBoolean(false)
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dialbird-smtc").apply { isDaemon = true }
    }
    private var backend: Backend? = null
    private var attachedHwnd = 0L
    private var disabled = false
    private var lastApplied: MediaState? = null

    /** Publishes [state] for [window] (no-op off Windows, before the window is displayable, or after a failure). */
    fun update(window: Window?, state: MediaState) {
        if (closed.get()) return
        val hwnd = window?.takeIf { it.isDisplayable && Platform.isWindows() }
            ?.let { runCatching { Pointer.nativeValue(Native.getWindowPointer(it)) }.getOrNull() }
            ?: 0L
        updateHandle(hwnd, state)
    }

    internal fun updateHandle(hwnd: Long, state: MediaState) {
        if (closed.get()) return
        runCatching { executor.execute { applyOnWorker(hwnd, state) } }
    }

    /** Test hook: waits until previously queued updates have been applied. */
    internal fun awaitIdle() {
        runCatching { executor.submit {}.get(2, TimeUnit.SECONDS) }
    }

    private fun applyOnWorker(hwnd: Long, state: MediaState) {
        if (closed.get() || disabled) return
        try {
            if (backend == null) {
                if (!state.active || hwnd == 0L) return
                val created = backendFactory() ?: run {
                    disabled = true
                    return
                }
                if (!created.attach(hwnd) { raw -> onButton(buttonFor(raw)) }) {
                    runCatching { created.close() }
                    disabled = true
                    return
                }
                backend = created
                attachedHwnd = hwnd
            }
            if (lastApplied == state) return
            backend?.apply(state)
            lastApplied = state
        } catch (_: Throwable) {
            runCatching { backend?.close() }
            backend = null
            disabled = true
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            executor.submit {
                runCatching { backend?.apply(MediaState(active = false)) }
                runCatching { backend?.close() }
                backend = null
            }.get(500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Throwable) {
        }
        executor.shutdownNow()
    }

    companion object {
        const val PROP_ENABLED = "dialbird.smtc"

        /** `SystemMediaTransportControlsButton`: Play=0, Pause=1, Stop=2, Record=3, FF=4, Rewind=5, Next=6, Previous=7. */
        fun buttonFor(raw: Int): Button = when (raw) {
            0 -> Button.PLAY
            1 -> Button.PAUSE
            2 -> Button.STOP
            6 -> Button.NEXT
            7 -> Button.PREVIOUS
            else -> Button.OTHER
        }

        /** `MediaPlaybackStatus`: Closed=0, Changing=1, Stopped=2, Playing=3, Paused=4. */
        fun playbackStatusFor(state: MediaState): Int = when {
            !state.active -> 0
            state.isPlaying -> 3
            else -> 4
        }

        /**
         * Routes an OS media-session button into the store (Play/Pause are explicit, not toggles). [allowStart] false
         * (window hidden to the tray with playback stopped or paused) ignores Play / Next / Previous so a button press
         * never restarts playback invisibly; Pause and Stop always work.
         */
        fun dispatch(store: DialbirdStore, button: Button, isPlaying: Boolean, allowStart: Boolean = true) {
            val playerOpen = store.uiState.value.singlePlayer.isSinglePlayerOpen
            if (!playerOpen) return
            when (button) {
                Button.PLAY -> if (!isPlaying && allowStart) store.togglePauseSinglePlayer()
                Button.PAUSE -> if (isPlaying) store.togglePauseSinglePlayer()
                Button.STOP -> store.closeSinglePlayer()
                Button.NEXT -> if (allowStart) store.zapChannel(1)
                Button.PREVIOUS -> if (allowStart) store.zapChannel(-1)
                Button.OTHER -> Unit
            }
        }
    }
}

/** WinRT SMTC via raw COM vtables (JNA). Every call happens on the [WindowsSystemMediaControls] worker thread. */
internal class WinRtSmtcBackend : WindowsSystemMediaControls.Backend {

    private interface Combase : StdCallLibrary {
        fun RoInitialize(initType: Int): Int
        fun WindowsCreateString(source: WString?, length: Int, string: PointerByReference): Int
        fun WindowsDeleteString(string: Pointer?): Int
        fun RoGetActivationFactory(activatableClassId: Pointer?, iid: Guid.GUID, factory: PointerByReference): Int

        companion object {
            val INSTANCE: Combase by lazy { Native.load("combase", Combase::class.java) as Combase }
        }
    }

    private var smtc: Pointer? = null
    private var handler: ButtonPressedHandler? = null
    private var token: Long = 0L
    private var hasToken = false

    private fun vcall(obj: Pointer, index: Int, vararg args: Any?): Int {
        val vtbl = obj.getPointer(0)
        val fn = Function.getFunction(vtbl.getPointer(index.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
        return fn.invokeInt(arrayOf<Any?>(obj, *args))
    }

    private fun release(obj: Pointer?) {
        if (obj != null) runCatching { vcall(obj, VT_RELEASE) }
    }

    private fun check(hr: Int, what: String) {
        if (hr < 0) throw IllegalStateException("$what failed: 0x${Integer.toHexString(hr)}")
    }

    private fun <T> withHString(value: String, block: (Pointer?) -> T): T {
        val ref = PointerByReference()
        check(Combase.INSTANCE.WindowsCreateString(if (value.isEmpty()) null else WString(value), value.length, ref), "WindowsCreateString")
        try {
            return block(ref.value)
        } finally {
            Combase.INSTANCE.WindowsDeleteString(ref.value)
        }
    }

    override fun attach(hwnd: Long, onButton: (Int) -> Unit): Boolean {
        val combase = Combase.INSTANCE
        val init = combase.RoInitialize(RO_INIT_MULTITHREADED)
        if (init < 0 && init != RPC_E_CHANGED_MODE) return false
        val factoryRef = PointerByReference()
        withHString(CLASS_SMTC) { cls ->
            check(combase.RoGetActivationFactory(cls, Guid.GUID.fromString(IID_SMTC_INTEROP), factoryRef), "RoGetActivationFactory")
        }
        val interop = factoryRef.value ?: return false
        try {
            val smtcRef = PointerByReference()
            check(vcall(interop, VT_INTEROP_GET_FOR_WINDOW, Pointer(hwnd), Guid.GUID.fromString(IID_SMTC), smtcRef), "GetForWindow")
            smtc = smtcRef.value ?: return false
        } finally {
            release(interop)
        }
        val controls = smtc ?: return false
        val h = ButtonPressedHandler(onButton)
        val tokenRef = LongByReference()
        check(vcall(controls, VT_SMTC_ADD_BUTTON_PRESSED, h.comObject, tokenRef), "add_ButtonPressed")
        handler = h
        token = tokenRef.value
        hasToken = true
        check(vcall(controls, VT_SMTC_PUT_IS_ENABLED, 1), "put_IsEnabled")
        return true
    }

    override fun apply(state: WindowsSystemMediaControls.MediaState) {
        val controls = smtc ?: return
        val enabled = if (state.active) 1 else 0
        check(vcall(controls, VT_SMTC_PUT_IS_PLAY_ENABLED, enabled), "put_IsPlayEnabled")
        check(vcall(controls, VT_SMTC_PUT_IS_PAUSE_ENABLED, enabled), "put_IsPauseEnabled")
        check(vcall(controls, VT_SMTC_PUT_IS_STOP_ENABLED, enabled), "put_IsStopEnabled")
        val skip = if (state.active && state.canSkip) 1 else 0
        check(vcall(controls, VT_SMTC_PUT_IS_NEXT_ENABLED, skip), "put_IsNextEnabled")
        check(vcall(controls, VT_SMTC_PUT_IS_PREVIOUS_ENABLED, skip), "put_IsPreviousEnabled")
        check(vcall(controls, VT_SMTC_PUT_PLAYBACK_STATUS, WindowsSystemMediaControls.playbackStatusFor(state)), "put_PlaybackStatus")

        val updaterRef = PointerByReference()
        check(vcall(controls, VT_SMTC_GET_DISPLAY_UPDATER, updaterRef), "get_DisplayUpdater")
        val updater = updaterRef.value ?: return
        try {
            if (!state.active) {
                check(vcall(updater, VT_UPDATER_CLEAR_ALL), "ClearAll")
            } else {
                check(vcall(updater, VT_UPDATER_PUT_TYPE, MEDIA_PLAYBACK_TYPE_VIDEO), "put_Type")
                val videoRef = PointerByReference()
                check(vcall(updater, VT_UPDATER_GET_VIDEO_PROPERTIES, videoRef), "get_VideoProperties")
                videoRef.value?.let { video ->
                    try {
                        withHString(state.title.take(MAX_TEXT)) { check(vcall(video, VT_VIDEO_PUT_TITLE, it), "put_Title") }
                        withHString(state.subtitle.take(MAX_TEXT)) { check(vcall(video, VT_VIDEO_PUT_SUBTITLE, it), "put_Subtitle") }
                    } finally {
                        release(video)
                    }
                }
            }
            check(vcall(updater, VT_UPDATER_UPDATE), "Update")
        } finally {
            release(updater)
        }
    }

    override fun close() {
        val controls = smtc
        smtc = null
        if (controls != null) {
            runCatching { vcall(controls, VT_SMTC_PUT_IS_ENABLED, 0) }
            if (hasToken) runCatching { vcall(controls, VT_SMTC_REMOVE_BUTTON_PRESSED, token) }
            release(controls)
        }
        hasToken = false
        handler = null
    }

    /** Minimal agile COM object implementing `TypedEventHandler<SystemMediaTransportControls, ...ButtonPressedEventArgs>`. */
    private class ButtonPressedHandler(private val onButton: (Int) -> Unit) {
        interface QueryInterfaceFn : StdCallLibrary.StdCallCallback {
            fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int
        }
        interface RefCountFn : StdCallLibrary.StdCallCallback {
            fun invoke(self: Pointer?): Int
        }
        interface InvokeFn : StdCallLibrary.StdCallCallback {
            fun invoke(self: Pointer?, sender: Pointer?, args: Pointer?): Int
        }

        private val refs = AtomicInteger(1)
        private val accepted = listOf(IID_IUNKNOWN, IID_IAGILE_OBJECT, IID_BUTTON_PRESSED_HANDLER).map { Guid.GUID.fromString(it) }

        // Strong references: the native side calls these for as long as the handler is registered.
        private val qi = object : QueryInterfaceFn {
            override fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int {
                if (ppv == null) return E_POINTER
                val requested = riid?.let { runCatching { Guid.GUID(it) }.getOrNull() }
                return if (requested != null && accepted.any { it == requested }) {
                    ppv.setPointer(0, comObject)
                    refs.incrementAndGet()
                    0
                } else {
                    ppv.setPointer(0, Pointer.NULL)
                    E_NOINTERFACE
                }
            }
        }
        private val addRef = object : RefCountFn {
            override fun invoke(self: Pointer?): Int = refs.incrementAndGet()
        }
        private val releaseFn = object : RefCountFn {
            override fun invoke(self: Pointer?): Int = refs.decrementAndGet().coerceAtLeast(0)
        }
        private val invokeFn = object : InvokeFn {
            override fun invoke(self: Pointer?, sender: Pointer?, args: Pointer?): Int {
                if (args == null) return 0
                val button = IntByReference(-1)
                val vtbl = args.getPointer(0)
                val getButton = Function.getFunction(vtbl.getPointer(VT_ARGS_GET_BUTTON.toLong() * Native.POINTER_SIZE), Function.ALT_CONVENTION)
                if (getButton.invokeInt(arrayOf<Any?>(args, button)) >= 0) runCatching { onButton(button.value) }
                return 0
            }
        }

        private val vtable = Memory(4L * Native.POINTER_SIZE).apply {
            setPointer(0L * Native.POINTER_SIZE, com.sun.jna.CallbackReference.getFunctionPointer(qi))
            setPointer(1L * Native.POINTER_SIZE, com.sun.jna.CallbackReference.getFunctionPointer(addRef))
            setPointer(2L * Native.POINTER_SIZE, com.sun.jna.CallbackReference.getFunctionPointer(releaseFn))
            setPointer(3L * Native.POINTER_SIZE, com.sun.jna.CallbackReference.getFunctionPointer(invokeFn))
        }
        val comObject: Memory = Memory(Native.POINTER_SIZE.toLong()).apply { setPointer(0, vtable) }
    }

    private companion object {
        const val CLASS_SMTC = "Windows.Media.SystemMediaTransportControls"
        const val IID_SMTC_INTEROP = "{ddb0472d-c911-4a1f-86d9-dc3d71a95f5a}"
        const val IID_SMTC = "{99fa3ff4-1742-42a6-902e-087d41f965ec}"
        const val IID_BUTTON_PRESSED_HANDLER = "{0557e996-7b23-5bae-aa81-ea0d671143a4}"
        const val IID_IUNKNOWN = "{00000000-0000-0000-c000-000000000046}"
        const val IID_IAGILE_OBJECT = "{94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90}"

        const val RO_INIT_MULTITHREADED = 1
        const val RPC_E_CHANGED_MODE = 0x80010106.toInt()
        const val E_NOINTERFACE = 0x80004002.toInt()
        const val E_POINTER = 0x80004003.toInt()
        const val MEDIA_PLAYBACK_TYPE_VIDEO = 2
        const val MAX_TEXT = 256

        const val VT_RELEASE = 2

        // IInspectable occupies slots 0..5.
        const val VT_INTEROP_GET_FOR_WINDOW = 6

        // ISystemMediaTransportControls
        const val VT_SMTC_PUT_PLAYBACK_STATUS = 7
        const val VT_SMTC_GET_DISPLAY_UPDATER = 8
        const val VT_SMTC_PUT_IS_ENABLED = 11
        const val VT_SMTC_PUT_IS_PLAY_ENABLED = 13
        const val VT_SMTC_PUT_IS_STOP_ENABLED = 15
        const val VT_SMTC_PUT_IS_PAUSE_ENABLED = 17
        const val VT_SMTC_PUT_IS_PREVIOUS_ENABLED = 25
        const val VT_SMTC_PUT_IS_NEXT_ENABLED = 27
        const val VT_SMTC_ADD_BUTTON_PRESSED = 32
        const val VT_SMTC_REMOVE_BUTTON_PRESSED = 33

        // ISystemMediaTransportControlsDisplayUpdater
        const val VT_UPDATER_PUT_TYPE = 7
        const val VT_UPDATER_GET_VIDEO_PROPERTIES = 13
        const val VT_UPDATER_CLEAR_ALL = 16
        const val VT_UPDATER_UPDATE = 17

        // IVideoDisplayProperties
        const val VT_VIDEO_PUT_TITLE = 7
        const val VT_VIDEO_PUT_SUBTITLE = 9

        // ISystemMediaTransportControlsButtonPressedEventArgs
        const val VT_ARGS_GET_BUTTON = 6
    }
}
