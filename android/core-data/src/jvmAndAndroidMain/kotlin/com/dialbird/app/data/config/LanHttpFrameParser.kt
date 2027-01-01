package com.dialbird.app.data.config

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream

/**
 * Two-phase HTTP/1.1 frame parser and response writer for [LanOnboardingServer].
 *
 * Phase 1 ([readHttpHead]) reads ONLY the request line and headers (<= 32 KiB), rejecting duplicate
 * security-critical headers and CL+TE request smuggling BEFORE any body allocation occurs.
 * Phase 2 ([readHttpBody]) reads the body strictly up to the caller's route-specific byte cap AFTER
 * Host, Origin, route existence, and PIN verification succeed, streaming chunked bodies through a
 * fixed 16 KiB buffer to avoid multi-megabyte heap amplification on low-RAM Android TV devices.
 */
internal object LanHttpFrameParser {
    const val MAX_HEADER_BYTES = 32 * 1024
    const val REQUEST_READ_DEADLINE_MS = 15_000L
    private const val STREAM_CHUNK_BUFFER_BYTES = 16 * 1024

    private val SINGLE_OCCURRENCE_HEADERS = setOf(
        "host",
        "origin",
        "content-length",
        "transfer-encoding",
        "x-setup-pin",
        "x-dialbird-session",
        "x-backup-passphrase",
        "x-backup-passphrase-b64",
    )

    data class ParsedHttpHead(
        val method: String = "",
        val path: String = "",
        val query: String = "",
        val headers: Map<String, String> = emptyMap(),
        val isChunked: Boolean = false,
        val contentLength: Long = 0L,
        val statusErrorCode: Int = 0,
        val statusErrorMessage: String = "",
    )

    sealed class BodyReadResult {
        data class Ok(val body: String) : BodyReadResult()
        data class Error(val httpStatus: Int, val message: String) : BodyReadResult()
    }

    private class PayloadTooLargeException(message: String) : RuntimeException(message)

