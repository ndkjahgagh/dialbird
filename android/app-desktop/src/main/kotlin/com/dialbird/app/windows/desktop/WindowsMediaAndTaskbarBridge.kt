package com.dialbird.app.windows.desktop

import com.dialbird.app.MainUiState
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.recording.Recording
import com.sun.jna.Function
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.COM.COMUtils
import com.sun.jna.platform.win32.COM.Unknown
import com.sun.jna.platform.win32.Guid
import com.sun.jna.platform.win32.Ole32
import com.sun.jna.ptr.PointerByReference
import java.awt.Window
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Windows OS shell integration bridge:
 * **`ITaskbarList3` Shell Taskbar Progress:** updates the Windows taskbar button progress
 * indicator (`SetProgressState` + `SetProgressValue` via COM vtable on a dedicated STA thread)
 * for active VOD downloads, active DVR recordings, and playback progress.
 *
 * Hardware media keys are handled in-process without external PowerShell / `csc.exe` subprocesses: the focused
 * window's `Win32MediaKeyHook` (`WH_KEYBOARD`), system-wide [DesktopGlobalMediaKeys] while a player is open, and the
 * OS media session (SMTC flyout / lock screen buttons) in [WindowsSystemMediaControls].
 */
class WindowsMediaAndTaskbarBridge(
    private val isWindowsHost: () -> Boolean = { Platform.isWindows() },
    private val taskbarBackendFactory: () -> TaskbarProgressBackend = { Win32ComTaskbarProgressBackend() },
) : Closeable {

    enum class TaskbarProgressFlag(val win32Flag: Int) {
        NOPROGRESS(0x0),
        INDETERMINATE(0x1),
        NORMAL(0x2),
        ERROR(0x4),
        PAUSED(0x8),
    }

    data class TaskbarProgressState(
        val flag: TaskbarProgressFlag = TaskbarProgressFlag.NOPROGRESS,
        val completed: Long = 0L,
        val total: Long = 0L,
    )

    interface TaskbarProgressBackend : Closeable {
        fun apply(hwnd: Pointer?, state: TaskbarProgressState)
    }

    private val closed = AtomicBoolean(false)
    private val backendLock = Any()

    @Volatile
    private var taskbarBackend: TaskbarProgressBackend? = null

    @Volatile
    private var lastTaskbarKey: Pair<Long, TaskbarProgressState>? = null

    val isSupportedOnCurrentOs: Boolean
        get() = isWindowsHost()

    private fun getOrCreateBackend(): TaskbarProgressBackend? {
        if (closed.get()) return null
        return synchronized(backendLock) {
            if (closed.get()) return@synchronized null
            taskbarBackend ?: taskbarBackendFactory().also { taskbarBackend = it }
        }
    }

    fun updateTaskbarProgress(window: Window?, state: TaskbarProgressState) {
        if (closed.get() || !isWindowsHost()) return
        if (window == null || !window.isDisplayable) return
        val hwnd = runCatching { Native.getWindowPointer(window) }.getOrNull() ?: return
        val key = Pointer.nativeValue(hwnd) to state
        if (lastTaskbarKey == key) return
        val backend = getOrCreateBackend() ?: return
        lastTaskbarKey = key
        runCatching { backend.apply(hwnd, state) }
    }

    fun clearTaskbarProgress(window: Window?) {
        if (window == null || !window.isDisplayable || taskbarBackend == null) return
        updateTaskbarProgress(window, TaskbarProgressState(TaskbarProgressFlag.NOPROGRESS))
    }

    fun updateFromUiState(
        window: Window?,
        state: MainUiState,
        playbackPositionMs: Long,
        playbackDurationMs: Long,
        nowSec: Long = System.currentTimeMillis() / 1000L,
    ) {
        if (closed.get() || !isWindowsHost()) return
        val tbState = computeDesktopTaskbarProgress(
            state = state,
            playbackPositionMs = playbackPositionMs,
            playbackDurationMs = playbackDurationMs,
            nowSec = nowSec,
        )
        if (tbState.flag != TaskbarProgressFlag.NOPROGRESS || taskbarBackend != null) {
            updateTaskbarProgress(window, tbState)
        }
    }

    override fun close() {
        val backendToClose: TaskbarProgressBackend?
        synchronized(backendLock) {
            if (!closed.compareAndSet(false, true)) return
            backendToClose = taskbarBackend
            taskbarBackend = null
            lastTaskbarKey = null
        }
        if (backendToClose != null) {
            runCatching { backendToClose.close() }
        }
    }

    internal class Win32ComTaskbarProgressBackend(
        private val comBridge: ComTaskbarInvoker = JnaComTaskbarInvoker(),
    ) : TaskbarProgressBackend {
        internal interface ComTaskbarInvoker {
            fun init(): Boolean
            fun setProgressState(hwnd: Pointer, flags: Int)
            fun setProgressValue(hwnd: Pointer, completed: Long, total: Long)
            fun release()
        }

        private val closed = AtomicBoolean(false)
        private val staExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "dialbird-taskbar-com-sta").apply { isDaemon = true }
        }
        private var comReady = false

        @Volatile
        private var taskbarBackendDisabled = false

        override fun apply(hwnd: Pointer?, state: TaskbarProgressState) {
            if (closed.get() || hwnd == null || taskbarBackendDisabled) return
            runCatching {
                staExecutor.execute {
                    if (closed.get() || taskbarBackendDisabled) return@execute
                    if (!comReady) {
                        val ok = runCatching { comBridge.init() }.getOrElse {
                            runCatching { comBridge.release() }
                            false
                        }
                        if (!ok) {
                            taskbarBackendDisabled = true
                            return@execute
                        }
                        comReady = true
                    }
                    runCatching {
                        comBridge.setProgressState(hwnd, state.flag.win32Flag)
                        if (state.flag == TaskbarProgressFlag.NORMAL ||
                            state.flag == TaskbarProgressFlag.PAUSED ||
                            state.flag == TaskbarProgressFlag.ERROR
                        ) {
                            val safeTotal = state.total.coerceAtLeast(1L)
                            val safeCompleted = state.completed.coerceIn(0L, safeTotal)
                            comBridge.setProgressValue(hwnd, safeCompleted, safeTotal)
                        }
                    }
                }
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                val future = staExecutor.submit {
                    if (comReady) {
                        runCatching { comBridge.release() }
                        comReady = false
                    }
                }
                future.get(250L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Throwable) {
            }
            staExecutor.shutdownNow()
        }

        private class JnaComTaskbarInvoker : ComTaskbarInvoker {
            private var comInitialized = false
            private var taskbarList: Unknown? = null

            override fun init(): Boolean {
                if (!Platform.isWindows()) return false
                val ole32 = Ole32.INSTANCE
                val coInitHr = ole32.CoInitializeEx(Pointer.NULL, Ole32.COINIT_APARTMENTTHREADED)
                if (COMUtils.SUCCEEDED(coInitHr) || coInitHr.toInt() == RPC_E_CHANGED_MODE) {
                    comInitialized = COMUtils.SUCCEEDED(coInitHr)
                } else {
                    return false
                }
                val ppv = PointerByReference()
                val hrCreate = ole32.CoCreateInstance(
                    CLSID_TASKBAR_LIST,
                    Pointer.NULL,
                    CLSCTX_INPROC_SERVER,
                    IID_ITASKBAR_LIST3,
                    ppv,
                )
                if (!COMUtils.SUCCEEDED(hrCreate) || ppv.value == null) {
                    release()
                    return false
                }
                val obj = Unknown(ppv.value)
                val hrInit = try {
                    invokeComMethod(obj, VTABLE_HR_INIT, arrayOf(obj.pointer))
                } catch (t: Throwable) {
                    runCatching { obj.Release() }
                    release()
                    throw t
                }
                if (!COMUtils.SUCCEEDED(hrInit)) {
                    runCatching { obj.Release() }
                    release()
                    return false
                }
                taskbarList = obj
                return true
            }

            override fun setProgressState(hwnd: Pointer, flags: Int) {
                val obj = taskbarList ?: return
                invokeComMethod(obj, VTABLE_SET_PROGRESS_STATE, arrayOf(obj.pointer, hwnd, flags))
            }

            override fun setProgressValue(hwnd: Pointer, completed: Long, total: Long) {
                val obj = taskbarList ?: return
                invokeComMethod(obj, VTABLE_SET_PROGRESS_VALUE, arrayOf(obj.pointer, hwnd, completed, total))
            }

            override fun release() {
                val obj = taskbarList
                taskbarList = null
                if (obj != null) {
                    runCatching { obj.Release() }
                }
                if (comInitialized) {
                    comInitialized = false
                    runCatching { Ole32.INSTANCE.CoUninitialize() }
                }
            }

            private fun invokeComMethod(obj: Unknown, vtableIndex: Int, args: Array<Any>): Int {
                val ifacePtr = obj.pointer ?: return E_POINTER
                val vtable = ifacePtr.getPointer(0) ?: return E_POINTER
                val entryPtr = vtable.getPointer(vtableIndex.toLong() * Native.POINTER_SIZE) ?: return E_POINTER
                return Function.getFunction(entryPtr, Function.ALT_CONVENTION).invokeInt(args)
            }

            companion object {
                private const val CLSCTX_INPROC_SERVER = 0x1
                private const val E_POINTER = 0x80004003.toInt()
                private const val RPC_E_CHANGED_MODE = 0x80010106.toInt()
                private const val VTABLE_HR_INIT = 3
                private const val VTABLE_SET_PROGRESS_VALUE = 9
                private const val VTABLE_SET_PROGRESS_STATE = 10

                private val CLSID_TASKBAR_LIST = Guid.CLSID("{56FDF344-FD6D-11d0-958A-006097C9A090}")
                private val IID_ITASKBAR_LIST3 = Guid.IID("{EA1AFB91-9E28-4B86-90E9-9E9F8A5EEFAF}")
            }
        }
    }

    companion object {
        fun computeDesktopTaskbarProgress(
            state: MainUiState,
            playbackPositionMs: Long,
            playbackDurationMs: Long,
            nowSec: Long = System.currentTimeMillis() / 1000L,
        ): TaskbarProgressState {
            // 1. Active VOD downloads take highest visibility priority in taskbar shell badge.
            val activeDownloads = state.vodDownloads.filter {
                it.status == VodDownloadEntity.STATUS_DOWNLOADING
            }
            if (activeDownloads.isNotEmpty()) {
                if (activeDownloads.any { it.totalBytes <= 0L }) {
                    return TaskbarProgressState(flag = TaskbarProgressFlag.INDETERMINATE)
                }
                val knownTotal = activeDownloads.sumOf { it.totalBytes.coerceAtLeast(0L) }
                val downloaded = activeDownloads.sumOf { it.bytesDownloaded.coerceAtLeast(0L) }
                return if (knownTotal > 0L) {
                    TaskbarProgressState(
                        flag = TaskbarProgressFlag.NORMAL,
                        completed = downloaded.coerceIn(0L, knownTotal),
                        total = knownTotal,
                    )
                } else {
                    TaskbarProgressState(flag = TaskbarProgressFlag.INDETERMINATE)
                }
            }

            // 2. Active single-player playback progress (VOD / Replay / Live EPG program progress).
            val sp = state.singlePlayer
            if (sp.isSinglePlayerOpen && !state.cast.isConnected) {
                if (sp.errorMessage != null) {
                    return TaskbarProgressState(TaskbarProgressFlag.ERROR, completed = 1L, total = 1L)
                }
                if (sp.isPaused) {
                    return when {
                        !sp.isLiveStream && playbackDurationMs > 0L -> TaskbarProgressState(
                            flag = TaskbarProgressFlag.PAUSED,
                            completed = playbackPositionMs.coerceIn(0L, playbackDurationMs),
                            total = playbackDurationMs,
                        )
                        sp.isLiveStream && sp.currentProgramEndSec > sp.currentProgramStartSec -> {
                            val total = (sp.currentProgramEndSec - sp.currentProgramStartSec).coerceAtLeast(1L)
                            val elapsed = (nowSec - sp.currentProgramStartSec).coerceIn(0L, total)
                            TaskbarProgressState(TaskbarProgressFlag.PAUSED, elapsed, total)
                        }
                        else -> TaskbarProgressState(TaskbarProgressFlag.PAUSED, completed = 1L, total = 1L)
                    }
                }
                if (sp.isBuffering) {
                    return TaskbarProgressState(TaskbarProgressFlag.INDETERMINATE)
                }
                if (!sp.isLiveStream && playbackDurationMs > 0L) {
                    return TaskbarProgressState(
                        flag = TaskbarProgressFlag.NORMAL,
                        completed = playbackPositionMs.coerceIn(0L, playbackDurationMs),
                        total = playbackDurationMs,
                    )
                }
                if (sp.isLiveStream && sp.currentProgramEndSec > sp.currentProgramStartSec) {
                    val total = (sp.currentProgramEndSec - sp.currentProgramStartSec).coerceAtLeast(1L)
                    val elapsed = (nowSec - sp.currentProgramStartSec).coerceIn(0L, total)
                    return TaskbarProgressState(TaskbarProgressFlag.NORMAL, elapsed, total)
                }
            }

            // 3. Active DVR capture progress.
            val activeRecordings = state.recordings.filter { it.status == Recording.ACTIVE }
            if (activeRecordings.isNotEmpty()) {
                val nowMs = nowSec * 1_000L
                val timed = activeRecordings.filter { it.endMs > it.startMs }
                return if (timed.isNotEmpty()) {
                    val total = timed.sumOf { (it.endMs - it.startMs).coerceAtLeast(1L) }
                    val elapsed = timed.sumOf { (nowMs - it.startMs).coerceIn(0L, (it.endMs - it.startMs).coerceAtLeast(1L)) }
                    TaskbarProgressState(TaskbarProgressFlag.NORMAL, elapsed.coerceIn(0L, total), total)
                } else {
                    TaskbarProgressState(TaskbarProgressFlag.INDETERMINATE)
                }
            }

            // 4. Paused VOD downloads when idle.
            val pausedDownloads = state.vodDownloads.filter {
                it.status == VodDownloadEntity.STATUS_PAUSED && it.totalBytes > 0L
            }
            if (pausedDownloads.isNotEmpty()) {
                val total = pausedDownloads.sumOf { it.totalBytes.coerceAtLeast(0L) }
                val done = pausedDownloads.sumOf { it.bytesDownloaded.coerceAtLeast(0L) }
                if (total > 0L) {
                    return TaskbarProgressState(TaskbarProgressFlag.PAUSED, done.coerceIn(0L, total), total)
                }
            }

            return TaskbarProgressState(TaskbarProgressFlag.NOPROGRESS)
        }
    }
}
