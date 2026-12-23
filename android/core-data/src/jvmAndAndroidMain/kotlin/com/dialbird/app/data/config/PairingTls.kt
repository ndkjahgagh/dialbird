package com.dialbird.app.data.config

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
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

internal data class PlatformTlsIdentity(
    val privateKey: PrivateKey,
    val certificateChain: Array<X509Certificate>,
)

internal expect fun loadOrCreateTlsIdentity(
    alias: String,
    rotateKey: Boolean,
): PlatformTlsIdentity

/** A TV-local TLS identity. The TV shows its fingerprint through the independent display channel. */
object PairingTls {
    private const val ALIAS = "dialbird_pairing_tls_ec_p256"
    private const val CLONE_SESSION_ALIAS = "dialbird_clone_session_tls_ec_p256"
    const val COMPANION_ALIAS = "dialbird_dvr_companion_tls_ec_p256"

    fun createServer(
        rotateKey: Boolean = false,
        bindAddress: InetAddress? = null,
    ): Pair<SSLServerSocket, String> {
        val alias = if (rotateKey) CLONE_SESSION_ALIAS else ALIAS
        val identity = loadOrCreateTlsIdentity(alias = alias, rotateKey = rotateKey)
        val baseChain = identity.certificateChain
        val chain = if (bindAddress != null) {
            runCatching {
                val baseCert = baseChain.firstOrNull() ?: error("Empty certificate chain")
                arrayOf(
                    signSelfSignedIpSanCert(
                        privateKey = identity.privateKey,
                        publicKeySpki = baseCert.publicKey.encoded,
                        notBefore = baseCert.notBefore,
                        notAfter = baseCert.notAfter,
                        bindAddress = bindAddress,
                        deterministicSerial = !rotateKey,
                    ),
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

            override fun getCertificateChain(aliasArg: String?): Array<X509Certificate>? =
                if (aliasArg == alias) chain else null

            override fun getPrivateKey(aliasArg: String?): PrivateKey? =
                if (aliasArg == alias) identity.privateKey else null

            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(arrayOf<KeyManager>(manager), null, null) }
        val server = ctx.serverSocketFactory.createServerSocket() as SSLServerSocket
        server.enabledProtocols = server.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        val fingerprint = certificateFingerprint(chain.first())
        return server to fingerprint
    }

    fun certificateFingerprint(cert: X509Certificate): String =
        formatFingerprint(cert, includeColons = true)

    /** Full 64-character uppercase SHA-256 hex digest without colons (safe for mDNS TXT / compact tokens). */
    fun certificateFingerprintCompact(cert: X509Certificate): String =
        formatFingerprint(cert, includeColons = false)

    private fun formatFingerprint(cert: X509Certificate, includeColons: Boolean): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString(if (includeColons) ":" else "") { String.format(Locale.US, "%02X", it) }

    fun loadOrCreateCompanionServerIdentity(
        alias: String = COMPANION_ALIAS,
        bindAddress: InetAddress? = null,
    ): Pair<java.security.PrivateKey, Array<X509Certificate>> {
        val identity = loadOrCreateTlsIdentity(alias = alias, rotateKey = false)
        val baseChain = identity.certificateChain
        val chain = if (bindAddress != null) {
            runCatching {
                val baseCert = baseChain.firstOrNull() ?: error("Empty certificate chain")
                arrayOf(
                    signSelfSignedIpSanCert(
                        privateKey = identity.privateKey,
                        publicKeySpki = baseCert.publicKey.encoded,
                        notBefore = baseCert.notBefore,
                        notAfter = baseCert.notAfter,
                        bindAddress = bindAddress,
                        deterministicSerial = true,
                    ),
                )
            }.getOrElse { baseChain }
        } else {
            baseChain
        }
        return identity.privateKey to chain
    }

    fun signSelfSignedIpSanCert(
        privateKey: PrivateKey,
        publicKeySpki: ByteArray,
        notBefore: Date,
        notAfter: Date,
        bindAddress: InetAddress,
        deterministicSerial: Boolean = true,
    ): X509Certificate = signSelfSignedCert(
        privateKey = privateKey,
        publicKeySpki = publicKeySpki,
        notBefore = notBefore,
        notAfter = notAfter,
        bindAddress = bindAddress,
        deterministicSerial = deterministicSerial,
    )

    internal fun signSelfSignedCert(
        privateKey: PrivateKey,
        publicKeySpki: ByteArray,
        notBefore: Date,
        notAfter: Date,
        bindAddress: InetAddress?,
        deterministicSerial: Boolean = true,
    ): X509Certificate {
        val ipBytes = bindAddress?.address
        val serialBytes = if (deterministicSerial && ipBytes != null) {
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
        val extensionsBody = if (ipBytes != null) {
            val sanValue = derSeq(derTlv(0x87, ipBytes))
            val sanExt = derSeq(
                derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x11)),
                derTlv(0x04, sanValue),
            )
            derSeq(basicConstraintsExt, sanExt)
        } else {
            derSeq(basicConstraintsExt)
        }
        val extensions = derTlv(0xA3, extensionsBody)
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
