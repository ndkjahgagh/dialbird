package com.dialbird.app.player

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
 *    crashes in Media3's `MergingCuesResolver`, preserving `Cue.bitmap` across overlapping cues,
 *    and enforcing bounded cue-count and total bitmap pixel budgets to prevent OOM spikes on
 *    low-RAM Android TV devices.
 * 2. Define the brightness scale ([computeBrightnessScale]) that the subtitle overlays apply at draw time on
 *    HDR/Dolby Vision so white Blu-ray PGS, DVD VobSub, and DVB bitmap subtitles don't sear at 1000+ nits.
 *    The parsed bitmaps themselves are never modified.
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

        /** Maximum concurrent merged bitmap/text cues retained across overlapping display sets. */
        const val MAX_MERGED_CUES: Int = 16

        /**
         * Maximum combined bitmap pixels retained across merged PGS/VobSub/DVB cues
         * (`4_194_304` pixels = 16 MiB ARGB_8888). Oldest bitmap cues are evicted first when exceeded.
         */
        const val MAX_MERGED_PIXELS: Long = 4_194_304L

        private val BITMAP_SUBTITLE_MIME_TYPES = setOf(
            MimeTypes.APPLICATION_PGS,
            MimeTypes.APPLICATION_VOBSUB,
            MimeTypes.APPLICATION_DVBSUBS,
        )

        fun isBitmapSubtitleFormat(format: Format): Boolean {
            val mime = format.sampleMimeType ?: return false
            return BITMAP_SUBTITLE_MIME_TYPES.any { it.equals(mime, ignoreCase = true) }
        }

        internal fun estimateCueBitmapPixels(cue: Cue): Long {
            val bmp = cue.bitmap ?: return 0L
            val w = runCatching { bmp.width }.getOrDefault(0).toLong()
            val h = runCatching { bmp.height }.getOrDefault(0).toLong()
            if (w <= 0L || h <= 0L) return 0L
            return w * h
        }

        /**
         * Enforces bounded maximum cue count ([maxCues]) and total bitmap pixel budget
         * ([maxBitmapPixels]) across [cues], dropping oldest cues / oldest bitmap cues first
         * while preserving the newest cues in their original chronological order.
         */
        fun enforceCueMemoryBudget(
            cues: List<Cue>,
            maxCues: Int = MAX_MERGED_CUES,
            maxBitmapPixels: Long = MAX_MERGED_PIXELS,
            pixelCounter: (Cue) -> Long = ::estimateCueBitmapPixels,
        ): List<Cue> {
            if (cues.isEmpty()) return cues
            val safeMaxCues = maxCues.coerceAtLeast(1)
            val safeMaxPixels = maxBitmapPixels.coerceAtLeast(0L)

            val trimmed = if (cues.size > safeMaxCues) {
                ArrayList(cues.subList(cues.size - safeMaxCues, cues.size))
            } else {
                null
            }
            val working = trimmed ?: cues
            val pixelCounts = LongArray(working.size)
            var totalPixels = 0L
            for (i in working.indices) {
                val px = pixelCounter(working[i]).coerceAtLeast(0L)
                pixelCounts[i] = px
                totalPixels += px
            }
            if (totalPixels <= safeMaxPixels) {
                return working
            }

            val dropped = BooleanArray(working.size)
            for (i in working.indices) {
                if (totalPixels <= safeMaxPixels) break
                val px = pixelCounts[i]
                if (px > 0L) {
                    dropped[i] = true
                    totalPixels -= px
                }
            }
            val bounded = ArrayList<Cue>(working.size)
            for (i in working.indices) {
                if (!dropped[i]) {
                    bounded.add(working[i])
                }
            }
            return bounded
        }

        /**
         * Normalizes [emitted] for Media3's `MergingCuesResolver`:
         * - `MergingCuesResolver.addCues` throws `IllegalArgumentException` if `durationUs == C.TIME_UNSET`.
         *   Empty clear packets receive `0L`, and non-empty bitmap cue sets without an explicit
         *   duration receive [fallbackDurationUs] so they render and expire cleanly without crashing.
         * - Preserves `C.TIME_UNSET` `startTimeUs` when [fallbackStartTimeUs] is `C.TIME_UNSET` so
         *   Media3's `SubtitleTranscodingTrackOutput` substitutes the container PTS; otherwise clamps
         *   negative timestamps safely.
         * - Preserves every [Cue] carrying a [Cue.bitmap] or non-empty text within the bounded
         *   cue-count and bitmap-pixel memory budgets.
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
            val filteredCues = emitted.cues.filter { it.bitmap != null || !it.text.isNullOrEmpty() }
            val safeCues = enforceCueMemoryBudget(filteredCues)
            val durationUs = when {
                emitted.durationUs != C.TIME_UNSET && emitted.durationUs > 0L -> emitted.durationUs
                preserveUnsetDuration -> C.TIME_UNSET
                safeCues.isEmpty() -> 0L
                else -> safeFallbackDuration
            }
            return if (startUs == emitted.startTimeUs &&
                durationUs == emitted.durationUs &&
                safeCues.size == emitted.cues.size &&
                safeCues == emitted.cues
            ) {
                emitted
            } else {
                CuesWithTiming(safeCues, startUs, durationUs)
            }
        }

        fun clampBrightnessPercent(brightnessPercent: Int): Int =
            brightnessPercent.coerceIn(MIN_BRIGHTNESS_PERCENT, MAX_BRIGHTNESS_PERCENT)

        fun computeBrightnessScale(brightnessPercent: Int): Float =
            clampBrightnessPercent(brightnessPercent) / 100f
    }
}
