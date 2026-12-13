package com.dialbird.app.vm

import com.dialbird.app.player.PlaybackErrorCode
import com.dialbird.app.player.api.SlotErrorEvent

/** Null status is not sufficient evidence of a network failure. */
internal fun SlotErrorEvent.recoverableTileTransport(rendered: Boolean, bytes: Long?): Boolean =
    httpStatusCode == null && transportErrorMessage == null && !isBlockedByNetworkPolicy &&
        !isDrmUnsupported && !isEngineUnavailable && !isDecoderFailure && !isCodecResourceExhausted &&
        !isAudioDecoderError && !isBehindLiveWindow && errorCode == PlaybackErrorCode.UNAVAILABLE &&
        (isTransientTransportError || (emptyHttpResponse && !rendered && bytes == 0L))
