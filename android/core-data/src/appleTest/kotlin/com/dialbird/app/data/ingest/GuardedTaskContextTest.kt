package com.dialbird.app.data.ingest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.IOException
import platform.Foundation.NSURLSessionConfiguration
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class GuardedTaskContextTest {
    private class Route : ApplePinnedHttpRoute {
        var closes = 0
        override fun configure(configuration: NSURLSessionConfiguration) = true
        override fun close() { closes++ }
    }

    private val response = GuardedResponseMeta(200, emptyMap(), -1L)

    @Test
    fun callbacksAreSerialPerHopAndCompletionPreservesEveryChunk() {
        val route = Route()
        val ctx = GuardedTaskContext(route)
        assertEquals(1L, ctx.delegateQueue.maxConcurrentOperationCount)
        assertNotSame(ctx.delegateQueue, GuardedTaskContext(Route()).delegateQueue)
        assertTrue(ctx.deliverHeaders(response))
        val chunks = List(128) { index -> ByteArray(4096) { (index + it).toByte() } }
        for (chunk in chunks) assertTrue(ctx.enqueueChunk(chunk))
        ctx.complete(null)
        for (chunk in chunks) assertContentEquals(chunk, ctx.dataQueue.tryReceive().getOrThrow())
        val eof = ctx.dataQueue.tryReceive()
        assertTrue(eof.isClosed)
        assertNull(eof.exceptionOrNull())
        ctx.cancelFromCaller()
        assertEquals(1, route.closes)
    }

    @Test
    fun failureAfterTheLastChunkDoesNotBecomeCleanEof() {
        val ctx = GuardedTaskContext(Route())
        ctx.deliverHeaders(response)
        ctx.enqueueChunk(byteArrayOf(1, 2))
        val failure = IOException("Interrupted response")
        ctx.complete(failure)
        assertContentEquals(byteArrayOf(1, 2), ctx.dataQueue.tryReceive().getOrThrow())
        assertSame(failure, ctx.dataQueue.tryReceive().exceptionOrNull())
    }

    @Test
    fun cancellingBeforeHeadersRejectsLateCallbacksAndClosesOnce() {
        val route = Route()
        val ctx = GuardedTaskContext(route)
        ctx.cancelFromCaller()
        assertTrue(ctx.headersDeferred.isCancelled)
        assertFalse(ctx.deliverHeaders(response))
        assertFalse(ctx.enqueueChunk(byteArrayOf(1)))
        ctx.complete(null)
        ctx.cancelFromCaller()
        assertIs<CancellationException>(ctx.dataQueue.tryReceive().exceptionOrNull())
        assertEquals(1, route.closes)
    }

    @Test
    fun cancellationWakesBlockedReaderWithoutWaitingForNativeCompletion() = runBlocking {
        val ctx = GuardedTaskContext(Route())
        ctx.deliverHeaders(response)
        val blocked = async(start = CoroutineStart.UNDISPATCHED) { ctx.dataQueue.receiveCatching() }
        assertFalse(blocked.isCompleted)
        ctx.cancelFromCaller()
        val result = withTimeout(2_000L) { blocked.await() }
        assertIs<CancellationException>(result.exceptionOrNull())
        assertFalse(ctx.enqueueChunk(byteArrayOf(1)))
    }
}
