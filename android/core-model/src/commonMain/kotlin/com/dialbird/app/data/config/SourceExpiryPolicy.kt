package com.dialbird.app.data.config

import kotlin.time.Clock
import kotlinx.datetime.DateTimeUnit
import kotlin.time.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime

object SourceExpiryPolicy {
    const val MIN_YEAR: Int = 2000
    const val MAX_YEAR: Int = 2100
    const val EXPIRING_SOON_WINDOW_DAYS: Long = 7L
    const val EXPIRING_SOON_WINDOW_SEC: Long = EXPIRING_SOON_WINDOW_DAYS * 86_400L

    // Exact UTC bounds covering 2000-01-01..2100-12-31 in every IANA timezone (UTC-12..UTC+14).
    const val MIN_VALID_EPOCH_SEC: Long = 946_634_400L // 2000-01-01T00:00:00+14:00
    const val MAX_VALID_EPOCH_SEC: Long = 4_134_023_999L // 2100-12-31T23:59:59-12:00

    private val ISO_DATE_REGEX = Regex("""^(\d{4})-(\d{2})-(\d{2})$""")

    fun sanitizeEpochSec(epochSec: Long?): Long? {
        if (epochSec == null) return null
        if (epochSec in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC) return epochSec
        // Normalize millisecond epoch timestamps emitted by some providers into epoch seconds.
        val asSec = epochSec / 1_000L
        if (asSec in MIN_VALID_EPOCH_SEC..MAX_VALID_EPOCH_SEC) return asSec
        return null
    }

    fun isManualOverride(manualExpiryEpochSec: Long?): Boolean =
        sanitizeEpochSec(manualExpiryEpochSec) != null

    fun effectiveExpiryEpochSec(
        manualExpiryEpochSec: Long?,
        providerExpiryEpochSec: Long?,
    ): Long? = sanitizeEpochSec(manualExpiryEpochSec) ?: sanitizeEpochSec(providerExpiryEpochSec)

    fun parseIsoDate(raw: String): LocalDate? {
        val match = ISO_DATE_REGEX.matchEntire(raw.trim()) ?: return null
        val year = match.groupValues[1].toIntOrNull() ?: return null
        val month = match.groupValues[2].toIntOrNull() ?: return null
        val day = match.groupValues[3].toIntOrNull() ?: return null
        if (year !in MIN_YEAR..MAX_YEAR) return null
        return runCatching { LocalDate(year, month, day) }.getOrNull()
    }

    fun parseIsoDateToEndOfDayEpochSec(
        raw: String,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
    ): Long? {
        val date = parseIsoDate(raw) ?: return null
        return LocalDateTime(date.year, date.month, date.day, 23, 59, 59)
            .toInstant(timeZone)
            .epochSeconds
    }

    fun formatLocalDateIso(date: LocalDate): String {
        val y = date.year.toString().padStart(4, '0')
        val m = date.month.number.toString().padStart(2, '0')
        val d = date.day.toString().padStart(2, '0')
        return "$y-$m-$d"
    }

    fun formatEpochSecToIsoDate(
        epochSec: Long?,
        timeZone: TimeZone = TimeZone.currentSystemDefault(),
    ): String {
        val valid = sanitizeEpochSec(epochSec) ?: return ""
        val date = Instant.fromEpochSeconds(valid).toLocalDateTime(timeZone).date
        return formatLocalDateIso(date)
    }

    fun presetDateIso(
        today: LocalDate,
        months: Long = 0L,
        days: Long = 0L,
    ): String {
        val maxDate = LocalDate(MAX_YEAR, 12, 31)
        val minDate = LocalDate(MIN_YEAR, 1, 1)
        val safeMonths = months.coerceIn(-100_000L, 100_000L).toInt()
        val safeDays = days.coerceIn(-100_000L, 100_000L).toInt()
        val afterMonths = if (safeMonths != 0) today.plus(safeMonths, DateTimeUnit.MONTH) else today
        val candidate = if (safeDays != 0) afterMonths.plus(safeDays, DateTimeUnit.DAY) else afterMonths
        val clamped = when {
            candidate > maxDate -> maxDate
            candidate < minDate -> minDate
            else -> candidate
        }
        return formatLocalDateIso(clamped)
    }

    fun classify(
        expiryEpochSec: Long?,
        nowEpochSec: Long = Clock.System.now().epochSeconds,
    ): SourceExpiryStatus {
        val target = sanitizeEpochSec(expiryEpochSec) ?: return SourceExpiryStatus.NONE
        val remainingSec = target - nowEpochSec
        return when {
            remainingSec <= 0L -> SourceExpiryStatus.EXPIRED
            remainingSec <= EXPIRING_SOON_WINDOW_SEC -> SourceExpiryStatus.EXPIRING_SOON
            else -> SourceExpiryStatus.ACTIVE
        }
    }
}
