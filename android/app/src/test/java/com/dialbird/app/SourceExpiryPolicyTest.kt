package com.dialbird.app

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.LanOnboardingServer
import com.dialbird.app.data.config.SourceExpiryPolicy
import com.dialbird.app.data.config.SourceExpiryStatus
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.WebSourceSubmission
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.testing.DialbirdGlobalStateRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.ZoneId
import java.util.Locale
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toKotlinTimeZone

class SourceExpiryPolicyTest {

    @get:Rule
    val globalState = DialbirdGlobalStateRule()

    @Test
    fun parseIsoDateRejectsInvalidCalendarDatesAndOutOfRangeYears() {
        assertEquals(LocalDate(2028, 2, 29), SourceExpiryPolicy.parseIsoDate("2028-02-29"))
        assertEquals(LocalDate(2000, 1, 1), SourceExpiryPolicy.parseIsoDate(" 2000-01-01 "))
        assertEquals(LocalDate(2100, 12, 31), SourceExpiryPolicy.parseIsoDate("2100-12-31"))

        // Strict calendar validation: reject non-leap Feb 29, Feb 30, Apr 31, bad formats, out-of-range years
        assertNull(SourceExpiryPolicy.parseIsoDate("2026-02-29"))
        assertNull(SourceExpiryPolicy.parseIsoDate("2026-02-30"))
        assertNull(SourceExpiryPolicy.parseIsoDate("2026-04-31"))
        assertNull(SourceExpiryPolicy.parseIsoDate("2026-13-01"))
        assertNull(SourceExpiryPolicy.parseIsoDate("2026-00-10"))
        assertNull(SourceExpiryPolicy.parseIsoDate("1999-12-31"))
        assertNull(SourceExpiryPolicy.parseIsoDate("2101-01-01"))
        assertNull(SourceExpiryPolicy.parseIsoDate("2026/05/01"))
        assertNull(SourceExpiryPolicy.parseIsoDate("2026-5-1"))
        assertNull(SourceExpiryPolicy.parseIsoDate(""))
        assertNull(SourceExpiryPolicy.parseIsoDate("not-a-date"))
    }

