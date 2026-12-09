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

internal actual fun loadOrCreateTlsIdentity(
    alias: String,
    rotateKey: Boolean,
): PlatformTlsIdentity = synchronized(JvmTlsIdentityCache.lock) {
    val persistentStore = PlatformTlsKeyStoreRegistry.currentOrNull()
    if (rotateKey) {
        JvmTlsIdentityCache.entries.remove(alias)
        if (persistentStore != null) {
            runCatching { persistentStore.delete(alias) }
        }
    } else {
        JvmTlsIdentityCache.entries[alias]?.let { existing ->
            val valid = runCatching { existing.certificateChain.firstOrNull()?.checkValidity() }.isSuccess
            if (valid) return@synchronized existing
        }
        persistentStore?.load(alias)?.let { stored ->
            decodeStoredMaterial(stored)?.let { decoded ->
                JvmTlsIdentityCache.entries[alias] = decoded
                return@synchronized decoded
            }
        }
    }
    val kp = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    val notBefore = Date(0L)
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
    PlatformTlsIdentity(
        privateKey = kp.private,
        certificateChain = arrayOf(cert),
    ).also { created ->
        JvmTlsIdentityCache.entries[alias] = created
        if (persistentStore != null && !rotateKey) {
            persistentStore.save(
                alias = alias,
                material = StoredTlsKeyMaterial(
                    pkcs8PrivateKey = kp.private.encoded,
                    certDerChain = created.certificateChain.map { it.encoded },
                ),
            )
        }
    }
}
