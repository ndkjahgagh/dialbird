package com.dialbird.app.player;

import com.dialbird.app.data.playback.OriginBoundPlaybackProxy;
import okhttp3.OkHttpClient;

/** Supplies a fake upstream in JVM tests without exposing a configurable constructor to app Kotlin. */
final class MpvProxyFixture {
    private MpvProxyFixture() {}

    static OriginBoundPlaybackProxy withUpstream(OkHttpClient upstream) {
        return new OriginBoundPlaybackProxy(upstream, 8, 5000, null);
    }
}