    fun isAllowedLanAddress(addr: InetAddress?): Boolean {
        if (addr == null) return false
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress) return true
        if (addr is Inet6Address) {
            val b0 = addr.address[0].toInt() and 0xFE
            if (b0 == 0xFC) return true
        }
        return false
    }

    fun parseLiteralIpBytes(raw: String): ByteArray? {
        val clean = raw.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
        if (clean.isEmpty()) return null
        if (':' in clean) {
            if (!clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) {
                return null
            }
            return runCatching {
                val addr = InetAddress.getByName(clean)
                if (addr is Inet6Address) addr.address else null
            }.getOrNull()
        }
        val parts = clean.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val v = p.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return bytes
    }

    fun sameHostOrIp(a: String, b: String): Boolean {
        val bytesA = parseLiteralIpBytes(a) ?: return false
        val bytesB = parseLiteralIpBytes(b) ?: return false
        return bytesA.contentEquals(bytesB)
    }

    private fun applyRemainingTimeout(socket: Socket, deadlineNanos: Long) {
        val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
        if (remainingMs <= 0L) {
            throw SocketTimeoutException("Request read deadline exceeded")
        }
        socket.soTimeout = remainingMs.coerceIn(1L, REQUEST_READ_DEADLINE_MS).toInt()
    }

    fun readHttpHead(socket: Socket, input: BufferedInputStream, deadlineNanos: Long): ParsedHttpHead? {
        return try {
            val headerBuf = ByteArrayOutputStream(1024)
            var prev4 = 0
            var count = 0
            var foundEnd = false
            while (count < MAX_HEADER_BYTES) {
                if (System.nanoTime() - deadlineNanos >= 0L) {
                    return ParsedHttpHead(statusErrorCode = 408, statusErrorMessage = "Request timed out")
                }
                if (input.available() == 0) {
                    applyRemainingTimeout(socket, deadlineNanos)
                }
                val b = input.read()
                if (b < 0) return null
                headerBuf.write(b)
                count++
                prev4 = ((prev4 shl 8) or (b and 0xFF))
                if (prev4 == 0x0D0A0D0A) {
                    foundEnd = true
                    break
                }
            }
            if (!foundEnd) {
                return ParsedHttpHead(statusErrorCode = 431, statusErrorMessage = "Request headers too large")
            }
            val rawHeaders = headerBuf.toString("UTF-8")
            val lines = rawHeaders.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return null
            val reqParts = lines[0].split(' ')
            if (reqParts.size < 2) {
                return ParsedHttpHead(statusErrorCode = 400, statusErrorMessage = "Malformed request line")
            }
            val method = reqParts[0].uppercase(Locale.US)
            val fullTarget = reqParts[1]
            val qIdx = fullTarget.indexOf('?')
            val path = if (qIdx >= 0) fullTarget.substring(0, qIdx) else fullTarget
            val query = if (qIdx >= 0) fullTarget.substring(qIdx + 1) else ""
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until lines.size) {
                val cIdx = lines[i].indexOf(':')
                if (cIdx <= 0) {
                    return ParsedHttpHead(
                        method = method,
                        path = path,
                        query = query,
                        headers = headers,
                        statusErrorCode = 400,
                        statusErrorMessage = "Malformed HTTP header",
                    )
                }
                val name = lines[i].substring(0, cIdx).trim().lowercase(Locale.US)
                val value = lines[i].substring(cIdx + 1).trim()
                if (name in SINGLE_OCCURRENCE_HEADERS && name in headers) {
                    return ParsedHttpHead(
                        method = method,
                        path = path,
                        query = query,
                        headers = headers,
                        statusErrorCode = 400,
                        statusErrorMessage = "Duplicate $name header",
                    )
                }
                headers[name] = value
            }

            val teHeader = headers["transfer-encoding"]
            val teRaw = teHeader?.trim()?.lowercase(Locale.US).orEmpty()
            val lenHdr = headers["content-length"]
            if (teHeader != null && lenHdr != null) {
                return ParsedHttpHead(
                    method = method,
                    path = path,
                    query = query,
                    headers = headers,
                    statusErrorCode = 400,
                    statusErrorMessage = "Ambiguous Transfer-Encoding and Content-Length",
                )
            }
            val isChunked = if (teHeader != null) {
                if (teRaw != "chunked") {
                    return ParsedHttpHead(
                        method = method,
                        path = path,
                        query = query,
                        headers = headers,
                        statusErrorCode = 400,
                        statusErrorMessage = "Unsupported Transfer-Encoding",
                    )
                }
                true
            } else {
                false
            }
            val contentLength = if (!isChunked && lenHdr != null) {
                val parsed = lenHdr.trim().toLongOrNull()
                if (parsed == null || parsed < 0L) {
                    return ParsedHttpHead(
                        method = method,
                        path = path,
                        query = query,
                        headers = headers,
                        statusErrorCode = 400,
                        statusErrorMessage = "Invalid Content-Length",
                    )
                }
                parsed
            } else {
                0L
            }

            ParsedHttpHead(
                method = method,
                path = path,
                query = query,
                headers = headers,
                isChunked = isChunked,
                contentLength = contentLength,
            )
        } catch (_: SocketTimeoutException) {
            ParsedHttpHead(statusErrorCode = 408, statusErrorMessage = "Request timed out")
        }
    }

    fun readHttpBody(
        socket: Socket,
        input: BufferedInputStream,
        head: ParsedHttpHead,
        maxBodyBytes: Int,
        deadlineNanos: Long,
        payloadTooLargeMessage: String,
    ): BodyReadResult {
        if (maxBodyBytes <= 0) {
            if (!head.isChunked && head.contentLength == 0L) return BodyReadResult.Ok("")
            return BodyReadResult.Error(413, payloadTooLargeMessage)
        }
        return try {
            val bodyBytes = if (head.isChunked) {
                readChunkedBody(socket, input, maxBodyBytes, deadlineNanos, payloadTooLargeMessage)
            } else {
                if (head.contentLength > maxBodyBytes.toLong()) {
                    return BodyReadResult.Error(413, payloadTooLargeMessage)
                }
                val lenInt = head.contentLength.toInt()
                if (lenInt == 0) {
                    ByteArray(0)
                } else {
                    val buf = ByteArray(lenInt)
                    var readTotal = 0
                    while (readTotal < lenInt) {
                        applyRemainingTimeout(socket, deadlineNanos)
                        val n = input.read(buf, readTotal, lenInt - readTotal)
                        if (n < 0) break
                        readTotal += n
                    }
                    if (readTotal < lenInt) {
                        return BodyReadResult.Error(400, "Truncated request body")
                    }
                    buf
                }
            }
            BodyReadResult.Ok(String(bodyBytes, Charsets.UTF_8))
        } catch (tooLarge: PayloadTooLargeException) {
            BodyReadResult.Error(413, tooLarge.message ?: payloadTooLargeMessage)
        } catch (_: SocketTimeoutException) {
            BodyReadResult.Error(408, "Request timed out")
        } catch (_: Exception) {
            BodyReadResult.Error(400, "Malformed request body")
        }
    }

    private fun readChunkedBody(
        socket: Socket,
        input: BufferedInputStream,
        maxBodyBytes: Int,
        deadlineNanos: Long,
        payloadTooLargeMessage: String,
    ): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBodyBytes, STREAM_CHUNK_BUFFER_BYTES))
        val transferBuf = ByteArray(STREAM_CHUNK_BUFFER_BYTES)
        var totalWritten = 0L
        while (true) {
            val sizeLine = readCrlfLine(socket, input, deadlineNanos) ?: throw EOFException("Unexpected EOF in chunk header")
            val chunkSize = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw IllegalArgumentException("Bad chunk size")
            if (chunkSize < 0L) throw IllegalArgumentException("Negative chunk")
            if (chunkSize == 0L) {
                readCrlfLine(socket, input, deadlineNanos)
                break
            }
            if (chunkSize > maxBodyBytes.toLong() || totalWritten + chunkSize > maxBodyBytes.toLong()) {
                throw PayloadTooLargeException(payloadTooLargeMessage)
            }
            var remaining = chunkSize.toInt()
            while (remaining > 0) {
                applyRemainingTimeout(socket, deadlineNanos)
                val toRead = minOf(remaining, transferBuf.size)
                val n = input.read(transferBuf, 0, toRead)
                if (n < 0) throw EOFException("Truncated chunk payload")
                out.write(transferBuf, 0, n)
                remaining -= n
                totalWritten += n.toLong()
            }
            val trailing = readCrlfLine(socket, input, deadlineNanos) ?: throw EOFException("Missing chunk CRLF")
            if (trailing.isNotEmpty()) throw IllegalArgumentException("Unexpected bytes after chunk payload")
        }
        return out.toByteArray()
    }

    private fun readCrlfLine(socket: Socket, input: BufferedInputStream, deadlineNanos: Long): String? {
        val buf = ByteArrayOutputStream(64)
        var prev = 0
        while (buf.size() < 4096) {
            if (System.nanoTime() - deadlineNanos >= 0L) {
                throw SocketTimeoutException("Request read deadline exceeded")
            }
            if (input.available() == 0) {
                applyRemainingTimeout(socket, deadlineNanos)
            }
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code && prev == '\r'.code) {
                val raw = buf.toByteArray()
                val len = (raw.size - 1).coerceAtLeast(0)
                return String(raw, 0, len, Charsets.ISO_8859_1)
            }
            buf.write(b)
            prev = b
        }
        throw IllegalArgumentException("Line too long")
    }

    fun writeResponse(
        out: OutputStream,
        status: Int,
        contentType: String,
        body: String,
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            408 -> "Request Timeout"
            413 -> "Payload Too Large"
            429 -> "Too Many Requests"
            431 -> "Request Header Fields Too Large"
            500 -> "Internal Server Error"
            503 -> "Service Unavailable"
            else -> "Error"
        }
        val cspHeader = if (contentType.startsWith("text/html", ignoreCase = true)) {
            "Content-Security-Policy: default-src 'self'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'\r\n" +
                "X-Frame-Options: DENY\r\n"
        } else {
            ""
        }
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            cspHeader +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    /**
     * P52: Streams a JSON response using HTTP/1.1 `Transfer-Encoding: chunked` (and optional
     * level-1 gzip when [gzip] is true) so multi-megabyte payloads never materialize as a single
     * `String` + `ByteArray` in heap.
     */
    fun writeChunkedJsonResponse(
        out: OutputStream,
        status: Int,
        gzip: Boolean,
        writeBody: (OutputStream) -> Unit,
    ) {
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            404 -> "Not Found"
            500 -> "Internal Server Error"
            else -> "Error"
        }
        val encHeader = if (gzip) "Content-Encoding: gzip\r\nVary: Accept-Encoding\r\n" else ""
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json\r\n" +
            encHeader +
            "Transfer-Encoding: chunked\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        val chunkedOut = ChunkedOutputStream(out)
        if (gzip) {
            val gz = object : GZIPOutputStream(chunkedOut, 16 * 1024) {
                init {
                    def.setLevel(Deflater.BEST_SPEED)
                }
            }
            // ChunkedOutputStream.close inherits OutputStream's no-op close.
            // Closing gzip releases the native deflater on failure as well.
            gz.use { writeBody(it) }
        } else {
            writeBody(chunkedOut)
            chunkedOut.flush()
        }
        chunkedOut.finish()
        out.flush()
    }

    private class ChunkedOutputStream(private val target: OutputStream) : OutputStream() {
        private val buf = ByteArray(16 * 1024)
        private var pos = 0
        private var finished = false

        override fun write(b: Int) {
            buf[pos++] = b.toByte()
            if (pos >= buf.size) flushChunk()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var rem = len
            while (rem > 0) {
                val space = buf.size - pos
                val take = minOf(space, rem)
                System.arraycopy(b, offset, buf, pos, take)
                pos += take
                offset += take
                rem -= take
                if (pos >= buf.size) flushChunk()
            }
        }

        private fun flushChunk() {
            if (pos <= 0) return
            val hex = Integer.toHexString(pos) + "\r\n"
            target.write(hex.toByteArray(Charsets.US_ASCII))
            target.write(buf, 0, pos)
            target.write(CRLF_BYTES)
            pos = 0
        }

        override fun flush() {
            flushChunk()
            target.flush()
        }

        fun finish() {
            if (finished) return
            finished = true
            flushChunk()
            target.write(FINAL_CHUNK_BYTES)
            target.flush()
        }

        companion object {
            private val CRLF_BYTES = "\r\n".toByteArray(Charsets.US_ASCII)
            private val FINAL_CHUNK_BYTES = "0\r\n\r\n".toByteArray(Charsets.US_ASCII)
        }
    }

    /**
     * Unified JSON string escaper that is also safe when embedded inside HTML `<script>` blocks
     * (escapes `<`, `>`, `&`, `\u2028`, `\u2029` in addition to RFC 8259 control characters).
     */
    fun jsonEscape(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '<' -> sb.append("\\u003c")
                '>' -> sb.append("\\u003e")
                '&' -> sb.append("\\u0026")
                '\u2028' -> sb.append("\\u2028")
                '\u2029' -> sb.append("\\u2029")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun htmlEscape(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }
}
