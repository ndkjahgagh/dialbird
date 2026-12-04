package com.dialbird.windows.spike.mpv

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.GDI32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HDC
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.RECT
import com.sun.jna.platform.win32.WinGDI
import com.sun.jna.platform.win32.WinGDI.BITMAPINFO
import com.sun.jna.ptr.PointerByReference
import java.awt.Window
import java.awt.image.BufferedImage

private interface Gdi32Capture : Library {
    fun GdiFlush(): Boolean

    companion object {
        val INSTANCE: Gdi32Capture = Native.load("gdi32", Gdi32Capture::class.java)
    }
}

private interface User32Capture : Library {
    fun PrintWindow(hwnd: HWND, hdcBlt: HDC, nFlags: Int): Boolean
    fun GetWindow(hWnd: HWND, uCmd: Int): HWND?
    fun IsWindowVisible(hWnd: HWND): Boolean

    companion object {
        val INSTANCE: User32Capture = Native.load("user32", User32Capture::class.java)
        const val PW_RENDERFULLCONTENT = 2
        const val GW_CHILD = 5
        const val GW_HWNDNEXT = 2
    }
}

object Win32WindowCapture {
    fun describeChildWindows(window: Window): List<String> {
        val hwndPtr = Native.getWindowPointer(window) ?: return emptyList()
        val parent = HWND(hwndPtr)
        val out = mutableListOf<String>()
        fun walk(h: HWND, depth: Int) {
            var cur = User32Capture.INSTANCE.GetWindow(h, User32Capture.GW_CHILD)
            while (cur != null) {
                val r = RECT()
                User32.INSTANCE.GetWindowRect(cur, r)
                val vis = User32Capture.INSTANCE.IsWindowVisible(cur)
                val clsBuf = CharArray(128)
                val len = User32.INSTANCE.GetClassName(cur, clsBuf, clsBuf.size)
                val cls = String(clsBuf, 0, len)
                out += "${"  ".repeat(depth)}hwnd=0x${Pointer.nativeValue(cur.pointer).toString(16)} class=$cls vis=$vis rect=${r.right - r.left}x${r.bottom - r.top}@(${r.left},${r.top})"
                walk(cur, depth + 1)
                cur = User32Capture.INSTANCE.GetWindow(cur, User32Capture.GW_HWNDNEXT)
            }
        }
        walk(parent, 0)
        return out
    }

    fun captureWindow(window: Window): BufferedImage? {
        val hwndPtr = Native.getWindowPointer(window) ?: return null
        return captureHwnd(HWND(hwndPtr))
    }

    fun captureHwnd(hwnd: HWND): BufferedImage? {
        val rect = RECT()
        if (!User32.INSTANCE.GetWindowRect(hwnd, rect)) return null
        val w = rect.right - rect.left
        val h = rect.bottom - rect.top
        if (w <= 0 || h <= 0) return null

        val hdcWindow = User32.INSTANCE.GetDC(hwnd) ?: return null
        val hdcMem = GDI32.INSTANCE.CreateCompatibleDC(hdcWindow)
        val bmi = BITMAPINFO()
        bmi.bmiHeader.biSize = bmi.bmiHeader.size()
        bmi.bmiHeader.biWidth = w
        bmi.bmiHeader.biHeight = -h // top-down DIB
        bmi.bmiHeader.biPlanes = 1
        bmi.bmiHeader.biBitCount = 32
        bmi.bmiHeader.biCompression = WinGDI.BI_RGB
        val bitsRef = PointerByReference()
        val hBmp = GDI32.INSTANCE.CreateDIBSection(
            hdcMem, bmi, WinGDI.DIB_RGB_COLORS, bitsRef, null, 0
        )
        if (hBmp == null) {
            GDI32.INSTANCE.DeleteDC(hdcMem)
            User32.INSTANCE.ReleaseDC(hwnd, hdcWindow)
            return null
        }

        val oldObj = GDI32.INSTANCE.SelectObject(hdcMem, hBmp)
        return try {
            val ok = User32Capture.INSTANCE.PrintWindow(hwnd, hdcMem, User32Capture.PW_RENDERFULLCONTENT)
            if (!ok) return null
            Gdi32Capture.INSTANCE.GdiFlush()
            val ptr = bitsRef.value ?: return null
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            val pixels = IntArray(w * h)
            ptr.read(0, pixels, 0, pixels.size)
            img.setRGB(0, 0, w, h, pixels, 0, w)
            img
        } finally {
            GDI32.INSTANCE.SelectObject(hdcMem, oldObj)
            GDI32.INSTANCE.DeleteObject(hBmp)
            GDI32.INSTANCE.DeleteDC(hdcMem)
            User32.INSTANCE.ReleaseDC(hwnd, hdcWindow)
        }
    }
}
