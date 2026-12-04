package com.dialbird.app.player

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Bounded LRU JSON store (max 500 entries, zero URLs/credentials) persisting user-selected
 * audio and subtitle track preferences across VOD items, Jellyfin series, and replays/catch-up.
 */
class VodTrackPreferenceStore(
    private val storageFile: File? = null,
) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, FILE_NAME))

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val entries = object : LinkedHashMap<String, VodTrackPreferenceEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VodTrackPreferenceEntry>?): Boolean =
            size > MAX_ENTRIES
    }

    @Volatile
    private var loaded = false

    fun get(scopeKey: String, nowMs: Long = System.currentTimeMillis()): VodTrackPreferenceEntry? {
        if (scopeKey.isBlank()) return null
        synchronized(lock) {
            ensureLoadedLocked(nowMs)
            return entries[scopeKey]
        }
    }

    fun saveAudio(
        scopeKey: String,
        option: MediaTrackOption,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (scopeKey.isBlank()) return
        val descriptor = SavedTrackDescriptor(
            language = VodTrackMatcher.normalizeLanguageCode(option.language),
            label = option.rawLabel.ifBlank { option.label }.trim(),
            channelCount = option.channelCount.coerceAtLeast(0),
            mimeType = option.mimeType.trim(),
        )
        synchronized(lock) {
            ensureLoadedLocked(nowMs)
            val prev = entries[scopeKey]
            entries[scopeKey] = (prev ?: VodTrackPreferenceEntry(scopeKey = scopeKey)).copy(
                audio = descriptor,
                updatedAtMs = nowMs,
            )
            persistLocked()
        }
    }

    fun saveSubtitle(
        scopeKey: String,
        option: MediaTrackOption?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (scopeKey.isBlank()) return
        synchronized(lock) {
            ensureLoadedLocked(nowMs)
            val prev = entries[scopeKey]
            val base = prev ?: VodTrackPreferenceEntry(scopeKey = scopeKey)
            entries[scopeKey] = if (option == null) {
                base.copy(
                    subtitleMode = SavedSubtitleMode.OFF,
                    subtitle = null,
                    updatedAtMs = nowMs,
                )
            } else {
                base.copy(
                    subtitleMode = SavedSubtitleMode.SELECTED,
                    subtitle = SavedTrackDescriptor(
                        language = VodTrackMatcher.normalizeLanguageCode(option.language),
                        label = option.rawLabel.ifBlank { option.label }.trim(),
                        channelCount = 0,
                        mimeType = option.mimeType.trim(),
                    ),
                    updatedAtMs = nowMs,
                )
            }
            persistLocked()
        }
    }

    private fun ensureLoadedLocked(nowMs: Long) {
        if (loaded) return
        loaded = true
        val f = storageFile ?: return
        if (!f.isFile || f.length() !in 1L..MAX_DISK_BYTES) return
        val decoded = runCatching {
            json.decodeFromString<List<VodTrackPreferenceEntry>>(f.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        entries.clear()
        for (item in decoded) {
            if (item.scopeKey.isNotBlank() && (nowMs - item.updatedAtMs) <= MAX_AGE_MS) {
                entries[item.scopeKey] = item
            }
        }
    }

    private fun persistLocked() {
        val f = storageFile ?: return
        runCatching {
            f.parentFile?.mkdirs()
            val tmp = File(f.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(json.encodeToString(entries.values.toList()), Charsets.UTF_8)
            if (!tmp.renameTo(f)) {
                f.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    companion object {
        const val FILE_NAME = "vod_track_prefs_v1.json"
        const val MAX_ENTRIES = 500
        private const val MAX_DISK_BYTES = 256L * 1024L
        private const val MAX_AGE_MS = 365L * 24L * 60L * 60L * 1000L
    }
}
