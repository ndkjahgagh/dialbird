/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package androidx.media3.decoder.ffmpeg;

import static androidx.media3.exoplayer.audio.AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY;
import static androidx.media3.exoplayer.audio.AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING;
import static androidx.media3.exoplayer.audio.AudioSink.SINK_FORMAT_UNSUPPORTED;
import static com.google.common.base.Preconditions.checkNotNull;

import android.content.Context;
import android.os.Handler;
import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.TraceUtil;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.decoder.CryptoConfig;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.AudioSink.SinkFormatSupport;
import androidx.media3.exoplayer.audio.DecoderAudioRenderer;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.audio.ForwardingAudioSink;
import java.nio.ByteBuffer;

/** Decodes and renders audio using FFmpeg. */
@UnstableApi
public class FfmpegAudioRenderer extends DecoderAudioRenderer<FfmpegAudioDecoder> {

  private static final String TAG = "FfmpegAudioRenderer";

  /** The number of input and output buffers. */
  private static final int NUM_BUFFERS = 16;

  /** The default input buffer size. */
  private static final int DEFAULT_INPUT_BUFFER_SIZE = 960 * 6;

  private final FormatTrackingAudioSink formatTrackingSink;

  /**
   * @deprecated Use {@link #FfmpegAudioRenderer(Context)} instead.
   */
  @SuppressWarnings("deprecation") // Calling deprecated constructor.
  @Deprecated
  public FfmpegAudioRenderer() {
    this(/* eventHandler= */ null, /* eventListener= */ null);
  }

  /**
   * Creates a new instance.
   *
   * @param context A context.
   */
  public FfmpegAudioRenderer(Context context) {
    this(context, /* eventHandler= */ null, /* eventListener= */ null);
  }

  /**
   * Creates a new instance.
   *
   * @param eventHandler A handler to use when delivering events to {@code eventListener}. May be
   *     null if delivery of events is not required.
   * @param eventListener A listener of events. May be null if delivery of events is not required.
   * @param audioProcessors Optional {@link AudioProcessor}s that will process audio before output.
   * @deprecated Use {@link #FfmpegAudioRenderer(Context, Handler, AudioRendererEventListener,
   *     AudioProcessor...)} instead.
   */
  @SuppressWarnings("deprecation") // Calling deprecated constructor.
  @Deprecated
  public FfmpegAudioRenderer(
      @Nullable Handler eventHandler,
      @Nullable AudioRendererEventListener eventListener,
      AudioProcessor... audioProcessors) {
    this(
        eventHandler,
        eventListener,
        new DefaultAudioSink.Builder().setAudioProcessors(audioProcessors).build());
  }

  /**
   * Creates a new instance.
   *
   * @param context A context.
   * @param eventHandler A handler to use when delivering events to {@code eventListener}. May be
   *     null if delivery of events is not required.
   * @param eventListener A listener of events. May be null if delivery of events is not required.
   * @param audioProcessors Optional {@link AudioProcessor}s that will process audio before output.
   */
  public FfmpegAudioRenderer(
      Context context,
      @Nullable Handler eventHandler,
      @Nullable AudioRendererEventListener eventListener,
      AudioProcessor... audioProcessors) {
    this(
        eventHandler,
        eventListener,
        new DefaultAudioSink.Builder(context).setAudioProcessors(audioProcessors).build());
  }

  /**
   * Creates a new instance.
   *
   * @param eventHandler A handler to use when delivering events to {@code eventListener}. May be
   *     null if delivery of events is not required.
   * @param eventListener A listener of events. May be null if delivery of events is not required.
   * @param audioSink The sink to which audio will be output.
   */
  public FfmpegAudioRenderer(
      @Nullable Handler eventHandler,
      @Nullable AudioRendererEventListener eventListener,
      AudioSink audioSink) {
    this(eventHandler, eventListener, new FormatTrackingAudioSink(checkNotNull(audioSink)));
  }

  private FfmpegAudioRenderer(
      @Nullable Handler eventHandler,
      @Nullable AudioRendererEventListener eventListener,
      FormatTrackingAudioSink formatTrackingSink) {
    super(eventHandler, eventListener, formatTrackingSink);
    this.formatTrackingSink = formatTrackingSink;
  }

