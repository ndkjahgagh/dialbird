package com.dialbird.app.vm.ux

import kotlinx.coroutines.ensureActive
import com.dialbird.app.CatchupDiagnosticsState
import com.dialbird.app.ChannelDiagnostics30sReport
import com.dialbird.app.ChannelDiagnostics30sSample
import com.dialbird.app.ChannelDiagnostics30sState
import com.dialbird.app.SpeedTestUiState
import com.dialbird.app.data.config.PlatformCrypto
import com.dialbird.app.data.config.SpeedTestHistoryEntry
import com.dialbird.app.data.config.StreamUrlResolver
import com.dialbird.app.data.config.UxPreferencesStore
import com.dialbird.app.data.config.runSuspendCatching
import com.dialbird.app.data.db.ChannelEntity
import com.dialbird.app.data.ingest.HttpRequestSpec
import com.dialbird.app.data.ingest.IptvHttpClient
import com.dialbird.app.data.net.DialbirdIpUtils
import com.dialbird.app.data.net.LanHostAddressPolicy
import com.dialbird.app.data.net.toParsedHttpUrlOrNull
import com.dialbird.app.player.StreamDiagnosticsSnapshot
import com.dialbird.app.vm.ControllerAccessPolicy
import com.dialbird.app.vm.core.VmAtomicLong
import com.dialbird.app.vm.core.VmStringKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.round

