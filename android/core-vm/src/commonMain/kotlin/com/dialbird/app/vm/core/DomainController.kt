package com.dialbird.app.vm.core

import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.player.PlaybackDiagnosticsClipboardFormatter
import kotlinx.coroutines.cancel
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * Base class for the plain-Kotlin domain controllers that DialbirdStore composes.
 *
 * [scope] is a child of [parent]: it inherits the parent's dispatcher so launch ordering
 * is deterministic and it is cancelled when the parent is cancelled. A SupervisorJob
 * keeps one failing child from cancelling its siblings, and a default
 * [CoroutineExceptionHandler] prevents uncaught background exceptions from crashing
 * threads silently when [parent] does not already provide one.
 */
abstract class DomainController(parent: CoroutineScope) {
    private val defaultExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        val tag = this@DomainController::class.simpleName ?: "DomainController"
        val rawTrace = runCatching { throwable.stackTraceToString() }.getOrElse {
            "${throwable::class.simpleName}: ${throwable.message.orEmpty()}"
        }
        val safeTrace = redactControllerError(rawTrace)
        println("[$tag] Uncaught coroutine exception: $safeTrace")
    }

    protected val scope: CoroutineScope = CoroutineScope(
        parent.coroutineContext +
            SupervisorJob(parent.coroutineContext[Job]) +
            (parent.coroutineContext[CoroutineExceptionHandler] ?: defaultExceptionHandler),
    )

    open fun onCleared() { scope.cancel() }

    companion object {
        internal fun redactControllerError(raw: String): String {
            var out = StreamUrlResolver.redactSecretsForLog(
                PlaybackDiagnosticsClipboardFormatter.scrubEndpointsAndCredentials(raw),
                SourceSecrets(),
            )
            for (rawSecret in StreamUrlResolver.activeConfiguredSecrets()) {
                val secret = rawSecret.trim()
                if (secret.length < 3) continue
                out = if (secret.length < 5) {
                    Regex("(?<![A-Za-z0-9])${Regex.escape(secret)}(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
                        .replace(out, "[redacted]")
                } else {
                    out.replace(secret, "[redacted]", ignoreCase = true)
                }
            }
            return out
        }
    }
}
