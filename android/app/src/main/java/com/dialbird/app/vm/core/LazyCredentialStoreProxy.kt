package com.dialbird.app.vm.core

import com.dialbird.app.data.config.CredentialStore
import com.dialbird.app.data.config.CustomSeedRecoveryStore
import com.dialbird.app.data.config.JellyfinConfig
import com.dialbird.app.data.config.PlexConfig
import com.dialbird.app.data.config.SmbDvrConfig
import com.dialbird.app.data.config.SourceSecretProvider
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.TmdbConfig
import com.dialbird.app.data.config.TmdbSecretStore
import com.dialbird.app.data.config.UserSyncConfig
import com.dialbird.app.data.config.UserSyncSecretStore

/**
 * Deferred [CredentialStore] adapter so `MainViewModel.<init>` never acquires
 * `CredentialStore`'s singleton/Keystore initialization lock on the UI thread while
 * `DialbirdApplication` warms EncryptedSharedPreferences on `Dispatchers.IO`.
 */
internal class LazyCredentialStoreProxy(
    private val provider: () -> CredentialStore,
) : SourceSecretProvider,
    CustomSeedRecoveryStore,
    TmdbSecretStore,
    UserSyncSecretStore {

    private inline fun <T> withStore(block: CredentialStore.() -> T): T = provider().block()

    override fun getSecrets(sourceId: String): SourceSecrets = withStore { getSecrets(sourceId) }
    override fun setSecrets(sourceId: String, secrets: SourceSecrets) = withStore { setSecrets(sourceId, secrets) }
    override fun setSecretsBatch(updates: Map<String, SourceSecrets>) = withStore { setSecretsBatch(updates) }
    override fun rawSecretSnapshot(sourceIds: Collection<String>): Map<String, String?> =
        withStore { rawSecretSnapshot(sourceIds) }
    override fun restoreRawSecretSnapshot(snapshot: Map<String, String?>) =
        withStore { restoreRawSecretSnapshot(snapshot) }
    override fun deleteSecrets(sourceId: String) = withStore { deleteSecrets(sourceId) }
    override fun allSecrets(): Map<String, SourceSecrets> = withStore { allSecrets() }
    override fun getExtraEpgUrl(id: String): String = withStore { getExtraEpgUrl(id) }
    override fun setExtraEpgUrl(id: String, url: String) = withStore { setExtraEpgUrl(id, url) }
    override fun setExtraEpgUrlsBatch(updates: Map<String, String>) = withStore { setExtraEpgUrlsBatch(updates) }
    override fun deleteExtraEpgUrl(id: String) = withStore { deleteExtraEpgUrl(id) }
    override fun allExtraEpgUrls(): Map<String, String> = withStore { allExtraEpgUrls() }
    override fun getSmbDvrConfig(): SmbDvrConfig? = withStore { getSmbDvrConfig() }
    override fun getJellyfinConfig(): JellyfinConfig? = withStore { getJellyfinConfig() }
    override fun getPlexConfig(): PlexConfig? = withStore { getPlexConfig() }
    override fun getTmdbConfig(): TmdbConfig = withStore { getTmdbConfig() }
    override fun setTmdbConfig(config: TmdbConfig) = withStore { setTmdbConfig(config) }
    override fun clearTmdbConfig() = withStore { clearTmdbConfig() }
    override fun getUserSyncConfig(): UserSyncConfig = withStore { getUserSyncConfig() }
    override fun setUserSyncConfig(config: UserSyncConfig) = withStore { setUserSyncConfig(config) }
    override fun clearUserSyncConfig() = withStore { clearUserSyncConfig() }
    override fun markPendingDeletion(id: String) = withStore { markPendingDeletion(id) }
    override fun pendingDeletions(): Set<String> = withStore { pendingDeletions() }
    override fun clearPendingDeletion(id: String) = withStore { clearPendingDeletion(id) }
    override fun readBackupExtensions(): String? = withStore { readBackupExtensions() }
    override fun writeBackupExtensions(value: String?) = withStore { writeBackupExtensions(value) }
    override fun readSeedRecovery(): String? = withStore { readSeedRecovery() }
    override fun writeSeedRecovery(value: String?) = withStore { writeSeedRecovery(value) }
}
