package com.dialbird.app.recording

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OrderedRecordingPeersTest {
    @Test fun slotEditsSwapCompactAndRoundTripLegacyAndJson() {
        val prefs = ChannelPrefEntity("primary")
            .withBackupSlot(0, "a").withBackupSlot(1, "b").withBackupSlot(2, "c")
            .withBackupSlot(0, "c")
        assertEquals("c", prefs.backupChannelId)
        assertEquals(listOf("c", "b", "a"), prefs.effectiveBackupChannelIds())
        assertEquals(prefs, prefs.withBackupSlot(1, "primary"))
        assertEquals(prefs, prefs.withBackupSlot(3, "d"))
        val removed = prefs.withBackupSlot(0, null)
        assertEquals("b", removed.backupChannelId)
        assertEquals(listOf("b", "a"), removed.effectiveBackupChannelIds())
        assertTrue(removed.withPrimaryBackup(null).isDefault())
    }

    @Test fun recordingHonorsPinsSkipsForbiddenAndKeepsMirrorsTogether() = runBlocking {
        fun channel(id: String) = ChannelEntity(channelId = id, sourceId = id, title = id, streamRef = "xtream:live:1.ts")
        fun source(id: String) = PlaylistSourceEntity(
            id = id, name = id, sourceType = SourceType.XTREAM.name, classificationMode = "AUTO",
            enabled = id != "disabled",
        )
        val secrets = SourceSecrets(
            xtreamBaseUrl = "https://one.example.com", xtreamFallbackBaseUrls = listOf("https://two.example.com"),
        )
        val ids = listOf("primary", "a", "b", "c", "blocked", "disabled", "d", "e")
        val prefs = ChannelPrefEntity("primary").withBackupChain(listOf("c", "blocked", "a"))
        val peers = orderedRecordingPeers(
            primaryId = "primary",
            sources = ids.map(::source),
            pinnedIds = prefs.effectiveBackupChannelIds(),
            lookup = { channel(it) },
            canonical = listOf("disabled", "blocked", "a", "b", "d", "e").map(::channel),
            allows = { it.channelId != "blocked" },
        )
        assertEquals(listOf("c", "a", "b", "d"), peers.map { it.first.channelId })
        val targets = LiveCapture.buildOrderedDvrFailoverTargets(
            channel("primary"), source("primary"), secrets, peers, secretsForSource = { secrets },
        )
        assertEquals(listOf("primary1", "c0", "c1", "a0", "a1", "b0", "b1", "d0", "d1"),
            targets.map { it.channel.channelId + it.dnsIndex })
    }
}
