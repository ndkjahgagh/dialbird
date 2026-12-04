package com.dialbird.app.data.config

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Calendar
import javax.security.auth.x500.X500Principal

internal actual fun loadOrCreateTlsIdentity(
    alias: String,
    rotateKey: Boolean,
): PlatformTlsIdentity {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (rotateKey && store.containsAlias(alias)) {
        runCatching { store.deleteEntry(alias) }
    } else if (!rotateKey && store.containsAlias(alias)) {
        val valid = runCatching { (store.getCertificate(alias) as? X509Certificate)?.checkValidity() }.isSuccess
        if (!valid) {
            runCatching { store.deleteEntry(alias) }
        }
    }
    if (!store.containsAlias(alias)) {
        // Keep AOSP's default notBefore (1970-01-01) so backward clock skew on unboxed TVs never
        // triggers CertificateNotYetValidException, and use a generous notAfter for rotated clone keys.
        val until = Calendar.getInstance().apply {
            if (rotateKey) add(Calendar.YEAR, 1) else add(Calendar.YEAR, 10)
        }.time
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // Conscrypt hashes the negotiated TLS transcript before asking Keystore to sign it.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
            .setCertificateSubject(X500Principal("CN=Dialbird pairing"))
            .setCertificateNotAfter(until)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
            initialize(spec)
            generateKeyPair()
        }
    }
    val entry = store.getEntry(alias, null) as KeyStore.PrivateKeyEntry
    val chain = entry.certificateChain.map { it as X509Certificate }.toTypedArray()
    return PlatformTlsIdentity(privateKey = entry.privateKey as PrivateKey, certificateChain = chain)
}
