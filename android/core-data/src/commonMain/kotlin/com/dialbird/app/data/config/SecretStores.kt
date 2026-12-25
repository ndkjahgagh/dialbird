package com.dialbird.app.data.config

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

class InMemorySecretStore : DocumentSecretStore(
    trimExtraEpgUrls = true,
    strictRestoreSnapshot = false,
), CustomSeedRecoveryStore {
    private val lock = SynchronizedObject()
    private var payload: SecretVaultPayload = SecretVaultPayload()
    private var seedRecovery: String? = null

    override fun <T> readPayload(block: (SecretVaultPayload) -> T): T = synchronized(lock) {
        block(payload)
    }

    override fun mutatePayload(transform: (SecretVaultPayload) -> SecretVaultPayload) {
        synchronized(lock) {
            payload = transform(payload)
        }
    }

    override fun readSeedRecovery(): String? = synchronized(lock) { seedRecovery }
    override fun writeSeedRecovery(value: String?) = synchronized(lock) { seedRecovery = value }
}
