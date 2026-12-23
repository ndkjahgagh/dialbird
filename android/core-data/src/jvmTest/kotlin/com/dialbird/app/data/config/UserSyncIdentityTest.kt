package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.FavoriteChannelEntity
import com.dialbird.app.data.db.PlaybackProgressEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.data.mapping.SmartChannelMapper
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class UserSyncIdentityTest {
    private class Device(val id: String) {
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        val prefs = InMemoryPreferencesStore()
        val secrets = InMemorySecretStore()
        val repo = UserSyncRepository(db, prefs, secrets)
        fun channel(n: Int) = SmartChannelMapper.makeDeterministicChannelId(id, "xtream:live:$n.ts")
        suspend fun setup(account: String = "fixture_user", duplicate: Boolean = false) {
            val url = if (id == "a") "https://TEST.invalid:443/" else "https://test.invalid"
            val auth = SourceSecrets(xtreamBaseUrl = url, xtreamUsername = account, xtreamPassword = "fixture_password")
            val row = PlaylistSourceEntity(id, id, "XTREAM", "CURATED_PASSTHROUGH")
            db.playlistSourceDao().upsert(row)
            secrets.setSecrets(id, auth)
            if (duplicate) {
                db.playlistSourceDao().upsert(row.copy(id = "other"))
                secrets.setSecrets("other", auth)
            }
            db.channelDao().insertBatch((1..3).map {
                val ext = if (id == "a") "ts" else "m3u8"
                ChannelEntity(channel(it), id, "xtream:live:$it.$ext", title = "Identical title")
            })
        }
        suspend fun send(): UserSyncPayload {
            db.favoriteDao().upsert(FavoriteChannelEntity(channel(1), addedEpochSec = 1))
            db.channelPrefDao().upsert(ChannelPrefEntity(channel(1), customTitle = "Mine",
                backupChannelId = channel(2), backupChannelIdsJson = """["${channel(2)}","${channel(3)}"]"""))
            for ((kind, key) in listOf("catchup" to "${channel(1)}:1001", "iptv_vod" to "xc_vod:$id:201")) {
                db.playbackProgressDao().upsert(PlaybackProgressEntity("$kind:$key", kind, key, "News",
                    if (kind == "catchup") channel(1) else null, 40_000, 200_000, 2000))
            }
            return repo.exportLocalPayload(id, 3000)
        }
        suspend fun receive(payload: UserSyncPayload) {
            val snapshot = repo.exportLocalPayload(id, 4000)
            repo.applyMergedPayload(UserSyncRepository.mergeSyncPayloads(snapshot, payload), snapshot, 4000)
        }
    }

    @Test fun independentInstallsTranslatePreferencesProgressAndTombstones() = runBlocking {
        val a = Device("a")
        val b = Device("b")
        try {
            a.setup()
            b.setup()
            val json = UserSyncRepository.syncPayloadJson
            val wire = json.encodeToString(a.send())
            assertFalse(wire.contains("test.invalid", ignoreCase = true))
            assertFalse(wire.contains("fixture_"))
            assertFalse(wire.contains("xtream:live"))
            b.receive(json.decodeFromString<UserSyncPayload>(wire))
            assertEquals(b.channel(1), b.db.favoriteDao().getAll().single().channelId)
            assertEquals(listOf(b.channel(2), b.channel(3)),
                b.db.channelPrefDao().getById(b.channel(1))?.effectiveBackupChannelIds())
            assertEquals(setOf("catchup:${b.channel(1)}:1001", "iptv_vod:xc_vod:b:201"),
                b.db.playbackProgressDao().getAll().map { it.itemKey }.toSet())
            val back = b.repo.exportLocalPayload("b", 5000)
            val deleted = back.copy(favorites = back.favorites.map { it.copy(deleted = true, updatedAtEpochMs = 4900) })
            a.receive(deleted)
            assertTrue(a.db.favoriteDao().getAll().isEmpty())
        } finally {
            a.db.close()
            b.db.close()
        }
    }

    @Test fun removingSourcePreventsStaleProgressImportAndLeavesUnrelatedRows() = runBlocking {
        val device = Device("a")
        try {
            device.setup()
            val previous = device.send()
            val dao = device.db.playbackProgressDao()
            val other = "xc_vod:ab:201"
            dao.upsert(PlaybackProgressEntity("iptv_vod:$other", "iptv_vod", other, "News",
                null, 40_000, 200_000, 2000))
            com.dialbird.app.data.ingest.SyncRepository(device.db, device.secrets)
                .deleteSource("a", device.repo::recordSourceProgressRemoved)
            assertEquals(listOf(other), dao.getAll().map { it.itemId })
            val local = device.repo.exportLocalPayload("a", 5000)
            assertEquals(2, local.watchProgress.count { it.deleted })
            val merged = UserSyncRepository.mergeSyncPayloads(local, previous)
            assertEquals(listOf(other), merged.watchProgress.filterNot { it.deleted }.map { it.itemId })
            val expired = UserSyncRepository.mergeSyncPayloads(
                previous.copy(exportedAtEpochMs = 40L * 86_400_000L, watchProgress = emptyList()), previous,
            )
            assertTrue(expired.watchProgress.none { !it.deleted })
        } finally {
            device.db.close()
        }
    }

    @Test fun sameTitlesOnDifferentOrAmbiguousAccountsAreNeverAssigned() = runBlocking {
        val a = Device("a")
        try {
            a.setup()
            val wire = a.send()
            for (duplicate in listOf(false, true)) {
                val b = Device("b")
                try {
                    b.setup(if (duplicate) "fixture_user" else "other_account", duplicate)
                    b.receive(wire)
                    assertTrue(b.db.favoriteDao().getAll().isEmpty())
                    assertTrue(b.db.channelPrefDao().getAll().isEmpty())
                    assertTrue(b.db.playbackProgressDao().getAll().isEmpty())
                } finally {
                    b.db.close()
                }
            }
        } finally {
            a.db.close()
        }
    }

    @Test fun followedProgrammesAndVodWatchlistTranslateAndM3uVodIsSafelyExcluded() = runBlocking {
        val a = Device("a")
        val b = Device("b")
        try {
            a.setup()
            b.setup()
            // Add matching Stalker + M3U sources with different sourceIds, plus an extra source only on 'a'
            val stIdA = "st_a"
            val stIdB = "st_b"
            val m3uIdA = "m3u_a"
            val m3uIdB = "m3u_b"
            val extraIdA = "extra_a"
            val extraChA = SmartChannelMapper.makeDeterministicChannelId(extraIdA, "xtream:live:99.ts")
            a.db.playlistSourceDao().upsert(PlaylistSourceEntity(stIdA, "Stalker", SourceType.STALKER.name, "CURATED_PASSTHROUGH"))
            a.secrets.setSecrets(stIdA, SourceSecrets(portalUrl = "https://PORTAL.invalid/c/", portalMac = "00:1a:79:aa:bb:cc"))
            b.db.playlistSourceDao().upsert(PlaylistSourceEntity(stIdB, "Stalker", SourceType.STALKER.name, "CURATED_PASSTHROUGH"))
            b.secrets.setSecrets(stIdB, SourceSecrets(portalUrl = "https://portal.invalid/c", portalMac = "00:1A:79:AA:BB:CC"))

            a.db.playlistSourceDao().upsert(PlaylistSourceEntity(m3uIdA, "M3U", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
            a.secrets.setSecrets(m3uIdA, SourceSecrets(playlistUrl = "https://m3u.invalid/list.m3u"))
            b.db.playlistSourceDao().upsert(PlaylistSourceEntity(m3uIdB, "M3U", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
            b.secrets.setSecrets(m3uIdB, SourceSecrets(playlistUrl = "https://m3u.invalid/list.m3u"))

            a.db.playlistSourceDao().upsert(PlaylistSourceEntity(extraIdA, "Extra", SourceType.XTREAM.name, "CURATED_PASSTHROUGH"))
            a.secrets.setSecrets(extraIdA, SourceSecrets(xtreamBaseUrl = "https://extra.invalid", xtreamUsername = "u2", xtreamPassword = "p2"))
            a.db.channelDao().insertBatch(listOf(ChannelEntity(extraChA, extraIdA, "xtream:live:99.ts", title = "Extra Ch")))

            // Shared-sourceId M3U source (e.g. restored backup with identical sourceId on both installs)
            val sameM3u = "shared_m3u"
            a.db.playlistSourceDao().upsert(PlaylistSourceEntity(sameM3u, "Shared M3U", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
            a.secrets.setSecrets(sameM3u, SourceSecrets(playlistUrl = "https://shared-m3u.invalid/list.m3u"))
            b.db.playlistSourceDao().upsert(PlaylistSourceEntity(sameM3u, "Shared M3U", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
            b.secrets.setSecrets(sameM3u, SourceSecrets(playlistUrl = "https://shared-m3u.invalid/list.m3u"))

            UxPreferencesStore.replaceFollowedProgrammesAll(
                a.prefs,
                listOf(
                    FollowedProgrammeRule(id = "r-ch", titleQuery = "Evening News", channelId = a.channel(1), createdAtEpochMs = 1000, updatedAtEpochMs = 2000),
                    FollowedProgrammeRule(id = "r-global", titleQuery = "World Cup", channelId = null, createdAtEpochMs = 1000, updatedAtEpochMs = 2000),
                    FollowedProgrammeRule(id = "r-missing", titleQuery = "Missing Ch Show", channelId = extraChA, createdAtEpochMs = 1000, updatedAtEpochMs = 2000),
                ),
            )
            UxPreferencesStore.replaceVodWatchlistAll(
                a.prefs,
                listOf(
                    VodWatchlistItem(itemKey = "iptv_movie:a:xc_vod:a:201", itemKind = "movie", itemId = "xc_vod:a:201", sourceId = "a", title = "XC Movie", addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                    VodWatchlistItem(itemKey = "iptv_series:$stIdA:st_vod:$stIdA:301", itemKind = "iptv_series", itemId = "st_vod:$stIdA:301", sourceId = stIdA, title = "Stalker Series", addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                    VodWatchlistItem(itemKey = "iptv_movie:$m3uIdA:m3u_vod_0123456789abcdef", itemKind = "movie", itemId = "m3u_vod_0123456789abcdef", sourceId = m3uIdA, title = "M3U Cross-Install Movie", addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                    VodWatchlistItem(itemKey = "iptv_series:$m3uIdA:m3u_ser_fedcba9876543210", itemKind = "series", itemId = "m3u_ser_fedcba9876543210", sourceId = m3uIdA, title = "M3U Cross-Install Series", addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                    VodWatchlistItem(itemKey = "iptv_movie:$sameM3u:m3u_vod_aaaaaaaaaaaaaaaa", itemKind = "movie", itemId = "m3u_vod_aaaaaaaaaaaaaaaa", sourceId = sameM3u, title = "M3U Same-Id Movie", addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                ),
            )

            val exported = a.repo.exportLocalPayload("a", 3000)
            // align() must NOT rewrite sourceId on m3u_vod_*/m3u_ser_* items to m3u_b; instead it pins m3u_a + its digest
            val snapshotB = b.repo.exportLocalPayload("b", 4000)
            val merged = UserSyncRepository.mergeSyncPayloads(snapshotB, exported)
            assertTrue(merged.vodWatchlist.single { it.itemId == "m3u_vod_0123456789abcdef" }.sourceId.startsWith("${m3uIdA}~sync_"))
            assertTrue(merged.vodWatchlist.single { it.itemId == "m3u_ser_fedcba9876543210" }.sourceId.startsWith("${m3uIdA}~sync_"))

            b.repo.applyMergedPayload(merged, snapshotB, 4000)

            val followedB = UxPreferencesStore.readFollowedProgrammes(b.prefs).associateBy { it.id }
            assertEquals(setOf("r-ch", "r-global"), followedB.keys)
            assertEquals(b.channel(1), followedB.getValue("r-ch").channelId)
            assertNull(followedB.getValue("r-global").channelId)

            val watchlistB = UxPreferencesStore.readVodWatchlist(b.prefs).associateBy { it.title }
            assertEquals(setOf("XC Movie", "Stalker Series", "M3U Same-Id Movie"), watchlistB.keys)
            assertEquals("b", watchlistB.getValue("XC Movie").sourceId)
            assertEquals("xc_vod:b:201", watchlistB.getValue("XC Movie").itemId)
            assertEquals("iptv_movie:b:xc_vod:b:201", watchlistB.getValue("XC Movie").itemKey)
            assertEquals(stIdB, watchlistB.getValue("Stalker Series").sourceId)
            assertEquals("st_vod:$stIdB:301", watchlistB.getValue("Stalker Series").itemId)
            assertEquals("iptv_series:$stIdB:st_vod:$stIdB:301", watchlistB.getValue("Stalker Series").itemKey)
            assertEquals(sameM3u, watchlistB.getValue("M3U Same-Id Movie").sourceId)

            // Syncing merged back to 'a' restores 'a's pinned M3U VOD items under m3u_a
            a.repo.applyMergedPayload(merged, exported, 4500)
            val watchlistA = UxPreferencesStore.readVodWatchlist(a.prefs).associateBy { it.title }
            assertEquals(m3uIdA, watchlistA.getValue("M3U Cross-Install Movie").sourceId)
            assertEquals(m3uIdA, watchlistA.getValue("M3U Cross-Install Series").sourceId)
        } finally {
            a.db.close()
            b.db.close()
        }
    }

    @Test fun nonXtreamSourcesM3uStalkerDispatcharrAndHdhomerunTranslateAcrossInstalls() = runBlocking {
        val a = Device("a")
        val b = Device("b")
        try {
            suspend fun seed(dev: Device, suffix: String) {
                val m3uId = "m3u_$suffix"
                val stId = "st_$suffix"
                val dspId = "dsp_$suffix"
                val hdhrId = "hdhr_$suffix"
                dev.db.playlistSourceDao().upsert(PlaylistSourceEntity(m3uId, "M3U", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
                dev.db.playlistSourceDao().upsert(PlaylistSourceEntity(stId, "Stalker", SourceType.STALKER.name, "CURATED_PASSTHROUGH"))
                dev.db.playlistSourceDao().upsert(PlaylistSourceEntity(dspId, "Dispatcharr", SourceType.DISPATCHARR.name, "CURATED_PASSTHROUGH"))
                dev.db.playlistSourceDao().upsert(PlaylistSourceEntity(hdhrId, "HDHR", SourceType.HDHOMERUN.name, "CURATED_PASSTHROUGH"))

                dev.secrets.setSecrets(m3uId, SourceSecrets(playlistUrl = "https://m3u.invalid/list.m3u"))
                dev.secrets.setSecrets(
                    stId,
                    SourceSecrets(
                        portalUrl = if (suffix == "a") "https://PORTAL.invalid/c/" else "https://portal.invalid/c",
                        portalMac = if (suffix == "a") "00:1a:79:11:22:33" else "00:1A:79:11:22:33",
                    ),
                )
                dev.secrets.setSecrets(
                    dspId,
                    SourceSecrets(
                        dispatcharrUrl = if (suffix == "a") "http://DSP.invalid:9191/" else "http://dsp.invalid:9191",
                        dispatcharrProfile = "main",
                    ),
                )
                dev.secrets.setSecrets(hdhrId, SourceSecrets(hdhomerunHost = if (suffix == "a") "HDHR.local" else "hdhr.local"))

                val m3uToken = if (suffix == "a") "tokA" else "tokB"
                val m3uHost = if (suffix == "a") "cdn1.invalid" else "cdn2.invalid"
                dev.db.channelDao().insertBatch(
                    listOf(
                        ChannelEntity("ch_m3u_$suffix", m3uId, "https://$m3uHost/live/news.m3u8?token=$m3uToken", tvgId = "news.1", title = "News", rawGroup = "Live"),
                        ChannelEntity("ch_st_$suffix", stId, "stalker:cmd:101", title = "Stalker Ch"),
                        ChannelEntity("ch_dsp_$suffix", dspId, "dsp:uuid-1", title = "Dsp Ch"),
                        ChannelEntity("ch_hdhr_$suffix", hdhrId, "http://hdhr.local:5004/auto/v2.1", title = "HDHR Ch"),
                    ),
                )
            }
            seed(a, "a")
            seed(b, "b")

            for (ch in listOf("ch_m3u_a", "ch_st_a", "ch_dsp_a", "ch_hdhr_a")) {
                a.db.favoriteDao().upsert(FavoriteChannelEntity(ch, addedEpochSec = 10))
            }
            a.db.playbackProgressDao().upsert(
                PlaybackProgressEntity("iptv_vod:st_ep:st_a:ep99", "iptv_vod", "st_ep:st_a:ep99", "Ep 99", null, 30_000, 120_000, 2000),
            )
            a.db.playbackProgressDao().upsert(
                PlaybackProgressEntity("catchup:ch_m3u_a:5000", "catchup", "ch_m3u_a:5000", "News", "ch_m3u_a", 15_000, 60_000, 2000),
            )

            val wire = UserSyncRepository.syncPayloadJson.encodeToString(a.repo.exportLocalPayload("a", 3000))
            b.receive(UserSyncRepository.syncPayloadJson.decodeFromString(wire))

            assertEquals(
                setOf("ch_m3u_b", "ch_st_b", "ch_dsp_b", "ch_hdhr_b"),
                b.db.favoriteDao().getAll().map { it.channelId }.toSet(),
            )
            assertEquals(
                setOf("iptv_vod:st_ep:st_b:ep99", "catchup:ch_m3u_b:5000"),
                b.db.playbackProgressDao().getAll().map { it.itemKey }.toSet(),
            )
        } finally {
            a.db.close()
            b.db.close()
        }
    }

    @Test fun schemaVersion2PayloadsAreReadMergedAndUpgradedCleanly() = runBlocking {
        val b = Device("b")
        try {
            b.setup()
            b.db.favoriteDao().upsert(FavoriteChannelEntity(b.channel(2), addedEpochSec = 5))
            val localSnap = b.repo.exportLocalPayload("b", 4000)

            val v2Json = """
                {
                  "app": "Dialbird",
                  "schemaVersion": 2,
                  "exportedAtEpochMs": 3500,
                  "deviceId": "legacy-v2",
                  "profiles": [
                    {"id": "p_kids", "name": "Kids", "isKidsProfile": true, "updatedAtEpochMs": 3500}
                  ],
                  "favorites": [
                    {"channelId": "${b.channel(1)}", "addedEpochSec": 2, "updatedAtEpochMs": 3500}
                  ],
                  "vodWatchlist": [
                    {"itemKey": "movie:b:xc_vod:b:500", "itemKind": "movie", "itemId": "xc_vod:b:500", "sourceId": "b", "title": "V2 Movie", "addedAtEpochMs": 1000, "updatedAtEpochMs": 3500}
                  ],
                  "followedProgrammes": [
                    {"id": "v2_rule", "titleQuery": "Morning Show", "channelId": "${b.channel(1)}", "createdAtEpochMs": 1000, "updatedAtEpochMs": 3500}
                  ]
                }
            """.trimIndent()
            val decodedV2 = UserSyncRepository.syncPayloadJson.decodeFromString<UserSyncPayload>(v2Json)
            assertEquals(2, decodedV2.schemaVersion)
            assertTrue(decodedV2.sourceKeys.isEmpty())
            assertTrue(decodedV2.channelKeys.isEmpty())

            val merged = UserSyncRepository.mergeSyncPayloads(localSnap, decodedV2)
            assertEquals(UserSyncPayload.CURRENT_SYNC_SCHEMA_VERSION, merged.schemaVersion)
            b.repo.applyMergedPayload(merged, localSnap, 4000)

            assertEquals(setOf(b.channel(1), b.channel(2)), b.db.favoriteDao().getAll().map { it.channelId }.toSet())
            assertTrue(b.db.userProfileDao().getAll().any { it.id == "p_kids" && it.isKidsProfile })
            assertEquals(listOf("iptv_movie:b:xc_vod:b:500"), UxPreferencesStore.readVodWatchlist(b.prefs).map { it.itemKey })
            assertEquals(listOf("v2_rule"), UxPreferencesStore.readFollowedProgrammes(b.prefs).map { it.id })
        } finally {
            b.db.close()
        }
    }

    @Test fun sameSourceIdAndChannelIdWithDifferentDigestsNeverCollideOrDropOnSyncBack() = runBlocking {
        val a = Device("a")
        val b = Device("b")
        try {
            // Both installs independently assigned identical primary IDs ("s1", "ch1", "m1") to DIFFERENT providers.
            a.db.playlistSourceDao().upsert(PlaylistSourceEntity("s1", "XC A", SourceType.XTREAM.name, "CURATED_PASSTHROUGH"))
            a.secrets.setSecrets("s1", SourceSecrets(xtreamBaseUrl = "https://provider-a.invalid", xtreamUsername = "ua", xtreamPassword = "pa"))
            a.db.channelDao().insertBatch(listOf(ChannelEntity("ch1", "s1", "xtream:live:10.ts", title = "A Channel")))

            b.db.playlistSourceDao().upsert(PlaylistSourceEntity("s1", "XC B", SourceType.XTREAM.name, "CURATED_PASSTHROUGH"))
            b.secrets.setSecrets("s1", SourceSecrets(xtreamBaseUrl = "https://provider-b.invalid", xtreamUsername = "ub", xtreamPassword = "pb"))
            b.db.channelDao().insertBatch(listOf(ChannelEntity("ch1", "s1", "xtream:live:20.ts", title = "B Channel")))

            a.db.playlistSourceDao().upsert(PlaylistSourceEntity("m1", "M3U A", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
            a.secrets.setSecrets("m1", SourceSecrets(playlistUrl = "https://m3u-a.invalid/list.m3u"))
            b.db.playlistSourceDao().upsert(PlaylistSourceEntity("m1", "M3U B", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
            b.secrets.setSecrets("m1", SourceSecrets(playlistUrl = "https://m3u-b.invalid/list.m3u"))

            // Seed A's data on s1 / ch1 / m1
            a.db.favoriteDao().upsert(FavoriteChannelEntity("ch1", addedEpochSec = 10))
            a.db.channelPrefDao().upsert(ChannelPrefEntity("ch1", customTitle = "A Title"))
            a.db.playbackProgressDao().upsert(
                PlaybackProgressEntity("catchup:ch1:1001", "catchup", "ch1:1001", "Show A", "ch1", 10_000, 50_000, 3000),
            )
            a.db.playbackProgressDao().upsert(
                PlaybackProgressEntity("iptv_vod:xc_vod:s1:201", "iptv_vod", "xc_vod:s1:201", "Movie A", null, 20_000, 90_000, 3000),
            )
            UxPreferencesStore.replaceFollowedProgrammesAll(
                a.prefs,
                listOf(FollowedProgrammeRule(id = "rule-a", titleQuery = "News A", channelId = "ch1", createdAtEpochMs = 1000, updatedAtEpochMs = 3000)),
            )
            UxPreferencesStore.replaceVodWatchlistAll(
                a.prefs,
                listOf(
                    VodWatchlistItem(itemKey = "iptv_movie:s1:xc_vod:s1:201", itemKind = "movie", itemId = "xc_vod:s1:201", sourceId = "s1", title = "A XC Movie", addedAtEpochMs = 1000, updatedAtEpochMs = 3000),
                    VodWatchlistItem(itemKey = "iptv_movie:m1:m3u_vod_1111111111111111", itemKind = "movie", itemId = "m3u_vod_1111111111111111", sourceId = "m1", title = "A M3U Movie", addedAtEpochMs = 1000, updatedAtEpochMs = 3000),
                ),
            )

            // Seed B's distinct data on s1 / m1 (no favorite or ch1 pref on B)
            b.db.playbackProgressDao().upsert(
                PlaybackProgressEntity("iptv_vod:xc_vod:s1:999", "iptv_vod", "xc_vod:s1:999", "Movie B", null, 5_000, 60_000, 2000),
            )
            UxPreferencesStore.replaceVodWatchlistAll(
                b.prefs,
                listOf(
                    VodWatchlistItem(itemKey = "iptv_movie:s1:xc_vod:s1:999", itemKind = "movie", itemId = "xc_vod:s1:999", sourceId = "s1", title = "B XC Movie", addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                    VodWatchlistItem(itemKey = "iptv_movie:m1:m3u_vod_2222222222222222", itemKind = "movie", itemId = "m3u_vod_2222222222222222", sourceId = "m1", title = "B M3U Movie", addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                ),
            )

            val exportedA = a.repo.exportLocalPayload("a", 3000)
            val snapshotB = b.repo.exportLocalPayload("b", 4000)
            val merged = UserSyncRepository.mergeSyncPayloads(snapshotB, exportedA)

            // Both digests must coexist in merged.sourceKeys without overwriting s1/m1
            assertEquals(snapshotB.sourceKeys["s1"], merged.sourceKeys["s1"])
            assertTrue(merged.sourceKeys.values.contains(exportedA.sourceKeys.getValue("s1")))
            assertTrue(merged.sourceKeys.values.contains(exportedA.sourceKeys.getValue("m1")))

            // B must NEVER import any of A's colliding s1/ch1/m1 items
            b.repo.applyMergedPayload(merged, snapshotB, 4000)
            assertTrue(b.db.favoriteDao().getAll().isEmpty())
            assertTrue(b.db.channelPrefDao().getAll().isEmpty())
            assertTrue(UxPreferencesStore.readFollowedProgrammes(b.prefs).isEmpty())
            assertEquals(listOf("iptv_vod:xc_vod:s1:999"), b.db.playbackProgressDao().getAll().map { it.itemKey })
            assertEquals(setOf("B XC Movie", "B M3U Movie"), UxPreferencesStore.readVodWatchlist(b.prefs).map { it.title }.toSet())

            // Syncing back to A keeps ALL of A's own s1/ch1/m1 items and drops B's colliding items
            val mergedOnA = UserSyncRepository.mergeSyncPayloads(exportedA, merged)
            a.repo.applyMergedPayload(mergedOnA, exportedA, 5000)
            assertEquals(listOf("ch1"), a.db.favoriteDao().getAll().map { it.channelId })
            assertEquals("A Title", a.db.channelPrefDao().getById("ch1")?.customTitle)
            assertEquals(listOf("ch1"), UxPreferencesStore.readFollowedProgrammes(a.prefs).map { it.channelId })
            assertEquals(setOf("catchup:ch1:1001", "iptv_vod:xc_vod:s1:201"), a.db.playbackProgressDao().getAll().map { it.itemKey }.toSet())
            assertEquals(setOf("A XC Movie", "A M3U Movie"), UxPreferencesStore.readVodWatchlist(a.prefs).map { it.title }.toSet())
        } finally {
            a.db.close()
            b.db.close()
        }
    }

    @Test fun editingM3uPlaylistUrlAfterCrossDeviceMergeDropsStaleM3uVodWatchlistItem() = runBlocking {
        val a = Device("a")
        val b = Device("b")
        try {
            a.db.playlistSourceDao().upsert(PlaylistSourceEntity("m3u_a", "M3U", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
            a.secrets.setSecrets("m3u_a", SourceSecrets(playlistUrl = "https://m3u.invalid/original.m3u"))
            b.db.playlistSourceDao().upsert(PlaylistSourceEntity("m3u_b", "M3U", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"))
            b.secrets.setSecrets("m3u_b", SourceSecrets(playlistUrl = "https://m3u.invalid/original.m3u"))

            UxPreferencesStore.replaceVodWatchlistAll(
                a.prefs,
                listOf(
                    VodWatchlistItem(
                        itemKey = "iptv_movie:m3u_a:m3u_vod_0123456789abcdef",
                        itemKind = "movie",
                        itemId = "m3u_vod_0123456789abcdef",
                        sourceId = "m3u_a",
                        title = "Stale M3U Movie",
                        addedAtEpochMs = 1000,
                        updatedAtEpochMs = 3000,
                    ),
                ),
            )
            val exportedA = a.repo.exportLocalPayload("a", 3000)
            val snapshotB = b.repo.exportLocalPayload("b", 4000)
            // B merges A's payload: m3u_a is remapped to m3u_b in merged.sourceKeys
            val mergedFromB = UserSyncRepository.mergeSyncPayloads(snapshotB, exportedA)
            assertFalse("m3u_a" in mergedFromB.sourceKeys)

            // Before A applies mergedFromB, A edits m3u_a's playlist URL (digest changes)
            a.secrets.setSecrets("m3u_a", SourceSecrets(playlistUrl = "https://m3u.invalid/changed.m3u"))
            UxPreferencesStore.replaceVodWatchlistAll(a.prefs, emptyList())
            val snapshotAEdited = a.repo.exportLocalPayload("a", 5000)

            val mergedOnA = UserSyncRepository.mergeSyncPayloads(snapshotAEdited, mergedFromB)
            a.repo.applyMergedPayload(mergedOnA, snapshotAEdited, 5000)
            assertTrue(
                "Changed M3U playlist URL must NOT retain stale m3u_vod_* item",
                UxPreferencesStore.readVodWatchlist(a.prefs).isEmpty(),
            )
        } finally {
            a.db.close()
            b.db.close()
        }
    }

    @Test fun favoritesAndFollowedChannelsSurviveATemporarilyMissingCatalogue() = runBlocking {
        val a = Device("a")
        try {
            a.setup()
            UxPreferencesStore.replaceFollowedProgrammesAll(
                a.prefs,
                listOf(FollowedProgrammeRule(id = "rule", titleQuery = "News", channelId = a.channel(1), updatedAtEpochMs = 2000)),
            )
            val remote = a.send()
            assertTrue(a.channel(1) in remote.channelKeys)

            // The provider answers with a short playlist, so the channel row goes away for now.
            a.db.channelDao().deleteBySource("a")
            a.receive(remote)
            assertEquals(listOf(a.channel(1)), a.db.favoriteDao().getAll().map { it.channelId })
            assertEquals(listOf("rule"), UxPreferencesStore.readFollowedProgrammes(a.prefs).map { it.id })

            // Another device's newer removal still applies while the channel is missing.
            a.receive(
                remote.copy(
                    favorites = remote.favorites.map { it.copy(deleted = true, updatedAtEpochMs = 3900) },
                    followedProgrammes = remote.followedProgrammes.map { it.copy(deleted = true, updatedAtEpochMs = 3900) },
                ),
            )
            assertTrue(a.db.favoriteDao().getAll().isEmpty())
            assertTrue(UxPreferencesStore.readFollowedProgrammes(a.prefs).isEmpty())
        } finally {
            a.db.close()
        }
    }

    @Test fun unreadableSourceSecretsDoNotRemoveFavoritesOrWatchlistItems() = runBlocking {
        val a = Device("a")
        try {
            a.setup()
            a.db.playlistSourceDao().upsert(PlaylistSourceEntity("healthy", "Healthy", "XTREAM", "CURATED_PASSTHROUGH"))
            a.secrets.setSecrets("healthy", SourceSecrets(xtreamBaseUrl = "https://healthy.invalid", xtreamUsername = "u", xtreamPassword = "p"))
            fun movie(source: String) = VodWatchlistItem(
                itemKey = "iptv_movie:$source:xc_vod:$source:201", itemKind = "movie", itemId = "xc_vod:$source:201",
                sourceId = source, title = source, addedAtEpochMs = 1000, updatedAtEpochMs = 2000,
            )
            UxPreferencesStore.replaceVodWatchlistAll(a.prefs, listOf(movie("a"), movie("healthy")))
            val remote = a.send()

            a.secrets.setSecrets("a", SourceSecrets())
            val foreign = movie("a").copy(itemKey = "iptv_movie:a:xc_vod:a:999", itemId = "xc_vod:a:999", title = "foreign")
            a.receive(remote.copy(vodWatchlist = remote.vodWatchlist + foreign))
            assertEquals(listOf(a.channel(1)), a.db.favoriteDao().getAll().map { it.channelId })
            assertEquals(setOf("a", "healthy"), UxPreferencesStore.readVodWatchlist(a.prefs).map { it.title }.toSet())

            a.receive(remote.copy(vodWatchlist = remote.vodWatchlist.map { it.copy(deleted = true, updatedAtEpochMs = 3900) }))
            assertTrue(UxPreferencesStore.readVodWatchlist(a.prefs).isEmpty())
        } finally {
            a.db.close()
        }
    }

    @Test fun localFilePlaylistWatchlistItemsStayOnTheirOwnDevice() = runBlocking {
        val a = Device("a")
        val b = Device("b")
        try {
            for (device in listOf(a, b)) {
                device.setup()
                device.db.playlistSourceDao().upsert(
                    PlaylistSourceEntity("local_file", "File", SourceType.M3U_PLAYLIST.name, "CURATED_PASSTHROUGH"),
                )
                device.secrets.setSecrets("local_file", SourceSecrets(playlistUrl = "content://documents/${device.id}.m3u"))
            }
            UxPreferencesStore.replaceVodWatchlistAll(
                a.prefs,
                listOf(
                    VodWatchlistItem(itemKey = "iptv_movie:a:xc_vod:a:201", itemKind = "movie", itemId = "xc_vod:a:201",
                        sourceId = "a", title = "Provider Movie", addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                    VodWatchlistItem(itemKey = "iptv_movie:local_file:m3u_vod_0123456789abcdef", itemKind = "movie",
                        itemId = "m3u_vod_0123456789abcdef", sourceId = "local_file", title = "File Movie",
                        addedAtEpochMs = 1000, updatedAtEpochMs = 2000),
                ),
            )
            val exported = a.repo.exportLocalPayload("a", 3000)
            a.receive(exported)
            assertEquals(setOf("Provider Movie", "File Movie"), UxPreferencesStore.readVodWatchlist(a.prefs).map { it.title }.toSet())

            // The other device has an unrelated file under the same source ID.
            b.receive(exported)
            assertEquals(listOf("Provider Movie"), UxPreferencesStore.readVodWatchlist(b.prefs).map { it.title })
        } finally {
            a.db.close()
            b.db.close()
        }
    }
}
