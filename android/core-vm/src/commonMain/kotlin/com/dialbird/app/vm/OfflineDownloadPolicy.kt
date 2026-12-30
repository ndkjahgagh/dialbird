package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.VodDownloadEntity
import com.dialbird.app.vod.OfflineDownloadMetadataCodec
import com.dialbird.app.vod.VodCatalogItem
import com.dialbird.app.vod.VodKind

/**
 * Single authoritative offline-download access, mutation, and enqueue gate across
 * core-vm and shared-ui (`A01`, `A02`, `A05`, `B055`).
 */
object OfflineDownloadPolicy {
    fun canAccess(
        entry: VodDownloadEntity,
        state: MainUiState,
        channelById: Map<String, ChannelEntity>? = null,
        activeJellyfinServerId: String = state.jellyfin.serverId,
    ): Boolean {
        if (state.isProfileSelectionRequired) return false
        if (entry.profileId != state.activeProfile.id) return false
        val catchup = entry.itemKind == com.dialbird.app.vod.VodDownloadManager.CATCHUP
        if (catchup) {
            val ref = CatchupRef.decode(entry.itemId) ?: return false
            val channel = if (channelById != null) {
                channelById[ref.channelId]?.takeIf { it.sourceId == entry.sourceId }
            } else {
                state.allEnabledChannels.firstOrNull {
                    it.sourceId == entry.sourceId && it.channelId == ref.channelId
                }
            }
            if (channel == null || state.sources.none { it.id == entry.sourceId && it.enabled }) {
                // An offline copy remains manageable by its unrestricted owner after source removal.
                // Never infer a missing channel's group, country or age eligibility.
                return !ControllerAccessPolicy.isMutationBlocked(state) && !state.effectiveParentRules.restricted &&
                    state.activeProfile.allowedGroupsJson.isNullOrBlank() &&
                    ProfileController.parseCountryFilter(state.activeProfile.countryFilterJson)?.isActive != true
            }
            if (!CatchupDownload.allowed(channel, state)) return false
        }
        val effRules = ParentalGate.effectiveRules(state.parent, state.activeProfile)
        if (effRules.restricted && effRules.lockReplays) return false

        val env = OfflineDownloadMetadataCodec.decode(entry.markersJson)
        val resolvedRating = if (effRules.restricted) {
            resolveRating(entry = entry, envelopeRating = env.contentRating, ratingKnown = env.ratingKnown, state = state)
        } else {
            null
        }
        if (effRules.restricted) {
            if (effRules.blockAdult && env.isAdult) return false
            val hasRatingCeiling = !effRules.maxRating.isNullOrBlank()
            if (resolvedRating.isNullOrBlank() && hasRatingCeiling) {
                return false
            }
            if (!resolvedRating.isNullOrBlank()) {
                if (!ParentalGate.allowsRating(resolvedRating, effRules)) return false
                if (effRules.blockAdult && ParentalGate.isAdultCategory(resolvedRating)) return false
            }
        }
        if (!catchup && (!ParentalGate.allowsVodCategory(entry.subtitle, effRules, resolvedRating) ||
            !ProfileController.allowsVodCategory(entry.subtitle, state.activeProfile))
        ) {
            return false
        }

        when (entry.sourceId) {
            "plex" -> {
                if (!state.plex.isConfigured || state.plex.homeSessionLocked) return false
                val activeServer = state.plex.serverMachineId.trim()
                val entryServer = entry.plexServerMachineId.trim().ifBlank { env.serverIdentity.trim() }
                if (activeServer.isNotEmpty() && entryServer != activeServer) return false
                if (activeServer.isEmpty() && entryServer.isNotEmpty()) return false

                val activeUser = state.plex.activeHomeUserUuid.trim()
                val entryUser = entry.plexUserUuid.trim().ifBlank { env.userIdentity.trim() }
                if (activeUser.isNotEmpty()) {
                    if (!entryUser.equals(activeUser, ignoreCase = true)) return false
                } else if (entryUser.isNotEmpty()) {
                    return false
                }
            }
            "jellyfin" -> {
                if (!state.jellyfin.isConfigured) return false
                val cleanActiveServerId = activeJellyfinServerId.trim()
                val cleanEntryServerId = env.jellyfinServerId.trim()
                val serverMatches = when {
                    cleanActiveServerId.isNotEmpty() && cleanEntryServerId.isNotEmpty() ->
                        cleanActiveServerId.equals(cleanEntryServerId, ignoreCase = true)
                    else -> {
                        val activeServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(state.jellyfin.serverUrl)
                        val entryServer = OfflineDownloadMetadataCodec.canonicalizeServerUrl(env.serverIdentity)
                        activeServer.isNotEmpty() && entryServer == activeServer
                    }
                }
                if (!serverMatches) return false

                val activeUser = state.jellyfin.userId.trim()
                val entryUser = env.userIdentity.trim()
                if (activeUser.isNotEmpty()) {
                    if (!entryUser.equals(activeUser, ignoreCase = true)) return false
                } else if (entryUser.isNotEmpty()) {
                    return false
                }
            }
        }
        return true
    }

    fun canMutate(
        entry: VodDownloadEntity,
        state: MainUiState,
        channelById: Map<String, ChannelEntity>? = null,
        activeJellyfinServerId: String = state.jellyfin.serverId,
    ): Boolean = canAccess(entry, state, channelById, activeJellyfinServerId)

