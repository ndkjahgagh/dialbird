package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PreferencesStore
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UxPreferenceKeys
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.desktop.DesktopPlatformPaths
import com.dialbird.app.data.ingest.PublicDohResolver
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Registers the configured provider secrets from the shared desktop vault with [StreamUrlResolver], the same set the
 * GUI registers (`SourceSyncController.refreshActiveConfiguredSecrets`): source secrets, extra-EPG URLs and the SMB,
 * Jellyfin and Plex configs. The DVR agent is a separate process, so without this its persistent log redaction (and
 * the HTTPS-only credential / redirect guards that read the same registry) only knew generic URL patterns, and a
 * provider URL logged by `--record` / `--recover` / `--daemon` could keep credentials the patterns do not recognise.
 *
 * [registerIfChanged] is cheap to call on every daemon poll: it re-registers only when the vault file or
 * `strict_https_credentials` preference changed, so sources/settings the GUI edits while the daemon runs are picked up.
 */
internal class AgentConfiguredSecretsRegistrar(
    private val provider: SourceSecretProvider,
    private val prefs: PreferencesStore? = null,
    private val vaultStamp: () -> Any? = { null },
) {
    internal data class FileContentStamp(
        val lastModifiedMs: Long,
        val length: Long,
        val sha256Hex: String,
        val lastModifiedNs: Long = TimeUnit.MILLISECONDS.toNanos(lastModifiedMs),
    )

    private data class FileMetaStamp(
        val lastModifiedNs: Long,
        val lastModifiedMs: Long,
        val length: Long,
        val fileKey: Any?,
    )

    internal class CachedVaultFileStamper(
        private val file: File,
        private val nowMsProvider: () -> Long = System::currentTimeMillis,
    ) {
        private val lock = Any()
        private var lastMeta: FileMetaStamp? = null
        private var lastStamp: FileContentStamp? = null
        internal var hashComputeCount: Int = 0
            private set

        fun currentStamp(): FileContentStamp? = synchronized(lock) {
            val meta = readFileMeta(file)
            if (meta == null) {
                lastMeta = null
                lastStamp = null
                return@synchronized null
            }
            val prevMeta = lastMeta
            val prevStamp = lastStamp
            val ageMs = nowMsProvider() - meta.lastModifiedMs
            if (prevStamp != null &&
                prevMeta == meta &&
                ageMs >= RECENT_MTIME_HASH_WINDOW_MS
            ) {
                return@synchronized prevStamp
            }
            val fresh = fileStamp(file, meta)
            hashComputeCount++
            lastMeta = meta
            lastStamp = fresh
            fresh
        }
    }

    @Volatile
    private var attemptedStamp: Any? = null

    @Volatile
    private var attempted = false

    private data class RegistrarStamp(
        val vaultStamp: Any?,
        val strictHttps: Boolean,
        val dohEnabled: Boolean,
        val dohProvider: String,
    )

    private fun currentStamp(): RegistrarStamp {
        val vStamp = runCatching { vaultStamp() }.getOrNull()
        val strictHttps = runCatching {
            prefs?.getBoolean(StreamUrlResolver.PREF_STRICT_HTTPS_CREDENTIALS, false) ?: false
        }.getOrDefault(false)
        val dohEnabled = runCatching {
            prefs?.getBoolean(UxPreferenceKeys.KEY_DOH_ENABLED, false) ?: false
        }.getOrDefault(false)
        val dohProvider = runCatching {
            prefs?.getString(UxPreferenceKeys.KEY_DOH_PROVIDER, "cloudflare") ?: "cloudflare"
        }.getOrDefault("cloudflare")
        return RegistrarStamp(vStamp, strictHttps, dohEnabled, dohProvider)
    }

    /** Registers now. Returns false (keeping the previous registration) when the vault cannot be read. */
    fun register(): Boolean {
        // Recorded before the attempt so an unreadable vault is reported once per change, not on every poll.
        attemptedStamp = currentStamp()
        attempted = true
        return runCatching {
            prefs?.let {
                StreamUrlResolver.hydrateStrictHttpsPref(it)
                PublicDohResolver.hydrateFromPrefs(it)
            }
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

    /** Re-registers when the vault or strict-HTTPS setting changed since the last attempt (or none happened yet). */
    fun registerIfChanged(): Boolean {
        val stamp = currentStamp()
        if (attempted && stamp == attemptedStamp) return false
        return register()
    }

    companion object {
        private const val MAX_HASHED_VAULT_BYTES = 16L * 1024L * 1024L
        internal const val RECENT_MTIME_HASH_WINDOW_MS = 2_000L

        /** The registrar `runCli` and the daemon poll use: [store] is re-read whenever its vault file changes. */
        fun forDesktopVault(
            desktopPaths: DesktopPlatformPaths,
            prefs: PreferencesStore? = null,
            store: DesktopCredentialStore = DesktopCredentialStore(desktopPaths),
        ): AgentConfiguredSecretsRegistrar {
            val stamper = CachedVaultFileStamper(store.secretsFile)
            return AgentConfiguredSecretsRegistrar(
                provider = store,
                prefs = prefs,
                vaultStamp = stamper::currentStamp,
            )
        }

        private fun readFileMeta(file: File): FileMetaStamp? = try {
            val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) {
                null
            } else {
                FileMetaStamp(
                    lastModifiedNs = attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS),
                    lastModifiedMs = attrs.lastModifiedTime().toMillis(),
                    length = attrs.size(),
                    fileKey = attrs.fileKey(),
                )
            }
        } catch (_: NoSuchFileException) {
            null
        } catch (_: Throwable) {
            if (!file.isFile) {
                null
            } else {
                val lastModMs = file.lastModified()
                FileMetaStamp(
                    lastModifiedNs = TimeUnit.MILLISECONDS.toNanos(lastModMs),
                    lastModifiedMs = lastModMs,
                    length = file.length(),
                    fileKey = null,
                )
            }
        }

        /**
         * Includes a SHA-256 content hash alongside nanosecond `(lastModifiedTime, length)` so
         * same-second, equal-length edits to the credential vault still trigger secret re-registration (`VP2-OPS-11`).
         */
        internal fun fileStamp(file: File): FileContentStamp? {
            val meta = readFileMeta(file) ?: return null
            return fileStamp(file, meta)
        }

        private fun fileStamp(file: File, meta: FileMetaStamp): FileContentStamp {
            val sha256Hex = if (meta.length <= MAX_HASHED_VAULT_BYTES) {
                runCatching {
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { input ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            digest.update(buf, 0, n)
                        }
                    }
                    digest.digest().joinToString("") { b -> "%02x".format(b.toInt() and 0xFF) }
                }.getOrDefault("")
            } else {
                ""
            }
            return FileContentStamp(
                lastModifiedMs = meta.lastModifiedMs,
                length = meta.length,
                sha256Hex = sha256Hex,
                lastModifiedNs = meta.lastModifiedNs,
            )
        }
    }
}
