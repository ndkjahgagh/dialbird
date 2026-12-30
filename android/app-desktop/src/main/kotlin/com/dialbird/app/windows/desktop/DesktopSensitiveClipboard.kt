package com.dialbird.app.windows.desktop

import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.win32.StdCallLibrary
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Cross-OS desktop clipboard helper with Windows Clipboard History (`Win+V`) and Cloud Clipboard
 * exclusion flags plus automatic TTL expiry for sensitive secrets (credentials, stream URLs,
 * LAN DVR pairing secrets).
 */
internal object DesktopSensitiveClipboard {
    const val FORMAT_EXCLUDE_MONITOR = "ExcludeClipboardContentFromMonitorProcessing"
    const val FORMAT_CAN_INCLUDE_IN_HISTORY = "CanIncludeInClipboardHistory"
    const val FORMAT_CAN_UPLOAD_TO_CLOUD = "CanUploadToCloudClipboard"
    const val DEFAULT_SENSITIVE_TTL_MS = 60_000L

    private const val CF_UNICODETEXT = 13
    private const val GMEM_MOVEABLE = 0x0002
    private const val OPEN_RETRIES = 5

    internal interface Backend {
        fun copySensitive(text: String): Long?
        fun clearIfUnchanged(expectedSequence: Long, expectedText: String)
        fun copyPlain(text: String): Boolean
    }

    private interface User32Clipboard : StdCallLibrary {
        fun OpenClipboard(hWndNewOwner: Pointer?): Boolean
        fun EmptyClipboard(): Boolean
        fun GetClipboardData(uFormat: Int): Pointer?
        fun SetClipboardData(uFormat: Int, hMem: Pointer?): Pointer?
        fun CloseClipboard(): Boolean
        fun RegisterClipboardFormatW(lpszFormat: WString): Int
        fun GetClipboardSequenceNumber(): Int

        companion object {
            val INSTANCE: User32Clipboard by lazy {
                Native.load("user32", User32Clipboard::class.java) as User32Clipboard
            }
        }
    }

    private interface Kernel32Clipboard : StdCallLibrary {
        fun GlobalAlloc(uFlags: Int, dwBytes: com.sun.jna.platform.win32.BaseTSD.SIZE_T): Pointer?
        fun GlobalSize(hMem: Pointer?): com.sun.jna.platform.win32.BaseTSD.SIZE_T
        fun GlobalLock(hMem: Pointer?): Pointer?
        fun GlobalUnlock(hMem: Pointer?): Boolean
        fun GlobalFree(hMem: Pointer?): Pointer?

        companion object {
            val INSTANCE: Kernel32Clipboard by lazy {
                Native.load("kernel32", Kernel32Clipboard::class.java) as Kernel32Clipboard
            }
        }
    }

