package com.dialbird.app

import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.plex.PlexClient
import com.dialbird.app.plex.PlexResourceServer
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlexServerDiscoveryTest {
    private val lan = "https://192-168-0-50.abc.plex.direct:32400"
    private val wan = "https://203-0-113-20.abc.plex.direct:32400"
    private val routes = """[
        {"uri":"$lan","address":"192.168.0.50","local":true},
        {"uri":"$wan","address":"203.0.113.20","local":false}
    ]"""

    private fun resource(
        id: String?,
        provides: String,
        product: String = "Plex Media Server",
        owned: Boolean = true,
        connections: String = routes,
    ): String {
        val identifier = id?.let { """"clientIdentifier":"$it",""" }.orEmpty()
        return """{$identifier"name":"Library","product":"$product","owned":$owned,
            "provides":"$provides","accessToken":"v2-$id","connections":$connections}"""
    }

    private fun servers(vararg ids: String): String = ids.joinToString(
        separator = "", prefix = """<MediaContainer size="${ids.size}">""", postfix = "</MediaContainer>",
    ) { id ->
        """<Server machineIdentifier="$id" name="Library" owned="1" accessToken="xml-token" address="203.0.113.99" port="32400"/>"""
    }

    // The final application interceptor handles every request without opening a socket.
    private suspend fun discover(
        vararg resources: String,
        xml: String? = null,
        xmlStatus: Int? = 200,
        identity: String? = null,
    ): List<PlexResourceServer> {
        val requests = CopyOnWriteArrayList<Request>()
        val fakeDns = object : Dns {
            override fun lookup(hostname: String) = when (hostname) {
                "192-168-0-50.abc.plex.direct" -> listOf(InetAddress.getByName("192.168.0.50"))
                "203-0-113-20.abc.plex.direct" -> listOf(InetAddress.getByName("203.0.113.20"))
                "plex.tv" -> listOf(InetAddress.getByName("203.0.113.10"))
                else -> listOf(InetAddress.getByName("203.0.113.10"))
            }
        }
        val http = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests.add(request)
                val fallback = request.url.encodedPath == "/pms/servers.xml"
                val code = if (fallback) xmlStatus ?: throw IOException("Offline") else 200
                val body = when (request.url.encodedPath) {
                    "/pms/servers.xml" -> xml.orEmpty()
                    "/identity" -> """{"MediaContainer":{"machineIdentifier":"$identity"}}"""
                    else -> resources.joinToString(",", "[", "]")
                }
                val type = if (fallback) "application/xml" else "application/json"
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(code).message(if (code == 200) "OK" else "Unavailable")
                    .body(body.toResponseBody(type.toMediaType())).build()
            }
            .build()

        val result = PlexClient(IptvHttpClient(http)).fetchResources("account-token", "test-client")
        val cloud = requests.filter { it.url.host == "plex.tv" }
        val probes = requests - cloud.toSet()
        assertEquals(if (xml == null) 1 else 2, cloud.size)
        assertEquals("/api/v2/resources", requests.first().url.encodedPath)
        if (xml != null) {
            assertEquals("https://plex.tv/pms/servers.xml", cloud.last().url.toString())
            assertEquals("application/xml", cloud.last().header("Accept"))
        }
        assertEquals(identity == null, probes.isEmpty())
        for (probe in probes) {
            assertTrue(probe.url.toString() in listOf("$lan/identity", "$wan/identity"))
            assertNull(probe.header("X-Plex-Token"))
        }
        for (request in cloud) {
            assertEquals("GET", request.method)
            assertEquals("https", request.url.scheme)
            assertEquals("plex.tv", request.url.host)
            assertEquals("account-token", request.header("X-Plex-Token"))
            assertEquals("test-client", request.header("X-Plex-Client-Identifier"))
        }
        return result
    }

    @Test
    fun normalServerNeedsOnlyTheResourcesRequest() = runBlocking {
        val server = discover(resource("main", "server")).single()
        assertEquals("main", server.clientIdentifier)
        assertEquals("v2-main", server.accessToken)
    }

    @Test
    fun confirmedControllerUsesTheScopedTokenAndRoutesFromResources() = runBlocking {
        val server = discover(resource("home", "controller"), xml = servers("home"), identity = "home").single()
        assertEquals("home", server.clientIdentifier)
        assertEquals("v2-home", server.accessToken)
        assertEquals(listOf(lan), server.lanBaseUrls)
        assertEquals(listOf(wan), server.wanBaseUrls)
        assertEquals(2, server.connections.size)
    }

    @Test
    fun confirmedSyncServerJoinsThePrimaryExactlyOnce() = runBlocking {
        val result = discover(
            resource("main", "server"), resource("home", "sync"), resource("home", "controller"),
            xml = servers("main", "home", "home", "other"),
            identity = "home",
        )
        assertEquals(listOf("home", "main"), result.map { it.clientIdentifier }.sorted())
        assertEquals("v2-main", result.single { it.clientIdentifier == "main" }.accessToken)
    }

    @Test
    fun matchingNamesAndUnusableOrNonServerDevicesDoNotQualify() = runBlocking {
        val result = discover(
            resource("unconfirmed", "controller"),
            resource("remote", "controller", product = "Plex for Android"),
            resource(null, "sync"),
            resource("shared", "controller", owned = false),
            resource("unreachable", "sync", connections = "[]"),
            xml = servers("unconfirmed-other", "remote", "shared", "unreachable"),
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun malformedUnavailableOrOfflineConfirmationPreservesTheNormalServer() = runBlocking {
        val primary = resource("main", "server")
        val candidate = resource("home", "sync")
        for ((status, body) in listOf(
            200 to """<MediaContainer><Server machineIdentifier="home" """,
            200 to servers("home").substringBefore("</MediaContainer>"),
            200 to servers("home").replace("owned=\"1\"", "owned=\"0\""),
            200 to "<!DOCTYPE MediaContainer>" + servers("home"),
            200 to "<MediaContainer><Device>" + servers("home") + "</Device></MediaContainer>",
            503 to servers("home"),
            null to "",
        )) {
            val result = discover(primary, candidate, xml = body, xmlStatus = status)
            assertEquals(listOf("main"), result.map { it.clientIdentifier }, "Fallback status $status")
        }
    }

    @Test
    fun wrongMachineAtAdvertisedAddressCannotReplaceANormalServer() = runBlocking {
        val result = discover(
            resource("main", "server"), resource("home", "controller"),
            xml = servers("home"), identity = "other",
        )
        assertEquals(listOf("main"), result.map { it.clientIdentifier })
    }

    @Test
    fun unrelatedClientsDoNotTriggerExtraRequests() = runBlocking {
        val result = discover(
            resource("phone", "controller", product = "Plex for Android"),
            resource("shared", "controller", owned = false),
            resource("offline", "sync", connections = "[]"),
            resource("player", "player"),
            resource("relay", "controller", connections = """[{"uri":"$wan","relay":true}]"""),
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun publicHostnameRebindingToLanIpIsBlockedDuringIdentityProbe() = runBlocking {
        val probedHosts = CopyOnWriteArrayList<String>()
        val fakeDns = object : Dns {
            override fun lookup(hostname: String) = when (hostname) {
                "plex.tv" -> listOf(InetAddress.getByName("203.0.113.10"))
                "evil-rebind.example.com" -> listOf(InetAddress.getByName("192.168.0.50"))
                "192-168-0-50.abc.plex.direct" -> listOf(InetAddress.getByName("192.168.0.50"))
                else -> listOf(InetAddress.getByName("203.0.113.20"))
            }
        }
        val rebindRoutes = """[{"uri":"https://evil-rebind.example.com:32400","address":"203.0.113.99","local":false}]"""
        val resourcesJson = listOf(
            resource("main", "server"),
            resource("rebind", "controller", connections = rebindRoutes),
        ).joinToString(",", "[", "]")
        val http = IptvHttpClient.createGuardedClient(upstreamDns = fakeDns, defaultAllowPrivateLan = false)
            .newBuilder()
            .addInterceptor { chain ->
                val request = chain.request()
                val body = when (request.url.encodedPath) {
                    "/pms/servers.xml" -> servers("main", "rebind")
                    "/identity" -> {
                        probedHosts.add(request.url.host)
                        """{"MediaContainer":{"machineIdentifier":"rebind"}}"""
                    }
                    else -> resourcesJson
                }
                val type = if (request.url.encodedPath == "/pms/servers.xml") "application/xml" else "application/json"
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(200).message("OK")
                    .body(body.toResponseBody(type.toMediaType())).build()
            }
            .build()

        val result = PlexClient(IptvHttpClient(http)).fetchResources("account-token", "test-client")
        assertEquals(listOf("main"), result.map { it.clientIdentifier })
        assertFalse("evil-rebind.example.com" in probedHosts)
    }
}
