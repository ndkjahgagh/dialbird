package com.dialbird.app.data.config

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.dialbird.app.R
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.i18n.AppLocaleContext
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal interface ParentalUserMessageException

internal class ParentalLockoutException(message: String) :
    IllegalStateException(message),
    ParentalUserMessageException

internal class ParentalPinFormatException(message: String) :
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

internal class ParentalControls(
    context: Context,
    private val elapsed: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val wall: () -> Long = System::currentTimeMillis,
    private val bootCount: () -> Int = {
        android.provider.Settings.Global.getInt(
            (context.applicationContext ?: context).contentResolver,
            android.provider.Settings.Global.BOOT_COUNT,
            -1,
        )
    },
) {
    private val appContext = context.applicationContext ?: context
    // Read SharedPreferences from the passed context so ContextWrapper test harnesses stay isolated.
    private val prefs = context.getSharedPreferences("dialbird_parental", Context.MODE_PRIVATE)
    private fun localized() = AppLocaleContext.wrap(appContext)
    fun rules(unlocked: Boolean = false) = ParentRules(prefs.contains("verifier"), unlocked,
        prefs.getStringSet("channels", emptySet()).orEmpty().toSet(), prefs.getStringSet("groups", emptySet()).orEmpty().toSet(),
        prefs.getBoolean("replays", false))

    @Synchronized fun setPin(pin: String) {
        if (prefs.contains("verifier")) {
            throw ParentalLockoutException(localized().getString(R.string.parental_already_enabled))
        }
        if (!PIN_RE.matches(pin)) {
            throw ParentalPinFormatException(localized().getString(R.string.parental_pin_digit_requirement))
        }
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        check(prefs.edit().putString("salt", encode(salt)).putString("verifier", encode(derive(pin, salt)))
            .remove("attempts").remove("retry").remove("retryElapsed").remove("retryBoot")
            .remove("lockoutLevel").remove("lockoutDurationMs").commit())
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
                check(prefs.edit().putLong("retryElapsed", boundedEnd).putInt("retryBoot", boot).commit())
            }
            val secs = ((wait + 999L) / 1000L).toInt().coerceAtLeast(1)
            throw ParentalLockoutException(
                localized().resources.getQuantityString(R.plurals.parental_try_again_seconds, secs, secs)
            )
        } else if (retryEnd != 0L && !sameBoot) {
            check(prefs.edit().putLong("retryElapsed", 0L).putLong("retry", 0L).putInt("retryBoot", boot).commit())
        }
        val salt = prefs.getString("salt", null) ?: return false
        val hash = prefs.getString("verifier", null) ?: return false
        val matches = PIN_RE.matches(pin) && MessageDigest.isEqual(
            Base64.getDecoder().decode(hash), derive(pin, Base64.getDecoder().decode(salt)))
        if (matches) {
            // Reset attempts and escalating lockout level ONLY on valid PIN verification.
            check(
                prefs.edit()
                    .putInt("attempts", 0)
                    .putInt("lockoutLevel", 0)
                    .putLong("lockoutDurationMs", 0L)
                    .putLong("retry", 0L)
                    .putLong("retryElapsed", 0L)
                    .putInt("retryBoot", boot)
                    .commit()
            )
            return true
        }
        val count = prefs.getInt("attempts", 0) + 1
        if (count >= 5) {
            val nextLevel = (prefs.getInt("lockoutLevel", 0) + 1).coerceAtMost(LOCKOUT_DURATIONS_MS.size)
            val durationMs = LOCKOUT_DURATIONS_MS[nextLevel - 1]
            check(
                prefs.edit()
                    .putInt("attempts", 0)
                    .putInt("lockoutLevel", nextLevel)
                    .putLong("lockoutDurationMs", durationMs)
                    .putLong("retry", now + durationMs)
                    .putLong("retryElapsed", uptime + durationMs)
                    .putInt("retryBoot", boot)
                    .commit()
            )
        } else {
            check(
                prefs.edit()
                    .putInt("attempts", count)
                    .putLong("retry", 0L)
                    .putLong("retryElapsed", 0L)
                    .putInt("retryBoot", boot)
                    .commit()
            )
        }
        return false
    }

    @Synchronized fun save(rules: ParentRules) {
        prefs.edit().putStringSet("channels", rules.channels).putStringSet("groups", rules.groups)
            .putBoolean("replays", rules.lockReplays).apply()
    }
    @Synchronized fun disable() { check(prefs.edit().clear().commit()) }

    private fun encode(data: ByteArray) = Base64.getEncoder().encodeToString(data)
    private fun derive(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 210_000, 256)
        return try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    }

    companion object {
        private val PIN_RE = Regex("[0-9]{4,8}")
        private val LOCKOUT_DURATIONS_MS = longArrayOf(60_000L, 5 * 60_000L, 30 * 60_000L)
        private val MAX_LOCKOUT_MS = LOCKOUT_DURATIONS_MS.last()
    }
}

