package com.dialbird.app

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.recording.Recording
import kotlinx.datetime.DayOfWeek
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
enum class GuideSearchTime { ANY, WEEKNIGHTS, WEEKENDS }

@Serializable
data class SavedGuideSearch(
    val name: String,
    val query: String,
    val category: String = "",
    val time: GuideSearchTime = GuideSearchTime.ANY,
    val excludeRecorded: Boolean = false,
) {
    fun valid() = name.isNotBlank() && query.isNotBlank() &&
        name.length <= 40 && query.length <= 100 && category.length <= 40
}

/** Stores only user-entered filters, never guide results or a recording rule. */
class SavedGuideSearches internal constructor(
    private val prefs: PreferencesStore,
    private val state: () -> MainUiState,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun allowed(owner: String): Boolean = state().let {
        owner.isNotBlank() && it.activeProfile.id == owner && !it.isProfileSelectionRequired &&
            !it.isProfilePickerVisible && !it.isMutationRestricted && !it.effectiveParentRules.restricted
    }

    private fun key(owner: String) = "guide_searches_v1_$owner"

    private fun SavedGuideSearch.normalized(): SavedGuideSearch =
        copy(name = name.trim(), query = query.trim(), category = category.trim())

    private fun sameAs(a: SavedGuideSearch, b: SavedGuideSearch): Boolean =
        a.name.trim().equals(b.name.trim(), ignoreCase = true) &&
            a.query.trim().equals(b.query.trim(), ignoreCase = true) &&
            a.category.trim().equals(b.category.trim(), ignoreCase = true) &&
            a.time == b.time &&
            a.excludeRecorded == b.excludeRecorded

    fun list(owner: String): List<SavedGuideSearch> {
        if (!allowed(owner)) return emptyList()
        val raw = prefs.getString(key(owner)) ?: return emptyList()
        return runCatching { json.decodeFromString<List<SavedGuideSearch>>(raw) }.getOrDefault(emptyList())
            .filter { it.valid() }.distinctBy { it.name.trim().lowercase() }.take(MAX_COUNT)
    }

    fun save(owner: String, search: SavedGuideSearch): Boolean {
        if (!allowed(owner) || !search.valid()) return false
        val clean = search.normalized()
        val next = listOf(clean) + list(owner).filterNot { it.name.trim().equals(clean.name, ignoreCase = true) }
        if (next.size > MAX_COUNT) return false
        return prefs.edit { putString(key(owner), json.encodeToString(next)) }
    }

    fun remove(owner: String, search: SavedGuideSearch): Boolean {
        if (!allowed(owner)) return false
        val current = list(owner)
        val next = current.filterNot { existing ->
            existing == search || sameAs(existing, search)
        }
        if (next.size == current.size) return false
        return prefs.edit {
            if (next.isEmpty()) remove(key(owner)) else putString(key(owner), json.encodeToString(next))
        }
    }

    companion object { const val MAX_COUNT = 12 }
}

internal class GuideProgramFilter(
    private val search: SavedGuideSearch,
    private val zone: TimeZone,
    state: MainUiState,
    localAllowed: (Recording) -> Boolean = { true },
    serverAllowed: (DispatcharrServerRecording) -> Boolean = { true },
) {
    private val trimmedCategory = search.category.trim()
    private val recordingsByChannelId: Map<String, List<Recording>>
    private val recordingsByFeedKey: Map<String, List<Recording>>
    private val serverBySourceAndChannelName: Map<Pair<String, String>, List<DispatcharrServerRecording>>

    init {
        if (search.excludeRecorded) {
            val activeLocal = state.recordings.filter {
                (it.status == Recording.SCHEDULED || it.status == Recording.ACTIVE ||
                    it.status == Recording.COMPLETE || it.status == Recording.PARTIAL) && localAllowed(it)
            }
            val byCh = HashMap<String, MutableList<Recording>>()
            val byFeed = HashMap<String, MutableList<Recording>>()
            for (rec in activeLocal) {
                if (rec.channelId.isNotBlank()) {
                    byCh.getOrPut(rec.channelId) { ArrayList(2) }.add(rec)
                }
                if (rec.feedKey.isNotBlank()) {
                    byFeed.getOrPut(rec.feedKey) { ArrayList(2) }.add(rec)
                }
            }
            recordingsByChannelId = byCh
            recordingsByFeedKey = byFeed

            val activeServer = state.dispatcharrRecordings.filter {
                (it.status == DispatcharrRecordingStatus.SCHEDULED || it.status == DispatcharrRecordingStatus.RECORDING ||
                    it.status == DispatcharrRecordingStatus.COMPLETED) && serverAllowed(it)
            }
            val byServer = HashMap<Pair<String, String>, MutableList<DispatcharrServerRecording>>()
            for (rec in activeServer) {
                val normName = rec.channelName.trim().lowercase()
                if (normName.isNotEmpty()) {
                    byServer.getOrPut(rec.sourceId to normName) { ArrayList(2) }.add(rec)
                }
            }
            serverBySourceAndChannelName = byServer
        } else {
            recordingsByChannelId = emptyMap()
            recordingsByFeedKey = emptyMap()
            serverBySourceAndChannelName = emptyMap()
        }
    }

    fun accepts(channel: ChannelEntity, program: EpgProgramEntity): Boolean {
        if (trimmedCategory.isNotEmpty() && !program.category.contains(trimmedCategory, ignoreCase = true)) return false
        if (search.time != GuideSearchTime.ANY) {
            // Convert each shifted programme separately so daylight-saving changes stay local.
            val start = Instant.fromEpochSeconds(program.startEpochSec).toLocalDateTime(zone)
            val weekday = start.dayOfWeek != DayOfWeek.SATURDAY && start.dayOfWeek != DayOfWeek.SUNDAY
            if (search.time == GuideSearchTime.WEEKNIGHTS && (!weekday || start.hour < 18)) return false
            if (search.time == GuideSearchTime.WEEKENDS && weekday) return false
        }
        if (!search.excludeRecorded) return true
        // Ignore padding that just overlaps the neighbouring programme.
        val middle = program.startEpochSec + (program.endEpochSec - program.startEpochSec) / 2
        val middleMs = middle * 1000L
        if (recordingsByChannelId[channel.channelId].orEmpty().any { rec -> middleMs in rec.startMs until rec.endMs }) {
            return false
        }
        if (channel.canonicalKey.isNotBlank() &&
            recordingsByFeedKey[channel.canonicalKey].orEmpty().any { rec -> middleMs in rec.startMs until rec.endMs }
        ) {
            return false
        }
        val normTitle = channel.title.trim().lowercase()
        if (normTitle.isNotEmpty() &&
            serverBySourceAndChannelName[channel.sourceId to normTitle].orEmpty().any { rec ->
                middle in rec.startEpochSec until rec.endEpochSec
            }
        ) {
            return false
        }
        return true
    }

    fun airingKey(hit: EpgSearchResult): Triple<String, Long, String> = Triple(
        hit.channel.canonicalKey.ifBlank { hit.channel.channelId },
        hit.program.startEpochSec, hit.program.title.trim().lowercase(),
    )
}
