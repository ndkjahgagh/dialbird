package com.dialbird.app.data.mapping

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Device-local profile overrides. Each feed points directly at its chosen primary.
 * A self-reference isolates one feed from provider matching. No URLs or catalog
 * rows are persisted, and neither operation rewrites the provider's channel ID.
 */
@ConsistentCopyVisibility
data class ChannelGrouping private constructor(private val links: Map<String, String>) {
    private val primaries = links.values.toSet()

    val isEmpty: Boolean get() = links.isEmpty()
    fun toLinksMap(): Map<String, String> = links
    fun isSplit(id: String): Boolean = links[id] == id
    fun isManaged(id: String): Boolean = id in links || id in primaries
    fun canBePrimary(id: String): Boolean = id !in links

    sealed interface Edit {
        val primaryId: String
        data class Merge(override val primaryId: String, val peerId: String) : Edit
        data class Split(override val primaryId: String, val peerId: String) : Edit
        data class Reset(override val primaryId: String) : Edit
    }

    /** Called on projected rows, both by the chooser and again before committing an edit. */
    fun choice(primary: ChannelEntity, peer: ChannelEntity, sources: Set<String>): Edit? {
        val id = primary.channelId
        val other = peer.channelId
        if (id == other || !canBePrimary(id) || !eligible(primary, sources) || !eligible(peer, sources)) return null
        if (primary.canonicalKey.isNotBlank() && primary.canonicalKey == peer.canonicalKey) {
            if (other in primaries || (other in links && links[other] != id)) return null
            return Edit.Split(id, other)
        }
        if (primary.sourceId == peer.sourceId || isManaged(other)) return null
        return Edit.Merge(id, other)
    }

    fun edited(
        edit: Edit,
        byId: Map<String, ChannelEntity>,
        sources: Set<String>,
    ): ChannelGrouping? {
        val id = edit.primaryId
        if (edit is Edit.Reset) {
            return if (!isManaged(id)) null else ChannelGrouping(
                links.filterNot { (peer, root) -> peer == id || root == id },
            )
        }
        val primary = byId[id] ?: return null
        val peerId = when (edit) {
            is Edit.Merge -> edit.peerId
            is Edit.Split -> edit.peerId
            is Edit.Reset -> return null
        }
        if (choice(primary, byId[peerId] ?: return null, sources) != edit) return null
        return ChannelGrouping(links + (peerId to if (edit is Edit.Split) peerId else id))
    }

    /**
     * Apply only after profile and parental checks. Missing providers leave their
     * rules dormant until the next refresh. A moved winner must never strand the
     * other standbys in its old group without a visible row.
     */
    fun project(channels: List<ChannelEntity>, sources: List<PlaylistSourceEntity>): List<ChannelEntity> {
        if (isEmpty || channels.isEmpty()) return channels
        val enabled = eligibleSources(sources)
        val present = channels.asSequence()
            .filter { isManaged(it.channelId) && eligible(it, enabled) }
            .associateBy { it.channelId }
        val priority = sources.associate { it.id to it.priority }
        val rank = compareBy<ChannelEntity>(
            { priority[it.sourceId] ?: Int.MAX_VALUE },
            { -it.fpsTier },
            { -it.heightPx },
            { it.channelId },
        )
        val owner = mutableMapOf<String, String>()
        val primaryByKey = mutableMapOf<String, String>()
        val affectedKeys = mutableSetOf<String>()
        for ((id, root) in links) {
            val member = present[id] ?: continue
            val primary = present[root] ?: continue
            if (id != root && member.sourceId == primary.sourceId) continue
            owner[id] = root
            owner[root] = root
            if (member.canonicalKey.isNotBlank()) affectedKeys.add(member.canonicalKey)
            if (id != root && primary.canonicalKey.isNotBlank()) {
                val existingRoot = primaryByKey[primary.canonicalKey]
                val existingPrimary = existingRoot?.let { present[it] }
                if (existingPrimary == null || rank.compare(primary, existingPrimary) < 0) {
                    primaryByKey[primary.canonicalKey] = root
                }
                affectedKeys.add(primary.canonicalKey)
            }
        }
        if (owner.isEmpty()) return channels

        // Carry the primary's natural standby feeds with it, including a newly
        // promoted winner after provider priority changed. Preserve curated rows.
        val represented = mutableSetOf<String>()
        val replacement = mutableMapOf<String, ChannelEntity>()
        for (row in channels) {
            val key = row.canonicalKey
            if (key !in affectedKeys || row.channelId in owner || !eligible(row, enabled)) continue
            val root = primaryByKey[key]
            if (root != null && (row.visibility == "standby" || present[root]?.visibility == "standby")) {
                owner[row.channelId] = root
            } else if (row.visibility == "visible") {
                represented.add(key)
            } else {
                val current = replacement[key]
                if (current == null || rank.compare(row, current) < 0) replacement[key] = row
            }
        }
        return channels.map { row ->
            val root = owner[row.channelId]
            when {
                root != null -> row.copy(
                    canonicalKey = PREFIX + root,
                    secondaryNetworkKey = "",
                    visibility = if (root == row.channelId) "visible" else "standby",
                )
                row.canonicalKey !in represented && replacement[row.canonicalKey] === row ->
                    row.copy(visibility = "visible")
                else -> row
            }
        }
    }

    fun save(prefs: PreferencesStore, profileId: String): Boolean = prefs.edit(commit = true) {
        if (isEmpty) remove(key(profileId)) else putString(key(profileId), Json.encodeToString(links))
    }

    companion object {
        val EMPTY = ChannelGrouping(emptyMap())
        private const val PREFIX = "manual:"
        private fun key(profileId: String) = "channel_grouping_v1_$profileId"

        fun fromLinksOrNull(links: Map<String, String>): ChannelGrouping? {
            if (links.any { (id, root) -> id.isBlank() || root.isBlank() || (root != id && root in links) }) return null
            return ChannelGrouping(links)
        }

        fun read(prefs: PreferencesStore, profileId: String): ChannelGrouping {
            val json = prefs.getString(key(profileId)) ?: return EMPTY
            val links = try {
                Json.decodeFromString<Map<String, String>>(json)
            } catch (_: IllegalArgumentException) {
                return EMPTY
            }
            // Reject chains and cycles, including a link into a split group.
            if (links.any { (id, root) -> id.isBlank() || root.isBlank() || (root != id && root in links) }) return EMPTY
            return ChannelGrouping(links)
        }

        fun eligibleSources(sources: List<PlaylistSourceEntity>): Set<String> = sources.asSequence()
            .filter { it.enabled && SourceType.fromString(it.sourceType) != SourceType.DISPATCHARR }
            .map { it.id }.toSet()

        fun eligible(row: ChannelEntity, sources: Set<String>): Boolean =
            row.channelId.isNotBlank() && row.sourceId in sources && row.bucket != "Live Events" &&
                (row.visibility == "visible" || row.visibility == "standby")

        fun isManualKey(key: String): Boolean = key.startsWith(PREFIX)

        /** A title, TVG ID or network match cannot silently undo a manual decision. */
        fun allowsAutomaticPeer(a: ChannelEntity, b: ChannelEntity): Boolean =
            a.canonicalKey == b.canonicalKey || (!isManualKey(a.canonicalKey) && !isManualKey(b.canonicalKey))
    }
}
