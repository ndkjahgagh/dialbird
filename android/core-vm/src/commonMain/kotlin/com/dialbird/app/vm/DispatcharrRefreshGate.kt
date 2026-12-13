package com.dialbird.app.vm

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** Serialize list reads and coalesce requests made while the server is answering. */
internal class DispatcharrRefreshGate {
    private val lock = SynchronizedObject()
    private var running = false
    private var pendingSilent: Boolean? = null

    /** A manual refresh takes precedence over any silent requests in the same batch. */
    fun startOrQueue(silent: Boolean): Boolean = synchronized(lock) {
        if (running) {
            pendingSilent = silent && pendingSilent != false
            false
        } else {
            running = true
            true
        }
    }

    /** Returns the next request's silent flag, or null if the worker can stop. */
    fun finish(): Boolean? = synchronized(lock) {
        val next = pendingSilent
        pendingSilent = null
        running = next != null
        next
    }
}
