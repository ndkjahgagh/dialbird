package com.dialbird.windows.spike.agent

import com.dialbird.windows.spike.db.DvrDatabaseFactory
import com.dialbird.windows.spike.db.RecordingJobEntity
import com.dialbird.windows.spike.db.RecordingTickEntity
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.ptr.IntByReference
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private interface Kernel32Pkg : Library {
    fun GetCurrentPackageFullName(packageFullNameLength: IntByReference, packageFullName: CharArray?): Int

    companion object {
        val INSTANCE: Kernel32Pkg = Native.load("kernel32", Kernel32Pkg::class.java)
    }
}

fun detectMsixPackageIdentity(): String {
    return runCatching {
        val len = IntByReference(0)
        val rc = Kernel32Pkg.INSTANCE.GetCurrentPackageFullName(len, null)
        // ERROR_INSUFFICIENT_BUFFER = 122, APPMODEL_ERROR_NO_PACKAGE = 15700
        if (rc == 15700) {
            "unpackaged (APPMODEL_ERROR_NO_PACKAGE)"
        } else if (rc == 122 && len.value > 0) {
            val buf = CharArray(len.value)
            val rc2 = Kernel32Pkg.INSTANCE.GetCurrentPackageFullName(len, buf)
            if (rc2 == 0) String(buf).trimEnd('\u0000') else "unknown (rc=$rc2)"
        } else {
            "unpackaged (rc=$rc)"
        }
    }.getOrElse { "detect-error: ${it.message}" }
}

fun main(args: Array<String>) {
    val opts = parseArgs(args)
    when {
        opts.containsKey("probe") -> {
            println("dialbird-dvr-agent probe:")
            println("  pid=${ProcessHandle.current().pid()}")
            println("  java=${System.getProperty("java.version")} (${System.getProperty("java.home")})")
            println("  package=${detectMsixPackageIdentity()}")
            opts["db"]?.let { dbPath ->
                val (db, pragmaInfo) = DvrDatabaseFactory.open(File(dbPath))
                println("  db=$dbPath ($pragmaInfo)")
                db.close()
            }
        }
        opts.containsKey("serve-loopback") -> runLoopbackServer(opts)
        opts.containsKey("record") -> runRecorder(opts)
        else -> {
            println(
                """
                dialbird-dvr-agent CLI:
                  --probe [--db <path>]
                  --serve-loopback --media <file.ts> --port <port> [--duration-sec 30] [--kbps 8000]
                  --record --source <http-url-or-file> --out <output.ts> --db <dvr.db> [--job-id <id>] [--duration-sec 20] [--tick-ms 250]
                """.trimIndent()
            )
        }
    }
}

private fun runLoopbackServer(opts: Map<String, String>) {
    val mediaFile = File(opts["media"] ?: error("--media required"))
    require(mediaFile.isFile) { "Media file not found: ${mediaFile.absolutePath}" }
    val port = (opts["port"] ?: "18940").toInt()
    val durationSec = (opts["duration-sec"] ?: "35").toLong()
    val kbps = (opts["kbps"] ?: "8000").toLong()
    val bytesPerSec = (kbps * 1000L) / 8L

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 4)
    server.executor = Executors.newCachedThreadPool()
    val running = AtomicBoolean(true)

    server.createContext("/stream.ts") { exchange ->
        exchange.responseHeaders.add("Content-Type", "video/mp2t")
        exchange.sendResponseHeaders(200, 0)
        val buf = ByteArray(64 * 1024)
        val startMs = System.currentTimeMillis()
        var totalSent = 0L
        try {
            exchange.responseBody.use { out ->
                while (running.get() && (System.currentTimeMillis() - startMs) < durationSec * 1000L) {
                    FileInputStream(mediaFile).use { fis ->
                        while (running.get() && (System.currentTimeMillis() - startMs) < durationSec * 1000L) {
                            val n = fis.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            out.flush()
                            totalSent += n
                            val expectedMs = (totalSent * 1000L) / bytesPerSec
                            val elapsedMs = System.currentTimeMillis() - startMs
                            if (expectedMs > elapsedMs) {
                                Thread.sleep((expectedMs - elapsedMs).coerceAtMost(200L))
                            }
                        }
                    }
                }
            }
        } catch (_: Throwable) {
            // Client closed stream
        }
        println("[loopback] client stream finished bytesSent=$totalSent")
    }

    server.start()
    println("[loopback] serving ${mediaFile.name} on http://127.0.0.1:$port/stream.ts for ${durationSec}s (~${kbps} kbps)")
    Thread.sleep(durationSec * 1000L + 500L)
    running.set(false)
    server.stop(0)
    println("[loopback] stopped")
}

