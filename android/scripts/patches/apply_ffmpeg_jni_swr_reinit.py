#!/usr/bin/env python3
"""
H22: Patches upstream Media3 1.11.1 ffmpeg_jni.cc so libswresample's SwrContext is
re-initialized whenever a decoded audio frame changes channel layout, sample rate,
or sample format mid-stream (e.g., AC-3 2.0 <-> 5.1 ad breaks in MKV/MP4/fMP4 or
DVB MP2 mono <-> stereo), preventing SIGSEGV / garbled PCM output.

Also preserves outputBuffer + outSize offset when growBuffer reallocates on a
multi-frame packet, and frees the cached SwrState cleanly on reset/release.
"""

import hashlib
import pathlib
import sys

EXPECTED_UPSTREAM_SHA256 = "68e6919f91cf810a86ee44ca8d045e60df2e45b31a75ed2985b8100043e4ad4b"

OLD_RESET = """  avcodec_flush_buffers(context);
  return (jlong)context;"""

NEW_RESET = """  freeCachedSwr(context);
  avcodec_flush_buffers(context);
  return (jlong)context;"""

OLD_RELEASE_DECL = """void releaseContext(AVCodecContext* context);"""

NEW_RELEASE_DECL = """struct CachedSwrState {
  SwrContext* swr;
  AVChannelLayout in_layout;
  int in_rate;
  AVSampleFormat in_fmt;
};

static void freeCachedSwr(AVCodecContext* context) {
  if (!context || !context->opaque) {
    return;
  }
  CachedSwrState* state = static_cast<CachedSwrState*>(context->opaque);
  if (state->swr) {
    swr_free(&state->swr);
  }
  av_channel_layout_uninit(&state->in_layout);
  free(state);
  context->opaque = NULL;
}

void releaseContext(AVCodecContext* context);"""

OLD_DECODE_BLOCK = """    // Resample output.
    AVSampleFormat sampleFormat = context->sample_fmt;
    int channelCount = context->ch_layout.nb_channels;
    int sampleRate = context->sample_rate;
    int sampleCount = frame->nb_samples;
    int dataSize = av_samples_get_buffer_size(NULL, channelCount, sampleCount,
                                              sampleFormat, 1);
    SwrContext* resampleContext = static_cast<SwrContext*>(context->opaque);
    if (!resampleContext) {
      result =
          swr_alloc_set_opts2(&resampleContext,             // ps
                              &context->ch_layout,          // out_ch_layout
                              context->request_sample_fmt,  // out_sample_fmt
                              sampleRate,                   // out_sample_rate
                              &context->ch_layout,          // in_ch_layout
                              sampleFormat,                 // in_sample_fmt
                              sampleRate,                   // in_sample_rate
                              0,                            // log_offset
                              NULL                          // log_ctx
          );
      if (result < 0) {
        logError("swr_alloc_set_opts2", result);
        av_frame_free(&frame);
        return transformError(result);
      }
      result = swr_init(resampleContext);
      if (result < 0) {
        logError("swr_init", result);
        av_frame_free(&frame);
        return transformError(result);
      }
      context->opaque = resampleContext;
    }

    int outSampleSize = av_get_bytes_per_sample(context->request_sample_fmt);
    int outSamples = swr_get_out_samples(resampleContext, sampleCount);
    int bufferOutSize = outSampleSize * channelCount * outSamples;
    if (outSize + bufferOutSize > outputSize) {
      LOGD(
          "Output buffer size (%d) too small for output data (%d), "
          "reallocating buffer.",
          outputSize, outSize + bufferOutSize);
      outputSize = outSize + bufferOutSize;
      outputBuffer = growBuffer(outputSize);
      if (!outputBuffer) {
        LOGE("Failed to reallocate output buffer.");
        av_frame_free(&frame);
        return AUDIO_DECODER_ERROR_OTHER;
      }
    }"""

