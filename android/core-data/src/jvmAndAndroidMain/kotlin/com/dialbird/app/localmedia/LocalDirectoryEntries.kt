package com.dialbird.app.localmedia

import java.io.File
import java.nio.file.Files
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