/** Catch-up readiness probe, guarded network speed test, and 30-second channel diagnostics runner. */
internal class NetworkAndChannelDiagnosticsDelegate(
    private val ctx: UxSharedContext,
    private val speedTestRunnerOverride: (suspend (String?, String?) -> SpeedTestHistoryEntry?)?,
) {
    private var speedTestJob: Job? = null
    private val speedTestGen = VmAtomicLong(0L)
    private val diagnosticsGeneration = VmAtomicLong(0L)
    private var diagnostics30sJob: Job? = null
    private var catchupDiagnosticsJob: Job? = null

    private val _channelDiagnostics30sFlow = MutableStateFlow(ChannelDiagnostics30sState())
    val channelDiagnostics30sFlow: StateFlow<ChannelDiagnostics30sState> = _channelDiagnostics30sFlow.asStateFlow()

    // ==================== CATCH-UP READINESS DIAGNOSTICS ====================

    fun runCatchupDiagnostics(channel: ChannelEntity) {
        val rawChannel = ctx.host.resolveAuthoritativeChannel(channel)
        val st = ctx.ui.value
        if (!ctx.host.allowsChannelWithPrefs(rawChannel, st.effectiveParentRules, st.channelPrefs)) return
        val displayTitle = ctx.host.resolveDisplayChannelTitle(rawChannel, st)
        val source = st.sources.firstOrNull { it.id == rawChannel.sourceId }
        catchupDiagnosticsJob?.cancel()
        ctx.ui.update {
            it.copy(
                catchupDiagnostics = CatchupDiagnosticsState(
                    isLoading = true,
                    channelId = rawChannel.channelId,
                    channelTitle = displayTitle,
                    report = null,
                    error = null,
                ),
            )
        }
        catchupDiagnosticsJob = ctx.scope.launch {
            val reportOrErr = withContext(ctx.ioDispatcher) {
                runSuspendCatching {
                    val secrets = ctx.secretStore.getSecrets(rawChannel.sourceId)
                    StreamUrlResolver.inspectCatchupReadiness(
                        channel = rawChannel,
                        source = source,
                        secrets = secrets,
                        httpClient = ctx.httpClient,
                        globalDefaultUserAgent = st.defaultUserAgent,
                        nowEpochSec = ctx.nowMs() / 1000L,
                    )
                }
            }
            reportOrErr.fold(
                onSuccess = { report ->
                    ctx.ui.update { cur ->
                        if (cur.catchupDiagnostics.channelId != rawChannel.channelId) cur
                        else cur.copy(
                            catchupDiagnostics = cur.catchupDiagnostics.copy(
                                isLoading = false,
                                report = report,
                                error = null,
                            ),
                        )
                    }
                },
                onFailure = { err ->
                    if (err is CancellationException) throw err
                    val safeMsg = ctx.str(VmStringKey.ERR_CATCHUP_PROBE_FAILED)
                    ctx.ui.update { cur ->
                        if (cur.catchupDiagnostics.channelId != rawChannel.channelId) cur
                        else cur.copy(
                            catchupDiagnostics = cur.catchupDiagnostics.copy(
                                isLoading = false,
                                report = null,
                                error = safeMsg,
                            ),
                        )
                    }
                },
            )
        }
    }

    fun dismissCatchupDiagnostics() {
        catchupDiagnosticsJob?.cancel()
        catchupDiagnosticsJob = null
        ctx.ui.update { it.copy(catchupDiagnostics = CatchupDiagnosticsState()) }
    }

    // ==================== NETWORK SPEED TEST ====================

    private fun normalizeHostLiteral(rawHost: String): String {
        var h = rawHost.trim().lowercase()
        while (h.endsWith('.')) h = h.dropLast(1)
        if (h.isEmpty()) return ""
        DialbirdIpUtils.parseFlexibleIpv4Literal(h)?.let { bytes ->
            return DialbirdIpUtils.canonicalizeIpv4Bytes(bytes)
        }
        if (':' in h) {
            DialbirdIpUtils.parseIpv6Literal(h)?.let { bytes ->
                return DialbirdIpUtils.canonicalizeIpv6Bytes(bytes)
            }
        }
        return h
    }

    /**
     * Private-LAN speed tests are disabled by default and permitted ONLY when [targetHost] matches
     * an already-configured local/LAN source or media server host in Dialbird.
     */
    private fun isVerifiedConfiguredPrivateLanHost(targetHost: String): Boolean {
        val cleanHost = normalizeHostLiteral(targetHost)
        if (cleanHost.isEmpty() || !StreamUrlResolver.isPrivateLanHostString(cleanHost)) return false
        val st = ctx.ui.value
        val configuredHosts = HashSet<String>()
        fun addUrlHost(raw: String?) {
            val parsedHost = raw?.trim()?.takeIf { it.isNotEmpty() }?.toParsedHttpUrlOrNull()?.host
            if (!parsedHost.isNullOrEmpty()) {
                val norm = normalizeHostLiteral(parsedHost)
                if (norm.isNotEmpty()) configuredHosts.add(norm)
            }
        }
        fun addBareHost(raw: String?) {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            val parsedHost = trimmed.toParsedHttpUrlOrNull()?.host
                ?: LanHostAddressPolicy.parseHostAndPort(trimmed)?.first
                ?: return
            val norm = normalizeHostLiteral(parsedHost)
            if (norm.isNotEmpty()) configuredHosts.add(norm)
        }
        addUrlHost(st.plex.activeBaseUrl)
        addUrlHost(st.jellyfin.serverUrl)
        if (st.smbDvr.enabled) addBareHost(st.smbDvr.host)
        for (src in st.sources) {
            if (!src.enabled) continue
            val sec = runCatching { ctx.secretStore.getSecrets(src.id) }.getOrNull() ?: continue
            addUrlHost(sec.playlistUrl)
            addUrlHost(sec.xtreamBaseUrl)
            addUrlHost(sec.xtreamBackupBaseUrl)
            sec.xtreamFallbackBaseUrls.forEach(::addUrlHost)
            addUrlHost(sec.portalUrl)
            addUrlHost(sec.dispatcharrUrl)
            addBareHost(sec.hdhomerunHost)
        }
        return cleanHost in configuredHosts
    }

    fun runNetworkSpeedTest(
        targetUrl: String? = null,
        targetLabel: String? = null,
    ): Job {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            val completed: CompletableJob = Job()
            completed.complete()
            return completed
        }
        speedTestJob?.cancel()
        val myGen = speedTestGen.incrementAndGet()
        val job = ctx.scope.launch {
            runNetworkSpeedTestInternal(myGen, targetUrl, targetLabel)
        }
        speedTestJob = job
        return job
    }

    private suspend fun runNetworkSpeedTestInternal(
        myGen: Long,
        targetUrl: String? = null,
        targetLabel: String? = null,
    ): SpeedTestHistoryEntry? {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) return null
        withContext(ctx.mainImmediate) {
            if (speedTestGen.get() == myGen) {
                ctx.ui.update { cur ->
                    cur.copy(speedTest = cur.speedTest.copy(isRunning = true, error = null))
                }
            }
        }
        return try {
            val entry = withContext(ctx.ioDispatcher) {
                val override = speedTestRunnerOverride
                if (override != null) {
                    override(targetUrl, targetLabel)
                } else {
                    val url = targetUrl?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SPEED_TEST_URL
                    require(StreamUrlResolver.isSafeHttpUrl(url)) { "Unsafe speed test URL" }
                    val parsedHost = url.toParsedHttpUrlOrNull()?.host.orEmpty()
                    val isPrivateLan = StreamUrlResolver.isPrivateLanHostString(parsedHost)
                    val allowLan = isPrivateLan && isVerifiedConfiguredPrivateLanHost(parsedHost)
                    if (isPrivateLan && !allowLan) {
                        throw IllegalArgumentException("Private LAN speed tests require a configured source host")
                    }
                    val label = targetLabel?.trim()?.takeIf { it.isNotEmpty() }
                        ?: parsedHost.ifBlank { null }
                        ?: "Configured Endpoint"
                    val ua = ctx.ui.value.defaultUserAgent
                    val zonePolicy = if (allowLan) {
                        IptvHttpClient.OriginZonePolicy(
                            allowPrivateLan = true,
                            lanOnly = true,
                            rootOriginHost = parsedHost,
                        )
                    } else {
                        IptvHttpClient.OriginZonePolicy(allowPrivateLan = false)
                    }
                    // Measure connection/TTFB latency separately from full body download time.
                    val tHead = ctx.elapsedMs()
                    val ttfbLatencyMs = runSuspendCatching {
                        val headResp = ctx.httpClient.executeRawAsync(
                            HttpRequestSpec(
                                url = url,
                                method = "HEAD",
                                userAgent = ua,
                                zonePolicy = zonePolicy,
                                connectTimeoutMs = 5_000L,
                                readTimeoutMs = 5_000L,
                                callTimeoutMs = 6_000L,
                                maxResponseBytes = 4_096L,
                                registerWithSyncRequests = false,
                            ),
                        )
                        if (headResp.code in 200..499) (ctx.elapsedMs() - tHead).coerceAtLeast(1L) else null
                    }.getOrNull()
                    val getStartAt = ctx.elapsedMs()
                    val resp = ctx.httpClient.openRawStreamAsync(
                        HttpRequestSpec(
                            url = url,
                            method = "GET",
                            userAgent = ua,
                            zonePolicy = zonePolicy,
                            connectTimeoutMs = 8_000L,
                            readTimeoutMs = 15_000L,
                            callTimeoutMs = 20_000L,
                            maxResponseBytes = 10L * 1024L * 1024L,
                            registerWithSyncRequests = false,
                        ),
                    )
                    var bytes = 0L
                    var firstByteAt = 0L
                    var initialBytes = 0L
                    try {
                        if (resp.code !in 200..299) throw IllegalStateException("Speed test failed (HTTP "+resp.code+")")
                        val scratch = okio.Buffer()
                        while (bytes < 10L * 1024 * 1024) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            val count = resp.source.read(scratch, minOf(64L * 1024, 10L * 1024 * 1024 - bytes))
                            if (count <= 0L) break
                            if (bytes == 0L) {
                                firstByteAt = ctx.elapsedMs()
                                initialBytes = count
                            }
                            bytes += count
                            scratch.clear()
                        }
                    } finally {
                        resp.close()
                    }
                    if (bytes <= 0L) throw IllegalStateException("Speed test sample too short")
                    val totalElapsed = (ctx.elapsedMs() - getStartAt).coerceAtLeast(1L)
                    val tailElapsed = (ctx.elapsedMs() - firstByteAt).coerceAtLeast(1L)
                    val measuredBytes: Long
                    val downloadElapsed: Long
                    // Okio BufferedSource.read pulls 8 KiB segments per call, so an in-memory <= 64 KiB response
                    // completes its remaining segments in ~0 ms after initial TTFB; measure total bytes / totalElapsed
                    // for small responses and only subtract TTFB when streaming > 64 KiB across reads.
                    if (bytes > initialBytes && (bytes > 64L * 1024L || tailElapsed > 1L)) {
                        measuredBytes = bytes - initialBytes
                        downloadElapsed = tailElapsed
                    } else {
                        measuredBytes = bytes
                        downloadElapsed = totalElapsed
                    }
                    val mbps = (measuredBytes * 8.0) / (downloadElapsed.toDouble() / 1000.0) / 1_000_000.0
                    SpeedTestHistoryEntry(
                        id = "spd_${PlatformCrypto.generateUuid().take(8)}",
                        testedAtEpochMs = ctx.nowMs(),
                        targetLabel = label,
                        downloadMbps = (round(mbps * 100.0) / 100.0),
                        latencyMs = ttfbLatencyMs ?: (firstByteAt - getStartAt).coerceAtLeast(1L),
                        protocol = if (url.startsWith("https://", ignoreCase = true)) "HTTPS" else "HTTP",
                        detail = "HTTP ${resp.code} · ${bytes}B · ${downloadElapsed}ms",
                    )
                }
            }
            if (speedTestGen.get() == myGen) {
                if (entry != null) {
                    val updatedHistory = UxPreferencesStore.appendSpeedTestHistory(ctx.prefs, entry)
                    withContext(ctx.mainImmediate) {
                        if (speedTestGen.get() == myGen) {
                            ctx.ui.update { cur ->
                                cur.copy(
                                    speedTest = SpeedTestUiState(
                                        isRunning = false,
                                        lastResult = entry,
                                        history = updatedHistory,
                                        error = null,
                                    ),
                                )
                            }
                        }
                    }
                } else {
                    withContext(ctx.mainImmediate) {
                        if (speedTestGen.get() == myGen) {
                            ctx.ui.update { cur ->
                                cur.copy(speedTest = cur.speedTest.copy(isRunning = false, error = ctx.str(VmStringKey.SPEED_TEST_NO_RESULT)))
                            }
                        }
                    }
                }
            }
            entry
        } catch (c: CancellationException) {
            withContext(NonCancellable + ctx.mainImmediate) {
                if (speedTestGen.get() == myGen && ctx.ui.value.speedTest.isRunning) {
                    ctx.ui.update { cur ->
                        cur.copy(speedTest = cur.speedTest.copy(isRunning = false))
                    }
                }
            }
            throw c
        } catch (t: Throwable) {
            val safeError = ctx.str(VmStringKey.SPEED_TEST_FAILED)
            if (speedTestGen.get() == myGen) {
                withContext(ctx.mainImmediate) {
                    if (speedTestGen.get() == myGen) {
                        ctx.ui.update { cur ->
                            cur.copy(
                                speedTest = cur.speedTest.copy(
                                    isRunning = false,
                                    error = safeError,
                                ),
                            )
                        }
                    }
                }
            }
            null
        }
    }

    fun cancelNetworkSpeedTest() {
        speedTestJob?.cancel()
        speedTestJob = null
        ctx.ui.update { cur ->
            cur.copy(speedTest = cur.speedTest.copy(isRunning = false))
        }
    }

    fun clearSpeedTestHistory() {
        if (ControllerAccessPolicy.isMutationBlocked(ctx.ui.value)) {
            ctx.showToast(ctx.str(VmStringKey.PARENTAL_ACCESS_REQUIRED))
            return
        }
        UxPreferencesStore.clearSpeedTestHistory(ctx.prefs)
        ctx.ui.update { cur ->
            cur.copy(speedTest = SpeedTestUiState())
        }
    }

    // ==================== 30-SECOND CHANNEL DIAGNOSTICS ====================

    private fun buildDiagnosticsReport(
        channelId: String,
        channelTitle: String,
        samples: List<ChannelDiagnostics30sSample>,
        initialRebuffers: Int,
        initialUnderruns: Int,
        completed: Boolean,
    ): ChannelDiagnostics30sReport? {
        if (samples.isEmpty()) return null
        val hasValidSamples = samples.any { it.bitrateKbps > 0 || it.fps > 0f || it.bufferedMs > 0L }
        if (!hasValidSamples) return null
        val totalRebuffers = (samples.last().rebufferCount - initialRebuffers).coerceAtLeast(0)
        val totalUnderruns = (samples.last().audioUnderrunCount - initialUnderruns).coerceAtLeast(0)
        val avgBitrate = samples.map { it.bitrateKbps }.average().toInt()
        val minBitrate = samples.minOf { it.bitrateKbps }
        val maxBitrate = samples.maxOf { it.bitrateKbps }
        val avgBuf = samples.map { it.bufferedMs }.average().toLong()
        val minBuf = samples.minOf { it.bufferedMs }
        val avgFps = samples.map { it.fps.toDouble() }.average().toFloat()
        val stabilityScore = (100 - (totalRebuffers * 15) - (totalUnderruns * 5) - (if (minBuf < 500L) 15 else 0))
            .coerceIn(0, 100)
        return ChannelDiagnostics30sReport(
            channelId = channelId,
            channelTitle = channelTitle,
            durationSec = samples.size,
            completed = completed,
            avgBitrateKbps = avgBitrate,
            minBitrateKbps = minBitrate,
            maxBitrateKbps = maxBitrate,
            avgBufferedMs = avgBuf,
            minBufferedMs = minBuf,
            totalRebuffers = totalRebuffers,
            avgFps = avgFps,
            totalAudioUnderruns = totalUnderruns,
            bufferStabilityScore = stabilityScore,
            samples = samples.toList(),
        )
    }

    fun runChannelDiagnostics30s(
        channelId: String,
        durationSec: Int = 30,
        sampleIntervalMs: Long = 1_000L,
    ): Job {
        val generation = diagnosticsGeneration.incrementAndGet()
        diagnostics30sJob?.cancel()
        val job = ctx.scope.launch {
            runChannelDiagnostics30sInternal(channelId, durationSec, sampleIntervalMs, generation)
        }
        diagnostics30sJob = job
        return job
    }

    private suspend fun runChannelDiagnostics30sInternal(
        channelId: String,
        durationSec: Int,
        sampleIntervalMs: Long,
        generation: Long,
    ): ChannelDiagnostics30sReport? {
        val cleanId = channelId.trim()
        if (cleanId.isEmpty()) return null
        val boundedDuration = durationSec.coerceIn(1, 30)
        val intervalMs = sampleIntervalMs.coerceIn(1L, 5_000L)
        val st = ctx.ui.value
        val channel = ctx.host.enabledChannel(cleanId, st)
        if (channel == null || !ctx.host.allowsChannelWithPrefs(channel, st.effectiveParentRules, st.channelPrefs)) {
            val failedState = ChannelDiagnostics30sState(
                isRunning = false,
                channelId = cleanId,
                channelTitle = cleanId,
                elapsedSec = 0,
                totalDurationSec = boundedDuration,
                samples = emptyList(),
                report = null,
                error = ctx.str(VmStringKey.ERR_CHANNEL_DIAGNOSTICS_NO_SAMPLES),
            )
            withContext(ctx.mainImmediate) {
                if (diagnosticsGeneration.get() == generation) {
                    _channelDiagnostics30sFlow.value = failedState
                    ctx.ui.update { cur -> cur.copy(channelDiagnostics30s = failedState) }
                }
            }
            return null
        }
        val displayTitle = ctx.host.resolveDisplayChannelTitle(channel, st)

        val startState = ChannelDiagnostics30sState(
            isRunning = true,
            channelId = cleanId,
            channelTitle = displayTitle,
            elapsedSec = 0,
            totalDurationSec = boundedDuration,
            samples = emptyList(),
            report = null,
            error = null,
        )

        val samples = ArrayList<ChannelDiagnostics30sSample>(boundedDuration)
        var initialRebuffers: Int? = null
        var initialUnderruns: Int? = null
        var completed = false
        var finalReport: ChannelDiagnostics30sReport? = null
        try {
            // M240: If 30 s diagnostics is started while the channel is not playing (e.g. from Settings),
            // open the channel in single player first so slot 0 actually produces playback samples.
            var openedForDiagnostics = false
            withContext(ctx.mainImmediate) {
                if (diagnosticsGeneration.get() == generation) {
                    _channelDiagnostics30sFlow.value = startState
                    ctx.ui.update { cur -> cur.copy(channelDiagnostics30s = startState) }
                    val curSp = ctx.ui.value.singlePlayer
                    if (!curSp.isSinglePlayerOpen || curSp.activeChannelId != cleanId) {
                        ctx.host.openChannelForDiagnostics(channel)
                        openedForDiagnostics = ctx.ui.value.singlePlayer.isSinglePlayerOpen &&
                            ctx.ui.value.singlePlayer.activeChannelId == cleanId
                    }
                }
            }
            if (openedForDiagnostics && intervalMs >= 50L) {
                val maxWaitMs = minOf(8_000L, intervalMs * 8L)
                val pollMs = minOf(250L, intervalMs).coerceAtLeast(1L)
                var waitedMs = 0L
                while (waitedMs < maxWaitMs && diagnosticsGeneration.get() == generation) {
                    val curSp = ctx.ui.value.singlePlayer
                    if (!curSp.isSinglePlayerOpen || (curSp.activeChannelId.isNotBlank() && curSp.activeChannelId != cleanId)) {
                        break
                    }
                    val probe = ctx.host.captureCurrentDiagnostics(0)
                    if (probe != null && (probe.videoBitrateKbps > 0 || probe.frameRate > 0f || probe.bufferedDurationMs > 0L)) {
                        break
                    }
                    delay(pollMs)
                    waitedMs += pollMs
                }
            }
            for (step in 1..boundedDuration) {
                delay(intervalMs)
                // M240: Stop early if the user switched to a different channel mid-run so samples aren't misattributed.
                val liveSp = ctx.ui.value.singlePlayer
                if (liveSp.isSinglePlayerOpen &&
                    liveSp.activeChannelId.isNotBlank() &&
                    liveSp.activeChannelId != cleanId
                ) {
                    break
                }
                val snap = ctx.host.captureCurrentDiagnostics(0) ?: StreamDiagnosticsSnapshot.EMPTY
                if (initialRebuffers == null) initialRebuffers = snap.rebufferCount
                if (initialUnderruns == null) initialUnderruns = snap.audioUnderrunCount
                val sample = ChannelDiagnostics30sSample(
                    elapsedSec = step,
                    bitrateKbps = snap.videoBitrateKbps.coerceAtLeast(0),
                    bufferedMs = snap.bufferedDurationMs.coerceAtLeast(0L),
                    rebufferCount = snap.rebufferCount.coerceAtLeast(0),
                    fps = snap.frameRate.coerceAtLeast(0f),
                    audioUnderrunCount = snap.audioUnderrunCount.coerceAtLeast(0),
                )
                samples.add(sample)
                val tickState = _channelDiagnostics30sFlow.value
                if (tickState.channelId == cleanId && diagnosticsGeneration.get() == generation) {
                    _channelDiagnostics30sFlow.value = tickState.copy(
                        elapsedSec = step,
                        samples = samples.toList(),
                    )
                }
            }
            completed = true
        } finally {
            finalReport = buildDiagnosticsReport(
                channelId = cleanId,
                channelTitle = displayTitle,
                samples = samples,
                initialRebuffers = initialRebuffers ?: 0,
                initialUnderruns = initialUnderruns ?: 0,
                completed = completed,
            )
            withContext(NonCancellable + ctx.mainImmediate) {
                if (diagnosticsGeneration.get() == generation) {
                    val noSampleError = if (finalReport == null && samples.isNotEmpty()) {
                        ctx.str(VmStringKey.ERR_CHANNEL_DIAGNOSTICS_NO_SAMPLES)
                    } else {
                        null
                    }
                    val done = startState.copy(
                        isRunning = false,
                        elapsedSec = samples.size,
                        samples = samples.toList(),
                        report = finalReport,
                        error = noSampleError,
                    )
                    _channelDiagnostics30sFlow.value = done
                    ctx.ui.update { it.copy(channelDiagnostics30s = done) }
                }
            }
        }
        return finalReport
    }

    fun cancelChannelDiagnostics30s() {
        // Keep diagnosticsGeneration unchanged so the cancelling coroutine's finally block publishes the partial report.
        diagnostics30sJob?.cancel()
        diagnostics30sJob = null
        val curLeaf = _channelDiagnostics30sFlow.value
        val partialReport = curLeaf.report ?: curLeaf.samples.takeIf { it.isNotEmpty() }?.let { samples ->
            buildDiagnosticsReport(
                channelId = curLeaf.channelId,
                channelTitle = curLeaf.channelTitle,
                samples = samples,
                initialRebuffers = samples.first().rebufferCount,
                initialUnderruns = samples.first().audioUnderrunCount,
                completed = false,
            )
        }
        val stopped = curLeaf.copy(isRunning = false, report = partialReport)
        _channelDiagnostics30sFlow.value = stopped
        ctx.ui.update { cur ->
            cur.copy(
                channelDiagnostics30s = cur.channelDiagnostics30s.copy(
                    isRunning = false,
                    elapsedSec = stopped.elapsedSec,
                    samples = stopped.samples,
                    report = partialReport,
                ),
            )
        }
    }

    fun dismissChannelDiagnostics30s() {
        diagnosticsGeneration.incrementAndGet()
        diagnostics30sJob?.cancel()
        diagnostics30sJob = null
        val cleared = ChannelDiagnostics30sState()
        _channelDiagnostics30sFlow.value = cleared
        ctx.ui.update { it.copy(channelDiagnostics30s = cleared) }
    }

    fun onCleared() {
        speedTestJob?.cancel()
        speedTestJob = null
        diagnosticsGeneration.incrementAndGet()
        diagnostics30sJob?.cancel()
        diagnostics30sJob = null
        catchupDiagnosticsJob?.cancel()
        catchupDiagnosticsJob = null
    }

    companion object {
        private const val DEFAULT_SPEED_TEST_URL = "https://speed.cloudflare.com/__down?bytes=10485760"
    }
}
