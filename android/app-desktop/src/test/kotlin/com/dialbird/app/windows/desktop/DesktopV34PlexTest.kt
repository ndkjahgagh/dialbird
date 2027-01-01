package com.dialbird.app.windows.desktop

import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.config.DoviProfile7Mode
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.PlexAudioPassthroughCodec
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.PlexSmbPathMapping
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.desktop.DesktopOs
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.data.windows.WindowsPlatformPaths
import com.dialbird.app.data.windows.WindowsPreferencesStore
import com.dialbird.app.player.AudioOutputMode
import com.dialbird.app.player.PlayerEngineConfig
import com.dialbird.app.windows.desktop.player.MpvAudioMatrix
import com.dialbird.app.windows.desktop.player.MpvHdrMetadataExtractor
import com.dialbird.app.windows.desktop.player.MpvSlotSecurity
import com.sun.jna.Platform
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DesktopV34PlexTest {

    @Test
    fun buildDesktopAudioOptionsAppliesWasapiExclusiveDtsHdOrderingTrueHdAndSoftwarePcm() {
        // 1. HDMI_PASSTHROUGH with DTS + DTS_HD + AC3 + EAC3 + forceTrueHdPassthrough:
        //    Must emit ao=wasapi, audio-exclusive=yes, and NEVER put `dts` before/with `dts-hd`.
        val fullPassthrough = MpvAudioMatrix.buildDesktopAudioOptions(
            PlayerEngineConfig(
                audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
                forceTrueHdPassthrough = true,
                plexAudioPassthroughCodecs = setOf(
                    PlexAudioPassthroughCodec.AC3,
                    PlexAudioPassthroughCodec.EAC3,
                    PlexAudioPassthroughCodec.EAC3_JOC,
                    PlexAudioPassthroughCodec.DTS,
                    PlexAudioPassthroughCodec.DTS_HD,
                    PlexAudioPassthroughCodec.TRUEHD,
                ),
            ),
        )
        assertEquals("wasapi", fullPassthrough["ao"])
        assertEquals("yes", fullPassthrough["audio-exclusive"])
        assertEquals("ac3,eac3,dts-hd,truehd", fullPassthrough["audio-spdif"])
        assertEquals("yes", fullPassthrough["audio-fallback-to-null"])
        assertEquals("no", fullPassthrough["ad-lavc-downmix"])
        assertEquals("no", fullPassthrough["demuxer-mkv-probe-start-time"])
        assertEquals("lavrresample:o=[surround_mix_level=1]", fullPassthrough["af-defaults"])

        // 2. AUTO mode with DTS_HD enabled but TrueHD disabled -> no truehd token, no lossy dts token.
        val autoNoTrueHd = MpvAudioMatrix.buildDesktopAudioOptions(
            PlayerEngineConfig(
                audioOutputMode = AudioOutputMode.AUTO,
                forceTrueHdPassthrough = false,
                plexAudioPassthroughCodecs = setOf(
                    PlexAudioPassthroughCodec.AC3,
                    PlexAudioPassthroughCodec.DTS,
                    PlexAudioPassthroughCodec.DTS_HD,
                ),
            ),
        )
        assertEquals("wasapi", autoNoTrueHd["ao"])
        assertEquals("yes", autoNoTrueHd["audio-exclusive"])
        assertEquals("ac3,dts-hd", autoNoTrueHd["audio-spdif"])

        // 3. DTS only (without DTS_HD) emits `dts`; TRUEHD codec alone enables `truehd`.
        val dtsOnlyAndTrueHd = MpvAudioMatrix.buildDesktopAudioOptions(
            PlayerEngineConfig(
                audioOutputMode = AudioOutputMode.AUTO,
                forceTrueHdPassthrough = false,
                plexAudioPassthroughCodecs = setOf(
                    PlexAudioPassthroughCodec.DTS,
                    PlexAudioPassthroughCodec.TRUEHD,
                ),
            ),
        )
        assertEquals("dts,truehd", dtsOnlyAndTrueHd["audio-spdif"])

        // 4. SOFTWARE_PCM disables S/PDIF and exclusive mode, keeping 7.1 PCM + stability guards.
        val swPcm = MpvAudioMatrix.buildDesktopAudioOptions(
            PlayerEngineConfig(
                audioOutputMode = AudioOutputMode.SOFTWARE_PCM,
                forceTrueHdPassthrough = true,
                plexAudioPassthroughCodecs = setOf(
                    PlexAudioPassthroughCodec.AC3,
                    PlexAudioPassthroughCodec.DTS_HD,
                    PlexAudioPassthroughCodec.TRUEHD,
                ),
            ),
        )
        assertEquals("wasapi", swPcm["ao"])
        assertEquals("no", swPcm["audio-exclusive"])
        assertEquals("", swPcm["audio-spdif"])
        assertEquals("7.1,5.1,stereo", swPcm["audio-channels"])
        assertEquals("yes", swPcm["audio-fallback-to-null"])
        assertEquals("no", swPcm["ad-lavc-downmix"])
        assertEquals("no", swPcm["demuxer-mkv-probe-start-time"])
        assertEquals("lavrresample:o=[surround_mix_level=1]", swPcm["af-defaults"])

        // 5. stereoDownmix disables S/PDIF and selects stereo channel layout even if HDMI_PASSTHROUGH was set.
        val stereoDownmix = MpvAudioMatrix.buildDesktopAudioOptions(
            PlayerEngineConfig(
                audioOutputMode = AudioOutputMode.HDMI_PASSTHROUGH,
                stereoDownmix = true,
                plexAudioPassthroughCodecs = setOf(PlexAudioPassthroughCodec.AC3),
            ),
        )
        assertEquals("no", stereoDownmix["audio-exclusive"])
        assertEquals("", stereoDownmix["audio-spdif"])
        assertEquals("stereo", stereoDownmix["audio-channels"])

        // 6. DoviProfile7Mode GPU / libplacebo HDR options.
        val forceHdr10 = MpvHdrMetadataExtractor.buildDesktopVideoHdrOptions(
            PlayerEngineConfig(doviProfile7Mode = DoviProfile7Mode.FORCE_HDR10),
        )
        assertEquals("no", forceHdr10["target-colorspace-hint"])
        assertEquals("bt.2446a", forceHdr10["tone-mapping"])
        assertEquals("", forceHdr10["vf"])

        val defaultHdr = MpvHdrMetadataExtractor.buildDesktopVideoHdrOptions(
            PlayerEngineConfig(doviProfile7Mode = DoviProfile7Mode.CONVERT_TO_8_1),
        )
        assertEquals("yes", defaultHdr["target-colorspace-hint"])
        assertEquals("auto", defaultHdr["tone-mapping"])
    }

    @Test
    fun resolvePlexSmbToUncConvertsValidPathsAndRejectsTraversalDriveLettersAndNul() {
        val plexWithOverride = PlexConfig(
            enabled = true,
            smbHostOverride = "192.168.0.50",
        )
        assertEquals(
            """\\192.168.0.50\media\Movies\Age of Ultron (2015).mkv""",
            MpvSlotSecurity.resolvePlexSmbToUnc(
                plexSmbUrl = "plexsmb://media/Movies/Age%20of%20Ultron%20(2015).mkv",
                plexConfig = plexWithOverride,
            ),
        )

        // Extracts LAN IP from *.plex.direct or LAN base URL when smbHostOverride is blank.
        val plexFromLanBase = PlexConfig(
            enabled = true,
            lanBaseUrls = listOf("https://192-168-0-88.deadbeef1234.plex.direct:32400"),
        )
        assertEquals(
            """\\192.168.0.88\tv\Show\S01E01.mkv""",
            MpvSlotSecurity.resolvePlexSmbToUnc(
                plexSmbUrl = "plexsmb://tv/Show/S01E01.mkv",
                plexConfig = plexFromLanBase,
            ),
        )

        // Falls back to SmbDvrConfig host when PlexConfig has no host.
        assertEquals(
            """\\unraid.local\media\sub\movie.mkv""",
            MpvSlotSecurity.resolvePlexSmbToUnc(
                plexSmbUrl = "plexsmb://media/sub/movie.mkv",
                plexConfig = PlexConfig(),
                fallbackSmbDvrConfig = SmbDvrConfig(enabled = true, host = "unraid.local", share = "dvr"),
            ),
        )

        // Strict security rejections: traversal, encoded traversal, NUL, control chars, drive letters, unsafe hosts.
        val badUrls = listOf(
            "",
            "http://192.168.0.50/media/movie.mkv",
            "plexsmb://media/../secret.mkv",
            "plexsmb://media/%2e%2e/secret.mkv",
            "plexsmb://media/Movies/file%00.mkv",
            "plexsmb://media/Movies/file\u0000.mkv",
            "plexsmb://media/Movies/bad\nline.mkv",
            "plexsmb://media/C:/Windows/win.ini",
            "plexsmb://C:/Movies/movie.mkv",
            "plexsmb://../Movies/movie.mkv",
            "plexsmb://media/Movies/bad%ZZ.mkv",
            "plexsmb://media/Movies/star*.mkv",
            "plexsmb://media/",
            "plexsmb://",
        )
        for (bad in badUrls) {
            assertNull(
                "Expected UNC resolution to reject '$bad'",
                MpvSlotSecurity.resolvePlexSmbToUnc(bad, plexWithOverride),
            )
        }

        // Unsafe / non-LAN hosts must also be rejected.
        assertNull(
            MpvSlotSecurity.resolvePlexSmbToUnc(
                "plexsmb://media/Movies/movie.mkv",
                PlexConfig(smbHostOverride = "169.254.169.254"),
            ),
        )
        assertNull(
            MpvSlotSecurity.resolvePlexSmbToUnc(
                "plexsmb://media/Movies/movie.mkv",
                PlexConfig(smbHostOverride = "8.8.8.8"),
            ),
        )
    }

    @Test
    fun rewritePlexDirectForMpvRewritesPlexDirectToIpWithVerifyHostAndPassesThroughRegularUrls() {
        val plexDirectUrl = "https://192-168-0-50.abcd1234ef.plex.direct:32400/library/parts/99/file.mkv?X-Plex-Token=secret"
        val (rewrittenHttps, verifyHostHttps) = LanHostAddressPolicy.rewritePlexDirectForMpv(plexDirectUrl)
        assertEquals(
            "https://192.168.0.50:32400/library/parts/99/file.mkv?X-Plex-Token=secret",
            rewrittenHttps,
        )
        assertEquals("192-168-0-50.abcd1234ef.plex.direct", verifyHostHttps)

        val plexDirectHttp = "http://100-64-12-34.abcd1234ef.plex.direct:32400/identity"
        val (rewrittenHttp, verifyHostHttp) = LanHostAddressPolicy.rewritePlexDirectForMpv(plexDirectHttp)
        assertEquals("http://100.64.12.34:32400/identity", rewrittenHttp)
        assertNull("HTTP URLs must not emit TLS verifyhost", verifyHostHttp)

        val regularUrl = "https://media.example.com:32400/library/parts/99/file.mkv"
        val (regularOut, regularVerifyHost) = LanHostAddressPolicy.rewritePlexDirectForMpv(regularUrl)
        assertEquals(regularUrl, regularOut)
        assertNull(regularVerifyHost)

        // A public server or relay may choose the server by TLS name, which an IP literal would drop.
        val publicUrl = "https://203-0-113-20.abcd1234ef.plex.direct:8443/video/:/transcode/universal/start.m3u8"
        assertEquals(publicUrl to null, LanHostAddressPolicy.rewritePlexDirectForMpv(publicUrl))
    }

    @Test
    fun windowsPlexSecretStoreRoundTripsAcrossAesGcmAndDpapiVaults() {
        val sampleConfig = PlexConfig(
            enabled = true,
            accountToken = "acct-token-xyz",
            clientIdentifier = "dialbird-win-client",
            username = "noah",
            serverName = "UnraidPMS",
            serverMachineId = "machine-123",
            serverAccessToken = "srv-token-456",
            activeHomeUserUuid = "user-uuid-1",
            homeUserTokens = mapOf("user-uuid-1" to "managed-tok-1"),
            lanBaseUrls = listOf("http://192.168.0.50:32400"),
            smbHostOverride = "192.168.0.50",
            smbUsername = "media_ro",
            smbPassword = "smb-secret-password",
            smbPathMappings = listOf(
                PlexSmbPathMapping(
                    serverPathPrefix = "/data/media",
                    smbShare = "media",
                    smbSubdir = "",
                    id = "map-1",
                ),
            ),
        )

        // 1. Cross-OS AES-256-GCM vault roundtrip (Linux/macOS envelope v2).
        val aesTempDir = Files.createTempDirectory("dialbird-plex-aes-").toFile()
        try {
            val aesPaths = DesktopPlatformPaths.detect(
                overrideRootDir = aesTempDir,
                osOverride = DesktopOs.LINUX,
            ).ensureDirectories()
            val store1 = WindowsPlexSecretStore(DesktopCredentialStore.withLocalKeyFile(aesPaths))
            assertFalse(store1.getPlexConfig().isConfigured)

            store1.setPlexConfig(sampleConfig)
            assertTrue(java.io.File(aesPaths.rootDir, ".${aesPaths.secretsFile.name}.key").isFile)
            val rawEnvelope = aesPaths.secretsFile.readText(Charsets.UTF_8)
            assertTrue(rawEnvelope.contains("AES-256-GCM"))
            assertFalse("Secret must be encrypted on disk", rawEnvelope.contains("acct-token-xyz"))
            assertFalse("SMB password must be encrypted on disk", rawEnvelope.contains("smb-secret-password"))

            val store2 = WindowsPlexSecretStore(DesktopCredentialStore.withLocalKeyFile(aesPaths))
            assertEquals(sampleConfig, store2.getPlexConfig())

            store2.clearPlexConfig()
            assertEquals(PlexConfig(), store2.getPlexConfig())
        } finally {
            aesTempDir.deleteRecursively()
        }

        // 2. Windows DPAPI vault roundtrip (envelope v1) when running on Windows.
        if (Platform.isWindows()) {
            val dpapiTempDir = Files.createTempDirectory("dialbird-plex-dpapi-").toFile()
            try {
                val winPaths = WindowsPlatformPaths.detect(dpapiTempDir).ensureDirectories()
                val dpapiStore1 = WindowsPlexSecretStore(winPaths)
                dpapiStore1.setPlexConfig(sampleConfig)
                val rawEnvelope = winPaths.secretsFile.readText(Charsets.UTF_8)
                assertFalse("DPAPI vault must not store plaintext token", rawEnvelope.contains("acct-token-xyz"))

                val dpapiStore2 = WindowsPlexSecretStore(winPaths)
                assertEquals(sampleConfig, dpapiStore2.getPlexConfig())

                dpapiStore2.clearPlexConfig()
                assertEquals(PlexConfig(), dpapiStore2.getPlexConfig())
            } finally {
                dpapiTempDir.deleteRecursively()
            }
        }
    }

    @Test
    fun windowsPlexPlatformAndModulesHookHandleOsNamesArtworkAuthAndSmbProbe() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-plex-host-").toFile()
        try {
            val paths = WindowsPlatformPaths.detect(tempDir).ensureDirectories()
            val prefs = WindowsPreferencesStore(paths)
            val storeHost = WindowsStorePlatformHost(paths = paths, prefs = prefs)

            assertEquals("Windows", WindowsPlexPlatform(storeHost, osProvider = { DesktopOs.WINDOWS }).platformName())
            assertEquals("macOS", WindowsPlexPlatform(storeHost, osProvider = { DesktopOs.MACOS }).platformName())
            assertEquals("Linux", WindowsPlexPlatform(storeHost, osProvider = { DesktopOs.LINUX }).platformName())

            val probedPaths = ArrayList<String>()
            val plexPlatform = WindowsPlexPlatform(
                storePlatform = storeHost,
                osProvider = { DesktopOs.WINDOWS },
                uncReadableProbe = { unc ->
                    probedPaths.add(unc)
                    unc.endsWith("""\Movies\Ultron.mkv""")
                },
            )
            assertTrue(
                plexPlatform.probeSmbShare(
                    config = PlexConfig(smbHostOverride = "192.168.0.50"),
                    host = "192.168.0.50",
                    shareName = "media",
                    relativePath = "Movies/Ultron.mkv",
                ),
            )
            assertEquals(listOf("""\\192.168.0.50\media\Movies\Ultron.mkv"""), probedPaths)

            // Rejects traversal / unsafe host before probing filesystem.
            assertFalse(
                plexPlatform.probeSmbShare(
                    config = PlexConfig(),
                    host = "192.168.0.50",
                    shareName = "media",
                    relativePath = "../secret.mkv",
                ),
            )
            assertFalse(
                plexPlatform.probeSmbShare(
                    config = PlexConfig(),
                    host = "169.254.169.254",
                    shareName = "media",
                    relativePath = "Movies/Ultron.mkv",
                ),
            )

            // Artwork auth forwarding + module disable cleanup.
            val origin = "http://192.168.0.50:32400".toParsedHttpUrlOrNull()!!
            plexPlatform.setPlexArtworkAuth(origin, "plex-art-token")
            assertEquals(
                "plex-art-token",
                IptvHttpClient.resolvePlexArtworkToken("http://192.168.0.50:32400/library/metadata/1/thumb/123"),
            )

            storeHost.onEnabledAppModulesChanged(EnabledAppModules(iptvLive = true, plex = false))
            assertNull(
                IptvHttpClient.resolvePlexArtworkToken("http://192.168.0.50:32400/library/metadata/1/thumb/123"),
            )
            assertEquals(false, storeHost.lastEnabledModules.plex)
            assertFalse(prefs.getBoolean("module_plex_enabled", true))
        } finally {
            IptvHttpClient.clearPlexArtworkAuth()
            tempDir.deleteRecursively()
        }
    }
}
