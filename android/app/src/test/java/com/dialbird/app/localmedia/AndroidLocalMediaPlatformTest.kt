package com.dialbird.app.localmedia

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.dialbird.app.MainViewModel
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.testing.InMemorySharedPreferences
import com.dialbird.app.vm.core.NoOpLocalMediaPlatform
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

/**
 * Permanent asserting unit tests for Round 2 G01 Android:
 * verifies production wiring in [MainViewModel] (never [NoOpLocalMediaPlatform]) and exercises the
 * real [AndroidLocalMediaPlatform] for both readable local filesystem paths and read-only Android
 * SAF `content://` tree/document grants (Open-once, Add-folder, player URI resolution, disconnect,
 * same-path different-volume detection, and reconnect).
 */
class AndroidLocalMediaPlatformTest {

    private class PrefsContext(
        private val prefs: SharedPreferences,
    ) : Application() {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
    }

    @Test
    fun mainViewModelProductionFactoryWiresRealAndroidLocalMediaPlatformNotNoOp() {
        val prefs = InMemorySharedPreferences()
        val ctx = PrefsContext(prefs)
        val platform = MainViewModel.createLocalMediaPlatform(ctx)

        assertFalse("MainViewModel must never wire NoOpLocalMediaPlatform", platform is NoOpLocalMediaPlatform)
        assertTrue(platform is AndroidLocalMediaPlatform)
        // MainViewModel leaves launcher lambdas null (Compose UI uses MainActivity CompositionLocals).
        assertFalse("supportsFolderPicker must be false when launcher lambda is null", platform.supportsFolderPicker)
        assertFalse("supportsSingleFilePicker must be false when launcher lambda is null", platform.supportsSingleFilePicker)
        assertNull(runBlocking { platform.pickFolder() })
        assertNull(runBlocking { platform.pickSingleFile() })
        assertNotEquals("noop", platform.platformFs.deviceId)
        assertTrue(platform.platformFs.deviceId.startsWith("android-"))

        // Device ID is persisted stably across restarts.
        val platformAfterRestart = MainViewModel.createLocalMediaPlatform(ctx)
        assertEquals(platform.platformFs.deviceId, platformAfterRestart.platformFs.deviceId)
    }

