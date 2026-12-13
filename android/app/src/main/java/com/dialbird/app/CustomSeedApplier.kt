package com.dialbird.app

import android.content.Context
import android.content.SharedPreferences
import com.dialbird.app.data.config.AndroidSharedPreferencesStore
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.CustomSeedImporter
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.StartupCatalogCache
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.DialbirdDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest

/**
 * Android asset entrypoint for [CustomSeedImporter]. Reads `assets/dialbird_custom_seed.json`
 * when packaged by a local custom build, and immediately returns `false` on standard builds.
 */
internal object CustomSeedApplier {
    internal const val PREF_SEED_SHA256 = CustomSeedImporter.PREF_SEED_SHA256
    @Volatile
    internal var seedAssetOpenerOverride: ((Context) -> java.io.InputStream?)? = null
    private val applierMutex = Mutex()

    private fun openSeedAssetStream(
        context: Context,
        assetOpener: ((Context) -> java.io.InputStream?)? = null,
    ): java.io.InputStream? {
        assetOpener?.let { return it(context) }
        seedAssetOpenerOverride?.let { return it(context) }
        return context.assets.open(CustomSeedImporter.ASSET_FILE_NAME)
    }

    internal fun validateSeedPayload(payload: CustomSeedImporter.CustomSeedPayload): Boolean {
        if (payload.seedId.isBlank() || payload.entries.isEmpty()) return false
        val seenIds = HashSet<String>(payload.entries.size)
        for (entry in payload.entries) {
            val id = entry.entity.id.trim()
            if (id.isEmpty() || ConfigBackupCodec.isReservedSourceId(id) || !seenIds.add(id)) {
                return false
            }
            val s = entry.secrets
            val urlsToValidate = buildList {
                if (s.playlistUrl.isNotBlank()) add(s.playlistUrl)
                if (s.epgUrl.isNotBlank()) add(s.epgUrl)
                if (s.xtreamBaseUrl.isNotBlank()) add(s.xtreamBaseUrl)
                if (s.xtreamBackupBaseUrl.isNotBlank()) add(s.xtreamBackupBaseUrl)
                s.xtreamFallbackBaseUrls.forEach { if (it.isNotBlank()) add(it) }
                if (s.portalUrl.isNotBlank()) add(s.portalUrl)
                if (s.dispatcharrUrl.isNotBlank()) add(s.dispatcharrUrl)
            }
            if (urlsToValidate.any { !StreamUrlResolver.isSafeHttpUrl(it) }) {
                return false
            }
        }
        return true
    }

    suspend fun recoverPendingIfNeeded(
        context: Context,
        prefs: SharedPreferences? = null,
        dbProvider: (() -> DialbirdDatabase)? = null,
        secretStore: SourceSecretProvider? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        applierMutex.withLock {
            val appCtx = context.applicationContext ?: context
            val resolvedPrefs = prefs ?: appCtx.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
            if (!resolvedPrefs.getBoolean(CustomSeedImporter.PREF_SEED_RECOVERY_PENDING, false)) {
                return@withLock false
            }
            val prefsStore = AndroidSharedPreferencesStore(resolvedPrefs)
            val resolvedDbProvider = dbProvider ?: { DialbirdDatabase.getInstance(appCtx) }
            val resolvedSecrets = secretStore ?: CredentialStore.getInstance(appCtx)
            CustomSeedImporter.recoverPendingImport(prefsStore, resolvedDbProvider, resolvedSecrets) {
                StartupCatalogCache.clear(appCtx, requireSuccess = true)
            }
            true
        }
    }

    suspend fun applyIfNeededSuspend(
        context: Context,
        prefs: SharedPreferences,
        dbProvider: () -> DialbirdDatabase,
        secretStore: SourceSecretProvider,
        expectSeedAsset: Boolean = false,
        assetOpener: ((Context) -> java.io.InputStream?)? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        applierMutex.withLock {
            val prefsStore = AndroidSharedPreferencesStore(prefs)
            CustomSeedImporter.recoverPendingImport(prefsStore, dbProvider, secretStore) {
                StartupCatalogCache.clear(context, requireSuccess = true)
            }
            val rawBytes = readSeedAssetBytesOrNull(context, assetOpener)
            if (rawBytes == null) {
                if (expectSeedAsset) throw IOException("The custom seed asset is missing")
                return@withLock false
            }
            val digest = sha256Hex(rawBytes)
            val appliedId = prefs.getString(CustomSeedImporter.PREF_SEED_APPLIED_ID, null)?.trim().orEmpty()
            val savedDigest = prefs.getString(PREF_SEED_SHA256, null)?.trim().orEmpty()
            if (appliedId.isNotEmpty() && savedDigest == digest) {
                return@withLock false
            }
            val rawJson = rawBytes.decodeToString(throwOnInvalidSequence = true)
            val payload = requireNotNull(CustomSeedImporter.parseSeedJson(rawJson)) {
                "The custom seed asset is invalid"
            }
            require(validateSeedPayload(payload)) {
                "The custom seed asset contains unsafe or duplicate source definitions"
            }
            CustomSeedImporter.applyPayloadSuspend(
                payload = payload,
                prefs = prefsStore,
                db = dbProvider(),
                secretStore = secretStore,
                clearStartupCache = { StartupCatalogCache.clear(context, requireSuccess = true) },
                digest = digest,
            )
        }
    }

    private fun readSeedAssetBytesOrNull(
        context: Context,
        assetOpener: ((Context) -> java.io.InputStream?)? = null,
    ): ByteArray? {
        val stream = try {
            openSeedAssetStream(context, assetOpener)
        } catch (_: FileNotFoundException) {
            null
        } ?: return null
        return stream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val limit = ConfigBackupCodec.MAX_BACKUP_BYTES
            while (true) {
                val remaining = limit - output.size()
                val count = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
                if (count == -1) break
                if (count > remaining) throw IOException("The custom seed asset exceeds the size limit")
                if (count == 0) throw IOException("The custom seed asset could not be read")
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(hash.size * 2)
        for (b in hash) {
            val v = b.toInt() and 0xFF
            hex.append("0123456789abcdef"[v ushr 4])
            hex.append("0123456789abcdef"[v and 0x0F])
        }
        return hex.toString()
    }
}
