package com.dialbird.app.vm

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Serialize list reads and coalesce requests made while the server is answering. */
internal class DispatcharrRefreshGate {
    private val lock = SynchronizedObject()
    private var generation = 0L
    private var running = false
    private var pendingSilent: Boolean? = null

    fun reset() = synchronized(lock) {
        generation++
        pendingSilent = null
        running = false
    }

    fun isCurrent(token: Long) = synchronized(lock) { token == generation }

    fun startOrQueue(silent: Boolean): Boolean = claim(silent) != null

    /** A manual refresh takes precedence over any silent requests in the same batch. */
    fun claim(silent: Boolean): Long? = synchronized(lock) {
        if (running) {
            pendingSilent = silent && pendingSilent != false
            null
        } else {
            running = true
            generation
        }
    }

    /** Returns the next request's silent flag, or null if the worker can stop. */
    fun finish(token: Long? = null, enabled: Boolean = true): Boolean? = synchronized(lock) {
        if (token != null && token != generation) return@synchronized null
        val next = pendingSilent.takeIf { enabled }
        pendingSilent = null
        running = next != null
        next
    }
}
