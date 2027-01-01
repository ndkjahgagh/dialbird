package com.dialbird.app.data.config

import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A single, memory-only browser session bound to the listener generation and the pairing peer. */
internal class LanPhoneAccess(
    private val session: LanPhoneSession,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val current: () -> Boolean,
) {
    private val created = nowMs()
    @Volatile private var lastContact = created
    @Volatile private var owner: String? = null
    private val pairing = AtomicBoolean(false)
    private val commands = Mutex()
    private val secret = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

    fun isCurrent(): Boolean {
        val now = nowMs()
        return current() && now - created < 120 * 60_000L && now - lastContact < 10 * 60_000L
    }

    suspend fun dispatch(
        head: LanHttpFrameParser.ParsedHttpHead,
        peer: String,
        out: OutputStream,
        verifyPin: () -> Boolean,
        readBody: () -> String?,
    ) {
        fun reply(status: Int, body: String = """{"ok":false}""") =
            LanHttpFrameParser.writeResponse(out, status, "application/json", body)
        if (!isCurrent()) return reply(403)
        if (head.method == "GET" && head.path == "/") {
            return LanHttpFrameParser.writeResponse(out, 200, "text/html; charset=utf-8", session.page)
        }
        if (head.method != "POST" || head.headers["origin"].isNullOrBlank()) return reply(403)
        if (head.path == "/pair") {
            if (owner != null || !pairing.compareAndSet(false, true)) return reply(409)
            try {
                if (owner != null || !isCurrent()) return reply(409)
                if (!verifyPin()) return
                if (!session.pair() || !isCurrent()) return reply(403)
                owner = peer
                lastContact = nowMs()
                return reply(200, """{"ok":true,"session":"$secret"}""")
            } finally {
                pairing.set(false)
            }
        }
        val offered = head.headers["x-dialbird-session"].orEmpty()
        if (owner != peer || !MessageDigest.isEqual(secret.toByteArray(), offered.toByteArray())) return reply(403)
        if (head.path == "/disconnect") {
            try {
                reply(200, """{"ok":true}""")
            } finally {
                session.disconnect()
            }
            return
        }
        if (head.path != "/control") return reply(403)
        val body = readBody() ?: return
        commands.withLock {
            if (!isCurrent()) return reply(403)
            val response = try {
                session.command(body)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                return reply(400)
            }
            if (response == null || !isCurrent()) return reply(403)
            lastContact = nowMs()
            reply(200, response)
        }
    }
}
