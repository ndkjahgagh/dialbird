package com.dialbird.app.data.config

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

object SourceExpiryPolicy {
    const val MIN_YEAR: Int = 2000
    const val MAX_YEAR: Int = 2100
    const val EXPIRING_SOON_WINDOW_DAYS: Long = 7L
    const val EXPIRING_SOON_WINDOW_SEC: Long = EXPIRING_SOON_WINDOW_DAYS * 86_400L

    // Exact UTC bounds covering 2000-01-01..2100-12-31 in every IANA timezone (UTC-12..UTC+14).
    const val MIN_VALID_EPOCH_SEC: Long = 946_634_400L // 2000-01-01T00:00:00+14:00
    const val MAX_VALID_EPOCH_SEC: Long = 4_134_023_999L // 2100-12-31T23:59:59-12:00

    private val ISO_DATE_REGEX = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")

    fun sanitizeEpochSec(epochSec: Long?): Long? =
        epochSec?.takeIf { it in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC }

    fun isManualOverride(manualExpiryEpochSec: Long?): Boolean =
        sanitizeEpochSec(manualExpiryEpochSec) != null

    fun effectiveExpiryEpochSec(
        manualExpiryEpochSec: Long?,
        providerExpiryEpochSec: Long?,
    ): Long? = sanitizeEpochSec(manualExpiryEpochSec) ?: providerExpiryEpochSec?.takeIf { it > 0L }

    fun parseIsoDate(raw: String): LocalDate? {
        val match = ISO_DATE_REGEX.matchEntire(raw.trim()) ?: return null
        val year = match.groupValues[1].toIntOrNull() ?: return null
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        if (year !in MIN_YEAR..MAX_YEAR) return null
        return runCatching { LocalDate.of(year, month, day) }.getOrNull()
    }

    fun parseIsoDateToEndOfDayEpochSec(
        raw: String,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val date = parseIsoDate(raw) ?: return null
        return date.atTime(LocalTime.of(23, 59, 59)).atZone(zoneId).toEpochSecond()
    }

    fun formatLocalDateIso(date: LocalDate): String =
        String.format(Locale.ROOT, "%04d-%02d-%02d", date.year, date.monthValue, date.dayOfMonth)

    fun formatEpochSecToIsoDate(
        epochSec: Long?,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String {
        val valid = sanitizeEpochSec(epochSec) ?: return ""
        val date = Instant.ofEpochSecond(valid).atZone(zoneId).toLocalDate()
        return formatLocalDateIso(date)
    }

    fun presetDateIso(
        today: LocalDate,
        months: Long = 0L,
        days: Long = 0L,
    ): String {
        val maxDate = LocalDate.of(MAX_YEAR, 12, 31)
        val minDate = LocalDate.of(MIN_YEAR, 1, 1)
        val candidate = today.plusMonths(months).plusDays(days)
        val clamped = when {
            candidate.isAfter(maxDate) -> maxDate
            candidate.isBefore(minDate) -> minDate
            else -> candidate
        }
        return formatLocalDateIso(clamped)
    }

    fun classify(
        expiryEpochSec: Long?,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): SourceExpiryStatus {
        val target = expiryEpochSec?.takeIf { it > 0L } ?: return SourceExpiryStatus.NONE
        val remainingSec = target - nowEpochSec
        return when {
            remainingSec <= 0L -> SourceExpiryStatus.EXPIRED
            remainingSec <= EXPIRING_SOON_WINDOW_SEC -> SourceExpiryStatus.EXPIRING_SOON
            else -> SourceExpiryStatus.ACTIVE
        }
    }
}
