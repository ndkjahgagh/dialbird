package com.dialbird.app.ui

import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.i18n.shortTitleRes
import com.dialbird.app.i18n.titleRes
import com.dialbird.shared.ui.generated.resources.*
import org.jetbrains.compose.resources.StringResource

data class PhoneNavLayout(
    val bottomTabs: List<NavSection>,
    val moreSections: Set<NavSection>,
    val showMoreButton: Boolean,
)

/**
 * Pure module-gated navigation policy shared by [DialbirdRootApp] and JVM unit tests.
 */
object DialbirdNavPolicy {

    fun canShowVodLibrary(state: MainUiState): Boolean =
        state.showOnDemandTab && state.enabledModules.hasAnyVod

    fun usePlexLabelForVod(modules: EnabledAppModules): Boolean =
        modules.isPlexOnly || (modules.pinPlexRail && modules.plex && !modules.jellyfin && !modules.iptvVod)

    fun tvSectionsFor(state: MainUiState): List<NavSection> {
        val mods = state.enabledModules
        return buildList {
            if (mods.iptvLive || mods.hasAnyVod) {
                add(NavSection.HOME)
            }
            if (mods.iptvLive) {
                add(NavSection.TV_GUIDE)
            }
            if (mods.effectiveSports) {
                add(NavSection.SPORTS)
            }
            if (canShowVodLibrary(state)) {
                add(NavSection.VOD_LIBRARY)
            }
            if (mods.effectiveDvr) {
                add(NavSection.RECORDINGS)
            }
            if (mods.iptvLive && state.multiViewBudget.isMultiViewSupported) {
                add(NavSection.MULTI_VIEW)
            }
            add(NavSection.SETTINGS)
        }
    }

    fun handheldSectionsFor(state: MainUiState, reimagined: Boolean = false): List<NavSection> {
        val mods = state.enabledModules
        if (reimagined) {
            return buildList {
                addAll(tvSectionsFor(state).filterNot {
                    it == NavSection.SETTINGS || (it == NavSection.HOME && mods.isPlexOnly)
                })
                if (mods.iptvLive) {
                    add(NavSection.FAVORITES)
                    add(NavSection.ALL_CHANNELS)
                }
                add(NavSection.SETTINGS)
            }
        }
        return buildList {
            if (mods.iptvLive) {
                add(NavSection.TV_GUIDE)
            }
            if (mods.effectiveSports) {
                add(NavSection.SPORTS)
            }
            if (mods.iptvLive) {
                add(NavSection.FAVORITES)
                add(NavSection.ALL_CHANNELS)
            }
            if (mods.iptvLive && state.multiViewBudget.isMultiViewSupported) {
                add(NavSection.MULTI_VIEW)
            }
            if (mods.effectiveDvr) {
                add(NavSection.RECORDINGS)
            }
            if (canShowVodLibrary(state)) {
                add(NavSection.VOD_LIBRARY)
            }
            add(NavSection.SETTINGS)
        }
    }

    fun phoneBottomLayoutFor(
        handheldSections: List<NavSection>,
        showCastOption: Boolean,
        canSync: Boolean,
        iptvLive: Boolean,
    ): PhoneNavLayout {
        val primaryCandidates = handheldSections.filter { it != NavSection.SETTINGS }
        val needsUtilityOverflow = showCastOption || (iptvLive && canSync)
        if (primaryCandidates.size <= 3 && !needsUtilityOverflow) {
            return PhoneNavLayout(
                bottomTabs = handheldSections,
                moreSections = emptySet(),
                showMoreButton = false,
            )
        }
        val visibleTabs = primaryCandidates.take(4)
        val overflow = handheldSections.filterTo(LinkedHashSet()) { it !in visibleTabs }
        return PhoneNavLayout(
            bottomTabs = visibleTabs,
            moreSections = overflow,
            showMoreButton = true,
        )
    }

    fun rootSectionFor(
        state: MainUiState,
        tvSections: List<NavSection> = tvSectionsFor(state),
        handheldSections: List<NavSection> = handheldSectionsFor(state),
    ): NavSection {
        val mods = state.enabledModules
        return if (state.isTvDevice) {
            when {
                mods.isPlexOnly && NavSection.VOD_LIBRARY in tvSections -> NavSection.VOD_LIBRARY
                NavSection.HOME in tvSections -> NavSection.HOME
                else -> tvSections.firstOrNull() ?: NavSection.SETTINGS
            }
        } else {
            handheldSections.firstOrNull() ?: NavSection.SETTINGS
        }
    }

    fun headerTabSectionsFor(sections: List<NavSection>): List<NavSection> =
        sections.filter { it != NavSection.SETTINGS }

    fun tvRailLabelRes(section: NavSection, modules: EnabledAppModules): StringResource = when (section) {
        NavSection.TV_GUIDE -> Res.string.nav_guide_short
        NavSection.VOD_LIBRARY -> if (usePlexLabelForVod(modules)) Res.string.plex_label else Res.string.nav_movies_shows
        NavSection.SPORTS -> Res.string.nav_sports
        else -> section.titleRes()
    }

    fun navLabelRes(
        section: NavSection,
        modules: EnabledAppModules,
        compact: Boolean = false,
    ): StringResource = when {
        section == NavSection.VOD_LIBRARY && usePlexLabelForVod(modules) -> Res.string.plex_label
        compact -> section.shortTitleRes()
        else -> section.titleRes()
    }
}
