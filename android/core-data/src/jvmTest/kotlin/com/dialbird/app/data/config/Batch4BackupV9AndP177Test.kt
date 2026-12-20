package com.dialbird.app.data.config

import com.dialbird.app.data.db.AutoDvrRuleEntity
import com.dialbird.app.data.db.ChannelPrefEntity
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.recording.AutoDvrRuleEvaluator
import com.dialbird.app.recording.AutoDvrRuleTypes
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class Batch4BackupV9AndP177Test {
    private object EmptySecretProvider : SourceSecretProvider {
        override fun getSecrets(sourceId: String): SourceSecrets = SourceSecrets()
        override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
        override fun deleteSecrets(sourceId: String) = Unit
        override fun allSecrets(): Map<String, SourceSecrets> = emptyMap()
        override fun getExtraEpgUrl(id: String): String = ""
        override fun setExtraEpgUrl(id: String, url: String) = Unit
        override fun deleteExtraEpgUrl(id: String) = Unit
        override fun allExtraEpgUrls(): Map<String, String> = emptyMap()
        override fun markPendingDeletion(id: String) = Unit
        override fun pendingDeletions(): Set<String> = emptySet()
        override fun clearPendingDeletion(id: String) = Unit
    }

    @Test
    fun v9BackupRoundTripsNewFieldsAndRedactsRelayProxySecrets() {
        val json = ConfigBackupCodec.exportJson(
            sources = listOf(
                PlaylistSourceEntity(id = "s1", name = "Example", sourceType = "M3U_PLAYLIST", classificationMode = "RAW_PROVIDER_SMART_FILTER"),
            ),
            secretProvider = EmptySecretProvider,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            channelPrefs = listOf(
                ChannelPrefEntity(
                    channelId = "ch1",
                    backupChannelId = "ch2",
                    backupChannelIdsJson = """["ch2","ch3","ch4"]""",
                ),
            ),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            autoDvrRules = listOf(
                AutoDvrRuleEntity(
                    id = "r1",
                    label = "Daily News",
                    ruleType = AutoDvrRuleTypes.RECURRING,
                    matchQuery = "News",
                    channelId = "ch1",
                    newOnly = true,
                    recurrenceRule = "WEEKDAYS",
                    recurrenceStartMinutes = 18 * 60,
                    recurrenceDurationMinutes = 60,
                ),
            ),
            includeCredentials = false,
            favoriteFolders = mapOf(
                "default" to listOf(FavoriteChannelFolder("f1", "News", listOf("ch1"))),
            ),
            vodCollections = mapOf(
                "default" to listOf(VodCollection("c1", "Weekend", listOf("plex:101"))),
            ),
            networkRelay = BackupNetworkRelaySettings(
                proxyUrl = "https://user:secret@proxy.example.invalid:8443",
                udpxyBaseUrl = "http://192.168.1.2:4022",
            ),
        )
        assertFalse(json.contains("secret@"), "Proxy credentials must be redacted when includeCredentials=false")
        val decoded = ConfigBackupCodec.decodeJson(json, allowPlaintextCredentials = false)
        assertEquals(9, decoded.schemaVersion)
        assertEquals("""["ch2","ch3","ch4"]""", decoded.channelPrefs.single().backupChannelIdsJson)
        val rule = decoded.autoDvrRules.single()
        assertTrue(rule.newOnly)
        assertEquals("WEEKDAYS", rule.recurrenceRule)
        assertEquals(18 * 60, rule.recurrenceStartMinutes)
        assertEquals(60, rule.recurrenceDurationMinutes)
        assertEquals(listOf("ch1"), decoded.favoriteFolders["default"]?.single()?.channelIds)
        assertEquals(listOf("plex:101"), decoded.vodCollections["default"]?.single()?.itemKeys)
        assertEquals("http://192.168.1.2:4022", decoded.networkRelay?.udpxyBaseUrl)
        assertNull(decoded.networkRelay?.proxyUrl?.takeIf { '@' in it })
    }

    @Test
    fun p177ReusableKeySessionReusesSaltWithFreshIvAndZeroesOnClose() {
        val pass = "correct-horse-battery-staple"
        val firstEnv = ConfigBackupCodec.encryptCompressedBackupJson("""{"v":1}""", pass)
        val session = ConfigBackupCodec.decryptBackupJsonWithReusableKey(firstEnv, pass)
        val secondEnv = try {
            assertEquals("""{"v":1}""", session.plaintextJson)
            ConfigBackupCodec.encryptCompressedBackupJsonWithKey("""{"v":2}""", session, pass)
        } finally {
            session.close()
        }
        val env1 = Json.parseToJsonElement(firstEnv).jsonObject
        val env2 = Json.parseToJsonElement(secondEnv).jsonObject
        assertEquals(env1["saltB64"]!!.jsonPrimitive.content, env2["saltB64"]!!.jsonPrimitive.content)
        assertNotEquals(env1["ivB64"]!!.jsonPrimitive.content, env2["ivB64"]!!.jsonPrimitive.content)
        assertEquals("""{"v":2}""", ConfigBackupCodec.decryptBackupJson(secondEnv, pass))
        assertTrue(session.keyBytesRef().all { it == 0.toByte() }, "Key bytes must be zeroed on close()")
    }

    @Test
    fun recurringWallClockExpandsWeekdaysInUtc() {
        val rule = AutoDvrRuleEntity(
            id = "rec1",
            label = "Evening Show",
            ruleType = AutoDvrRuleTypes.RECURRING,
            matchQuery = "Evening",
            channelId = "ch1",
            recurrenceRule = "WEEKDAYS",
            recurrenceStartMinutes = 20 * 60,
            recurrenceDurationMinutes = 60,
        )
        // 2026-12-18 is a Friday (UTC).
        val friMorning = 1797580800L // 2026-12-18T08:00:00Z
        val occurrences = AutoDvrRuleEvaluator.expandRecurringOccurrencesUtc(
            rule = rule,
            nowSec = friMorning,
            horizonDays = 5,
            maxOccurrences = 3,
            timeZone = TimeZone.UTC,
        )
        assertEquals(3, occurrences.size)
        assertTrue(occurrences.all { (s, e) -> e - s == 3600L })
        assertTrue(occurrences[1].first - occurrences[0].first > 86_400L, "Saturday and Sunday must be skipped")
    }

    @Test
    fun recurringWallClockKeepsPreTransitionOffsetForGapsAndOverlaps() {
        val zone = TimeZone.of("America/New_York")
        fun startAt(midnight: String, minutes: Int): Long {
            val rule = AutoDvrRuleEntity(
                id = "dst",
                label = "Daily show",
                ruleType = AutoDvrRuleTypes.RECURRING,
                matchQuery = "Show",
                channelId = "ch1",
                recurrenceRule = "DAILY",
                recurrenceStartMinutes = minutes,
                recurrenceDurationMinutes = 60,
            )
            return AutoDvrRuleEvaluator.expandRecurringOccurrencesUtc(
                rule = rule,
                nowSec = Instant.parse(midnight).epochSeconds,
                horizonDays = 0,
                timeZone = zone,
            ).single().first
        }

        // Spring shifts a missing 02:30 to 03:30 EDT. Fall chooses the first 01:30.
        assertEquals(Instant.parse("2026-03-08T07:30:00Z").epochSeconds, startAt("2026-03-08T05:00:00Z", 150))
        assertEquals(Instant.parse("2026-11-01T05:30:00Z").epochSeconds, startAt("2026-11-01T04:00:00Z", 90))
    }
}
