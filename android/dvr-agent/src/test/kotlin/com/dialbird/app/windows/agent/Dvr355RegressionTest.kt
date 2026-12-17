package com.dialbird.app.windows.agent

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class Dvr355RegressionTest {
    @Test
    fun dualTrackMasterAndBothSessionsAreRetained() {
        val root = Files.createTempDirectory("dialbird-dual-track").toFile()
        try {
            val dirs = listOf(root, root.resolve("session-1").apply { mkdir() })
            for (dir in dirs) {
                dir.resolve("index.m3u8").writeText(
                    """#EXTM3U
#EXT-X-VERSION:7
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Audio",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO="a"
video.m3u8
""",
                )
                val order = if (dir == root) listOf("audio", "video") else listOf("video", "audio")
                for (track in order) {
                    dir.resolve("$track.m3u8").writeText("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\n$track.ts\n#EXT-X-ENDLIST\n")
                    dir.resolve("$track.ts").writeBytes(ByteArray(188 * 32))
                }
            }
            val selected = WindowsRecordingStorage.collectPlayableFilesInDir(root)
            assertEquals(listOf("index.m3u8", "session-1/index.m3u8"), selected.map { it.relativeTo(root).invariantSeparatorsPath })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun missingChildPlaylistFallsBackToCompleteMediaTrack() {
        val root = Files.createTempDirectory("dialbird-dual-missing").toFile()
        try {
            root.resolve("index.m3u8").writeText(
                """#EXTM3U
#EXT-X-VERSION:7
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="Audio",DEFAULT=YES,URI="audio.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=8000000,AUDIO="a"
video.m3u8
""",
            )
            // audio.m3u8 missing -> master invalid -> falls back to playable video.m3u8
            root.resolve("video.m3u8").writeText("#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nvideo.ts\n#EXT-X-ENDLIST\n")
            root.resolve("video.ts").writeBytes(ByteArray(188 * 32))
            val selected = WindowsRecordingStorage.collectPlayableFilesInDir(root)
            assertEquals(listOf("video.m3u8"), selected.map { it.relativeTo(root).invariantSeparatorsPath })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun daemonShutdownMidWindowClassifiesAsRecoverablePartialAndLateStartIsPartial() {
        val (shutdownStatus, shutdownCode, _) = WindowsDvrExecutor.classifyCaptureOutcome(
            hasMedia = true,
            captureError = null,
            stoppedByUser = false,
            wasCancelled = false,
            captureNote = "",
            storageFallback = null,
            resumed = false,
            daemonShutdownMidWindow = true,
            startedLate = false,
        )
        assertEquals(com.dialbird.app.recording.Recording.PARTIAL, shutdownStatus)
        assertEquals(com.dialbird.app.recording.RecordingDetailCodes.INTERRUPTED, shutdownCode)

        val (lateStatus, lateCode, _) = WindowsDvrExecutor.classifyCaptureOutcome(
            hasMedia = true,
            captureError = null,
            stoppedByUser = false,
            wasCancelled = false,
            captureNote = "",
            storageFallback = null,
            resumed = false,
            daemonShutdownMidWindow = false,
            startedLate = true,
        )
        assertEquals(com.dialbird.app.recording.Recording.PARTIAL, lateStatus)
        assertEquals(com.dialbird.app.recording.RecordingDetailCodes.PARTIAL, lateCode)
    }

    @Test
    fun dvrToastStringsLocalizesAllSevenLanguages() {
        val langs = listOf("en", "es", "fr", "pt-BR", "zh-CN", "hi", "ar")
        val titles = langs.map { DvrToastStrings.forLanguageTag(it).savedTitle }.toSet()
        assertEquals(7, titles.size)
        for (lang in langs) {
            val s = DvrToastStrings.forLanguageTag(lang)
            org.junit.Assert.assertTrue(s.savedTitle.isNotBlank())
            org.junit.Assert.assertTrue(s.partialTitle.isNotBlank())
            org.junit.Assert.assertTrue(s.failedTitle.isNotBlank())
            assertEquals("Dialbird DVR", s.redactedBody)
        }
    }
}
