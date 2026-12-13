package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.LocalPlaylistReference
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File
import java.net.URI
import java.nio.file.Paths

/**
 * Desktop (JVM) [LocalDocumentOpener] for M3U playlists picked with "Open playlist file" (which yields a
 * `File.toURI()` string such as `file:/C:/Users/me/list.m3u`) or typed as an absolute path
 * (`C:\Users\me\list.m3u`, `\\server\share\list.m3u`, `/home/me/list.m3u`).
 *
 * The location is canonicalized and must resolve to an existing, readable regular file; directories,
 * relative paths and missing files are rejected so a sync surfaces "select the document again" instead
 * of reaching the HTTP client (which only accepts http/https).
 */
class FileLocalDocumentOpener : LocalDocumentOpener {
    override fun handles(uriString: String): Boolean = LocalPlaylistReference.isFileReference(uriString)

    override fun hasPersistedReadPermission(uriString: String): Boolean = resolveReadableFile(uriString) != null

    override fun openBufferedSource(uriString: String): BufferedSource? {
        val file = resolveReadableFile(uriString) ?: return null
        return runCatching { file.source().buffer() }.getOrNull()
    }

    companion object {
        /** Maps a `file:` URI or absolute filesystem path to a canonical [File], or null when it is not one. */
        fun resolveFile(uriString: String): File? {
            val trimmed = uriString.trim()
            if (!LocalPlaylistReference.isFileReference(trimmed)) return null
            val file = if (trimmed.startsWith("file:", ignoreCase = true)) {
                fileFromUri(trimmed) ?: fileFromUri(trimmed.replace(" ", "%20")) ?: return null
            } else {
                File(trimmed)
            }
            if (!file.isAbsolute) return null
            return runCatching { file.canonicalFile }.getOrNull()
        }

        /** The canonical regular file behind [uriString] when it exists and is readable, else null. */
        fun resolveReadableFile(uriString: String): File? =
            resolveFile(uriString)?.takeIf { it.isFile && it.canRead() }

        private fun fileFromUri(raw: String): File? {
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            if (!uri.scheme.equals("file", ignoreCase = true)) return null
            // File(URI) rejects authorities (file://server/share/...); Paths.get maps those to UNC paths on Windows.
            return runCatching { File(uri) }.getOrNull()
                ?: runCatching { Paths.get(uri).toFile() }.getOrNull()
        }
    }
}
