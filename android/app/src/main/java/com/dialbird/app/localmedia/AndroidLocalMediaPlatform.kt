package com.dialbird.app.localmedia

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.core.content.edit
import androidx.core.net.toUri
import com.dialbird.app.data.db.LocalMediaAssetEntity
import com.dialbird.app.player.MpvStreamSecurity
import com.dialbird.app.player.SharedMpvStreamSecurity
import com.dialbird.app.vm.core.LocalMediaPlatform
import com.dialbird.app.vm.core.PickedLocalMediaRef
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * Production Android [LocalMediaPlatform] implementing strictly read-only access to both
 * Android SAF `content://` tree/document URIs (completely separate from writable DVR SAF) and
 * readable local `File` paths (G01).
 *
 * Guarantees:
 * - Never requests `FLAG_GRANT_WRITE_URI_PERMISSION` and never writes, renames, or deletes user files.
 * - Registers and checks read-only SAF grants via [MpvStreamSecurity] so Media3 and Android libmpv
 *   enforce the exact same confinement rules.
 * - Extracts durable SAF storage volume IDs (`<authority>:<volume>`) and local filesystem store IDs
 *   so same-path / different-volume swaps are detected and rejected by [LocalMediaScanner].
 */
class AndroidLocalMediaPlatform internal constructor(
    context: Context,
    folderPickerLauncher: (suspend () -> PickedLocalMediaRef?)? = null,
    singleFilePickerLauncher: (suspend () -> PickedLocalMediaRef?)? = null,
    override val supportsFolderPicker: Boolean = (folderPickerLauncher != null),
    override val supportsSingleFilePicker: Boolean = (singleFilePickerLauncher != null),
    private val safBridge: SafBridge = RealAndroidSafBridge(context.applicationContext),
    private val fileVolumeIdResolver: (File) -> String = ::resolveLocalFileVolumeId,
    deviceIdOverride: String? = null,
) : LocalMediaPlatform {

    private val folderPickerFn: (suspend () -> PickedLocalMediaRef?)? = folderPickerLauncher
    private val singleFilePickerFn: (suspend () -> PickedLocalMediaRef?)? = singleFilePickerLauncher

    constructor(
        context: Context,
        supportsFolderPicker: Boolean = false,
        supportsSingleFilePicker: Boolean = false,
        folderPickerLauncher: (suspend () -> PickedLocalMediaRef?)? = null,
        singleFilePickerLauncher: (suspend () -> PickedLocalMediaRef?)? = null,
    ) : this(
        context = context,
        folderPickerLauncher = folderPickerLauncher,
        singleFilePickerLauncher = singleFilePickerLauncher,
        supportsFolderPicker = supportsFolderPicker && folderPickerLauncher != null,
        supportsSingleFilePicker = supportsSingleFilePicker && singleFilePickerLauncher != null,
        safBridge = RealAndroidSafBridge(context.applicationContext),
        fileVolumeIdResolver = ::resolveLocalFileVolumeId,
        deviceIdOverride = null,
    )

    private val appContext: Context = context.applicationContext

    override val platformFs: LocalMediaPlatformFs = AndroidLocalMediaPlatformFs(
        deviceId = deviceIdOverride?.takeIf { it.isNotBlank() } ?: resolveOrCreateAndroidDeviceId(appContext),
        safBridge = safBridge,
        fileVolumeIdResolver = fileVolumeIdResolver,
    )

    override suspend fun pickFolder(): PickedLocalMediaRef? = folderPickerFn?.invoke()

    override suspend fun pickSingleFile(): PickedLocalMediaRef? = singleFilePickerFn?.invoke()

    /** Strictly read-only SAF document metadata projection. */
    internal data class SafDocumentMeta(
        val documentId: String,
        val displayName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val modifiedEpochMs: Long,
        val isDirectory: Boolean,
    )

    /** Result of opening a read-only SAF document metadata query. */
    internal sealed interface SafMetaResult {
        data class Found(val meta: SafDocumentMeta) : SafMetaResult
        data object Revoked : SafMetaResult
        data object Disconnected : SafMetaResult
    }

    /** Result of listing immediate children of a SAF directory document. */
    internal sealed interface SafChildrenResult {
        data class Entries(val children: List<SafDocumentMeta>) : SafChildrenResult
        data class Failed(val reason: String) : SafChildrenResult
    }

    /** Bounded read-only head/tail byte sample from a SAF document. */
    internal data class HeadTailSample(
        val sizeBytes: Long,
        val headBytes: ByteArray,
        val tailBytes: ByteArray,
    )

    /**
     * Narrow, strictly read-only SAF bridge backed by Android's `ContentResolver`, `DocumentsContract`,
     * and [MpvStreamSecurity]. Injectable for pure-JVM unit tests without Robolectric.
     */
    internal interface SafBridge {
        fun ensureReadOnlyGrant(uriString: String): Boolean
        fun isGrantedReadUri(uriString: String): Boolean
        fun queryRoot(rootUriString: String, scope: LocalRootScope): SafMetaResult
        suspend fun listChildren(treeUriString: String, parentDocumentId: String, remaining: Int): SafChildrenResult
        fun buildChildDocumentUri(treeUriString: String, childDocumentId: String): String?
        fun readHeadTailSample(documentUriString: String, sampleWindowBytes: Int): HeadTailSample?
    }

    private class RealAndroidSafBridge(
        private val appContext: Context,
    ) : SafBridge {
        override fun ensureReadOnlyGrant(uriString: String): Boolean {
            if (isGrantedReadUri(uriString)) return true
            MpvStreamSecurity.takeReadOnlySafPermission(appContext, uriString)
            return isGrantedReadUri(uriString)
        }

        override fun isGrantedReadUri(uriString: String): Boolean =
            MpvStreamSecurity.isAppOwnedContentUri(appContext, uriString) ||
                MpvStreamSecurity.isGrantedSafReadUri(appContext, uriString) ||
                MpvStreamSecurity.isGrantedSafTreeRoot(appContext, uriString)

        override fun queryRoot(rootUriString: String, scope: LocalRootScope): SafMetaResult {
            val rawUri = runCatching { rootUriString.toUri() }.getOrNull() ?: return SafMetaResult.Disconnected
            val queryUri = if (scope == LocalRootScope.DIRECTORY) {
                val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(rawUri) }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: return SafMetaResult.Disconnected
                runCatching { DocumentsContract.buildDocumentUriUsingTree(rawUri, treeDocId) }.getOrNull()
                    ?: return SafMetaResult.Disconnected
            } else {
                rawUri
            }
            return querySingleDocumentMeta(queryUri, scope)
        }

        private fun querySingleDocumentMeta(uri: Uri, scope: LocalRootScope): SafMetaResult {
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            return try {
                val cursor = appContext.contentResolver.query(uri, projection, null, null, null)
                    ?: return SafMetaResult.Disconnected
                cursor.use { c ->
                    if (!c.moveToFirst()) return SafMetaResult.Disconnected
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                    val docId = if (idIdx >= 0) c.getString(idIdx).orEmpty() else ""
                    val displayName = (if (nameIdx >= 0) c.getString(nameIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: queryOpenableDisplayName(uri)
                        ?: uri.lastPathSegment.orEmpty()
                    val mimeType = (if (mimeIdx >= 0) c.getString(mimeIdx) else null)
                        ?.takeIf { it.isNotBlank() }
                        ?: runCatching { appContext.contentResolver.getType(uri) }.getOrNull().orEmpty()
                    val sizeBytes = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx).coerceAtLeast(0L) else 0L
                    val modifiedMs = if (modIdx >= 0 && !c.isNull(modIdx)) c.getLong(modIdx).coerceAtLeast(0L) else 0L
                    val isDir = mimeType.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true)
                    if (scope == LocalRootScope.DIRECTORY && !isDir) return SafMetaResult.Disconnected
                    if (scope == LocalRootScope.SINGLE_FILE && isDir) return SafMetaResult.Disconnected
                    SafMetaResult.Found(
                        SafDocumentMeta(
                            documentId = docId.ifBlank {
                                if (scope == LocalRootScope.DIRECTORY) {
                                    runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
                                } else {
                                    runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull().orEmpty()
                                }
                            },
                            displayName = sanitizeDisplayName(displayName),
                            mimeType = mimeType,
                            sizeBytes = sizeBytes,
                            modifiedEpochMs = modifiedMs,
                            isDirectory = isDir,
                        ),
                    )
                }
            } catch (_: SecurityException) {
                SafMetaResult.Revoked
            } catch (_: Exception) {
                SafMetaResult.Disconnected
            }
        }

        private fun queryOpenableDisplayName(uri: Uri): String? = runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx)?.takeIf { it.isNotBlank() } else null
            }
        }.getOrNull()

        override suspend fun listChildren(treeUriString: String, parentDocumentId: String, remaining: Int): SafChildrenResult {
            val treeUri = runCatching { treeUriString.toUri() }.getOrNull()
                ?: return SafChildrenResult.Failed("Invalid SAF tree URI")
            val childrenUri = runCatching {
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
            }.getOrNull() ?: return SafChildrenResult.Failed("Invalid SAF child URI")
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            return try {
                val cursor = appContext.contentResolver.query(childrenUri, projection, null, null, null)
                    ?: return SafChildrenResult.Failed("Directory unreadable")
                val out = ArrayList<SafDocumentMeta>()
                cursor.use { c ->
                    val idIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                    val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                    val modIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    while (c.moveToNext()) {
                        currentCoroutineContext().ensureActive()
                        check(out.size < remaining) { "Local library entry limit exceeded" }
                        val docId = if (idIdx >= 0) c.getString(idIdx).orEmpty() else ""
                        if (docId.isBlank()) continue
                        val name = sanitizeDisplayName(if (nameIdx >= 0) c.getString(nameIdx).orEmpty() else "")
                        if (name.isBlank()) continue
                        val mime = if (mimeIdx >= 0) c.getString(mimeIdx).orEmpty() else ""
                        val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx).coerceAtLeast(0L) else 0L
                        val mod = if (modIdx >= 0 && !c.isNull(modIdx)) c.getLong(modIdx).coerceAtLeast(0L) else 0L
                        out.add(
                            SafDocumentMeta(
                                documentId = docId,
                                displayName = name,
                                mimeType = mime,
                                sizeBytes = size,
                                modifiedEpochMs = mod,
                                isDirectory = mime.equals(DocumentsContract.Document.MIME_TYPE_DIR, ignoreCase = true),
                            ),
                        )
                    }
                }
                SafChildrenResult.Entries(out)
            } catch (e: IllegalStateException) {
                throw e
            } catch (e: SecurityException) {
                SafChildrenResult.Failed(e.message ?: "Permission denied")
            } catch (e: Exception) {
                SafChildrenResult.Failed(e.message ?: "Failed reading SAF directory")
            }
        }

        override fun buildChildDocumentUri(treeUriString: String, childDocumentId: String): String? {
            if (childDocumentId.isBlank()) return null
            val treeUri = runCatching { treeUriString.toUri() }.getOrNull() ?: return null
            return runCatching {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocumentId).toString()
            }.getOrNull()
        }

        override fun readHeadTailSample(documentUriString: String, sampleWindowBytes: Int): HeadTailSample? {
            val uri = runCatching { documentUriString.toUri() }.getOrNull() ?: return null
            val window = sampleWindowBytes.coerceIn(1_024, LocalMediaFingerprinter.SAMPLE_WINDOW_BYTES)
            return runCatching {
                appContext.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        val channel = fis.channel
                        val totalSize = runCatching { channel.size() }.getOrDefault(-1L)
                        if (totalSize >= 0L) {
                            val headLen = minOf(totalSize, window.toLong()).toInt()
                            val head = readChannelFully(channel, 0L, headLen)
                            val tail = if (totalSize > window.toLong()) {
                                val tailLen = minOf(totalSize, window.toLong()).toInt()
                                readChannelFully(channel, totalSize - tailLen.toLong(), tailLen)
                            } else {
                                head
                            }
                            HeadTailSample(sizeBytes = totalSize, headBytes = head, tailBytes = tail)
                        } else {
                            // Non-seekable stream fallback: bounded head read loop to handle short reads.
                            val buf = ByteArray(window)
                            val n = LocalMediaFileUtils.readFixedPrefixFully(
                                readFn = { b, off, len -> fis.read(b, off, len) },
                                buffer = buf,
                                targetLength = window,
                            )
                            val head = if (n == buf.size) buf else buf.copyOf(n)
                            HeadTailSample(sizeBytes = n.toLong(), headBytes = head, tailBytes = head)
                        }
                    }
                }
            }.getOrNull()
        }

        private fun readChannelFully(channel: java.nio.channels.FileChannel, pos: Long, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            val out = ByteArray(length)
            val bb = ByteBuffer.wrap(out)
            var cursor = pos
            while (bb.hasRemaining()) {
                val read = channel.read(bb, cursor)
                if (read <= 0) break
                cursor += read
            }
            return if (bb.position() == length) out else out.copyOf(bb.position())
        }
    }

    internal class AndroidLocalMediaPlatformFs(
        override val deviceId: String,
        private val safBridge: SafBridge,
        private val fileVolumeIdResolver: (File) -> String,
    ) : LocalMediaPlatformFs {

        override suspend fun probeRoot(
            platformAccessRef: String,
            scope: LocalRootScope,
        ): LocalRootProbeResult {
            val trimmed = platformAccessRef.trim()
            if (trimmed.isEmpty() || hasControlChars(trimmed)) {
                return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
            }
            if (trimmed.startsWith("content://", ignoreCase = true)) {
                val hasGrant = safBridge.ensureReadOnlyGrant(trimmed) || safBridge.isGrantedReadUri(trimmed)
                if (!hasGrant) {
                    return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.REVOKED)
                }
                return when (val metaRes = safBridge.queryRoot(trimmed, scope)) {
                    is SafMetaResult.Found -> {
                        val meta = metaRes.meta
                        val volumeId = extractSafVolumeId(trimmed, meta.documentId)
                        LocalRootProbeResult(
                            permissionStatus = LocalPermissionStatus.GRANTED,
                            volumeId = volumeId,
                            displayName = meta.displayName.ifBlank { trimmed },
                        )
                    }
                    SafMetaResult.Revoked -> LocalRootProbeResult(permissionStatus = LocalPermissionStatus.REVOKED)
                    SafMetaResult.Disconnected -> LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
                }
            }

            val localFile = parseLocalFileRef(trimmed)
                ?: return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
            if (!localFile.exists() || !localFile.canRead()) {
                return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
            }
            val matchesScope = when (scope) {
                LocalRootScope.DIRECTORY -> localFile.isDirectory
                LocalRootScope.SINGLE_FILE -> localFile.isFile
            }
            if (!matchesScope) {
                return LocalRootProbeResult(permissionStatus = LocalPermissionStatus.DISCONNECTED)
            }
            return LocalRootProbeResult(
                permissionStatus = LocalPermissionStatus.GRANTED,
                volumeId = runCatching { fileVolumeIdResolver(localFile) }.getOrDefault(""),
                displayName = localFile.name.ifBlank { localFile.path },
            )
        }

        override suspend fun enumerateDirectoryBatches(
            platformAccessRef: String,
            batchSize: Int,
            onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
        ) {
            val trimmed = platformAccessRef.trim()
            check(trimmed.isNotEmpty() && !hasControlChars(trimmed)) { "Invalid local folder" }
            val step = batchSize.coerceIn(1, MAX_BATCH_SIZE)
            if (trimmed.startsWith("content://", ignoreCase = true)) {
                enumerateSafTreeBatches(trimmed, step, onBatch)
            } else {
                val rootDir = checkNotNull(parseLocalFileRef(trimmed)) { "Invalid local folder" }
                check(rootDir.isDirectory && rootDir.canRead()) { "Local media folder is unavailable" }
                enumerateLocalDirectoryBatches(rootDir, step, onBatch)
            }
        }

        private suspend fun enumerateSafTreeBatches(
            treeUriString: String,
            batchSize: Int,
            onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
        ) {
            check(safBridge.isGrantedReadUri(treeUriString)) { "Local media access was revoked" }
            val rootMeta = (safBridge.queryRoot(treeUriString, LocalRootScope.DIRECTORY) as? SafMetaResult.Found)?.meta
                ?: error("Local media folder is unavailable")
            val rootDocId = rootMeta.documentId.ifBlank { error("Missing document identifier") }

            val queue = ArrayDeque<Triple<String, String, Int>>()
            val visited = HashSet<String>()
            queue.add(Triple(rootDocId, "", 0))
            visited.add(rootDocId)
            val batch = ArrayList<LocalMediaFsEntry>(batchSize)
            var seenEntries = 0

            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (parentId, parentRel, depth) = queue.removeFirst()
                check(depth < MAX_WALK_DEPTH) { "Local library folder depth limit exceeded" }
                when (val childrenRes = safBridge.listChildren(treeUriString, parentId, MAX_ENTRIES - seenEntries)) {
                    is SafChildrenResult.Failed -> {
                        if (depth == 0) error(childrenRes.reason)
                        batch.add(
                            LocalMediaFsEntry(
                                providerFileId = parentId,
                                relativePath = parentRel,
                                fileName = parentRel.substringAfterLast('/'),
                                isDirectory = true,
                                accessible = false,
                                inaccessibleReason = childrenRes.reason,
                            ),
                        )
                    }
                    is SafChildrenResult.Entries -> {
                        val sorted = childrenRes.children.sortedBy { it.displayName.lowercase(Locale.ROOT) }
                        for (child in sorted) {
                            check(seenEntries < MAX_ENTRIES) { "Local library entry limit exceeded" }
                            currentCoroutineContext().ensureActive()
                            val safeName = sanitizeDisplayName(child.displayName)
                            if (safeName.isEmpty()) continue
                            val rel = if (parentRel.isEmpty()) safeName else "$parentRel/$safeName"
                            if (!LocalMediaFileUtils.isSafeRelativeMediaPath(rel)) continue
                            if (child.isDirectory) {
                                if (visited.add(child.documentId)) {
                                    seenEntries++
                                    queue.add(Triple(child.documentId, rel, depth + 1))
                                }
                            } else {
                                seenEntries++
                                batch.add(
                                    LocalMediaFsEntry(
                                        providerFileId = child.documentId,
                                        relativePath = rel,
                                        fileName = safeName,
                                        isDirectory = false,
                                        sizeBytes = child.sizeBytes.coerceAtLeast(0L),
                                        modifiedEpochMs = child.modifiedEpochMs.coerceAtLeast(0L),
                                        mimeType = child.mimeType,
                                        accessible = true,
                                    ),
                                )
                                if (batch.size >= batchSize) {
                                    onBatch(batch.toList())
                                    batch.clear()
                                }
                            }
                        }
                    }
                }
                if (batch.size >= batchSize) {
                    onBatch(batch.toList())
                    batch.clear()
                }
            }
            if (batch.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                onBatch(batch.toList())
            }
        }

        private suspend fun enumerateLocalDirectoryBatches(
            rootDir: File,
            batchSize: Int,
            onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
        ) {
            val rootCanonical = runCatching { rootDir.canonicalFile }.getOrNull() ?: return
            val rootPath = rootCanonical.toPath().normalize()
            val queue = ArrayDeque<Pair<File, Int>>()
            val visitedCanonicalDirs = HashSet<String>()
            queue.add(rootCanonical to 0)
            visitedCanonicalDirs.add(rootCanonical.path)
            val batch = ArrayList<LocalMediaFsEntry>(batchSize)
            var seenEntries = 0

            while (queue.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val (dir, depth) = queue.removeFirst()
                check(depth < MAX_WALK_DEPTH) { "Local library folder depth limit exceeded" }
                val children = try {
                    readLocalDirectory(dir, MAX_ENTRIES - seenEntries)
                } catch (err: CancellationException) {
                    throw err
                } catch (err: Exception) {
                    if (depth == 0 || err is IllegalStateException) throw err
                    val rel = relativizeSafe(rootPath, dir)
                    batch.add(
                        LocalMediaFsEntry(
                            relativePath = rel,
                            fileName = dir.name,
                            isDirectory = true,
                            accessible = false,
                            inaccessibleReason = err.message ?: "Unreadable directory",
                        ),
                    )
                    if (batch.size >= batchSize) {
                        onBatch(batch.toList())
                        batch.clear()
                    }
                    continue
                }
                for (child in children) {
                    check(seenEntries < MAX_ENTRIES) { "Local library entry limit exceeded" }
                    currentCoroutineContext().ensureActive()
                    val childPath = child.toPath()
                    if (Files.isSymbolicLink(childPath)) continue
                    val childCanonical = runCatching { child.canonicalFile }.getOrNull() ?: continue
                    val childNormPath = childCanonical.toPath().normalize()
                    if (!childNormPath.startsWith(rootPath) || childNormPath == rootPath) continue
                    val relPath = relativizeSafe(rootPath, childCanonical)
                    if (relPath.isEmpty() || !LocalMediaFileUtils.isSafeRelativeMediaPath(relPath)) continue
                    if (childCanonical.isDirectory) {
                        if (!childCanonical.canRead()) {
                            seenEntries++
                            batch.add(
                                LocalMediaFsEntry(
                                    relativePath = relPath,
                                    fileName = childCanonical.name,
                                    isDirectory = true,
                                    accessible = false,
                                    inaccessibleReason = "Directory is not readable",
                                ),
                            )
                        } else if (visitedCanonicalDirs.add(childCanonical.path)) {
                            seenEntries++
                            queue.add(childCanonical to (depth + 1))
                        }
                    } else if (childCanonical.isFile) {
                        seenEntries++
                        val readable = childCanonical.canRead()
                        batch.add(
                            LocalMediaFsEntry(
                                providerFileId = "",
                                relativePath = relPath,
                                fileName = childCanonical.name,
                                isDirectory = false,
                                sizeBytes = if (readable) childCanonical.length().coerceAtLeast(0L) else 0L,
                                modifiedEpochMs = if (readable) childCanonical.lastModified().coerceAtLeast(0L) else 0L,
                                mimeType = LocalMediaFileUtils.guessMimeType(childCanonical.name),
                                accessible = readable,
                                inaccessibleReason = if (readable) "" else "File is not readable",
                            ),
                        )
                    }
                    if (batch.size >= batchSize) {
                        onBatch(batch.toList())
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                onBatch(batch.toList())
            }
        }

        override suspend fun inspectSingleFile(platformAccessRef: String): LocalMediaFsEntry? {
            val trimmed = platformAccessRef.trim()
            if (trimmed.isEmpty() || hasControlChars(trimmed)) return null
            if (trimmed.startsWith("content://", ignoreCase = true)) {
                if (!safBridge.ensureReadOnlyGrant(trimmed) && !safBridge.isGrantedReadUri(trimmed)) return null
                val meta = (safBridge.queryRoot(trimmed, LocalRootScope.SINGLE_FILE) as? SafMetaResult.Found)?.meta
                    ?: return null
                if (meta.isDirectory) return null
                val name = meta.displayName.ifBlank { trimmed.substringAfterLast('/') }
                return LocalMediaFsEntry(
                    providerFileId = meta.documentId,
                    relativePath = name,
                    fileName = name,
                    isDirectory = false,
                    sizeBytes = meta.sizeBytes.coerceAtLeast(0L),
                    modifiedEpochMs = meta.modifiedEpochMs.coerceAtLeast(0L),
                    mimeType = meta.mimeType.ifBlank { LocalMediaFileUtils.guessMimeType(name) },
                    accessible = true,
                )
            }
            val file = parseLocalFileRef(trimmed) ?: return null
            if (!file.isFile || !file.canRead()) return null
            return LocalMediaFsEntry(
                providerFileId = "",
                relativePath = file.name,
                fileName = file.name,
                isDirectory = false,
                sizeBytes = file.length().coerceAtLeast(0L),
                modifiedEpochMs = file.lastModified().coerceAtLeast(0L),
                mimeType = LocalMediaFileUtils.guessMimeType(file.name),
                accessible = true,
            )
        }

        override suspend fun computeLightweightFingerprint(
            platformAccessRef: String,
            relativePath: String,
            providerFileId: String,
            sizeBytes: Long,
        ): String {
            val trimmed = platformAccessRef.trim()
            if (trimmed.isEmpty() || hasControlChars(trimmed)) return ""
            if (trimmed.startsWith("content://", ignoreCase = true)) {
                val targetUri = if (isSafTreeUri(trimmed) && providerFileId.isNotBlank()) {
                    safBridge.buildChildDocumentUri(trimmed, providerFileId) ?: return ""
                } else {
                    trimmed
                }
                if (!safBridge.isGrantedReadUri(targetUri)) return ""
                val sample = safBridge.readHeadTailSample(targetUri, LocalMediaFingerprinter.SAMPLE_WINDOW_BYTES)
                    ?: return ""
                return LocalMediaFingerprinter.buildFingerprint(
                    sizeBytes = sample.sizeBytes,
                    headBytes = sample.headBytes,
                    tailBytes = sample.tailBytes,
                )
            }
            val targetFile = resolveContainedLocalFile(trimmed, relativePath) ?: return ""
            return computeLocalFileFingerprint(targetFile)
        }

        override fun resolvePlayableUri(rootAccessRef: String, asset: LocalMediaAssetEntity): String? {
            val trimmed = rootAccessRef.trim()
            if (trimmed.isEmpty() || hasControlChars(trimmed)) return null
            if (trimmed.startsWith("content://", ignoreCase = true)) {
                val targetUri = if (isSafTreeUri(trimmed)) {
                    val docId = asset.providerFileId.trim()
                    if (docId.isEmpty()) return null
                    safBridge.buildChildDocumentUri(trimmed, docId) ?: return null
                } else {
                    // Single-file grant: exact URI only (never resolves siblings).
                    if (asset.providerFileId.isNotBlank()) {
                        val rootDocId = extractDocumentIdFromUri(trimmed)
                        if (rootDocId != null && rootDocId != asset.providerFileId) return null
                    }
                    trimmed
                }
                if (!safBridge.isGrantedReadUri(trimmed) && !safBridge.ensureReadOnlyGrant(trimmed)) {
                    return null
                }
                if (targetUri != trimmed && !safBridge.isGrantedReadUri(targetUri)) return null
                return targetUri
            }

            val resolved = resolveContainedLocalFile(trimmed, asset.relativePath) ?: return null
            if (!resolved.isFile || !resolved.canRead()) return null
            return resolved.toURI().toString()
        }
    }

    companion object {
        private const val PREF_ANDROID_DEVICE_ID = "local_media_android_device_id"
        private const val MAX_BATCH_SIZE = 256
        private const val MAX_WALK_DEPTH = 32
        internal const val MAX_ENTRIES = 50_000
        private const val CONTENT_SCHEME_PREFIX = "content://"
        private val deviceIdLock = Any()

        internal fun resolveOrCreateAndroidDeviceId(context: Context): String = synchronized(deviceIdLock) {
            runCatching {
                val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
                val existing = prefs.getString(PREF_ANDROID_DEVICE_ID, null)?.trim()
                if (!existing.isNullOrBlank() && existing.startsWith("android-")) {
                    existing
                } else {
                    val created = "android-${UUID.randomUUID()}"
                    prefs.edit(commit = true) { putString(PREF_ANDROID_DEVICE_ID, created) }
                    created
                }
            }.getOrDefault("android-local")
        }

        internal fun isSafTreeUri(uriString: String): Boolean {
            val trimmed = uriString.trim()
            if (!trimmed.startsWith(CONTENT_SCHEME_PREFIX, ignoreCase = true)) return false
            val pathPart = trimmed.substring(CONTENT_SCHEME_PREFIX.length).substringAfter('/', "")
                .substringBefore('?').substringBefore('#')
            val segments = pathPart.split('/').filter { it.isNotEmpty() }
            return segments.size >= 2 && segments[0] == "tree"
        }

        internal fun extractSafVolumeId(uriString: String, documentId: String): String {
            val trimmed = uriString.trim()
            val afterScheme = if (trimmed.startsWith(CONTENT_SCHEME_PREFIX, ignoreCase = true)) {
                trimmed.substring(CONTENT_SCHEME_PREFIX.length)
            } else {
                ""
            }
            val authority = afterScheme.substringBefore('/').trim().lowercase(Locale.ROOT)
            val cleanDocId = documentId.trim().ifBlank { extractDocumentIdFromUri(trimmed).orEmpty() }
            val colon = cleanDocId.indexOf(':')
            if (colon > 0) {
                val vol = cleanDocId.substring(0, colon).trim().lowercase(Locale.ROOT)
                if (vol.isNotEmpty()) {
                    return "saf-vol:$authority:$vol"
                }
            }
            return if (authority.isNotEmpty()) "saf-auth:$authority" else ""
        }

        internal fun extractDocumentIdFromUri(uriString: String): String? {
            val trimmed = uriString.trim()
            if (!trimmed.startsWith(CONTENT_SCHEME_PREFIX, ignoreCase = true)) return null
            val pathPart = trimmed.substring(CONTENT_SCHEME_PREFIX.length).substringAfter('/', "")
                .substringBefore('?').substringBefore('#')
            val segs = pathPart.split('/').filter { it.isNotEmpty() }
            val encoded = when {
                segs.size >= 4 && segs[0] == "tree" && segs[2] == "document" -> segs[3]
                segs.size >= 2 && (segs[0] == "tree" || segs[0] == "document") -> segs[1]
                else -> return null
            }
            return SharedMpvStreamSecurity.decodePercentEncodedUtf8(encoded)
        }

        internal fun parseLocalFileRef(rawRef: String): File? {
            val trimmed = rawRef.trim()
            if (trimmed.isEmpty() || hasControlChars(trimmed)) return null
            val candidate = if (trimmed.startsWith("file:", ignoreCase = true)) {
                val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
                if (!uri.scheme.equals("file", ignoreCase = true) || uri.rawQuery != null || uri.rawFragment != null) {
                    return null
                }
                val auth = uri.authority
                if (!auth.isNullOrEmpty() && !auth.equals("localhost", ignoreCase = true)) return null
                runCatching { File(uri) }.getOrNull() ?: return null
            } else if (!trimmed.contains("://")) {
                File(trimmed)
            } else {
                return null
            }
            return runCatching { candidate.canonicalFile }.getOrNull()
        }

        internal fun resolveContainedLocalFile(rootRef: String, relativePath: String): File? {
            if (hasControlChars(relativePath) || ':' in relativePath) return null
            val rootFile = parseLocalFileRef(rootRef) ?: return null
            val normRel = normalizeRelativePath(relativePath)
            if (rootFile.isFile) {
                // Single-file root: ONLY that exact file is accessible, never siblings.
                if (normRel.isNotEmpty()) {
                    if (!LocalMediaFileUtils.isSafeRelativeMediaPath(normRel)) return null
                    if (normRel.contains('/') || normRel != rootFile.name) return null
                }
                return rootFile
            }
            if (!rootFile.isDirectory) return null
            if (!LocalMediaFileUtils.isSafeRelativeMediaPath(normRel)) return null
            val rootPath = rootFile.toPath().normalize()
            val candidate = runCatching { File(rootFile, normRel).canonicalFile }.getOrNull() ?: return null
            val candidatePath = candidate.toPath().normalize()
            if (!candidatePath.startsWith(rootPath) || candidatePath == rootPath) return null
            return candidate
        }

        internal fun computeLocalFileFingerprint(file: File): String {
            if (!file.isFile || !file.canRead()) return ""
            return runCatching {
                RandomAccessFile(file, "r").use { raf ->
                    LocalMediaFileUtils.computeBoundedHeadTailFingerprint(
                        sizeBytes = raf.length(),
                        readAt = { offset, dst ->
                            raf.seek(offset)
                            LocalMediaFileUtils.readFixedPrefixFully(
                                readFn = { b, off, len -> raf.read(b, off, len) },
                                buffer = dst,
                                targetLength = dst.size,
                            )
                        },
                    )
                }
            }.getOrDefault("")
        }

        private fun resolveLocalFileVolumeId(file: File): String = runCatching {
            val store = Files.getFileStore(file.toPath())
            val type = store.type().orEmpty().trim().lowercase(Locale.ROOT)
            val name = store.name().orEmpty().trim()
            if (name.isNotEmpty() || type.isNotEmpty()) "android-fs:$type:$name" else "android-fs:local"
        }.getOrDefault("android-fs:local")

        private fun relativizeSafe(rootPath: java.nio.file.Path, childCanonical: File): String = runCatching {
            rootPath.relativize(childCanonical.toPath().normalize()).toString().replace('\\', '/')
        }.getOrDefault("")

        private fun normalizeRelativePath(raw: String): String {
            val replaced = raw.trim().replace('\\', '/')
            if (replaced.isEmpty()) return ""
            return replaced.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
        }

        private fun sanitizeDisplayName(raw: String): String =
            LocalMediaFileUtils.sanitizeDisplayName(raw)

        private fun hasControlChars(raw: String): Boolean =
            raw.any { it.code < 0x20 || it == '\u007F' }
    }
}
