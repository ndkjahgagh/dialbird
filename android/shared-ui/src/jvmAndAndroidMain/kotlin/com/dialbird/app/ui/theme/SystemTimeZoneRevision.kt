package com.dialbird.app.ui.theme

import androidx.compose.runtime.mutableIntStateOf

/**
 * Bumped by the host when the operating system's time zone changes while the app keeps running (Desktop re-reads
 * the zone on window focus/restore). [resolveDisplayTimeZone] results are `remember`ed, so every such `remember`
 * that follows the device zone must also key on [current]; reading it inside composition subscribes to changes.
 */
object SystemTimeZoneRevision {
    private val revision = mutableIntStateOf(0)

    val current: Int get() = revision.intValue

    fun bump() {
        revision.intValue = revision.intValue + 1
    }
}
