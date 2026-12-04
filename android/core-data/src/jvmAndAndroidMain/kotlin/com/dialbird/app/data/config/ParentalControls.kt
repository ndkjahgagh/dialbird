package com.dialbird.app.data.config

import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.platformElapsedRealtimeMs
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

interface ParentalUserMessageException

class ParentalLockoutException(message: String) :
    IllegalStateException(message),
    ParentalUserMessageException

class ParentalPinFormatException(message: String) :
    IllegalArgumentException(message),
    ParentalUserMessageException

data class ParentRules(
    val enabled: Boolean = false,
    val unlocked: Boolean = false,
    val channels: Set<String> = emptySet(),
    val groups: Set<String> = emptySet(),
    val lockReplays: Boolean = false,
) {
    val restricted get() = enabled && !unlocked
    fun blocks(id: String, group: String, identity: String) =
        restricted && (id in channels || group in groups || (identity.isNotEmpty() && "feed:$identity" in channels))
    fun allows(channel: ChannelEntity) = !blocks(channel.channelId, channel.bucket, channel.canonicalKey)
}

interface ParentalControlsMessageResolver {
    fun alreadyEnabled(): String
    fun pinDigitRequirement(): String
    fun tryAgainSeconds(seconds: Int): String
}

object DefaultParentalMessageResolver : ParentalControlsMessageResolver {
    override fun alreadyEnabled(): String = "Parental Controls is already enabled. Verify or disable the existing PIN first."
    override fun pinDigitRequirement(): String = "PIN must be 4 to 8 digits"
    override fun tryAgainSeconds(seconds: Int): String =
        if (seconds == 1) "Try again in 1 second" else "Try again in $seconds seconds"
}

class ParentalControls(
    private val prefs: PreferencesStore,
    private val elapsed: () -> Long = ::platformElapsedRealtimeMs,
    private val wall: () -> Long = System::currentTimeMillis,
    private val bootCount: () -> Int = { -1 },
    private val messageResolver: ParentalControlsMessageResolver = DefaultParentalMessageResolver,
) {
    fun rules(unlocked: Boolean = false) = ParentRules(
        prefs.contains("verifier"),
        unlocked,
        prefs.getStringSet("channels", emptySet()).toSet(),
        prefs.getStringSet("groups", emptySet()).toSet(),
        prefs.getBoolean("replays", false),
    )

    @Synchronized fun setPin(pin: String) {
        if (prefs.contains("verifier")) {
            throw ParentalLockoutException(messageResolver.alreadyEnabled())
        }
        if (!PIN_RE.matches(pin)) {
            throw ParentalPinFormatException(messageResolver.pinDigitRequirement())
        }
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        check(
            prefs.edit(commit = true) {
                putString("salt", encode(salt))
                putString("verifier", encode(derive(pin, salt)))
                remove("attempts")
                remove("retry")
                remove("retryElapsed")
                remove("retryBoot")
                remove("lockoutLevel")
                remove("lockoutDurationMs")
            },
        )
    }

    @Synchronized fun verify(pin: String): Boolean {
        val now = wall()
        val uptime = elapsed()
        val boot = bootCount()
        val retryEnd = prefs.getLong("retryElapsed", 0L)
        val sameBoot = prefs.getInt("retryBoot", -2) == boot
        val activeLockoutMs = prefs.getLong("lockoutDurationMs", LOCKOUT_DURATIONS_MS[0])
            .coerceIn(LOCKOUT_DURATIONS_MS[0], MAX_LOCKOUT_MS)
        val wait = when {
            retryEnd == 0L -> (prefs.getLong("retry", 0L) - now).coerceIn(0L, activeLockoutMs)
            sameBoot -> retryEnd - uptime
            else -> activeLockoutMs - uptime
        }
        if (wait > 0L) {
            // Migrate a legacy wall-clock delay or bind a cross-boot lockout to THIS boot only.
            if (retryEnd == 0L || !sameBoot) {
                val boundedEnd = if (retryEnd == 0L) uptime + wait else activeLockoutMs
                check(
                    prefs.edit(commit = true) {
                        putLong("retryElapsed", boundedEnd)
                        putInt("retryBoot", boot)
                    },
                )
            }
            val secs = ((wait + 999L) / 1000L).toInt().coerceAtLeast(1)
            throw ParentalLockoutException(messageResolver.tryAgainSeconds(secs))
        } else if (retryEnd != 0L && !sameBoot) {
            check(
                prefs.edit(commit = true) {
                    putLong("retryElapsed", 0L)
                    putLong("retry", 0L)
                    putInt("retryBoot", boot)
                },
            )
        }
        val salt = prefs.getString("salt", null) ?: return false
        val hash = prefs.getString("verifier", null) ?: return false
        val matches = PIN_RE.matches(pin) && MessageDigest.isEqual(
            Base64.getDecoder().decode(hash),
            derive(pin, Base64.getDecoder().decode(salt)),
        )
        if (matches) {
            // Reset attempts and escalating lockout level ONLY on valid PIN verification.
            check(
                prefs.edit(commit = true) {
                    putInt("attempts", 0)
                    putInt("lockoutLevel", 0)
                    putLong("lockoutDurationMs", 0L)
                    putLong("retry", 0L)
                    putLong("retryElapsed", 0L)
                    putInt("retryBoot", boot)
                },
            )
            return true
        }
        val count = prefs.getInt("attempts", 0) + 1
        if (count >= 5) {
            val nextLevel = (prefs.getInt("lockoutLevel", 0) + 1).coerceAtMost(LOCKOUT_DURATIONS_MS.size)
            val durationMs = LOCKOUT_DURATIONS_MS[nextLevel - 1]
            check(
                prefs.edit(commit = true) {
                    putInt("attempts", 0)
                    putInt("lockoutLevel", nextLevel)
                    putLong("lockoutDurationMs", durationMs)
                    putLong("retry", now + durationMs)
                    putLong("retryElapsed", uptime + durationMs)
                    putInt("retryBoot", boot)
                },
            )
        } else {
            check(
                prefs.edit(commit = true) {
                    putInt("attempts", count)
                    putLong("retry", 0L)
                    putLong("retryElapsed", 0L)
                    putInt("retryBoot", boot)
                },
            )
        }
        return false
    }

    @Synchronized fun save(rules: ParentRules) {
        prefs.edit(commit = false) {
            putStringSet("channels", rules.channels)
            putStringSet("groups", rules.groups)
            putBoolean("replays", rules.lockReplays)
        }
    }

    @Synchronized fun disable() {
        check(prefs.edit(commit = true) { clear() })
    }

    private fun encode(data: ByteArray) = Base64.getEncoder().encodeToString(data)
    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 210_000, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    companion object {
        private val PIN_RE = Regex("[0-9]{4,8}")
        private val LOCKOUT_DURATIONS_MS = longArrayOf(60_000L, 5 * 60_000L, 30 * 60_000L)
        private val MAX_LOCKOUT_MS = LOCKOUT_DURATIONS_MS.last()
    }
}
