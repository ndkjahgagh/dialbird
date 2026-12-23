package com.dialbird.app.recording

import android.content.Context
import android.net.wifi.WifiManager

/** Keeps the Wi-Fi radio out of power save for one long transfer (a recording or offline downloads). */
internal class TransferWifiLock(private val create: () -> Handle?) {
    interface Handle {
        val isHeld: Boolean
        fun acquire()
        fun release()
    }

    private var handle: Handle? = null

    /** Safe to repeat. A lock that could not be created or acquired is retried by the next call. */
    @Synchronized
    fun acquire() {
        runCatching {
            val lock = handle ?: create()?.also { handle = it }
            if (lock != null && !lock.isHeld) lock.acquire()
        }
    }

    @Synchronized
    fun release() {
        runCatching { handle?.takeIf { it.isHeld }?.release() }
    }

    companion object {
        /**
         * High-perf is the only public mode that is documented to stay active with the screen off, so
         * it is requested on every API level. Low-latency needs the screen on and a foreground app; a
         * foreground service is not enough. From API 34 the platform may turn a high-perf request into
         * a low-latency one, which does nothing while the screen is off, but no public mode does better.
         */
        @Suppress("DEPRECATION")
        internal const val MODE: Int = WifiManager.WIFI_MODE_FULL_HIGH_PERF

        /** [context] is only read when the lock is first acquired. Devices without Wi-Fi get no lock. */
        fun forContext(tag: String, context: () -> Context): TransferWifiLock = TransferWifiLock {
            context().applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(MODE, tag)
                ?.let { lock ->
                    lock.setReferenceCounted(false)
                    object : Handle {
                        override val isHeld: Boolean get() = lock.isHeld
                        override fun acquire() = lock.acquire()
                        override fun release() = lock.release()
                    }
                }
        }
    }
}
