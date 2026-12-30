package com.dialbird.app.family

import android.content.SharedPreferences
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import com.dialbird.app.data.config.ParentalControls
import com.dialbird.app.data.config.ParentalLockoutPolicy
import com.dialbird.app.vm.ProfileController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class AgeResult { INVALID, LOCAL, ADULT }

/** No default year, no birth date in saved state, preferences, analytics or logs.
 * Use completed years only since the exact date of birth is deliberately unknown. */
internal fun classifyBirthYear(input: String, currentYear: Int): AgeResult {
    if (input.length != 4 || !input.all { it in '0'..'9' }) return AgeResult.INVALID
    val year = input.toInt()
    return when {
        year !in currentYear - 125..currentYear -> AgeResult.INVALID
        currentYear - year <= 18 -> AgeResult.LOCAL
        else -> AgeResult.ADULT
    }
}

internal class FamilySession : ViewModel() {
    // Configuration changes retain the gate result. Process death, task removal or a
    // fresh intent in another task cannot use an extra or saved state to grant access.
    var adult = false
    // The gate also protects Choices, PIN setup and Manage before opening the main app.
    var gateAuthorized = false
    var checkingPin = false
    val requiresTimeout get() = adult || gateAuthorized || checkingPin

    fun canManage(now: Long): Boolean = gateAuthorized && !stale(now)
    var pendingLaunch = false
    var stoppedAt: Long? = null

    fun stale(now: Long): Boolean = stoppedAt?.let { now < it || now - it >= 120_000L } == true
}

internal enum class PinResult { GRANTED, RETRY, LOCKED, ERROR }

internal class FamilyLock(
    private val prefs: SharedPreferences,
    private val elapsed: () -> Long = defaultElapsedMs,
    private val wall: () -> Long = System::currentTimeMillis,
    private val bootCount: () -> Int = defaultBootCount,
) {
    private companion object {
        const val HASH = "family.pin_verifier"
        const val FAILS = "family.pin_failures"
        const val UNTIL = "family.pin_retry"
        const val UNTIL_ELAPSED = "family.pin_retry_elapsed"
        const val UNTIL_BOOT = "family.pin_retry_boot"
        const val LOCKOUT_MS = 60_000L
        val mutex = Mutex()
        val defaultElapsedMs: () -> Long = {
            runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
        }
        val defaultBootCount: () -> Int = {
            ParentalControls.defaultBootCountProvider?.invoke() ?: -1
        }
    }

    val configured get() = prefs.contains(HASH)

    suspend fun check(pin: String, enrolling: Boolean): PinResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = wall()
            val uptime = elapsed()
            val boot = bootCount()
            val eval = ParentalLockoutPolicy.evaluateLockout(
                nowMs = now,
                uptimeMs = uptime,
                boot = boot,
                retryEndElapsedMs = prefs.getLong(UNTIL_ELAPSED, 0L),
                storedRetryBoot = prefs.getInt(UNTIL_BOOT, -2),
                retryWallMs = prefs.getLong(UNTIL, 0L),
                activeLockoutMs = LOCKOUT_MS,
            )
            if (eval.waitMs > 0L) {
                if (eval.shouldUpdateElapsedAnchor) {
                    val boundedEnd = (uptime + eval.waitMs).coerceAtLeast(1L)
                    prefs.edit()
                        .putLong(UNTIL_ELAPSED, boundedEnd)
                        .putInt(UNTIL_BOOT, boot)
                        .commit()
                }
                return@withLock PinResult.LOCKED
            } else if (eval.shouldClearExpired) {
                prefs.edit()
                    .remove(UNTIL)
                    .remove(UNTIL_ELAPSED)
                    .putInt(UNTIL_BOOT, boot)
                    .commit()
            }
            if (pin.length !in 4..8 || !pin.all { it in '0'..'9' }) return@withLock PinResult.RETRY
            val verifier = prefs.getString(HASH, null)
            if (enrolling != (verifier == null)) return@withLock PinResult.ERROR
            val editor = prefs.edit()
            if (verifier == null) {
                editor.putString(HASH, ProfileController.hashPin(pin))
            } else if (!ProfileController.verifyPinHash(pin, verifier)) {
                val failWall = wall()
                val failUptime = elapsed()
                val failBoot = bootCount()
                val attempts = prefs.getInt(FAILS, 0) + 1
                val blocked = attempts >= 5
                editor.putInt(FAILS, if (blocked) 0 else attempts)
                if (blocked) {
                    editor.putLong(UNTIL, failWall + LOCKOUT_MS)
                    editor.putLong(UNTIL_ELAPSED, (failUptime + LOCKOUT_MS).coerceAtLeast(1L))
                    editor.putInt(UNTIL_BOOT, failBoot)
                }
                editor.commit()
                return@withLock if (blocked) PinResult.LOCKED else PinResult.RETRY
            }
            if (editor.remove(FAILS).remove(UNTIL).remove(UNTIL_ELAPSED).remove(UNTIL_BOOT).commit()) {
                PinResult.GRANTED
            } else {
                PinResult.ERROR
            }
        }
    }
}
