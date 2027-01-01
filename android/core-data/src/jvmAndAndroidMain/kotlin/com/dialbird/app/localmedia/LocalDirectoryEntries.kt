package com.dialbird.app.localmedia

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

const val LOCAL_MEDIA_MAX_BATCH_SIZE: Int = 256
const val LOCAL_MEDIA_MAX_WALK_DEPTH: Int = 32
const val LOCAL_MEDIA_MAX_ENTRIES: Int = 50_000

/** Stop before buffering an unbounded folder. A partial listing must never finalize a scan. */
suspend fun readLocalDirectory(directory: File, remaining: Int): List<File> {
    val context = currentCoroutineContext()
    val entries = ArrayList<Pair<String, File>>()
    Files.newDirectoryStream(directory.toPath()).use { stream ->
        for (path in stream) {
            context.ensureActive()
            check(entries.size < remaining) { "Local library entry limit exceeded" }
            val file = path.toFile()
            entries.add(file.name.lowercase(Locale.ROOT) to file)
        }
    }
    entries.sortBy { it.first }
    return entries.map { it.second }
}

/**
 * Shared bounded BFS directory walker for local filesystem roots (G01 / D03 / D08 / D23 / PLAT-03).
 *
 * Always rejects symbolic links and escapes outside [rootDir]; callers on Desktop may additionally
 * supply [skipEntry] (e.g. NTFS directory junction checks via `isUnlinkedEntry`).
 */
suspend fun walkLocalDirectoryBatches(
    rootDir: File,
    batchSize: Int,
    maxBatchSize: Int = LOCAL_MEDIA_MAX_BATCH_SIZE,
    maxWalkDepth: Int = LOCAL_MEDIA_MAX_WALK_DEPTH,
    maxEntries: Int = LOCAL_MEDIA_MAX_ENTRIES,
    skipEntry: (Path) -> Boolean = { false },
    onBatch: suspend (List<LocalMediaFsEntry>) -> Unit,
) {
    val rootCanonical = rootDir.canonicalFile
    val rootPath = rootCanonical.toPath().normalize()
    val step = batchSize.coerceIn(1, maxBatchSize)
    val queue = ArrayDeque<Pair<File, Int>>()
    val visitedCanonicalDirs = HashSet<String>()
    queue.add(rootCanonical to 0)
    visitedCanonicalDirs.add(rootCanonical.path)
    val batch = ArrayList<LocalMediaFsEntry>(step)
    var seenEntries = 0

    while (queue.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val (dir, depth) = queue.removeFirst()
        check(depth < maxWalkDepth) { "Local library folder depth limit exceeded" }
        val children = try {
            readLocalDirectory(dir, maxEntries - seenEntries)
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
            if (batch.size >= step) {
                onBatch(batch.toList())
                batch.clear()
            }
            continue
        }
        for (child in children) {
            check(seenEntries < maxEntries) { "Local library entry limit exceeded" }
            currentCoroutineContext().ensureActive()
            val childPath = child.toPath()
            if (Files.isSymbolicLink(childPath) || skipEntry(childPath)) continue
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
            if (batch.size >= step) {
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

/**
 * Resolves [relativePath] safely inside [rootFile] (supporting both directory roots and exact
 * single-file roots without sibling escape), returning the canonicalized [File] or `null`.
 */
fun resolveContainedFile(rootFile: File, relativePath: String): File? {
    if (relativePath.any { it.code < 0x20 || it == '\u007F' } || ':' in relativePath) return null
    val canonicalRoot = runCatching { rootFile.canonicalFile }.getOrNull() ?: return null
    val normRel = normalizeRelativePath(relativePath)
    if (canonicalRoot.isFile) {
        // Single-file root: ONLY that exact file is accessible, never siblings.
        if (normRel.isNotEmpty()) {
            if (!LocalMediaFileUtils.isSafeRelativeMediaPath(normRel)) return null
            if (normRel.contains('/') || normRel != canonicalRoot.name) return null
        }
        return canonicalRoot
    }
    if (!canonicalRoot.isDirectory) return null
    if (!LocalMediaFileUtils.isSafeRelativeMediaPath(normRel)) return null
    val rootPath = canonicalRoot.toPath().normalize()
    val candidate = runCatching { File(canonicalRoot, normRel).canonicalFile }.getOrNull() ?: return null
    val candidatePath = candidate.toPath().normalize()
    if (!candidatePath.startsWith(rootPath) || candidatePath == rootPath) return null
    return candidate
}

/** Path-typed convenience wrapper over [resolveContainedFile]. */
fun resolveContainedPath(rootPath: Path, relativePath: String): Path? =
    resolveContainedFile(rootPath.toFile(), relativePath)?.toPath()?.normalize()

/** Computes a bounded head+tail SHA-256 fingerprint for a readable regular [file], or `""`. */
fun computeBoundedHeadTailFingerprint(file: File): String {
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

fun relativizeSafe(rootPath: Path, childCanonical: File): String = runCatching {
    rootPath.relativize(childCanonical.toPath().normalize()).toString().replace('\\', '/')
}.getOrDefault("")

fun normalizeRelativePath(raw: String): String {
    val replaced = raw.trim().replace('\\', '/')
    if (replaced.isEmpty()) return ""
    return replaced.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/")
}
