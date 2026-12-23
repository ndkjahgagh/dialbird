package com.dialbird.app.data.config

import com.dialbird.app.data.db.*
import com.dialbird.app.data.ingest.ChannelIdRemapper
import com.dialbird.app.data.ingest.SyncRepository
import com.dialbird.app.data.mapping.CountryChannelFilter
import com.dialbird.app.data.mapping.SmartChannelMapper
import com.dialbird.app.recording.Recording
import com.dialbird.app.recording.RecordingDetailCodes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProviderIntegrityTest {
    @Test fun sourceRemovalCancelsOnlyScheduledRowsOnThatSource() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val dao = db.recordingDao()
            val booked = Recording("booked", "one", "s", "News", "News", "news", "Morning", 10, 200)
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s", "Test", "XTREAM", "CURATED_PASSTHROUGH"))
            dao.insert(booked)
            dao.insert(booked.copy(id = "other", channelId = "two", sourceId = "other"))
            dao.insert(booked.copy(id = "active", startMs = 11, status = Recording.ACTIVE))
            dao.insert(booked.copy(id = "saved", startMs = 12, status = Recording.COMPLETE))
            val repo = SyncRepository(db, InMemorySecretStore())
            assertEquals(listOf("booked"), repo.deleteSource("s"))
            assertEquals(Recording.FAILED, dao.find("booked")?.status)
            assertEquals(RecordingDetailCodes.SOURCE_DISABLED, dao.find("booked")?.detailCode)
            assertEquals(Recording.ACTIVE, dao.find("active")?.status)
            assertEquals(Recording.COMPLETE, dao.find("saved")?.status)
            assertEquals(Recording.SCHEDULED, dao.find("other")?.status)
        } finally { db.close() }
    }

    @Test fun noMajorNumberOrReusedGuideIdAliasing() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.channelDao().insertBatch(listOf(ChannelEntity("old", "s", "ref", title = "News", tvgIdLower = "hdhr.9.2", channelNumber = 9)))
            db.favoriteDao().upsert(FavoriteChannelEntity("old"))
            suspend fun remap(guide: String, title: String? = null) =
                ChannelIdRemapper.computeRemapByTvgOrNumber(db, "s", setOf("new"), mapOf(guide to "new"),
                    dispatcharrTitles = title?.let { mapOf("new" to it) })
            assertTrue(remap("hdhr.9.1").isEmpty())
            assertTrue(remap("hdhr.9.2", "Weather").isEmpty())
            assertEquals(mapOf("old" to "new"), remap("hdhr.9.2", "NEWS"))
        } finally { db.close() }
    }

    @Test fun matchingRespectsCountryNetworkAndTeam() {
        fun channel(title: String) = ChannelEntity(title, "s", title, title = title, canonicalKey =
            SmartChannelMapper.canonicalChannelIdentity(title, title, "", "Live TV", "visible", "", "").first)
        val us = channel("US| Discovery")
        val uk = channel("UK| Discovery")
        assertNotEquals(us.canonicalKey, uk.canonicalKey)
        assertTrue(SmartChannelMapper.selectFailoverPeers(us, listOf(uk), emptyMap()).isEmpty())
        fun key(title: String) = SmartChannelMapper.normalizeCopyFallbackKey(title)
        assertNotEquals(key("US| ABC: Boston"), key("US| NBC: Boston"))
        assertNotEquals(key("NHL: Rangers"), key("MLB: Rangers"))
        assertEquals(key("US| VIP| ESPN 4K"), key("ESPN"))
        assertNull(CountryChannelFilter.detectFromGroup("NA| PPV & LIVE EVENTS"))
        assertNull(CountryChannelFilter.detectFromGroup("AR| Arabic"))
        assertEquals("AR", CountryChannelFilter.detectFromGroup("ARG| News"))
    }

    @Test fun accentedAdultCategoriesAreRecognized() {
        listOf("Érotique", "Eróticos", "E\u0301rotique").forEach { assertTrue(it, ParentalGate.isAdultCategory(it)) }
        assertFalse(ParentalGate.isAdultCategory("Deportes"))
    }

    @Test fun nearLimitEncryptedExportSurvivesBase64Expansion() {
        val password = "fixture-passphrase"
        val ids = List(9000) { "ch_$it" + "x".repeat(178) }
        val text = ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(emptyList(), InMemorySecretStore(), ids, emptyList(),
            myTeams = emptyList(), settings = BackupPlaybackSettings(), includeCredentials = true), password)
        assertTrue(text.contains("\"envelopeVersion\":8"))
        assertEquals(ids, ConfigBackupCodec.decodeJson(text, password).favoriteChannelIds)
    }

    @Test fun deleteSourceClearsChannelAndEpgStagingTables() = runBlocking {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            db.playlistSourceDao().upsert(PlaylistSourceEntity("s", "Target", "XTREAM", "CURATED_PASSTHROUGH"))
            db.playlistSourceDao().upsert(PlaylistSourceEntity("other", "Other", "XTREAM", "CURATED_PASSTHROUGH"))
            db.channelDao().insertStagingBatch(
                listOf(
                    ChannelEntity("ch1", "s", "ref1", title = "Ch1").toStaging("s__staging"),
                    ChannelEntity("ch2", "other", "ref2", title = "Ch2").toStaging("other__staging"),
                ),
            )
            val prog = EpgProgramEntity(sourceId = "s", tvgIdLower = "ch1", startEpochSec = 100, endEpochSec = 200, title = "Show")
            db.epgProgramDao().insertStagingBatch(
                listOf(
                    prog.toStaging("s__staging"),
                    prog.toStaging("s__staging_feed"),
                    prog.toStaging("other__staging"),
                    prog.toStaging("other__staging_feed"),
                ),
            )
            assertEquals(1, db.channelDao().countStagingForSource("s__staging"))
            assertEquals(1, db.epgProgramDao().countStagingForSource("s__staging"))
            assertEquals(1, db.epgProgramDao().countStagingForSource("s__staging_feed"))

            SyncRepository(db, InMemorySecretStore()).deleteSource("s")

            assertEquals(0, db.channelDao().countStagingForSource("s__staging"))
            assertEquals(0, db.epgProgramDao().countStagingForSource("s__staging"))
            assertEquals(0, db.epgProgramDao().countStagingForSource("s__staging_feed"))
            assertEquals(1, db.channelDao().countStagingForSource("other__staging"))
            assertEquals(1, db.epgProgramDao().countStagingForSource("other__staging"))
            assertEquals(1, db.epgProgramDao().countStagingForSource("other__staging_feed"))
        } finally { db.close() }
    }
}
