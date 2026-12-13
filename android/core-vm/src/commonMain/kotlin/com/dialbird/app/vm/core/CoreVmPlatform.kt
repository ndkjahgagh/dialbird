package com.dialbird.app.vm.core

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.datetime.Clock
import kotlin.time.TimeSource

internal expect val vmIoDispatcher: CoroutineDispatcher

internal expect fun platformActiveLocaleTag(): String

internal expect val runtimePlatformName: String

/** Monotonic OS uptime in milliseconds matching [platformOsBootCount]'s epoch. */
internal expect fun platformOsElapsedRealtimeMs(): Long

/** Non-negative OS boot token/count matching [platformOsElapsedRealtimeMs], or -1 when unavailable. */
internal expect fun platformOsBootCount(): Int

private val vmProcessStartMark = TimeSource.Monotonic.markNow()

internal fun vmCurrentTimeMs(): Long = Clock.System.now().toEpochMilliseconds()

internal fun vmElapsedRealtimeMs(): Long = vmProcessStartMark.elapsedNow().inWholeMilliseconds

class VmAtomicLong(initial: Long = 0L) {
    private val ref = atomic(initial)
    fun get(): Long = ref.value
    fun set(value: Long) {
        ref.value = value
    }
    fun incrementAndGet(): Long = ref.incrementAndGet()
}

class VmAtomicBoolean(initial: Boolean = false) {
    private val ref = atomic(initial)
    fun get(): Boolean = ref.value
    fun set(value: Boolean) {
        ref.value = value
    }
    fun compareAndSet(expect: Boolean, update: Boolean): Boolean = ref.compareAndSet(expect, update)
}

class VmAtomicReference<T>(initial: T) {
    private val ref = atomic(initial)
    fun get(): T = ref.value
    fun set(value: T) {
        ref.value = value
    }
}

internal class SynchronizedVmMap<K, V> {
    private val lock = SynchronizedObject()
    private val delegate = HashMap<K, V>()

    operator fun get(key: K): V? = synchronized(lock) { delegate[key] }

    operator fun set(key: K, value: V) {
        synchronized(lock) {
            delegate[key] = value
        }
    }

    fun remove(key: K): V? = synchronized(lock) { delegate.remove(key) }

    fun remove(key: K, expectedValue: V): Boolean = synchronized(lock) {
        if (delegate[key] === expectedValue) {
            delegate.remove(key)
            true
        } else {
            false
        }
    }

    fun replace(key: K, newValue: V): V? = synchronized(lock) { delegate.put(key, newValue) }

    fun clear() {
        synchronized(lock) { delegate.clear() }
    }

    val size: Int
        get() = synchronized(lock) { delegate.size }

    fun snapshot(): Map<K, V> = synchronized(lock) { HashMap(delegate) }
}

internal class SynchronizedVmSet<T> {
    private val lock = SynchronizedObject()
    private val delegate = LinkedHashSet<T>()

    fun add(element: T): Boolean = synchronized(lock) { delegate.add(element) }

    fun remove(element: T): Boolean = synchronized(lock) { delegate.remove(element) }

    fun snapshot(): Set<T> = synchronized(lock) { HashSet(delegate) }
}
