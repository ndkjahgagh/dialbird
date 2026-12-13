package com.dialbird.app.data.config

import com.dialbird.app.data.db.FtsQuerySanitizer
import com.dialbird.app.data.ingest.SyncRequests
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigBackupCodecCapsAndFtsSanitizerTest {

    private fun basePayloadJson(
        sourcesJson: String = "[]",
        autoDvrRulesJson: String = "[]",
        multiViewPresetsJson: String = "[]",
        extraEpgSourcesJson: String = "[]",
        myTeamsJson: String = "[]",
        favoriteIdsJson: String = "[]",
    ): String = """
        {
          "app": "Dialbird",
          "schemaVersion": 8,
          "exportedAtEpochSec": 1700000000,
          "includesCredentials": false,
          "sources": $sourcesJson,
          "favoriteChannelIds": $favoriteIdsJson,
          "groupPrefs": [],
          "channelPrefs": [],
          "myTeams": $myTeamsJson,
          "settings": {},
          "multiViewPresets": $multiViewPresetsJson,
          "extraEpgSources": $extraEpgSourcesJson,
          "autoDvrRules": $autoDvrRulesJson
        }
    """.trimIndent()

    @Test
    fun decodeJsonEnforcesCollectionItemCaps() {
        val tooManySources = (1..26).joinToString(",") {
            """{"id":"src-$it","name":"Source $it"}"""
        }
        val errSources = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(basePayloadJson(sourcesJson = "[$tooManySources]"))
        }
        assertEquals(BackupValidationError.TOO_LARGE, errSources.code)

        val tooManyRules = (1..201).joinToString(",") {
            """{"id":"rule-$it","label":"Rule $it","ruleType":"KEYWORD","matchQuery":"news"}"""
        }
        val errRules = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(basePayloadJson(autoDvrRulesJson = "[$tooManyRules]"))
        }
        assertEquals(BackupValidationError.TOO_LARGE, errRules.code)

        val tooManyPresets = (1..101).joinToString(",") {
            """{"id":"preset-$it","name":"Preset $it","layoutMode":"2x2","channelIdsJson":"[]"}"""
        }
        val errPresets = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(basePayloadJson(multiViewPresetsJson = "[$tooManyPresets]"))
        }
        assertEquals(BackupValidationError.TOO_LARGE, errPresets.code)

        val tooManyExtraEpg = (1..51).joinToString(",") {
            """{"id":"epg-$it","name":"EPG $it","epgUrl":"https://epg.example.com/$it.xml"}"""
        }
        val errExtra = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(basePayloadJson(extraEpgSourcesJson = "[$tooManyExtraEpg]"))
        }
        assertEquals(BackupValidationError.TOO_LARGE, errExtra.code)

        val tooManyTeams = (1..501).joinToString(",") {
            """{"teamKey":"team-$it","displayName":"Team $it","shortName":"T$it","badgeCode":"T$it","primaryColor":0,"accentColor":0}"""
        }
        val errTeams = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(basePayloadJson(myTeamsJson = "[$tooManyTeams]"))
        }
        assertEquals(BackupValidationError.TOO_LARGE, errTeams.code)

        val tooManyFavorites = (1..10_001).joinToString(",") { "\"c$it\"" }
        val errFavs = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(basePayloadJson(favoriteIdsJson = "[$tooManyFavorites]"))
        }
        assertEquals(BackupValidationError.TOO_LARGE, errFavs.code)
    }

    @Test
    fun decodeJsonEnforcesSizeCapOnRawPayload() {
        val oversized = "x".repeat(ConfigBackupCodec.MAX_BACKUP_BYTES + 1)
        val err = assertFailsWith<BackupValidationException> {
            ConfigBackupCodec.decodeJson(oversized)
        }
        assertEquals(BackupValidationError.TOO_LARGE, err.code)
    }

    @Test
    fun ftsQuerySanitizerPreservesValidPrefixQueriesAndNeutralizesSyntaxErrors() {
        assertEquals("espn* AND news*", FtsQuerySanitizer.sanitize("espn* AND news*"))
        assertEquals("title AND espn", FtsQuerySanitizer.sanitize("title:espn"))
        assertEquals("espn AND fox AND nfl", FtsQuerySanitizer.sanitize("(espn OR fox) -nfl +\""))
        assertEquals("foobar", FtsQuerySanitizer.sanitize("foo*bar"))
        assertNull(FtsQuerySanitizer.sanitize(""))
        assertNull(FtsQuerySanitizer.sanitize("   "))
        assertNull(FtsQuerySanitizer.sanitize("*** \"\" ()"))
        assertNull(FtsQuerySanitizer.sanitize("AND OR NOT NEAR NEAR/3"))
        // P1-47: Caps-Lock TV remote queries preserve words like NOT/OR/AND as harmless lowercase literals.
        assertEquals("not AND dead AND yet", FtsQuerySanitizer.sanitize("NOT DEAD YET"))
        assertEquals("us AND or AND them", FtsQuerySanitizer.sanitize("US OR THEM"))
        assertEquals("espn* AND news*", FtsQuerySanitizer.sanitize(FtsQuerySanitizer.sanitize("espn* AND news*")!!))
    }

    @Test
    fun syncRequestsSurvivesCoroutineDispatcherTransitions() = runTest {
        SyncRequests.run {
            assertNotNull(SyncRequests.currentSuspendOrNull())
            yield()
            val insideDefault = withContext(Dispatchers.Default) {
                SyncRequests.checkActiveSuspend()
                SyncRequests.currentSuspendOrNull()
            }
            assertNotNull(insideDefault)
            assertTrue(SyncRequests.currentOrNull() === insideDefault)
        }
    }
}
