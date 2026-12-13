package com.dialbird.app.windows.desktop

import com.sun.jna.Native
import com.sun.jna.Structure

/**
 * Shared Win32 display JNA structures used across Windows AFR ([WindowsDisplayAfrManager])
 * and Windows Advanced Color / HDR ([com.dialbird.app.windows.desktop.player.WindowsDisplayHdrController]).
 */
internal object Win32DisplayNative {

    @Structure.FieldOrder("left", "top", "right", "bottom")
    open class RECT : Structure() {
        @JvmField var left: Int = 0
        @JvmField var top: Int = 0
        @JvmField var right: Int = 0
        @JvmField var bottom: Int = 0
    }

    @Structure.FieldOrder("cbSize", "rcMonitor", "rcWork", "dwFlags", "szDevice")
    class MONITORINFOEXW : Structure() {
        @JvmField var cbSize: Int = 0
        @JvmField var rcMonitor: RECT = RECT()
        @JvmField var rcWork: RECT = RECT()
        @JvmField var dwFlags: Int = 0
        @JvmField var szDevice: CharArray = CharArray(32)

        init {
            cbSize = size()
        }

        fun deviceNameString(): String = Native.toString(szDevice).trim()
    }
}
