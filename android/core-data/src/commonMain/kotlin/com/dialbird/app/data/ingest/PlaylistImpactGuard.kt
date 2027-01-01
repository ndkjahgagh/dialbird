package com.dialbird.app.data.ingest

import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.MyTeamEntity
import com.dialbird.app.sports.SportsConfigLoader
import okio.Buffer
import okio.ByteString.Companion.encodeUtf8
import okio.HashingSink
import okio.blackholeSink
import okio.IOException

/** Safe to display across profiles. Channel titles, URLs and team names stay out of errors and preferences. */
internal data class LineupImpact(
    val favorites: Int,
    val recordings: Int,
    val sports: Int,
    val teams: Int,
    val guide: Int,
) {
    fun needsReview(previousSports: Int, previousGuide: Int): Boolean =
        favorites > 0 || recordings > 0 || teams > 0 ||
            (sports >= 4 && 2L * sports >= previousSports) ||
            (previousGuide >= 10 && 2L * guide >= previousGuide)
}

internal class LineupReviewRequired(val token: String, val impact: LineupImpact) : IOException("Playlist review required")

/** Compares two versions of the same source inside the catalog write transaction, after all ID moves. */
internal class PlaylistImpactGuard(
    private val db: DialbirdDatabase,
    private val sourceId: String,
    private val approvedToken: String?,
) {
    private val sportsLabel = Regex("""\b(sports?|deportes|sportif|esportes|espn\d*|fs[12]|nfl|nba|nhl|mlb|bein|dazn|eurosport)\b""")
    private val separators = Regex("""[^\p{L}\p{N}]+""")
    private fun words(value: String) = separators.replace(value.lowercase(), " ").trim()

    private data class TeamFeed(val team: String, val kind: String)

    // Compare both sides with the same current configuration. A local affiliate remaining
    // available does not compensate for the loss of the team's regional sports network.
    private fun teamIndex(teams: List<MyTeamEntity>): Map<String, List<Pair<String, TeamFeed>>> {
        val byFirst = mutableMapOf<String, MutableList<Pair<String, TeamFeed>>>()
        val loader = SportsConfigLoader()
        for (entity in teams) {
            val team = loader.entityToConfig(entity)
            fun index(terms: List<String>, kind: String) {
                val feed = TeamFeed(team.key, kind)
                for (term in terms.take(24).map(::words).distinct()) {
                    if (term.length in 3..96) byFirst.getOrPut(term.substringBefore(' ')) { mutableListOf() }
                        .add(" $term " to feed)
                }
            }
            index(listOf(team.displayName) + team.aliases, "team")
            index(team.rsnKeywords, "regional")
            for ((network, signs) in team.homeDmaCallSigns.entries.take(24)) {
                index(signs, "station:$network")
            }
        }
        return byFirst
    }

    private class Coverage {
        val saved = mutableSetOf<String>()
        val teams = mutableSetOf<TeamFeed>()
        var count = 0
        var sports = 0
        var guide = 0
    }

    private suspend fun coverage(
        watched: Set<String>,
        terms: Map<String, List<Pair<String, TeamFeed>>>,
        filtered: Set<String>,
        includes: (String, String) -> Boolean,
    ): Coverage {
        val result = Coverage()
        var after = ""
        while (true) {
            val page = db.channelDao().lineupImpactPage(sourceId, after)
            for (row in page) {
                if (row.channelId in filtered || !includes(row.rawGroup, row.title)) continue
                result.count++
                if (row.channelId in watched) result.saved.add(row.channelId)
                if (row.tvgIdLower.isNotBlank() && !row.tvgIdLower.startsWith("dialbird-name:")) result.guide++
                // Live event slates expire routinely and are not persistent sports stations.
                if (row.bucket == "Live Events") continue
                val label = (row.bucket + " " + row.rawGroup + " " + row.title).lowercase()
                if (sportsLabel.containsMatchIn(label)) result.sports++
                if (terms.isNotEmpty()) {
                    val title = words(row.title + " " + row.callSign)
                    val padded = " $title "
                    for (word in title.split(' ')) {
                        for ((phrase, key) in terms[word].orEmpty()) if (phrase in padded) result.teams.add(key)
                    }
                }
            }
            if (page.size < 512) break
            after = page.last().channelId
        }
        return result
    }

    // Only needed on a hold. Bind M3U approval to the final, ordered station identities
    // after remaps, not to volatile authentication bytes or the provider's sort order.
    private suspend fun stationDigest(): String {
        val digest = HashingSink.sha256(blackholeSink())
        val bytes = Buffer()
        var after = ""
        while (true) {
            val page = db.channelDao().lineupImpactPage(sourceId, after)
            for (row in page) {
                bytes.writeUtf8(row.channelId).writeByte(0)
                    .writeUtf8(row.title).writeByte(0)
                    .writeUtf8(row.tvgIdLower).writeByte(0)
                    .writeUtf8(row.rawGroup).writeByte(0)
                    .writeUtf8(row.bucket).writeByte(0)
                    .writeUtf8(row.callSign).writeByte(0)
            }
            digest.write(bytes, bytes.size)
            if (page.size < 512) return digest.hash.hex()
            after = page.last().channelId
        }
    }

    suspend fun <T> review(
        candidate: String,
        includes: (String, String) -> Boolean,
        mapping: () -> Map<String, String>,
        filtered: Set<String> = emptySet(),
        ambiguous: Set<String> = emptySet(),
        useStationIdentity: Boolean = false,
        commit: suspend () -> T,
    ): T {
        val favorites = db.favoriteDao().getAllIdsAcrossProfiles().toSet()
        val recordings = db.recordingDao().pending().filter { it.sourceId == sourceId }
        val watched = favorites + recordings.map { it.channelId }
        val teams = teamIndex(db.myTeamDao().getEnabled())
        val old = coverage(watched, teams, filtered, includes)
        val result = commit()
        val moves = mapping()
        val next = coverage(watched + moves.values, teams, emptySet()) { _, _ -> true }
        fun missing(id: String) = id in old.saved && (moves[id] ?: id) !in next.saved
        // An ambiguous renumbering still offers this station. Never choose a duplicate on
        // the user's behalf. A scheduled recording still needs an exact, usable binding.
        val missingFavorites = favorites.filter { it !in ambiguous && missing(it) }.sorted()
        // Two scheduled IDs can map to the same unique (channelId, startMs) slot.
        // The channel can survive while one of its bookings is deleted or shortened.
        val scheduledAfter = if (moves.isNotEmpty() && recordings.any { it.status == "Scheduled" }) {
            db.recordingDao().pending().associateBy { it.id }
        } else null
        val missingBookings = recordings.filter { booking ->
            if (missing(booking.channelId)) return@filter true
            if (scheduledAfter == null || booking.status != "Scheduled") return@filter false
            val current = scheduledAfter[booking.id]
            current == null || current.channelId != (moves[booking.channelId] ?: booking.channelId) ||
                current.startMs > booking.startMs || current.endMs < booking.endMs
        }.sortedBy { it.id }
        val lostFeeds = (old.teams - next.teams).sortedWith(compareBy(TeamFeed::team, TeamFeed::kind))
        val impact = LineupImpact(
            missingFavorites.size, missingBookings.size, (old.sports - next.sports).coerceAtLeast(0),
            lostFeeds.distinctBy { it.team }.size, (old.guide - next.guide).coerceAtLeast(0),
        )
        // Smart fallback can return hundreds of extra, fully mapped rows and then
        // discard them. A smaller selection alone is not a loss of guide coverage.
        val guideCoverageHalved = next.guide * 2L * old.count <= old.guide.toLong() * next.count
        if (impact.needsReview(old.sports, if (guideCoverageHalved) old.guide else 0)) {
            val stations = if (useStationIdentity) stationDigest() else ""
            val affectedBookings = missingBookings.map { listOf(it.id, it.channelId, it.startMs, it.endMs) }
            val token = listOf(sourceId, candidate, stations, impact, missingFavorites, affectedBookings, lostFeeds)
                .joinToString("\u0000").encodeUtf8().sha256().hex()
            if (token != approvedToken) throw LineupReviewRequired(token, impact)
        }
        return result
    }
}
