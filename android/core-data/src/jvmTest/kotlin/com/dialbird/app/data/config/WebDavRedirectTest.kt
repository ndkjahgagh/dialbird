package com.dialbird.app.data.config

import com.dialbird.app.closeForTest
import com.dialbird.app.data.db.DialbirdDatabase
import com.dialbird.app.data.ingest.GuardedHttpExecutor
import com.dialbird.app.data.ingest.HttpMethodRewriteException
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import java.io.IOException
import java.net.InetAddress
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WebDavRedirectTest {
    private val config = UserSyncConfig(
        enabled = true,
        backend = UserSyncBackend.WEBDAV,
        webDavBaseUrl = "https://dav.example.com/old",
        webDavUsername = "alice",
        webDavPassword = "fixture-password",
        syncPassphrase = "fixture-passphrase",
    )

    private val createdOkClients = mutableListOf<OkHttpClient>()

    @AfterTest
    fun tearDownClients() {
        createdOkClients.forEach { it.closeForTest() }
        createdOkClients.clear()
    }

    /** Everything under /old/ redirects to the same path under /new/ with [redirectCode]. */
    private inner class MovedServer(private val redirectCode: Int, private val propfindCode: Int = 207) : Interceptor {
        val files: MutableMap<String, String> = Collections.synchronizedMap(mutableMapOf())
        val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val okClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(
                IptvHttpClient.SafeRedirectAndSsrfInterceptor(
                    IptvHttpClient.CachedIpv4FirstDns(
                        upstreamDns = object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> =
                                listOf(InetAddress.getByName("93.184.216.34"))
                        },
                    ),
                ),
            )
            .addInterceptor(this)
            .build()
            .also { createdOkClients += it }
        val client = IptvHttpClient(okClient)

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val path = request.url.encodedPath
            requests += "${request.method} $path"
            fun reply(code: Int, body: String = "", location: String? = null) = Response.Builder()
                .request(request).protocol(Protocol.HTTP_1_1).code(code).message("Reply")
                .apply { if (location != null) header("Location", location) }
                .body(body.toResponseBody(null))
                .build()
            if (path.startsWith("/old/")) return reply(redirectCode, location = path.replaceFirst("/old/", "/new/"))
            return when (request.method) {
                "GET" -> files[path]?.let { reply(200, it) } ?: if (path.endsWith("/")) reply(200, "<html>Sign in</html>") else reply(404)
                "PUT" -> {
                    files[path] = Buffer().also { request.body?.writeTo(it) }.readUtf8()
                    reply(204)
                }
                "PROPFIND" -> reply(propfindCode)
                else -> reply(405)
            }
        }
    }

    @Test
    fun redirectedUploadFailsInsteadOfReportingTheReplayedGetAsSuccess() = runBlocking {
        for (code in listOf(301, 302, 303)) {
            val server = MovedServer(code)
            server.files["/new/sync.json"] = "existing"
            val error = assertFailsWith<IOException> {
                WebDavSyncTransport(server.client).writeText(config, "sync.json", "updated")
            }
            assertTrue(error.message.orEmpty().contains("server URL"), error.message)
            assertEquals("existing", server.files["/new/sync.json"])
            assertEquals(listOf("PUT /old/sync.json"), server.requests.toList())
        }
    }

    @Test
    fun methodPreservingRedirectStillUploadsTheBody() = runBlocking {
        for (code in listOf(307, 308)) {
            val server = MovedServer(code)
            WebDavSyncTransport(server.client).writeText(config, "sync.json", "updated")
            assertEquals("updated", server.files["/new/sync.json"])
        }
    }

    @Test
    fun connectionTestRequiresAWebDavAnswer() = runBlocking {
        assertFailsWith<IOException> { WebDavSyncTransport(MovedServer(302).client).testConnection(config) }
        assertFalse(WebDavSyncTransport(MovedServer(307, propfindCode = 200).client).testConnection(config))
        assertTrue(WebDavSyncTransport(MovedServer(307).client).testConnection(config))
        assertTrue(
            WebDavSyncTransport(MovedServer(302).client)
                .testConnection(config.copy(webDavBaseUrl = "https://dav.example.com/new")),
        )
    }

    @Test
    fun existingCollectionMayAnswerMkcolWithAMovedPermanentlyRedirectOnly() = runBlocking {
        WebDavSyncTransport(MovedServer(301).client).ensureCollection(config, listOf("folder"))
        assertFailsWith<IOException> {
            WebDavSyncTransport(MovedServer(302).client).ensureCollection(config, listOf("folder"))
        }
        Unit
    }

    @Test
    fun syncThroughAMovedPathDoesNotRecordAnUpload() = runBlocking {
        val server = MovedServer(302)
        val seedDb = DialbirdDatabase.buildJvmInMemoryDatabase()
        val db = DialbirdDatabase.buildJvmInMemoryDatabase()
        try {
            val transport = WebDavSyncTransport(server.client)
            val seed = UserSyncRepository(seedDb, InMemoryPreferencesStore(), InMemorySecretStore(), transport)
            assertIs<UserSyncResult.Success>(
                seed.syncNow(config.copy(webDavBaseUrl = "https://dav.example.com/new"), deviceId = "seed"),
            )
            val before = server.files.toMap()
            assertEquals(1, before.size)

            val repo = UserSyncRepository(db, InMemoryPreferencesStore(), InMemorySecretStore(), transport)
            assertIs<UserSyncResult.Failed>(repo.syncNow(config, deviceId = "local"))
            assertEquals(0L, repo.loadTombstones().lastSuccessfulUploadEpochMs)
            assertEquals(before, server.files.toMap())
        } finally {
            seedDb.close()
            db.close()
        }
    }

    @Test
    fun sharedRedirectRuleRewritesOnlyWhenTheCallerAllowsIt() {
        for (code in listOf(301, 302, 303)) {
            assertEquals("GET", GuardedHttpExecutor.redirectedMethod("POST", code, rejectMethodRewrite = false))
            assertEquals("HEAD", GuardedHttpExecutor.redirectedMethod("HEAD", code, rejectMethodRewrite = true))
            val error = assertFailsWith<HttpMethodRewriteException> {
                GuardedHttpExecutor.redirectedMethod("PUT", code, rejectMethodRewrite = true)
            }
            assertEquals(code, error.statusCode)
        }
        assertEquals("PUT", GuardedHttpExecutor.redirectedMethod("PUT", 308, rejectMethodRewrite = true))
        val spec = HttpRequestSpec(url = "https://dav.example.com/", method = "PUT")
        assertNotEquals(spec, spec.copy(rejectMethodRewrite = true))
    }
}
