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

import static com.google.common.base.Preconditions.checkNotNull;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.util.ParsableByteArray;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.common.util.Util;
import androidx.media3.decoder.DecoderInputBuffer;
import androidx.media3.decoder.DecoderOutputBuffer;
import androidx.media3.decoder.SimpleDecoder;
import androidx.media3.decoder.SimpleDecoderOutputBuffer;
import java.nio.ByteBuffer;
import java.util.IdentityHashMap;
import java.util.List;

/** FFmpeg audio decoder. */
@UnstableApi
public class FfmpegAudioDecoder
    extends SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, FfmpegDecoderException> {

  /**
   * Initial 16-bit PCM output buffer size in bytes. Aligned to 65,280 bytes (divisible by 2, 4, 6,
   * 8, 12, 16, 24, and 32) so mono, stereo, 5.1, and 7.1 frames never split across buffer edges.
   */
  public static final int INITIAL_OUTPUT_BUFFER_SIZE_16BIT = 65280;

  /** Initial 32-bit float PCM output buffer size in bytes. */
  public static final int INITIAL_OUTPUT_BUFFER_SIZE_32BIT = INITIAL_OUTPUT_BUFFER_SIZE_16BIT * 2;

  private static final int AUDIO_DECODER_ERROR_INVALID_DATA = -1;
  private static final int AUDIO_DECODER_ERROR_OTHER = -2;

  // FLAC parsing constants
  private static final byte[] flacStreamMarker = {'f', 'L', 'a', 'C'};
  private static final int FLAC_METADATA_TYPE_STREAM_INFO = 0;
  private static final int FLAC_METADATA_BLOCK_HEADER_SIZE = 4;
  private static final int FLAC_STREAM_INFO_DATA_SIZE = 34;

  /** Immutable snapshot of the PCM output format decoded into a specific output buffer. */
  public static final class OutputPcmFormat {
    public final int channelCount;
    public final int sampleRate;
    public final @C.PcmEncoding int encoding;
    public final boolean formatChanged;

    public OutputPcmFormat(
        int channelCount,
        int sampleRate,
        @C.PcmEncoding int encoding,
        boolean formatChanged) {
      this.channelCount = channelCount;
      this.sampleRate = sampleRate;
      this.encoding = encoding;
      this.formatChanged = formatChanged;
    }
  }

  /** Output buffer carrying per-frame decoded PCM format metadata across the decoder queue. */
  protected static final class FfmpegOutputBuffer extends SimpleDecoderOutputBuffer {
    @Nullable volatile OutputPcmFormat decodedFormat;

    FfmpegOutputBuffer(DecoderOutputBuffer.Owner<SimpleDecoderOutputBuffer> owner) {
      super(owner);
    }

    @Override
    public void clear() {
      decodedFormat = null;
      super.clear();
    }
  }

  private final String codecName;
  @Nullable private final byte[] extraData;
  private final @C.PcmEncoding int encoding;
  private int outputBufferSize;

  private long nativeContext; // May be reassigned on resetting the codec.
  private volatile boolean hasOutputFormat;
  private volatile int channelCount;
  private volatile int sampleRate;
  private volatile int formatChangeCount;

  private final Object outputFormatLock = new Object();
  private final IdentityHashMap<ByteBuffer, OutputPcmFormat> outputBufferFormats =
      new IdentityHashMap<>();

  public FfmpegAudioDecoder(
      Format format,
      int numInputBuffers,
      int numOutputBuffers,
      int initialInputBufferSize,
      boolean outputFloat)
      throws FfmpegDecoderException {
    super(new DecoderInputBuffer[numInputBuffers], new SimpleDecoderOutputBuffer[numOutputBuffers]);
    try {
      if (!isNativeLibraryAvailable()) {
        throw new FfmpegDecoderException("Failed to load decoder native libraries.");
      }
      if (format.sampleMimeType == null) {
        throw new FfmpegDecoderException("Missing sample MIME type.");
      }
      String resolvedCodec = resolveNativeCodecName(format.sampleMimeType);
      if (resolvedCodec == null) {
        throw new FfmpegDecoderException("Unsupported MIME type: " + format.sampleMimeType);
      }
      codecName = resolvedCodec;
      extraData = getExtraData(format.sampleMimeType, format.initializationData);
      encoding = outputFloat ? C.ENCODING_PCM_FLOAT : C.ENCODING_PCM_16BIT;
      outputBufferSize =
          outputFloat ? INITIAL_OUTPUT_BUFFER_SIZE_32BIT : INITIAL_OUTPUT_BUFFER_SIZE_16BIT;
      nativeContext =
          initializeNativeContext(
              codecName, extraData, outputFloat, format.sampleRate, format.channelCount);
      if (nativeContext == 0) {
        throw new FfmpegDecoderException("Initialization failed.");
      }
      configureInitialInputBufferSize(initialInputBufferSize);
    } catch (Throwable t) {
      try {
        super.release();
      } finally {
        if (nativeContext != 0) {
          releaseNativeContext(nativeContext);
          nativeContext = 0;
        }
      }
      throw t;
    }
  }

  @Override
  public String getName() {
    return "ffmpeg" + FfmpegLibrary.getVersion() + "-" + codecName;
  }

  @Override
  protected DecoderInputBuffer createInputBuffer() {
    return new DecoderInputBuffer(
        DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_DIRECT,
        FfmpegLibrary.getInputBufferPaddingSize());
  }

  @Override
  protected SimpleDecoderOutputBuffer createOutputBuffer() {
    return new FfmpegOutputBuffer(this::releaseOutputBuffer);
  }

  @Override
  protected void releaseOutputBuffer(SimpleDecoderOutputBuffer outputBuffer) {
    ByteBuffer data = outputBuffer.data;
    if (data != null) {
      synchronized (outputFormatLock) {
        outputBufferFormats.remove(data);
      }
    }
    if (outputBuffer instanceof FfmpegOutputBuffer) {
      ((FfmpegOutputBuffer) outputBuffer).decodedFormat = null;
    }
    super.releaseOutputBuffer(outputBuffer);
  }

  @Override
  protected FfmpegDecoderException createUnexpectedDecodeException(Throwable error) {
    return new FfmpegDecoderException("Unexpected decode error", error);
  }

  /**
   * Returns a zero-positioned view over the remaining bytes of {@code inputData} so native JNI
   * reads via {@code GetDirectBufferAddress} never consume stale bytes before {@code position()}.
   */
  public static ByteBuffer normalizeInputBuffer(ByteBuffer inputData) {
    return inputData.position() == 0 ? inputData : inputData.slice();
  }

  @Override
  @Nullable
  protected FfmpegDecoderException decode(
      DecoderInputBuffer inputBuffer, SimpleDecoderOutputBuffer outputBuffer, boolean reset) {
    if (reset) {
      hasOutputFormat = false;
      clearOutputBufferFormats();
      nativeContext = resetNativeContext(nativeContext, extraData);
      if (nativeContext == 0) {
        return new FfmpegDecoderException("Error resetting (see logcat).");
      }
    }
    ByteBuffer rawInputData = Util.castNonNull(inputBuffer.data);
    ByteBuffer inputData = normalizeInputBuffer(rawInputData);
    int inputSize = inputData.remaining();
    ByteBuffer outputData = outputBuffer.init(inputBuffer.timeUs, outputBufferSize);
    int result =
        decodeNative(
            nativeContext, inputData, inputSize, outputBuffer, outputData, outputBufferSize);
    if (result == AUDIO_DECODER_ERROR_OTHER) {
      return new FfmpegDecoderException("Error decoding (see logcat).");
    } else if (result == AUDIO_DECODER_ERROR_INVALID_DATA) {
      // Treat invalid data errors as non-fatal to match the behavior of MediaCodec. No output will
      // be produced for this buffer, so mark it as skipped to ensure that the audio sink's
      // position is reset when more audio is produced.
      outputBuffer.shouldBeSkipped = true;
      return null;
    } else if (result == 0) {
      // There's no need to output empty buffers.
      outputBuffer.shouldBeSkipped = true;
      return null;
    } else if (result < 0) {
      return new FfmpegDecoderException("Error decoding (code " + result + ").");
    }

    int decodedChannelCount = getNativeChannelCount(nativeContext);
    int decodedSampleRate = getNativeSampleRate(nativeContext);
    if (decodedSampleRate == 0
        && "alac".equals(codecName)
        && extraData != null
        && extraData.length >= 4) {
      // ALAC decoder did not set the sample rate in earlier versions of FFmpeg. See
      // https://trac.ffmpeg.org/ticket/6096.
      ParsableByteArray parsableExtraData = new ParsableByteArray(extraData);
      parsableExtraData.setPosition(extraData.length - 4);
      decodedSampleRate = parsableExtraData.readUnsignedIntToInt();
    }

    boolean formatChanged = false;
    if (!hasOutputFormat) {
      channelCount = decodedChannelCount;
      sampleRate = decodedSampleRate;
      hasOutputFormat = true;
    } else {
      int effectiveChannelCount = decodedChannelCount > 0 ? decodedChannelCount : channelCount;
      int effectiveSampleRate = decodedSampleRate > 0 ? decodedSampleRate : sampleRate;
      if (effectiveChannelCount != channelCount || effectiveSampleRate != sampleRate) {
        channelCount = effectiveChannelCount;
        sampleRate = effectiveSampleRate;
        formatChangeCount++;
        formatChanged = true;
      }
    }

    // Get a new reference to the output ByteBuffer in case the native decode method reallocated the
    // buffer to grow its size.
    outputData = checkNotNull(outputBuffer.data);
    outputData.position(0);
    outputData.limit(result);
    recordOutputBufferFormat(
        outputBuffer,
        outputData,
        new OutputPcmFormat(channelCount, sampleRate, encoding, formatChanged));
    return null;
  }

  private void recordOutputBufferFormat(
      SimpleDecoderOutputBuffer outputBuffer, ByteBuffer outputData, OutputPcmFormat pcmFormat) {
    if (outputBuffer instanceof FfmpegOutputBuffer) {
      ((FfmpegOutputBuffer) outputBuffer).decodedFormat = pcmFormat;
    }
    synchronized (outputFormatLock) {
      outputBufferFormats.put(outputData, pcmFormat);
    }
  }

  private void clearOutputBufferFormats() {
    synchronized (outputFormatLock) {
      outputBufferFormats.clear();
    }
  }

  /**
   * Returns the decoded PCM format associated with {@code outputData}, or {@code null} if unknown.
   */
  @Nullable
  public OutputPcmFormat getOutputFormatForBuffer(@Nullable ByteBuffer outputData) {
    if (outputData == null) {
      return null;
    }
    synchronized (outputFormatLock) {
      return outputBufferFormats.get(outputData);
    }
  }

  // Called from native code
  @SuppressWarnings("unused")
  private ByteBuffer growOutputBuffer(SimpleDecoderOutputBuffer outputBuffer, int requiredSize) {
    // Use it for new buffer so that hopefully we won't need to reallocate again
    outputBufferSize = requiredSize;
    return outputBuffer.grow(requiredSize);
  }

  @Override
  public void release() {
    try {
      super.release();
    } finally {
      clearOutputBufferFormats();
      if (nativeContext != 0) {
        releaseNativeContext(nativeContext);
        nativeContext = 0;
      }
    }
  }

  protected boolean isNativeLibraryAvailable() {
    return FfmpegLibrary.isAvailable();
  }

  @Nullable
  protected String resolveNativeCodecName(String mimeType) {
    return FfmpegLibrary.getCodecName(mimeType);
  }

  protected long initializeNativeContext(
      String codecName,
      @Nullable byte[] extraData,
      boolean outputFloat,
      int sampleRate,
      int channelCount) {
    return ffmpegInitialize(codecName, extraData, outputFloat, sampleRate, channelCount);
  }

  protected long resetNativeContext(long context, @Nullable byte[] extraData) {
    return ffmpegReset(context, extraData);
  }

  protected int decodeNative(
      long context,
      ByteBuffer inputData,
      int inputSize,
      SimpleDecoderOutputBuffer decoderOutputBuffer,
      ByteBuffer outputData,
      int outputSize) {
    return ffmpegDecode(
        context, inputData, inputSize, decoderOutputBuffer, outputData, outputSize);
  }

  protected int getNativeChannelCount(long context) {
    return ffmpegGetChannelCount(context);
  }

  protected int getNativeSampleRate(long context) {
    return ffmpegGetSampleRate(context);
  }

  protected void releaseNativeContext(long context) {
    ffmpegRelease(context);
  }

  protected void configureInitialInputBufferSize(int initialInputBufferSize) {
    setInitialInputBufferSize(initialInputBufferSize);
  }

  /** Returns whether at least one frame has established an output format since init/reset. */
  public boolean hasOutputFormat() {
    return hasOutputFormat;
  }

  /** Returns the count of mid-stream output channel/sample-rate switches observed by this decoder. */
  public int getFormatChangeCount() {
    return formatChangeCount;
  }

  /** Returns the current output buffer allocation size in bytes. */
  public int getOutputBufferSize() {
    return outputBufferSize;
  }

  /** Returns the channel count of output audio. */
  public int getChannelCount() {
    return channelCount;
  }

  /** Returns the sample rate of output audio. */
  public int getSampleRate() {
    return sampleRate;
  }

  /** Returns the encoding of output audio. */
  public @C.PcmEncoding int getEncoding() {
    return encoding;
  }

  /**
   * Returns FFmpeg-compatible codec-specific initialization data ("extra data"), or {@code null} if
   * not required.
   */
  @Nullable
  private static byte[] getExtraData(String mimeType, List<byte[]> initializationData)
      throws FfmpegDecoderException {
    switch (mimeType) {
      case MimeTypes.AUDIO_AAC:
      case MimeTypes.AUDIO_OPUS:
      case "audio/x-ms-wma":
      case "audio/x-ms-wmapro":
      case "audio/x-ms-wmalossless":
      case "audio/ape":
      case "audio/x-ape":
      case "audio/x-monkeys-audio":
        return (initializationData == null || initializationData.isEmpty())
            ? null
            : initializationData.get(0);
      case MimeTypes.AUDIO_ALAC:
        return getAlacExtraData(initializationData);
      case MimeTypes.AUDIO_VORBIS:
        return getVorbisExtraData(initializationData);
      case MimeTypes.AUDIO_FLAC:
        return getFlacExtraData(initializationData);
      default:
        // Other codecs do not require extra data.
        return null;
    }
  }

  private static byte[] getAlacExtraData(List<byte[]> initializationData)
      throws FfmpegDecoderException {
    if (initializationData == null || initializationData.isEmpty()) {
      throw new FfmpegDecoderException("Invalid ALAC initialization data");
    }
    // FFmpeg's ALAC decoder expects an ALAC atom, which contains the ALAC "magic cookie", as extra
    // data. initializationData[0] contains only the magic cookie, and so we need to package it into
    // an ALAC atom. See:
    // https://ffmpeg.org/doxygen/0.6/alac_8c.html
    // https://github.com/macosforge/alac/blob/master/ALACMagicCookieDescription.txt
    byte[] magicCookie = initializationData.get(0);
    int alacAtomLength = 12 + magicCookie.length;
    ByteBuffer alacAtom = ByteBuffer.allocate(alacAtomLength);
    alacAtom.putInt(alacAtomLength);
    alacAtom.putInt(0x616c6163); // type=alac
    alacAtom.putInt(0); // version=0, flags=0
    alacAtom.put(magicCookie, /* offset= */ 0, magicCookie.length);
    return alacAtom.array();
  }

  private static byte[] getVorbisExtraData(List<byte[]> initializationData)
      throws FfmpegDecoderException {
    if (initializationData == null || initializationData.size() < 2) {
      throw new FfmpegDecoderException("Invalid Vorbis initialization data");
    }
    byte[] header0 = initializationData.get(0);
    byte[] header1 = initializationData.get(1);
    byte[] extraData = new byte[header0.length + header1.length + 6];
    extraData[0] = (byte) (header0.length >> 8);
    extraData[1] = (byte) (header0.length & 0xFF);
    System.arraycopy(header0, 0, extraData, 2, header0.length);
    extraData[header0.length + 2] = 0;
    extraData[header0.length + 3] = 0;
    extraData[header0.length + 4] = (byte) (header1.length >> 8);
    extraData[header0.length + 5] = (byte) (header1.length & 0xFF);
    System.arraycopy(header1, 0, extraData, header0.length + 6, header1.length);
    return extraData;
  }

  @Nullable
  private static byte[] getFlacExtraData(List<byte[]> initializationData) {
    if (initializationData == null) {
      return null;
    }
    for (int i = 0; i < initializationData.size(); i++) {
      byte[] data = initializationData.get(i);
      if (data == null) {
        continue;
      }
      byte[] out = extractFlacStreamInfo(data);
      if (out != null) {
        return out;
      }
    }
    return null;
  }

  @Nullable
  private static byte[] extractFlacStreamInfo(byte[] data) {
    int offset = 0;
    if (arrayStartsWith(data, flacStreamMarker)) {
      offset = flacStreamMarker.length;
    }

    if (data.length - offset == FLAC_STREAM_INFO_DATA_SIZE) {
      byte[] streamInfo = new byte[FLAC_STREAM_INFO_DATA_SIZE];
      System.arraycopy(data, offset, streamInfo, 0, FLAC_STREAM_INFO_DATA_SIZE);
      return streamInfo;
    }

    if (data.length >= offset + FLAC_METADATA_BLOCK_HEADER_SIZE) {
      int type = data[offset] & 0x7F;
      int length =
          ((data[offset + 1] & 0xFF) << 16)
              | ((data[offset + 2] & 0xFF) << 8)
              | (data[offset + 3] & 0xFF);

      if (type == FLAC_METADATA_TYPE_STREAM_INFO
          && length == FLAC_STREAM_INFO_DATA_SIZE
          && data.length >= offset + FLAC_METADATA_BLOCK_HEADER_SIZE + FLAC_STREAM_INFO_DATA_SIZE) {
        byte[] streamInfo = new byte[FLAC_STREAM_INFO_DATA_SIZE];
        System.arraycopy(
            data,
            offset + FLAC_METADATA_BLOCK_HEADER_SIZE,
            streamInfo,
            0,
            FLAC_STREAM_INFO_DATA_SIZE);
        return streamInfo;
      }
    }

    return null;
  }

  private static boolean arrayStartsWith(byte[] data, byte[] prefix) {
    if (data.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (data[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  private native long ffmpegInitialize(
      String codecName,
      @Nullable byte[] extraData,
      boolean outputFloat,
      int rawSampleRate,
      int rawChannelCount);

  private native int ffmpegDecode(
      long context,
      ByteBuffer inputData,
      int inputSize,
      SimpleDecoderOutputBuffer decoderOutputBuffer,
      ByteBuffer outputData,
      int outputSize);

  private native int ffmpegGetChannelCount(long context);

  private native int ffmpegGetSampleRate(long context);

  private native long ffmpegReset(long context, @Nullable byte[] extraData);

  private native void ffmpegRelease(long context);
}
