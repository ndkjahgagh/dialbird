package com.dialbird.app.data.ingest

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call

/** Owns blocking calls for one refresh, including reads of their streaming response bodies. */
internal class SyncRequests {
    private val calls = mutableSetOf<Call>()
    @Volatile private var cancelled = false

    @Synchronized fun register(call: Call) {
        checkActive()
        calls.add(call)
    }

    @Synchronized fun unregister(call: Call) {
        calls.remove(call)
    }

    @Synchronized private fun cancel() {
        cancelled = true
        calls.forEach { it.cancel() }
        calls.clear()
    }

    fun checkActive() {
        if (cancelled) throw CancellationException("Sync cancelled")
    }

    companion object {
        private val active = ThreadLocal<SyncRequests?>()
        fun checkActive() = active.get()?.checkActive()
        fun register(call: Call) = active.get()?.register(call)
        fun unregister(call: Call) = active.get()?.unregister(call)

        suspend fun <T> run(block: suspend () -> T): T = coroutineScope {
            val requests = SyncRequests()
            val watcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { requests.cancel() }
            }
            try {
                withContext(Dispatchers.IO + active.asContextElement(requests)) { block() }
            } finally {
                watcher.cancel()
            }
        }
    }
}

internal object IngestRegexes {
    val MATCHUP_HINT_RE = Regex("""(?:@|\b(?:VS\.?|AT|V\.?)\b)""", RegexOption.IGNORE_CASE)
    val CR_LF_RE = Regex("""[\r\n]+""")
    val YEAR_HINT_RE = Regex("""\b(19\d{2}|20\d{2})\b""")
}
