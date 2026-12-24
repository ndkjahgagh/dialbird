package com.dialbird.app.recording

import android.content.Context
import com.dialbird.app.R
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.i18n.AppLocaleContext
import okhttp3.OkHttpClient
import java.io.File
import java.io.OutputStream

fun LiveCapture(
    dir: File,
    request: ResolvedPlaybackRequest,
    endMs: Long,
    client: OkHttpClient = IptvHttpClient.sharedBaseClient,
    outputStreamFactory: (() -> OutputStream?)? = null,
    onStorageFallback: ((String) -> Unit)? = null,
    onBytesWritten: ((Long) -> Unit)? = null,
    context: Context?,
    backupRequestProvider: (() -> ResolvedPlaybackRequest?)? = null,
    onBackupFailover: ((Int) -> Unit)? = null,
    onAdMarkersUpdated: ((List<AdBreakMarker>) -> Unit)? = null,
    onTsChunk: ((ByteArray, Int, Int) -> Unit)? = null,
    warnThresholdBytes: Long = RecordingDiskSpacePolicy.DEFAULT_WARN_THRESHOLD_BYTES,
    stopThresholdBytes: Long = RecordingDiskSpacePolicy.DEFAULT_STOP_THRESHOLD_BYTES,
    diskSpaceCheckIntervalMs: Long = RecordingDiskSpacePolicy.POLL_INTERVAL_MS,
    onDiskSpaceWarning: (() -> Unit)? = null,
): LiveCapture = LiveCapture(
    dir = dir,
    request = request,
    endMs = endMs,
    client = client,
    outputStreamFactory = outputStreamFactory,
    onStorageFallback = onStorageFallback,
    onBytesWritten = onBytesWritten,
    messageResolver = context?.let(::AndroidCaptureMessageResolver),
    backupRequestProvider = backupRequestProvider,
    onBackupFailover = onBackupFailover,
    onAdMarkersUpdated = onAdMarkersUpdated,
    onTsChunk = onTsChunk,
    warnThresholdBytes = warnThresholdBytes,
    stopThresholdBytes = stopThresholdBytes,
    diskSpaceCheckIntervalMs = diskSpaceCheckIntervalMs,
    onDiskSpaceWarning = onDiskSpaceWarning,
)

private class AndroidCaptureMessageResolver(context: Context) : CaptureMessageResolver {
    private val appCtx = context.applicationContext ?: context

    override fun resolve(key: CaptureMessageKey, fallback: String, vararg args: Any): String {
        val wrapped = AppLocaleContext.wrap(appCtx)
        val resId = when (key) {
            CaptureMessageKey.NO_HTTP -> R.string.recordings_capture_no_http
            CaptureMessageKey.NO_MEDIA -> R.string.recordings_capture_no_media
            CaptureMessageKey.FORMAT_CHANGED -> R.string.recordings_capture_format_changed
            CaptureMessageKey.UNSUPPORTED_STREAM -> R.string.recordings_capture_unsupported_stream
            CaptureMessageKey.EXTERNAL_FALLBACK -> R.string.recordings_capture_external_fallback
            CaptureMessageKey.PART_UNAVAILABLE -> R.string.recordings_capture_part_unavailable
            CaptureMessageKey.STORAGE_UNAVAILABLE -> R.string.recordings_capture_storage_unavailable
            CaptureMessageKey.STREAM_PROTECTED -> R.string.recordings_capture_stream_protected
            CaptureMessageKey.INVALID_HLS_LOCATION -> R.string.recordings_capture_invalid_hls_location
            CaptureMessageKey.INVALID_HLS_SEGMENT -> R.string.recordings_capture_invalid_hls_segment
            CaptureMessageKey.FRAGMENTED_HLS_FALLBACK -> R.string.recordings_capture_fragmented_hls_fallback
            CaptureMessageKey.INVALID_HLS_INIT -> R.string.recordings_capture_invalid_hls_init
            CaptureMessageKey.UNSUPPORTED_HLS -> R.string.recordings_capture_unsupported_hls
            CaptureMessageKey.NO_HLS_VARIANT -> R.string.recordings_capture_no_hls_variant
            CaptureMessageKey.MULTITRACK_HLS_FALLBACK -> R.string.recordings_capture_multitrack_hls_fallback
            CaptureMessageKey.ENCRYPTED_HLS -> R.string.recordings_capture_encrypted_hls
            CaptureMessageKey.INVALID_PLAYLIST_URL -> R.string.recordings_capture_invalid_playlist_url
            CaptureMessageKey.EXPECTED_MEDIA_PLAYLIST -> R.string.recordings_capture_expected_media_playlist
            CaptureMessageKey.EMPTY_PLAYLIST -> R.string.recordings_capture_empty_playlist
            CaptureMessageKey.PLAYLIST_TOO_LARGE -> R.string.recordings_capture_playlist_too_large
            CaptureMessageKey.LOW_STORAGE -> R.string.recordings_capture_low_storage
            CaptureMessageKey.HTTP_ERROR -> R.string.recordings_capture_http_error
            CaptureMessageKey.BYTE_RANGE_ERROR -> R.string.recordings_capture_byte_range_error
            CaptureMessageKey.EMPTY_SEGMENT -> R.string.recordings_capture_empty_segment
        }
        return if (args.isEmpty()) wrapped.getString(resId) else wrapped.getString(resId, *args)
    }
}
