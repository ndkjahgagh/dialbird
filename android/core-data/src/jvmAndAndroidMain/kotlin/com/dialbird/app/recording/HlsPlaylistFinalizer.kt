package com.dialbird.app.recording

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

private const val MAX_HLS_FINALIZE_DEPTH = 8

/**
 * M42: Finalizes open `#EXT-X-PLAYLIST-TYPE:EVENT` HLS playlists in [folder] and recursively
 * across `session-*` subdirectories, safely ignoring symbolic links and directory cycles.
 * Shared across Android and Desktop DVR recovery so crash-interrupted recordings play from
 * segment 0 and reach EOF cleanly.
 */
fun finalizeOpenHlsPlaylistsInDir(folder: File) {
    if (!folder.isDirectory) return
    val rootCanonical = runCatching { folder.canonicalFile }.getOrNull() ?: folder.absoluteFile
    val visited = HashSet<File>().apply { add(rootCanonical) }
    finalizeOpenHlsPlaylistsInDirRecursive(folder, visited, depth = 0)
}

private fun finalizeOpenHlsPlaylistsInDirRecursive(
    folder: File,
    visited: MutableSet<File>,
    depth: Int,
) {
    if (!folder.isDirectory || depth > MAX_HLS_FINALIZE_DEPTH) return
    for (entry in folder.listFiles().orEmpty()) {
        val entryPath = runCatching { entry.toPath() }.getOrNull() ?: continue
        if (Files.isSymbolicLink(entryPath)) continue
        if (entry.isDirectory && entry.name.startsWith("session-")) {
            if (depth < MAX_HLS_FINALIZE_DEPTH) {
                val canonical = runCatching { entry.canonicalFile }.getOrNull() ?: continue
                if (visited.add(canonical)) {
                    finalizeOpenHlsPlaylistsInDirRecursive(entry, visited, depth + 1)
                }
            }
            continue
        }
        if (!entry.isFile || !entry.name.endsWith(".m3u8")) continue
        runCatching {
            val text = entry.readText()
            if ("#EXT-X-STREAM-INF" in text) return@runCatching
            if ("#EXT-X-ENDLIST" in text && "#EXT-X-PLAYLIST-TYPE:EVENT" !in text) return@runCatching
            var updated = text.replace("#EXT-X-PLAYLIST-TYPE:EVENT", "#EXT-X-PLAYLIST-TYPE:VOD")
            if (!updated.endsWith("\n")) updated += "\n"
            if ("#EXT-X-ENDLIST" !in updated) updated += "#EXT-X-ENDLIST\n"
            val tmp = File(folder, "${entry.name}.fin.tmp")
            tmp.writeText(updated)
            try {
                movePlaylistReplacing(tmp, entry)
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }
    }
}

private fun movePlaylistReplacing(src: File, dest: File) {
    val srcPath = src.toPath()
    val destPath = dest.toPath()
    var lastErr: java.nio.file.FileSystemException? = null
    for (attempt in 0..5) {
        try {
            try {
                Files.move(srcPath, destPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(srcPath, destPath, StandardCopyOption.REPLACE_EXISTING)
            }
            return
        } catch (e: java.nio.file.NoSuchFileException) {
            throw e
        } catch (e: java.nio.file.FileSystemException) {
            lastErr = e
            if (attempt < 5) {
                try {
                    Thread.sleep(20L * (attempt + 1))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
    }
    throw lastErr ?: java.io.IOException("Failed to finalize playlist ${dest.name}")
}
