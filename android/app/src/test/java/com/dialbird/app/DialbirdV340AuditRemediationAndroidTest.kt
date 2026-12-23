package com.dialbird.app

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DrmInitData
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import com.dialbird.app.cast.CastErrorReason
import com.dialbird.app.cast.CastPlaybackProgress
import com.dialbird.app.cast.DialbirdCastController
import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.ResolvedPlaybackRequest
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.ingest.PeriodicSyncWorker
import com.dialbird.app.player.DialbirdAudioCapabilities
import com.dialbird.app.player.ExternalPlayerLauncher
import com.dialbird.app.player.IptvPlayerPool
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.recording.LiveCapture
import com.dialbird.app.recording.RecordingService
import com.dialbird.app.tvhome.TvHomeChannelPublisher
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory

class DialbirdV340AuditRemediationAndroidTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // D04: MpvStreamSecurity + IptvPlayerPool local file confinement
    // -------------------------------------------------------------------------

    @Test
    fun d04_mpvStreamSecurityAndConfinedFactoryValidateAllowedRootsAndRejectEscapes() {
        val filesRoot = tempFolder.newFolder("files")
        val noBackupRoot = tempFolder.newFolder("no_backup")
        val context = TestContext(filesRoot = filesRoot, noBackupRoot = noBackupRoot)

        val downloadsDir = File(filesRoot, "downloads").apply { mkdirs() }
        val recordingsDir = File(noBackupRoot, "recordings").apply { mkdirs() }
        val outsideDir = File(filesRoot, "other").apply { mkdirs() }

        val validClip = File(downloadsDir, "Show [2026]+1.mp4").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val validRec = File(recordingsDir, "Match (1).ts").apply { writeBytes(byteArrayOf(5, 6, 7)) }
        val secretFile = File(outsideDir, "secret.txt").apply { writeText("secret") }

        fun toFileUrl(file: File, encodeSpacesAndBrackets: Boolean = false): String {
            val slashPath = file.absolutePath.replace('\\', '/')
            val leading = if (slashPath.startsWith("/")) slashPath else "/$slashPath"
            val formatted = if (!encodeSpacesAndBrackets) {
                leading
            } else {
                leading.replace(" ", "%20").replace("[", "%5B").replace("]", "%5D")
            }
            return "file://$formatted"
        }

        val rawUrl = toFileUrl(validClip)
        val encodedUrl = toFileUrl(validClip, encodeSpacesAndBrackets = true) + "?t=10#frag"
        val recUrl = toFileUrl(validRec)
        val outsideUrl = toFileUrl(secretFile)

        // Valid downloads/recordings with spaces, brackets, +, percent-encoding, and query/fragment
        assertEquals(validClip.canonicalFile, MpvStreamSecurity.resolveVerifiedLocalFile(context, rawUrl))
        assertEquals(validClip.canonicalFile, MpvStreamSecurity.resolveVerifiedLocalFile(context, encodedUrl))
        assertEquals(validRec.canonicalFile, MpvStreamSecurity.resolveVerifiedLocalFile(context, recUrl))
        assertTrue(MpvStreamSecurity.isVerifiedLocalFileUrl(context, rawUrl))

        // Rejects escapes, UNC/host authorities, NUL, invalid escapes, outside dirs, foreign content://
        assertNull(MpvStreamSecurity.resolveVerifiedLocalFile(context, outsideUrl))
        assertNull(MpvStreamSecurity.resolveVerifiedLocalFile(context, toFileUrl(downloadsDir) + "/../other/secret.txt"))
        assertNull(MpvStreamSecurity.resolveVerifiedLocalFile(context, toFileUrl(downloadsDir) + "/%2e%2e/other/secret.txt"))
        assertNull(MpvStreamSecurity.resolveVerifiedLocalFile(context, "file://evil.invalid/downloads/clip.mp4"))
        assertNull(MpvStreamSecurity.resolveVerifiedLocalFile(context, toFileUrl(downloadsDir) + "/clip%00.mp4"))
        assertNull(MpvStreamSecurity.resolveVerifiedLocalFile(context, toFileUrl(downloadsDir) + "/bad%ZZ.mp4"))

        assertTrue(MpvStreamSecurity.isVerifiedLocalFileUrl(context, "content://com.dialbird.app.fileprovider/rec.ts"))
        assertFalse(MpvStreamSecurity.isVerifiedLocalFileUrl(context, "content://com.other.app.provider/rec.ts"))

        // ConfinedLocalFileDataSource factory & verification gate
        assertNotNull(IptvPlayerPool.createLocalFileDataSourceFactory(context, rawUrl).createDataSource())
        assertEquals(
            validClip.canonicalFile,
            IptvPlayerPool.verifyConfinedLocalFileTarget(context, validClip.canonicalFile, encodedUrl),
        )
        try {
            IptvPlayerPool.verifyConfinedLocalFileTarget(context, null, rawUrl)
            fail("Expected IOException for null verified file")
        } catch (_: IOException) {
            // Expected
        }
        try {
            IptvPlayerPool.verifyConfinedLocalFileTarget(context, validClip.canonicalFile, recUrl)
            fail("Expected IOException when URI switches away from expected file")
        } catch (_: IOException) {
            // Expected
        }
        try {
            IptvPlayerPool.verifyConfinedLocalFileTarget(context, validClip.canonicalFile, outsideUrl)
            fail("Expected IOException for outside path")
        } catch (_: IOException) {
            // Expected
        }
    }

    // -------------------------------------------------------------------------
    // D07: RecordingService & PeriodicSyncWorker retain non-IPTV secrets for redaction
    // -------------------------------------------------------------------------

    @Test
    fun d07_periodicSyncAndRecordingServicePopulateNonIptvSecretsInRedactionRegistry() {
        StreamUrlResolver.resetConfiguredSecretsForTest()
        try {
            val smb = SmbDvrConfig(enabled = true, host = "192.168.1.50", share = "DVR", username = "dvr", password = "secret")
            val jf = JellyfinConfig(enabled = true, serverUrl = "https://example.com:8920", accessToken = "tok-123")
            val plex = PlexConfig(
                enabled = true,
                accountToken = "plex-secret-token",
                serverAccessToken = "srv-tok",
                homeUserTokens = mapOf("u1" to "plex-secret-xyz"),
                lanBaseUrls = listOf("http://192.168.1.50:32400"),
            )

            val store = com.dialbird.app.data.config.InMemorySecretStore().apply {
                setSmbDvrConfig(smb)
                setJellyfinConfig(jf)
                setPlexConfig(plex)
                setUserSyncConfig(com.dialbird.app.data.config.UserSyncConfig(webDavPassword = "fixture-sync"))
                setTmdbConfig(com.dialbird.app.data.config.TmdbConfig(apiReadAccessToken = "fixture-tmdb"))
            }
            PeriodicSyncWorker.updateSecretRedactionRegistry(store, plex)
            val afterWorker = StreamUrlResolver.activeConfiguredSecrets()
            assertTrue("tok-123" in afterWorker)
            assertTrue("plex-secret-token" in afterWorker)
            assertTrue("srv-tok" in afterWorker)
            assertTrue("plex-secret-xyz" in afterWorker)
            assertTrue("secret" in afterWorker)
            assertTrue("fixture-sync" in afterWorker)
            assertTrue("fixture-tmdb" in afterWorker)

            StreamUrlResolver.resetConfiguredSecretsForTest()
            RecordingService.syncSecretRedactionRegistry(store)
            val afterService = StreamUrlResolver.activeConfiguredSecrets()
            assertTrue("tok-123" in afterService)
            assertTrue("plex-secret-token" in afterService)
            assertTrue("srv-tok" in afterService)
            assertTrue("secret" in afterService)
            assertTrue("fixture-sync" in afterService)
            assertTrue("fixture-tmdb" in afterService)
        } finally {
            StreamUrlResolver.resetConfiguredSecretsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // D26: LiveCapture ordered DVR failover targets & deduplicated specs
    // -------------------------------------------------------------------------

    @Test
    fun d26_liveCaptureBuildsOrderedDvrFailoverTargetsAcrossPrimaryMirrorsAndPeers() {
        val srcPrimary = PlaylistSourceEntity(
            id = "src-1",
            name = "Primary XC",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val srcPeer = PlaylistSourceEntity(
            id = "src-2",
            name = "Peer XC",
            sourceType = SourceType.XTREAM.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
            enabled = true,
        )
        val primarySecrets = SourceSecrets(
            xtreamBaseUrl = "https://primary.example.com:8443",
            xtreamBackupBaseUrl = "https://backup1.example.com:8443",
            xtreamFallbackBaseUrls = listOf("https://backup2.example.com:8443"),
            xtreamUsername = "demo-user",
            xtreamPassword = "secret",
        )
        val peerSecrets = SourceSecrets(
            xtreamBaseUrl = "https://peer.example.com:8443",
            xtreamUsername = "peer-user",
            xtreamPassword = "secret",
        )
        val chPrimary = ChannelEntity(
            channelId = "ch-1",
            sourceId = "src-1",
            streamRef = "xtream:live:101.ts",
            title = "Channel One",
        )
        val chPeer = ChannelEntity(
            channelId = "ch-2",
            sourceId = "src-2",
            streamRef = "xtream:live:202.ts",
            title = "Channel One Backup",
        )

        val targets = LiveCapture.buildOrderedDvrFailoverTargets(
            primaryChannel = chPrimary,
            primarySource = srcPrimary,
            primarySecrets = primarySecrets,
            peers = listOf(chPeer to srcPeer),
            secretsForSource = { sid -> if (sid == "src-1") primarySecrets else peerSecrets },
            primaryDnsIndex = 1,
        )
        assertEquals(3, targets.size)
        // Remaining mirrors on primary source come first (indices 0, 2) before peer (src-2, index 0)
        assertTrue(targets[0].isSamePrimarySource)
        assertEquals(0, targets[0].dnsIndex)
        assertTrue(targets[1].isSamePrimarySource)
        assertEquals(2, targets[1].dnsIndex)
        assertFalse(targets[2].isSamePrimarySource)
        assertEquals("src-2", targets[2].source?.id)

        val specs = LiveCapture.buildOrderedDvrFailoverSpecsWithSource(
            primaryChannel = chPrimary,
            primarySource = srcPrimary,
            primarySecrets = primarySecrets,
            primaryUrl = "https://backup1.example.com:8443/live/demo-user/secret/101.ts",
            peers = listOf(chPeer to srcPeer),
            secretsForSource = { sid -> if (sid == "src-1") primarySecrets else peerSecrets },
            globalDefaultUserAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            primaryDnsIndex = 1,
        ).map { it.request }
        assertEquals(3, specs.size)
        assertTrue(specs[0].url.startsWith("https://primary.example.com:8443"))
        assertTrue(specs[1].url.startsWith("https://backup2.example.com:8443"))
        assertTrue(specs[2].url.startsWith("https://peer.example.com:8443"))
        assertEquals(specs.map { it.url }.distinct().size, specs.size)
    }

    // -------------------------------------------------------------------------
    // D27: ExternalPlayerLauncher validates private/public destinations consistently
    // -------------------------------------------------------------------------

    @Test
    fun d27_externalPlayerLauncherValidatesCandidateUrlsCleanly() {
        val publicReq = ResolvedPlaybackRequest(
            url = "https://backup1.example.com:8443/live/stream.ts",
            userAgent = StreamUrlResolver.DEFAULT_USER_AGENT,
            headers = emptyMap(),
            allowPrivateLan = false,
        )
        val okRes = ExternalPlayerLauncher.validateDestination(publicReq) {
            arrayOf(InetAddress.getByAddress(byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
        }
        assertNull(okRes)

        val lanBlocked = ExternalPlayerLauncher.validateDestination(publicReq) {
            arrayOf(InetAddress.getByAddress(byteArrayOf(192.toByte(), 168.toByte(), 1, 50)))
        }
        assertNotNull(lanBlocked)
    }

    // -------------------------------------------------------------------------
    // D31 & D32: CustomSeedApplier lazy DB & SHA-256 skip (full Room rollback tested in core-vm)
    // -------------------------------------------------------------------------

    @Test
    fun d31_d32_customSeedApplierSkipsDbWhenAbsentOrMatchingSha256() = runBlocking {
        val context = TestContext(filesRoot = tempFolder.newFolder("seed-files"), noBackupRoot = tempFolder.newFolder("seed-nb"))
        val prefs = InMemorySharedPreferences()

        val seedV1 = """
            {
              "seedId": "seed-v1",
              "replaceExisting": true,
              "sources": [
                {
                  "id": "src_xt",
                  "name": "Seed XC",
                  "sourceType": "XTREAM",
                  "classificationMode": "RAW_PROVIDER_SMART_FILTER",
                  "xtreamBaseUrl": "https://primary.example.com:8443/",
                  "xtreamUsername": "demo-user",
                  "xtreamPassword": "secret"
                }
              ]
            }
        """.trimIndent()
        val seedV1Bytes = seedV1.toByteArray(Charsets.UTF_8)
        val digestHex = java.security.MessageDigest.getInstance("SHA-256")
            .digest(seedV1Bytes)
            .joinToString("") { "%02x".format(it) }

        val prevOverride = CustomSeedApplier.seedAssetOpenerOverride
        try {
            // 1. Missing asset: must report absent without touching dbProvider
            CustomSeedApplier.seedAssetOpenerOverride = { throw FileNotFoundException("no asset") }
            val dbCalls = AtomicInteger(0)
            val failDb: () -> DialbirdDatabase = {
                dbCalls.incrementAndGet()
                throw IllegalStateException("dbProvider should not be invoked when seed absent/unchanged")
            }
            assertFalse(
                CustomSeedApplier.applyIfNeededSuspend(
                    context = context,
                    prefs = prefs,
                    dbProvider = failDb,
                    secretStore = object : SourceSecretProvider {
                        override fun getSecrets(sourceId: String) = SourceSecrets()
                        override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
                        override fun deleteSecrets(sourceId: String) = Unit
                        override fun allSecrets() = emptyMap<String, SourceSecrets>()
                    },
                ),
            )
            assertEquals(0, dbCalls.get())

            // Asset present without an applied digest attempts to import.
            CustomSeedApplier.seedAssetOpenerOverride = { ByteArrayInputStream(seedV1Bytes) }

            // 3. Failed dbProvider preserves unset prefs for retry
            val err = runCatching {
                CustomSeedApplier.applyIfNeededSuspend(
                    context = context,
                    prefs = prefs,
                    dbProvider = failDb,
                    secretStore = object : SourceSecretProvider {
                        override fun getSecrets(sourceId: String) = SourceSecrets()
                        override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
                        override fun deleteSecrets(sourceId: String) = Unit
                        override fun allSecrets() = emptyMap<String, SourceSecrets>()
                    },
                )
            }.exceptionOrNull()
            assertNotNull(err)
            assertEquals(1, dbCalls.get())
            assertNull(prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID, null))
            assertNull(prefs.getString(CustomSeedApplier.PREF_SEED_SHA256, null))

            // 4. Matching appliedId + SHA-256 short-circuits without invoking dbProvider
            prefs.edit()
                .putString(CustomSeedImporter.PREF_SEED_APPLIED_ID, "seed-v1")
                .putString(CustomSeedApplier.PREF_SEED_SHA256, digestHex)
                .commit()
            assertFalse(
                CustomSeedApplier.applyIfNeededSuspend(
                    context = context,
                    prefs = prefs,
                    dbProvider = failDb,
                    secretStore = object : SourceSecretProvider {
                        override fun getSecrets(sourceId: String) = SourceSecrets()
                        override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
                        override fun deleteSecrets(sourceId: String) = Unit
                        override fun allSecrets() = emptyMap<String, SourceSecrets>()
                    },
                ),
            )
            assertEquals(1, dbCalls.get())

            // 5. Changed seed bytes invalidate SHA-256 check
            CustomSeedApplier.seedAssetOpenerOverride = {
                ByteArrayInputStream(seedV1.replace("\"seed-v1\"", "\"seed-v2\"").toByteArray(Charsets.UTF_8))
            }
            val secrets = com.dialbird.app.data.config.InMemorySecretStore()
            assertTrue(runCatching {
                CustomSeedApplier.applyIfNeededSuspend(context, prefs, failDb, secrets)
            }.isFailure)
            assertEquals(2, dbCalls.get())

            // Invalid, unreadable, or oversized data must fail before opening Room.
            CustomSeedApplier.seedAssetOpenerOverride = { ByteArrayInputStream("{".toByteArray()) }
            assertTrue(runCatching {
                CustomSeedApplier.applyIfNeededSuspend(context, prefs, failDb, secrets)
            }.exceptionOrNull() is IllegalArgumentException)
            CustomSeedApplier.seedAssetOpenerOverride = {
                val malformedUtf8 = seedV1Bytes.copyOf()
                malformedUtf8[seedV1.indexOf("Seed XC")] = 0xff.toByte()
                ByteArrayInputStream(malformedUtf8)
            }
            assertTrue(runCatching {
                CustomSeedApplier.applyIfNeededSuspend(context, prefs, failDb, secrets)
            }.exceptionOrNull() is java.nio.charset.CharacterCodingException)
            CustomSeedApplier.seedAssetOpenerOverride = {
                object : java.io.InputStream() {
                    override fun read(): Int = throw IOException("fixture read failure")
                }
            }
            assertTrue(runCatching {
                CustomSeedApplier.applyIfNeededSuspend(context, prefs, failDb, secrets)
            }.exceptionOrNull() is IOException)
            CustomSeedApplier.seedAssetOpenerOverride = {
                ByteArrayInputStream(ByteArray(com.dialbird.app.data.config.ConfigBackupCodec.MAX_BACKUP_BYTES + 1))
            }
            assertTrue(runCatching {
                CustomSeedApplier.applyIfNeededSuspend(context, prefs, failDb, secrets)
            }.exceptionOrNull() is IOException)
            CustomSeedApplier.seedAssetOpenerOverride = { throw FileNotFoundException("no asset") }
            assertTrue(runCatching {
                CustomSeedApplier.applyIfNeededSuspend(context, prefs, failDb, secrets, expectSeedAsset = true)
            }.exceptionOrNull() is IOException)
            assertEquals(2, dbCalls.get())
        } finally {
            CustomSeedApplier.seedAssetOpenerOverride = prevOverride
        }
    }

    @Test
    fun d32_headlessRecoverPendingIfNeededRecoversJournalWithoutApplyingFreshSeedAsset() = runBlocking {
        val context = TestContext(filesRoot = tempFolder.newFolder("seed-hl-files"), noBackupRoot = tempFolder.newFolder("seed-hl-nb"))
        val prefs = InMemorySharedPreferences()
        val secrets = com.dialbird.app.data.config.InMemorySecretStore()
        val prevOverride = CustomSeedApplier.seedAssetOpenerOverride
        try {
            val assetReads = AtomicInteger(0)
            CustomSeedApplier.seedAssetOpenerOverride = {
                assetReads.incrementAndGet()
                throw IllegalStateException("Headless recovery must never open APK seed asset")
            }
            val dbCalls = AtomicInteger(0)
            val trackingFailDb: () -> DialbirdDatabase = {
                dbCalls.incrementAndGet()
                throw IOException("Room open probe reached")
            }

            // 1. When no recovery is pending, recoverPendingIfNeeded returns false without opening Room or seed asset
            assertFalse(
                CustomSeedApplier.recoverPendingIfNeeded(
                    context = context,
                    prefs = prefs,
                    dbProvider = trackingFailDb,
                    secretStore = secrets,
                ),
            )
            assertEquals(0, assetReads.get())
            assertEquals(0, dbCalls.get())

            // 2. When pending flag is set after journal was already cleared, clears pending flag without opening Room or seed asset
            prefs.edit().putBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, true).commit()
            assertTrue(
                CustomSeedApplier.recoverPendingIfNeeded(
                    context = context,
                    prefs = prefs,
                    dbProvider = trackingFailDb,
                    secretStore = secrets,
                ),
            )
            assertEquals(0, assetReads.get())
            assertEquals(0, dbCalls.get())
            assertFalse(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))

            // 3. When an encrypted recovery journal is present, recoverPendingIfNeeded decodes it and enters DB commit check without opening APK seed asset
            secrets.setSecrets(
                "src_xt",
                SourceSecrets(
                    xtreamBaseUrl = "https://original.example.com",
                    xtreamUsername = "orig-user",
                    xtreamPassword = "orig-password",
                ),
            )
            val snap = secrets.rawSecretSnapshot(setOf("src_xt")).getValue("src_xt")!!
            val escapedSnap = snap.replace("\\", "\\\\").replace("\"", "\\\"")
            secrets.writeSeedRecovery(
                """{"token":"uncommitted-token-123","seedId":"seed-crash","digest":null,"snapshots":{"src_xt":"$escapedSnap"},"removedSourceIds":[]}""",
            )
            prefs.edit().putBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, true).commit()

            val probeErr = runCatching {
                CustomSeedApplier.recoverPendingIfNeeded(
                    context = context,
                    prefs = prefs,
                    dbProvider = trackingFailDb,
                    secretStore = secrets,
                )
            }.exceptionOrNull()
            assertTrue(probeErr is IOException)
            assertEquals(0, assetReads.get())
            assertEquals(1, dbCalls.get())
            // Failed DB probe keeps pending flag + journal intact for next retry
            assertTrue(prefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false))
            assertNotNull(secrets.readSeedRecovery())
        } finally {
            CustomSeedApplier.seedAssetOpenerOverride = prevOverride
        }
    }

    @Test
    fun d11_castStopRemoteMediaSuppressesStaleCallbacksUntilSessionReset() {
        val context = TestContext(filesRoot = tempFolder.newFolder("cast-files"), noBackupRoot = tempFolder.newFolder("cast-nb"))
        val controller = DialbirdCastController(context)

        val reportedErrors = AtomicInteger(0)
        controller.onMediaError = { reportedErrors.incrementAndGet() }

        // Before stopRemoteMedia, expectedLoadRef == null accepts status updates
        assertTrue(controller.matchesCurrentLoadForTest(null))

        controller.stopRemoteMedia()
        assertFalse(controller.matchesCurrentLoadForTest(null))

        // Late progress and error callbacks from the stopped stream must be suppressed
        controller.dispatchProgressUpdatedForTest(48_000L, 120_000L)
        controller.dispatchMediaErrorForTest(104)
        assertEquals(CastPlaybackProgress(), controller.progress.value)
        assertEquals(CastErrorReason.NONE, controller.state.value.errorReason)
        assertEquals(0, reportedErrors.get())

        // Session detach resets stoppedUntilNextLoad cleanly
        controller.disconnect(stopCasting = false, notifyDisconnected = false)
        assertTrue(controller.matchesCurrentLoadForTest(null))
    }

    // -------------------------------------------------------------------------
    // D35: FFmpeg DRM rejection & MediaCodec deferral gating
    // -------------------------------------------------------------------------

    @Test
    @OptIn(UnstableApi::class)
    fun d35_ffmpegRendererRejectsDrmAndMediaCodecOnlyDefersClearHandledAac() {
        val fakeSink = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader,
            arrayOf(AudioSink::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "supportsFormat" -> true
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as AudioSink

        val renderer = object : FfmpegAudioRenderer(null, null, fakeSink) {
            override fun isLibraryAvailable(): Boolean = true
            override fun librarySupportsFormat(mimeType: String): Boolean = true
        }

        val clear51Aac = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(6)
            .build()
        val drmInitAac = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(6)
            .setDrmInitData(DrmInitData(DrmInitData.SchemeData(C.WIDEVINE_UUID, "audio/mp4", byteArrayOf(1, 2, 3))))
            .build()
        val cryptoFlagAac = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(6)
            .setCryptoType(1)
            .build()
        val stereoAac = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setChannelCount(2)
            .build()
        val ac351 = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setChannelCount(6)
            .build()

        val clearSupport = renderer.supportsFormat(clear51Aac)
        val drmSupport = renderer.supportsFormat(drmInitAac)
        val cryptoSupport = renderer.supportsFormat(cryptoFlagAac)

        assertEquals(C.FORMAT_HANDLED, RendererCapabilities.getFormatSupport(clearSupport))
        assertEquals(C.FORMAT_UNSUPPORTED_DRM, RendererCapabilities.getFormatSupport(drmSupport))
        assertEquals(C.FORMAT_UNSUPPORTED_DRM, RendererCapabilities.getFormatSupport(cryptoSupport))

        assertTrue(DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(clear51Aac, true, clearSupport))
        assertFalse(DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(clear51Aac, true, RendererCapabilities.create(C.FORMAT_UNSUPPORTED_SUBTYPE)))
        assertFalse(DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(clear51Aac, true, null))
        assertFalse(DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(clear51Aac, false, clearSupport))
        assertFalse(DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(drmInitAac, true, drmSupport))
        assertFalse(DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(cryptoFlagAac, true, cryptoSupport))
        assertFalse(DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(stereoAac, true, clearSupport))
        assertFalse(DialbirdAudioCapabilities.shouldDeferMediaCodecForMultichannelAac(ac351, true, clearSupport))
    }

    // -------------------------------------------------------------------------
    // D36: FfmpegAudioDecoder releases nativeContext if constructor throws post-init
    // -------------------------------------------------------------------------

    @Test
    @OptIn(UnstableApi::class)
    fun d36_ffmpegAudioDecoderReleasesNativeContextOnPostInitThrowAndRelease() {
        val releasedHandles = ArrayList<Long>()
        val aacFormat = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setSampleRate(48_000)
            .setChannelCount(6)
            .build()

        val ctorError = runCatching {
            object : FfmpegAudioDecoder(aacFormat, 2, 2, 4096, false) {
                override fun isNativeLibraryAvailable(): Boolean = true
                override fun resolveNativeCodecName(mimeType: String): String = "aac"
                override fun initializeNativeContext(
                    codecName: String,
                    extraData: ByteArray?,
                    outputFloat: Boolean,
                    sampleRate: Int,
                    channelCount: Int,
                ): Long = 0x1234L

                override fun releaseNativeContext(context: Long) {
                    releasedHandles.add(context)
                }

                override fun createInputBuffer(): DecoderInputBuffer =
                    DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

                override fun configureInitialInputBufferSize(initialInputBufferSize: Int) {
                    throw OutOfMemoryError("Simulated direct input buffer allocation failure")
                }
            }
        }.exceptionOrNull()

        assertTrue(ctorError is OutOfMemoryError)
        assertEquals(listOf(0x1234L), releasedHandles)

        releasedHandles.clear()
        val okDecoder = object : FfmpegAudioDecoder(aacFormat, 2, 2, 64, false) {
            override fun isNativeLibraryAvailable(): Boolean = true
            override fun resolveNativeCodecName(mimeType: String): String = "aac"
            override fun initializeNativeContext(
                codecName: String,
                extraData: ByteArray?,
                outputFloat: Boolean,
                sampleRate: Int,
                channelCount: Int,
            ): Long = 0x5678L

            override fun releaseNativeContext(context: Long) {
                releasedHandles.add(context)
            }

            override fun createInputBuffer(): DecoderInputBuffer =
                DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

            override fun configureInitialInputBufferSize(initialInputBufferSize: Int) = Unit
        }
        okDecoder.release()
        okDecoder.release()
        assertEquals(listOf(0x5678L), releasedHandles)
    }

    // -------------------------------------------------------------------------
    // D37: lan_editor.html records per-chunk undo incrementally and drains in-place
    // -------------------------------------------------------------------------

    @Test
    fun d37_lanEditorHtmlCommitsChunkUndoByKeyAndClearsSessionPin() {
        val appDir = com.dialbird.app.testing.DialbirdGlobalStateRule.resolveAppDir()
        val htmlFile = File(appDir, "src/main/assets/lan_editor.html")
        assertTrue("Could not locate lan_editor.html at ${htmlFile.path}", htmlFile.isFile)

        val js = htmlFile.readText(Charsets.UTF_8)
        // Verify chunked commit callback and key-indexed group reorder undo (APP-P2-4, >250 groups)
        val moveGrpBody = js.substringAfter("async function moveGrp(").substringBefore("async function saveGroupRow(")
        assertTrue("moveGrp must index previous sortOrders by groupKey", moveGrpBody.contains("prevByKey["))
        assertTrue("moveGrp must record chunkPrev matching patches[k].groupKey", moveGrpBody.contains("chunkPrev.push(prevByKey["))
        assertFalse("moveGrp must not slice old-order prev[] by new-order chunk indices", moveGrpBody.contains("prev.slice(s,e)"))
        // Verify one-shot sessionStorage PIN consumption & clearing on auth failure (APP-P2-4)
        val applyI18nBody = js.substringAfter("function applyI18n()").substringBefore("function switchLanguage(")
        assertTrue("applyI18n must immediately remove one-shot dialbird_editor_pin", applyI18nBody.contains("sessionStorage.removeItem('dialbird_editor_pin')"))
        val apiBody = js.substringAfter("async function api(").substringBefore("async function postChunks(")
        assertTrue("api() must clear stored pin on 401/403", apiBody.contains("401") && apiBody.contains("sessionStorage.removeItem('dialbird_editor_pin')"))
        // Verify in-place undo drainage without wiping newly stacked user entries
        val undoBody = js.substringAfter("async function undoLast()").substringBefore("applyI18n();")
        assertTrue(undoBody.contains("while(u.channelPatches.length)"))
        assertTrue(undoBody.contains("UNDO.splice(index,1)"))
        assertFalse(js.contains("UNDO.length=0"))
    }

    // -------------------------------------------------------------------------
    // D49: PeriodicSyncWorker & TvHomeChannelPublisher refuse locked Plex sessions
    // -------------------------------------------------------------------------

    @Test
    fun d49_periodicSyncAndTvHomeBlockLockedPlexSessionAndNeverFallBackToArbitraryToken() {
        val lockedCfg = PlexConfig(
            enabled = true,
            accountToken = "plex-secret-token",
            serverName = "PlexNAS",
            serverMachineId = "m1",
            serverAccessToken = "srv-tok",
            ownerUserUuid = "owner-uuid",
            activeHomeUserUuid = "",
            homeUserTokens = mapOf("member-uuid" to "plex-secret-xyz"),
            lanBaseUrls = listOf("http://192.168.1.50:32400"),
            homeSessionLocked = true,
        )
        assertEquals("", PeriodicSyncWorker.resolvePlexSyncToken(lockedCfg))
        assertFalse(
            TvHomeChannelPublisher.isPlexWatchNextSessionAuthorized(
                plexConfig = lockedCfg,
                latestCfg = lockedCfg,
                hasActiveProfile = true,
                plexModuleEnabled = true,
                rulesRestrictedLockedReplays = false,
            ),
        )

        // Unlocked session with blank or unknown activeHomeUserUuid must NEVER fall back to an arbitrary token!
        val unlockedBlankUuid = lockedCfg.copy(homeSessionLocked = false, activeHomeUserUuid = "")
        assertEquals("", PeriodicSyncWorker.resolvePlexSyncToken(unlockedBlankUuid))
        val unlockedUnknownUuid = lockedCfg.copy(homeSessionLocked = false, activeHomeUserUuid = "nonexistent-user-uuid")
        assertEquals("", PeriodicSyncWorker.resolvePlexSyncToken(unlockedUnknownUuid))

        val unlockedCfg = lockedCfg.copy(
            homeSessionLocked = false,
            activeHomeUserUuid = "member-uuid",
        )
        assertEquals("plex-secret-xyz", PeriodicSyncWorker.resolvePlexSyncToken(unlockedCfg))
        assertTrue(
            TvHomeChannelPublisher.isPlexWatchNextSessionAuthorized(
                plexConfig = unlockedCfg,
                latestCfg = unlockedCfg,
                hasActiveProfile = true,
                plexModuleEnabled = true,
                rulesRestrictedLockedReplays = false,
            ),
        )
        // Stale caller unlocked while store latest config locked must be rejected
        assertFalse(
            TvHomeChannelPublisher.isPlexWatchNextSessionAuthorized(
                plexConfig = unlockedCfg,
                latestCfg = lockedCfg,
                hasActiveProfile = true,
                plexModuleEnabled = true,
                rulesRestrictedLockedReplays = false,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // D59: es, fr, pt-rBR include non-empty `many` plurals with matching args & escaped apostrophes
    // -------------------------------------------------------------------------

    @Test
    fun d59_romanceLocalesDefineValidManyQuantityOnAllAppPlurals() {
        val resDir = com.dialbird.app.testing.DialbirdGlobalStateRule.resolveSharedStringsDir()
        assertTrue("Could not locate the generated Android strings at ${resDir.path}", File(resDir, "values/strings.xml").isFile)

        val basePlurals = parsePluralsXml(File(resDir, "values/strings.xml"))
        assertTrue("Expected non-empty base plurals set", basePlurals.isNotEmpty())
        val formatSpecifierRegex = Regex("""%(?:(\d+)\$)?[-#+ 0,(]*\d*(?:\.\d+)?[a-zA-Z]""")

        for (dirName in listOf("values-es", "values-fr", "values-pt-rBR")) {
            val locPlurals = parsePluralsXml(File(resDir, "$dirName/strings.xml"))
            assertEquals(basePlurals.keys, locPlurals.keys)
            for ((name, baseItems) in basePlurals) {
                val items = locPlurals.getValue(name)
                val many = items["many"]
                assertNotNull("Missing quantity='many' for $name in $dirName", many)
                assertTrue("Blank quantity='many' for $name in $dirName", many!!.isNotBlank())
                assertFalse("Unescaped apostrophe in $dirName $name[many]: $many", hasUnescapedApostrophe(many))
                val baseOther = baseItems.getValue("other")
                val baseOtherSpecs = formatSpecifierRegex.findAll(baseOther).map { it.value }.toList()
                val manySpecs = formatSpecifierRegex.findAll(many).map { it.value }.toList()
                assertEquals(
                    "Format specifier mismatch for $name[many] in $dirName",
                    baseOtherSpecs,
                    manySpecs,
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // Test helpers (pure JVM, no Robolectric)
    // -------------------------------------------------------------------------

    private fun parsePluralsXml(file: File): Map<String, Map<String, String>> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val out = LinkedHashMap<String, Map<String, String>>()
        val nodes = doc.documentElement.getElementsByTagName("plurals")
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as Element
            val name = el.getAttribute("name")
            val items = LinkedHashMap<String, String>()
            val children = el.getElementsByTagName("item")
            for (j in 0 until children.length) {
                val itemEl = children.item(j) as Element
                items[itemEl.getAttribute("quantity")] = itemEl.textContent
            }
            out[name] = items
        }
        return out
    }

    private fun hasUnescapedApostrophe(raw: String): Boolean {
        var inDoubleQuotes = false
        var escaped = false
        for (ch in raw) {
            if (escaped) {
                escaped = false
                continue
            }
            when (ch) {
                '\\' -> escaped = true
                '"' -> inDoubleQuotes = !inDoubleQuotes
                '\'' -> if (!inDoubleQuotes) return true
            }
        }
        return false
    }

    private class TestContext(
        private val filesRoot: File,
        private val noBackupRoot: File,
    ) : Application() {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.dialbird.app"
        override fun getFilesDir(): File = filesRoot
        override fun getNoBackupFilesDir(): File = noBackupRoot
        override fun getExternalFilesDir(type: String?): File =
            if (type.isNullOrBlank()) filesRoot else File(filesRoot, type).apply { mkdirs() }
    }

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply { if (key != null) pending[key] = values?.toSet() }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?): SharedPreferences.Editor = apply { if (key != null) pending[key] = null }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                for ((k, v) in pending) {
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }
    }
}
