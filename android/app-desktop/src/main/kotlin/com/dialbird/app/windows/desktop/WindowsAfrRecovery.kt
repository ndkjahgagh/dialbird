package com.dialbird.app.windows.desktop

import com.dialbird.app.windows.desktop.WindowsDisplayAfrManager.DisplayModeSpec
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** A display number is not a stable monitor identity after a hotplug. Persist both. */
internal class WindowsAfrRecovery(private val file: File) {
    data class Entry(
        val device: String,
        val monitor: String,
        val baseline: DisplayModeSpec,
        val applied: DisplayModeSpec,
    )

    fun read(): Entry? {
        if (!file.isFile || file.length() !in 1..8192L) return null
        val lines = file.readLines()
        if (lines.size != 5 || lines[0] != "Dialbird AFR 1" || lines[1].isBlank() || lines[2].isBlank()) return null
        return Entry(lines[1], lines[2], decode(lines[3]) ?: return null, decode(lines[4]) ?: return null)
    }

    fun save(entry: Entry) {
        val target = file.toPath().toAbsolutePath()
        target.parent?.let { Files.createDirectories(it) }
        val staging = Files.createTempFile(target.parent, "afr-", ".tmp")
        try {
            Files.write(staging, listOf(
                "Dialbird AFR 1", entry.device, entry.monitor,
                encode(entry.baseline), encode(entry.applied),
            ))
            try {
                Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(staging)
        }
    }

    fun clear() {
        try {
            Files.deleteIfExists(file.toPath())
        } catch (_: IOException) {
            // A later recovery checks both current mode and device ownership again.
        }
    }

    private fun encode(mode: DisplayModeSpec) = with(mode) {
        listOf(width, height, bitsPerPel, rawDmDisplayFrequency, displayFlags, displayOrientation).joinToString(",")
    }

    private fun decode(value: String): DisplayModeSpec? {
        val fields = value.split(',').map { it.toIntOrNull() ?: return null }
        if (fields.size != 6 || fields.take(4).any { it <= 0 }) return null
        return DisplayModeSpec(
            width = fields[0], height = fields[1], bitsPerPel = fields[2],
            refreshRateHz = WindowsDisplayAfrManager.normalizeWin32FrequencyHz(fields[3]),
            rawDmDisplayFrequency = fields[3], displayFlags = fields[4], displayOrientation = fields[5],
        )
    }
}
