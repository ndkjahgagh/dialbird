package com.dialbird.app.ui

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.rules.ExternalResource

/** Wraps the activity rule so its store has finished shutting down before restoring preferences. */
class RestoreDialbirdPreferencesRule : ExternalResource() {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private var snapshots: Map<String, Map<String, *>> = emptyMap()

    override fun before() {
        snapshots = listOf("dialbird_prefs", "dialbird_parental").associateWith { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).all.mapValues { (_, value) ->
                if (value is Set<*>) value.toSet() else value
            }
        }
    }

    override fun after() {
        for ((name, snapshot) in snapshots) {
            val editor = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
            for ((key, value) in snapshot) {
                when (value) {
                    is String -> editor.putString(key, value)
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
            check(editor.commit()) { "Could not restore test preferences" }
        }
    }
}
