package com.dialbird.app.windows.agent

import com.dialbird.app.recording.Recording
import java.util.Locale

/**
 * Lightweight 7-locale notification string catalog for the headless `:dvr-agent` module (`L01`).
 * Mirrors the 7 app languages (`en`, `es`, `fr`, `pt-BR`, `zh-CN`, `hi`, `ar`) without pulling
 * Compose/Skiko dependencies into the background DVR daemon.
 */
internal data class DvrToastStrings(
    val savedTitle: String,
    val partialTitle: String,
    val failedTitle: String,
    val redactedBody: String,
    val lowSpaceWarning: String,
) {
    fun titleForStatus(status: String): String = when (status) {
        Recording.COMPLETE -> savedTitle
        Recording.PARTIAL -> partialTitle
        else -> failedTitle
    }

    companion object {
        const val PREF_APP_LANGUAGE_TAG = "app_language_tag"

        private val EN = DvrToastStrings(
            savedTitle = "Dialbird DVR Saved",
            partialTitle = "Dialbird DVR Saved (Partial)",
            failedTitle = "Dialbird DVR Failed",
            redactedBody = "Dialbird DVR",
            lowSpaceWarning = "Low disk space. Free space to keep recording.",
        )
        private val ES = DvrToastStrings(
            savedTitle = "Grabación DVR de Dialbird guardada",
            partialTitle = "Grabación DVR de Dialbird guardada (parcial)",
            failedTitle = "Error en la grabación DVR de Dialbird",
            redactedBody = "Dialbird DVR",
            lowSpaceWarning = "Queda poco espacio. Libera espacio para seguir grabando.",
        )
        private val FR = DvrToastStrings(
            savedTitle = "Enregistrement DVR Dialbird sauvegardé",
            partialTitle = "Enregistrement DVR Dialbird sauvegardé (partiel)",
            failedTitle = "Échec de l'enregistrement DVR Dialbird",
            redactedBody = "Dialbird DVR",
            lowSpaceWarning = "Espace disque faible. Libérez de l’espace pour poursuivre l’enregistrement.",
        )
        private val PT_BR = DvrToastStrings(
            savedTitle = "Gravação DVR do Dialbird salva",
            partialTitle = "Gravação DVR do Dialbird salva (parcial)",
            failedTitle = "Falha na gravação DVR do Dialbird",
            redactedBody = "Dialbird DVR",
            lowSpaceWarning = "Pouco espaço em disco. Libere espaço para continuar gravando.",
        )
        private val ZH_CN = DvrToastStrings(
            savedTitle = "Dialbird DVR 录制已保存",
            partialTitle = "Dialbird DVR 录制已保存（部分）",
            failedTitle = "Dialbird DVR 录制失败",
            redactedBody = "Dialbird DVR",
            lowSpaceWarning = "磁盘空间不足。请释放空间以继续录制。",
        )
        private val HI = DvrToastStrings(
            savedTitle = "Dialbird DVR रिकॉर्डिंग सहेजी गई",
            partialTitle = "Dialbird DVR रिकॉर्डिंग सहेजी गई (आंशिक)",
            failedTitle = "Dialbird DVR रिकॉर्डिंग विफल",
            redactedBody = "Dialbird DVR",
            lowSpaceWarning = "डिस्क में जगह कम है। रिकॉर्डिंग जारी रखने के लिए जगह खाली करें।",
        )
        private val AR = DvrToastStrings(
            savedTitle = "تم حفظ تسجيل Dialbird DVR",
            partialTitle = "تم حفظ تسجيل Dialbird DVR (جزئي)",
            failedTitle = "فشل تسجيل Dialbird DVR",
            redactedBody = "Dialbird DVR",
            lowSpaceWarning = "مساحة القرص منخفضة. أخلِ بعض المساحة لمتابعة التسجيل.",
        )

        fun forLanguageTag(rawTag: String?): DvrToastStrings {
            val tag = rawTag?.trim()?.takeIf { it.isNotEmpty() && !it.equals("system", ignoreCase = true) }
                ?: Locale.getDefault().toLanguageTag()
            val primary = tag.lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
            return when (primary) {
                "es" -> ES
                "fr" -> FR
                "pt" -> PT_BR
                "zh" -> ZH_CN
                "hi" -> HI
                "ar" -> AR
                else -> EN
            }
        }
    }
}
