package com.dialbird.app.vm.core

import com.dialbird.app.cast.CastTargetRef
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastLiveHistoryGateTest {
    private val request = CastTargetRef(
        type = "live", sourceId = "source", channelId = "news", loadNonce = "load-2",
        contentHash = "content", localOwnerProfileId = "owner",
    )
    private val receiver = request.copy(localOwnerProfileId = null)

    @Test
    fun firstStatusOrStationaryPositionCannotCommitHistory() {
        val gate = CastLiveHistoryGate(request)
        assertFalse(gate.advanced(true, 50_000, receiver, "content"))
        assertFalse(gate.advanced(true, 50_000, receiver, "content"))
        assertFalse(gate.advanced(true, 49_000, receiver, "content"))
        assertTrue(gate.advanced(true, 50_000, receiver, "content"))
    }

    @Test
    fun pauseBufferingAndMissingIdentityInterruptTheProgressWindow() {
        val gate = CastLiveHistoryGate(request)
        assertFalse(gate.advanced(true, 1_000, receiver, "content"))
        assertFalse(gate.advanced(false, 2_000, receiver, "content"))
        assertFalse(gate.advanced(true, 3_000, receiver, "content"))
        assertFalse(gate.advanced(true, 4_000, null, null))
        assertFalse(gate.advanced(true, 5_000, receiver, "content"))
        assertTrue(gate.advanced(true, 6_000, receiver, "content"))
    }

    @Test
    fun conflictingNonceHashSourceOrChannelCannotBorrowProgress() {
        for (wrong in listOf(
            receiver.copy(loadNonce = "load-1"),
            receiver.copy(contentHash = "wrong"),
            receiver.copy(sourceId = "another"),
            receiver.copy(channelId = "sports"),
            receiver.copy(type = "replay"),
        )) {
            val gate = CastLiveHistoryGate(request)
            assertFalse(gate.advanced(true, 1_000, receiver, "content"))
            assertFalse(gate.advanced(true, 2_000, wrong, "content"))
            assertFalse(gate.advanced(true, 3_000, receiver, "content"))
            assertFalse(gate.advanced(true, 4_000, receiver, "wrong"))
            assertFalse(gate.advanced(true, 5_000, receiver, "content"))
        }
    }

    @Test
    fun receiverCanProveIdentityWithNonceOrContentHashButNeverEmptyMetadata() {
        val nonceOnly = CastLiveHistoryGate(request)
        assertFalse(nonceOnly.advanced(true, 1_000, receiver, null))
        assertTrue(nonceOnly.advanced(true, 2_000, receiver, null))
        val hashOnly = CastLiveHistoryGate(request)
        assertFalse(hashOnly.advanced(true, 1_000, null, "content"))
        assertTrue(hashOnly.advanced(true, 2_000, null, "content"))
        val noEvidence = CastLiveHistoryGate(request.copy(loadNonce = "", contentHash = ""))
        val empty = receiver.copy(loadNonce = "", contentHash = "")
        assertFalse(noEvidence.advanced(true, 1_000, empty, ""))
        assertFalse(noEvidence.advanced(true, 2_000, empty, ""))
    }
}
