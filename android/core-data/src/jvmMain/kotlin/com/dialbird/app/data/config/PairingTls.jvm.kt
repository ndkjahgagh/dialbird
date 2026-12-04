package com.dialbird.app.data.config

import java.security.KeyPairGenerator
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import java.util.Date
import java.util.concurrent.ConcurrentHashMap

private object JvmTlsIdentityCache {
    val entries = ConcurrentHashMap<String, PlatformTlsIdentity>()
}

internal actual fun loadOrCreateTlsIdentity(
    alias: String,
    rotateKey: Boolean,
): PlatformTlsIdentity {
    if (rotateKey) {
        JvmTlsIdentityCache.entries.remove(alias)
    } else {
        JvmTlsIdentityCache.entries[alias]?.let { existing ->
            val valid = runCatching { existing.certificateChain.firstOrNull()?.checkValidity() }.isSuccess
            if (valid) return existing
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
    return PlatformTlsIdentity(
        privateKey = kp.private,
        certificateChain = arrayOf(cert),
    ).also { created ->
        JvmTlsIdentityCache.entries[alias] = created
    }
}
