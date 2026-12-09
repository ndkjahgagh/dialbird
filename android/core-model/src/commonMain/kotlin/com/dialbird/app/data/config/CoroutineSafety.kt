package com.dialbird.app.data.config

import kotlinx.coroutines.CancellationException

/**
 * Executes [block] and wraps non-cancellation [Throwable] failures into [Result.failure],
 * immediately rethrowing [CancellationException] so structured coroutine cancellation is never swallowed.
 */
suspend inline fun <T> runSuspendCatching(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }
