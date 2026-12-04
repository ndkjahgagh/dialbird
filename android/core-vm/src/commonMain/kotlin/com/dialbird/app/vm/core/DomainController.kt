package com.dialbird.app.vm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * Base class for the plain-Kotlin domain controllers that DialbirdStore composes.
 *
 * [scope] is a child of [parent]: it inherits the parent's dispatcher so launch ordering
 * is deterministic and it is cancelled when the parent is cancelled. A SupervisorJob
 * keeps one failing child from cancelling its siblings.
 */
abstract class DomainController(parent: CoroutineScope) {
    protected val scope: CoroutineScope =
        CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    open fun onCleared() {}
}
