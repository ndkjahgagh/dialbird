package com.dialbird.app.recording

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Permanent asserting regression suite for D03 (Shared NAS DVR index completeness tracking,
 * canonical UUID normalization across every boundary, and explicit peer deletion tombstones).
 * Converts the `AuditDeepManifest` diagnostic fixture into asserting tests.
 */
class D03SharedDvrIndexIdentityTest {

    private fun entry(index: Int, uppercaseId: Boolean = false): SharedNasRecordingEntry {
        val baseId = "abcdef01-1234-4123-9123-${index.toString().padStart(12, '0')}"
        return SharedNasRecordingEntry(
            id = if (uppercaseId) baseId.uppercase() else baseId,
            title = "Film $index",
            channelTitle = "News",
            startMs = index * 10_000L,
            endMs = index * 10_000L + 1_000L,
            status = Recording.COMPLETE,
            fileName = "file$index.ts",
            updatedAtMs = index * 10_000L,
        )
    }

    @Test
    fun capacityEvictionAt501SetsCompleteFalseWhilePreservingMax500Entries() {
        val initial = SharedNasDvrIndex(entries = (1..SmbSharedDvrIndex.MAX_INDEX_ENTRIES).map { entry(it) })
        assertTrue(initial.complete)

        val encodedInitial = SmbSharedDvrIndex.encodeIndex(initial)
        val mergedPair = SmbSharedDvrIndex.mergeEntrySafelyWithEvicted(
            readResult = SmbTextReadResult.Found(encodedInitial),
            entry = entry(501),
            nowMs = 9_999_999L,
        )
        assertNotNull(mergedPair)
        val (merged, evicted) = mergedPair
        assertEquals(SmbSharedDvrIndex.MAX_INDEX_ENTRIES, merged.entries.size)
        assertEquals(listOf("file1.ts"), evicted.map { it.fileName })
        assertFalse(merged.complete, "501st entry eviction MUST mark index complete=false so peers do not treat omission as delete")

        // Round-trip encode/decode preserves complete=false.
        val decoded = SmbSharedDvrIndex.decodeIndex(SmbSharedDvrIndex.encodeIndex(merged))
        assertNotNull(decoded)
        assertFalse(decoded.complete)
    }

    @Test
    fun canonicalUuidNormalizationAgreesAcrossDecodeEncodeMergeAndImport() {
        val upper = entry(1, uppercaseId = true)
        val expectedLower = SmbSharedDvrIndex.canonicalId(upper.id)
        assertEquals(upper.id.lowercase(), expectedLower)
        assertEquals("non-uuid-Id", SmbSharedDvrIndex.canonicalId("  non-uuid-Id  "))

        // Raw JSON containing mixed-case duplicate UUIDs deduplicates cleanly preferring newest updatedAtMs.
        val olderLower = entry(1, uppercaseId = false).copy(title = "Old Title", updatedAtMs = 10_000L)
        val newerUpper = upper.copy(title = "New Title", updatedAtMs = 50_000L)
        val encoded = SmbSharedDvrIndex.encodeIndex(SharedNasDvrIndex(entries = listOf(olderLower, newerUpper)))
        val decoded = SmbSharedDvrIndex.decodeIndex(encoded)
        assertNotNull(decoded)
        assertEquals(1, decoded.entries.size)
        assertEquals(expectedLower, decoded.entries.single().id)
        assertEquals("New Title", decoded.entries.single().title)

        // Direct in-memory SharedNasDvrIndex with uppercase UUID still canonicalizes identically with planRemoteUpserts.
        val remoteRaw = SharedNasDvrIndex(entries = listOf(upper))
        val imported = SmbSharedDvrIndex.planRemoteUpserts(
            localRecordings = emptyList(),
            index = remoteRaw,
            subdir = "Dialbird",
            smbTargetId = "X",
            nowMs = 9_999_999L,
        )
        assertEquals(1, imported.size)
        assertEquals(expectedLower, imported.single().id)
        assertTrue(imported.single().id in SmbSharedDvrIndex.canonicalEntryIds(remoteRaw))
        assertTrue(imported.single().id in decoded.entries.map { it.id })
    }

    @Test
    fun explicitDeletionRecordsCanonicalTombstoneAndAbortsOnReadError() {
        val upper = entry(7, uppercaseId = true)
        val canon = SmbSharedDvrIndex.canonicalId(upper.id)
        val seed = SmbSharedDvrIndex.encodeIndex(SharedNasDvrIndex(entries = listOf(upper, entry(8))))

        assertNull(SmbSharedDvrIndex.recordExplicitDeletion(SmbTextReadResult.ReadError, upper.id, 123_456L))
        assertNull(SmbSharedDvrIndex.recordExplicitDeletion(SmbTextReadResult.Found("{bad json"), upper.id, 123_456L))

        val deleted = SmbSharedDvrIndex.recordExplicitDeletion(SmbTextReadResult.Found(seed), upper.id, 123_456L)
        assertNotNull(deleted)
        assertEquals(1, deleted.entries.size)
        assertEquals(SmbSharedDvrIndex.canonicalId(entry(8).id), deleted.entries.single().id)
        assertEquals(123_456L, deleted.deletedIds[canon])
        assertTrue(SmbSharedDvrIndex.isExplicitlyDeleted(deleted, upper.id))
        assertTrue(SmbSharedDvrIndex.isExplicitlyDeleted(deleted, canon))

        // Round-trip preserves deletedIds, and re-publishing clears the tombstone.
        val reloaded = SmbSharedDvrIndex.decodeIndex(SmbSharedDvrIndex.encodeIndex(deleted))!!
        assertEquals(123_456L, reloaded.deletedIds[canon])
        val republished = SmbSharedDvrIndex.mergeEntrySafely(
            SmbTextReadResult.Found(SmbSharedDvrIndex.encodeIndex(reloaded)),
            upper.copy(updatedAtMs = 200_000L),
            nowMs = 200_000L,
        )
        assertNotNull(republished)
        assertFalse(SmbSharedDvrIndex.isExplicitlyDeleted(republished, canon))
        assertTrue(canon in SmbSharedDvrIndex.canonicalEntryIds(republished))
    }
}