/**
 * P1-PAR-02: Binds Biometric Parental Unlock to an AndroidKeyStore AES-GCM key configured with
 * `setInvalidatedByBiometricEnrollment(true)` so any newly enrolled fingerprint/face invalidates
 * biometric unlock and forces PIN entry instead.
 */
internal interface BiometricKeyBackend {
    /** True when the enrolled biometric key alias exists. Must never create a key. */
    fun keyExists(): Boolean
    fun ensureKeyCreated()
    fun deleteKey()
    fun initEncryptCipher(): Cipher
}

internal object AndroidKeyStoreBiometricBackend : BiometricKeyBackend {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "dialbird_parental_bio_v1"

    override fun keyExists(): Boolean {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.containsAlias(KEY_ALIAS)
    }

    override fun ensureKeyCreated() {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (ks.containsAlias(KEY_ALIAS)) return
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        } else {
            @Suppress("DEPRECATION")
            builder.setUserAuthenticationValidityDurationSeconds(-1)
        }
        kg.init(builder.build())
        kg.generateKey()
    }

    override fun deleteKey() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
        }
    }

    override fun initEncryptCipher(): Cipher {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val key = ks.getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw KeyPermanentlyInvalidatedException("Biometric parental key missing")
        val cipher = Cipher.getInstance("${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher
    }
}

internal object ParentalBiometricKey {
    private val CHALLENGE_BYTES = "DIALBIRD_PARENTAL_UNLOCK".toByteArray(Charsets.UTF_8)

    fun enrollOrResetKey(backend: BiometricKeyBackend = AndroidKeyStoreBiometricBackend): Boolean = runCatching {
        backend.deleteKey()
        backend.ensureKeyCreated()
        true
    }.getOrDefault(false)

    fun deleteKey(backend: BiometricKeyBackend = AndroidKeyStoreBiometricBackend) {
        backend.deleteKey()
    }

    /**
     * Returns an initialized encrypt [Cipher] for the unlock prompt, or `null` when biometric unlock
     * cannot be used and the caller must fall back to PIN entry.
     *
     * Fails closed: this NEVER creates a key. Keys are only created by the explicit enrol flow
     * ([enrollOrResetKey]). If the alias is missing (keystore wiped, backup restored onto another
     * device, alias deleted) or the key was invalidated by a new biometric enrolment, any leftover
     * key material is deleted and [onInvalidated] is invoked so the caller clears
     * `biometric_parental_enabled` and requires the PIN (and an explicit re-enrol) from then on.
     * Silently re-creating the key here would let a newly enrolled fingerprint/face unlock parental
     * controls, defeating `setInvalidatedByBiometricEnrollment(true)`.
     */
    fun preparePromptCipher(
        backend: BiometricKeyBackend = AndroidKeyStoreBiometricBackend,
        onInvalidated: () -> Unit = {},
    ): Cipher? {
        return when (val decision = decidePromptCipher(backend)) {
            is PromptCipherDecision.Ready -> decision.cipher
            PromptCipherDecision.DisableBiometric -> {
                runCatching { backend.deleteKey() }
                onInvalidated()
                null
            }
            PromptCipherDecision.TransientFailure -> null
        }
    }

    internal sealed class PromptCipherDecision {
        data class Ready(val cipher: Cipher) : PromptCipherDecision()
        /** Key missing or permanently invalidated: biometric unlock must be turned off. */
        object DisableBiometric : PromptCipherDecision()
        /** Unexpected keystore error: fall back to PIN for this attempt only. */
        object TransientFailure : PromptCipherDecision()
    }

    /** Pure decision step for [preparePromptCipher]; never calls [BiometricKeyBackend.ensureKeyCreated]. */
    internal fun decidePromptCipher(backend: BiometricKeyBackend): PromptCipherDecision {
        val exists = try {
            backend.keyExists()
        } catch (_: Exception) {
            return PromptCipherDecision.TransientFailure
        }
        if (!exists) return PromptCipherDecision.DisableBiometric
        return try {
            PromptCipherDecision.Ready(backend.initEncryptCipher())
        } catch (_: KeyPermanentlyInvalidatedException) {
            PromptCipherDecision.DisableBiometric
        } catch (_: Exception) {
            PromptCipherDecision.TransientFailure
        }
    }

    fun verifyAuthenticatedCipher(cipher: Cipher?): Boolean {
        if (cipher == null) return false
        return runCatching { cipher.doFinal(CHALLENGE_BYTES).isNotEmpty() }.getOrDefault(false)
    }
}
