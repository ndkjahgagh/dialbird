package com.dialbird.app.ui.multiview

import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.MultiViewPresetEntity
import com.dialbird.app.data.db.UserProfileEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class MultiViewPresetVisibilityTest {

    private val channels = (1..4).map {
        ChannelEntity(channelId = "ch-$it", sourceId = "src-1", streamRef = "https://example.invalid/$it.ts", title = "Station $it")
    }
    private val complete = preset("complete", "ch-1", "ch-2")
    private val missing = preset("missing", "ch-1", "ch-2", "ch-3", "ch-gone")
    private val hidden = preset("hidden", "ch-1", "ch-4")
    private val unusable = preset("unusable", "ch-gone", "ch-also-gone")
    private val all = listOf(complete, missing, hidden, unusable)

    private fun preset(id: String, vararg channelIds: String) = MultiViewPresetEntity(
        id = id,
        name = id,
        layoutMode = "GRID_2X2",
        channelIdsJson = channelIds.joinToString(prefix = "[", postfix = "]") { "\"$it\"" },
        createdAtEpochMs = 0L,
    )

    private fun visible(isRestricted: Boolean, available: List<ChannelEntity> = channels) =
        filterVisibleMultiViewPresets(
            presets = all,
            isRestricted = isRestricted,
            activeProfile = UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Default"),
            effectiveParentRules = ParentRules(),
            allEnabledChannels = available,
            sources = emptyList(),
            channelPrefs = mapOf("ch-4" to ChannelPrefEntity(channelId = "ch-4", hidden = true)),
        )

    @Test
    fun unrestrictedSessionListsPresetsWithUnavailableChannels() {
        assertEquals(all, visible(isRestricted = false))
        assertEquals(all, visible(isRestricted = false, available = emptyList()))
    }

    @Test
    fun restrictedSessionListsOnlyFullyAllowedPresets() {
        assertEquals(listOf(complete), visible(isRestricted = true))
        assertEquals(emptyList<MultiViewPresetEntity>(), visible(isRestricted = true, available = emptyList()))
    }
}
