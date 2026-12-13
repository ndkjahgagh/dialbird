package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.LocalPlaylistReference
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.File
import java.net.URI
import java.nio.file.Paths
import java.util.Locale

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
        private val ALLOWED_PLAYLIST_EXTENSIONS = setOf("m3u", "m3u8", "txt", "xml", "xmltv")

        private fun isBlockedDevicePath(rawPath: String): Boolean {
            val normalized = rawPath.trim()
            if (normalized.isEmpty()) return true
            if (normalized.startsWith("\\\\.\\") || normalized.startsWith("\\\\?\\")) return true
            val slashNormalized = normalized.replace('\\', '/').lowercase(Locale.ROOT)
            if (slashNormalized == "/dev" || slashNormalized.startsWith("/dev/")) return true
            if (slashNormalized == "/proc" || slashNormalized.startsWith("/proc/")) return true
            if (slashNormalized == "/sys" || slashNormalized.startsWith("/sys/")) return true
            return false
        }

        private fun hasAllowedPlaylistExtension(file: File): Boolean {
            val ext = file.name.substringAfterLast('.', missingDelimiterValue = "").lowercase(Locale.ROOT)
            return ext in ALLOWED_PLAYLIST_EXTENSIONS
        }

        /** Maps a `file:` URI or absolute filesystem path to a canonical [File], or null when it is not one. */
        fun resolveFile(uriString: String): File? {
            val trimmed = uriString.trim()
            if (!LocalPlaylistReference.isFileReference(trimmed)) return null
            if (isBlockedDevicePath(trimmed)) return null
            val file = if (trimmed.startsWith("file:", ignoreCase = true)) {
                fileFromUri(trimmed) ?: fileFromUri(trimmed.replace(" ", "%20")) ?: return null
            } else {
                File(trimmed)
            }
            if (!file.isAbsolute) return null
            if (isBlockedDevicePath(file.path)) return null
            val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
            if (isBlockedDevicePath(canonical.path)) return null
            return canonical
        }

        /**
         * The canonical regular playlist file behind [uriString] when it exists, is readable, is not a
         * device node, and matches an allowed playlist extension (`.m3u`, `.m3u8`, `.txt`, `.xml`, `.xmltv`).
         */
        fun resolveReadableFile(uriString: String): File? =
            resolveFile(uriString)?.takeIf { hasAllowedPlaylistExtension(it) && it.isFile && it.canRead() }

        private fun fileFromUri(raw: String): File? {
            val uri = runCatching { URI(raw) }.getOrNull() ?: return null
            if (!uri.scheme.equals("file", ignoreCase = true)) return null
            // File(URI) rejects authorities (file://server/share/...); Paths.get maps those to UNC paths on Windows.
            return runCatching { File(uri) }.getOrNull()
                ?: runCatching { Paths.get(uri).toFile() }.getOrNull()
        }
    }
}
