package com.dialbird.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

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
    return if (cal.get(Calendar.YEAR) in 1950..2049) {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
        derTlv(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
    } else {
        val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = utc }
        derTlv(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
    }
}

internal fun signTestEcCert(
    serial: Int,
    issuerDn: String,
    subjectDn: String,
    subjectPublicKey: PublicKey,
    issuerPrivateKey: PrivateKey,
    isCa: Boolean,
): X509Certificate {
    val now = System.currentTimeMillis()
    val sigAlgId = derSeq(derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x04, 0x03, 0x02)))
    val validity = derSeq(derTime(Date(now - 86_400_000L)), derTime(Date(now + 86_400_000L * 30L)))
    val basicConstraintsVal = if (isCa) derSeq(derTlv(0x01, byteArrayOf(0xFF.toByte()))) else derSeq()
    val basicConstraintsExt = derSeq(
        derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x13)),
        derTlv(0x01, byteArrayOf(0xFF.toByte())),
        derTlv(0x04, basicConstraintsVal),
    )
    val tbsCert = derSeq(
        derTlv(0xA0, derTlv(0x02, byteArrayOf(0x02))),
        derTlv(0x02, byteArrayOf(serial.toByte())),
        sigAlgId,
        X500Principal(issuerDn).encoded,
        validity,
        X500Principal(subjectDn).encoded,
        subjectPublicKey.encoded,
        derTlv(0xA3, derSeq(basicConstraintsExt)),
    )
    val signature = Signature.getInstance("SHA256withECDSA").apply {
        initSign(issuerPrivateKey)
        update(tbsCert)
    }.sign()
    val fullCert = derSeq(tbsCert, sigAlgId, derTlv(0x03, byteArrayOf(0x00) + signature))
    return CertificateFactory.getInstance("X.509")
        .generateCertificate(ByteArrayInputStream(fullCert)) as X509Certificate
}

internal fun trustManagerFrom(vararg certs: X509Certificate): X509TrustManager {
    val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    certs.forEachIndexed { idx, cert -> ks.setCertificateEntry("cert-$idx", cert) }
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    tmf.init(ks)
    return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
}
