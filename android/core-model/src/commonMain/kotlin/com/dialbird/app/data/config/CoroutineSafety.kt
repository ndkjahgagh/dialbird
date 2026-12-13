package com.dialbird.app.data.config

import kotlinx.coroutines.CancellationException

/**
 * Executes [block] and wraps non-cancellation [Exception] failures into [Result.failure],
 * immediately rethrowing [CancellationException] and fatal [Error]s (e.g. [OutOfMemoryError]).
 */
suspend inline fun <T> runSuspendCatching(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (e: Exception) {
        Result.failure(e)
    }
