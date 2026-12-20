package com.dialbird.app.player

/** Per Media3 slot. Only restore a disabled audio track type if this policy disabled it. */
internal class MultiViewAudioPolicy {
    var suppressed = false
        private set
    var requestedVolume = 1f

    fun volume(audible: Boolean, confirmed: Boolean): Float =
        if (audible && confirmed) requestedVolume else 0f

    /** Null means no selector change. Use audio focus, which can differ from the large picture. */
    fun selectorChange(
        layout: String?,
        count: Int,
        audible: Boolean,
        backgroundAudioOnly: Boolean,
        videoSelected: Boolean,
        hasAudio: Boolean,
        audioDisabled: Boolean,
    ): Boolean? {
        // A disabled renderer may stop reporting audio groups. Do not toggle it back on in a loop.
        val suppress = count == 4 && (layout == "2x2" || layout == "1+3") &&
            !audible && !backgroundAudioOnly && videoSelected && (hasAudio || suppressed)
        if (suppress && !audioDisabled) {
            suppressed = true
            return true
        }
        if (!suppress && suppressed) {
            suppressed = false
            if (audioDisabled) return false
        }
        return null
    }
}
