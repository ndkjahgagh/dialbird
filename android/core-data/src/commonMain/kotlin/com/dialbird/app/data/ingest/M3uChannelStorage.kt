package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamFieldCipher
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.StoredStreamIdentity
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.data.net.ParsedHttpUrl
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import okio.ByteString.Companion.encodeUtf8

/** Retain installed IDs when only a request signature rotates. Distinct feeds stay distinct. */
class M3uChannelStorage(
    previous: List<StoredStreamIdentity>,
    secrets: SourceSecrets,
    sourceId: String? = null,
    protectedIds: Set<String> = emptySet(),
) {
    private data class InstalledIdentity(
        val id: String,
        val requestDigest: String,
        val endpointDigest: String,
        val stableId: String?,
    )

    /** An incoming row at the address of an installed one, whose title, group or guide ID changed. */
    private class UrlMove(val identity: List<String>) {
        var stagedId: String? = null
        var filteredId: String? = null
        var ambiguous = false
    }

    private fun digest(value: String) = value.encodeUtf8().sha256().hex()

    // The lookup index must not retain the decrypted path or query for the duration of ingest.
    private fun indexKey(key: List<String>): List<String> = listOf(digest(key.first())) + key.drop(1)
    private val cipher = StreamFieldCipher(secrets.streamStorageKey)
    private val unreadableIds = HashSet<String>()
    // A null value marks an address shared by several installed rows.
    private val installedByRequest = HashMap<String, String?>()
    private val installedByLocation = HashMap<String, String?>()
    private val existing = previous.mapNotNull { row ->
        val opened = runCatching {
            cipher.open(row.streamRef, allowLegacyPlaintext = true)
        }.getOrNull() ?: run {
            unreadableIds.add(row.channelId)
            return@mapNotNull null
        }
        val (key, parsedUrl) = identityAndParsed(opened, row.tvgId, row.title, row.rawGroup)
        val stable = if (sourceId == null || parsedUrl == null) null else
            SmartChannelMapper.makeDeterministicChannelId(sourceId, key.joinToString("\u0000"))
        val request = digest(opened)
        val hasQuery = '?' in opened
        val endpoint = if (hasQuery) digest(opened.substringBefore('?')) else request
        val location = if (hasQuery) digest(locationWithoutSignature(opened, parsedUrl)) else request
        indexAddress(installedByRequest, request, row.channelId)
        indexAddress(installedByLocation, location, row.channelId)
        indexKey(key) to InstalledIdentity(row.channelId, request, endpoint, stable)
    }.groupBy({ it.first }, { it.second })
    private val existingByMeta = previous
        .filter { it.tvgId.isNotBlank() || it.title.isNotBlank() }
        .groupBy({ Triple(it.tvgId, it.title, it.rawGroup) }, { it.channelId })
    private val reserved = previous.mapTo(HashSet()) { it.channelId }.apply { addAll(protectedIds) }
    private val claimed = HashSet<String>()
    private val provisionalOwners = mutableMapOf<String, String>()
    private val filteredExactIds = mutableSetOf<String>()
    private val conflictedIds = mutableMapOf<String, String?>()
    private val pendingMoves = mutableMapOf<String, String>()
    private val filteredMoves = mutableMapOf<String, String>()
    private val requestMoves = mutableMapOf<String, UrlMove>()
    private val locationMoves = mutableMapOf<String, UrlMove>()
    internal val hasInstalledRows = previous.isNotEmpty()
    internal var movedStagedIds = false
        private set

    private fun stableId(channel: ChannelEntity, key: List<String>, parsedUrl: ParsedHttpUrl?): String =
        if (parsedUrl == null) channel.channelId
        else SmartChannelMapper.makeDeterministicChannelId(channel.sourceId, key.joinToString("\u0000"))

    /** Marks installed rows from an already-matched raw-lineup prefix as claimed so later chunks cannot steal them. */
    internal fun markInstalledIdsClaimed(ids: Collection<String>) {
        claimed.addAll(ids)
    }

    /** Protect the stable ID and any installed ID retained across a signed URL rotation. */
    internal fun preserveFilteredIds(
        channel: ChannelEntity,
        candidates: MutableSet<String>?,
        filteredInstalledIds: MutableSet<String>? = null,
    ) {
        val (key, parsedUrl) = identityAndParsed(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val stable = stableId(channel, key, parsedUrl)
        val request = digest(channel.streamRef)
        trackUnreadableOwner(channel, stable)
        if (channel.channelId in unreadableIds) filteredExactIds.add(channel.channelId)
        candidates?.remove(stable)
        existing[indexKey(key)]?.forEach { candidates?.remove(it.id) }
        noteUrlMove(channel, key, parsedUrl, request, filteredId = stable).forEach { candidates?.remove(it) }
        val old = installedId(channel, key, request) ?: channel.channelId.takeIf { it in unreadableIds }
            ?: uniqueMetadataId(channel) ?: return
        candidates?.remove(old)
        filteredInstalledIds?.add(old)
        // A filtered sibling must also count when deciding whether a move is unique.
        noteMove(old, stable)
        // When a moved feed disappears behind Smart, the next refresh cannot infer
        // its former path. Migrate only an unambiguous saved identity to its current ID.
        if (old != stable) {
            val prior = filteredMoves[old]
            filteredMoves[old] = if (prior == null || prior == stable) stable else ""
        }
    }

    internal suspend fun filteredRemaps(db: DialbirdDatabase, filtered: Boolean, preferenceIds: Set<String>): Map<String, String> {
        if (hasInstalledRows) promoteFilteredUrlMoves()
        if (!hasInstalledRows || (filteredMoves.isEmpty() && !filtered)) return emptyMap()
        // Take this snapshot inside the commit transaction. A user may have added a
        // favorite or scheduled a recording during a long playlist download.
        val saved = ChannelIdRemapper.collectUserReferencedIds(db) + db.channelDao().savedChannelIds() + preferenceIds
        if (saved.isEmpty()) return emptyMap()
        if (filtered) {
            // A group allowlist can skip a feed before the parser callback. Use its last
            // installed path when a prior move left a legacy ID on that row.
            for (rows in existing.values) {
                val row = rows.singleOrNull() ?: continue
                val old = row.id
                val stable = row.stableId ?: continue
                if (old !in saved || old in claimed || old in filteredMoves) continue
                if (stable != old) filteredMoves[old] = stable
            }
        }
        if (filteredMoves.isEmpty()) return emptyMap()
        val present = db.channelDao().getByIds(filteredMoves.keys.toList() + filteredMoves.values).mapTo(hashSetOf()) { it.channelId }
        val counts = filteredMoves.values.groupingBy { it }.eachCount()
        return filteredMoves.filter { (old, next) ->
            next.isNotEmpty() && old !in conflictedIds && next !in conflictedIds && pendingMoves[old] != "" && counts[next] == 1 &&
                old in saved && next !in saved && old !in present && next !in present
        }
    }

    private fun installedId(channel: ChannelEntity, key: List<String>, request: String): String? {
        val options = existing[indexKey(key)] ?: return null
        options.firstOrNull {
            it.id == channel.channelId || it.requestDigest == request
        }?.let { return it.id }
        // Stable path hashes may intentionally omit the CDN host. A second host
        // is a possible move, while rotating a signature on one endpoint is not.
        val endpoint = if ('?' in channel.streamRef) digest(channel.streamRef.substringBefore('?')) else request
        return options.singleOrNull { it.endpointDigest == endpoint }?.id
    }

    private fun uniqueMetadataId(channel: ChannelEntity): String? =
        existingByMeta[Triple(channel.tvgId, channel.title, channel.rawGroup)]?.singleOrNull()

    private fun noteMove(old: String, next: String) {
        val prior = pendingMoves[old]
        pendingMoves[old] = if (prior == null || prior == next) next else ""
    }

    private fun indexAddress(index: MutableMap<String, String?>, address: String, id: String) {
        index[address] = if (address in index && index[address] != id) null else id
    }

    private fun locationDigest(ref: String, request: String, parsedUrl: ParsedHttpUrl?): String =
        if ('?' in ref) digest(locationWithoutSignature(ref, parsedUrl)) else request

    /** Record a possible rename at an unchanged address and return the installed IDs it may belong to. */
    private fun noteUrlMove(
        channel: ChannelEntity,
        key: List<String>,
        parsedUrl: ParsedHttpUrl?,
        request: String,
        stagedId: String? = null,
        filteredId: String? = null,
    ): List<String> {
        if (!hasInstalledRows) return emptyList()
        val byRequest = installedByRequest[request]
        val byLocation = installedByLocation[locationDigest(channel.streamRef, request, parsedUrl)]
        for ((moves, old) in listOf(requestMoves to byRequest, locationMoves to byLocation)) {
            if (old == null) continue
            val identity = indexKey(key)
            val move = moves.getOrPut(old) { UrlMove(identity) }
            if (move.identity != identity || (stagedId != null && move.stagedId != null && move.stagedId != stagedId)) {
                move.ambiguous = true
            }
            if (stagedId != null) move.stagedId = stagedId
            if (filteredId != null) move.filteredId = filteredId
        }
        return listOfNotNull(byRequest, byLocation)
    }

    /** Unambiguous renames, preferring the exact address over one that differs only by its signature. */
    private fun uniqueUrlMoves(): Map<String, UrlMove> =
        (locationMoves + requestMoves).filter { (old, move) ->
            !move.ambiguous && old !in claimed && old !in conflictedIds && old !in pendingMoves
        }

    private fun promoteFilteredUrlMoves() {
        val targets = filteredMoves.values.toHashSet()
        for ((old, move) in uniqueUrlMoves()) {
            val next = move.filteredId ?: continue
            if (old != next && old !in filteredMoves && targets.add(next)) filteredMoves[old] = next
        }
    }

    // A stable key can omit the host. After key loss, a distinct per-URL ID is stronger
    // evidence, otherwise every host sharing that key is a possible owner until EOF.
    private fun trackUnreadableOwner(channel: ChannelEntity, stable: String) {
        if (stable !in unreadableIds || channel.channelId in unreadableIds || stable in conflictedIds) return
        val first = provisionalOwners.getOrPut(stable) { channel.channelId }
        if (first == channel.channelId) return
        // The first candidate might have been Smart-filtered without ever being staged.
        conflictedIds[stable] = if (stable in claimed) claimUniqueId(first, first, channel.sourceId) else null
    }

    // Only the complete feed can distinguish a relocated station from a new sibling
    // listed before the original. Retain just the IDs while streaming, not whole rows.
    internal suspend fun resolveStagedMoves(db: DialbirdDatabase, stagingId: String, preferenceIds: Set<String> = emptySet()): Set<String> {
        var unresolved = emptySet<String>()
        // Ambiguous metadata cannot recover a legacy ID. Publishing the new rows would
        // make its saved state look orphaned to the full-sync cleanup.
        for ((old, next) in pendingMoves) {
            if (next.isEmpty() && old in unreadableIds && old !in claimed &&
                old !in provisionalOwners && old !in filteredExactIds
            ) conflictedIds[old] = null
        }
        if (conflictedIds.isNotEmpty()) {
            val saved = ChannelIdRemapper.collectUserReferencedIds(db) + db.channelDao().savedChannelIds()
            unresolved = conflictedIds.keys.intersect(saved + preferenceIds)
            for ((old, replacement) in conflictedIds) {
                if (replacement != null) moveStagedId(db, stagingId, old, replacement)
            }
        }
        for ((old, next) in pendingMoves) {
            if (old in claimed || old in conflictedIds || next.isEmpty() || next !in claimed) continue
            if (moveStagedId(db, stagingId, next, old)) claimed.add(old)
        }
        // An unchanged address proves a rename only when no incoming row still carries the
        // installed station's own title, group and guide ID. Otherwise that station moved,
        // and whatever is at its old address is a different one.
        for ((old, move) in uniqueUrlMoves()) {
            val next = move.stagedId ?: continue
            if (moveStagedId(db, stagingId, next, old)) claimed.add(old)
        }
        return unresolved
    }

    private suspend fun moveStagedId(db: DialbirdDatabase, stagingId: String, from: String, to: String): Boolean =
        (db.channelDao().retainStagedM3uId(stagingId, from, to) == 1).also { if (it) movedStagedIds = true }

    /** A standalone import can recover an unreadable legacy ID from unique stored metadata. */
    fun prepare(channel: ChannelEntity): ChannelEntity = sealChannel(prepareIdentity(channel, staged = false))

    /** Playlist imports defer metadata-only recovery until [resolveStagedMoves] sees all siblings. */
    internal fun prepareForStaging(channel: ChannelEntity): ChannelEntity = sealChannel(prepareIdentity(channel, staged = true))

    /** Resolves stable/installed channel ID without running 5-field AES-GCM sealing until flush sees `!repeating` (R1a). */
    internal fun prepareIdentityForStaging(channel: ChannelEntity): ChannelEntity = prepareIdentity(channel, staged = true)

    internal fun sealChannel(channel: ChannelEntity): ChannelEntity = channel.copy(
        streamRef = cipher.seal(channel.streamRef),
        catchupSource = cipher.seal(channel.catchupSource),
        streamReferer = cipher.seal(channel.streamReferer),
        drmLicenseRef = cipher.seal(channel.drmLicenseRef),
        streamHeadersRef = cipher.seal(channel.streamHeadersRef),
    )

    private fun prepareIdentity(channel: ChannelEntity, staged: Boolean): ChannelEntity {
        val (key, parsedUrl) = identityAndParsed(channel.streamRef, channel.tvgId, channel.title, channel.rawGroup)
        val request = if (hasInstalledRows) digest(channel.streamRef) else ""
        val matched = if (hasInstalledRows) installedId(channel, key, request) else null
        val stable = if (matched == null) stableId(channel, key, parsedUrl) else null
        if (stable != null && staged) trackUnreadableOwner(channel, stable)
        // The old secret may be gone, but a deterministic ID still identifies its feed.
        val installed = when {
            matched != null -> matched
            unreadableIds.isEmpty() -> null
            channel.channelId in unreadableIds -> channel.channelId
            stable != null && stable in unreadableIds && stable !in conflictedIds -> stable
            !staged -> uniqueMetadataId(channel)?.takeIf { it in unreadableIds }
            else -> null
        }
        val id = if (installed != null && claimed.add(installed)) {
            installed
        } else {
            claimUniqueId(stable ?: stableId(channel, key, parsedUrl), channel.channelId, channel.sourceId)
        }
        if (installed == null && hasInstalledRows) {
            uniqueMetadataId(channel)?.let { old -> if (old !in claimed) noteMove(old, id) }
            noteUrlMove(channel, key, parsedUrl, request, stagedId = id)
        }
        return if (id == channel.channelId && (channel.tvgId.isNotBlank() || channel.tvgIdLower == "dialbird-name:$id")) {
            channel
        } else {
            channel.copy(
                channelId = id,
                tvgIdLower = if (channel.tvgId.isBlank()) "dialbird-name:$id" else channel.tvgIdLower,
            )
        }
    }

    private fun claimUniqueId(suggested: String, fallbackId: String, sourceId: String): String {
        if (suggested !in reserved && claimed.add(suggested)) return suggested
        if (fallbackId !in reserved && claimed.add(fallbackId)) return fallbackId
        var suffix = 2
        while (true) {
            val candidate = SmartChannelMapper.makeDeterministicChannelId(sourceId, "$fallbackId#$suffix")
            if (candidate !in reserved && claimed.add(candidate)) return candidate
            suffix++
        }
    }

    companion object {
        internal fun identity(ref: String, tvgId: String, title: String, group: String): List<String> =
            identityAndParsed(ref, tvgId, title, group).first

        private fun identityAndParsed(
            ref: String,
            tvgId: String,
            title: String,
            group: String,
        ): Pair<List<String>, ParsedHttpUrl?> {
            val url = ref.toParsedHttpUrlOrNull() ?: return listOf(ref, tvgId, title, group) to null
            val queryParts = ArrayList<String>()
            for (name in url.queryParameterNames.sorted()) {
                if (name.lowercase() in STABLE_IDENTITY_QUERY_KEYS) {
                    url.queryParameterValues(name).forEach { value ->
                        queryParts.add(if (value != null) "$name=$value" else name)
                    }
                }
            }
            val pathAndQuery = if (queryParts.isEmpty()) url.encodedPath else "${url.encodedPath}?${queryParts.joinToString("&")}"
            val keyLocation = if (queryParts.isEmpty() && url.encodedPath.lowercase() in GENERIC_STREAM_PATHS) {
                "${url.host.lowercase()}:${url.port}$pathAndQuery"
            } else {
                pathAndQuery
            }
            return listOf(keyLocation, tvgId, title, group) to url
        }

        private fun locationWithoutSignature(ref: String, parsed: ParsedHttpUrl?): String {
            val url = parsed ?: return ref
            return buildString {
                append(ref.substringBefore('?'))
                for (name in url.queryParameterNames.sorted()) {
                    if (name.lowercase() in SIGNATURE_QUERY_KEYS) continue
                    append('?').append(name.length).append(':').append(name)
                    for (value in url.queryParameterValues(name)) append('=').append(value?.length).append(':').append(value)
                }
            }
        }

        // Any other parameter may select the channel, so a difference in it is not a rotation.
        private val SIGNATURE_QUERY_KEYS = setOf(
            "token", "access_token", "auth", "sig", "sign", "signature", "hash", "hmac", "md5",
            "expires", "expiry", "expire", "exp", "nonce", "session", "sid", "hdnts", "hdnea", "wmsauthsign",
        )

        private val STABLE_IDENTITY_QUERY_KEYS = setOf(
            "id", "stream", "channel", "stream_id", "channel_id", "quality", "variant",
        )
        private val GENERIC_STREAM_PATHS = setOf(
            "/",
            "/playlist.m3u8",
            "/index.m3u8",
            "/master.m3u8",
            "/stream.m3u8",
            "/stream.ts",
            "/live.m3u8",
            "/live.ts",
            "/video.m3u8",
        )
    }
}
