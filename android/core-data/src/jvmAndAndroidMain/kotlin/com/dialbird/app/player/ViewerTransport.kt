package com.dialbird.app.player

import com.dialbird.app.recording.ProviderQuota
import com.dialbird.app.recording.StreamCapacity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.EventListener
import java.io.IOException
import java.util.concurrent.TimeUnit

/** One Media3 preparation. Late loads from a retired playback generation are never sent. */
class ViewerTransport(private val account: String) : EventListener() {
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
        class ExternalDrainHandle internal constructor(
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

        fun beginExternalDrain(account: String?): ExternalDrainHandle {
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

        /** For a viewer whose upstream sockets are already closed. */
        fun viewerClosed(account: String) {
            synchronized(lock) { extendSettleWindow(VIEWER_CLOSE_MS, account) }
        }

        fun captureClosed(account: String? = null) {
            synchronized(lock) { extendSettleWindow(RECORDER_CLOSE_MS, account) }
        }

        fun remoteCastClosed(account: String? = null) {
            synchronized(lock) { extendSettleWindow(REMOTE_CAST_CLOSE_MS, account) }
        }

        fun resetForTests() {
            synchronized(lock) {
                draining.clear()
                externalDraining.clear()
                globalSettleUntilNs = null
                settleUntilByAccountNs.clear()
            }
        }

        fun shouldWaitForSameAccountSettle(
            accountLimit: Int,
            accountUsage: Int?,
        ): Boolean = accountLimit <= 1 || accountUsage == null || accountUsage >= accountLimit

        fun shouldWaitForSameAccountDrain(
            accountLimit: Int,
            accountUsage: Int?,
            sameAccountDrainCount: Int,
        ): Boolean = sameAccountDrainCount > 0 && (
            accountLimit <= 1 ||
                accountUsage == null ||
                (accountUsage + sameAccountDrainCount) > accountLimit
            )

        fun shouldWaitForCrossAccountDrain(
            totalUsage: Int?,
            crossAccountDrainCount: Int,
        ): Boolean = crossAccountDrainCount > 0 && (
            totalUsage == null ||
                totalUsage < 0 ||
                totalUsage >= ProviderQuota.DEVICE_LIMIT ||
                (totalUsage + crossAccountDrainCount) > ProviderQuota.DEVICE_LIMIT
            )

        /**
         * Waits for retiring sockets and settle windows before opening a new stream.
         *
         * Defaults to `accountLimit = 1` and `totalUsage = null` so callers without an acquired
         * lease snapshot stay strictly fail-closed. Callers that already hold a lease in
         * [StreamCapacity.device] can pass `quota.limit` (and usage snapshots via
         * [awaitHandoffForQuota]) to skip unnecessary per-account settle sleeps and unrelated
         * cross-account drain waits when capacity headroom remains, while always honoring
         * explicit [globalSettleUntilNs].
         */
        suspend fun awaitHandoff(
            account: String,
            accountLimit: Int = 1,
            accountUsage: Int? = null,
            totalUsage: Int? = null,
        ): Boolean = awaitHandoffInternal(
            account = account,
            accountLimit = accountLimit,
            accountUsageProvider = { accountUsage },
            totalUsageProvider = { totalUsage },
        )

        suspend fun awaitHandoffForQuota(
            account: String,
            accountLimit: Int,
            accountUsageProvider: () -> Int = { StreamCapacity.device.accountUsage(account) },
            totalUsageProvider: () -> Int? = { StreamCapacity.device.totalUsage() },
        ): Boolean = awaitHandoffInternal(
            account = account,
            accountLimit = accountLimit,
            accountUsageProvider = accountUsageProvider,
            totalUsageProvider = totalUsageProvider,
        )

        private suspend fun awaitHandoffInternal(
            account: String,
            accountLimit: Int,
            accountUsageProvider: () -> Int?,
            totalUsageProvider: () -> Int?,
        ): Boolean = withTimeoutOrNull(10_000L) {
            while (true) {
                // Read StreamCapacity outside ViewerTransport.lock to avoid lock-order coupling.
                // Retire/beginExternalDrain precedes lease release, so reads are conservatively >= true usage.
                val acctUsage = if (accountLimit > 1) accountUsageProvider()?.coerceAtLeast(0) else null
                val totUsage = totalUsageProvider()
                val (waiting, settle) = synchronized(lock) {
                    val nowNs = System.nanoTime()
                    val sameDraining = draining.firstOrNull { it.account == account }
                    val sameExternal = externalDraining.firstOrNull { it.account == account }
                    val sameDrainCount = draining.count { it.account == account } +
                        externalDraining.count { it.account == account }
                    val crossDraining = draining.firstOrNull { it.account != account }
                    val crossExternal = externalDraining.firstOrNull { it.account != account }
                    val crossDrainCount = draining.count { it.account != account } +
                        externalDraining.count { it.account != account }
                    val pending = when {
                        shouldWaitForSameAccountDrain(accountLimit, acctUsage, sameDrainCount) ->
                            sameDraining?.closed ?: sameExternal?.closed
                        shouldWaitForCrossAccountDrain(totUsage, crossDrainCount) ->
                            crossDraining?.closed ?: crossExternal?.closed
                        else -> null
                    }
                    val globalRemNs = globalSettleUntilNs?.let { it - nowNs } ?: 0L
                    if (globalRemNs <= 0L) globalSettleUntilNs = null
                    val acctRemNs = settleUntilByAccountNs[account]?.let { it - nowNs } ?: 0L
                    if (acctRemNs <= 0L) settleUntilByAccountNs.remove(account)
                    val waitAcctSettle = shouldWaitForSameAccountSettle(accountLimit, acctUsage)
                    val maxNs = maxOf(globalRemNs, if (waitAcctSettle) acctRemNs else 0L, 0L)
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
