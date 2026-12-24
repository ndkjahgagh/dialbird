package com.dialbird.app.data.mapping

import com.dialbird.app.data.config.BackupGroupPrefEntry
import com.dialbird.app.data.config.BackupValidationError
import com.dialbird.app.data.config.BackupValidationException
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.DialbirdBackupPayload
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class Group3aGroupsAndPolicyTests {
    @Test
    fun a1_favoritesRemainVisibleWhenGroupIsHiddenWhileIndividuallyHiddenStayHidden() {
        val favInHiddenGroup = ChannelEntity(channelId = "fav1", sourceId = "s1", streamRef = "r1", title = "Fav", bucket = "Sports")
        val otherInHiddenGroup = ChannelEntity(channelId = "other1", sourceId = "s1", streamRef = "r2", title = "Other", bucket = "Sports")
        val hiddenIndividually = ChannelEntity(channelId = "ind1", sourceId = "s1", streamRef = "r3", title = "Ind", bucket = "Sports")
        val shownChannel = ChannelEntity(channelId = "news1", sourceId = "s1", streamRef = "r4", title = "News", bucket = "News")

        val (visible, buckets) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = listOf(favInHiddenGroup, otherInHiddenGroup, hiddenIndividually, shownChannel),
            hiddenGroups = setOf("Sports"),
            groupPrefs = emptyMap(),
            channelPrefs = mapOf("ind1" to ChannelPrefEntity(channelId = "ind1", hidden = true)),
            sourcePriorityById = mapOf("s1" to 0),
            favoriteChannelIds = setOf("fav1", "ind1"),
        )
        assertEquals(setOf("fav1", "news1"), visible.map { it.channelId }.toSet())
        assertEquals(listOf("News"), buckets)
    }

    @Test
    fun a1_foldedGroupKeysHideCasingVariants() {
        val ch = ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "r1", title = "Ch 1", bucket = "  US  Sports ")
        val (visible, buckets) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = listOf(ch),
            hiddenGroups = setOf("us sports"),
            groupPrefs = emptyMap(),
            channelPrefs = emptyMap(),
            sourcePriorityById = mapOf("s1" to 0),
        )
        assertTrue(visible.isEmpty())
        assertTrue(buckets.isEmpty())
    }

    @Test
    fun a1_sourcePriorityWinsStandbyPromotionWhenVisibleWinnerHidden() {
        val winner = ChannelEntity(channelId = "w", sourceId = "s0", streamRef = "r0", title = "ESPN", bucket = "Hidden", canonicalKey = "espn", visibility = "visible")
        val lowPrio = ChannelEntity(channelId = "p2", sourceId = "s2", streamRef = "r2", title = "ESPN", bucket = "Sports", canonicalKey = "espn", visibility = "standby", heightPx = 1080)
        val highPrio = ChannelEntity(channelId = "p1", sourceId = "s1", streamRef = "r1", title = "ESPN", bucket = "Sports", canonicalKey = "espn", visibility = "standby", heightPx = 720)

        val (visible, _) = CatalogSortPolicy.filterAndSortVisible(
            allEnabled = listOf(winner, lowPrio, highPrio),
            hiddenGroups = setOf("Hidden"),
            groupPrefs = emptyMap(),
            channelPrefs = emptyMap(),
            sourcePriorityById = mapOf("s0" to 0, "s1" to 1, "s2" to 10),
        )
        assertEquals(listOf("p1"), visible.map { it.channelId })
    }

    @Test
    fun p16_02_hiddenCausesEmptyIsFalseWhenNoEnabledChannelsExist() {
        val ch = ChannelEntity(channelId = "c1", sourceId = "s1", streamRef = "r1", title = "Ch 1", bucket = "Sports")
        assertFalse(CatalogSortPolicy.hiddenCausesEmpty(setOf("Sports"), emptyList()))
        assertFalse(CatalogSortPolicy.hiddenCausesEmpty(emptySet(), listOf(ch)))
        assertTrue(CatalogSortPolicy.hiddenCausesEmpty(setOf("Sports"), listOf(ch)))
    }

    @Test
    fun t3_03_backupRejectsGroupPrefsOverMaxLimit() {
        val tooMany = (0..ConfigBackupCodec.MAX_GROUP_PREFS).map {
            BackupGroupPrefEntry(groupKey = "g$it", hidden = true, sortOrder = it)
        }
        val payload = DialbirdBackupPayload(groupPrefs = tooMany)
        val raw = Json.encodeToString(DialbirdBackupPayload.serializer(), payload)
        val ex = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(raw, allowPlaintextCredentials = true)
        }
        assertEquals(BackupValidationError.TOO_LARGE, ex.code)
    }
}
