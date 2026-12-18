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
                extendSettleWindow(VIEWER_CLOSE_MS, account)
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
        private val externalDraining = mutableSetOf<ExternalDrainEntry>()
        private var globalSettleUntilNs: Long? = null
        private val settleUntilByAccountNs = HashMap<String, Long>()

        internal class ExternalDrainEntry(
            val account: String?,
            val closed: CompletableDeferred<Unit> = CompletableDeferred(),
        )

        /** M191: Handle representing an asynchronous external engine teardown (e.g. Android libmpv). */
        internal class ExternalDrainHandle internal constructor(
            private val entry: ExternalDrainEntry,
        ) {
            private var completed = false
            fun complete() {
                synchronized(lock) {
                    if (completed) return
                    completed = true
                    externalDraining.remove(entry)
                    extendSettleWindow(VIEWER_CLOSE_MS, entry.account)
                }
                entry.closed.complete(Unit)
            }
        }

        internal fun beginExternalDrain(account: String?): ExternalDrainHandle {
            val entry = ExternalDrainEntry(account = account?.takeIf { it.isNotBlank() })
            synchronized(lock) { externalDraining.add(entry) }
            return ExternalDrainHandle(entry)
        }

        // A peer observes FIN asynchronously, especially through a provider proxy.
        private const val VIEWER_CLOSE_MS = 250L
        // A TS capture server can acknowledge a broken pipe only on its next socket writes.
        private const val RECORDER_CLOSE_MS = 1500L
        // A remote Chromecast holds the upstream socket directly; allow settle time after stop().
        private const val REMOTE_CAST_CLOSE_MS = 1500L

        private fun extendSettleWindow(durationMs: Long, account: String? = null) {
            val nowNs = System.nanoTime()
            if (settleUntilByAccountNs.isNotEmpty()) {
                settleUntilByAccountNs.entries.removeAll { (_, expiry) -> expiry - nowNs <= 0L }
            }
            val next = nowNs + TimeUnit.MILLISECONDS.toNanos(durationMs)
            if (account.isNullOrBlank()) {
                val previous = globalSettleUntilNs
                if (previous == null || next - previous > 0L) globalSettleUntilNs = next
            } else {
                val previous = settleUntilByAccountNs[account]
                if (previous == null || next - previous > 0L) settleUntilByAccountNs[account] = next
            }
        }

        fun captureClosed(account: String? = null) {
            synchronized(lock) { extendSettleWindow(RECORDER_CLOSE_MS, account) }
        }

        fun remoteCastClosed(account: String? = null) {
            synchronized(lock) { extendSettleWindow(REMOTE_CAST_CLOSE_MS, account) }
        }

        internal fun resetForTests() {
            synchronized(lock) {
                draining.clear()
                externalDraining.clear()
                globalSettleUntilNs = null
                settleUntilByAccountNs.clear()
            }
        }

        suspend fun awaitHandoff(account: String): Boolean = withTimeoutOrNull(10_000L) {
            while (true) {
                val (waiting, settle) = synchronized(lock) {
                    val nowNs = System.nanoTime()
                    // Fence device-level stream admission across accounts until retired sockets finish draining
                    // (matching StreamCapacity.DEVICE_LIMIT), while keeping settle windows scoped per account.
                    val pending = (draining.firstOrNull { it.account == account } ?: draining.firstOrNull())?.closed
                        ?: (externalDraining.firstOrNull { it.account == account } ?: externalDraining.firstOrNull())?.closed
                    val globalRemNs = globalSettleUntilNs?.let { it - nowNs } ?: 0L
                    if (globalRemNs <= 0L) globalSettleUntilNs = null
                    val acctRemNs = settleUntilByAccountNs[account]?.let { it - nowNs } ?: 0L
                    if (acctRemNs <= 0L) settleUntilByAccountNs.remove(account)
                    val maxNs = maxOf(globalRemNs, acctRemNs, 0L)
                    val remaining = if (maxNs > 0L) TimeUnit.NANOSECONDS.toMillis(maxNs) + 1L else 0L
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
