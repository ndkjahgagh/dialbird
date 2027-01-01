package com.dialbird.app.windows.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.security.auth.x500.X500Principal

/**
 * Shared pure-JDK ECDSA X.509 v3 certificate generator for desktop TLS / CA bundle tests (CORE-05).
 */
internal object DesktopTestCertFixtures {
    private val ECDSA_SHA256_OID = byteArrayOf(
        0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02,
    )
    private val BASIC_CONSTRAINTS_OID = byteArrayOf(0x55, 0x1D, 0x13)

    fun generateCert(
        subjectDn: String,
        isCa: Boolean = true,
        notBefore: Date = Date(System.currentTimeMillis() - 3_600_000L),
        notAfter: Date = Date(System.currentTimeMillis() + 86_400_000L * 365L),
    ): X509Certificate {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val serial = ByteArray(16).also(SecureRandom()::nextBytes).apply {
            this[0] = ((this[0].toInt() and 0x7F) or 0x01).toByte()
        }
        val sigAlgId = derSeq(derTlv(0x06, ECDSA_SHA256_OID))
        val principalDer = X500Principal(subjectDn).encoded
        val validity = derSeq(derTime(notBefore), derTime(notAfter))
        val bcValue = if (isCa) derSeq(derTlv(0x01, byteArrayOf(0xFF.toByte()))) else derSeq()
        val basicConstraintsExt = derSeq(
            derTlv(0x06, BASIC_CONSTRAINTS_OID),
            derTlv(0x01, byteArrayOf(0xFF.toByte())),
            derTlv(0x04, bcValue),
        )
        val extensions = derTlv(0xA3, derSeq(basicConstraintsExt))
        val tbsCert = derSeq(
            derTlv(0xA0, derTlv(0x02, byteArrayOf(0x02))),
            derTlv(0x02, serial),
            sigAlgId,
            principalDer,
            validity,
            principalDer,
            kp.public.encoded,
            extensions,
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(kp.private)
            update(tbsCert)
        }.sign()
        val fullCert = derSeq(tbsCert, sigAlgId, derTlv(0x03, byteArrayOf(0x00) + sig))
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
            else -> {
                out.write(0x82)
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
        return if (cal.get(Calendar.YEAR) in 1950..2049) {
            val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
        } else {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
            derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }
    }
}
