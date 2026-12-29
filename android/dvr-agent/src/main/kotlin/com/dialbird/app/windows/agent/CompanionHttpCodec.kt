package com.dialbird.app.windows.agent

import com.dialbird.app.vm.core.DvrScheduleErrorReason
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Locale
import java.util.concurrent.TimeUnit

internal data class CompanionHttpRequest(
    val method: String,
    val target: String,
    val headers: Map<String, String>,
    val body: ByteArray,
    val authorized: Boolean = false,
)

internal sealed class CompanionParseResult {
    data class Ok(val request: CompanionHttpRequest) : CompanionParseResult()
    data class Error(val statusCode: Int, val message: String) : CompanionParseResult()
}

/**
 * HTTP/1.1 framing, deadline-bounded request parsing, range parsing, and JSON/status response
 * serialization for [LanDvrCompanionServer].
 */
internal object CompanionHttpCodec {
    const val MAX_HEADER_BYTES = 64 * 1024
    const val MAX_BODY_BYTES = 4 * 1024 * 1024L
    const val MAX_PAIR_BODY_BYTES = 16 * 1024L
    const val HEADER_READ_DEADLINE_MS = 10_000L
    const val REQUEST_READ_DEADLINE_MS = HEADER_READ_DEADLINE_MS

    fun applyRemainingReadTimeout(
        socket: Socket?,
        deadlineNs: Long,
        input: BufferedInputStream,
    ): Boolean {
        if (deadlineNs == Long.MAX_VALUE || input.available() > 0) return true
        val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
        if (remainingMs <= 0L) return false
        socket?.soTimeout = remainingMs.coerceIn(1L, REQUEST_READ_DEADLINE_MS).toInt()
        return true
    }

