package com.dialbird.app.player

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
            // File.renameTo never replaces an existing target on Windows (desktop host), so prefer an
            // atomic NIO replace and only fall back to an in-place rewrite when the filesystem refuses it.
            val moved = runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            }.isSuccess || tmp.renameTo(target)
            if (!moved) {
                target.writeText(encoded, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}

/**
 * Access-ordered LRU map of at most [maxEntries] string keys. Composition rather than an anonymous
 * `LinkedHashMap.removeEldestEntry` subclass, which the KMP (jvm + android) IR backend cannot compile.
 */
internal class BoundedLruMap<V>(private val maxEntries: Int) {
    private val map = java.util.LinkedHashMap<String, V>(64, 0.75f, true)

    operator fun get(key: String): V? = map[key]

    operator fun set(key: String, value: V) {
        map[key] = value
        while (map.size > maxEntries) {
            val eldest = map.keys.iterator().next()
            map.remove(eldest)
        }
    }

    fun remove(key: String): V? = map.remove(key)
    fun clear() = map.clear()
    fun isNotEmpty(): Boolean = map.isNotEmpty()
    val keys: MutableSet<String> get() = map.keys
    val values: MutableCollection<V> get() = map.values
    val entries: MutableSet<MutableMap.MutableEntry<String, V>> get() = map.entries

    /** Insertion-ordered (eldest first) defensive copy. */
    fun toMap(): Map<String, V> = java.util.LinkedHashMap(map)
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
class VodTrackPreferenceStore(
    private val storageFile: File? = null,
    /** Persist on a background writer thread (production hosts); tests write synchronously. */
    private val asyncPersist: Boolean = false,
) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val entries = BoundedLruMap<VodTrackPreferenceEntry>(MAX_ENTRIES)
    private val captionOffsets = BoundedLruMap<VodCaptionOffsetEntry>(MAX_ENTRIES)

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
                        isForced = option.isForced,
                        isHearingImpaired = option.isHearingImpaired,
                    ),
                    updatedAtMs = nowMs,
                )
            }
            persistLocked()
        }
    }

    fun resetSubtitle(scopeKey: String) {
        synchronized(lock) {
            ensureLoadedLocked(System.currentTimeMillis())
            val previous = entries[scopeKey] ?: return
            if (previous.audio == null) entries.remove(scopeKey)
            else entries[scopeKey] = previous.copy(subtitleMode = SavedSubtitleMode.UNSET, subtitle = null)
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
