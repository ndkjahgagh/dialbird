package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.PreferencesStore

/**
 * Desktop counterpart of Android's persisted `content://` read grants: the local playlist references (`file:` URIs
 * and absolute paths) the user actually picked with "Open playlist file" or typed into the source editor.
 *
 * Restoring a backup (a file or the LAN `/api/restore` payload) is untrusted input, so the desktop store host only
 * resolves a restored local reference when it is listed here. Anything else is rejected without touching the file
 * system: an attacker-supplied backup can neither probe arbitrary paths nor make Dialbird read them later.
 */
class DesktopLocalDocumentGrants(private val prefs: PreferencesStore) {

    /** True when the user picked or typed exactly [reference] (trimmed) in the source editor on this machine. */
    fun isGranted(reference: String): Boolean {
        val key = reference.trim()
        if (key.isEmpty()) return false
        return synchronized(LOCK) { key in prefs.getStringSet(PREF_KEY) }
    }

    /**
     * Records [reference] as user-chosen. Only file references are recorded (content URIs are Android-only), and the
     * set is bounded: when full, arbitrary older entries are dropped (the user re-picks those files if needed).
     */
    fun grant(reference: String) {
        val key = reference.trim()
        if (key.isEmpty() || key.length > MAX_REFERENCE_LENGTH || !LocalPlaylistReference.isFileReference(key)) return
        synchronized(LOCK) {
            val current = prefs.getStringSet(PREF_KEY)
            if (key in current) return
            val next = LinkedHashSet<String>(current.size + 1)
            current.drop((current.size + 1 - MAX_GRANTS).coerceAtLeast(0)).forEach { next.add(it) }
            next.add(key)
            prefs.edit(commit = true) { putStringSet(PREF_KEY, next) }
        }
    }

    companion object {
        const val PREF_KEY = "desktop_local_document_grants"
        internal const val MAX_GRANTS = 128
        private const val MAX_REFERENCE_LENGTH = 4096
        private val LOCK = Any()
    }
}
