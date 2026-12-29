package com.dialbird.app.windows.desktop

import com.dialbird.app.DialbirdStore
import com.sun.jna.CallbackReference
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
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * D-38: OS media session integration (Windows System Media Transport Controls behind the volume/media flyout and
 * lock screen via `ISystemMediaTransportControlsInterop::GetForWindow`, plus Linux MPRIS2 D-Bus session export).
 *
 * Shows the current channel / title, reflects play / pause, and routes the OS media session's (and Bluetooth
 * headset / keyboard) Play, Pause, Stop, Next and Previous buttons back into the player. All native WinRT calls
 * run on one dedicated MTA thread; any native failure disables the bridge for the session instead of affecting
 * playback. Set `-Ddialbird.smtc=false` to turn it off.
 */
class WindowsSystemMediaControls(
    private val onButton: (Button) -> Unit,
    private val backendFactory: () -> Backend? = { defaultBackendForCurrentOs() },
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

    @Volatile
    private var backendAttached = false

    /** True while an OS media-session backend (Windows SMTC or Linux MPRIS2) is currently attached. */
    val isBackendAttached: Boolean
        get() = backendAttached && !closed.get()

    /** Publishes [state] for [window] (no-op when unsupported, before the window is displayable, or after a failure). */
    fun update(window: Window?, state: MediaState) {
        if (closed.get()) return
        val hwnd = when {
            window == null || !window.isDisplayable -> 0L
            Platform.isWindows() -> runCatching { Pointer.nativeValue(Native.getWindowPointer(window)) }.getOrNull() ?: 0L
            Platform.isLinux() || Platform.isMac() -> runCatching { Pointer.nativeValue(Native.getWindowPointer(window)) }
                .getOrNull()
                ?.takeIf { it != 0L }
                ?: System.identityHashCode(window).toLong().let { if (it == 0L) 1L else it }
            else -> 0L
        }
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
            val currentBackend = backend
            if (currentBackend != null && hwnd != 0L && hwnd != attachedHwnd) {
                // Window HWND changed (recreated native window): cleanly tear down and rebind SMTC.
                runCatching { currentBackend.apply(MediaState(active = false)) }
                runCatching { currentBackend.close() }
                backend = null
                backendAttached = false
                attachedHwnd = 0L
                lastApplied = null
            }
            if (backend == null) {
                if (!state.active || hwnd == 0L) return
                val created = backendFactory() ?: run {
                    disabled = true
                    return
                }
                backend = created // own the backend before attach, including a partially registered native callback
                if (!created.attach(hwnd) { raw -> onButton(buttonFor(raw)) }) {
                    runCatching { created.close() }
                    backend = null
                    disabled = true
                    return
                }
                attachedHwnd = hwnd
                backendAttached = true
            }
            if (lastApplied == state) return
            backend?.apply(state)
            lastApplied = state
        } catch (_: Throwable) {
            runCatching { backend?.close() }
            backend = null
            backendAttached = false
            attachedHwnd = 0L
            disabled = true
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        backendAttached = false
        try {
            executor.submit {
                runCatching { backend?.apply(MediaState(active = false)) }
                runCatching { backend?.close() }
                backend = null
                attachedHwnd = 0L
                backendAttached = false
            }.get(500L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Throwable) {
        }
        executor.shutdownNow()
    }

    companion object {
        const val PROP_ENABLED = "dialbird.smtc"

        internal fun defaultBackendForCurrentOs(onRaise: (() -> Unit)? = null): Backend? {
            if (System.getProperty(PROP_ENABLED, "true") == "false") return null
            return when {
                Platform.isWindows() -> WinRtSmtcBackend()
                Platform.isLinux() -> MprisDbusBackend(onRaise = onRaise)
                Platform.isMac() -> MacOsNowPlayingBackend()
                else -> null
            }
        }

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
internal class WinRtSmtcBackend(
    private val roInitFn: () -> Int = { Combase.INSTANCE.RoInitialize(RO_INIT_MULTITHREADED) },
    private val roUninitFn: () -> Unit = { Combase.INSTANCE.RoUninitialize() },
) : WindowsSystemMediaControls.Backend {

    private interface Combase : StdCallLibrary {
        fun RoInitialize(initType: Int): Int
        fun RoUninitialize()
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
    private var roInitialized = false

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

    /** Testable WinRT MTA initialization helper; pairs every S_OK/S_FALSE with RoUninitialize on close(). */
    internal fun initWinRtApartment(): Boolean {
        val init = roInitFn()
        return when {
            init == S_OK || init == S_FALSE -> {
                roInitialized = true
                true
            }
            init == RPC_E_CHANGED_MODE -> true
            else -> false
        }
    }

    override fun attach(hwnd: Long, onButton: (Int) -> Unit): Boolean {
        if (!initWinRtApartment()) return false
        val combase = Combase.INSTANCE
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
        try {
            check(vcall(controls, VT_SMTC_ADD_BUTTON_PRESSED, h.comObject, tokenRef), "add_ButtonPressed")
        } catch (t: Throwable) {
            h.closeAndReleaseSelf()
            throw t
        }
        handler = h
        token = tokenRef.value
        hasToken = true
        check(vcall(controls, VT_SMTC_PUT_IS_ENABLED, 1), "put_IsEnabled")
        return true
    }

    override fun apply(state: WindowsSystemMediaControls.MediaState) {
        val controls = smtc ?: return
        val enabled = if (state.active) 1 else 0
        check(vcall(controls, VT_SMTC_PUT_IS_ENABLED, enabled), "put_IsEnabled")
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
        val currentHandler = handler
        handler = null
        val hadToken = hasToken
        val currentToken = token
        hasToken = false
        token = 0L
        try {
            if (controls != null) {
                runCatching { vcall(controls, VT_SMTC_PUT_IS_ENABLED, 0) }
                if (hadToken) runCatching { vcall(controls, VT_SMTC_REMOVE_BUTTON_PRESSED, currentToken) }
                release(controls)
            }
        } finally {
            currentHandler?.closeAndReleaseSelf()
            if (roInitialized) {
                roInitialized = false
                runCatching { roUninitFn() }
            }
        }
    }

    /**
     * Minimal agile COM object implementing `TypedEventHandler<SystemMediaTransportControls, ...ButtonPressedEventArgs>`.
     *
     * Instances are strongly pinned in [liveHandlers] upon creation and unpinned ONLY when COM `Release()` drops
     * [refs] to `0`, preventing native use-after-free of the JNA [vtable]/[comObject] or callback trampolines while
     * WinRT's async dispatcher threadpool holds an outstanding reference.
     */
    internal class ButtonPressedHandler(
        private val onButton: (Int) -> Unit,
        private val buttonExtractor: (Pointer) -> Int? = ::extractButtonFromEventArgs,
    ) {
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
        private val closed = AtomicBoolean(false)
        private val selfReleased = AtomicBoolean(false)
        private val accepted = listOf(IID_IUNKNOWN, IID_IAGILE_OBJECT, IID_BUTTON_PRESSED_HANDLER).map { Guid.GUID.fromString(it) }

        // Strong references: pinned via [liveHandlers] until COM refcount reaches 0.
        private val qi = object : QueryInterfaceFn {
            override fun invoke(self: Pointer?, riid: Pointer?, ppv: Pointer?): Int {
                if (ppv == null) return E_POINTER
                val requested = riid?.let { runCatching { Guid.GUID(it) }.getOrNull() }
                return if (requested != null && accepted.any { it == requested }) {
                    ppv.setPointer(0, comObject)
                    addRefFromCom()
                    S_OK
                } else {
                    ppv.setPointer(0, Pointer.NULL)
                    E_NOINTERFACE
                }
            }
        }
        private val addRef = object : RefCountFn {
            override fun invoke(self: Pointer?): Int = addRefFromCom()
        }
        private val releaseFn = object : RefCountFn {
            override fun invoke(self: Pointer?): Int = releaseFromCom()
        }
        private val invokeFn = object : InvokeFn {
            override fun invoke(self: Pointer?, sender: Pointer?, args: Pointer?): Int {
                if (closed.get() || args == null) return S_OK
                val buttonValue = runCatching { buttonExtractor(args) }.getOrNull()
                if (buttonValue != null && !closed.get()) {
                    runCatching { onButton(buttonValue) }
                }
                return S_OK
            }
        }

        private val vtable = Memory(4L * Native.POINTER_SIZE).apply {
            setPointer(0L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(qi))
            setPointer(1L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(addRef))
            setPointer(2L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(releaseFn))
            setPointer(3L * Native.POINTER_SIZE, CallbackReference.getFunctionPointer(invokeFn))
        }
        val comObject: Memory = Memory(Native.POINTER_SIZE.toLong()).apply { setPointer(0, vtable) }

        init {
            liveHandlers.add(this)
        }

        internal fun addRefFromCom(): Int {
            val next = refs.incrementAndGet()
            liveHandlers.add(this)
            return next
        }

        internal fun releaseFromCom(): Int {
            val remaining = refs.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
            if (remaining == 0) {
                liveHandlers.remove(this)
            }
            return remaining
        }

        /** Marks the handler closed (making further Invoke callbacks no-op) and releases the backend's own COM ref. */
        internal fun closeAndReleaseSelf(): Int {
            closed.set(true)
            return if (selfReleased.compareAndSet(false, true)) {
                releaseFromCom()
            } else {
                refs.get()
            }
        }

        internal fun invokeForTest(args: Pointer?): Int = invokeFn.invoke(comObject, null, args)
        internal fun refCountForTest(): Int = refs.get()
        internal fun isPinnedForTest(): Boolean = this in liveHandlers
        internal val isClosedForTest: Boolean get() = closed.get()
    }

    internal companion object {
        internal val liveHandlers: MutableSet<ButtonPressedHandler> = ConcurrentHashMap.newKeySet()

        internal fun liveHandlerCountForTest(): Int = liveHandlers.size

        private fun extractButtonFromEventArgs(args: Pointer): Int? {
            val button = IntByReference(-1)
            val vtbl = args.getPointer(0) ?: return null
            val getButton = Function.getFunction(
                vtbl.getPointer(VT_ARGS_GET_BUTTON.toLong() * Native.POINTER_SIZE),
                Function.ALT_CONVENTION,
            )
            return if (getButton.invokeInt(arrayOf<Any?>(args, button)) >= 0) button.value else null
        }

        const val CLASS_SMTC = "Windows.Media.SystemMediaTransportControls"
        const val IID_SMTC_INTEROP = "{ddb0472d-c911-4a1f-86d9-dc3d71a95f5a}"
        const val IID_SMTC = "{99fa3ff4-1742-42a6-902e-087d41f965ec}"
        const val IID_BUTTON_PRESSED_HANDLER = "{0557e996-7b23-5bae-aa81-ea0d671143a4}"
        const val IID_IUNKNOWN = "{00000000-0000-0000-c000-000000000046}"
        const val IID_IAGILE_OBJECT = "{94ea2b94-e9cc-49e0-c0ff-ee64ca8f5b90}"

        const val S_OK = 0
        const val S_FALSE = 1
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

/**
 * Linux MPRIS2 D-Bus media controls backend (`org.mpris.MediaPlayer2.dialbird`).
 *
 * Uses a persistent `python3` PyGObject (`Gio`) session-bus helper with an explicit stdout `READY` handshake,
 * `stderr` redirected to `DISCARD`, JSON state updates over stdin, and clean stdin-EOF teardown. Fails gracefully
 * (`attach` returns `false`) when `python3`, PyGObject (`gi.repository.Gio`), or a D-Bus session bus is unavailable.
 */
internal class MprisDbusBackend(
    private val processStarter: (List<String>) -> Process = { cmd ->
        ProcessBuilder(cmd)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    },
    private val readyTimeoutMs: Long = 2_000L,
    private val graceExitTimeoutMs: Long = 300L,
    private val onRaise: (() -> Unit)? = null,
) : WindowsSystemMediaControls.Backend {

    private val closed = AtomicBoolean(false)
    private var process: Process? = null
    private var writer: OutputStreamWriter? = null
    private var readerThread: Thread? = null

    @Volatile
    private var lastIsPlaying = false

    override fun attach(hwnd: Long, onButton: (Int) -> Unit): Boolean {
        if (closed.get()) return false
        val proc = runCatching {
            val command = listOf("python3", "-u", "-c", MPRIS_PYTHON_SCRIPT)
            processStarter(if (onRaise != null) command + "--allow-raise" else command)
        }.getOrNull() ?: return false
        val readyLatch = CountDownLatch(1)
        val readySucceeded = AtomicBoolean(false)
        val reader = Thread({
            try {
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { br ->
                    while (!closed.get()) {
                        val line = br.readLine() ?: break
                        val trimmed = line.trim()
                        if (trimmed == "READY") {
                            readySucceeded.set(true)
                            readyLatch.countDown()
                            continue
                        }
                        if (!readySucceeded.get()) continue
                        if (trimmed == "RAISE") {
                            if (!closed.get()) runCatching { onRaise?.invoke() }
                            continue
                        }
                        val buttonCode = parseMprisEventLine(trimmed, currentlyPlaying = lastIsPlaying)
                        if (buttonCode != null && !closed.get()) {
                            runCatching { onButton(buttonCode) }
                        }
                    }
                }
            } catch (_: Throwable) {
            } finally {
                readyLatch.countDown()
            }
        }, "dialbird-mpris-events").apply {
            isDaemon = true
            start()
        }

        val reached = try {
            readyLatch.await(readyTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!reached || !readySucceeded.get() || !proc.isAlive) {
            terminateProcess(proc)
            return false
        }
        process = proc
        writer = OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8)
        readerThread = reader
        return true
    }

    override fun apply(state: WindowsSystemMediaControls.MediaState) {
        if (closed.get()) return
        val proc = process ?: return
        if (!proc.isAlive) throw IllegalStateException("MPRIS helper exited")
        lastIsPlaying = state.active && state.isPlaying
        val w = writer ?: return
        w.write(encodeStateUpdateJson(state))
        w.write("\n")
        w.flush()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val w = writer
        writer = null
        val proc = process
        process = null
        val thread = readerThread
        readerThread = null
        runCatching { w?.close() }
        if (proc != null) {
            terminateProcess(proc)
        }
        thread?.interrupt()
    }

    private fun terminateProcess(proc: Process) {
        runCatching { proc.outputStream.close() }
        val exitedGracefully = runCatching {
            proc.waitFor(graceExitTimeoutMs.coerceAtLeast(50L), TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!exitedGracefully && proc.isAlive) {
            runCatching { proc.destroy() }
            val exitedOnTerm = runCatching { proc.waitFor(250L, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!exitedOnTerm && proc.isAlive) {
                runCatching { proc.destroyForcibly() }
            }
        }
        runCatching { proc.inputStream.close() }
        runCatching { proc.errorStream.close() }
    }

    internal companion object {
        internal fun parseMprisEventLine(line: String, currentlyPlaying: Boolean): Int? {
            if (!line.startsWith("BTN:")) return null
            return when (line.substringAfter("BTN:").trim().uppercase()) {
                "PLAY" -> 0
                "PAUSE" -> 1
                "PLAYPAUSE" -> if (currentlyPlaying) 1 else 0
                "STOP" -> 2
                "NEXT" -> 6
                "PREVIOUS" -> 7
                else -> null
            }
        }

        internal fun encodeStateUpdateJson(state: WindowsSystemMediaControls.MediaState): String {
            fun jsonEsc(raw: String): String {
                val sb = StringBuilder(raw.length + 8)
                for (ch in raw.take(256)) {
                    when (ch) {
                        '\\' -> sb.append("\\\\")
                        '"' -> sb.append("\\\"")
                        '\n', '\r', '\t' -> sb.append(' ')
                        else -> if (ch.code >= 0x20) sb.append(ch)
                    }
                }
                return sb.toString()
            }
            val status = when {
                !state.active -> "Stopped"
                state.isPlaying -> "Playing"
                else -> "Paused"
            }
            return """{"active":${state.active},"status":"$status","title":"${jsonEsc(state.title)}","subtitle":"${jsonEsc(state.subtitle)}","canSkip":${state.canSkip}}"""
        }

        internal const val DESKTOP_ENTRY_NAME = "dialbird-desktop"

        private val MPRIS_PYTHON_SCRIPT = """
            import json, os, sys, threading
            can_raise = '--allow-raise' in sys.argv[1:]
            try:
                import gi
                gi.require_version('Gio', '2.0')
                from gi.repository import Gio, GLib
            except Exception:
                sys.exit(1)

            INTROSPECTION_XML = '''
            <node>
              <interface name='org.mpris.MediaPlayer2'>
                <method name='Raise'/>
                <method name='Quit'/>
                <property name='CanQuit' type='b' access='read'/>
                <property name='CanRaise' type='b' access='read'/>
                <property name='HasTrackList' type='b' access='read'/>
                <property name='Identity' type='s' access='read'/>
                <property name='DesktopEntry' type='s' access='read'/>
                <property name='SupportedUriSchemes' type='as' access='read'/>
                <property name='SupportedMimeTypes' type='as' access='read'/>
              </interface>
              <interface name='org.mpris.MediaPlayer2.Player'>
                <method name='Next'/>
                <method name='Previous'/>
                <method name='Pause'/>
                <method name='PlayPause'/>
                <method name='Stop'/>
                <method name='Play'/>
                <property name='PlaybackStatus' type='s' access='read'/>
                <property name='Metadata' type='a{sv}' access='read'/>
                <property name='CanGoNext' type='b' access='read'/>
                <property name='CanGoPrevious' type='b' access='read'/>
                <property name='CanPlay' type='b' access='read'/>
                <property name='CanPause' type='b' access='read'/>
                <property name='CanSeek' type='b' access='read'/>
                <property name='CanControl' type='b' access='read'/>
              </interface>
            </node>
            '''

            state = {'active': False, 'status': 'Stopped', 'title': '', 'subtitle': '', 'canSkip': False}
            lock = threading.Lock()
            loop = GLib.MainLoop()
            bus_holder = [None]
            reg_ids = []

            def build_metadata(st):
                if not st['active']:
                    return {}
                meta = {
                    'mpris:trackid': GLib.Variant('o', '/org/dialbird/track/0'),
                    'xesam:title': GLib.Variant('s', st['title'] or 'Dialbird'),
                }
                if st['subtitle']:
                    meta['xesam:artist'] = GLib.Variant('as', [st['subtitle']])
                return meta

            def on_method_call(conn, sender, obj_path, iface, method, params, invocation):
                if iface == 'org.mpris.MediaPlayer2' and method == 'Raise' and can_raise:
                    sys.stdout.write('RAISE\n')
                    sys.stdout.flush()
                if iface == 'org.mpris.MediaPlayer2.Player' and method in ('Play', 'Pause', 'PlayPause', 'Stop', 'Next', 'Previous'):
                    sys.stdout.write('BTN:' + method.upper() + '\n')
                    sys.stdout.flush()
                invocation.return_value(None)

            def on_get_property(conn, sender, obj_path, iface, prop):
                if iface == 'org.mpris.MediaPlayer2':
                    if prop == 'Identity': return GLib.Variant('s', 'Dialbird')
                    if prop == 'DesktopEntry': return GLib.Variant('s', '$DESKTOP_ENTRY_NAME')
                    if prop == 'CanRaise': return GLib.Variant('b', can_raise)
                    if prop in ('CanQuit', 'HasTrackList'): return GLib.Variant('b', False)
                    if prop in ('SupportedUriSchemes', 'SupportedMimeTypes'): return GLib.Variant('as', [])
                if iface == 'org.mpris.MediaPlayer2.Player':
                    with lock:
                        st = dict(state)
                    if prop == 'PlaybackStatus': return GLib.Variant('s', st['status'])
                    if prop == 'Metadata': return GLib.Variant('a{sv}', build_metadata(st))
                    if prop in ('CanPlay', 'CanPause'): return GLib.Variant('b', bool(st['active']))
                    if prop in ('CanGoNext', 'CanGoPrevious'): return GLib.Variant('b', bool(st['active'] and st['canSkip']))
                    if prop == 'CanSeek': return GLib.Variant('b', False)
                    if prop == 'CanControl': return GLib.Variant('b', True)
                return None

            def emit_changed(st):
                conn = bus_holder[0]
                if conn is None:
                    return False
                changed = {
                    'PlaybackStatus': GLib.Variant('s', st['status']),
                    'Metadata': GLib.Variant('a{sv}', build_metadata(st)),
                    'CanPlay': GLib.Variant('b', bool(st['active'])),
                    'CanPause': GLib.Variant('b', bool(st['active'])),
                    'CanGoNext': GLib.Variant('b', bool(st['active'] and st['canSkip'])),
                    'CanGoPrevious': GLib.Variant('b', bool(st['active'] and st['canSkip'])),
                }
                try:
                    conn.emit_signal(
                        None,
                        '/org/mpris/MediaPlayer2',
                        'org.freedesktop.DBus.Properties',
                        'PropertiesChanged',
                        GLib.Variant('(sa{sv}as)', ('org.mpris.MediaPlayer2.Player', changed, [])),
                    )
                except Exception:
                    pass
                return False

            def stdin_worker():
                try:
                    for raw in sys.stdin:
                        raw = raw.strip()
                        if not raw:
                            continue
                        try:
                            upd = json.loads(raw)
                        except Exception:
                            continue
                        with lock:
                            state['active'] = bool(upd.get('active', False))
                            state['status'] = str(upd.get('status', 'Stopped'))
                            state['title'] = str(upd.get('title', ''))
                            state['subtitle'] = str(upd.get('subtitle', ''))
                            state['canSkip'] = bool(upd.get('canSkip', False))
                            snap = dict(state)
                        GLib.idle_add(emit_changed, snap)
                finally:
                    GLib.idle_add(loop.quit)

            try:
                node_info = Gio.DBusNodeInfo.new_for_xml(INTROSPECTION_XML)
                bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
                bus_holder[0] = bus
                for iface_info in node_info.interfaces:
                    rid = bus.register_object('/org/mpris/MediaPlayer2', iface_info, on_method_call, on_get_property, None)
                    reg_ids.append(rid)
                bus_name = f'org.mpris.MediaPlayer2.dialbird.instance{os.getpid()}'
                owner_id = Gio.bus_own_name_on_connection(bus, bus_name, Gio.BusNameOwnerFlags.NONE, None, None)
                t = threading.Thread(target=stdin_worker, daemon=True)
                t.start()
                sys.stdout.write('READY\n')
                sys.stdout.flush()
                loop.run()
                try:
                    Gio.bus_unown_name(owner_id)
                except Exception:
                    pass
                for rid in reg_ids:
                    try:
                        bus.unregister_object(rid)
                    except Exception:
                        pass
            except Exception:
                sys.exit(1)
        """.trimIndent()

        internal fun mprisScriptForTest(): String = MPRIS_PYTHON_SCRIPT
    }
}

/**
 * macOS Now Playing integration (`MPNowPlayingInfoCenter`) via JNA Objective-C runtime (`libobjc`).
 * Publishes active channel/program title, subtitle/artist, playback rate, and `MPNowPlayingPlaybackState`
 * to macOS Control Center / Now Playing menu bar item without launching external processes.
 */
internal class MacOsNowPlayingBackend(
    private val bridgeFactory: () -> ObjcNowPlayingBridge? = { JnaMacOsNowPlayingBridge.create() },
) : WindowsSystemMediaControls.Backend {

    internal enum class PlaybackState(val nativeValue: Long) {
        PLAYING(1L),
        PAUSED(2L),
        STOPPED(3L),
    }

    internal interface ObjcNowPlayingBridge : Closeable {
        fun registerCommands(handler: (MacRemoteCommand) -> Boolean): Closeable? = null

        fun updateNowPlaying(
            active: Boolean,
            title: String,
            subtitle: String,
            playbackRate: Double,
            playbackState: PlaybackState,
        )
    }

    private var bridge: ObjcNowPlayingBridge? = null
    private var commands: Closeable? = null
    private var onCommand: ((Int) -> Unit)? = null
    @Volatile private var commandState = WindowsSystemMediaControls.MediaState(active = false)
    @Volatile private var registration: Any? = null

    private fun stopCommands() {
        registration = null
        val previous = commands
        commands = null
        runCatching { previous?.close() }
    }

    override fun attach(hwnd: Long, onButton: (Int) -> Unit): Boolean {
        if (bridge != null) return false
        val created = runCatching { bridgeFactory() }.getOrNull() ?: return false
        onCommand = onButton
        bridge = created
        return true
    }

    override fun apply(state: WindowsSystemMediaControls.MediaState) {
        val activeBridge = bridge ?: return
        commandState = state
        if (!state.active) {
            stopCommands()
        } else if (registration == null) {
            val token = Any()
            registration = token
            commands = runCatching {
                activeBridge.registerCommands { command ->
                    val button = command.resolve(commandState)
                    val listener = onCommand
                    if (registration === token && button != null && listener != null) {
                        listener(button)
                        true
                    } else false
                }
            }.getOrNull()
        }
        val pbState = when {
            !state.active -> PlaybackState.STOPPED
            state.isPlaying -> PlaybackState.PLAYING
            else -> PlaybackState.PAUSED
        }
        val rate = if (state.active && state.isPlaying) 1.0 else 0.0
        runCatching {
            activeBridge.updateNowPlaying(
                active = state.active,
                title = state.title.take(256),
                subtitle = state.subtitle.take(256),
                playbackRate = rate,
                playbackState = pbState,
            )
        }
    }

    override fun close() {
        val activeBridge = bridge
        bridge = null
        commandState = WindowsSystemMediaControls.MediaState(active = false)
        stopCommands()
        onCommand = null
        if (activeBridge != null) {
            runCatching {
                activeBridge.updateNowPlaying(
                    active = false,
                    title = "",
                    subtitle = "",
                    playbackRate = 0.0,
                    playbackState = PlaybackState.STOPPED,
                )
            }
            runCatching { activeBridge.close() }
        }
    }



    private class JnaMacOsNowPlayingBridge(
        private val objc: MacMediaRuntime.Objc,
        private val msgSendFn: Function,
        private val defaultCenter: Pointer,
        private val clsNsMutableDict: Pointer,
        private val clsNsString: Pointer,
        private val clsNsNumber: Pointer,
    ) : ObjcNowPlayingBridge {
        private val selDictionary = objc.sel_registerName("dictionary")!!
        private val selStringWithUtf8 = objc.sel_registerName("stringWithUTF8String:")!!
        private val selNumberWithDouble = objc.sel_registerName("numberWithDouble:")!!
        private val selSetObjectForKey = objc.sel_registerName("setObject:forKey:")!!
        private val selSetNowPlayingInfo = objc.sel_registerName("setNowPlayingInfo:")!!
        private val selSetPlaybackState = objc.sel_registerName("setPlaybackState:")!!

        private fun nsString(text: String): Pointer? =
            msgSendFn.invokePointer(arrayOf<Any?>(clsNsString, selStringWithUtf8, text))

        private fun nsNumber(value: Double): Pointer? =
            msgSendFn.invokePointer(arrayOf<Any?>(clsNsNumber, selNumberWithDouble, value))

        override fun registerCommands(handler: (MacRemoteCommand) -> Boolean): Closeable =
            MacMediaRuntime.register(handler)

        private fun mediaKey(name: String): Pointer? =
            MacMediaRuntime.media.getGlobalVariableAddress(name).getPointer(0)

        override fun updateNowPlaying(
            active: Boolean,
            title: String,
            subtitle: String,
            playbackRate: Double,
            playbackState: PlaybackState,
        ) = MacMediaRuntime.pooled {
            if (!active) {
                msgSendFn.invokeVoid(arrayOf<Any?>(defaultCenter, selSetNowPlayingInfo, null))
                msgSendFn.invokeVoid(arrayOf<Any?>(defaultCenter, selSetPlaybackState, playbackState.nativeValue))
                return@pooled
            }
            val dict = msgSendFn.invokePointer(arrayOf<Any?>(clsNsMutableDict, selDictionary)) ?: return@pooled
            val titleKey = mediaKey("MPMediaItemPropertyTitle")
            val titleVal = nsString(title.ifBlank { "Dialbird" })
            if (titleKey != null && titleVal != null) {
                msgSendFn.invokeVoid(arrayOf<Any?>(dict, selSetObjectForKey, titleVal, titleKey))
            }
            if (subtitle.isNotBlank()) {
                val artistKey = mediaKey("MPMediaItemPropertyArtist")
                val artistVal = nsString(subtitle)
                if (artistKey != null && artistVal != null) {
                    msgSendFn.invokeVoid(arrayOf<Any?>(dict, selSetObjectForKey, artistVal, artistKey))
                }
            }
            val rateKey = mediaKey("MPNowPlayingInfoPropertyPlaybackRate")
            val rateVal = nsNumber(playbackRate)
            if (rateKey != null && rateVal != null) {
                msgSendFn.invokeVoid(arrayOf<Any?>(dict, selSetObjectForKey, rateVal, rateKey))
            }
            msgSendFn.invokeVoid(arrayOf<Any?>(defaultCenter, selSetNowPlayingInfo, dict))
            msgSendFn.invokeVoid(arrayOf<Any?>(defaultCenter, selSetPlaybackState, playbackState.nativeValue))
        }

        override fun close() = Unit

        companion object {
            fun create(): ObjcNowPlayingBridge? {
                if (!Platform.isMac()) return null
                return runCatching {
                    MacMediaRuntime.pooled {
                        val objc = MacMediaRuntime.objc
                        val msgSend = MacMediaRuntime.send
                        val clsCenter = objc.objc_getClass("MPNowPlayingInfoCenter") ?: return@pooled null
                        val clsDict = objc.objc_getClass("NSMutableDictionary") ?: return@pooled null
                        val clsStr = objc.objc_getClass("NSString") ?: return@pooled null
                        val clsNum = objc.objc_getClass("NSNumber") ?: return@pooled null
                        val selDefaultCenter = objc.sel_registerName("defaultCenter") ?: return@pooled null
                        val center = msgSend.invokePointer(arrayOf<Any?>(clsCenter, selDefaultCenter))
                            ?: return@pooled null
                        JnaMacOsNowPlayingBridge(objc, msgSend, center, clsDict, clsStr, clsNum)
                    }
                }.getOrNull()
            }
        }
    }
}
