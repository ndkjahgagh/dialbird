package com.dialbird.app.vm

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.recording.Recording
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Policy snapshot for a request delivered outside the unlocked application UI. */
class ExternalProfilePolicy private constructor(
    private val db: DialbirdDatabase,
    private val profile: UserProfileEntity?,
    val rules: ParentRules,
) {
    private data class CatalogSnapshot(
        val chById: Map<String, ChannelEntity>,
        val prefsById: Map<String, ChannelPrefEntity>,
        val sourcesById: Map<String, PlaylistSourceEntity>,
        val byFeedKey: Map<String, List<ChannelEntity>>,
        val byNormTitle: Map<String, List<ChannelEntity>>,
    )

    private val snapshotMutex = Mutex()
    private var cachedSnapshot: CatalogSnapshot? = null

    val mutationRestricted: Boolean get() = profile == null || rules.restricted
    val canScheduleAllowedChannel: Boolean get() = profile != null && !profile.isKidsProfile
    val hasChannelRestrictions = mutationRestricted || profile == null ||
        ProfileController.parseAllowedGroups(profile.allowedGroupsJson).isNotEmpty() ||
        ProfileController.parseCountryFilter(profile.countryFilterJson)?.isActive == true

    private suspend fun catalogSnapshot(): CatalogSnapshot {
        cachedSnapshot?.let { return it }
        return snapshotMutex.withLock {
            cachedSnapshot?.let { return@withLock it }
            val channels = db.channelDao().getAllEnabledChannels()
            val chById = channels.associateBy { it.channelId }
            val prefsById = db.channelPrefDao().getAll().associateBy { it.channelId }
            val sourcesById = db.playlistSourceDao().getAll().associateBy { it.id }
            val byFeedKey = HashMap<String, MutableList<ChannelEntity>>()
            val byNormTitle = HashMap<String, MutableList<ChannelEntity>>()
            for (ch in channels) {
                val fk = ch.canonicalKey.trim()
                if (fk.isNotEmpty()) byFeedKey.getOrPut(fk) { ArrayList(2) }.add(ch)
                val nt = ParentalGate.normalizeTitleForMatch(ch.title)
                if (nt.isNotEmpty()) byNormTitle.getOrPut(nt) { ArrayList(2) }.add(ch)
            }
            CatalogSnapshot(
                chById = chById,
                prefsById = prefsById,
                sourcesById = sourcesById,
                byFeedKey = byFeedKey,
                byNormTitle = byNormTitle,
            ).also { cachedSnapshot = it }
        }
    }

    suspend fun allowsChannel(channel: ChannelEntity?): Boolean {
        val current = profile ?: return false
        if (channel == null) return !hasChannelRestrictions
        val snap = cachedSnapshot
        val pref = if (snap != null) snap.prefsById[channel.channelId] else db.channelPrefDao().getById(channel.channelId)
        val source = if (snap != null) snap.sourcesById[channel.sourceId] else db.playlistSourceDao().getById(channel.sourceId)
        return isAllowedVisibility(channel.visibility) && pref?.hidden != true &&
            ParentalGate.allowsChannel(channel, rules, pref?.customGroup) &&
            ProfileController.allowsChannel(channel, current, pref?.customGroup, source?.sourceType)
    }

    /**
     * Same decision as [allowsChannel] from already-loaded rows, for bulk background passes (headless
     * Auto-DVR evaluation) that would otherwise issue two queries per channel.
     */
    fun allowsChannelSnapshot(channel: ChannelEntity, pref: ChannelPrefEntity?, sourceType: String?): Boolean {
        val current = profile ?: return false
        return isAllowedVisibility(channel.visibility) && pref?.hidden != true &&
            ParentalGate.allowsChannel(channel, rules, pref?.customGroup) &&
            ProfileController.allowsChannel(channel, current, pref?.customGroup, sourceType)
    }

    suspend fun allowsRecording(channelId: String, title: String): Boolean {
        if (rules.restricted && rules.blockAdult && ParentalGate.isAdultCategory(title)) return false
        val ch = channelId.trim().takeIf { it.isNotEmpty() }?.let { id ->
            cachedSnapshot?.chById?.get(id) ?: db.channelDao().getById(id)
        }
        return allowsChannel(ch)
    }

    suspend fun filterRecordings(recordings: List<Recording>): List<Recording> {
        if (recordings.isEmpty() || profile == null) return emptyList()
        catalogSnapshot()
        return recordings.filter { allowsRecording(it) }
    }

    suspend fun allowsRecording(rec: Recording): Boolean {
        val current = profile ?: return false
        if (rules.restricted && rules.blockAdult && (
                ParentalGate.isAdultCategory(rec.title) ||
                    ParentalGate.isAdultCategory(rec.groupKey) ||
                    ParentalGate.isAdultCategory(rec.channelTitle)
                )
        ) {
            return false
        }
        val snap = catalogSnapshot()
        if (!ParentalGate.allowsRecording(rec, snap.chById, rules, snap.prefsById, snap.byFeedKey, snap.byNormTitle)) {
            return false
        }
        val direct = snap.chById[rec.channelId]
        if (direct != null) {
            val source = snap.sourcesById[direct.sourceId]
            return isAllowedVisibility(direct.visibility) && snap.prefsById[direct.channelId]?.hidden != true &&
                ProfileController.allowsChannel(direct, current, snap.prefsById[direct.channelId]?.customGroup, source?.sourceType)
        }
        if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
            val matches = LinkedHashSet<ChannelEntity>()
            val fk = rec.feedKey.trim()
            if (fk.isNotEmpty()) matches.addAll(snap.byFeedKey[fk].orEmpty())
            val nt = ParentalGate.normalizeTitleForMatch(rec.channelTitle)
            if (nt.isNotEmpty()) matches.addAll(snap.byNormTitle[nt].orEmpty())
            if (matches.isEmpty()) return !hasChannelRestrictions
            return matches.all { ch ->
                isAllowedVisibility(ch.visibility) && snap.prefsById[ch.channelId]?.hidden != true &&
                    ProfileController.allowsChannel(ch, current, snap.prefsById[ch.channelId]?.customGroup, snap.sourcesById[ch.sourceId]?.sourceType)
            }
        }
        return !hasChannelRestrictions
    }

    /**
     * P56: Single-recording access check for stream/range/segment requests that avoids loading the
     * entire channel catalogue (40k+ rows) into memory when a direct channel row lookup suffices.
     */
    suspend fun allowsSingleRecording(rec: Recording): Boolean {
        val current = profile ?: return false
        if (rules.restricted && rules.blockAdult && (
                ParentalGate.isAdultCategory(rec.title) ||
                    ParentalGate.isAdultCategory(rec.groupKey) ||
                    ParentalGate.isAdultCategory(rec.channelTitle)
                )
        ) {
            return false
        }
        val snap = cachedSnapshot
        if (snap != null) {
            return allowsRecording(rec)
        }
        val direct = rec.channelId.trim().takeIf { it.isNotEmpty() }?.let { id ->
            db.channelDao().getById(id)
        }
        if (direct != null) {
            val pref = db.channelPrefDao().getById(direct.channelId)
            val source = db.playlistSourceDao().getById(direct.sourceId)
            val chMap = mapOf(direct.channelId to direct)
            val prefMap = if (pref != null) mapOf(direct.channelId to pref) else emptyMap()
            if (!ParentalGate.allowsRecording(rec, chMap, rules, prefMap, emptyMap(), emptyMap())) {
                return false
            }
            return isAllowedVisibility(direct.visibility) && pref?.hidden != true &&
                ProfileController.allowsChannel(direct, current, pref?.customGroup, source?.sourceType)
        }
        if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
            return allowsRecording(rec)
        }
        if (!ParentalGate.allowsRecording(rec, emptyMap(), rules, emptyMap(), emptyMap(), emptyMap())) {
            return false
        }
        return !hasChannelRestrictions
    }

    companion object {
        private val ALLOWED_VISIBILITIES = setOf("visible", "standby")

        private fun isAllowedVisibility(visibility: String): Boolean =
            visibility in ALLOWED_VISIBILITIES

        suspend fun load(db: DialbirdDatabase, activeId: String?, parental: ParentalControls): ExternalProfilePolicy {
            val id = activeId?.trim()?.ifEmpty { null } ?: UserProfileEntity.DEFAULT_ID
            val profile = db.userProfileDao().getById(id)
            val effective = ParentalGate.effectiveRules(parental.rules(), profile ?: UserProfileEntity(id = id, name = "", isKidsProfile = true))
            return ExternalProfilePolicy(db, profile, ParentalGate.forExternalLauncher(effective))
        }
    }
}