  @Override
  public String getName() {
    return TAG;
  }

  @Override
  protected @C.FormatSupport int supportsFormatInternal(Format format) {
    String mimeType = format.sampleMimeType;
    if (mimeType == null || !isLibraryAvailable() || !MimeTypes.isAudio(mimeType)) {
      return C.FORMAT_UNSUPPORTED_TYPE;
    } else if (!librarySupportsFormat(mimeType)
        || (!sinkSupportsFormat(format, C.ENCODING_PCM_16BIT)
            && !sinkSupportsFormat(format, C.ENCODING_PCM_FLOAT))) {
      return C.FORMAT_UNSUPPORTED_SUBTYPE;
    } else if (format.cryptoType != C.CRYPTO_TYPE_NONE || format.drmInitData != null) {
      return C.FORMAT_UNSUPPORTED_DRM;
    } else {
      return C.FORMAT_HANDLED;
    }
  }

  protected boolean isLibraryAvailable() {
    return FfmpegLibrary.isAvailable();
  }

  protected boolean librarySupportsFormat(String mimeType) {
    return FfmpegLibrary.supportsFormat(mimeType);
  }

  @Override
  public @AdaptiveSupport int supportsMixedMimeTypeAdaptation() {
    return ADAPTIVE_NOT_SEAMLESS;
  }

  @Override
  protected FfmpegAudioDecoder createDecoder(Format format, @Nullable CryptoConfig cryptoConfig)
      throws FfmpegDecoderException {
    TraceUtil.beginSection("createFfmpegAudioDecoder");
    try {
      int initialInputBufferSize =
          format.maxInputSize != Format.NO_VALUE ? format.maxInputSize : DEFAULT_INPUT_BUFFER_SIZE;
      FfmpegAudioDecoder decoder =
          new FfmpegAudioDecoder(
              format, NUM_BUFFERS, NUM_BUFFERS, initialInputBufferSize, shouldOutputFloat(format));
      formatTrackingSink.setActiveDecoder(decoder);
      return decoder;
    } finally {
      TraceUtil.endSection();
    }
  }

  @Override
  protected Format getOutputFormat(FfmpegAudioDecoder decoder) {
    checkNotNull(decoder);
    formatTrackingSink.setActiveDecoder(decoder);
    return new Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setChannelCount(decoder.getChannelCount())
        .setSampleRate(decoder.getSampleRate())
        .setPcmEncoding(decoder.getEncoding())
        .build();
  }

  @Override
  protected void onDisabled() {
    formatTrackingSink.setActiveDecoder(null);
    super.onDisabled();
  }

  /**
   * Returns the internal format-tracking {@link AudioSink} wrapper so tests can verify mid-stream
   * PCM channel-count and sample-rate reconfiguration cleanly.
   */
  protected AudioSink getFormatTrackingAudioSink() {
    return formatTrackingSink;
  }

  /**
   * Binds an active {@link FfmpegAudioDecoder} to the format-tracking sink (primarily for tests
   * exercising mid-stream reconfiguration without starting a full ExoPlayer render loop).
   */
  protected void bindDecoderForFormatTracking(@Nullable FfmpegAudioDecoder decoder) {
    formatTrackingSink.setActiveDecoder(decoder);
  }

  /**
   * Returns whether the renderer's {@link AudioSink} supports the PCM format that will be output
   * from the decoder for the given input format and requested output encoding.
   */
  private boolean sinkSupportsFormat(Format inputFormat, @C.PcmEncoding int pcmEncoding) {
    return sinkSupportsFormat(
        Util.getPcmFormat(pcmEncoding, inputFormat.channelCount, inputFormat.sampleRate));
  }

