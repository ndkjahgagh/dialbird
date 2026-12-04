package com.dialbird.app.data.config

import android.content.Context
import android.content.SharedPreferences

/** [PreferencesStore] backed by Android [SharedPreferences]. */
class AndroidSharedPreferencesStore(
    private val prefs: SharedPreferences,
) : PreferencesStore {
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun getInt(key: String, defaultValue: Int): Int =
        prefs.getInt(key, defaultValue)

    override fun getLong(key: String, defaultValue: Long): Long =
        prefs.getLong(key, defaultValue)

    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun getStringSet(key: String, defaultValue: Set<String>): Set<String> =
        prefs.getStringSet(key, defaultValue)?.toSet() ?: defaultValue

    override fun contains(key: String): Boolean =
        prefs.contains(key)

    override fun edit(commit: Boolean, block: PreferencesEditor.() -> Unit): Boolean {
        val delegate = prefs.edit()
        val editor = object : PreferencesEditor {
            override fun putBoolean(key: String, value: Boolean) = apply { delegate.putBoolean(key, value) }
            override fun putInt(key: String, value: Int) = apply { delegate.putInt(key, value) }
            override fun putLong(key: String, value: Long) = apply { delegate.putLong(key, value) }
            override fun putString(key: String, value: String?) = apply { delegate.putString(key, value) }
            override fun putStringSet(key: String, value: Set<String>) = apply {
                delegate.putStringSet(key, value.toSet())
            }
            override fun remove(key: String) = apply { delegate.remove(key) }
            override fun clear() = apply { delegate.clear() }
        }
        editor.block()
        return if (commit) delegate.commit() else {
            delegate.apply()
            true
        }
    }

    companion object {
        fun fromContext(context: Context, name: String = "dialbird_prefs"): AndroidSharedPreferencesStore =
            AndroidSharedPreferencesStore(context.getSharedPreferences(name, Context.MODE_PRIVATE))
    }
}