    fun canDeleteOrPause(entry: VodDownloadEntity, state: MainUiState): Boolean =
        entry.profileId == state.activeProfile.id && !ControllerAccessPolicy.isMutationBlocked(state)

    fun allowsEnqueue(
        categoryName: String,
        contentRating: String,
        state: MainUiState,
    ): Boolean = allowsEnqueue(
        categoryName = categoryName,
        contentRating = contentRating,
        state = state,
        isAdult = false,
    )

    fun allowsEnqueue(
        categoryName: String,
        contentRating: String,
        state: MainUiState,
        isAdult: Boolean,
    ): Boolean {
        if (ControllerAccessPolicy.isMutationBlocked(state)) return false
        val effRules = state.effectiveParentRules
        if (!ParentalGate.allowsVodItem(
                categoryName = categoryName,
                rules = effRules,
                contentRating = contentRating.trim().ifEmpty { null },
                isAdult = isAdult,
            )
        ) {
            return false
        }
        return ControllerAccessPolicy.allowsVodCategoryAndRating(
            categoryName = categoryName,
            contentRating = contentRating,
            state = state,
            effRules = effRules,
            requireKnownRatingWhenCeilingSet = true,
        )
    }

    private fun resolveRating(
        entry: VodDownloadEntity,
        envelopeRating: String,
        ratingKnown: Boolean,
        state: MainUiState,
    ): String? {
        if (ratingKnown && envelopeRating.isNotBlank()) return envelopeRating.trim()
        val fromCatalog = lookupCatalogRating(entry, state)?.trim().takeIf { !it.isNullOrBlank() }
        return fromCatalog ?: envelopeRating.trim().takeIf { ratingKnown && it.isNotEmpty() }
    }

    private fun lookupCatalogRating(entry: VodDownloadEntity, state: MainUiState): String? {
        val itemId = entry.itemId.trim()
        val seriesId = entry.seriesId?.trim().orEmpty()
        return when (entry.sourceId) {
            "plex" -> {
                val plexItems = sequenceOf(
                    state.plex.detailItem?.let(::listOf).orEmpty().asSequence(),
                    state.plex.sectionItems.asSequence(),
                    state.plex.searchResults.asSequence(),
                    state.plex.hubs.asSequence().flatMap { it.items.asSequence() },
                    state.unifiedContinueWatching.asSequence().mapNotNull { it.plexItem },
                ).flatten()
                val match = plexItems.firstOrNull { it.ratingKey == itemId }
                    ?: plexItems.firstOrNull { seriesId.isNotEmpty() && it.ratingKey == seriesId }
                match?.contentRating
            }
            "jellyfin" -> {
                val jfItems = sequenceOf(
                    state.jellyfin.selectedDetailItem?.let(::listOf).orEmpty().asSequence(),
                    state.jellyfin.detailEpisodes.asSequence(),
                    state.jellyfin.resumeItems.asSequence(),
                    state.jellyfin.nextUpItems.asSequence(),
                    state.jellyfin.latestItems.asSequence(),
                    state.jellyfin.browseItems.asSequence(),
                    state.unifiedContinueWatching.asSequence().mapNotNull { it.jellyfinItem },
                ).flatten()
                val itemRating = jfItems.firstOrNull { it.id == itemId && it.officialRating.isNotBlank() }?.officialRating
                val seriesRating = if (itemRating.isNullOrBlank() && seriesId.isNotEmpty()) {
                    jfItems.firstOrNull { it.id == seriesId && it.officialRating.isNotBlank() }?.officialRating
                } else {
                    null
                }
                itemRating ?: seriesRating
            }
            else -> loadedIptvItem(entry, state.iptvVod.items)?.rating
        }
    }

    /** The loaded catalogue entry an IPTV download came from. Episode rows reference their parent series. */
    private fun loadedIptvItem(entry: VodDownloadEntity, catalog: List<VodCatalogItem>): VodCatalogItem? {
        val itemId = entry.itemId.trim()
        val (kind, catalogId) = when (entry.itemKind.lowercase()) {
            "iptv_movie", "movie" -> VodKind.MOVIE to itemId
            "iptv_episode", "episode" -> VodKind.SERIES to entry.seriesId?.trim().orEmpty()
            "iptv_series", "series" -> VodKind.SERIES to itemId
            else -> return null
        }
        if (catalogId.isEmpty()) return null
        val items = catalog.asSequence().filter { it.sourceId == entry.sourceId && it.kind == kind }
        return items.firstOrNull { it.id == catalogId } ?: items.firstOrNull { it.providerItemId == catalogId }
    }

    /**
     * Finished downloads saved without the adult flag that the loaded catalogue marks as adult. Empty while restricted,
     * because the catalogue has then already dropped those titles.
     */
    fun missingAdultFlag(state: MainUiState): List<VodDownloadEntity> {
        if (state.effectiveParentRules.restricted) return emptyList()
        val adult = state.iptvVod.items.filter { it.isAdult }
        if (adult.isEmpty()) return emptyList()
        return state.vodDownloads.filter {
            it.status == VodDownloadEntity.STATUS_COMPLETED && loadedIptvItem(it, adult) != null &&
                !OfflineDownloadMetadataCodec.decode(it.markersJson).isAdult
        }
    }
}
