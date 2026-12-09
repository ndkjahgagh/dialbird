package com.dialbird.app.ui

import com.dialbird.app.MainUiState
import com.dialbird.app.NavSection
import com.dialbird.app.data.config.EnabledAppModules
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.i18n.ComposeResourceStrings
import com.dialbird.app.i18n.DialbirdLocales
import com.dialbird.app.i18n.DialbirdStringMappers
import com.dialbird.app.jellyfin.MediaSegmentType
import com.dialbird.app.player.MultiViewBudget
import com.dialbird.app.ui.settings.OpenSourceLicenses
import com.dialbird.app.ui.settings.OssComponent
import com.dialbird.app.ui.settings.OssLicense
import com.dialbird.shared.ui.generated.resources.Res
import com.dialbird.shared.ui.generated.resources.player_gesture_brightness
import com.dialbird.shared.ui.generated.resources.player_gesture_volume
import com.dialbird.shared.ui.generated.resources.player_segment_commercial
import com.dialbird.shared.ui.generated.resources.player_segment_credits
import com.dialbird.shared.ui.generated.resources.player_segment_intro
import com.dialbird.shared.ui.generated.resources.player_segment_preview
import com.dialbird.shared.ui.generated.resources.player_segment_recap
import com.dialbird.shared.ui.generated.resources.player_stats_buffer_line
import com.dialbird.shared.ui.generated.resources.player_stats_engine_line
import com.dialbird.shared.ui.generated.resources.player_stats_memory_heap
import com.dialbird.shared.ui.generated.resources.player_stats_memory_pss_heap
import com.dialbird.shared.ui.generated.resources.player_stats_play_method_direct_play
import com.dialbird.shared.ui.generated.resources.player_stats_play_method_direct_stream
import com.dialbird.shared.ui.generated.resources.player_stats_play_method_transcode
import com.dialbird.shared.ui.generated.resources.player_stats_plex_route_line
import com.dialbird.shared.ui.generated.resources.player_stats_sub_media3_text
import com.dialbird.shared.ui.generated.resources.player_stats_sub_pgs_merge_hdr_dim
import com.dialbird.shared.ui.generated.resources.player_stats_subtitles_prefix
import com.dialbird.shared.ui.generated.resources.plex_route_offline
import com.dialbird.shared.ui.generated.resources.plex_route_tailscale
import com.dialbird.shared.ui.generated.resources.settings_licenses_gpl_ref
import com.dialbird.shared.ui.generated.resources.sports_standings_col_gb
import com.dialbird.shared.ui.generated.resources.sports_standings_col_pct
import com.dialbird.shared.ui.generated.resources.sports_standings_col_team
import com.dialbird.shared.ui.generated.resources.sports_standings_col_wl
import com.dialbird.shared.ui.generated.resources.watchlist_kind_movie
import com.dialbird.shared.ui.generated.resources.watchlist_kind_plex_movie
import com.dialbird.shared.ui.generated.resources.watchlist_kind_plex_show
import com.dialbird.shared.ui.generated.resources.watchlist_kind_series
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V340RemediationSharedUiTest {

    @Test
    fun sevenLanguageUnificationCoversGestureHudSegmentsWatchlistAndStandingsColumns() = runBlocking {
        val supportedTags = DialbirdLocales.SUPPORTED.map { it.tag }
        assertEquals(7, supportedTags.size)
        assertEquals(
            setOf("en", "es", "fr", "pt-BR", "zh-CN", "hi", "ar"),
            supportedTags.toSet(),
        )

        val segmentResources = listOf(
            Res.string.player_segment_intro,
            Res.string.player_segment_credits,
            Res.string.player_segment_recap,
            Res.string.player_segment_preview,
            Res.string.player_segment_commercial,
        )
        val watchlistResources = listOf(
            Res.string.watchlist_kind_movie,
            Res.string.watchlist_kind_series,
            Res.string.watchlist_kind_plex_movie,
            Res.string.watchlist_kind_plex_show,
        )
        val standingsColumnResources = listOf(
            Res.string.sports_standings_col_team,
            Res.string.sports_standings_col_wl,
            Res.string.sports_standings_col_pct,
            Res.string.sports_standings_col_gb,
        )

        for (tag in supportedTags) {
            val env = ComposeResourceStrings.environmentForTag(tag)
            val brightness = getString(env, Res.string.player_gesture_brightness, 65)
            val volume = getString(env, Res.string.player_gesture_volume, 80)
            assertTrue("Brightness HUD missing 65% in $tag: $brightness", brightness.contains("65%"))
            assertFalse("Brightness HUD contains literal %% in $tag: $brightness", brightness.contains("%%"))
            assertTrue("Volume HUD missing 80% in $tag: $volume", volume.contains("80%"))
            assertFalse("Volume HUD contains literal %% in $tag: $volume", volume.contains("%%"))

            for (res in segmentResources + watchlistResources + standingsColumnResources) {
                val resolved = getString(env, res)
                assertFalse("Blank string ${res.key} in $tag", resolved.isBlank())
                assertFalse("Literal %% in ${res.key} ($tag): $resolved", resolved.contains("%%"))
            }
        }
    }

    @Test
    fun openSourceLicensesSplitsSharedAndroidAndDesktopAssetsCleanly() {
        assertTrue(OssLicense.ISC in OssLicense.entries)
        assertTrue(OssLicense.GPL_2_CPE in OssLicense.entries)

        assertTrue(OpenSourceLicenses.sharedComponents.none { it.license == OssLicense.LGPL_3 })
        assertTrue(OpenSourceLicenses.sharedComponents.none { it.license == OssLicense.GPL_2_CPE })
        assertTrue(OpenSourceLicenses.androidComponents.any { it.license == OssLicense.LGPL_3 })
        assertTrue(OpenSourceLicenses.androidComponents.any { it.license == OssLicense.LGPL_2_1 })
        assertTrue(OpenSourceLicenses.androidComponents.any { it.license == OssLicense.ISC })

        // Desktop supplies its own extraComponents (e.g., Skiko/JavaCPP/JBR) and excludes Android LGPL-3.0.
        val desktopExtras = listOf(
            OssComponent("OpenJDK / JetBrains Runtime", OssLicense.GPL_2_CPE),
            OssComponent("Skiko (Compose Multiplatform Desktop)", OssLicense.APACHE_2),
        )
        val desktopComponents = OpenSourceLicenses.activeComponents(desktopExtras)
        assertTrue(desktopComponents.none { it.license == OssLicense.LGPL_3 })
        assertTrue(desktopComponents.any { it.license == OssLicense.GPL_2_CPE })

        val desktopAssets = OpenSourceLicenses.textAssetsFor(desktopComponents, includeLgpl3GplReference = false)
        assertFalse(OssLicense.LGPL_3.assetPath in desktopAssets)
        assertFalse(OpenSourceLicenses.LGPL_3_GPL_REF_ASSET in desktopAssets)
        assertEquals(OpenSourceLicenses.NOTICES_ASSET, desktopAssets.last())

        // Android includes LGPL-3.0 + LGPL-3.0-GPL-reference and keeps THIRD-PARTY-NOTICES last.
        val androidComponents = OpenSourceLicenses.activeComponents(emptyList())
        assertEquals(OpenSourceLicenses.components, androidComponents)
        val androidAssets = OpenSourceLicenses.textAssets()
        assertTrue(OssLicense.LGPL_3.assetPath in androidAssets)
        assertTrue(OpenSourceLicenses.LGPL_3_GPL_REF_ASSET in androidAssets)
        assertEquals(OpenSourceLicenses.NOTICES_ASSET, androidAssets.last())

        // Verify Android & Desktop license asset directories on disk (zero GPL-3.0.txt).
        val androidAssetsDir = findRepoFile("android/app/src/main/assets/licenses", "app/src/main/assets/licenses")
        assertNotNull("Could not locate android/app/src/main/assets/licenses", androidAssetsDir)
        for (rel in androidAssets) {
            val fileName = rel.removePrefix("licenses/")
            assertTrue("Missing Android license asset $fileName", File(androidAssetsDir, fileName).isFile)
        }
        assertFalse("GPL-3.0.txt must not ship in Android assets", File(androidAssetsDir, "GPL-3.0.txt").exists())

        val desktopResourcesDir = findRepoFile(
            "android/app-desktop/src/main/resources/licenses",
            "app-desktop/src/main/resources/licenses",
        )
        assertNotNull("Could not locate android/app-desktop/src/main/resources/licenses", desktopResourcesDir)
        for (rel in desktopAssets) {
            val fileName = rel.removePrefix("licenses/")
            assertTrue("Missing Desktop license asset $fileName", File(desktopResourcesDir, fileName).isFile)
        }
        assertFalse("GPL-3.0.txt must not ship in Desktop resources", File(desktopResourcesDir, "GPL-3.0.txt").exists())
    }

    @Test
    fun composeStabilityConfListsRequiredKmpEntitiesAndStateModels() {
        val stabilityFile = findRepoFile("android/app/compose_stability.conf", "app/compose_stability.conf")
        assertNotNull("Could not locate android/app/compose_stability.conf", stabilityFile)
        val lines = stabilityFile!!.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }.toSet()

        val requiredFqns = listOf(
            "com.dialbird.app.data.db.ChannelEntity",
            "com.dialbird.app.data.db.EpgProgramEntity",
            "com.dialbird.app.data.db.PlaylistSourceEntity",
            "com.dialbird.app.data.db.UserProfileEntity",
            "com.dialbird.app.recording.Recording",
            "com.dialbird.app.plex.PlexMediaItem",
            "com.dialbird.app.jellyfin.JellyfinItem",
            "com.dialbird.app.sports.GameEventItem",
            "com.dialbird.app.data.config.EnabledAppModules",
            "com.dialbird.app.data.config.ParentRules",
            "com.dialbird.app.player.api.PlayerSlotState",
            "com.dialbird.app.player.api.SlotPlaybackConfig",
            "com.dialbird.app.MainUiState",
            "com.dialbird.app.DialbirdStore",
            "com.dialbird.app.vod.IntroDbSegment",
        )
        for (fqn in requiredFqns) {
            assertTrue("Missing $fqn from compose_stability.conf", fqn in lines)
        }
    }

    @Test
    fun navPolicyAndProfilePickerKidsPinHelpersEnforceParentalAndModuleGates() {
        val baseModules = EnabledAppModules(
            iptvLive = true,
            sportsHub = true,
            dvrRecordings = true,
            iptvVod = true,
            plex = true,
            jellyfin = true,
        )
        val unlockedTv = MainUiState(
            isTvDevice = true,
            modulesConfigured = true,
            enabledModules = baseModules,
            parent = ParentRules(enabled = true, unlocked = true, lockReplays = true),
            multiViewBudget = MultiViewBudget(2, 4, 2, true, emptyList()),
        )
        assertTrue(DialbirdNavPolicy.canShowVodLibrary(unlockedTv))
        assertTrue(NavSection.VOD_LIBRARY in DialbirdNavPolicy.tvSectionsFor(unlockedTv))

        val lockedTv = unlockedTv.copy(parent = ParentRules(enabled = true, unlocked = false, lockReplays = true))
        assertFalse(DialbirdNavPolicy.canShowVodLibrary(lockedTv))
        assertFalse(NavSection.VOD_LIBRARY in DialbirdNavPolicy.tvSectionsFor(lockedTv))
        assertFalse(NavSection.VOD_LIBRARY in DialbirdNavPolicy.handheldSectionsFor(lockedTv.copy(isTvDevice = false)))

        // ProfilePickerDialog Kids-PIN exit gate helpers
        val adultWithPin = UserProfileEntity(
            id = UserProfileEntity.DEFAULT_ID,
            name = "Parent",
            isKidsProfile = false,
            pinHash = "hash-1234",
        )
        val adultNoPin = UserProfileEntity(
            id = UserProfileEntity.DEFAULT_ID,
            name = "Parent",
            isKidsProfile = false,
            pinHash = "",
        )
        val kidsProfile = UserProfileEntity(
            id = "kids-1",
            name = "Kids",
            isKidsProfile = true,
            pinHash = "",
        )

        // Switching to self never requires PIN.
        assertFalse(
            requiresPinForProfileSwitch(
                state = MainUiState(activeProfile = kidsProfile, profiles = listOf(adultWithPin, kidsProfile)),
                target = kidsProfile,
            ),
        )
        // Exiting Kids -> Adult without target PIN still requires PIN when admin has pinHash or parental enabled.
        assertTrue(
            requiresPinForProfileSwitch(
                state = MainUiState(
                    activeProfile = kidsProfile,
                    profiles = listOf(adultWithPin, kidsProfile),
                    parent = ParentRules(enabled = false),
                ),
                target = adultNoPin,
            ),
        )
        assertTrue(
            requiresPinForProfileSwitch(
                state = MainUiState(
                    activeProfile = kidsProfile,
                    profiles = listOf(adultNoPin, kidsProfile),
                    parent = ParentRules(enabled = true),
                ),
                target = adultNoPin,
            ),
        )
        assertFalse(
            requiresPinForProfileSwitch(
                state = MainUiState(
                    activeProfile = kidsProfile,
                    profiles = listOf(adultNoPin, kidsProfile),
                    parent = ParentRules(enabled = false),
                ),
                target = adultNoPin,
            ),
        )
        // Kids settings unlock helper checks active Kids profile + parental/admin PIN state.
        assertFalse(
            requiresPinForKidsUnlock(
                MainUiState(activeProfile = adultWithPin, profiles = listOf(adultWithPin, kidsProfile), parent = ParentRules(enabled = true)),
            ),
        )
        assertTrue(
            requiresPinForKidsUnlock(
                MainUiState(activeProfile = kidsProfile, profiles = listOf(adultWithPin, kidsProfile), parent = ParentRules(enabled = false)),
            ),
        )
        assertFalse(
            requiresPinForKidsUnlock(
                MainUiState(activeProfile = kidsProfile, profiles = listOf(adultNoPin, kidsProfile), parent = ParentRules(enabled = false)),
            ),
        )
    }

    @Test
    fun dialbirdStringMappersCoverAllSegmentTypesWatchlistKindsAndEspnStatusTokens() {
        for (segType in MediaSegmentType.entries) {
            assertNotNull(DialbirdStringMappers.mediaSegmentTypeRes(segType))
        }
        assertEquals(Res.string.watchlist_kind_movie, DialbirdStringMappers.watchlistKindLabelRes("jellyfin_movie"))
        assertEquals(Res.string.watchlist_kind_series, DialbirdStringMappers.watchlistKindLabelRes("iptv_series"))
        assertEquals(Res.string.watchlist_kind_plex_movie, DialbirdStringMappers.watchlistKindLabelRes("plex_movie"))
        assertEquals(Res.string.watchlist_kind_plex_show, DialbirdStringMappers.watchlistKindLabelRes("plex_episode"))
        assertNull(DialbirdStringMappers.watchlistKindLabelRes("unknown_kind"))

        val translated = DialbirdStringMappers.translateEspnStatusTokens(
            raw = "End of Q3 • Final/2OT",
            halftimeLabel = "Mi-temps",
            endOfLabel = "Fin de",
            finalLabel = "Final",
            otLabel = "PR",
            delayedLabel = "Retardé",
            topLabel = "Haut",
            botLabel = "Bas",
            midLabel = "Milieu",
            quarterPrefix = "Q",
        )
        assertEquals("Fin de Q3 · Final/2PR", translated)
    }

    @Test
    fun playerStatsAndLicensesStringsResolveCleanlyAcrossAllSevenLocalesWithoutDoublePercent() = runBlocking {
        val supportedTags = DialbirdLocales.SUPPORTED.map { it.tag }
        assertEquals(7, supportedTags.size)

        val plainKeys = listOf(
            Res.string.player_stats_play_method_direct_play,
            Res.string.player_stats_play_method_direct_stream,
            Res.string.player_stats_play_method_transcode,
            Res.string.plex_route_offline,
            Res.string.plex_route_tailscale,
            Res.string.player_stats_sub_media3_text,
            Res.string.settings_licenses_gpl_ref,
        )

        for (tag in supportedTags) {
            val env = ComposeResourceStrings.environmentForTag(tag)
            for (res in plainKeys) {
                val resolved = getString(env, res)
                assertFalse("Blank string ${res.key} in $tag", resolved.isBlank())
                assertFalse("Literal %% in ${res.key} ($tag): $resolved", resolved.contains("%%"))
            }

            val tailscale = getString(env, Res.string.plex_route_tailscale)
            assertTrue("Proper noun Tailscale missing in $tag: $tailscale", tailscale.contains("Tailscale"))

            val media3Text = getString(env, Res.string.player_stats_sub_media3_text)
            assertTrue("Proper noun Media3 missing in $tag: $media3Text", media3Text.contains("Media3"))

            val engineLine = getString(env, Res.string.player_stats_engine_line, "libmpv · hwdec")
            assertTrue("Engine line missing arg in $tag: $engineLine", engineLine.contains("libmpv · hwdec"))
            assertFalse("Engine line contains %% in $tag: $engineLine", engineLine.contains("%%"))

            val plexRouteLine = getString(env, Res.string.player_stats_plex_route_line, "Direct Play", "Tailscale")
            assertTrue("Plex route line missing Plex in $tag: $plexRouteLine", plexRouteLine.contains("Plex"))
            assertTrue("Plex route line missing args in $tag: $plexRouteLine", plexRouteLine.contains("Direct Play") && plexRouteLine.contains("Tailscale"))
            assertFalse("Plex route line contains %% in $tag: $plexRouteLine", plexRouteLine.contains("%%"))

            val subLine = getString(env, Res.string.player_stats_subtitles_prefix, "libass")
            assertTrue("Subtitles line missing arg in $tag: $subLine", subLine.contains("libass"))
            assertFalse("Subtitles line contains %% in $tag: $subLine", subLine.contains("%%"))

            val pgsDim = getString(env, Res.string.player_stats_sub_pgs_merge_hdr_dim, 70)
            assertTrue("PGS HDR dim missing PGS/HDR/70% in $tag: $pgsDim", pgsDim.contains("PGS") && pgsDim.contains("HDR") && pgsDim.contains("70%"))
            assertFalse("PGS HDR dim contains %% in $tag: $pgsDim", pgsDim.contains("%%"))

            val bufLive = getString(env, Res.string.player_stats_buffer_line, "3.2s", 0, "", " · PSS 128MB · Heap 42MB")
            assertFalse("Live buffer line must not contain empty '·  ·' in $tag: $bufLive", bufLive.contains("·  ·"))
            assertFalse("Live buffer line contains %% in $tag: $bufLive", bufLive.contains("%%"))

            val pssHeap = getString(env, Res.string.player_stats_memory_pss_heap, 128, 42)
            assertTrue("PSS/Heap missing numbers in $tag: $pssHeap", pssHeap.contains("128") && pssHeap.contains("42"))
            assertFalse("PSS/Heap contains %% in $tag: $pssHeap", pssHeap.contains("%%"))

            val heapOnly = getString(env, Res.string.player_stats_memory_heap, 42)
            assertTrue("Heap-only missing 42 in $tag: $heapOnly", heapOnly.contains("42"))
            assertFalse("Heap-only contains %% in $tag: $heapOnly", heapOnly.contains("%%"))
        }
    }

    private fun findRepoFile(vararg candidates: String): File? {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val roots = generateSequence(cwd) { it.parentFile }.take(5).toList()
        for (root in roots) {
            for (rel in candidates) {
                val direct = File(root, rel)
                if (direct.exists()) return direct
                val withDialbird = File(root, "dialbird/$rel")
                if (withDialbird.exists()) return withDialbird
            }
        }
        return null
    }
}
