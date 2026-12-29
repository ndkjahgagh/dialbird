package com.dialbird.app.family

import android.content.SharedPreferences
import androidx.lifecycle.ViewModel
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
    var pendingLaunch = false
    var stoppedAt: Long? = null

    fun stale(now: Long): Boolean = stoppedAt?.let { now < it || now - it >= 120_000L } == true
}

internal enum class PinResult { GRANTED, RETRY, LOCKED, ERROR }

internal class FamilyLock(private val prefs: SharedPreferences) {
    private companion object {
        const val HASH = "family.pin_verifier"
        const val FAILS = "family.pin_failures"
        const val UNTIL = "family.pin_retry"
        val mutex = Mutex()
    }

    val configured get() = prefs.contains(HASH)

    suspend fun check(pin: String, enrolling: Boolean): PinResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            val now = System.currentTimeMillis()
            if (prefs.getLong(UNTIL, 0) > now) return@withLock PinResult.LOCKED
            if (pin.length !in 4..8 || !pin.all { it in '0'..'9' }) return@withLock PinResult.RETRY
            val verifier = prefs.getString(HASH, null)
            if (enrolling != (verifier == null)) return@withLock PinResult.ERROR
            val editor = prefs.edit()
            if (verifier == null) {
                editor.putString(HASH, ProfileController.hashPin(pin))
            } else if (!ProfileController.verifyPinHash(pin, verifier)) {
                val attempts = prefs.getInt(FAILS, 0) + 1
                val blocked = attempts >= 5
                editor.putInt(FAILS, if (blocked) 0 else attempts)
                if (blocked) editor.putLong(UNTIL, now + 60_000L)
                editor.commit()
                return@withLock if (blocked) PinResult.LOCKED else PinResult.RETRY
            }
            if (editor.remove(FAILS).remove(UNTIL).commit()) PinResult.GRANTED else PinResult.ERROR
        }
    }
}
