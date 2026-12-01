package com.dialbird.app.vm.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/**
 * Base class for the plain-Kotlin domain controllers that MainViewModel composes.
 *
 * [scope] is a child of [parent] (pass `viewModelScope`): it inherits the parent's dispatcher
 * (`Dispatchers.Main.immediate`) so launch ordering is identical to code that used
 * `viewModelScope` directly, and it is cancelled when the parent is cancelled. A SupervisorJob
 * keeps one failing child from cancelling its siblings, exactly like viewModelScope.
 *
 * [onCleared] is only for releasing non-coroutine resources: by the time ViewModel.onCleared
 * runs, viewModelScope (and therefore [scope]) is already cancelled.
 */
abstract class DomainController(parent: CoroutineScope) {
    protected val scope: CoroutineScope =
        CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))

    open fun onCleared() {}
}
