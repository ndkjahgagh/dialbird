package com.dialbird.app.vm

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.recording.Recording

/** Policy snapshot for a request delivered outside the unlocked application UI. */
class ExternalProfilePolicy private constructor(
    private val db: DialbirdDatabase,
    private val profile: UserProfileEntity?,
    val rules: ParentRules,
) {
    val mutationRestricted: Boolean get() = profile == null || rules.restricted
    val canScheduleAllowedChannel: Boolean get() = profile != null && !profile.isKidsProfile
    val hasChannelRestrictions = mutationRestricted || profile == null ||
        ProfileController.parseAllowedGroups(profile.allowedGroupsJson).isNotEmpty() ||
        ProfileController.parseCountryFilter(profile.countryFilterJson)?.isActive == true

    suspend fun allowsChannel(channel: ChannelEntity?): Boolean {
        val current = profile ?: return false
        if (channel == null) return !hasChannelRestrictions
        val pref = db.channelPrefDao().getById(channel.channelId)
        val source = db.playlistSourceDao().getById(channel.sourceId)
        return channel.visibility != "hidden" && pref?.hidden != true &&
            ParentalGate.allowsChannel(channel, rules, pref?.customGroup) &&
            ProfileController.allowsChannel(channel, current, pref?.customGroup, source?.sourceType)
    }

    /**
     * Same decision as [allowsChannel] from already-loaded rows, for bulk background passes (headless
     * Auto-DVR evaluation) that would otherwise issue two queries per channel.
     */
    fun allowsChannelSnapshot(channel: ChannelEntity, pref: ChannelPrefEntity?, sourceType: String?): Boolean {
        val current = profile ?: return false
        return channel.visibility != "hidden" && pref?.hidden != true &&
            ParentalGate.allowsChannel(channel, rules, pref?.customGroup) &&
            ProfileController.allowsChannel(channel, current, pref?.customGroup, sourceType)
    }

    suspend fun allowsRecording(channelId: String, title: String): Boolean {
        if (rules.restricted && rules.blockAdult && ParentalGate.isAdultCategory(title)) return false
        val ch = channelId.trim().takeIf { it.isNotEmpty() }?.let { db.channelDao().getById(it) }
        return allowsChannel(ch)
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
        val channels = db.channelDao().getAllEnabledChannels()
        val chById = channels.associateBy { it.channelId }
        val prefsById = db.channelPrefDao().getAll().associateBy { it.channelId }
        val byFeedKey = HashMap<String, MutableList<ChannelEntity>>()
        val byNormTitle = HashMap<String, MutableList<ChannelEntity>>()
        for (ch in channels) {
            val fk = ch.canonicalKey.trim()
            if (fk.isNotEmpty()) byFeedKey.getOrPut(fk) { ArrayList(2) }.add(ch)
            val nt = ParentalGate.normalizeTitleForMatch(ch.title)
            if (nt.isNotEmpty()) byNormTitle.getOrPut(nt) { ArrayList(2) }.add(ch)
        }
        if (!ParentalGate.allowsRecording(rec, chById, rules, prefsById, byFeedKey, byNormTitle)) {
            return false
        }
        val direct = chById[rec.channelId]
        if (direct != null) {
            val source = db.playlistSourceDao().getById(direct.sourceId)
            return direct.visibility != "hidden" && prefsById[direct.channelId]?.hidden != true &&
                ProfileController.allowsChannel(direct, current, prefsById[direct.channelId]?.customGroup, source?.sourceType)
        }
        if (rec.sourceId == Recording.NAS_SHARED_SOURCE_ID) {
            val matches = LinkedHashSet<ChannelEntity>()
            val fk = rec.feedKey.trim()
            if (fk.isNotEmpty()) matches.addAll(byFeedKey[fk].orEmpty())
            val nt = ParentalGate.normalizeTitleForMatch(rec.channelTitle)
            if (nt.isNotEmpty()) matches.addAll(byNormTitle[nt].orEmpty())
            if (matches.isEmpty()) return !hasChannelRestrictions
            val sourcesById = db.playlistSourceDao().getAll().associateBy { it.id }
            return matches.all { ch ->
                ch.visibility != "hidden" && prefsById[ch.channelId]?.hidden != true &&
                    ProfileController.allowsChannel(ch, current, prefsById[ch.channelId]?.customGroup, sourcesById[ch.sourceId]?.sourceType)
            }
        }
        return !hasChannelRestrictions
    }

    companion object {
        suspend fun load(db: DialbirdDatabase, activeId: String?, parental: ParentalControls): ExternalProfilePolicy {
            val id = activeId?.trim()?.ifEmpty { null } ?: UserProfileEntity.DEFAULT_ID
            val profile = db.userProfileDao().getById(id)
            val effective = ParentalGate.effectiveRules(parental.rules(), profile ?: UserProfileEntity(id = id, name = "", isKidsProfile = true))
            return ExternalProfilePolicy(db, profile, ParentalGate.forExternalLauncher(effective))
        }
    }
}
