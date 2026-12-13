package com.dialbird.app.player

/** Format supplied to the output device. This cannot establish what an external receiver decoded. */
data class AudioOutput(val encoding: Encoding, val channels: Int = 0, val sampleRateHz: Int = 0) {
    enum class Encoding(val label: String) {
        PCM("PCM"), IEC61937("IEC61937"), AC3("AC-3"), EAC3("E-AC-3"),
        TRUEHD("TrueHD"), DTS("DTS"), DTS_HD("DTS-HD"), AC4("AC-4"),
    }

    val label: String get() = buildString {
        append(encoding.label)
        // IEC carrier channels and rate are not the encoded programme layout.
        if (encoding == Encoding.PCM) {
            if (channels > 0) append(" ").append(channels).append("ch")
            if (sampleRateHz > 0) append(" ").append(sampleRateHz).append("Hz")
        }
    }

    companion object {
        fun mpv(format: String?, channels: Int?, rate: Int?): AudioOutput? {
            val encoding = when (format?.trim()?.lowercase()) {
                "u8", "u8p", "s16", "s16p", "s32", "s32p", "float", "floatp", "double", "doublep" -> Encoding.PCM
                "iec61937", "spdif-ac3", "spdif-eac3", "spdif-dts", "spdif-dts-hd", "spdif-truehd",
                "spdif-mp3", "spdif-aac", "spdif-dtshd" -> Encoding.IEC61937
                else -> return null
            }
            return AudioOutput(encoding, channels ?: 0, rate ?: 0)
        }
    }
}

/** Only use an actual audio output clock. A tune, track change or interrupted clock requires fresh evidence. */
class RadioProgress {
    private var previous: Double? = null
    private var generation = -1L
    private var track = ""

    fun sample(gen: Long, selectedAudio: String, audioOnly: Boolean, outputClock: Double?): Boolean {
        val next = outputClock?.takeIf { audioOnly && selectedAudio.isNotBlank() && it.isFinite() }
        val before = previous
        val advanced = gen == generation && track == selectedAudio &&
            next != null && before != null && next > before
        generation = gen
        track = selectedAudio
        previous = next
        return advanced
    }
}