  private boolean shouldOutputFloat(Format inputFormat) {
    if (!sinkSupportsFormat(inputFormat, C.ENCODING_PCM_16BIT)) {
      // We have no choice because the sink doesn't support 16-bit integer PCM.
      return true;
    }

    @SinkFormatSupport
    int formatSupport =
        getSinkFormatSupport(
            Util.getPcmFormat(
                C.ENCODING_PCM_FLOAT, inputFormat.channelCount, inputFormat.sampleRate));
    switch (formatSupport) {
      case SINK_FORMAT_SUPPORTED_DIRECTLY:
        // AC-3 is always 16-bit, so there's no point using floating point. Assume that it's worth
        // using for all other formats.
        return !MimeTypes.AUDIO_AC3.equals(inputFormat.sampleMimeType);
      case SINK_FORMAT_UNSUPPORTED:
      case SINK_FORMAT_SUPPORTED_WITH_TRANSCODING:
      default:
        // Always prefer 16-bit PCM if the sink does not provide direct support for floating point.
        return false;
    }
  }

  /**
   * Detects mid-stream decoded PCM channel-count or sample-rate changes (e.g., live AC-3 2.0 <->
   * 5.1 commercial breaks) per decoded output buffer and seamlessly reconfigures the underlying
   * {@link AudioSink} before writing the switched PCM frame.
   */
  private static final class FormatTrackingAudioSink extends ForwardingAudioSink {
    @Nullable private volatile FfmpegAudioDecoder activeDecoder;
    @Nullable private Format lastConfiguredFormat;
    @Nullable private AudioSink.AudioSinkConfig lastAudioSinkConfig;

    FormatTrackingAudioSink(AudioSink delegate) {
      super(delegate);
    }

    void setActiveDecoder(@Nullable FfmpegAudioDecoder decoder) {
      this.activeDecoder = decoder;
    }

    @Override
    public void configure(AudioSink.AudioSinkConfig config) throws ConfigurationException {
      super.configure(config);
      lastConfiguredFormat = config.format;
      lastAudioSinkConfig = config;
    }

    @Override
    public boolean handleBuffer(
        ByteBuffer buffer, long presentationTimeUs, int encodedAccessUnitCount)
        throws InitializationException, WriteException {
      FfmpegAudioDecoder decoder = activeDecoder;
      Format configured = lastConfiguredFormat;
      if (decoder != null && configured != null) {
        FfmpegAudioDecoder.OutputPcmFormat frameFormat = decoder.getOutputFormatForBuffer(buffer);
        if (frameFormat != null && needsReconfigure(configured, frameFormat)) {
          Format updatedFormat =
              configured
                  .buildUpon()
                  .setChannelCount(frameFormat.channelCount)
                  .setSampleRate(frameFormat.sampleRate)
                  .setPcmEncoding(frameFormat.encoding)
                  .build();
          try {
            AudioSink.AudioSinkConfig priorConfig = lastAudioSinkConfig;
            AudioSink.AudioSinkConfig.Builder configBuilder =
                new AudioSink.AudioSinkConfig.Builder(updatedFormat);
            if (priorConfig != null) {
              if (priorConfig.timeline != null) {
                configBuilder.setTimeline(priorConfig.timeline);
              }
              if (priorConfig.mediaPeriodId != null) {
                configBuilder.setMediaPeriodId(priorConfig.mediaPeriodId);
              }
            }
            AudioSink.AudioSinkConfig updatedConfig = configBuilder.build();
            super.configure(updatedConfig);
            lastAudioSinkConfig = updatedConfig;
            lastConfiguredFormat = updatedFormat;
          } catch (ConfigurationException e) {
            throw new InitializationException(
                "Failed to reconfigure AudioSink for mid-stream PCM format change",
                /* audioTrackState= */ 0,
                updatedFormat,
                /* isRecoverable= */ false,
                e);
          }
        }
      }
      return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount);
    }

    @Override
    public void reset() {
      lastConfiguredFormat = null;
      lastAudioSinkConfig = null;
      super.reset();
    }

    private static boolean needsReconfigure(
        Format configured, FfmpegAudioDecoder.OutputPcmFormat frameFormat) {
      if (frameFormat.channelCount <= 0 || frameFormat.sampleRate <= 0) {
        return false;
      }
      return configured.channelCount != frameFormat.channelCount
          || configured.sampleRate != frameFormat.sampleRate
          || configured.pcmEncoding != frameFormat.encoding;
    }
  }
}
