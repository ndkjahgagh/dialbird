package com.dialbird.app

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.EpgProgramEntity
import com.dialbird.app.data.ingest.DispatcharrRecordingStatus
import com.dialbird.app.data.ingest.DispatcharrServerRecording
import com.dialbird.app.recording.Recording
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.Instant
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
    fun allowed(owner: String): Boolean = state().let {
        owner.isNotBlank() && it.activeProfile.id == owner && !it.isProfileSelectionRequired &&
            !it.isProfilePickerVisible && !it.isMutationRestricted && !it.effectiveParentRules.restricted
    }

    private fun key(owner: String) = "guide_searches_v1_$owner"

    fun list(owner: String): List<SavedGuideSearch> {
        if (!allowed(owner)) return emptyList()
        val raw = prefs.getString(key(owner)) ?: return emptyList()
        return runCatching { Json.decodeFromString<List<SavedGuideSearch>>(raw) }.getOrDefault(emptyList())
            .filter { it.valid() }.distinctBy { it.name.lowercase() }.take(MAX_COUNT)
    }

    fun save(owner: String, search: SavedGuideSearch): Boolean {
        if (!allowed(owner) || !search.valid()) return false
        val clean = search.copy(name = search.name.trim(), query = search.query.trim(), category = search.category.trim())
        val next = listOf(clean) + list(owner).filterNot { it.name.equals(clean.name, ignoreCase = true) }
        if (next.size > MAX_COUNT) return false
        return prefs.edit { putString(key(owner), Json.encodeToString(next)) }
    }

    fun remove(owner: String, search: SavedGuideSearch): Boolean {
        if (!allowed(owner)) return false
        val current = list(owner)
        if (search !in current) return false
        val next = current - search
        return prefs.edit {
            if (next.isEmpty()) remove(key(owner)) else putString(key(owner), Json.encodeToString(next))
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
    private val recordings = if (search.excludeRecorded) state.recordings.filter {
        (it.status == Recording.SCHEDULED || it.status == Recording.ACTIVE ||
            it.status == Recording.COMPLETE || it.status == Recording.PARTIAL) && localAllowed(it)
    } else emptyList()
    private val server = if (search.excludeRecorded) state.dispatcharrRecordings.filter {
        (it.status == DispatcharrRecordingStatus.SCHEDULED || it.status == DispatcharrRecordingStatus.RECORDING ||
            it.status == DispatcharrRecordingStatus.COMPLETED) && serverAllowed(it)
    } else emptyList()

    fun accepts(channel: ChannelEntity, program: EpgProgramEntity): Boolean {
        if (!program.category.contains(search.category, ignoreCase = true)) return false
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
        if (recordings.any { rec ->
                (rec.channelId == channel.channelId || (rec.feedKey.isNotBlank() && rec.feedKey == channel.canonicalKey)) &&
                    middle * 1000L in rec.startMs until rec.endMs
            }) return false
        return server.none { rec ->
            rec.sourceId == channel.sourceId && rec.channelName.isNotBlank() &&
                rec.channelName.equals(channel.title, ignoreCase = true) &&
                middle in rec.startEpochSec until rec.endEpochSec
        }
    }

    fun airingKey(hit: EpgSearchResult): Triple<String, Long, String> = Triple(
        hit.channel.canonicalKey.ifBlank { hit.channel.channelId },
        hit.program.startEpochSec, hit.program.title.trim().lowercase(),
    )
}
