package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemoryPreferencesStore
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.PreferencesEditor
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.recording.AutoDvrRuleTypes
import com.dialbird.app.store.BackupRestoreService
import com.dialbird.app.vm.core.VmStringKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class BackupCatalogMergeTest {
    @Test
    fun restoreSubmitsASingleDurablePreferencesChangeAndReportsRejectedWrites() {
        val backing = InMemoryPreferencesStore()
        val commits = mutableListOf<Boolean>()
        var writable = false
        val storage = object : PreferencesStore by backing {
            override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
                commits += commit
                return writable && backing.edit(commit, block)
            }
        }
        val staged = BackupRestoreService.RestorePreferences(storage)
        staged.edit { putInt("offset", 15) }
        staged.edit { putBoolean("enabled", true) }
        assertEquals(0, commits.size)
        assertFalse(staged.persist())
        assertEquals(listOf(true), commits)
        assertFalse(backing.contains("offset"))
        writable = true
        assertEquals(true, staged.persist())
        assertEquals(listOf(true, true), commits)
        assertEquals(15, backing.getInt("offset"))
        assertEquals(true, backing.getBoolean("enabled"))
    }

    @Test
    fun externalMetadataSurvivesTheStoreAndRedactsBothRelayUrls() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        val incoming = ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
            sources = emptyList(), secretProvider = InMemorySecretStore(), favoriteIds = emptyList(), groupPrefs = emptyList(),
            myTeams = emptyList(), settings = BackupPlaybackSettings(use24HourTime = true), includeCredentials = true,
            favoriteFolders = mapOf("default" to listOf(com.dialbird.app.data.config.FavoriteChannelFolder("f", "Local", listOf("a")))),
            vodCollections = mapOf("default" to listOf(com.dialbird.app.data.config.VodCollection("c", "Weekend", listOf("plex:1")))),
            networkRelay = com.dialbird.app.data.config.BackupNetworkRelaySettings(
                "https://test:private1@proxy.invalid", "http://relay.invalid:4022?token=private2",
            ),
        ), "test-only")
        store.importBackupJson(incoming, passphrase = "test-only")
        val secured = ConfigBackupCodec.decodeJson(store.exportBackupJson(true, "test-only"), "test-only")
        assertEquals(ConfigBackupCodec.decodeJson(incoming, "test-only").networkRelay, secured.networkRelay)
        val safe = store.exportBackupJson(false)
        assertFalse("private1" in safe || "private2" in safe)
        val decoded = ConfigBackupCodec.decodeJson(safe, allowPlaintextCredentials = false)
        assertEquals(listOf("a"), decoded.favoriteFolders["default"]?.single()?.channelIds)
        assertEquals(listOf("plex:1"), decoded.vodCollections["default"]?.single()?.itemKeys)
        assertEquals("http://relay.invalid:4022", decoded.networkRelay?.udpxyBaseUrl)
    }

    @Test
    fun aRecurringRuleWithoutSearchTextRestoresOnlyWhenItsScheduleIsComplete() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        fun backup(rule: AutoDvrRuleEntity) = ConfigBackupCodec.exportJson(
            sources = emptyList(), secretProvider = InMemorySecretStore(), favoriteIds = emptyList(), groupPrefs = emptyList(),
            myTeams = emptyList(), settings = BackupPlaybackSettings(use24HourTime = true), includeCredentials = false,
            autoDvrRules = listOf(rule),
        )
        val daily = AutoDvrRuleEntity(
            id = "daily", label = "", ruleType = AutoDvrRuleTypes.RECURRING, matchQuery = "", channelId = "ch",
            recurrenceRule = "DAILY", recurrenceStartMinutes = 600, recurrenceDurationMinutes = 60,
        )
        for (invalid in listOf(
            daily.copy(ruleType = AutoDvrRuleTypes.KEYWORD),
            daily.copy(channelId = null),
            daily.copy(recurrenceRule = ""),
            daily.copy(recurrenceStartMinutes = -1),
            daily.copy(recurrenceDurationMinutes = 0),
        )) {
            val error = assertFailsWith<LocalizedBackupRestoreException> { store.importBackupJson(backup(invalid)) }
            assertEquals(store.str(VmStringKey.ERR_BACKUP_INVALID_AUTODVR), error.message)
        }
        assertEquals(emptyList(), db.autoDvrRuleDao().getAll())

        store.importBackupJson(backup(daily))
        val restored = db.autoDvrRuleDao().getAll().single()
        assertEquals("", restored.matchQuery)
        assertEquals("DAILY", restored.label)
        assertEquals("DAILY", restored.recurrenceRule)
        assertEquals(600, restored.recurrenceStartMinutes)
        assertEquals(60, restored.recurrenceDurationMinutes)
    }

    @Test
    fun channelFiltersSurviveBackupAndRestore() = runIsolatedStoreTest { store, db, _, prefs, _, _ ->
        val key = com.dialbird.app.data.ingest.SyncRepository.PREF_SOURCE_FILTER_DSL_JSON
        fun backup(filters: Map<String, String>) = ConfigBackupCodec.exportJson(
            sources = listOf(source(1), source(2)), secretProvider = InMemorySecretStore(), favoriteIds = emptyList(),
            groupPrefs = emptyList(), myTeams = emptyList(), settings = BackupPlaybackSettings(use24HourTime = true),
            includeCredentials = false, sourceFilters = filters,
        )
        suspend fun etag(index: Int) = db.playlistSourceDao().getById(source(index).id)?.playlistEtag
        for (index in 1..3) db.playlistSourceDao().upsert(source(index).copy(playlistEtag = "etag-$index", lastSyncEpochSec = 123L))
        prefs.edit { putString(key, """{"provider-2":"-old","provider-3":"kept"}""") }

        store.importBackupJson(backup(mapOf("provider-1" to "News, -Shopping")))
        assertEquals("News, -Shopping", store.getSourceFilterDsl("provider-1"))
        assertEquals("", store.getSourceFilterDsl("provider-2"))
        assertEquals("kept", store.getSourceFilterDsl("provider-3"))
        assertEquals("", etag(1), "a changed filter must read the playlist again")
        assertEquals(0L, db.playlistSourceDao().getById("provider-1")?.lastSyncEpochSec)
        assertEquals(0L, db.playlistSourceDao().getById("provider-2")?.lastSyncEpochSec)
        assertEquals(123L, db.playlistSourceDao().getById("provider-3")?.lastSyncEpochSec)
        assertEquals("", etag(2), "a cleared filter must read the playlist again")

        val exported = ConfigBackupCodec.decodeJson(store.exportBackupJson(includeCredentials = false), allowPlaintextCredentials = false)
        assertEquals(
            mapOf("provider-1" to "News, -Shopping", "provider-2" to "", "provider-3" to "kept"),
            exported.sources.associate { it.id to it.filterExpression },
        )

        // An older backup has no filter field, so the saved filter and its cached playlist stay.
        db.playlistSourceDao().upsert(source(1).copy(playlistEtag = "etag-new"))
        store.importDecodedBackup(exported.copy(sources = exported.sources.map { it.copy(filterExpression = null) }))
        assertEquals("News, -Shopping", store.getSourceFilterDsl("provider-1"))
        assertEquals("etag-new", etag(1))

        assertFailsWith<LocalizedBackupRestoreException> { store.importBackupJson(backup(mapOf("provider-1" to "-"))) }
        assertEquals("News, -Shopping", store.getSourceFilterDsl("provider-1"))
    }

    private fun source(index: Int) = PlaylistSourceEntity(
        id = "provider-$index", name = "Provider $index", enabled = false,
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
    )

    private fun incoming(vararg indices: Int): String {
        val peer = InMemorySecretStore()
        val providers = indices.map { source(it).copy(name = "Updated $it") }
        providers.forEach { peer.setSecrets(it.id, SourceSecrets(playlistUrl = "https://example.com/${it.id}.m3u")) }
        return ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
            sources = providers, secretProvider = peer, favoriteIds = emptyList(), groupPrefs = emptyList(),
            myTeams = emptyList(), settings = BackupPlaybackSettings(use24HourTime = true), includeCredentials = true,
        ), "test-only")
    }

    @Test
    fun mergeAndRestoreTwoFullLegacyCatalogs() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        for (index in 1..25) db.playlistSourceDao().upsert(source(index))
        store.importBackupJson(incoming(*(26..50).toList().toIntArray()), passphrase = "test-only")
        val exported = store.exportBackupJson(includeCredentials = false)
        val decoded = ConfigBackupCodec.decodeJson(exported, allowPlaintextCredentials = false)
        assertEquals(10, decoded.schemaVersion)
        assertEquals((1..50).map { source(it).id }.toSet(), decoded.sources.map { it.id }.toSet())
        store.importBackupJson(exported)
        assertEquals(50, db.playlistSourceDao().getAll().size)
    }

    @Test
    fun updatesToTwoExistingProvidersAtCapacityStillRoundTrip() = runIsolatedStoreTest { store, db, _, _, _, _ ->
        val limit = ConfigBackupCodec.MAX_PLAYLIST_SOURCES
        for (index in 1..limit) db.playlistSourceDao().upsert(source(index))
        store.importBackupJson(incoming(1, limit), passphrase = "test-only")
        assertEquals("Updated 1", db.playlistSourceDao().getById(source(1).id)?.name)
        assertEquals("Updated $limit", db.playlistSourceDao().getById(source(limit).id)?.name)
        val exported = store.exportBackupJson(includeCredentials = false)
        val decoded = ConfigBackupCodec.decodeJson(exported, allowPlaintextCredentials = false)
        assertEquals((1..limit).map { source(it).id }.toSet(), decoded.sources.map { it.id }.toSet())
    }

    @Test
    fun oneNewProviderAtCapacityRejectsTheWholeMergeBeforeMutations() =
        runIsolatedStoreTest { store, db, _, prefs, secrets, _ ->
            val limit = ConfigBackupCodec.MAX_PLAYLIST_SOURCES
            for (index in 1..limit) db.playlistSourceDao().upsert(source(index))
            secrets.setSecrets(source(1).id, SourceSecrets(playlistUrl = "https://example.com/original.m3u"))
            prefs.edit(commit = true) { putBoolean("use_24h_time", false) }
            val before = db.playlistSourceDao().getAll()
            val beforeSecrets = secrets.allSecrets()
            val error = assertFailsWith<LocalizedBackupRestoreException> {
                store.importBackupJson(incoming(1, limit, limit + 1), passphrase = "test-only")
            }
            assertEquals(store.str(VmStringKey.ERR_BACKUP_TOO_MANY_SOURCES, limit), error.message)
            assertEquals(before, db.playlistSourceDao().getAll())
            assertEquals(beforeSecrets, secrets.allSecrets())
            assertFalse(prefs.getBoolean("use_24h_time", true))
        }
}
