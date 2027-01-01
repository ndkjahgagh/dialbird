package com.dialbird.app.data.config

import com.dialbird.app.data.db.PlaylistSourceEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.Serializable

/** Platform-agnostic onboarding server contract consumed by `:core-vm` `LanOnboardingController`. */
interface LanOnboardingEndpoint {
    val isRunning: Boolean
    val currentGeneration: Long
    val boundHostIp: String
    val activePin: String
    val certificateFingerprint: String
    fun setDefaultLanguage(langTag: String)
    fun start(
        scope: CoroutineScope,
        port: Int = LanOnboardingDefaults.DEFAULT_PORT,
        bindHostIp: String? = null,
        langTag: String? = null,
        cloneExportMode: Boolean = false,
        cloneIncludeCredentials: Boolean = false,
    ): Int
    /** Separate listener mode. Platforms without a remote host must never fall back to setup. */
    fun startPhoneRemote(scope: CoroutineScope, bindHostIp: String, langTag: String, session: LanPhoneSession): Int =
        error("Phone remote unavailable")
    fun stop(notifyTimeout: Boolean = false)
    fun stopIfGeneration(expectedGen: Long, notifyTimeout: Boolean = false)
}

/** Per-listener callbacks. Pairing never grants access to setup, editing or backups. */
class LanPhoneSession(
    val page: String,
    val pair: suspend () -> Boolean,
    val command: suspend (String) -> String?,
    val disconnect: () -> Unit,
)

@Serializable
data class WebSourceSubmission(
    val name: String = "",
    val preset: String = "xtream",
    val portalUrl: String = "",
    val portalMac: String = "",
    val portalUser: String = "",
    val portalPassword: String = "",
    val playlistUrl: String = "",
    val epgUrl: String = "",
    val exportHeaderName: String = "",
    val exportHeaderValue: String = "",
    val xtreamBaseUrl: String = "",
    val xtreamBackupBaseUrl: String = "",
    val xtreamUsername: String = "",
    val xtreamPassword: String = "",
    val classificationMode: String = "RAW_PROVIDER_SMART_FILTER",
    val maxConnections: Int = 1,
    val includeUnmatchedGroups: Boolean = false,
    val includeSportsReplayVod: Boolean = false,
    val userAgent: String = "",
    val hdhomerunHost: String = "",
    val manualExpiryDate: String = "",
    // preset "dispatcharr": XC credentials (optional, both or neither) travel in xtreamUsername/xtreamPassword.
    val dispatcharrUrl: String = "",
    val dispatcharrProfile: String = "",
    val autoConnections: Boolean = false,
) {
    override fun toString(): String = "WebSourceSubmission([redacted])"
}

/** Outcome of mapping a phone-form [WebSourceSubmission] to a source entity + secrets (pure, no I/O). */
sealed class SourceSubmissionBuild {
    data class Ok(val entity: PlaylistSourceEntity, val secrets: SourceSecrets) : SourceSubmissionBuild()
    data class Rejected(val error: String) : SourceSubmissionBuild()
}

@Serializable
data class WebJellyfinSubmission(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
) {
    override fun toString(): String = "WebJellyfinSubmission([redacted])"
}

@Serializable
data class WebSmbSubmission(
    val enabled: Boolean = true,
    val host: String = "",
    val share: String = "",
    val subdir: String = "Dialbird",
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val allowUnencryptedSmb2Fallback: Boolean = false,
) {
    override fun toString(): String = "WebSmbSubmission([redacted])"
}

data class PinCheckResult(
    val ok: Boolean,
    val httpStatus: Int = 200,
    val errorCode: String = "",
    val message: String = "",
    val shouldStopSession: Boolean = false,
)

object LanOnboardingDefaults {
    const val DEFAULT_PORT = 8787
    const val WAIT_PLACEHOLDER = "{wait}"

    val SUPPORTED_LANGUAGES: List<Pair<String, String>> = listOf(
        "en" to "English",
        "es" to "Español",
        "zh-CN" to "简体中文",
        "hi" to "हिन्दी",
        "ar" to "العربية",
        "pt-BR" to "Português (Brasil)",
        "fr" to "Français",
    )

    fun lockoutWaitLabel(lang: String?, retryAfterMs: Long): String {
        val seconds = ((retryAfterMs.coerceAtLeast(0L) + 999L) / 1000L).coerceAtLeast(1L)
        val useMinutes = seconds > 90L
        val minutes = (seconds + 59L) / 60L
        return when (normalizeLanguageTag(lang) ?: "en") {
            "es" -> if (useMinutes) "$minutes min" else "$seconds s"
            "zh-CN" -> if (useMinutes) "$minutes 分钟" else "$seconds 秒"
            "hi" -> if (useMinutes) "$minutes मिनट" else "$seconds सेकंड"
            "ar" -> if (useMinutes) arabicCount(minutes, "دقيقة واحدة", "دقيقتين", "دقائق", "دقيقة")
                else arabicCount(seconds, "ثانية واحدة", "ثانيتين", "ثوانٍ", "ثانية")
            "pt-BR" -> if (useMinutes) "$minutes min" else "$seconds s"
            "fr" -> if (useMinutes) "$minutes min" else "$seconds s"
            else -> if (useMinutes) "$minutes min" else "${seconds}s"
        }
    }

    private fun arabicCount(n: Long, one: String, two: String, plural3to10: String, singular11Plus: String): String =
        when {
            n == 1L -> one
            n == 2L -> two
            n in 3L..10L -> "$n $plural3to10"
            else -> "$n $singular11Plus"
        }

    fun pinLockoutMessage(template: String, lang: String?, retryAfterMs: Long): String =
        template.replace(WAIT_PLACEHOLDER, lockoutWaitLabel(lang, retryAfterMs))

    fun normalizeLanguageTag(raw: String?): String? {
        val clean = raw?.trim()?.replace('_', '-')?.lowercase() ?: return null
        if (clean.isEmpty()) return null
        return when {
            clean == "en" || clean.startsWith("en-") -> "en"
            clean == "es" || clean.startsWith("es-") -> "es"
            clean == "zh" || clean.startsWith("zh-") -> "zh-CN"
            clean == "hi" || clean.startsWith("hi-") -> "hi"
            clean == "ar" || clean.startsWith("ar-") -> "ar"
            clean == "pt" || clean.startsWith("pt-") -> "pt-BR"
            clean == "fr" || clean.startsWith("fr-") -> "fr"
            else -> null
        }
    }
}
