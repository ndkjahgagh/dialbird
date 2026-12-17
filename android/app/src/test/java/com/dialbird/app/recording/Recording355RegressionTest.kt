package com.dialbird.app.recording

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Recording355RegressionTest {
    @Test
    fun noStatusTransitionMeansNoCommit() = runBlocking {
        val saved = RecordingService.persistFinalRecordingState(
            maxAttempts = 1,
            retryDelayMs = 0,
            runInTransaction = { block -> block() },
            persistSmbPath = { 1 },
            persistSafUri = { 1 },
            persistCaptureMetadata = { 1 },
            transitionStatus = { 0 },
            requireExternalPathPersisted = true,
        )
        assertFalse("A zero-row status change was treated as committed", saved)
    }

    @Test
    fun zeroRowMetadataUpdateMeansNoCommit() = runBlocking {
        val saved = RecordingService.persistFinalRecordingState(
            maxAttempts = 1,
            retryDelayMs = 0,
            runInTransaction = { block -> block() },
            persistSmbPath = { 1 },
            persistSafUri = { 1 },
            persistCaptureMetadata = { 0 },
            transitionStatus = { 1 },
            requireExternalPathPersisted = false,
        )
        assertFalse("A zero-row metadata update was treated as committed", saved)
    }

    @Test
    fun safStaleZeroQueryWithUnknownStatSizeIsIndeterminateNotEmpty() {
        val resolved = RecordingStorage.resolveSafDocumentByteSize(
            querySize = { 0L },
            openStatSize = { -1L },
        )
        assertEquals(-1L, resolved)
    }

    @Test
    fun confirmedTransitionAndMetadataReturnsTrue() = runBlocking {
        val saved = RecordingService.persistFinalRecordingState(
            maxAttempts = 1,
            retryDelayMs = 0,
            runInTransaction = { block -> block() },
            persistSmbPath = { 1 },
            persistSafUri = { 1 },
            persistCaptureMetadata = { 1 },
            transitionStatus = { 1 },
            requireExternalPathPersisted = true,
        )
        assertTrue(saved)
    }
}
