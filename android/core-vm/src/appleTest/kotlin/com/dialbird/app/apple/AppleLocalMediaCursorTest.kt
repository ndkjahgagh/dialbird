package com.dialbird.app.apple

import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.localmedia.LocalMediaFsEntry
import com.dialbird.app.localmedia.LocalRootProbeResult
import com.dialbird.app.localmedia.LocalRootScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AppleLocalMediaCursorTest {
    private class Cursor(private val failAfterFirst: Boolean = false) : AppleLocalMediaDirectoryCursor {
        var calls = 0
        var closed = false
        override fun readBatch(limit: Int): List<LocalMediaFsEntry>? {
            check(!closed)
            calls++
            if (calls == 2) return if (failAfterFirst) null else emptyList()
            return List(limit) { LocalMediaFsEntry(relativePath = "$it.mkv", fileName = "$it.mkv") }
        }

        override fun close() {
            check(!closed)
            closed = true
        }
    }

    private fun bridge(cursor: Cursor?) = AppleLocalMediaDelegateAdapter(object : AppleLocalMediaDelegate {
        override val deviceId = "test"
        override val supportsFolderPicker = true
        override val supportsSingleFilePicker = false
        override fun probeRoot(platformAccessRef: String, scope: LocalRootScope): LocalRootProbeResult = error("unused")
        override fun openDirectory(platformAccessRef: String): AppleLocalMediaDirectoryCursor? = cursor
        override fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? = null
        override fun computeLightweightFingerprint(
            platformAccessRef: String,
            relativePath: String,
            providerFileId: String,
            sizeBytes: Long,
        ) = ""
        override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String? = null
    }).platformFs

    @Test
    fun onlyCleanEndSignalsSuccessfulCompletion() = runTest {
        assertFailsWith<IllegalStateException> { bridge(null).enumerateDirectoryBatches("missing", 64) {} }
        val failed = Cursor(failAfterFirst = true)
        assertFailsWith<IllegalStateException> { bridge(failed).enumerateDirectoryBatches("interrupted", 64) {} }
        assertTrue(failed.closed)
        val healthy = Cursor()
        var entries = 0
        bridge(healthy).enumerateDirectoryBatches("ok", 64) {
            assertEquals(1, healthy.calls)
            entries += it.size
        }
        assertEquals(64, entries)
        assertTrue(healthy.closed)
    }

    @Test
    fun cancellationClosesTheCursorBeforeAnotherRead() = runTest {
        val cursor = Cursor()
        assertFailsWith<CancellationException> {
            bridge(cursor).enumerateDirectoryBatches("cancel", 64) { throw CancellationException("cancel") }
        }
        assertEquals(1, cursor.calls)
        assertTrue(cursor.closed)
    }
}
