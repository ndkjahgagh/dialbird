package com.dialbird.app.data

import com.dialbird.app.data.config.BackupParentalContentLimits
import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.ParentRules
import com.dialbird.app.data.config.ParentalGate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D-44: Block adult content / Maximum rating are settable choices and travel in backups. */
class V343ParentalContentLimitsTest {

    private fun export(limits: BackupParentalContentLimits?): String = ConfigBackupCodec.exportJson(
        sources = emptyList(),
        secretProvider = InMemorySecretStore(),
        favoriteIds = emptyList(),
        groupPrefs = emptyList(),
        myTeams = emptyList(),
        settings = BackupPlaybackSettings(),
        includeCredentials = false,
        parentalContentLimits = limits,
    )

    @Test
    fun maxRatingChoicesAreRecognisedCeilingsInStrictnessOrder() {
        assertEquals(listOf("G", "PG", "PG-13", "R"), ParentalGate.MAX_RATING_CHOICES)
        for (choice in ParentalGate.MAX_RATING_CHOICES) {
            assertEquals(choice, ParentalGate.normalizeMaxRatingChoice(choice))
        }
        val pg = ParentRules(enabled = true, unlocked = false, maxRating = "PG")
        assertTrue(ParentalGate.allowsRating("TV-PG", pg))
        assertFalse(ParentalGate.allowsRating("PG-13", pg))
        assertFalse(ParentalGate.allowsRating("TV-MA", ParentRules(enabled = true, maxRating = "PG-13")))
        assertTrue(ParentalGate.allowsRating("TV-14", ParentRules(enabled = true, maxRating = "PG-13")))
    }

    @Test
    fun normalizationRoundsTowardTheStricterChoice() {
        assertNull(ParentalGate.normalizeMaxRatingChoice(null))
        assertNull(ParentalGate.normalizeMaxRatingChoice("  "))
        assertEquals("PG", ParentalGate.normalizeMaxRatingChoice("TV-PG"))
        assertEquals("PG-13", ParentalGate.normalizeMaxRatingChoice("TV-14"))
        assertEquals("R", ParentalGate.normalizeMaxRatingChoice("TV-MA"))
        assertEquals("G", ParentalGate.normalizeMaxRatingChoice("TV-Y7"))
        assertEquals("G", ParentalGate.normalizeMaxRatingChoice("not-a-rating"))
    }

    @Test
    fun backupCarriesContentLimitsAndOldBackupsCarryNone() {
        val decoded = ConfigBackupCodec.decodeJson(export(BackupParentalContentLimits(blockAdult = true, maxRating = "TV-14")))
        assertEquals(BackupParentalContentLimits(blockAdult = true, maxRating = "PG-13"), decoded.parentalContentLimits)

        // Explicit "no limits" must survive encodeDefaults = false so a restore can tell it from an old backup.
        val cleared = ConfigBackupCodec.decodeJson(export(BackupParentalContentLimits(blockAdult = false, maxRating = null)))
        assertEquals(BackupParentalContentLimits(blockAdult = false, maxRating = null), cleared.parentalContentLimits)

        val legacy = ConfigBackupCodec.decodeJson(export(null))
        assertNull(legacy.parentalContentLimits)
        assertFalse("parentalContentLimits" in export(null))
    }
}
