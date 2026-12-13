package com.dialbird.app.windows.desktop.player

import com.dialbird.app.store.localPathToFileUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class Rc01OfflineFileUriSecurityTest {
    @Test
    fun offlinePathsWithSpacesPunctuationAndParentSpacesRoundTripAndPassSecurityGate() {
        val outer = Files.createTempDirectory("dialbird rc01 root").toFile()
        val outside = Files.createTempDirectory("dialbird outside root").toFile()
        try {
            val downloadsDir = File(outer, "profile with space/downloads").apply { mkdirs() }
            val cases = listOf(
                "Cinema24.mp4",
                "Cinema 24.mp4",
                "AV1 60.mkv",
                "Test #2 100% [HD].mkv",
                "Movie (2026) & Extras.mp4",
                "测试 #2 日本語.mkv",
            )
            for (name in cases) {
                val f = File(downloadsDir, name).apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
                val uri = localPathToFileUri(f.absolutePath)
                assertTrue("Expected file:/// URI for $name, got: $uri", uri.startsWith("file:///"))
                assertFalse("URI must not contain raw space: $uri", uri.contains(' '))
                assertFalse("URI must not contain raw #: $uri", uri.contains('#'))
                assertTrue(
                    "MpvSlotSecurity.isVerifiedLocalFile must accept $uri",
                    MpvSlotSecurity.isVerifiedLocalFile(uri, listOf(downloadsDir)) { false },
                )
                assertTrue(
                    "MpvSlotSecurity.isAllowedPlaybackUrl must accept verified $uri",
                    MpvSlotSecurity.isAllowedPlaybackUrl(uri, isVerifiedLocalFile = true),
                )
                val resolvedPath = MpvSlotSecurity.resolveVerifiedLocalFilePath(uri)
                assertNotNull("resolveVerifiedLocalFilePath must resolve $uri", resolvedPath)
                assertEquals(f.canonicalFile, File(resolvedPath!!).canonicalFile)
            }

            // Out-of-root file with spaces must STILL be rejected fail-closed.
            val escaped = File(outside, "Secret Film 24.mp4").apply { writeBytes(byteArrayOf(9, 9)) }
            val outsideUri = localPathToFileUri(escaped.absolutePath)
            assertFalse(
                "Out-of-root file must be rejected: $outsideUri",
                MpvSlotSecurity.isVerifiedLocalFile(outsideUri, listOf(downloadsDir)) { false },
            )
        } finally {
            outer.deleteRecursively()
            outside.deleteRecursively()
        }
    }
}
