package com.dialbird.app.player

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Called on the native executor before mpv.init. libass needs a provider to find
 * a different family when the requested one is missing a particular glyph.
 * Keep its search paths private to this player and out of the process environment.
 */
internal object MpvSubtitleFonts {
    fun configure(options: Map<String, String>, cacheDir: File): Map<String, String> {
        val directory = try {
            ensureConfig(cacheDir)
        } catch (_: IOException) {
            return options
        } catch (_: SecurityException) {
            return options
        }
        return LinkedHashMap(options).apply {
            // Fontconfig indexes the system directory itself. Avoid also asking
            // libass to open every file as an attachment on every playback.
            remove("sub-fonts-dir")
            put("config-dir", directory.absolutePath)
            put("sub-font-provider", "fontconfig")
        }
    }

    @Synchronized
    private fun ensureConfig(cacheDir: File): File {
        val directory = File(cacheDir, "mpv-subtitle-fonts-v1")
        val cache = File(directory, "cache")
        Files.createDirectories(cache.toPath())
        val cachePath = cache.absolutePath.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val config = """
            <?xml version="1.0"?>
            <fontconfig>
                <dir>/system/fonts</dir>
                <cachedir>$cachePath</cachedir>
            </fontconfig>
        """.trimIndent()
        val target = File(directory, "fonts.conf")
        if (!target.isFile || target.readText() != config) {
            val temp = File.createTempFile("fonts-", ".tmp", directory)
            try {
                temp.writeText(config)
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                temp.delete()
            }
        }
        return directory
    }
}
