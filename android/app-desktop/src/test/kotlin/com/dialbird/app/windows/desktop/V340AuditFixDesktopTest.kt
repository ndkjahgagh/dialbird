package com.dialbird.app.windows.desktop

import com.dialbird.app.player.VideoAspectMode
import com.dialbird.app.windows.desktop.player.LibMpvNative
import com.dialbird.app.windows.desktop.player.MpvHdrMetadataExtractor
import com.dialbird.app.windows.desktop.player.MpvRenderPipeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V340AuditFixDesktopTest {

    @Test
    fun d38NativeWidAppliesAspectModesWhileOffscreenFboStaysNeutral() {
        val widFit = MpvRenderPipeline.resolveEffectiveAspectMpvOptions(initializedInWidMode = true, VideoAspectMode.FIT)
        assertEquals("yes", widFit.keepAspect)
        assertEquals("-1", widFit.videoAspectOverride)
        assertEquals(0.0, widFit.panscan, 0.0001)

        val widFill = MpvRenderPipeline.resolveEffectiveAspectMpvOptions(initializedInWidMode = true, VideoAspectMode.FILL)
        assertEquals("yes", widFill.keepAspect)
        assertEquals("-1", widFill.videoAspectOverride)
        assertEquals(1.0, widFill.panscan, 0.0001)

        val wid169 = MpvRenderPipeline.resolveEffectiveAspectMpvOptions(initializedInWidMode = true, VideoAspectMode.RATIO_16_9)
        assertEquals("yes", wid169.keepAspect)
        assertEquals("16:9", wid169.videoAspectOverride)
        assertEquals(0.0, wid169.panscan, 0.0001)

        val wid43 = MpvRenderPipeline.resolveEffectiveAspectMpvOptions(initializedInWidMode = true, VideoAspectMode.RATIO_4_3)
        assertEquals("yes", wid43.keepAspect)
        assertEquals("4:3", wid43.videoAspectOverride)
        assertEquals(0.0, wid43.panscan, 0.0001)

        for (mode in VideoAspectMode.entries) {
            val fboOpts = MpvRenderPipeline.resolveEffectiveAspectMpvOptions(initializedInWidMode = false, mode)
            assertEquals("FBO mode must keep neutral FIT for $mode", widFit, fboOpts)
        }
    }

    @Test
    fun d39Bt2020WithSdrTransferIsClassifiedAsSdrNotHdr10() {
        val bt2020Bt1886 = MpvHdrMetadataExtractor.classifyStreamFormats(
            colormatrix = "bt.2020-ncl",
            primaries = "bt.2020",
            gamma = "bt.1886",
        )
        assertEquals("SDR", bt2020Bt1886.hdrFormat)
        assertFalse(bt2020Bt1886.hdr10PlusPresent)

        val bt2020Srgb = MpvHdrMetadataExtractor.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "srgb",
        )
        assertEquals("SDR", bt2020Srgb.hdrFormat)

        val bt2020Gamma22 = MpvHdrMetadataExtractor.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "gamma2.2",
        )
        assertEquals("SDR", bt2020Gamma22.hdrFormat)

        val bt2020EmptyGamma = MpvHdrMetadataExtractor.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "",
        )
        assertEquals("SDR", bt2020EmptyGamma.hdrFormat)

        val bt2020SdrWithBogusMeta = MpvHdrMetadataExtractor.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "bt.1886",
            metadataJson = """{"HDR10+":"SMPTE2094-40"}""",
        )
        assertEquals("SDR", bt2020SdrWithBogusMeta.hdrFormat)
        assertFalse(bt2020SdrWithBogusMeta.hdr10PlusPresent)

        val truePq = MpvHdrMetadataExtractor.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "pq",
        )
        assertEquals("HDR10", truePq.hdrFormat)

        val trueHlg = MpvHdrMetadataExtractor.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "arib-std-b67",
        )
        assertEquals("HLG", trueHlg.hdrFormat)

        val trueHdr10Plus = MpvHdrMetadataExtractor.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "smpte2084",
            hasHdr10PlusSceneMetadata = true,
        )
        assertEquals("HDR10+", trueHdr10Plus.hdrFormat)
        assertTrue(trueHdr10Plus.hdr10PlusPresent)
    }

    @Test
    fun d39DescriptiveMetadataCannotTriggerTheDisplayHdrToggle() {
        val untrustedTags = """{"title":"Dolby Vision dvhe.07.06 and HDR10+ SMPTE2094-40"}"""
        val sdr = MpvHdrMetadataExtractor.classifyStreamFormats(
            primaries = "bt.2020",
            gamma = "bt.1886",
            metadataJson = untrustedTags,
        )
        assertEquals("SDR", sdr.hdrFormat)
        assertEquals(0, sdr.dolbyVisionProfile)
        assertFalse(sdr.hdr10PlusPresent)
        val hdr10 = MpvHdrMetadataExtractor.classifyStreamFormats(gamma = "pq", metadataJson = untrustedTags)
        assertEquals("HDR10", hdr10.hdrFormat)
        assertFalse(hdr10.hdr10PlusPresent)
        val dv = MpvHdrMetadataExtractor.classifyStreamFormats(videoCodec = "dvhe.07.06")
        assertEquals("Dolby Vision", dv.hdrFormat)
        assertEquals(7, dv.dolbyVisionProfile)
    }

    @Test
    fun d39DynamicHdrPropertiesAreObservedWithExpectedMpvFormatsAndTriggerDimensionSync() {
        val observedNames = MpvHdrMetadataExtractor.OBSERVED_MPV_PROPERTIES.map { it.first }
        assertEquals("Observed mpv property names must be unique", observedNames.distinct().size, observedNames.size)

        val observedByName = MpvHdrMetadataExtractor.OBSERVED_MPV_PROPERTIES.toMap()
        assertEquals(LibMpvNative.MPV_FORMAT_INT64, observedByName["video-params/dolby-vision-profile"])
        assertEquals(LibMpvNative.MPV_FORMAT_DOUBLE, observedByName["video-params/scene-max-r"])
        assertEquals(LibMpvNative.MPV_FORMAT_DOUBLE, observedByName["video-params/scene-max-g"])
        assertEquals(LibMpvNative.MPV_FORMAT_DOUBLE, observedByName["video-params/scene-max-b"])
        assertEquals(LibMpvNative.MPV_FORMAT_STRING, observedByName["video-codec"])

        for (dynamicHdrProp in listOf(
            "video-params/dolby-vision-profile",
            "video-codec",
        )) {
            assertTrue(
                "Expected $dynamicHdrProp in VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES",
                dynamicHdrProp in MpvHdrMetadataExtractor.VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES,
            )
        }
        // D28 / PLAT-26: per-frame scene-max-{r,g,b} are latched via MpvSceneMaxLatch rather than triggering full format sync.
        for (sceneMaxProp in MpvHdrMetadataExtractor.SCENE_MAX_PROPERTIES) {
            assertTrue("Expected $sceneMaxProp in OBSERVED_MPV_PROPERTIES", sceneMaxProp in observedByName)
            assertFalse(
                "Expected $sceneMaxProp excluded from VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES",
                sceneMaxProp in MpvHdrMetadataExtractor.VIDEO_FORMAT_SYNC_TRIGGER_PROPERTIES,
            )
        }
    }

    @Test
    fun d58TrayAndDirectoryDialogStringsCoverAllSevenLocalesAndAvoidPsInjection() {
        val en = DesktopTrayAndDialogStrings.forLanguageTag("en-US")
        for (tag in listOf("es", "fr", "pt-BR", "zh-CN", "hi", "ar")) {
            val loc = DesktopTrayAndDialogStrings.forLanguageTag(tag)
            assertNotEquals("openApp must be localized for $tag", en.openApp, loc.openApp)
            assertNotEquals("pauseOrResume must be localized for $tag", en.pauseOrResume, loc.pauseOrResume)
            assertNotEquals("pausePlayback must be localized for $tag", en.pausePlayback, loc.pausePlayback)
            assertNotEquals("resumePlayback must be localized for $tag", en.resumePlayback, loc.resumePlayback)
            assertNotEquals("popOutMultiView must be localized for $tag", en.popOutMultiView, loc.popOutMultiView)
            assertNotEquals("resetPairing must be localized for $tag", en.resetPairing, loc.resetPairing)
            assertNotEquals("closeToTray must be localized for $tag", en.closeToTray, loc.closeToTray)
            assertNotEquals("minimizeToTray must be localized for $tag", en.minimizeToTray, loc.minimizeToTray)
            assertNotEquals("quitKeepDvrActive must be localized for $tag", en.quitKeepDvrActive, loc.quitKeepDvrActive)
            assertNotEquals("selectDvrFolderTitle must be localized for $tag", en.selectDvrFolderTitle, loc.selectDvrFolderTitle)
            assertTrue(loc.dvrRecordingFmt(2, 3).contains("2"))
            assertTrue(loc.dvrRecordingFmt(2, 3).contains("3"))
            assertTrue(loc.dvrScheduledFmt(4).contains("4"))
        }

        // Verify Arabic uses Western 0-9 numerals in DVR counts
        val ar = DesktopTrayAndDialogStrings.forLanguageTag("ar")
        assertTrue(ar.dvrInitialStatus.contains("0"))
        assertTrue(ar.dvrRecordingFmt(1, 5).contains("1"))
        assertTrue(ar.dvrRecordingFmt(1, 5).contains("5"))

        // Verify French apostrophe title passes directly to in-process COM IFileOpenDialog without shell interpolation
        val frenchTitle = DesktopTrayAndDialogStrings.forLanguageTag("fr").selectDvrFolderTitle
        var receivedTitle = ""
        val comResult = Win32WindowStyle.pickDirectoryWindowsCom(
            initialDir = null,
            title = frenchTitle,
            ownerHwnd = null,
            bridge = Win32WindowStyle.Win32PathDialogBridge { _, title, _ ->
                receivedTitle = title
                Win32WindowStyle.ComFolderPickOutcome(completed = true, selectedFile = null)
            },
        )
        assertTrue(comResult.completed)
        assertEquals(frenchTitle, receivedTitle)

        // Verify headless tray locale/state calls are safe no-ops without AWT SystemTray
        val mgr = DesktopTrayManager(isTraySupportedProvider = { false })
        assertFalse(mgr.install({}, {}, {}, {}, initialLanguageTag = "fr"))
        mgr.updateLocale("ar")
        mgr.updateDvrSummary(1, 2)
        mgr.updatePlaybackAndMultiViewState(isPlayerOpen = true, isPaused = true, hasMultiViewTiles = true)
        assertEquals(ar.resumePlayback, DesktopTrayManager.resolvePlayPauseLabel(ar, isPlayerOpen = true, isPaused = true))
        assertEquals(ar.dvrRecordingFmt(1, 2), DesktopTrayManager.resolveDvrStatusLabel(ar, hasSummary = true, activeCount = 1, scheduledCount = 2))
    }
}
