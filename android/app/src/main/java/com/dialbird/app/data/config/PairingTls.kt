package com.dialbird.app.data.config

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/** A TV-local TLS identity. The TV shows its fingerprint through the independent display channel. */
internal object PairingTls {
    private const val ALIAS = "dialbird_pairing_tls_ec_p256"
    private const val CLONE_SESSION_ALIAS = "dialbird_clone_session_tls_ec_p256"

    fun createServer(
        rotateKey: Boolean = false,
        bindAddress: InetAddress? = null,
    ): Pair<SSLServerSocket, String> {
        val alias = if (rotateKey) CLONE_SESSION_ALIAS else ALIAS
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
        val baseChain = entry.certificateChain.map { it as X509Certificate }.toTypedArray()
        val chain = if (bindAddress != null) {
            runCatching {
                val baseCert = baseChain.first()
                arrayOf(
                    signSelfSignedIpSanCert(
                        privateKey = entry.privateKey,
                        publicKeySpki = baseCert.publicKey.encoded,
                        notBefore = baseCert.notBefore,
                        notAfter = baseCert.notAfter,
                        bindAddress = bindAddress,
                        deterministicSerial = !rotateKey,
                    )
                )
            }.getOrElse { baseChain }
        } else {
            baseChain
        }
        val manager = object : X509ExtendedKeyManager() {
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
                if (keyType == "EC") arrayOf(alias) else null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? =
                getServerAliases(keyType, issuers)?.first()
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? =
                getServerAliases(keyType, issuers)?.first()
            override fun getCertificateChain(aliasArg: String?): Array<X509Certificate>? = if (aliasArg == alias) chain else null
            override fun getPrivateKey(aliasArg: String?): PrivateKey? = if (aliasArg == alias) entry.privateKey else null
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(arrayOf<KeyManager>(manager), null, null) }
        val server = ctx.serverSocketFactory.createServerSocket() as SSLServerSocket
        server.enabledProtocols = server.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(chain.first().encoded)
            .joinToString(":") { String.format(Locale.US, "%02X", it) }
        return server to fingerprint
    }

    internal fun signSelfSignedIpSanCert(
        privateKey: PrivateKey,
        publicKeySpki: ByteArray,
        notBefore: Date,
        notAfter: Date,
        bindAddress: InetAddress,
        deterministicSerial: Boolean = true,
    ): X509Certificate {
        val ipBytes = bindAddress.address
        val serialBytes = if (deterministicSerial) {
            MessageDigest.getInstance("SHA-256").apply {
                update(publicKeySpki)
                update(ipBytes)
            }.digest().copyOf(16)
        } else {
            ByteArray(16).also(SecureRandom()::nextBytes)
        }
        // Ensure strictly positive minimal DER INTEGER (MSB 0, first byte non-zero)
        serialBytes[0] = ((serialBytes[0].toInt() and 0x7F) or 0x01).toByte()

        // AlgorithmIdentifier: ecdsa-with-SHA256 (OID 1.2.840.10045.4.3.2), no NULL parameters per RFC 5758
        val sigAlgId = derSeq(derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
        val principalDer = X500Principal("CN=Dialbird pairing").encoded
        val validity = derSeq(derTime(notBefore), derTime(notAfter))
        val basicConstraintsExt = derSeq(
            derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x13)),
            derTlv(0x01, byteArrayOf(0xFF.toByte())),
            derTlv(0x04, derSeq()),
        )
        val sanValue = derSeq(derTlv(0x87, ipBytes))
        val sanExt = derSeq(
            derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x11)),
            derTlv(0x04, sanValue),
        )
        val extensions = derTlv(0xA3, derSeq(basicConstraintsExt, sanExt))
        val tbsCert = derSeq(
            derTlv(0xA0, derTlv(0x02, byteArrayOf(0x02))), // v3
            derTlv(0x02, serialBytes),
            sigAlgId,
            principalDer,
            validity,
            principalDer,
            publicKeySpki,
            extensions,
        )
        val signature = Signature.getInstance("SHA256withECDSA").apply {
            initSign(privateKey)
            update(tbsCert)
        }.sign()
        val sigBitString = derTlv(0x03, byteArrayOf(0x00) + signature)
        val fullCert = derSeq(tbsCert, sigAlgId, sigBitString)
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(fullCert)) as X509Certificate
    }

    private fun derSeq(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        for (p in parts) body.write(p)
        return derTlv(0x30, body.toByteArray())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 6)
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }
            len <= 0xFFFF -> {
                out.write(0x82)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x83)
                out.write((len shr 16) and 0xFF)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun derTime(date: Date): ByteArray {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply { time = date }
        val year = cal.get(Calendar.YEAR)
        return if (year in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }
}
