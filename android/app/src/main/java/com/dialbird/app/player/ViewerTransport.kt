package com.dialbird.app.player

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.EventListener
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One Media3 preparation. Late loads from a retired playback generation are never sent. */
internal class ViewerTransport(private val account: String) : EventListener() {
    private val calls = mutableSetOf<Call>()
    private val closed = CompletableDeferred<Unit>()
    private var retired = false

    override fun callStart(call: Call) {
        val reject = synchronized(lock) {
            if (retired) true else { calls.add(call); false }
        }
        if (reject) call.cancel()
    }

    override fun callEnd(call: Call) = finished(call)
    override fun callFailed(call: Call, ioe: IOException) = finished(call)

    private fun finished(call: Call) {
        synchronized(lock) {
            if (calls.remove(call) && retired && calls.isEmpty()) {
                draining.remove(this)
                extendSettleWindow(VIEWER_CLOSE_MS)
                closed.complete(Unit)
            }
        }
    }

    fun retire() {
        val active = synchronized(lock) {
            if (retired) return
            retired = true
            if (calls.isNotEmpty()) draining.add(this)
            calls.toList()
        }
        active.forEach(Call::cancel)
    }

    companion object {
        private val lock = Any()
        private val draining = mutableSetOf<ViewerTransport>()
        private var settleUntilNs: Long? = null

        // A peer observes FIN asynchronously, especially through a provider proxy.
        private const val VIEWER_CLOSE_MS = 250L
        // A TS capture server can acknowledge a broken pipe only on its next socket writes.
        private const val RECORDER_CLOSE_MS = 1500L

        private fun extendSettleWindow(durationMs: Long) {
            val next = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(durationMs)
            val previous = settleUntilNs
            if (previous == null || next - previous > 0) settleUntilNs = next
        }

        fun captureClosed() {
            synchronized(lock) { extendSettleWindow(RECORDER_CLOSE_MS) }
        }

        suspend fun awaitHandoff(account: String): Boolean = withTimeoutOrNull(10_000L) {
            while (true) {
                val (waiting, settle) = synchronized(lock) {
                    val pending = (draining.firstOrNull { it.account == account } ?: draining.firstOrNull())?.closed
                    val ns = settleUntilNs?.let { it - System.nanoTime() } ?: 0L
                    val remaining = if (ns > 0L) TimeUnit.NANOSECONDS.toMillis(ns) + 1L else 0L
                    if (remaining == 0L) settleUntilNs = null
                    pending to remaining
                }
                if (waiting != null) waiting.await()
                else if (settle > 0L) delay(settle)
                else break
            }
            true
        } ?: false
    }
}
