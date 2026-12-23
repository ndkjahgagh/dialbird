package com.dialbird.app.data.config

import java.io.ByteArrayInputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Calendar
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

private object JvmTlsIdentityCache {
    val lock = Any()
    val entries = ConcurrentHashMap<String, PlatformTlsIdentity>()
}

/** Makes the next [PairingTls.loadOrCreateCompanionServerIdentity] read the key store again, which another process may have changed. */
fun forgetCachedCompanionServerIdentity() {
    synchronized(JvmTlsIdentityCache.lock) { JvmTlsIdentityCache.entries.remove(PairingTls.COMPANION_ALIAS) }
}

private fun decodeStoredMaterial(material: StoredTlsKeyMaterial): PlatformTlsIdentity? = runCatching {
    val keyFactory = KeyFactory.getInstance("EC")
    val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(material.pkcs8PrivateKey))
    val certFactory = CertificateFactory.getInstance("X.509")
    val certs = material.certDerChain.map { bytes ->
        certFactory.generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate
    }
    if (certs.isEmpty()) return null
    certs.first().checkValidity()
    PlatformTlsIdentity(
        privateKey = privateKey,
        certificateChain = certs.toTypedArray(),
    )
}.getOrNull()

private fun generateSelfSignedIdentity(rotateKey: Boolean): PlatformTlsIdentity {
    val kp = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    val notBefore = Date(System.currentTimeMillis() - 86_400_000L)
    val notAfter = Calendar.getInstance().apply {
        if (rotateKey) add(Calendar.YEAR, 1) else add(Calendar.YEAR, 10)
    }.time
    val cert: X509Certificate = PairingTls.signSelfSignedCert(
        privateKey = kp.private,
        publicKeySpki = kp.public.encoded,
        notBefore = notBefore,
        notAfter = notAfter,
        bindAddress = null,
        deterministicSerial = !rotateKey,
    )
    return PlatformTlsIdentity(
        privateKey = kp.private,
        certificateChain = arrayOf(cert),
    )
}

internal actual fun loadOrCreateTlsIdentity(
    alias: String,
    rotateKey: Boolean,
): PlatformTlsIdentity = synchronized(JvmTlsIdentityCache.lock) {
    val persistentStore = PlatformTlsKeyStoreRegistry.currentOrNull()
    if (rotateKey) {
        JvmTlsIdentityCache.entries.remove(alias)
    } else {
        JvmTlsIdentityCache.entries[alias]?.let { existing ->
            val valid = runCatching {
                existing.certificateChain.firstOrNull()?.checkValidity() != null
            }.getOrDefault(false)
            if (valid) return@synchronized existing
        }
    }
    if (persistentStore != null) {
        var freshlyCreated: PlatformTlsIdentity? = null
        val material = persistentStore.loadOrCreate(
            alias = alias,
            rotateKey = rotateKey,
            isValid = { candidate -> decodeStoredMaterial(candidate) != null },
            create = {
                val created = generateSelfSignedIdentity(rotateKey)
                freshlyCreated = created
                StoredTlsKeyMaterial(
                    pkcs8PrivateKey = created.privateKey.encoded,
                    certDerChain = created.certificateChain.map { it.encoded },
                )
            },
        )
        return@synchronized try {
            val identity = freshlyCreated ?: decodeStoredMaterial(material)
                ?: generateSelfSignedIdentity(rotateKey)
            JvmTlsIdentityCache.entries[alias] = identity
            identity
        } finally {
            material.pkcs8PrivateKey.fill(0)
        }
    }
    return@synchronized generateSelfSignedIdentity(rotateKey).also { created ->
        JvmTlsIdentityCache.entries[alias] = created
    }
}
