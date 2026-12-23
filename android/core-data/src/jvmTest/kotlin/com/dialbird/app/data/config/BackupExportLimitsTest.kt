package com.dialbird.app.data.config

import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BackupExportLimitsTest {
    private val sources = (1..ConfigBackupCodec.MAX_PLAYLIST_SOURCES).map {
        PlaylistSourceEntity(
            id = "provider-$it", name = "Provider $it",
            sourceType = SourceType.M3U_PLAYLIST.name,
            classificationMode = ClassificationMode.RAW_PROVIDER_SMART_FILTER.name,
        )
    }

    private fun export(rows: List<PlaylistSourceEntity>) = ConfigBackupCodec.exportJson(
        sources = rows, secretProvider = InMemorySecretStore(), favoriteIds = emptyList(),
        groupPrefs = emptyList(), myTeams = emptyList(), settings = BackupPlaybackSettings(),
        includeCredentials = false,
    )

    @Test
    fun extendedCatalogUsesANewerSchemaOnlyWhenNecessary() {
        val legacy = ConfigBackupCodec.decodeJson(export(sources.take(25)))
        assertEquals(7, legacy.schemaVersion)
        val extended = ConfigBackupCodec.decodeJson(export(sources.take(26)))
        assertEquals(10, extended.schemaVersion)
        assertEquals(sources.take(26).map { it.id }, extended.sources.map { it.id })
        val legacyJson = kotlinx.serialization.json.Json.encodeToString(extended.copy(schemaVersion = 9))
        val error = assertFailsWith<BackupValidationException> { ConfigBackupCodec.decodeJson(legacyJson) }
        assertEquals(BackupValidationError.TOO_LARGE, error.code)
    }

    @Test
    fun fullCatalogSurvivesTheRoundTrip() {
        val decoded = ConfigBackupCodec.decodeJson(export(sources), allowPlaintextCredentials = false)
        assertEquals(sources.map { it.id }, decoded.sources.map { it.id })
    }

    @Test
    fun oversizedCatalogFailsBeforePlainOrEncryptedOutput() {
        val oversized = sources + sources.first().copy(id = "one-too-many")
        val plain = assertFailsWith<BackupValidationException> { export(oversized) }
        assertEquals(BackupValidationError.TOO_LARGE, plain.code)
        val encrypted = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.encryptExport(ConfigBackupCodec.exportJson(
                sources = oversized, secretProvider = InMemorySecretStore(), favoriteIds = emptyList(),
                groupPrefs = emptyList(), myTeams = emptyList(), settings = BackupPlaybackSettings(),
                includeCredentials = true,
            ), "synthetic-only")
        }
        assertEquals(BackupValidationError.TOO_LARGE, encrypted.code)
    }

    @Test
    fun duplicateSourceIdsAlsoFailAtExport() {
        val source = sources.first()
        val error = assertFailsWith<BackupValidationException> { export(listOf(source, source.copy(id = " ${source.id} "))) }
        assertEquals(BackupValidationError.INVALID_SOURCE_ID, error.code)
    }
}
