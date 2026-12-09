package com.dialbird.app

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dialbird.app.player.IptvPlayerPool
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class RendererRecoveryDeviceTest {
    @Test
    fun dolbyRendererFailuresKeepTheirTrackTypeForRecovery() {
        fun failure(mime: String?, message: String): PlaybackException =
            ExoPlaybackException.createForRenderer(
                IllegalStateException(message), "MediaCodecRenderer", 0,
                mime?.let { Format.Builder().setSampleMimeType(it).build() },
                C.FORMAT_HANDLED, false, PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            )

        assertFalse(IptvPlayerPool.isAudioDecoderError(failure(MimeTypes.VIDEO_DOLBY_VISION, "Dolby decoder")))
        assertFalse(IptvPlayerPool.isAudioDecoderError(failure(null, "Decoder init failed: video/dolby-vision")))
        assertTrue(IptvPlayerPool.isAudioDecoderError(failure(MimeTypes.AUDIO_E_AC3_JOC, "Dolby decoder")))
    }
}