private fun runRecorder(opts: Map<String, String>) {
    val source = opts["source"] ?: error("--source required")
    val outFile = File(opts["out"] ?: error("--out required"))
    val dbFile = File(opts["db"] ?: error("--db required"))
    val jobId = opts["job-id"] ?: "job-${System.currentTimeMillis()}"
    val title = opts["title"] ?: "Synthetic Sports Live Recording"
    val channel = opts["channel"] ?: "CH-101 HD"
    val durationSec = (opts["duration-sec"] ?: "20").toLong()
    val tickMs = (opts["tick-ms"] ?: "250").toLong()
    val logFile = opts["log"]?.let(::File)

    outFile.parentFile?.mkdirs()
    val (db, pragmaInfo) = DvrDatabaseFactory.open(dbFile)
    val dao = db.dvrDao()

    val startMs = System.currentTimeMillis()
    val bytesWritten = AtomicLong(0L)
    val dbWrites = AtomicLong(0L)
    val dbErrors = AtomicLong(0L)
    val maxDbWriteNs = AtomicLong(0L)
    val totalDbWriteNs = AtomicLong(0L)
    val running = AtomicBoolean(true)

    fun logLine(msg: String) {
        val line = "[dvr-agent ${System.currentTimeMillis() - startMs}ms] $msg"
        println(line)
        logFile?.let {
            it.parentFile?.mkdirs()
            it.appendText(line + System.lineSeparator())
        }
    }

    logLine("starting jobId=$jobId pkg=${detectMsixPackageIdentity()} db=${dbFile.absolutePath} ($pragmaInfo) out=${outFile.absolutePath}")

    runBlocking {
        dao.upsertJob(
            RecordingJobEntity(
                id = jobId,
                title = title,
                channelName = channel,
                sourceUrl = source,
                outputPath = outFile.absolutePath,
                status = "RECORDING",
                startedAtEpochMs = startMs,
                updatedAtEpochMs = startMs,
                bytesWritten = 0L,
                durationMs = 0L,
                framesProcessed = 0L,
                errorMessage = null
            )
        )
    }

    // Background Room WAL heartbeat writer running concurrently with byte streaming
    val dbTickerThread = Thread({
        var tickIndex = 0L
        while (running.get()) {
            Thread.sleep(tickMs)
            if (!running.get()) break
            tickIndex++
            val now = System.currentTimeMillis()
            val bytes = bytesWritten.get()
            val elapsed = now - startMs
            val approxFrames = (elapsed * 60L) / 1000L
            val t0 = System.nanoTime()
            try {
                runBlocking {
                    dao.updateJobProgress(
                        id = jobId,
                        status = "RECORDING",
                        updatedAt = now,
                        bytesWritten = bytes,
                        durationMs = elapsed,
                        framesProcessed = approxFrames,
                        errorMessage = null
                    )
                    dao.insertTick(
                        RecordingTickEntity(
                            recordingId = jobId,
                            tickIndex = tickIndex,
                            bytesWritten = bytes,
                            durationMs = elapsed,
                            recordedAtEpochMs = now
                        )
                    )
                }
                val dt = System.nanoTime() - t0
                dbWrites.incrementAndGet()
                totalDbWriteNs.addAndGet(dt)
                while (true) {
                    val prev = maxDbWriteNs.get()
                    if (dt <= prev || maxDbWriteNs.compareAndSet(prev, dt)) break
                }
            } catch (t: Throwable) {
                dbErrors.incrementAndGet()
                logLine("DB WRITE ERROR: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }, "dvr-wal-ticker").apply { isDaemon = true }
    dbTickerThread.start()

    var streamErr: String? = null
    try {
        val inputStream = if (source.startsWith("http://") || source.startsWith("https://")) {
            val client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build()
            val req = HttpRequest.newBuilder(URI.create(source))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
            if (resp.statusCode() !in 200..299) {
                error("HTTP status ${resp.statusCode()} from $source")
            }
            BufferedInputStream(resp.body(), 64 * 1024)
        } else {
            BufferedInputStream(FileInputStream(File(source)), 64 * 1024)
        }

        inputStream.use { inp ->
            FileOutputStream(outFile, false).use { fos ->
                val buf = ByteArray(64 * 1024)
                val endMs = startMs + durationSec * 1000L
                while (System.currentTimeMillis() < endMs) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        fos.write(buf, 0, n)
                        fos.flush()
                        bytesWritten.addAndGet(n.toLong())
                    }
                }
            }
        }
    } catch (t: Throwable) {
        streamErr = "${t.javaClass.simpleName}: ${t.message}"
        logLine("STREAM ERROR: $streamErr")
    } finally {
        running.set(false)
        dbTickerThread.join(2000)
        val endNow = System.currentTimeMillis()
        val finalBytes = bytesWritten.get()
        val elapsed = endNow - startMs
        val finalStatus = if (streamErr == null && finalBytes > 0) "COMPLETED" else "FAILED"
        runCatching {
            runBlocking {
                dao.updateJobProgress(
                    id = jobId,
                    status = finalStatus,
                    updatedAt = endNow,
                    bytesWritten = finalBytes,
                    durationMs = elapsed,
                    framesProcessed = (elapsed * 60L) / 1000L,
                    errorMessage = streamErr
                )
            }
        }.onFailure {
            dbErrors.incrementAndGet()
            logLine("FINAL DB UPDATE ERROR: ${it.message}")
        }
        val writes = dbWrites.get().coerceAtLeast(1)
        val avgMs = (totalDbWriteNs.get() / writes) / 1_000_000.0
        val maxMs = maxDbWriteNs.get() / 1_000_000.0
        logLine(
            "finished status=$finalStatus bytes=$finalBytes elapsedMs=$elapsed " +
                "dbWrites=${dbWrites.get()} dbErrors=${dbErrors.get()} " +
                "avgWriteMs=${"%.2f".format(avgMs)} maxWriteMs=${"%.2f".format(maxMs)}"
        )
        db.close()
    }
}

fun parseArgs(args: Array<String>): Map<String, String> {
    val map = LinkedHashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a.startsWith("--")) {
            val key = a.removePrefix("--")
            val next = args.getOrNull(i + 1)
            if (next != null && !next.startsWith("--")) {
                map[key] = next
                i += 2
            } else {
                map[key] = "true"
                i += 1
            }
        } else {
            i += 1
        }
    }
    return map
}
