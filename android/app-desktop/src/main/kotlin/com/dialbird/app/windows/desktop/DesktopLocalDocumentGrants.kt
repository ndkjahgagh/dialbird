package com.dialbird.app.windows.desktop

import com.dialbird.app.data.config.LocalPlaylistReference
import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.ingest.FileLocalDocumentOpener
import com.dialbird.app.data.ingest.LocalDocumentOpener
import okio.BufferedSource

/**
 * Desktop counterpart of Android's persisted `content://` read grants: the local playlist references (`file:` URIs
 * and absolute paths) the user actually picked with "Open playlist file" or typed into the source editor.
 *
 * Enforced both when validating restored backups AND at file-open time via [GrantedLocalDocumentOpener]:
 * an untrusted backup, LAN `/editor` payload, or synced DB row can never read arbitrary local or UNC paths
 * unless the user explicitly granted that document on this machine.
 */
class DesktopLocalDocumentGrants(private val prefs: PreferencesStore) {

    /** True when the user picked or typed exactly [reference] (trimmed) in the source editor on this machine. */
    fun isGranted(reference: String): Boolean {
        val key = reference.trim()
        if (key.isEmpty()) return false
        return synchronized(LOCK) { key in prefs.getStringSet(PREF_KEY) }
    }

    /**
     * Open-time grant check:
     * - Remote shares (UNC / `file://host/...`) require an exact string match in [PREF_KEY] without touching SMB.
     * - Local files match either by exact string OR by canonical path equality with a non-remote granted file
     *   (so a file picked as `file:///...` can also be opened via its canonical absolute path, while any ungranted
     *   path on disk is rejected).
     */
    fun isGrantedForOpen(reference: String): Boolean {
        val key = reference.trim()
        if (key.isEmpty()) return false
        val grantedSnapshot = synchronized(LOCK) { prefs.getStringSet(PREF_KEY).toSet() }
        if (key in grantedSnapshot) return true
        if (LocalPlaylistReference.isRemoteShare(key)) return false
        val targetCanon = runCatching {
            FileLocalDocumentOpener.resolveReadableFile(key)?.canonicalFile
        }.getOrNull() ?: return false
        return grantedSnapshot.any { granted ->
            !LocalPlaylistReference.isRemoteShare(granted) &&
                runCatching {
                    FileLocalDocumentOpener.resolveFile(granted)?.canonicalFile
                }.getOrNull() == targetCanon
        }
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

/**
 * [LocalDocumentOpener] wrapper enforcing [DesktopLocalDocumentGrants.isGrantedForOpen] at open time
 * before delegating to [delegate], preventing ungranted local file or UNC reads.
 */
internal class GrantedLocalDocumentOpener(
    private val grants: DesktopLocalDocumentGrants,
    private val delegate: LocalDocumentOpener = FileLocalDocumentOpener(),
) : LocalDocumentOpener {
    override fun handles(uriString: String): Boolean = delegate.handles(uriString)

    override fun hasPersistedReadPermission(uriString: String): Boolean =
        grants.isGrantedForOpen(uriString) && delegate.hasPersistedReadPermission(uriString)

    override fun openBufferedSource(uriString: String): BufferedSource? {
        if (!grants.isGrantedForOpen(uriString)) return null
        return delegate.openBufferedSource(uriString)
    }
}
