package com.dialbird.app.player

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.Executors

internal object AtomicJsonFileWriter {
    private val persistExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "dialbird-json-store").apply { isDaemon = true }
    }

    fun write(target: File, encoded: String, async: Boolean) {
        if (async) {
            persistExecutor.execute { writeSync(target, encoded) }
        } else {
            writeSync(target, encoded)
        }
    }

    private fun writeSync(target: File, encoded: String) {
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(encoded, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

@Serializable
data class VodCaptionOffsetEntry(
    val scopeKey: String,
    val captionOffsetMs: Int = 0,
    val updatedAtMs: Long = 0L,
)

/**
 * Bounded LRU JSON store (max 500 entries, zero URLs/credentials) persisting user-selected
 * audio, subtitle track, and per-VOD caption delay preferences across VOD items, Jellyfin series,
 * and replays/catch-up.
 */
class VodTrackPreferenceStore private constructor(
    private val storageFile: File?,
    private val asyncPersist: Boolean,
) {
    constructor(storageFile: File? = null) : this(storageFile, asyncPersist = false)

    constructor(context: Context) : this(
        storageFile = File(context.applicationContext.filesDir, FILE_NAME),
        asyncPersist = true,
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val entries = object : LinkedHashMap<String, VodTrackPreferenceEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VodTrackPreferenceEntry>?): Boolean =
            size > MAX_ENTRIES
    }
    private val captionOffsets = object : LinkedHashMap<String, VodCaptionOffsetEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VodCaptionOffsetEntry>?): Boolean =
            size > MAX_ENTRIES
    }

    @Volatile
    private var loaded = false

    @Volatile
    private var offsetsLoaded = false

    private val captionOffsetFile: File?
        get() = storageFile?.let { File(it.parentFile, CAPTION_OFFSETS_FILE_NAME) }

    fun get(scopeKey: String, nowMs: Long = System.currentTimeMillis()): VodTrackPreferenceEntry? {
        if (scopeKey.isBlank()) return null
        synchronized(lock) {
            ensureLoadedLocked(nowMs)
            return entries[scopeKey]
        }
    }

    fun getCaptionOffsetMs(scopeKey: String, nowMs: Long = System.currentTimeMillis()): Int {
        if (scopeKey.isBlank()) return 0
        synchronized(lock) {
            ensureOffsetsLoadedLocked(nowMs)
            return captionOffsets[scopeKey]?.captionOffsetMs?.coerceIn(MIN_CAPTION_OFFSET_MS, MAX_CAPTION_OFFSET_MS) ?: 0
        }
    }

    fun saveCaptionOffsetMs(
        scopeKey: String,
        offsetMs: Int,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (scopeKey.isBlank()) return
        val clamped = offsetMs.coerceIn(MIN_CAPTION_OFFSET_MS, MAX_CAPTION_OFFSET_MS)
        synchronized(lock) {
            ensureOffsetsLoadedLocked(nowMs)
            if (clamped == 0) {
                if (captionOffsets.remove(scopeKey) != null) {
                    persistOffsetsLocked()
                }
            } else {
                captionOffsets[scopeKey] = VodCaptionOffsetEntry(
                    scopeKey = scopeKey,
                    captionOffsetMs = clamped,
                    updatedAtMs = nowMs,
                )
                persistOffsetsLocked()
            }
        }
    }

    fun clearCaptionOffsetMs(scopeKey: String) {
        if (scopeKey.isBlank()) return
        synchronized(lock) {
            ensureOffsetsLoadedLocked(System.currentTimeMillis())
            if (captionOffsets.remove(scopeKey) != null) {
                persistOffsetsLocked()
            }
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
        var encoded = runCatching { json.encodeToString(entries.values.toList()) }.getOrNull() ?: return
        while (encoded.toByteArray(Charsets.UTF_8).size > MAX_DISK_BYTES && entries.isNotEmpty()) {
            val eldestKey = entries.keys.firstOrNull() ?: break
            entries.remove(eldestKey)
            encoded = runCatching { json.encodeToString(entries.values.toList()) }.getOrNull() ?: return
        }
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_DISK_BYTES) return
        AtomicJsonFileWriter.write(f, encoded, async = asyncPersist)
    }

    private fun ensureOffsetsLoadedLocked(nowMs: Long) {
        if (offsetsLoaded) return
        offsetsLoaded = true
        val f = captionOffsetFile ?: return
        if (!f.isFile || f.length() !in 1L..MAX_DISK_BYTES) return
        val decoded = runCatching {
            json.decodeFromString<List<VodCaptionOffsetEntry>>(f.readText(Charsets.UTF_8))
        }.getOrNull() ?: return
        captionOffsets.clear()
        for (item in decoded) {
            if (item.scopeKey.isNotBlank() && (nowMs - item.updatedAtMs) <= MAX_AGE_MS) {
                captionOffsets[item.scopeKey] = item.copy(
                    captionOffsetMs = item.captionOffsetMs.coerceIn(MIN_CAPTION_OFFSET_MS, MAX_CAPTION_OFFSET_MS),
                )
            }
        }
    }

    private fun persistOffsetsLocked() {
        val f = captionOffsetFile ?: return
        var encoded = runCatching { json.encodeToString(captionOffsets.values.toList()) }.getOrNull() ?: return
        while (encoded.toByteArray(Charsets.UTF_8).size > MAX_DISK_BYTES && captionOffsets.isNotEmpty()) {
            val eldestKey = captionOffsets.keys.firstOrNull() ?: break
            captionOffsets.remove(eldestKey)
            encoded = runCatching { json.encodeToString(captionOffsets.values.toList()) }.getOrNull() ?: return
        }
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_DISK_BYTES) return
        AtomicJsonFileWriter.write(f, encoded, async = asyncPersist)
    }

    companion object {
        const val FILE_NAME = "vod_track_prefs_v1.json"
        const val CAPTION_OFFSETS_FILE_NAME = "vod_caption_offsets_v1.json"
        const val MAX_ENTRIES = 500
        const val MIN_CAPTION_OFFSET_MS = -10_000
        const val MAX_CAPTION_OFFSET_MS = 10_000
        private const val MAX_DISK_BYTES = 256L * 1024L
        private const val MAX_AGE_MS = 365L * 24L * 60L * 60L * 1000L
    }
}
