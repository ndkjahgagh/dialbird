package com.dialbird.app.data.config

import java.util.concurrent.atomic.AtomicReference

/**
 * Raw key material persisted for TLS pairing and mTLS companion endpoints.
 */
data class StoredTlsKeyMaterial(
    val pkcs8PrivateKey: ByteArray,
    val certDerChain: List<ByteArray>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is StoredTlsKeyMaterial) return false
        if (!pkcs8PrivateKey.contentEquals(other.pkcs8PrivateKey)) return false
        if (certDerChain.size != other.certDerChain.size) return false
        return certDerChain.indices.all { idx -> certDerChain[idx].contentEquals(other.certDerChain[idx]) }
    }

    override fun hashCode(): Int {
        var result = pkcs8PrivateKey.contentHashCode()
        certDerChain.forEach { result = 31 * result + it.contentHashCode() }
        return result
    }
}

/**
 * Persistent backing store for JVM/Windows TLS keys so [PairingTls] retains stable
 * cert fingerprints across restarts of DialbirdDesktop.exe and dialbird-dvr-agent.exe.
 */
interface PlatformTlsKeyStore {
    fun load(alias: String): StoredTlsKeyMaterial?
    fun save(alias: String, material: StoredTlsKeyMaterial)
    fun delete(alias: String)

    /**
     * Atomically loads an existing valid identity or creates and persists a new one under a single
     * backing-store lock so multi-process callers (GUI + DVR agent) cannot split-brain race.
     */
    fun loadOrCreate(
        alias: String,
        rotateKey: Boolean = false,
        isValid: (StoredTlsKeyMaterial) -> Boolean = { true },
        create: () -> StoredTlsKeyMaterial,
    ): StoredTlsKeyMaterial {
        if (!rotateKey) {
            load(alias)?.let { existing ->
                val copy = StoredTlsKeyMaterial(
                    pkcs8PrivateKey = existing.pkcs8PrivateKey.copyOf(),
                    certDerChain = existing.certDerChain,
                )
                if (isValid(copy)) return copy
                copy.pkcs8PrivateKey.fill(0)
            }
        } else {
            runCatching { delete(alias) }
        }
        val created = create()
        save(
            alias,
            StoredTlsKeyMaterial(
                pkcs8PrivateKey = created.pkcs8PrivateKey.copyOf(),
                certDerChain = created.certDerChain,
            ),
        )
        return created
    }
}

object PlatformTlsKeyStoreRegistry {
    private val ref = AtomicReference<PlatformTlsKeyStore?>(null)

    fun register(store: PlatformTlsKeyStore) {
        ref.set(store)
    }

    fun unregister(store: PlatformTlsKeyStore? = null) {
        if (store == null) {
            ref.set(null)
        } else {
            ref.compareAndSet(store, null)
        }
    }

    fun currentOrNull(): PlatformTlsKeyStore? = ref.get()
}
