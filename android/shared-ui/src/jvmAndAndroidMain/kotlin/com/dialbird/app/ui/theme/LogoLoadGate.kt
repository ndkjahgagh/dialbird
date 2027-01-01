package com.dialbird.app.ui.theme

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Reserve one slot for the cursor. Recycled rows cancel their job and immediately return permits. */
internal class LogoLoadGate {
    private val foreground = Semaphore(1)
    private val background = Semaphore(5)
    private val waiting = Semaphore(24)

    // Only still-composed rows retry admission. Never retain a detached URL or an image in the queue.
    suspend fun run(priority: Boolean, load: suspend () -> Unit) {
        if (priority) {
            foreground.withPermit { load() }
            return
        }
        while (!waiting.tryAcquire()) delay(100)
        try {
            background.acquire()
        } finally {
            waiting.release()
        }
        try {
            load()
        } finally {
            background.release()
        }
    }

    companion object {
        val shared = LogoLoadGate()
    }
}
