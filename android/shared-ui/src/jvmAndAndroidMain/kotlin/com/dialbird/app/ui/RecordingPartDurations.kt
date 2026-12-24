package com.dialbird.app.ui

import com.dialbird.app.recording.MultipartTimeline
import java.io.File
import java.io.FileInputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Only local files are opened here. Content providers are resolved by the Android bridge. */
internal suspend fun prefillLocalRecordingParts(
    timeline: MultipartTimeline,
    uris: List<String>,
    lastPartOnly: Boolean = false,
) {
    timeline.prefillFromUriStrings(uris)
    val startIndex = if (lastPartOnly && uris.isNotEmpty()) uris.lastIndex else 0
    for (index in startIndex until uris.size) {
        currentCoroutineContext().ensureActive()
        val raw = uris[index]
        if (!raw.startsWith("file:", ignoreCase = true)) continue
        val file = runCatching { File(URI(raw)) }.getOrNull() ?: continue
        if (!file.extension.equals("ts", ignoreCase = true) || !file.isFile) continue
        val duration = runCatching { FileInputStream(file).use { probeTsPartDurationMs(it.channel) } }.getOrNull()
        if (duration != null) timeline.updatePartDuration(index, duration)
    }
}

private const val TS_PACKET_BYTES = 188
private const val PCR_WINDOW_BYTES = TS_PACKET_BYTES * 2048
private const val PCR_WRAP = 1L shl 33

/** Estimate elapsed time between PCR base timestamps on the same PID, including one wrap.
 * Bound reads at each end of a part. Unknown formats and ambiguous clocks stay unresolved.
 */
internal fun probeTsPartDurationMs(channel: FileChannel): Long? {
    val size = channel.size()
    if (size < TS_PACKET_BYTES * 3) return null
    val window = minOf(size, PCR_WINDOW_BYTES.toLong()).toInt()
    fun sample(start: Long, firstOnly: Boolean): Pair<Int, Long>? {
        val data = ByteArray(window)
        val bytes = ByteBuffer.wrap(data)
        while (bytes.hasRemaining()) {
            if (channel.read(bytes, start + bytes.position()) <= 0) return null
        }
        fun byte(i: Int) = data[i].toInt() and 0xff
        val offset = (0 until minOf(TS_PACKET_BYTES, window - 2 * TS_PACKET_BYTES)).firstOrNull { i ->
            byte(i) == 0x47 && byte(i + TS_PACKET_BYTES) == 0x47 && byte(i + 2 * TS_PACKET_BYTES) == 0x47
        } ?: return null
        var clock: Pair<Int, Long>? = null
        for (i in offset..window - TS_PACKET_BYTES step TS_PACKET_BYTES) {
            if (byte(i) != 0x47 || byte(i + 1) and 0x80 != 0) continue
            if (byte(i + 3) and 0x20 == 0 || byte(i + 4) !in 7..183 || byte(i + 5) and 0x10 == 0) continue
            val pid = (byte(i + 1) and 0x1f) * 256 + byte(i + 2)
            if (pid == 0x1fff) continue
            if (clock != null && (clock.first != pid || byte(i + 5) and 0x80 != 0)) return null
            val base = (byte(i + 6).toLong() shl 25) or (byte(i + 7).toLong() shl 17) or
                (byte(i + 8).toLong() shl 9) or (byte(i + 9).toLong() shl 1) or (byte(i + 10).toLong() ushr 7)
            if (firstOnly) return pid to base
            clock = pid to base
        }
        return clock
    }
    val first = sample(0L, firstOnly = true) ?: return null
    val last = sample(size - window, firstOnly = false) ?: return null
    if (first.first != last.first) return null
    return (((last.second - first.second) and (PCR_WRAP - 1)) / 90L).takeIf { it in 1..86_400_000L }
}
