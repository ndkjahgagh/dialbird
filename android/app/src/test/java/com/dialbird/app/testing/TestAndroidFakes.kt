package com.dialbird.app.testing

import android.content.SharedPreferences

/**
 * Shared in-memory [SharedPreferences] fake for pure JVM unit tests in `:app` (APP-P2-9).
 */
class InMemorySharedPreferences(
    initialValues: Map<String, Any?> = emptyMap(),
) : SharedPreferences {
    val data = LinkedHashMap<String, Any?>().apply { putAll(initialValues) }

    override fun getAll(): MutableMap<String, *> = LinkedHashMap(data)
    override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
        (data[key] as? Set<String>)?.toMutableSet() ?: defValues

    override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
    override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
    override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
    override fun contains(key: String?): Boolean = key != null && data.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val updates = LinkedHashMap<String, Any?>()
        private var clearAll = false

        override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) updates[key] = values?.toSet() }
        override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
        override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
        override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
        override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
        override fun remove(key: String?) = apply { if (key != null) updates[key] = null }
        override fun clear() = apply { clearAll = true }
        override fun commit(): Boolean {
            apply()
            return true
        }
        override fun apply() {
            if (clearAll) data.clear()
            updates.forEach { (k, v) -> if (v == null) data.remove(k) else data[k] = v }
        }
    }
}
