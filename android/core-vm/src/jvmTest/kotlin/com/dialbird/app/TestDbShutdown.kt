package com.dialbird.app

import com.dialbird.app.data.db.DialbirdDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withContext

/**
 * Shared test teardown helper (Plan E / T1-05): always finishes running coroutines and any
 * detached controller shutdown writes before calling Room's `close()`, preventing native SQLite crashes.
 */
suspend fun closeDatabaseAfterWork(
    scope: CoroutineScope,
    db: DialbirdDatabase,
    vararg extraDbs: DialbirdDatabase,
    store: DialbirdStore? = null,
    onBeforeJoin: (suspend () -> Unit)? = null,
) {
    withContext(NonCancellable) {
        onBeforeJoin?.invoke()
        val job = scope.coroutineContext[Job]
        if (job != null) {
            job.cancelAndJoin()
        } else {
            scope.cancel()
        }
        store?.awaitDetachedShutdownWork()
        db.close()
        for (extra in extraDbs) extra.close()
    }
}

/** Virtual-clock variant: `cancelAndJoin` would hang on a [TestCoroutineScheduler]. */
@OptIn(ExperimentalCoroutinesApi::class)
fun closeDatabaseAfterVirtualWork(
    scope: CoroutineScope,
    scheduler: TestCoroutineScheduler,
    db: DialbirdDatabase,
    vararg extraDbs: DialbirdDatabase,
    onBeforeCancel: (() -> Unit)? = null,
) {
    onBeforeCancel?.invoke()
    scope.cancel()
    scheduler.runCurrent()
    db.close()
    for (extra in extraDbs) extra.close()
}
