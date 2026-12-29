package com.dialbird.app.data

import com.dialbird.app.data.config.LocalPlaylistReference
import java.io.File
import java.net.URI
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Review follow-up (D-03): `File(URI)` / `Paths.get(URI)` percent-decode the path, so an encoded separator turns a
 * harmless-looking `file:` URI into a UNC path. [LocalPlaylistReference.isRemoteShare] must decode before deciding,
 * but only after reading the URI structure from the raw text: `file:/%2F%2Fhost/…` has no authority, and its decoded
 * path `//host/…` is a UNC path.
 */
class V343LocalReferenceEncodingTest {

    private val encodedRemote = listOf(
        "file:///%5C%5C192.168.1.50%5Cshare%5Cx.m3u",
        "file:/%5C%5C192.168.1.50%5Cshare%5Cx.m3u",
        "file:/%5c%5c192.168.1.50/share/x.m3u",
        "file://%5C%5C192.168.1.50/share/x.m3u",
        "file:%2F%2F192.168.1.50/share/x.m3u",
        "file:%5C%5C192.168.1.50%5Cshare%5Cx.m3u",
        "file:///%2F192.168.1.50/share/x.m3u",
        "file:///%255C%255C192.168.1.50%255Cshare%255Cx.m3u",
        "file://localhost//192.168.1.50/share/x.m3u",
        "file://localhost/%5C%5C192.168.1.50/share/x.m3u",
        "file://%3F@192.168.1.50/share/x.m3u",
        "file://u%40x@nas.example.invalid/share/x.m3u",
        "file://\\192.168.1.50/share/x.m3u",
        "file:/\\\\192.168.1.50\\share\\x.m3u",
        // An encoded separator right after a single `file:/` is path, not an authority marker.
        "file:/%2F%2F192.168.1.50/share/x.m3u",
        "file:/%2F/192.168.1.50/share/x.m3u",
        "file:/%2f%5C192.168.1.50/share/x.m3u",
        "file:/%252F%252F192.168.1.50/share/x.m3u",
        "file://localhost%2F%2F192.168.1.50/share/x.m3u",
    )

    private val encodedLocal = listOf(
        "file:/C:/Users/me/my%20list.m3u",
        "file:///C:/Users/me/100%25.m3u",
        "file:///home/me/caf%C3%A9.m3u",
        "file://localhost/C:/Users/me/list.m3u",
        "file:/C:/Users/me/bad%zzescape.m3u",
        "file:///C:/Users/me/list.m3u",
        "file:/C:/Users/me/a%2F%2Fb.m3u",
    )

    @Test
    fun percentEncodedUncFileUrisAreRemoteShares() {
        for (raw in encodedRemote) assertTrue(LocalPlaylistReference.isRemoteShare(raw), raw)
    }

    @Test
    fun ordinaryEncodedLocalFileUrisStayLocal() {
        for (raw in encodedLocal) assertFalse(LocalPlaylistReference.isRemoteShare(raw), raw)
        assertEquals("file:///home/me/café.m3u", LocalPlaylistReference.decodeFileUriForClassification("file:///home/me/caf%C3%A9.m3u"))
        assertEquals("C:\\a%5Cb.m3u", LocalPlaylistReference.decodeFileUriForClassification("C:\\a%5Cb.m3u"), "plain paths are not decoded")
    }

    @Test
    fun theJdkReallyMapsEncodedSeparatorsToUncOnWindows() {
        // Pure path mapping (no I/O): documents why classification must decode first.
        org.junit.Assume.assumeTrue(
            "Windows-only JDK UNC URI mapping behavior",
            System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true),
        )
        val mapped = File(URI("file:///%5C%5C192.168.1.50%5Cshare%5Cx.m3u")).path
        assertTrue(mapped.startsWith("\\\\192.168.1.50"), mapped)
        for (raw in listOf("file:/%2F%2F192.168.1.50/share/x.m3u", "file:/%2F/192.168.1.50/share/x.m3u")) {
            assertEquals("\\\\192.168.1.50\\share\\x.m3u", File(URI(raw)).path, raw)
        }
        // Every entry the JDK maps (same order as FileLocalDocumentOpener: File(URI), then Paths.get(URI)) to a UNC
        // path must be classified as a remote share. The classifier may be stricter than the JDK (double-encoded
        // separators, unparsable URIs), never laxer.
        var uncMapped = 0
        for (raw in encodedRemote + encodedLocal) {
            val jdkPath = jdkMappedPath(raw) ?: continue
            if (!jdkPath.startsWith("\\\\")) continue
            uncMapped++
            assertTrue(LocalPlaylistReference.isRemoteShare(raw), "$raw -> $jdkPath")
        }
        assertTrue(uncMapped >= 8, "too few entries were mapped to UNC paths by the JDK: $uncMapped")
    }

    private fun jdkMappedPath(raw: String): String? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        return runCatching { File(uri).path }.getOrNull()
            ?: runCatching { Paths.get(uri).toString() }.getOrNull()
    }
}
