package com.dialbird.app.vm

import com.dialbird.app.MainUiState
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter

/**
 * Shared mutation, parental, profile, and error-scrubbing policy checks across `core-vm` domain
 * controllers so security boundaries are enforced uniformly instead of ad-hoc per controller.
 */
object ControllerAccessPolicy {
    /** True when the session is behind the cold-start profile picker or restricted by parental/Kids rules. */
    fun isMutationBlocked(state: MainUiState): Boolean =
        state.isProfileSelectionRequired || state.isMutationRestricted

    /** True when local or server DVR scheduling/mutation is permitted in [state]. */
    fun allowsDvrMutation(state: MainUiState): Boolean =
        state.enabledModules.effectiveDvr && !isMutationBlocked(state)

    /**
     * Authoritative VOD/library category + content-rating check combining [ParentalGate.effectiveRules]
     * and [ProfileController.allowsVodCategory].
     */
    fun allowsVodCategoryAndRating(
        categoryName: String,
        contentRating: String?,
        state: MainUiState,
        effRules: ParentRules = state.effectiveParentRules,
        requireKnownRatingWhenCeilingSet: Boolean = false,
    ): Boolean {
        if (effRules.restricted && effRules.lockReplays) return false
        val cleanRating = contentRating?.trim().orEmpty()
        if (requireKnownRatingWhenCeilingSet && effRules.restricted &&
            !effRules.maxRating.isNullOrBlank() && cleanRating.isEmpty()
        ) {
            return false
        }
        if (!ParentalGate.allowsVodCategory(categoryName, effRules, contentRating = cleanRating.ifEmpty { null })) {
            return false
        }
        if (!ProfileController.allowsVodCategory(categoryName, state.activeProfile)) return false
        if (effRules.restricted && effRules.blockAdult && cleanRating.isNotEmpty() &&
            ParentalGate.isAdultCategory(cleanRating)
        ) {
            return false
        }
        return true
    }

    /** Scrubs URLs/credentials from an exception message before surfacing it in UI toasts or state. */
    fun scrubErrorMessage(
        throwable: Throwable,
        fallback: String,
        maxLength: Int = 160,
    ): String {
        val raw = throwable.message?.trim()?.takeIf { it.isNotEmpty() }
        val scrubbed = raw?.let { PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(it) }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(maxLength)
        return scrubbed ?: throwable::class.simpleName ?: fallback
    }
}
