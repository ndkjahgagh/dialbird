package com.dialbird.app.data.config

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * Platform-neutral key/value preferences abstraction so configuration, parental controls,
 * and catalog sync modules run identically on Android, Desktop/JVM, and Apple.
 */
interface PreferencesStore {
    fun getBoolean(key: String, defaultValue: Boolean = false): Boolean
    fun getInt(key: String, defaultValue: Int = 0): Int
    fun getLong(key: String, defaultValue: Long = 0L): Long
    fun getString(key: String, defaultValue: String? = null): String?
    fun getStringSet(key: String, defaultValue: Set<String> = emptySet()): Set<String>
    fun contains(key: String): Boolean
    fun edit(commit: Boolean = false, block: PreferencesEditor.() -> Unit): Boolean
}

interface PreferencesEditor {
    fun putBoolean(key: String, value: Boolean): PreferencesEditor
    fun putInt(key: String, value: Int): PreferencesEditor
    fun putLong(key: String, value: Long): PreferencesEditor
    fun putString(key: String, value: String?): PreferencesEditor
    fun putStringSet(key: String, value: Set<String>): PreferencesEditor
    fun remove(key: String): PreferencesEditor
    fun clear(): PreferencesEditor
}

/** Thread-safe in-memory [PreferencesStore] suitable for unit tests and ephemeral sessions. */
class InMemoryPreferencesStore : PreferencesStore {
    private val lock = SynchronizedObject()
    private val values = LinkedHashMap<String, Any?>()

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = synchronized(lock) {
        values[key] as? Boolean ?: defaultValue
    }

    override fun getInt(key: String, defaultValue: Int): Int = synchronized(lock) {
        values[key] as? Int ?: defaultValue
    }

    override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
        values[key] as? Long ?: defaultValue
    }

    override fun getString(key: String, defaultValue: String?): String? = synchronized(lock) {
        if (key in values) values[key] as? String else defaultValue
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> = synchronized(lock) {
        (values[key] as? Set<String>)?.toSet() ?: defaultValue
    }

    override fun contains(key: String): Boolean = synchronized(lock) { key in values }

    override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
        synchronized(lock) {
            val staged = LinkedHashMap(values)
            val editor = object : PreferencesEditor {
                override fun putBoolean(key: String, value: Boolean) = apply { staged[key] = value }
                override fun putInt(key: String, value: Int) = apply { staged[key] = value }
                override fun putLong(key: String, value: Long) = apply { staged[key] = value }
                override fun putString(key: String, value: String?) = apply {
                    if (value == null) staged.remove(key) else staged[key] = value
                }
                override fun putStringSet(key: String, value: Set<String>) = apply {
                    staged[key] = value.toSet()
                }
                override fun remove(key: String) = apply { staged.remove(key) }
                override fun clear() = apply { staged.clear() }
            }
            editor.block()
            values.clear()
            values.putAll(staged)
            return true
        }
    }
}
