package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import com.dialbird.app.vm.core.VmStringKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class BackupCatalogMergeTest {
    @Test
    fun externalMetadataSurvivesTheStoreAndRedactsBothRelayUrls() = runIsolatedStoreTest { store, _, _, _, _, _ ->
        val incoming = ConfigBackupCodec.exportEncryptedJson(
            sources = emptyList(), secretProvider = InMemorySecretStore(), favoriteIds = emptyList(), groupPrefs = emptyList(),
            myTeams = emptyList(), settings = BackupPlaybackSettings(use24HourTime = true), passphrase = "test-only",
            favoriteFolders = mapOf("default" to listOf(com.dialbird.app.data.config.FavoriteChannelFolder("f", "Local", listOf("a")))),
            vodCollections = mapOf("default" to listOf(com.dialbird.app.data.config.VodCollection("c", "Weekend", listOf("plex:1")))),
            networkRelay = com.dialbird.app.data.config.BackupNetworkRelaySettings(
                "https://test:private1@proxy.invalid", "http://relay.invalid:4022?token=private2",
            ),
        )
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

    private fun source(index: Int) = PlaylistSourceEntity(
        id = "provider-$index", name = "Provider $index", enabled = false,
        sourceType = SourceType.M3U_PLAYLIST.name,
        classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
    )

    private fun incoming(vararg indices: Int): String {
        val peer = InMemorySecretStore()
        val providers = indices.map { source(it).copy(name = "Updated $it") }
        providers.forEach { peer.setSecrets(it.id, SourceSecrets(playlistUrl = "https://example.com/${it.id}.m3u")) }
        return ConfigBackupCodec.exportEncryptedJson(
            sources = providers, secretProvider = peer, favoriteIds = emptyList(), groupPrefs = emptyList(),
            myTeams = emptyList(), settings = BackupPlaybackSettings(use24HourTime = true), passphrase = "test-only",
        )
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
