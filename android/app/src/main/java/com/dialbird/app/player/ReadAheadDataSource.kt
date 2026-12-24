package com.dialbird.app.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.dialbird.app.recording.SmbReadAheadBuffer

/**
 * 64 KiB read-ahead wrapper for progressive VOD streams so container index parsing
 * (e.g. MKV Cues with dozens of subtitle tracks) avoids millions of tiny upstream reads.
 * Uses `allowShortFill = true` so a single upstream read satisfies each refill.
 */
@OptIn(UnstableApi::class)
internal class ReadAheadDataSource(
    private val upstream: DataSource,
) : DataSource {
    private val ahead = SmbReadAheadBuffer(DEFAULT_READ_AHEAD_BYTES)
    private var position = 0L
    // Held once as a field: MKV index parsing makes millions of tiny reads.
    private val fetch: (Long, ByteArray, Int, Int) -> Int =
        { _, target, at, max -> upstream.read(target, at, max) }

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        ahead.reset()
        position = dataSpec.position
        return upstream.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val n = ahead.read(
            fileOffset = position,
            dst = buffer,
            dstOffset = offset,
            length = length,
            refillToCapacity = true,
            maxFetchBytes = ahead.capacityBytes,
            allowShortFill = true,
            sourceReader = fetch,
        )
        if (n > 0) position += n
        return n
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        ahead.reset()
        upstream.close()
    }

    companion object {
        const val DEFAULT_READ_AHEAD_BYTES: Int = 64 * 1024
    }
}