    /**
     * Reads an HTTP request with bounded header/body size and total wall-clock read deadline.
     *
     * Enforces [isModuleEnabled] before authenticating or allocating body buffers (`VP2-OPS-06`),
     * and invokes [checkAuthorized] at most ONCE per non-public request so the credential vault is
     * never decrypted twice on the same request (`VP2-OPS-06`).
     */
    fun readHttpRequest(
        input: BufferedInputStream,
        socket: Socket? = null,
        requestDeadlineNs: Long = Long.MAX_VALUE,
        isModuleEnabled: () -> Boolean = { true },
        checkAuthorized: (Map<String, String>) -> Boolean,
    ): CompanionParseResult {
        val headerBuf = ByteArrayOutputStream()
        var foundEnd = false
        var b0 = 0
        var b1 = 0
        var b2 = 0
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            if (!applyRemainingReadTimeout(socket, requestDeadlineNs, input)) {
                return CompanionParseResult.Error(408, "Request Timeout")
            }
            val b = try {
                input.read()
            } catch (_: java.net.SocketTimeoutException) {
                return CompanionParseResult.Error(408, "Request Timeout")
            }
            if (b < 0) return CompanionParseResult.Error(400, "Bad HTTP request")
            headerBuf.write(b)
            if (b0 == '\r'.code && b1 == '\n'.code && b2 == '\r'.code && b == '\n'.code) {
                foundEnd = true
                break
            }
            b0 = b1
            b1 = b2
            b2 = b
        }
        if (!foundEnd) {
            return CompanionParseResult.Error(431, "Request Header Fields Too Large")
        }
        val lines = headerBuf.toString(Charsets.ISO_8859_1).split("\r\n")
        val requestLine = lines.firstOrNull()?.split(' ') ?: return CompanionParseResult.Error(400, "Bad HTTP request")
        if (requestLine.size < 2) return CompanionParseResult.Error(400, "Bad HTTP request")
        val method = requestLine[0].uppercase(Locale.ROOT)
        val target = requestLine[1]
        val pathOnly = target.substringBefore('?')
        val headers = HashMap<String, String>()
        var contentLengthHeaderCount = 0
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isBlank()) continue
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim().lowercase(Locale.ROOT)
                val value = line.substring(idx + 1).trim()
                if (name == "content-length") {
                    contentLengthHeaderCount++
                    if (contentLengthHeaderCount > 1) {
                        return CompanionParseResult.Error(400, "Duplicate Content-Length header")
                    }
                } else if (name == "transfer-encoding" && value.isNotEmpty()) {
                    return CompanionParseResult.Error(501, "Transfer-Encoding is not supported")
                }
                headers[name] = value
            }
        }
        val rawLengthHeader = headers["content-length"]
        val contentLength = if (rawLengthHeader != null) {
            val parsedLen = rawLengthHeader.toLongOrNull()
            if (parsedLen == null || parsedLen < 0L) {
                return CompanionParseResult.Error(400, "Invalid Content-Length")
            }
            if (parsedLen > MAX_BODY_BYTES) {
                return CompanionParseResult.Error(413, "Payload Too Large")
            }
            if (pathOnly == "/api/dvr/pair" && parsedLen > MAX_PAIR_BODY_BYTES) {
                return CompanionParseResult.Error(413, "Payload Too Large")
            }
            if (pathOnly == "/api/dvr/probe" && parsedLen > 0L) {
                return CompanionParseResult.Error(413, "Payload Too Large")
            }
            parsedLen.toInt()
        } else {
            0
        }
        if (!isModuleEnabled()) {
            return CompanionParseResult.Error(403, "DVR module is disabled")
        }
        // Reject unauthenticated requests BEFORE allocating body buffers or waiting on slow request bodies.
        val isPublicRoute = (method == "GET" && pathOnly == "/api/dvr/probe") ||
            (method == "POST" && pathOnly == "/api/dvr/pair")
        val authorized = if (!isPublicRoute) {
            if (!checkAuthorized(headers)) {
                return CompanionParseResult.Error(401, "Unauthorized companion client")
            }
            true
        } else {
            false
        }
        val body = if (contentLength == 0) ByteArray(0) else ByteArray(contentLength)
        var off = 0
        while (off < contentLength) {
            if (!applyRemainingReadTimeout(socket, requestDeadlineNs, input)) {
                return CompanionParseResult.Error(408, "Request Timeout")
            }
            val r = try {
                input.read(body, off, contentLength - off)
            } catch (_: java.net.SocketTimeoutException) {
                return CompanionParseResult.Error(408, "Request Timeout")
            }
            if (r < 0) return CompanionParseResult.Error(400, "Truncated request body")
            off += r
        }
        return CompanionParseResult.Ok(
            CompanionHttpRequest(
                method = method,
                target = target,
                headers = headers,
                body = body,
                authorized = authorized,
            ),
        )
    }

    fun writeErrorJson(
        json: Json,
        output: OutputStream,
        code: Int,
        errorMessage: String,
        reason: DvrScheduleErrorReason? = null,
    ) {
        writeJsonResponse(
            output = output,
            code = code,
            jsonBody = json.encodeToString(
                CompanionErrorDto.serializer(),
                CompanionErrorDto(error = errorMessage, code = reason?.name),
            ),
        )
    }

    fun writeJsonResponse(
        output: OutputStream,
        code: Int,
        jsonBody: String,
        extraHeaders: String = "",
    ) {
        val reason = when (code) {
            200 -> "OK"
            201 -> "Created"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            408 -> "Request Timeout"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            416 -> "Range Not Satisfiable"
            429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            501 -> "Not Implemented"
            502 -> "Bad Gateway"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val bytes = jsonBody.toByteArray(Charsets.UTF_8)
        writeHeaders(output, code, reason, "application/json; charset=utf-8", bytes.size.toLong(), extraHeaders)
        output.write(bytes)
        output.flush()
    }

    fun writeHeaders(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        contentLength: Long,
        extraHeaders: String = "",
    ) {
        val hdr = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: $contentLength\r\n" +
            "Connection: close\r\n" +
            extraHeaders +
            "\r\n"
        output.write(hdr.toByteArray(Charsets.ISO_8859_1))
    }

    fun writeRangeNotSatisfiable(output: OutputStream, totalLen: Long) {
        writeHeaders(
            output = output,
            code = 416,
            reason = "Range Not Satisfiable",
            contentType = "text/plain",
            contentLength = 0L,
            extraHeaders = "Content-Range: bytes */$totalLen\r\n",
        )
        output.flush()
    }

    fun parseQueryParams(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            if (idx <= 0) null
            else {
                val value = runCatching { java.net.URLDecoder.decode(pair.substring(idx + 1), Charsets.UTF_8) }
                    .getOrElse { pair.substring(idx + 1) }
                pair.substring(0, idx) to value
            }
        }.toMap()
    }

    fun parsePartIndexParam(raw: String?): Int? {
        if (raw == null) return 0
        return raw.toIntOrNull()?.takeIf { it >= 0 }
    }

    fun parseByteRange(rangeHeader: String?, totalLen: Long): Triple<Long, Long, Boolean>? {
        if (rangeHeader.isNullOrBlank()) {
            return Triple(0L, (totalLen - 1L).coerceAtLeast(0L), false)
        }
        if (!rangeHeader.startsWith("bytes=", ignoreCase = true)) {
            return Triple(0L, (totalLen - 1L).coerceAtLeast(0L), false)
        }
        if (totalLen <= 0L) return null
        val spec = rangeHeader.substringAfter('=').substringBefore(',').trim()
        if ('-' !in spec) return null
        val startStr = spec.substringBefore('-').trim()
        val endStr = spec.substringAfter('-', "").trim()
        if (startStr.isEmpty() && endStr.isEmpty()) return null

        val start: Long
        val end: Long
        if (startStr.isEmpty()) {
            val suffix = endStr.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            start = (totalLen - suffix).coerceAtLeast(0L)
            end = totalLen - 1L
        } else {
            val parsedStart = startStr.toLongOrNull() ?: return null
            if (parsedStart < 0L || parsedStart >= totalLen) return null
            start = parsedStart
            if (endStr.isEmpty()) {
                end = totalLen - 1L
            } else {
                val parsedEnd = endStr.toLongOrNull() ?: return null
                if (parsedEnd < start) return null
                end = parsedEnd.coerceAtMost(totalLen - 1L)
            }
        }
        return Triple(start, end, true)
    }
}
