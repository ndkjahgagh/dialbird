package com.dialbird.app.windows.desktop.player

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.win32.StdCallLibrary
import java.awt.Canvas
import java.awt.Component
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Graphics

/** The host can disappear while mpv_initialize or an asynchronous reaper still owns its HWND. */
internal class NativeWidLifetime(private val dispose: () -> Unit) {
    private var retired = false
    private var users = 0

    @Synchronized
    fun tryAcquire(): Boolean {
        if (retired) return false
        users++
        return true
    }

    fun release() {
        val finished = synchronized(this) {
            check(users > 0)
            users--
            retired && users == 0
        }
        if (finished) dispose()
    }

    fun retire() {
        val finished = synchronized(this) {
            if (retired) return
            retired = true
            users == 0
        }
        if (finished) dispose()
    }
}

private interface VideoUser32 : StdCallLibrary {
    fun SetParent(child: Pointer, parent: Pointer): Pointer?
    fun GetClientRect(window: Pointer, rect: WinDef.RECT): Boolean
    fun MoveWindow(window: Pointer, x: Int, y: Int, width: Int, height: Int, repaint: Boolean): Boolean
    fun ShowWindow(window: Pointer, mode: Int): Boolean
}

/**
 * The SwingPanel canvas is an anchor only. AWT owns a separate child canvas on its native
 * toolkit thread. Move that child back to its never-shown frame before the anchor loses
 * its peer. mpv can finish presenting there without keeping a visible orphan or blocking EDT.
 */
internal class RetainedVideoPeer private constructor(
    private val host: Pointer,
    private val window: Pointer,
    private val home: Pointer,
    parkingFrame: Frame,
) {
    val hwnd = Pointer.nativeValue(window)
    val lifetime = NativeWidLifetime { EventQueue.invokeLater { parkingFrame.dispose() } }

    fun resize() {
        val client = WinDef.RECT()
        if (user32.GetClientRect(host, client)) {
            user32.MoveWindow(window, 0, 0, client.right.coerceAtLeast(1), client.bottom.coerceAtLeast(1), false)
        }
    }

    fun park() {
        user32.ShowWindow(window, 0) // SW_HIDE
        user32.SetParent(window, home)
        lifetime.retire()
    }

    companion object {
        private val user32 by lazy { Native.load("user32", VideoUser32::class.java) }

        fun attach(anchor: Component): RetainedVideoPeer? {
            val parking = Frame(anchor.graphicsConfiguration)
            return try {
                val canvas = object : Canvas(anchor.graphicsConfiguration) {
                    override fun paint(g: Graphics) = Unit
                    override fun update(g: Graphics) = Unit
                }.apply {
                    ignoreRepaint = true
                    isFocusable = false
                }
                parking.isUndecorated = true
                parking.add(canvas)
                parking.setSize(1, 1)
                parking.addNotify()
                val host = Native.getComponentPointer(anchor)
                val child = Native.getComponentPointer(canvas)
                val home = checkNotNull(user32.SetParent(child, host))
                RetainedVideoPeer(host, child, home, parking).also {
                    it.resize()
                    user32.ShowWindow(child, 4) // SW_SHOWNOACTIVATE
                }
            } catch (t: Throwable) {
                runCatching { parking.dispose() }
                if (t is Error) throw t
                null
            }
        }
    }
}
