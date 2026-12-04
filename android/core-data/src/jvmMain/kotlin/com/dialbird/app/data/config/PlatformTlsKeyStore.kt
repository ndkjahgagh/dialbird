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
