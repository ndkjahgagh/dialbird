package com.dialbird.app.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import java.util.concurrent.ConcurrentHashMap
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser

/**
 * Wraps a Media3 [SubtitleParser.Factory] (defaulting to [DefaultSubtitleParserFactory]) to:
 * 1. Report [Format.CUE_REPLACEMENT_BEHAVIOR_MERGE] for bitmap subtitle formats (`application/pgs`,
 *    `application/vobsub`, and `application/dvbsubs`) while preventing `C.TIME_UNSET` duration
 *    crashes in Media3's `MergingCuesResolver` and preserving `Cue.bitmap` across overlapping cues.
 * 2. Provide HDR/Dolby Vision SDR-white luminance dimming (`dimBitmapForHdr` / `dimBitmapCuesForHdr`)
 *    so white Blu-ray PGS, DVD VobSub, and DVB bitmap subtitles don't sear at 1000+ nits on HDR/DV TVs.
 */
@UnstableApi
class PgsMergeSubtitleParserFactory(
    private val delegate: SubtitleParser.Factory = DefaultSubtitleParserFactory(),
    private val useDisplaySetReplacement: Boolean = false,
) : SubtitleParser.Factory {

    override fun supportsFormat(format: Format): Boolean = delegate.supportsFormat(format)

    override fun getCueReplacementBehavior(format: Format): Int =
        if (isBitmapSubtitleFormat(format)) {
            if (useDisplaySetReplacement) {
                Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE
            } else {
                Format.CUE_REPLACEMENT_BEHAVIOR_MERGE
            }
        } else {
            delegate.getCueReplacementBehavior(format)
        }

    override fun create(format: Format): SubtitleParser {
        val base = delegate.create(format)
        return if (isBitmapSubtitleFormat(format)) {
            BitmapMergeSubtitleParser(base, useDisplaySetReplacement = useDisplaySetReplacement)
        } else {
            base
        }
    }

    private class BitmapMergeSubtitleParser(
        private val delegate: SubtitleParser,
        private val useDisplaySetReplacement: Boolean,
    ) : SubtitleParser {
        override fun getCueReplacementBehavior(): Int =
            if (useDisplaySetReplacement) {
                Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE
            } else {
                Format.CUE_REPLACEMENT_BEHAVIOR_MERGE
            }

        override fun parse(
            data: ByteArray,
            offset: Int,
            length: Int,
            outputOptions: SubtitleParser.OutputOptions,
            output: Consumer<CuesWithTiming>,
        ) {
            delegate.parse(data, offset, length, outputOptions) { emitted ->
                val normalized = normalizeBitmapCuesWithTiming(
                    emitted = emitted,
                    fallbackStartTimeUs = outputOptions.startTimeUs,
                    preserveUnsetDuration = useDisplaySetReplacement,
                )
                output.accept(normalized)
            }
        }

        override fun reset() {
            delegate.reset()
        }
    }

    companion object {
        const val MIN_BRIGHTNESS_PERCENT: Int = PlayerEngineConfig.MIN_PGS_HDR_BRIGHTNESS_PERCENT
        const val MAX_BRIGHTNESS_PERCENT: Int = PlayerEngineConfig.MAX_PGS_HDR_BRIGHTNESS_PERCENT
        const val DEFAULT_BITMAP_CUE_DURATION_US: Long = 5_000_000L

        private val colorFilterCache = ConcurrentHashMap<Int, ColorMatrixColorFilter>()

        private val BITMAP_SUBTITLE_MIME_TYPES = setOf(
            MimeTypes.APPLICATION_PGS,
            MimeTypes.APPLICATION_VOBSUB,
            MimeTypes.APPLICATION_DVBSUBS,
        )

        fun isPgsFormat(format: Format): Boolean =
            MimeTypes.APPLICATION_PGS.equals(format.sampleMimeType, ignoreCase = true)

        fun isBitmapSubtitleFormat(format: Format): Boolean {
            val mime = format.sampleMimeType ?: return false
            return BITMAP_SUBTITLE_MIME_TYPES.any { it.equals(mime, ignoreCase = true) }
        }

        /**
         * Normalizes [emitted] for Media3's `MergingCuesResolver`:
         * - `MergingCuesResolver.addCues` throws `IllegalArgumentException` if `durationUs == C.TIME_UNSET`.
         *   Empty clear packets receive `0L`, and non-empty bitmap cue sets without an explicit
         *   duration receive [fallbackDurationUs] so they render and expire cleanly without crashing.
         * - Preserves `C.TIME_UNSET` `startTimeUs` when [fallbackStartTimeUs] is `C.TIME_UNSET` so
         *   Media3's `SubtitleTranscodingTrackOutput` substitutes the container PTS; otherwise clamps
         *   negative timestamps safely.
         * - Preserves every [Cue] carrying a [Cue.bitmap] or non-empty text.
         */
        fun normalizeBitmapCuesWithTiming(
            emitted: CuesWithTiming,
            fallbackStartTimeUs: Long = C.TIME_UNSET,
            fallbackDurationUs: Long = DEFAULT_BITMAP_CUE_DURATION_US,
            preserveUnsetDuration: Boolean = false,
        ): CuesWithTiming {
            val startUs = when {
                emitted.startTimeUs != C.TIME_UNSET -> emitted.startTimeUs.coerceAtLeast(0L)
                fallbackStartTimeUs != C.TIME_UNSET -> fallbackStartTimeUs.coerceAtLeast(0L)
                else -> C.TIME_UNSET
            }
            val safeFallbackDuration = fallbackDurationUs.coerceAtLeast(1_000_000L)
            val durationUs = when {
                emitted.durationUs != C.TIME_UNSET && emitted.durationUs > 0L -> emitted.durationUs
                preserveUnsetDuration -> C.TIME_UNSET
                emitted.cues.isEmpty() -> 0L
                else -> safeFallbackDuration
            }
            val safeCues = emitted.cues.filter { it.bitmap != null || !it.text.isNullOrEmpty() }
            return if (startUs == emitted.startTimeUs &&
                durationUs == emitted.durationUs &&
                safeCues.size == emitted.cues.size
            ) {
                emitted
            } else {
                CuesWithTiming(safeCues, startUs, durationUs)
            }
        }

        /**
         * Merges all [activeSets] overlapping at [atTimeUs] while strictly preserving [Cue.bitmap]
         * and deduplicating identical bitmap/text cues.
         */
        fun mergeOverlappingCues(
            activeSets: List<CuesWithTiming>,
            atTimeUs: Long,
        ): List<Cue> {
            if (activeSets.isEmpty()) return emptyList()
            val merged = ArrayList<Cue>()
            val seen = HashSet<Cue>()
            for (set in activeSets) {
                val start = set.startTimeUs
                if (start == C.TIME_UNSET || atTimeUs < start) continue
                val end = set.endTimeUs
                if (end != C.TIME_UNSET && atTimeUs >= end) continue
                for (cue in set.cues) {
                    if (cue.bitmap == null && cue.text.isNullOrEmpty()) continue
                    if (seen.add(cue)) {
                        merged.add(cue)
                    }
                }
            }
            return merged
        }

        fun clampBrightnessPercent(brightnessPercent: Int): Int =
            brightnessPercent.coerceIn(MIN_BRIGHTNESS_PERCENT, MAX_BRIGHTNESS_PERCENT)

        fun computeBrightnessScale(brightnessPercent: Int): Float =
            clampBrightnessPercent(brightnessPercent) / 100f

        /**
         * Scales RGB luminance of a PGS bitmap by `brightnessPercent.coerceIn(30, 100) / 100f`
         * using a [ColorMatrixColorFilter] without clipping alpha, keeping SDR-white subtitles
         * comfortable during HDR10 / HDR10+ / Dolby Vision / HLG playback.
         */
        fun dimBitmapForHdr(bitmap: Bitmap, brightnessPercent: Int): Bitmap {
            val clamped = clampBrightnessPercent(brightnessPercent)
            if (clamped >= MAX_BRIGHTNESS_PERCENT || bitmap.width <= 0 || bitmap.height <= 0) {
                return bitmap
            }
            val filter = colorFilterCache.computeIfAbsent(clamped) {
                val scale = computeBrightnessScale(clamped)
                ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            scale, 0f, 0f, 0f, 0f,
                            0f, scale, 0f, 0f, 0f,
                            0f, 0f, scale, 0f, 0f,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    ),
                )
            }
            val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                colorFilter = filter
            }
            canvas.drawBitmap(bitmap, 0f, 0f, paint)
            return out
        }

        /**
         * Applies [dimBitmapForHdr] to bitmap cues (PGS/VobSub) whenever [hdrFormat] is non-SDR
         * and [brightnessPercent] is below 100%. Text-only cues are returned unmodified.
         */
        fun dimBitmapCuesForHdr(
            cues: List<Cue>,
            hdrFormat: String,
            brightnessPercent: Int,
        ): List<Cue> {
            if (cues.isEmpty() || hdrFormat.equals("SDR", ignoreCase = true)) return cues
            val clamped = clampBrightnessPercent(brightnessPercent)
            if (clamped >= MAX_BRIGHTNESS_PERCENT) return cues
            var modified = false
            val out = ArrayList<Cue>(cues.size)
            for (cue in cues) {
                val bmp = cue.bitmap
                if (bmp != null) {
                    val dimmed = runCatching { dimBitmapForHdr(bmp, clamped) }.getOrDefault(bmp)
                    if (dimmed !== bmp) {
                        modified = true
                        out.add(cue.buildUpon().setBitmap(dimmed).build())
                    } else {
                        out.add(cue)
                    }
                } else {
                    out.add(cue)
                }
            }
            return if (modified) out else cues
        }
    }
}