    @Test
    fun endOfDayConversionRoundTripsAcrossTimezonesAndArabicDefaultLocale() {
        val originalLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("ar-EG"))
            val zones = listOf(
                ZoneId.of("UTC"),
                ZoneId.of("America/New_York"),
                ZoneId.of("Pacific/Kiritimati"),
                ZoneId.of("Pacific/Pago_Pago"),
            )
            val dates = listOf("2000-01-01", "2026-12-31", "2028-02-29", "2100-12-31")
            for (zone in zones) {
                for (iso in dates) {
                    val ktxZone = zone.toKotlinTimeZone()
                    val epochSec = SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec(iso, ktxZone)
                    assertNotNull("Expected valid epoch for $iso in $zone", epochSec)
                    assertNotNull("Sanitizer must preserve $iso in $zone", SourceExpiryPolicy.sanitizeEpochSec(epochSec))
                    val roundTripped = SourceExpiryPolicy.formatEpochSecToIsoDate(epochSec, ktxZone)
                    assertEquals("Round-trip mismatch for $iso in $zone", iso, roundTripped)
                    assertTrue(
                        "ISO output must always use ASCII digits even under Arabic default locale",
                        roundTripped.all { it in '0'..'9' || it == '-' },
                    )
                }
            }
        } finally {
            Locale.setDefault(originalLocale)
        }
    }

    @Test
    fun effectiveExpiryGivesPrecedenceToManualAndFallsBackToProvider() {
        val providerExp = SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec("2027-06-30", TimeZone.UTC)!!
        val manualExp = SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec("2026-12-15", TimeZone.UTC)!!

        // Manual override takes priority over provider-detected expiry
        assertEquals(manualExp, SourceExpiryPolicy.effectiveExpiryEpochSec(manualExp, providerExp))
        assertTrue(SourceExpiryPolicy.isManualOverride(manualExp))

        // Clearing manual expiry cleanly reverts to provider expiry
        assertEquals(providerExp, SourceExpiryPolicy.effectiveExpiryEpochSec(null, providerExp))
        assertFalse(SourceExpiryPolicy.isManualOverride(null))

        // Out-of-bounds manual expiry is sanitized away and falls back to provider
        assertEquals(providerExp, SourceExpiryPolicy.effectiveExpiryEpochSec(-5L, providerExp))
        assertFalse(SourceExpiryPolicy.isManualOverride(-5L))

        // Neither set -> null
        assertNull(SourceExpiryPolicy.effectiveExpiryEpochSec(null, null))
        assertNull(SourceExpiryPolicy.effectiveExpiryEpochSec(null, 0L))
    }

    @Test
    fun classifyHonorsExactBoundaries() {
        val expiry = 1_800_000_000L
        assertEquals(SourceExpiryStatus.NONE, SourceExpiryPolicy.classify(null, nowEpochSec = expiry))
        assertEquals(SourceExpiryStatus.NONE, SourceExpiryPolicy.classify(0L, nowEpochSec = expiry))
        assertEquals(SourceExpiryStatus.EXPIRED, SourceExpiryPolicy.classify(expiry, nowEpochSec = expiry))
        assertEquals(SourceExpiryStatus.EXPIRED, SourceExpiryPolicy.classify(expiry, nowEpochSec = expiry + 1L))
        assertEquals(SourceExpiryStatus.EXPIRING_SOON, SourceExpiryPolicy.classify(expiry, nowEpochSec = expiry - 1L))
        assertEquals(
            SourceExpiryStatus.EXPIRING_SOON,
            SourceExpiryPolicy.classify(expiry, nowEpochSec = expiry - SourceExpiryPolicy.EXPIRING_SOON_WINDOW_SEC),
        )
        assertEquals(
            SourceExpiryStatus.ACTIVE,
            SourceExpiryPolicy.classify(expiry, nowEpochSec = expiry - SourceExpiryPolicy.EXPIRING_SOON_WINDOW_SEC - 1L),
        )
    }

    @Test
    fun presetDateIsoComputesOffsetsAndClampsAtMaxYear() {
        assertEquals("2026-12-27", SourceExpiryPolicy.presetDateIso(LocalDate(2026, 11, 27), days = 30))
        assertEquals("2027-02-25", SourceExpiryPolicy.presetDateIso(LocalDate(2026, 11, 27), days = 90))
        assertEquals("2027-05-27", SourceExpiryPolicy.presetDateIso(LocalDate(2026, 11, 27), months = 6))
        assertEquals("2027-11-27", SourceExpiryPolicy.presetDateIso(LocalDate(2026, 11, 27), months = 12))
        assertEquals("2100-12-31", SourceExpiryPolicy.presetDateIso(LocalDate(2100, 10, 1), months = 12))
    }

    @Test
    fun backupCodecAndStartupCachePreserveManualExpiryEpochSec() {
        val manualExp = SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec("2027-08-15", TimeZone.UTC)!!
        val providerExp = SourceExpiryPolicy.parseIsoDateToEndOfDayEpochSec("2027-12-31", TimeZone.UTC)!!
        val source = PlaylistSourceEntity(
            id = "src_exp_1",
            name = "Seasonal M3U",
            sourceType = "M3U_PLAYLIST",
            classificationMode = "RAW_PROVIDER_SMART_FILTER",
            accountExpiryEpochSec = providerExp,
            manualExpiryEpochSec = manualExp,
        )

        // StartupCatalogCache round-trip
        val snapshot = StartupCatalogCache.buildSnapshot(
            sources = listOf(source),
            visibleChannels = emptyList(),
            buckets = emptyList(),
            favoriteOrderIds = emptyList(),
            recentChannelIds = emptyList(),
            nowEpochSec = 1_750_000_000L,
        )
        val decodedSnapshot = StartupCatalogCache.decode(StartupCatalogCache.encode(snapshot))
        assertNotNull(decodedSnapshot)
        val restoredFromCache = StartupCatalogCache.toSourceEntities(decodedSnapshot!!).single()
        assertEquals(manualExp, restoredFromCache.manualExpiryEpochSec)
        assertEquals(providerExp, restoredFromCache.accountExpiryEpochSec)

        // ConfigBackupCodec sanitized round-trip (non-secret metadata is preserved safely)
        val secretsProvider = object : SourceSecretProvider {
            override fun getSecrets(sourceId: String): SourceSecrets = SourceSecrets(playlistUrl = "https://example.com/list.m3u")
            override fun setSecrets(sourceId: String, secrets: SourceSecrets) = Unit
            override fun deleteSecrets(sourceId: String) = Unit
            override fun allSecrets(): Map<String, SourceSecrets> = mapOf(source.id to getSecrets(source.id))
        }
        val exported = ConfigBackupCodec.exportJson(
            sources = listOf(source),
            secretProvider = secretsProvider,
            favoriteIds = emptyList(),
            groupPrefs = emptyList(),
            myTeams = emptyList(),
            settings = BackupPlaybackSettings(),
            includeCredentials = false,
        )
        assertFalse("Manual expiry must not be flagged as sensitive secret", ConfigBackupCodec.containsSensitiveSecrets(exported))
        val parsedBackup = ConfigBackupCodec.decodeJson(exported)
        assertEquals(manualExp, parsedBackup.sources.single().manualExpiryEpochSec)
    }

    @Test
    fun lanOnboardingLengthCheckAcceptsValidExpiryAndRejectsOversizedExpiry() {
        val server = LanOnboardingServer(
            onAddSource = { _, _ -> "ok" },
            onImportBackupJson = { "ok" },
        )
        assertNull(server.validateSubmissionFieldLengths(WebSourceSubmission(name = "Test", manualExpiryDate = "2027-12-31")))
        assertNotNull(server.validateSubmissionFieldLengths(WebSourceSubmission(name = "Test", manualExpiryDate = "9".repeat(600))))
    }
}
