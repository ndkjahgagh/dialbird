package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import java.io.File

/**
 * Registers the configured provider secrets from the shared desktop vault with [StreamUrlResolver], the same set the
 * GUI registers (`SourceSyncController.refreshActiveConfiguredSecrets`): source secrets, extra-EPG URLs and the SMB,
 * Jellyfin and Plex configs. The DVR agent is a separate process, so without this its persistent log redaction (and
 * the HTTPS-only credential / redirect guards that read the same registry) only knew generic URL patterns, and a
 * provider URL logged by `--record` / `--recover` / `--daemon` could keep credentials the patterns do not recognise.
 *
 * [registerIfChanged] is cheap to call on every daemon poll: it re-registers only when the vault file changed, so
 * sources the GUI adds or edits while the daemon runs are picked up.
 */
internal class AgentConfiguredSecretsRegistrar(
    private val provider: SourceSecretProvider,
    private val prefs: PreferencesStore? = null,
    private val vaultStamp: () -> Any? = { null },
) {
    @Volatile
    private var attemptedStamp: Any? = null

    @Volatile
    private var attempted = false

    /** Registers now. Returns false (keeping the previous registration) when the vault cannot be read. */
    fun register(): Boolean {
        // Recorded before the attempt so an unreadable vault is reported once per change, not on every poll.
        attemptedStamp = runCatching { vaultStamp() }.getOrNull()
        attempted = true
        return runCatching {
            prefs?.let { StreamUrlResolver.hydrateStrictHttpsPref(it) }
            StreamUrlResolver.updateActiveConfiguredSecrets(
                allSecrets = provider.allSecrets().values,
                extraEpgUrls = provider.allExtraEpgUrls().values,
                smbDvrConfig = provider.getSmbDvrConfig(),
                jellyfinConfig = provider.getJellyfinConfig(),
                plexConfig = provider.getPlexConfig(),
            )
        }.onFailure { err ->
            // Class name only: a vault error message must never be able to carry secret material into the log.
            System.err.println("DVR agent: configured secrets unavailable for log redaction (${err.javaClass.simpleName}).")
        }.isSuccess
    }

    /** Re-registers when the vault changed since the last attempt (or none happened yet). */
    fun registerIfChanged(): Boolean {
        val stamp = runCatching { vaultStamp() }.getOrNull()
        if (attempted && stamp == attemptedStamp) return false
        return register()
    }

    companion object {
        /** The registrar `runCli` and the daemon poll use: [store] is re-read whenever its vault file changes. */
        fun forDesktopVault(
            desktopPaths: DesktopPlatformPaths,
            prefs: PreferencesStore? = null,
            store: DesktopCredentialStore = DesktopCredentialStore(desktopPaths),
        ): AgentConfiguredSecretsRegistrar {
            return AgentConfiguredSecretsRegistrar(
                provider = store,
                prefs = prefs,
                vaultStamp = { fileStamp(store.secretsFile) },
            )
        }

        internal fun fileStamp(file: File): Pair<Long, Long>? =
            if (file.isFile) file.lastModified() to file.length() else null
    }
}
