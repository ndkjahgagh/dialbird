package com.dialbird.app.vm.core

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
        println("[$tag] Uncaught coroutine exception: ${throwable::class.simpleName}")
    }

    protected val scope: CoroutineScope = CoroutineScope(
        parent.coroutineContext +
            SupervisorJob(parent.coroutineContext[Job]) +
            (parent.coroutineContext[CoroutineExceptionHandler] ?: defaultExceptionHandler),
    )

    open fun onCleared() { scope.cancel() }
}
