package com.dialbird.app.data.ingest

import com.dialbird.app.data.config.BackupPlaybackSettings
import com.dialbird.app.data.config.ConfigBackupCodec
import com.dialbird.app.data.config.InMemorySecretStore
import com.dialbird.app.data.config.SourceSecrets
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.db.ClassificationMode
import com.dialbird.app.data.db.PlaylistSourceEntity
import com.dialbird.app.data.db.SourceType
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** The optional box identity of a Stalker source: sent as filled in, never otherwise, and never shown in a log. */
class StalkerIdentityTest {
    private val plain = SourceSecrets(portalUrl = "https://portal.example.com/portal.php", portalMac = "00:1A:79:11:22:33")
    private val identity = mapOf("sn" to "SER123", "device_id" to "DEVONE", "device_id2" to "DEVTWO", "signature" to "SIGFOUR")
    private val full = plain.copy(
        portalSerial = "SER123", portalDeviceId = "DEVONE", portalDeviceId2 = "DEVTWO", portalSignature = "SIGFOUR",
    )

    private val asked = mutableListOf<HttpUrl>()
    private val client = IptvHttpClient(
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(hostname, byteArrayOf(93.toByte(), 184.toByte(), 216.toByte(), 34)))
            })
            .addInterceptor { chain ->
                val url = chain.request().url
                asked += url
                val js = if (url.queryParameter("action") == "handshake") """{"token":"fixture"}""" else """{"id":"1"}"""
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"js":$js}""".toResponseBody("text/plain".toMediaType())).build()
            }
            .build(),
    )

    private fun requests(secrets: SourceSecrets): List<Map<String, String?>> {
        asked.clear()
        runBlocking { StalkerPortal(secrets, "UA/1", client).connectAsync() }
        return asked.map { url -> url.queryParameterNames.associateWith { url.queryParameter(it) } }
    }

    @Test
    fun onlyFilledInValuesAreSentAndOnlyWithTheProfileRequest() {
        val profile = mapOf(
            "type" to "stb", "action" to "get_profile", "JsHttpRequest" to "1-xml", "hd" to "1", "stb_type" to "MAG254",
        )
        val handshake = mapOf("type" to "stb", "action" to "handshake", "JsHttpRequest" to "1-xml", "token" to "")
        assertEquals(listOf(handshake, profile), requests(plain))
        assertEquals(listOf(handshake, profile + ("device_id" to "DEVONE")), requests(plain.copy(portalDeviceId = "DEVONE", portalSerial = " ")))
        assertEquals(listOf(handshake, profile + identity), requests(full))
    }

    @Test
    fun changingAnyValueOpensANewSession() {
        StalkerPortal.clearSharedSessions()
        try {
            fun session(secrets: SourceSecrets) = StalkerPortal.getOrCreateSharedSession("identity", secrets, "UA/1")
            val first = session(full)
            assertSame(first, session(full.copy()))
            val changed = listOf(
                full.copy(portalSerial = "x"), full.copy(portalDeviceId = "x"),
                full.copy(portalDeviceId2 = "x"), full.copy(portalSignature = "x"), plain,
            )
            for (secrets in changed) assertNotSame(session(full), session(secrets))
            // The same value in another field is another identity.
            assertNotSame(session(plain.copy(portalDeviceId = "x")), session(plain.copy(portalDeviceId2 = "x")))
        } finally {
            StalkerPortal.clearSharedSessions()
        }
    }

    @Test
    fun valuesAreCleanedForAPortalAndClearedForOtherSources() {
        val messy = full.copy(portalSerial = " SER\u0000123\n", portalSignature = "a".repeat(300))
        val clean = StreamUrlResolver.sanitizeSecretsForSourceType(SourceType.STALKER, messy)
        assertEquals(full.copy(portalSignature = "a".repeat(256)), clean)
        for (type in SourceType.entries - SourceType.STALKER) {
            assertEquals(emptyMap(), StreamUrlResolver.sanitizeSecretsForSourceType(type, full).portalIdentity(), type.name)
        }
    }

    @Test
    fun valuesNeverReachALog() {
        val text = identity.entries.joinToString(" ") { "${it.key} ${it.value}" }
        val hidden = identity.keys.joinToString(" ") { "$it ***" }
        assertEquals(hidden, StreamUrlResolver.redactSecretsForLog(text, full))
        assertTrue(StreamUrlResolver.extractKnownSecrets(full).containsAll(identity.values))
        assertEquals(
            "https://portal.example.com/portal.php?hd=1&sn=***&device_id=***&device_id2=***&signature=***",
            StreamUrlResolver.redactSecretsForLog(
                "https://portal.example.com/portal.php?hd=1&sn=1&device_id=2&device_id2=3&signature=4", SourceSecrets(),
            ),
        )
        assertFalse(identity.values.any { it in full.toString() })
    }

    @Test
    fun aBackupKeepsThemOnlyWithCredentials() {
        val source = PlaylistSourceEntity(
            id = "portal", name = "Portal", sourceType = SourceType.STALKER.name,
            classificationMode = ClassificationMode.CURATED_PASSTHROUGH.name,
        )
        val store = InMemorySecretStore().apply { setSecrets(source.id, full) }
        fun backup(credentials: Boolean) = ConfigBackupCodec.exportJson(
            sources = listOf(source), secretProvider = store, favoriteIds = emptyList(), groupPrefs = emptyList(),
            channelPrefs = emptyList(), myTeams = emptyList(), settings = BackupPlaybackSettings(), includeCredentials = credentials,
        )
        assertEquals(identity, ConfigBackupCodec.decodeJson(backup(true)).sources.single().secrets?.portalIdentity())
        assertFalse(identity.values.any { it in backup(false) })
        for (field in listOf("portalSerial", "portalDeviceId", "portalDeviceId2", "portalSignature")) {
            assertTrue(ConfigBackupCodec.containsSensitiveSecrets("""{"$field":"x1"}"""), field)
        }
        // Saved before these fields existed.
        assertEquals(plain, Json.decodeFromString<SourceSecrets>("""{"portalUrl":"${plain.portalUrl}","portalMac":"${plain.portalMac}"}"""))
    }
}
