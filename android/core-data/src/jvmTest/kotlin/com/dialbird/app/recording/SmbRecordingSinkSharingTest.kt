package com.dialbird.app.recording

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2ShareAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SmbRecordingSinkSharingTest {
    @Test
    fun reconnectCanOpenTheFileWhileTheServerStillHoldsThePreviousHandle() {
        val requiredShare = mapOf(
            AccessMask.GENERIC_READ to SMB2ShareAccess.FILE_SHARE_READ,
            AccessMask.GENERIC_WRITE to SMB2ShareAccess.FILE_SHARE_WRITE,
            AccessMask.DELETE to SMB2ShareAccess.FILE_SHARE_DELETE,
        )
        val access = SmbRecordingStorageBase.RECORDING_SINK_ACCESS
        val share = SmbRecordingStorageBase.RECORDING_SINK_SHARE

        assertTrue(AccessMask.GENERIC_WRITE in access)
        // Another client must not be able to delete the file while it is being recorded.
        assertTrue(SMB2ShareAccess.FILE_SHARE_DELETE !in share)
        val refused = access.filter { requiredShare.getValue(it) !in share }
        assertEquals(emptyList(), refused, "a second identical open would be a sharing violation")
    }
}