    private val expiryExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dialbird-clipboard-ttl").apply { isDaemon = true }
    }
    private val pendingClear = AtomicReference<Runnable?>(null)

    @Synchronized
    fun flush() {
        pendingExpiry.getAndSet(null)?.cancel(false)
        pendingClear.getAndSet(null)?.run()
    }

    private val pendingExpiry = AtomicReference<ScheduledFuture<*>?>(null)

    private val defaultBackend: Backend = object : Backend {
        override fun copySensitive(text: String): Long? {
            if (!Platform.isWindows()) {
                return if (copyPlain(text)) System.nanoTime() else null
            }
            return copySensitiveWin32(text)
        }

        override fun clearIfUnchanged(expectedSequence: Long, expectedText: String) {
            if (Platform.isWindows()) {
                clearWin32IfUnchanged(expectedSequence.toInt(), expectedText)
            } else {
                clearAwtIfUnchanged(expectedText)
            }
        }

        override fun copyPlain(text: String): Boolean {
            if (GraphicsEnvironment.isHeadless()) return false
            return runCatching {
                Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
                true
            }.getOrDefault(false)
        }
    }

    fun copy(
        text: String,
        sensitive: Boolean,
        ttlMs: Long = DEFAULT_SENSITIVE_TTL_MS,
        isHeadless: () -> Boolean = { GraphicsEnvironment.isHeadless() },
    ): Boolean = copyWithBackend(
        text = text,
        sensitive = sensitive,
        ttlMs = ttlMs,
        isHeadless = isHeadless,
        backend = defaultBackend,
    )

    @Synchronized
    internal fun copyWithBackend(
        text: String,
        sensitive: Boolean,
        ttlMs: Long = DEFAULT_SENSITIVE_TTL_MS,
        isHeadless: () -> Boolean = { GraphicsEnvironment.isHeadless() },
        backend: Backend = defaultBackend,
        scheduler: ScheduledExecutorService = expiryExecutor,
    ): Boolean {
        if (text.isEmpty() || isHeadless()) return false
        if (!sensitive) {
            val copied = runCatching { backend.copyPlain(text) }.getOrDefault(false)
            if (copied) {
                pendingExpiry.getAndSet(null)?.cancel(false)
                pendingClear.set(null)
            }
            return copied
        }
        val seq = runCatching { backend.copySensitive(text) }.getOrNull() ?: return false
        pendingExpiry.getAndSet(null)?.cancel(false)
        pendingClear.set(null)
        if (ttlMs > 0L) {
            val clear = Runnable { runCatching { backend.clearIfUnchanged(seq, text) } }
            pendingClear.set(clear)
            val future = runCatching {
                scheduler.schedule(
                    { if (pendingClear.compareAndSet(clear, null)) clear.run() },
                    ttlMs,
                    TimeUnit.MILLISECONDS,
                )
            }.getOrNull()
            if (future == null) {
                flush()
                return false
            }
            pendingExpiry.getAndSet(future)?.cancel(false)
        } else {
            pendingExpiry.getAndSet(null)?.cancel(false)
        }
        return true
    }

    private fun openClipboardWithRetry(user32: User32Clipboard): Boolean {
        repeat(OPEN_RETRIES) { attempt ->
            if (user32.OpenClipboard(null)) return true
            if (attempt + 1 < OPEN_RETRIES) {
                runCatching { Thread.sleep(15L) }
            }
        }
        return false
    }

    private fun allocateGlobalBytes(kernel32: Kernel32Clipboard, bytes: ByteArray): Pointer? {
        val hMem = kernel32.GlobalAlloc(
            GMEM_MOVEABLE,
            com.sun.jna.platform.win32.BaseTSD.SIZE_T(bytes.size.toLong()),
        ) ?: return null
        val locked = kernel32.GlobalLock(hMem)
        if (locked == null) {
            kernel32.GlobalFree(hMem)
            return null
        }
        try {
            locked.write(0, bytes, 0, bytes.size)
        } finally {
            kernel32.GlobalUnlock(hMem)
        }
        return hMem
    }

    private fun setClipboardBytes(
        user32: User32Clipboard,
        kernel32: Kernel32Clipboard,
        format: Int,
        bytes: ByteArray,
    ): Boolean {
        if (format == 0) return false
        val hMem = allocateGlobalBytes(kernel32, bytes) ?: return false
        val placed = user32.SetClipboardData(format, hMem)
        if (placed == null) {
            kernel32.GlobalFree(hMem)
            return false
        }
        return true
    }

    private fun dwordBytes(value: Int): ByteArray = byteArrayOf(
        (value and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 24) and 0xFF).toByte(),
    )

    private fun copySensitiveWin32(text: String): Long? {
        val user32 = User32Clipboard.INSTANCE
        val kernel32 = Kernel32Clipboard.INSTANCE
        if (!openClipboardWithRetry(user32)) return null
        try {
            if (!user32.EmptyClipboard()) return null
            val utf16 = (text + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
            if (!setClipboardBytes(user32, kernel32, CF_UNICODETEXT, utf16)) {
                return null
            }
            val excludeMonitorFmt = user32.RegisterClipboardFormatW(WString(FORMAT_EXCLUDE_MONITOR))
            val historyFmt = user32.RegisterClipboardFormatW(WString(FORMAT_CAN_INCLUDE_IN_HISTORY))
            val cloudFmt = user32.RegisterClipboardFormatW(WString(FORMAT_CAN_UPLOAD_TO_CLOUD))
            // Presence of ExcludeClipboardContentFromMonitorProcessing + DWORD 0 on History/Cloud formats
            // prevents Windows 10/11 Clipboard History (Win+V) and Microsoft Cloud Clipboard from persisting secrets.
            setClipboardBytes(user32, kernel32, excludeMonitorFmt, dwordBytes(1))
            setClipboardBytes(user32, kernel32, historyFmt, dwordBytes(0))
            setClipboardBytes(user32, kernel32, cloudFmt, dwordBytes(0))
            // Capture ownership while other applications are excluded.
            return user32.GetClipboardSequenceNumber().toLong()
        } finally {
            runCatching { user32.CloseClipboard() }
        }
    }

    private fun clearWin32IfUnchanged(expectedSeq: Int, expectedText: String) {
        val user32 = User32Clipboard.INSTANCE
        if (user32.GetClipboardSequenceNumber() != expectedSeq) return
        if (!openClipboardWithRetry(user32)) return
        try {
            val kernel = Kernel32Clipboard.INSTANCE
            val data = user32.GetClipboardData(CF_UNICODETEXT) ?: return
            val expected = (expectedText + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
            if (kernel.GlobalSize(data).toLong() < expected.size) return
            val locked = kernel.GlobalLock(data) ?: return
            val matches = try {
                locked.getByteArray(0, expected.size).contentEquals(expected)
            } finally {
                kernel.GlobalUnlock(data)
            }
            if (matches && user32.GetClipboardSequenceNumber() == expectedSeq) user32.EmptyClipboard()
        } finally {
            runCatching { user32.CloseClipboard() }
        }
    }

    private fun clearAwtIfUnchanged(expectedText: String) {
        if (GraphicsEnvironment.isHeadless()) return
        runCatching {
            val clipboard = Toolkit.getDefaultToolkit().systemClipboard
            val contents = clipboard.getContents(null)
            if (contents != null && contents.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                val current = contents.getTransferData(DataFlavor.stringFlavor) as? String
                if (current == expectedText) {
                    clipboard.setContents(StringSelection(""), null)
                }
            }
        }
    }
}
