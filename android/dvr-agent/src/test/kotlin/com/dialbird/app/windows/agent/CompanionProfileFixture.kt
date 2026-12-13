package com.dialbird.app.windows.agent

import com.dialbird.app.data.config.PairingTls
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.db.UserProfileEntity
import com.dialbird.app.data.desktop.DesktopCredentialStore
import com.dialbird.app.data.windows.WindowsPlatformPaths
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal suspend fun seedCompanionOwner(paths: WindowsPlatformPaths) {
    val db = DialbirdDatabase.buildJvmDatabase(paths.databaseFile)
    try {
        db.userProfileDao().upsert(UserProfileEntity(id = UserProfileEntity.DEFAULT_ID, name = "Owner"))
    } finally {
        db.close()
    }
}

internal fun seedSourceSecrets(paths: WindowsPlatformPaths, sourceId: String, secrets: SourceSecrets) {
    DesktopCredentialStore(paths.asDesktopPaths()).setSecrets(sourceId, secrets)
}

internal fun createPinnedClient(expectedFp: String): OkHttpClient {
    val tm = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val cert = chain?.firstOrNull() ?: throw SecurityException("Missing cert")
            if (!PairingTls.certificateFingerprint(cert).equals(expectedFp, ignoreCase = true)) {
                throw SecurityException("Fingerprint mismatch")
            }
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
    return OkHttpClient.Builder()
        .sslSocketFactory(ctx.socketFactory, tm)
        .hostnameVerifier(HostnameVerifier { _, _ -> true })
        .build()
}

internal fun pairBearerToken(
    client: OkHttpClient,
    base: String,
    secret: String,
    label: String = "CompanionTest",
): String = client.newCall(
    Request.Builder()
        .url("$base/api/dvr/pair")
        .post("""{"label":"$label","pairSecret":"$secret"}""".toRequestBody("application/json".toMediaType()))
        .build(),
).execute().use { resp ->
    assertEquals(200, resp.code)
    Json.parseToJsonElement(resp.body!!.string()).jsonObject["bearerToken"]!!.jsonPrimitive.content
}
