package com.dialbird.app

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import com.dialbird.app.player.AfrMode
import com.dialbird.app.player.DeviceMediaCapabilities
import com.dialbird.app.player.IptvPlayerPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * Coordinates Auto Frame Rate (AFR) display mode selection, HDMI/AVR hotplug baseline
 * reconciliation, seamless Android 12–16 frame-rate hints, and bounded retry protection against
 * `DisplayListener` mode-switch feedback loops (APP-P1-1, APP-P2-1, APP-P3-1).
 */
internal class AfrDisplayController(
    private val activity: Activity,
    private val onApplyResyncPause: (Int) -> Unit,
    private val onCompleteResyncPauseNow: () -> Unit,
    private val onDisplayRevalidateRequested: () -> Unit,
) {
    private var displayListenerRegistered = false
    private var lastAppliedDisplayModeId = 0
    private var baselineDisplayModeId = -1
    private var baselineDisplayId = -1
    private var baselineDisplaySpec: MainActivity.DisplayModeSpec? = null
    private var lastKnownModeSignature: String = ""
    private var afrDisplayListener: DisplayManager.DisplayListener? = null
    private val switchAttemptGuard = AfrSwitchAttemptGuard()

    @Volatile
    private var cachedWhitelist: MainActivity.AfrModeWhitelist = MainActivity.AfrModeWhitelist()

    fun refreshWhitelistAsync(scope: CoroutineScope) {
        val appContext = activity.applicationContext
        scope.launch(Dispatchers.IO) {
            cachedWhitelist = readAfrModeWhitelist(appContext)
        }
    }

    fun registerDisplayListener() {
        if (displayListenerRegistered) return
        val dm = activity.getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {
                onDisplayTopologyOrModeChanged(displayId, topologyChanged = true)
            }

            override fun onDisplayRemoved(displayId: Int) {
                onDisplayTopologyOrModeChanged(displayId, topologyChanged = true)
            }

            override fun onDisplayChanged(displayId: Int) {
                onDisplayTopologyOrModeChanged(displayId, topologyChanged = false)
            }
        }
        afrDisplayListener = listener
        runCatching {
            dm.registerDisplayListener(listener, Handler(activity.mainLooper))
            displayListenerRegistered = true
        }
    }

    fun unregisterDisplayListener() {
        afrDisplayListener?.let { listener ->
            runCatching { activity.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener) }
            afrDisplayListener = null
        }
        displayListenerRegistered = false
        switchAttemptGuard.resetAll()
    }

    fun revalidateOnResume() {
        switchAttemptGuard.resetAll()
        revalidateDisplayState(getActiveDisplay(), resetAppliedIfMismatched = true)
        onDisplayRevalidateRequested()
    }

    private fun getActiveDisplay(): Display? = @Suppress("DEPRECATION") if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        activity.display ?: activity.windowManager.defaultDisplay
    } else {
        activity.windowManager.defaultDisplay
    }

    private fun Display.Mode.toSpec(): MainActivity.DisplayModeSpec = MainActivity.DisplayModeSpec(
        modeId = modeId,
        physicalWidth = physicalWidth,
        physicalHeight = physicalHeight,
        refreshRate = refreshRate,
        supportedHdrTypes = if (Build.VERSION.SDK_INT >= 34) {
            runCatching { supportedHdrTypes.filter { it > 0 }.toSet() }.getOrDefault(emptySet())
        } else {
            emptySet()
        },
        alternativeRefreshRates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { alternativeRefreshRates.toSet() }.getOrDefault(emptySet())
        } else {
            emptySet()
        },
    )

    private fun revalidateDisplayState(
        activeDisplay: Display?,
        resetAppliedIfMismatched: Boolean = false,
        precomputedSupported: List<MainActivity.DisplayModeSpec>? = null,
        precomputedCurrentSpec: MainActivity.DisplayModeSpec? = null,
    ) {
        val display = activeDisplay ?: return
        val currentSpec = precomputedCurrentSpec ?: display.mode?.toSpec() ?: return
        val displayId = display.displayId
        val rawSupported = precomputedSupported ?: display.supportedModes?.map { it.toSpec() }.orEmpty()
        val effectiveSupported = if (rawSupported.any { it.modeId == currentSpec.modeId }) {
            rawSupported
        } else {
            rawSupported + currentSpec
        }

        val modeSignature = buildString {
            append(displayId)
            append(':')
            effectiveSupported.forEach { spec ->
                append(spec.modeId).append('@').append(spec.physicalWidth).append('x').append(spec.physicalHeight)
                    .append('@').append(spec.refreshRate).append(',')
            }
        }
        if (lastKnownModeSignature.isNotEmpty() && lastKnownModeSignature != modeSignature) {
            switchAttemptGuard.resetAll()
        }
        lastKnownModeSignature = modeSignature

        // M118: Reconcile baseline display mode (refreshing when idle and system output resolution/mode changed).
        val reconciled = reconcileBaselineDisplaySpec(
            baselineDisplayId = baselineDisplayId,
            activeDisplayId = displayId,
            baselineDisplayModeId = baselineDisplayModeId,
            baselineSpec = baselineDisplaySpec,
            lastAppliedDisplayModeId = lastAppliedDisplayModeId,
            preferredDisplayModeId = activity.window?.attributes?.preferredDisplayModeId ?: 0,
            pendingTargetModeId = switchAttemptGuard.activePendingTargetModeId(displayId),
            currentSpec = currentSpec,
            effectiveSupported = effectiveSupported,
        )
        baselineDisplayId = reconciled.first
        baselineDisplayModeId = reconciled.second
        baselineDisplaySpec = reconciled.third

        if (resetAppliedIfMismatched || (lastAppliedDisplayModeId > 0 && currentSpec.modeId != lastAppliedDisplayModeId)) {
            if (currentSpec.modeId != lastAppliedDisplayModeId &&
                !switchAttemptGuard.shouldDeferListenerReset(displayId, currentSpec.modeId)
            ) {
                lastAppliedDisplayModeId = 0
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun onDisplayTopologyOrModeChanged(displayId: Int, topologyChanged: Boolean) {
        IptvPlayerPool.invalidatePrimaryDisplayCache()
        DeviceMediaCapabilities.invalidateDynamicCache()
        val curDisplay = getActiveDisplay()
        if (curDisplay != null &&
            curDisplay.displayId == displayId &&
            switchAttemptGuard.onTargetModeReached(displayId, curDisplay.mode.modeId)
        ) {
            onCompleteResyncPauseNow()
            return
        }
        if (topologyChanged) {
            switchAttemptGuard.resetAll()
        } else if (curDisplay != null &&
            curDisplay.displayId == displayId &&
            switchAttemptGuard.shouldDeferListenerReset(displayId, curDisplay.mode.modeId)
        ) {
            // Mode switch is still settling on the active display: ignore intermediate
            // onDisplayChanged callbacks so we never reset lastAppliedDisplayModeId and re-trigger
            // an infinite mode-switch/resync-pause loop (APP-P1-1).
            return
        }
        if (curDisplay == null || curDisplay.displayId == displayId || baselineDisplayId == displayId) {
            revalidateDisplayState(curDisplay, resetAppliedIfMismatched = true)
            onDisplayRevalidateRequested()
        }
    }

    private fun findActiveVideoSurfaces(root: View): List<Surface> {
        val surfaces = ArrayList<Surface>(2)
        val stack = ArrayDeque<View>()
        stack.addLast(root)
        while (stack.isNotEmpty()) {
            val v = stack.removeLast()
            if (v is SurfaceView) {
                val s = v.holder?.surface
                if (s != null && s.isValid) {
                    surfaces.add(s)
                }
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    stack.addLast(v.getChildAt(i))
                }
            }
        }
        return surfaces
    }

    private fun applySeamlessFrameRateFallback(fpsFloat: Float) {
        if (fpsFloat <= 1f) return
        if (Build.VERSION.SDK_INT >= 35) {
            runCatching { activity.window.decorView.setRequestedFrameRate(fpsFloat) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (surface in findActiveVideoSurfaces(activity.window.decorView)) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        surface.setFrameRate(
                            fpsFloat,
                            Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                            Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                        )
                    } else {
                        surface.setFrameRate(
                            fpsFloat,
                            Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                        )
                    }
                }
            }
        }
    }

    private fun clearSeamlessFrameRateFallback() {
        if (Build.VERSION.SDK_INT >= 35) {
            runCatching {
                activity.window.decorView.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_NO_PREFERENCE)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            for (surface in findActiveVideoSurfaces(activity.window.decorView)) {
                runCatching {
                    if (Build.VERSION.SDK_INT >= 34) {
                        surface.clearFrameRate()
                    } else {
                        surface.setFrameRate(0f, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
                    }
                }
            }
        }
    }

    fun applyTrueAfrMode(
        afrMode: AfrMode,
        videoFpsFloat: Float,
        videoActive: Boolean,
        afrSwitchDelayMs: Int,
        activeHdrFormat: String = "SDR",
        menuHold: Boolean = false,
    ) {
        if (menuHold) {
            // Defer AFR mode switches/resets while settings or overlay dialogs are open so TV
            // never black-screens mid-navigation.
            return
        }
        runCatching {
            val activeDisplay = getActiveDisplay()
            val displayId = activeDisplay?.displayId ?: -1
            val currentMode = activeDisplay?.mode
            val activeModeId = currentMode?.modeId ?: -1

            if (videoActive && afrMode != AfrMode.OFF && videoFpsFloat <= 1f) {
                // Hold the current display refresh mode across initial channel-zap buffering
                // so a 24fps->24fps or 59.94fps zap doesn't flicker to 60Hz and back.
                return
            }

            val selection: MainActivity.AfrModeSelectionResult = if (!videoActive || afrMode == AfrMode.OFF || currentMode == null) {
                MainActivity.AfrModeSelectionResult(targetModeId = 0, selectedSpec = null, usedSeamlessArrFallback = false)
            } else {
                val rawSupported = activeDisplay.supportedModes?.map { it.toSpec() }.orEmpty()
                val currentSpec = currentMode.toSpec()
                val effectiveModes = if (rawSupported.any { it.modeId == currentSpec.modeId }) {
                    rawSupported
                } else {
                    rawSupported + currentSpec
                }
                revalidateDisplayState(
                    activeDisplay = activeDisplay,
                    resetAppliedIfMismatched = false,
                    precomputedSupported = rawSupported,
                    precomputedCurrentSpec = currentSpec,
                )
                val baselineSpec = baselineDisplaySpec
                    ?: effectiveModes.firstOrNull { it.modeId == baselineDisplayModeId }
                    ?: currentSpec
                selectBestAfrDisplayMode(
                    afrMode = afrMode,
                    videoFpsFloat = videoFpsFloat,
                    videoActive = videoActive,
                    activeHdrFormat = activeHdrFormat,
                    currentMode = currentSpec,
                    baselineMode = baselineSpec,
                    supportedModes = effectiveModes,
                    whitelist = cachedWhitelist,
                )
            }

            val targetModeId = selection.targetModeId
            if (selection.usedSeamlessArrFallback && videoActive && videoFpsFloat > 1f) {
                applySeamlessFrameRateFallback(videoFpsFloat)
            } else {
                clearSeamlessFrameRateFallback()
            }

            val currentPreferredModeId = activity.window.attributes.preferredDisplayModeId
            val retrySuppressed = targetModeId > 0 && switchAttemptGuard.isRetrySuppressed(displayId, targetModeId)
            val pendingTarget = switchAttemptGuard.activePendingTargetModeId(displayId)
            if (shouldApplyDisplayModeChange(
                    targetModeId = targetModeId,
                    activeModeId = activeModeId,
                    lastAppliedDisplayModeId = lastAppliedDisplayModeId,
                    currentWindowPreferredModeId = currentPreferredModeId,
                    pendingAfrTargetModeId = pendingTarget,
                    retrySuppressed = retrySuppressed,
                )
            ) {
                lastAppliedDisplayModeId = targetModeId
                activity.window.attributes = activity.window.attributes.apply {
                    preferredDisplayModeId = targetModeId
                }
                if (targetModeId == 0) {
                    switchAttemptGuard.resetAll()
                } else {
                    val expectingModeSwitch = targetModeId != activeModeId
                    switchAttemptGuard.recordApply(
                        displayId = displayId,
                        targetModeId = targetModeId,
                        markPending = expectingModeSwitch,
                    )
                    if (expectingModeSwitch && videoActive) {
                        resyncPauseMs(afrMode, afrSwitchDelayMs)?.let(onApplyResyncPause)
                    }
                }
            }
        }
    }

    /**
     * Prevents infinite `DisplayListener` mode-switch / resync-pause loops when SurfaceFlinger or
     * HDMI CEC/AVR ignores or delays a requested `preferredDisplayModeId` (APP-P1-1).
     */
    internal class AfrSwitchAttemptGuard(
        private val maxAttemptsPerTarget: Int = MAX_AFR_ATTEMPTS_PER_TARGET,
        private val settleTimeoutMs: Long = AFR_SWITCH_SETTLE_TIMEOUT_MS,
        private val clockMs: () -> Long = defaultElapsedClockMs,
    ) {
        private var pendingDisplayId: Int = -1
        private var pendingTargetModeId: Int = 0
        private var pendingRequestedAtMs: Long = 0L
        private var lastAttemptDisplayId: Int = -1
        private var lastAttemptTargetModeId: Int = 0
        private var attemptCount: Int = 0

        fun activePendingTargetModeId(displayId: Int): Int {
            if (pendingTargetModeId <= 0 || pendingDisplayId != displayId) return 0
            val elapsed = (clockMs() - pendingRequestedAtMs).coerceAtLeast(0L)
            return if (elapsed < settleTimeoutMs) pendingTargetModeId else 0
        }

        fun shouldDeferListenerReset(displayId: Int, currentModeId: Int): Boolean {
            val activePending = activePendingTargetModeId(displayId)
            return activePending > 0 && currentModeId != activePending
        }

        fun isRetrySuppressed(displayId: Int, targetModeId: Int): Boolean {
            if (targetModeId <= 0) return false
            if (activePendingTargetModeId(displayId) == targetModeId) return true
            return lastAttemptDisplayId == displayId &&
                lastAttemptTargetModeId == targetModeId &&
                attemptCount >= maxAttemptsPerTarget
        }

        fun recordApply(displayId: Int, targetModeId: Int, markPending: Boolean) {
            if (lastAttemptDisplayId == displayId && lastAttemptTargetModeId == targetModeId) {
                attemptCount += 1
            } else {
                lastAttemptDisplayId = displayId
                lastAttemptTargetModeId = targetModeId
                attemptCount = 1
            }
            if (markPending) {
                pendingDisplayId = displayId
                pendingTargetModeId = targetModeId
                pendingRequestedAtMs = clockMs()
            } else {
                pendingDisplayId = -1
                pendingTargetModeId = 0
                pendingRequestedAtMs = 0L
            }
        }

        fun onTargetModeReached(displayId: Int, reachedModeId: Int): Boolean {
            if (pendingTargetModeId > 0 && pendingDisplayId == displayId && reachedModeId == pendingTargetModeId) {
                pendingDisplayId = -1
                pendingTargetModeId = 0
                pendingRequestedAtMs = 0L
                attemptCount = 0
                return true
            }
            return false
        }

        fun resetAll() {
            pendingDisplayId = -1
            pendingTargetModeId = 0
            pendingRequestedAtMs = 0L
            lastAttemptDisplayId = -1
            lastAttemptTargetModeId = 0
            attemptCount = 0
        }
    }

    companion object {
        internal const val PREF_AFR_MODE_WHITELIST = "afr_mode_whitelist"
        internal const val PREF_AFR_ALLOWED_RESOLUTIONS = "afr_allowed_resolutions"
        internal const val PREF_AFR_ALLOWED_REFRESH_RATES = "afr_allowed_refresh_rates"
        internal const val MAX_AFR_RELATIVE_DIFF = 0.0011f // 0.11% tolerance (e.g. 23.976 vs 24.000)
        internal const val AFR_SWITCH_SETTLE_TIMEOUT_MS = 3_000L
        internal const val MAX_AFR_ATTEMPTS_PER_TARGET = 2
        private const val DEFAULT_RESYNC_PAUSE_MS = 2_000

        /** Longest time playback is held for a mode switch; reaching the mode ends the hold early. */
        internal fun resyncPauseMs(afrMode: AfrMode, chosenMs: Int): Int? = when {
            afrMode == AfrMode.SEAMLESS_ONLY -> null
            chosenMs > 0 -> chosenMs
            else -> DEFAULT_RESYNC_PAUSE_MS
        }

        private val HZ_SUFFIX_REGEX = Regex("(?i)hz$")
        private val defaultElapsedClockMs: () -> Long = {
            runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
        }

        internal fun stripHzSuffix(raw: String): String =
            raw.trim().replace(HZ_SUFFIX_REGEX, "").trim()

        internal fun readAfrModeWhitelist(context: Context): MainActivity.AfrModeWhitelist = runCatching {
            val prefs = context.applicationContext.getSharedPreferences("dialbird_prefs", Context.MODE_PRIVATE)
            val entries = prefs.getStringSet(PREF_AFR_MODE_WHITELIST, emptySet()).orEmpty()
            val resolutions = prefs.getStringSet(PREF_AFR_ALLOWED_RESOLUTIONS, emptySet()).orEmpty()
            val rates = prefs.getStringSet(PREF_AFR_ALLOWED_REFRESH_RATES, emptySet()).orEmpty()
            parseAfrWhitelist(entries, resolutions, rates)
        }.getOrDefault(MainActivity.AfrModeWhitelist())

        internal fun isWithinAfrTolerance(modeRefreshHz: Float, targetHz: Float): Boolean {
            if (modeRefreshHz <= 0f || targetHz <= 0f) return false
            return abs(modeRefreshHz - targetHz) <= targetHz * MAX_AFR_RELATIVE_DIFF
        }

        internal fun parseResolutionToken(raw: String): Pair<Int, Int>? {
            val parts = raw.trim().lowercase(Locale.ROOT).split('x')
            if (parts.size != 2) return null
            val w = parts[0].toIntOrNull() ?: return null
            val h = parts[1].toIntOrNull() ?: return null
            return if (w > 0 && h > 0) w to h else null
        }

        internal fun parseAfrWhitelist(
            entriesRaw: Set<String> = emptySet(),
            resolutionsRaw: Set<String> = emptySet(),
            refreshRatesRaw: Set<String> = emptySet(),
        ): MainActivity.AfrModeWhitelist {
            val cleanEntries = entriesRaw.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            val parsedRes = resolutionsRaw.asSequence().mapNotNull(::parseResolutionToken).toSet()
            val parsedRates = refreshRatesRaw.asSequence()
                .mapNotNull { stripHzSuffix(it).toFloatOrNull() }
                .filter { it > 1f }
                .toSet()
            return MainActivity.AfrModeWhitelist(
                allowedModeEntries = cleanEntries,
                allowedResolutions = parsedRes,
                allowedRefreshRatesHz = parsedRates,
            )
        }

        internal fun findMatchingMode(
            modes: List<MainActivity.DisplayModeSpec>,
            target: MainActivity.DisplayModeSpec,
        ): MainActivity.DisplayModeSpec? = modes
            .filter {
                it.physicalWidth == target.physicalWidth &&
                    it.physicalHeight == target.physicalHeight &&
                    isWithinAfrTolerance(it.refreshRate, target.refreshRate)
            }
            .minByOrNull { abs(it.refreshRate - target.refreshRate) }

        internal fun requiredHdrTypeForFormat(hdrFormat: String): Int? {
            val norm = hdrFormat.trim().lowercase(Locale.ROOT)
            return when {
                norm.isEmpty() || norm == "sdr" -> null
                "dolby" in norm || norm == "dv" -> Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION
                "hdr10+" in norm || "hdr10plus" in norm -> Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS
                "hdr10" in norm -> Display.HdrCapabilities.HDR_TYPE_HDR10
                "hlg" in norm -> Display.HdrCapabilities.HDR_TYPE_HLG
                "hdr" in norm -> -1
                else -> null
            }
        }

        internal fun hdrSafetyTier(
            modeHdrTypes: Set<Int>,
            activeHdrFormat: String,
            anyModeReportsHdr: Boolean,
        ): Int {
            val requiredType = requiredHdrTypeForFormat(activeHdrFormat) ?: return 0
            if (!anyModeReportsHdr) return 0
            if (requiredType == -1) {
                return if (modeHdrTypes.any { it > 0 }) 0 else 3
            }
            return when {
                requiredType in modeHdrTypes -> 0
                requiredType == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS &&
                    Display.HdrCapabilities.HDR_TYPE_HDR10 in modeHdrTypes -> 1
                modeHdrTypes.any { it > 0 } -> 2
                else -> 3
            }
        }

        internal fun selectBestAfrDisplayMode(
            afrMode: AfrMode,
            videoFpsFloat: Float,
            videoActive: Boolean,
            activeHdrFormat: String = "SDR",
            currentMode: MainActivity.DisplayModeSpec?,
            baselineMode: MainActivity.DisplayModeSpec? = currentMode,
            supportedModes: List<MainActivity.DisplayModeSpec>,
            whitelist: MainActivity.AfrModeWhitelist = MainActivity.AfrModeWhitelist(),
        ): MainActivity.AfrModeSelectionResult {
            if (!videoActive || afrMode == AfrMode.OFF || currentMode == null || videoFpsFloat <= 1f) {
                return MainActivity.AfrModeSelectionResult(0, baselineMode ?: currentMode, usedSeamlessArrFallback = false)
            }
            val effectiveModes = if (supportedModes.any { it.modeId == currentMode.modeId }) {
                supportedModes
            } else {
                supportedModes + currentMode
            }
            val baseSpec = baselineMode ?: currentMode
            val baseRes = baseSpec.physicalWidth to baseSpec.physicalHeight
            val sameResFallback = effectiveModes.filter {
                it.physicalWidth == baseRes.first && it.physicalHeight == baseRes.second
            }
            // Fail closed when the user configured a non-empty whitelist and no supported display
            // mode satisfies it (never bypass user-configured whitelist back to sameResFallback).
            val resolutionPool = when {
                whitelist.isEmpty -> sameResFallback
                whitelist.allowedResolutions.isNotEmpty() || whitelist.allowedModeEntries.isNotEmpty() ->
                    effectiveModes.filter { whitelist.allows(it) }
                else -> sameResFallback.filter { whitelist.allows(it) }
            }
            if (!whitelist.isEmpty && resolutionPool.isEmpty()) {
                return MainActivity.AfrModeSelectionResult(
                    targetModeId = 0,
                    selectedSpec = null,
                    usedSeamlessArrFallback = false,
                )
            }

            val seamlessRates = buildSet {
                add(currentMode.refreshRate)
                addAll(currentMode.alternativeRefreshRates)
                add(baseSpec.refreshRate)
                addAll(baseSpec.alternativeRefreshRates)
            }

            val candidates = if (afrMode == AfrMode.SEAMLESS_ONLY) {
                resolutionPool.filter { mode -> seamlessRates.any { rate -> isWithinAfrTolerance(mode.refreshRate, rate) } }
            } else {
                resolutionPool
            }

            val anyModeReportsHdr = effectiveModes.any { mode -> mode.supportedHdrTypes.any { it > 0 } }
            var bestMode: MainActivity.DisplayModeSpec? = null
            var bestScore = Float.MAX_VALUE
            for (mode in candidates) {
                val hdrTier = hdrSafetyTier(mode.supportedHdrTypes, activeHdrFormat, anyModeReportsHdr)
                val isSeamless = seamlessRates.any { rate -> isWithinAfrTolerance(mode.refreshRate, rate) }
                val resPenalty = if (mode.physicalWidth == baseRes.first && mode.physicalHeight == baseRes.second) 0f else 0.5f
                val seamlessPenalty = if (isSeamless) 0f else 0.05f
                for (mult in 1..5) {
                    val targetHz = videoFpsFloat * mult
                    if (isWithinAfrTolerance(mode.refreshRate, targetHz)) {
                        val relDiff = abs(mode.refreshRate - targetHz) / targetHz
                        val score = hdrTier * 1000f + (mult - 1) * 0.25f + seamlessPenalty + resPenalty + relDiff * 100f
                        if (score < bestScore) {
                            bestScore = score
                            bestMode = mode
                        }
                    }
                }
            }

            // Refuse switching to an SDR-only mode when active stream is HDR and current or
            // baseline mode preserves HDR capability.
            if (bestMode != null && anyModeReportsHdr && requiredHdrTypeForFormat(activeHdrFormat) != null) {
                val bestHdrTier = hdrSafetyTier(bestMode.supportedHdrTypes, activeHdrFormat, true)
                val currentHdrTier = hdrSafetyTier(currentMode.supportedHdrTypes, activeHdrFormat, true)
                val baselineHdrTier = hdrSafetyTier(baseSpec.supportedHdrTypes, activeHdrFormat, true)
                val minRetainedTier = minOf(currentHdrTier, baselineHdrTier)
                if (bestHdrTier == 3 && minRetainedTier < 3) {
                    bestMode = null
                }
            }

            if (afrMode == AfrMode.SEAMLESS_ONLY && bestMode == null) {
                return MainActivity.AfrModeSelectionResult(targetModeId = 0, selectedSpec = null, usedSeamlessArrFallback = true)
            }
            return MainActivity.AfrModeSelectionResult(
                targetModeId = bestMode?.modeId ?: 0,
                selectedSpec = bestMode,
                usedSeamlessArrFallback = false,
            )
        }

        internal fun shouldApplyDisplayModeChange(
            targetModeId: Int,
            activeModeId: Int,
            lastAppliedDisplayModeId: Int,
            currentWindowPreferredModeId: Int = lastAppliedDisplayModeId,
            pendingAfrTargetModeId: Int = 0,
            retrySuppressed: Boolean = false,
        ): Boolean = if (targetModeId > 0) {
            if (pendingAfrTargetModeId == targetModeId || retrySuppressed) {
                false
            } else {
                targetModeId != activeModeId ||
                    targetModeId != lastAppliedDisplayModeId ||
                    currentWindowPreferredModeId != targetModeId
            }
        } else {
            lastAppliedDisplayModeId != 0 || currentWindowPreferredModeId != 0
        }

        internal fun shouldHoldAfrForUiState(st: MainUiState): Boolean =
            shouldHoldAfrTransition(
                activeSection = st.activeSection,
                showOnboardingOverlay = st.showOnboardingOverlay,
                showProfilePicker = st.showProfilePicker,
                showCastCredentialWarning = st.showCastCredentialWarning,
                lanSetupActive = st.lanSetup.isActive,
                hasActiveReminderBanner = st.activeReminderBanner != null,
                hasCatchupDiagnosticsOpen = st.catchupDiagnostics.isLoading || st.catchupDiagnostics.report != null,
                hasWindowFocus = true,
                isResumed = true,
                isInPip = false,
            )

        internal fun shouldHoldAfrTransition(
            activeSection: NavSection,
            showOnboardingOverlay: Boolean,
            showProfilePicker: Boolean,
            showCastCredentialWarning: Boolean,
            lanSetupActive: Boolean,
            hasActiveReminderBanner: Boolean,
            hasCatchupDiagnosticsOpen: Boolean,
            hasWindowFocus: Boolean,
            isResumed: Boolean,
            isInPip: Boolean,
        ): Boolean = activeSection == NavSection.SETTINGS ||
            showOnboardingOverlay ||
            showProfilePicker ||
            showCastCredentialWarning ||
            lanSetupActive ||
            hasActiveReminderBanner ||
            hasCatchupDiagnosticsOpen ||
            (!hasWindowFocus && isResumed && !isInPip)

        internal fun reconcileBaselineDisplaySpec(
            baselineDisplayId: Int,
            activeDisplayId: Int,
            baselineDisplayModeId: Int,
            baselineSpec: MainActivity.DisplayModeSpec?,
            lastAppliedDisplayModeId: Int,
            preferredDisplayModeId: Int,
            pendingTargetModeId: Int,
            currentSpec: MainActivity.DisplayModeSpec,
            effectiveSupported: List<MainActivity.DisplayModeSpec>,
        ): Triple<Int, Int, MainActivity.DisplayModeSpec?> {
            val resolvedBaseline = baselineSpec?.let { savedSpec ->
                effectiveSupported.firstOrNull {
                    it.modeId == baselineDisplayModeId &&
                        it.physicalWidth == savedSpec.physicalWidth &&
                        it.physicalHeight == savedSpec.physicalHeight &&
                        isWithinAfrTolerance(it.refreshRate, savedSpec.refreshRate)
                } ?: findMatchingMode(effectiveSupported, savedSpec)
            } ?: effectiveSupported.firstOrNull { it.modeId == baselineDisplayModeId }

            val isIdle = lastAppliedDisplayModeId == 0 &&
                preferredDisplayModeId == 0 &&
                pendingTargetModeId == 0
            if (baselineDisplayId == activeDisplayId &&
                isIdle &&
                resolvedBaseline != null &&
                shouldRefreshBaselineDisplayMode(
                    baselineDisplayId = baselineDisplayId,
                    activeDisplayId = activeDisplayId,
                    baselineDisplayModeId = resolvedBaseline.modeId,
                    lastAppliedDisplayModeId = lastAppliedDisplayModeId,
                    currentModeId = currentSpec.modeId,
                    currentWidth = currentSpec.physicalWidth,
                    currentHeight = currentSpec.physicalHeight,
                    baselineWidth = resolvedBaseline.physicalWidth,
                    baselineHeight = resolvedBaseline.physicalHeight,
                )
            ) {
                return Triple(activeDisplayId, currentSpec.modeId, currentSpec)
            }
            if (resolvedBaseline != null && baselineDisplayId == activeDisplayId) {
                return Triple(activeDisplayId, resolvedBaseline.modeId, resolvedBaseline)
            }
            if (shouldRefreshBaselineDisplayMode(
                    baselineDisplayId = baselineDisplayId,
                    activeDisplayId = activeDisplayId,
                    baselineDisplayModeId = baselineDisplayModeId,
                    lastAppliedDisplayModeId = lastAppliedDisplayModeId,
                    currentModeId = currentSpec.modeId,
                    currentWidth = currentSpec.physicalWidth,
                    currentHeight = currentSpec.physicalHeight,
                    baselineWidth = resolvedBaseline?.physicalWidth,
                    baselineHeight = resolvedBaseline?.physicalHeight,
                )
            ) {
                return Triple(activeDisplayId, currentSpec.modeId, currentSpec)
            }
            return Triple(baselineDisplayId, baselineDisplayModeId, baselineSpec)
        }

        internal fun shouldRefreshBaselineDisplayMode(
            baselineDisplayId: Int,
            activeDisplayId: Int,
            baselineDisplayModeId: Int,
            lastAppliedDisplayModeId: Int,
            currentModeId: Int,
            currentWidth: Int,
            currentHeight: Int,
            baselineWidth: Int?,
            baselineHeight: Int?,
        ): Boolean {
            if (baselineDisplayId != activeDisplayId || baselineDisplayModeId <= 0) return true
            if (baselineWidth == null || baselineHeight == null) return true
            if (currentWidth != baselineWidth || currentHeight != baselineHeight) return true
            if (lastAppliedDisplayModeId <= 0 && baselineDisplayModeId != currentModeId) return true
            return false
        }
    }
}
