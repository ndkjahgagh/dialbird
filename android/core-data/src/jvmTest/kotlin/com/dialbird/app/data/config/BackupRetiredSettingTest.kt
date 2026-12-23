package com.dialbird.app.data.config

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class BackupRetiredSettingTest {
    @Test
    fun backupsWithTheRetiredTvPictureInPictureSettingStillRestore() {
        val exported = ConfigBackupCodec.exportJson(
            sources = emptyList(), secretProvider = InMemorySecretStore(), favoriteIds = emptyList(),
            groupPrefs = emptyList(), myTeams = emptyList(),
            settings = BackupPlaybackSettings(liveTimeshiftSec = 120, bgAudioEnabled = true),
            includeCredentials = false,
        )
        val root = Json.parseToJsonElement(exported).jsonObject
        val settings = root.getValue("settings").jsonObject
        assertFalse("tvPipEnabled" in settings)

        val older = JsonObject(root + ("settings" to JsonObject(settings + ("tvPipEnabled" to JsonPrimitive(true)))))
        val decoded = ConfigBackupCodec.decodeJson(older.toString())

        assertEquals(120, decoded.settings.liveTimeshiftSec)
        assertEquals(true, decoded.settings.bgAudioEnabled)
    }
}
