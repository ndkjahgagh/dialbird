package com.dialbird.app.data.config

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LanPhoneAccessTest {
    private class Host {
        var time = 0L
        var active = true
        var calls = 0
        val phone = LanPhoneAccess(
            LanPhoneSession("<html>Remote</html>", { true }, { calls++; """{"ok":true}""" }, { active = false }),
            nowMs = { time },
            current = { active },
        )

        private val dispatcher = LanRouteDispatcher(
            json = Json,
            onAddSource = { _, _ -> error("No setup") },
            onImportBackupJson = { error("No import") },
            onExportBackupJson = { error("No export") },
            onImportBackupJsonWithPassphrase = null,
            zoneIdProvider = { ZoneId.of("UTC") },
            onConfigureJellyfin = null,
            onConfigureSmb = null,
            editorHandler = null,
            resolveEditorHtml = { error("No editor") },
            buildSetupHtml = { "setup" },
            verifyPin = { _, pin, _ -> PinCheckResult(pin == "123456", 403) },
            onSessionBurned = {},
            validateFieldLengths = { _, _ -> null },
        )

        suspend fun call(
            path: String,
            status: Int,
            token: String = "",
            peer: String = "one",
            pin: String = "123456",
            body: String = "{}",
            remote: Boolean = true,
            method: String = "POST",
        ): String {
            val output = ByteArrayOutputStream()
            val input = BufferedInputStream(ByteArrayInputStream(body.toByteArray()))
            val head = LanHttpFrameParser.ParsedHttpHead(
                method = method, path = path, contentLength = body.length.toLong(),
                headers = mapOf("x-setup-pin" to pin, "origin" to "https://example.invalid", "x-dialbird-session" to token),
            )
            val socket = object : Socket() { override fun setSoTimeout(timeout: Int) = Unit }
            dispatcher.dispatch(
                socket, input, output, head, peer, "en", System.nanoTime() + 5_000_000_000L,
                LanRouteDispatcher.SessionSnapshot(false, false, if (remote) phone else null),
            )
            val text = output.toString("UTF-8")
            assertTrue(text.startsWith("HTTP/1.1 $status "), text.take(80))
            if (status == 403) assertEquals(body.length, input.available())
            return text.substringAfter("\r\n\r\n")
        }

        suspend fun pair() = Json.parseToJsonElement(call("/pair", 200)).jsonObject.getValue("session").jsonPrimitive.content
    }

    @Test fun onlyOnePhoneCanPairAndItCannotReachAdministrativeRoutes() = runBlocking {
        val host = Host()
        assertEquals("<html>Remote</html>", host.call("/", 200, method = "GET"))
        host.call("/pair", 403, pin = "000000")
        host.call("/control", 403)
        val token = host.pair()
        assertTrue(token.length > 32)
        host.call("/pair", 409)
        host.call("/control", 403, token, peer = "other")
        host.call("/control", 403, "not-the-session")
        host.call("/control", 413, token, body = "x".repeat(2049))
        host.call("/editor", 403, token, method = "GET")
        for (path in listOf("/api/source", "/api/clone-export", "/api/import", "/api/editor/channels", "/api/smb")) {
            host.call(path, 403, token)
        }
        assertEquals(0, host.calls)
        host.call("/control", 200, token)
        assertEquals(1, host.calls)
        host.call("/disconnect", 200, token)
        assertFalse(host.active)
        host.call("/control", 403, token)
        val fresh = Host()
        fresh.pair()
        fresh.call("/control", 403, token)
        assertEquals("setup", fresh.call("/", 200, remote = false, method = "GET"))
    }

    @Test fun idleAndAbsoluteDeadlinesAreEnforcedOnEveryCommand() = runBlocking {
        val idle = Host()
        val first = idle.pair()
        idle.time = 600_000L
        idle.call("/control", 403, first)
        val busy = Host()
        val second = busy.pair()
        for (step in 1..23) {
            busy.time += 300_000L
            busy.call("/control", 200, second)
        }
        busy.time += 300_000L
        busy.call("/control", 403, second)
        assertEquals(23, busy.calls)
    }
}