NEW_DECODE_BLOCK = """    // Resample output (H22: re-init SwrContext whenever frame layout, rate, or format changes).
    const AVChannelLayout* frameLayout =
        (frame->ch_layout.nb_channels > 0) ? &frame->ch_layout : &context->ch_layout;
    AVSampleFormat sampleFormat =
        (frame->format != AV_SAMPLE_FMT_NONE)
            ? static_cast<AVSampleFormat>(frame->format)
            : context->sample_fmt;
    int channelCount = frameLayout->nb_channels;
    int sampleRate = frame->sample_rate > 0 ? frame->sample_rate : context->sample_rate;
    int sampleCount = frame->nb_samples;
    CachedSwrState* swrState = static_cast<CachedSwrState*>(context->opaque);
    bool needsSwrInit = !swrState || !swrState->swr ||
        av_channel_layout_compare(frameLayout, &swrState->in_layout) != 0 ||
        sampleRate != swrState->in_rate ||
        sampleFormat != swrState->in_fmt;
    if (needsSwrInit) {
      freeCachedSwr(context);
      SwrContext* newSwr = NULL;
      result =
          swr_alloc_set_opts2(&newSwr,                      // ps
                              frameLayout,                  // out_ch_layout
                              context->request_sample_fmt,  // out_sample_fmt
                              sampleRate,                   // out_sample_rate
                              frameLayout,                  // in_ch_layout
                              sampleFormat,                 // in_sample_fmt
                              sampleRate,                   // in_sample_rate
                              0,                            // log_offset
                              NULL                          // log_ctx
          );
      if (result < 0) {
        logError("swr_alloc_set_opts2", result);
        av_frame_free(&frame);
        return transformError(result);
      }
      result = swr_init(newSwr);
      if (result < 0) {
        swr_free(&newSwr);
        logError("swr_init", result);
        av_frame_free(&frame);
        return transformError(result);
      }
      swrState = static_cast<CachedSwrState*>(calloc(1, sizeof(CachedSwrState)));
      if (!swrState) {
        swr_free(&newSwr);
        av_frame_free(&frame);
        return AUDIO_DECODER_ERROR_OTHER;
      }
      swrState->swr = newSwr;
      result = av_channel_layout_copy(&swrState->in_layout, frameLayout);
      if (result < 0) {
        swr_free(&swrState->swr);
        free(swrState);
        logError("av_channel_layout_copy", result);
        av_frame_free(&frame);
        return transformError(result);
      }
      swrState->in_rate = sampleRate;
      swrState->in_fmt = sampleFormat;
      context->opaque = swrState;
    }
    SwrContext* resampleContext = swrState->swr;

    int outSampleSize = av_get_bytes_per_sample(context->request_sample_fmt);
    int outSamples = swr_get_out_samples(resampleContext, sampleCount);
    int bufferOutSize = outSampleSize * channelCount * outSamples;
    if (outSize + bufferOutSize > outputSize) {
      LOGD(
          "Output buffer size (%d) too small for output data (%d), "
          "reallocating buffer.",
          outputSize, outSize + bufferOutSize);
      outputSize = outSize + bufferOutSize;
      uint8_t* grownBuffer = growBuffer(outputSize);
      if (!grownBuffer) {
        LOGE("Failed to reallocate output buffer.");
        av_frame_free(&frame);
        return AUDIO_DECODER_ERROR_OTHER;
      }
      outputBuffer = grownBuffer + outSize;
    }"""

OLD_RELEASE_BODY = """void releaseContext(AVCodecContext* context) {
  if (!context) {
    return;
  }
  SwrContext* swrContext;
  if ((swrContext = (SwrContext*)context->opaque)) {
    swr_free(&swrContext);
    context->opaque = NULL;
  }
  avcodec_free_context(&context);
}"""

NEW_RELEASE_BODY = """void releaseContext(AVCodecContext* context) {
  if (!context) {
    return;
  }
  freeCachedSwr(context);
  avcodec_free_context(&context);
}"""


def patch_file(path: pathlib.Path, allow_unpinned: bool = False) -> str:
    raw = path.read_bytes()
    actual_sha = hashlib.sha256(raw).hexdigest().lower()
    if not allow_unpinned and actual_sha != EXPECTED_UPSTREAM_SHA256:
        raise SystemExit(
            f"Upstream ffmpeg_jni.cc SHA-256 mismatch: expected {EXPECTED_UPSTREAM_SHA256}, got {actual_sha}"
        )
    text = raw.decode("utf-8").replace("\r\n", "\n")
    for name, old, new in [
        ("releaseContext decl", OLD_RELEASE_DECL, NEW_RELEASE_DECL),
        ("ffmpegReset", OLD_RESET, NEW_RESET),
        ("decodePacket SwrContext", OLD_DECODE_BLOCK, NEW_DECODE_BLOCK),
        ("releaseContext body", OLD_RELEASE_BODY, NEW_RELEASE_BODY),
    ]:
        count = text.count(old)
        if count != 1:
            raise SystemExit(f"Patch anchor '{name}' matched {count} times (expected 1)")
        text = text.replace(old, new, 1)
    out_bytes = text.encode("utf-8")
    path.write_bytes(out_bytes)
    return hashlib.sha256(out_bytes).hexdigest().lower()


def main() -> int:
    if len(sys.argv) < 2:
        print("Usage: apply_ffmpeg_jni_swr_reinit.py <path/to/ffmpeg_jni.cc> [--allow-unpinned]", file=sys.stderr)
        return 2
    target = pathlib.Path(sys.argv[1])
    allow_unpinned = "--allow-unpinned" in sys.argv[2:]
    patched_sha = patch_file(target, allow_unpinned=allow_unpinned)
    print(patched_sha)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