    @Test
    fun localFileFlowSupportsOpenOnceAddFolderDisconnectVolumeSwapAndReconnect() = runBlocking {
        val tempDir = Files.createTempDirectory("dialbird-android-g01-").toFile()
        val prefs = InMemorySharedPreferences()
        val ctx = PrefsContext(prefs)
        val activeVolumeId = AtomicReference("vol-android-original")
        val platform = AndroidLocalMediaPlatform(
            context = ctx,
            fileVolumeIdResolver = { activeVolumeId.get() },
        )
        val fs = platform.platformFs
        try {
            val libraryDir = File(tempDir, "Movies").apply { mkdirs() }
            val subDir = File(libraryDir, "SciFi").apply { mkdirs() }
            val payload1 = ByteArray(131_072) { idx -> (idx % 251).toByte() }
            val payload2 = ByteArray(131_072) { idx -> if (idx == 131_071) 0x7F else (idx % 251).toByte() }
            val movie1 = File(subDir, "Arrival (2016).mkv").apply { writeBytes(payload1) }
            val subtitle1 = File(subDir, "Arrival (2016).en.srt").apply { writeText("1\n00:00:01,000 --> 00:00:02,000\nHello\n") }
            val soloDir = File(tempDir, "Solo").apply { mkdirs() }
            val soloMovie = File(soloDir, "SoloClip.mp4").apply { writeBytes(payload2) }
            val soloSibling = File(soloDir, "PrivateSibling.mp4").apply { writeBytes(ByteArray(2048) { 0x33 }) }

            // 1. Open-once single file: probe + inspect + fingerprint + playable URI (blocks sibling!).
            val soloProbe = fs.probeRoot(soloMovie.absolutePath, LocalRootScope.SINGLE_FILE)
            assertEquals(LocalPermissionStatus.GRANTED, soloProbe.permissionStatus)
            assertEquals("vol-android-original", soloProbe.volumeId)
            val soloEntry = fs.inspectSingleFile(soloMovie.absolutePath)
            assertNotNull(soloEntry)
            assertEquals("SoloClip.mp4", soloEntry!!.fileName)
            assertEquals(payload2.size.toLong(), soloEntry.sizeBytes)
            assertFalse(soloEntry.isDirectory)

            val soloFp = fs.computeLightweightFingerprint(soloMovie.absolutePath, "SoloClip.mp4", "", soloEntry.sizeBytes)
            assertEquals(64, soloFp.length)
            val soloAsset = LocalMediaAssetEntity(
                assetId = "lma-solo",
                rootId = "lmr-solo",
                relativePath = "SoloClip.mp4",
                fileName = "SoloClip.mp4",
            )
            val soloPlayable = fs.resolvePlayableUri(soloMovie.absolutePath, soloAsset)
            assertEquals(soloMovie.canonicalFile.toURI().toString(), soloPlayable)

            val siblingAsset = soloAsset.copy(
                assetId = "lma-sib",
                relativePath = soloSibling.name,
                fileName = soloSibling.name,
            )
            assertNull("Single-file root must never resolve a sibling file", fs.resolvePlayableUri(soloMovie.absolutePath, siblingAsset))

            // 2. Add-folder: probe + batched enumeration + distinct head/tail fingerprints + traversal block.
            val dirProbe = fs.probeRoot(libraryDir.absolutePath, LocalRootScope.DIRECTORY)
            assertEquals(LocalPermissionStatus.GRANTED, dirProbe.permissionStatus)
            assertEquals("vol-android-original", dirProbe.volumeId)

            val discovered = ArrayList<LocalMediaFsEntry>()
            fs.enumerateDirectoryBatches(libraryDir.absolutePath, batchSize = 1) { batch ->
                assertTrue(batch.size <= 1)
                discovered.addAll(batch)
            }
            assertEquals(setOf("SciFi/Arrival (2016).mkv", "SciFi/Arrival (2016).en.srt"), discovered.map { it.relativePath }.toSet())

            val movieFp = fs.computeLightweightFingerprint(libraryDir.absolutePath, "SciFi/Arrival (2016).mkv", "", payload1.size.toLong())
            assertEquals(64, movieFp.length)
            assertNotEquals("Same-size files with different tail bytes must produce distinct fingerprints", soloFp, movieFp)

            val dirAsset = LocalMediaAssetEntity(
                assetId = "lma-1",
                rootId = "lmr-dir",
                relativePath = "SciFi/Arrival (2016).mkv",
                fileName = "Arrival (2016).mkv",
            )
            assertEquals(movie1.canonicalFile.toURI().toString(), fs.resolvePlayableUri(libraryDir.absolutePath, dirAsset))
            assertEquals(
                subtitle1.canonicalFile.toURI().toString(),
                fs.resolvePlayableUri(
                    libraryDir.absolutePath,
                    dirAsset.copy(relativePath = "SciFi/Arrival (2016).en.srt", fileName = "Arrival (2016).en.srt"),
                ),
            )
            val traversalAsset = dirAsset.copy(relativePath = "../Solo/PrivateSibling.mp4", fileName = "PrivateSibling.mp4")
            assertNull("Directory root must reject .. path traversal", fs.resolvePlayableUri(libraryDir.absolutePath, traversalAsset))

            // 3. Disconnect: rename folder away -> probe reports DISCONNECTED and playable URI is null.
            val disconnectedBackup = File(tempDir, "Movies-detached")
            assertTrue(libraryDir.renameTo(disconnectedBackup))
            assertEquals(LocalPermissionStatus.DISCONNECTED, fs.probeRoot(libraryDir.absolutePath, LocalRootScope.DIRECTORY).permissionStatus)
            assertNull(fs.resolvePlayableUri(libraryDir.absolutePath, dirAsset))

            // 4. Same-path different-volume swap: mount an unrelated folder at the same path with a new volumeId.
            assertTrue(libraryDir.mkdirs())
            File(libraryDir, "Unrelated.mkv").writeBytes(ByteArray(1024) { 0x55 })
            activeVolumeId.set("vol-android-different-usb")
            val swappedProbe = fs.probeRoot(libraryDir.absolutePath, LocalRootScope.DIRECTORY)
            assertEquals(LocalPermissionStatus.GRANTED, swappedProbe.permissionStatus)
            assertNotEquals(
                "Replacement drive at the same path must expose a distinct volumeId so LocalMediaScanner rejects substitution",
                dirProbe.volumeId,
                swappedProbe.volumeId,
            )

            // 5. Reconnect original drive: original volumeId + content fingerprint restored.
            libraryDir.deleteRecursively()
            assertTrue(disconnectedBackup.renameTo(libraryDir))
            activeVolumeId.set("vol-android-original")
            val reconnectedProbe = fs.probeRoot(libraryDir.absolutePath, LocalRootScope.DIRECTORY)
            assertEquals(LocalPermissionStatus.GRANTED, reconnectedProbe.permissionStatus)
            assertEquals(dirProbe.volumeId, reconnectedProbe.volumeId)
            assertEquals(
                movieFp,
                fs.computeLightweightFingerprint(libraryDir.absolutePath, "SciFi/Arrival (2016).mkv", "", payload1.size.toLong()),
            )
            assertEquals(movie1.canonicalFile.toURI().toString(), fs.resolvePlayableUri(libraryDir.absolutePath, dirAsset))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun safReadOnlyFlowEnforcesMpvStreamSecurityConfinementVolumeIdentityAndRevocation() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val ctx = PrefsContext(prefs)

        val grantedUris = LinkedHashSet<String>()
        val treeUri = "content://com.android.externalstorage.documents/tree/1234-5678%3ACinema"
        val childDocId = "1234-5678:Cinema/BladeRunner.mkv"
        val childDocUri =
            "content://com.android.externalstorage.documents/tree/1234-5678%3ACinema/document/1234-5678%3ACinema%2FBladeRunner.mkv"
        val outsideDocId = "1234-5678:Private/Secret.mkv"
        val outsideDocUri =
            "content://com.android.externalstorage.documents/tree/1234-5678%3ACinema/document/1234-5678%3APrivate%2FSecret.mkv"
        val singleDocUri =
            "content://com.android.externalstorage.documents/document/primary%3ADownloads%2FSolo.mkv"

        var treeMounted = true
        var treeGrantActive = true
        var rootDocIdOverride = "1234-5678:Cinema"

        val fakeSafBridge = object : AndroidLocalMediaPlatform.SafBridge {
            private fun currentGrants(): List<MpvStreamSecurity.PersistedUriGrant> =
                grantedUris.map { MpvStreamSecurity.PersistedUriGrant(it, isReadPermission = true) }

            override fun ensureReadOnlyGrant(uriString: String): Boolean {
                if (uriString == treeUri && !treeGrantActive) return false
                grantedUris.add(uriString)
                return isGrantedReadUri(uriString)
            }

            override fun isGrantedReadUri(uriString: String): Boolean =
                MpvStreamSecurity.isContentUriCoveredByPersistedGrants(uriString, currentGrants()) ||
                    MpvStreamSecurity.isTreeRootGrantCoveredByPersistedGrants(uriString, currentGrants())

            override fun queryRoot(rootUriString: String, scope: LocalRootScope): AndroidLocalMediaPlatform.SafMetaResult {
                if (rootUriString == treeUri) {
                    if (!treeGrantActive) return AndroidLocalMediaPlatform.SafMetaResult.Revoked
                    if (!treeMounted) return AndroidLocalMediaPlatform.SafMetaResult.Disconnected
                    return AndroidLocalMediaPlatform.SafMetaResult.Found(
                        AndroidLocalMediaPlatform.SafDocumentMeta(
                            documentId = rootDocIdOverride,
                            displayName = "Cinema",
                            mimeType = "vnd.android.document/directory",
                            sizeBytes = 0L,
                            modifiedEpochMs = 1_000L,
                            isDirectory = true,
                        ),
                    )
                }
                if (rootUriString == singleDocUri) {
                    return AndroidLocalMediaPlatform.SafMetaResult.Found(
                        AndroidLocalMediaPlatform.SafDocumentMeta(
                            documentId = "primary:Downloads/Solo.mkv",
                            displayName = "Solo.mkv",
                            mimeType = "video/x-matroska",
                            sizeBytes = 4096L,
                            modifiedEpochMs = 2_000L,
                            isDirectory = false,
                        ),
                    )
                }
                return AndroidLocalMediaPlatform.SafMetaResult.Disconnected
            }

            override suspend fun listChildren(treeUriString: String, parentDocumentId: String, remaining: Int): AndroidLocalMediaPlatform.SafChildrenResult =
                if (parentDocumentId == rootDocIdOverride) {
                    AndroidLocalMediaPlatform.SafChildrenResult.Entries(
                        listOf(
                            AndroidLocalMediaPlatform.SafDocumentMeta(
                                documentId = childDocId,
                                displayName = "BladeRunner.mkv",
                                mimeType = "video/x-matroska",
                                sizeBytes = 8192L,
                                modifiedEpochMs = 3_000L,
                                isDirectory = false,
                            ),
                        ),
                    )
                } else {
                    AndroidLocalMediaPlatform.SafChildrenResult.Entries(emptyList())
                }

            override fun buildChildDocumentUri(treeUriString: String, childDocumentId: String): String =
                when (childDocumentId) {
                    childDocId -> childDocUri
                    outsideDocId -> outsideDocUri
                    else -> "$treeUriString/document/$childDocumentId"
                }

            override fun readHeadTailSample(
                documentUriString: String,
                sampleWindowBytes: Int,
            ): AndroidLocalMediaPlatform.HeadTailSample {
                val bytes = "saf-media:$documentUriString".encodeToByteArray()
                return AndroidLocalMediaPlatform.HeadTailSample(
                    sizeBytes = bytes.size.toLong(),
                    headBytes = bytes,
                    tailBytes = bytes,
                )
            }
        }

        val platform = AndroidLocalMediaPlatform(context = ctx, safBridge = fakeSafBridge)
        val fs = platform.platformFs

        // 1. SAF single-file open
        val singleProbe = fs.probeRoot(singleDocUri, LocalRootScope.SINGLE_FILE)
        assertEquals(LocalPermissionStatus.GRANTED, singleProbe.permissionStatus)
        assertEquals("saf-vol:com.android.externalstorage.documents:primary", singleProbe.volumeId)
        val singleEntry = fs.inspectSingleFile(singleDocUri)
        assertEquals("Solo.mkv", singleEntry?.fileName)
        assertEquals(
            singleDocUri,
            fs.resolvePlayableUri(
                singleDocUri,
                LocalMediaAssetEntity(
                    assetId = "lma-saf-solo",
                    rootId = "lmr-saf-solo",
                    providerFileId = "primary:Downloads/Solo.mkv",
                    relativePath = "Solo.mkv",
                    fileName = "Solo.mkv",
                ),
            ),
        )

        // 2. SAF tree probe, scan, fingerprint, and MpvStreamSecurity confinement check
        val treeProbe = fs.probeRoot(treeUri, LocalRootScope.DIRECTORY)
        assertEquals(LocalPermissionStatus.GRANTED, treeProbe.permissionStatus)
        assertEquals("saf-vol:com.android.externalstorage.documents:1234-5678", treeProbe.volumeId)

        val entries = ArrayList<LocalMediaFsEntry>()
        fs.enumerateDirectoryBatches(treeUri, batchSize = 16) { entries.addAll(it) }
        assertEquals(listOf("BladeRunner.mkv"), entries.map { it.fileName })

        val safFp = fs.computeLightweightFingerprint(treeUri, "BladeRunner.mkv", childDocId, 8192L)
        assertEquals(64, safFp.length)

        val childAsset = LocalMediaAssetEntity(
            assetId = "lma-saf-1",
            rootId = "lmr-saf-tree",
            providerFileId = childDocId,
            relativePath = "BladeRunner.mkv",
            fileName = "BladeRunner.mkv",
        )
        assertEquals(childDocUri, fs.resolvePlayableUri(treeUri, childAsset))

        // Out-of-tree document ID MUST be rejected by MpvStreamSecurity confinement!
        val escapedAsset = childAsset.copy(providerFileId = outsideDocId, relativePath = "Secret.mkv")
        assertNull(
            "Out-of-tree SAF document must be blocked by MpvStreamSecurity persisted-grant containment",
            fs.resolvePlayableUri(treeUri, escapedAsset),
        )

        // 3. Disconnect & USB volume swap detection & Revocation
        treeMounted = false
        assertEquals(LocalPermissionStatus.DISCONNECTED, fs.probeRoot(treeUri, LocalRootScope.DIRECTORY).permissionStatus)

        treeMounted = true
        rootDocIdOverride = "ABCD-EF01:Cinema"
        val swappedProbe = fs.probeRoot(treeUri, LocalRootScope.DIRECTORY)
        assertEquals("saf-vol:com.android.externalstorage.documents:abcd-ef01", swappedProbe.volumeId)
        assertNotEquals(treeProbe.volumeId, swappedProbe.volumeId)

        treeGrantActive = false
        grantedUris.remove(treeUri)
        assertEquals(LocalPermissionStatus.REVOKED, fs.probeRoot(treeUri, LocalRootScope.DIRECTORY).permissionStatus)
        assertNull(fs.resolvePlayableUri(treeUri, childAsset))

        // 4. Case-insensitive CONTENT:// scheme, literal '+' preservation, displayName traversal sanitization, and MpvStreamSecurity B-H9 / LOW-18.
        val upperTreeUri = "CONTENT://com.android.externalstorage.documents/tree/1234-5678%3ACinema"
        assertTrue(AndroidLocalMediaPlatform.isSafTreeUri(upperTreeUri))
        assertEquals(
            "saf-vol:com.android.externalstorage.documents:1234-5678",
            AndroidLocalMediaPlatform.extractSafVolumeId(upperTreeUri, ""),
        )
        assertEquals("1234-5678:Cinema", AndroidLocalMediaPlatform.extractDocumentIdFromUri(upperTreeUri))

        val plusDocUri = "content://com.android.externalstorage.documents/document/primary%3AMovies%2FC++_Guide.mp4"
        assertEquals("primary:Movies/C++_Guide.mp4", AndroidLocalMediaPlatform.extractDocumentIdFromUri(plusDocUri))

        val grants = listOf(MpvStreamSecurity.PersistedUriGrant(treeUri, isReadPermission = true))
        assertFalse(
            "Colon-less childDocId must not bypass colon-prefixed tree grant confinement (B-H9)",
            MpvStreamSecurity.isContentUriCoveredByPersistedGrants(
                "content://com.android.externalstorage.documents/tree/1234-5678%3ACinema/document/arbitrary",
                grants,
            ),
        )
        assertFalse(
            "Double-encoded traversal (%252e%252e) must be rejected (LOW-18)",
            MpvStreamSecurity.isContentUriCoveredByPersistedGrants(
                "content://com.android.externalstorage.documents/tree/1234-5678%3ACinema/document/1234-5678%3ACinema%2F%252e%252e%2FPrivate%2FSecret.mkv",
                grants,
            ),
        )
        assertFalse(
            "Whitespace in SAF authority must be rejected instead of trimmed (LOW-18)",
            MpvStreamSecurity.isContentUriCoveredByPersistedGrants(
                "content://com.android.externalstorage.documents /tree/1234-5678%3ACinema/document/1234-5678%3ACinema%2FBladeRunner.mkv",
                grants,
            ),
        )
        assertNull(
            "NTFS ADS ':' in relativePath must be rejected",
            AndroidLocalMediaPlatform.resolveContainedLocalFile("/tmp", "movie.mkv:hidden"),
        )
        assertNull(
            "Control characters in relativePath must be rejected",
            AndroidLocalMediaPlatform.resolveContainedLocalFile("/tmp", "movie\u0000.mkv"),
        )
    }
}
