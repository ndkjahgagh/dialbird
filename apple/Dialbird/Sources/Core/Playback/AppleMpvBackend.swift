import Foundation
import os
import DialbirdCore
#if canImport(Libmpv)
import Libmpv
#elseif canImport(MPVKit)
import MPVKit
#endif

/// Serialized per-holder lifecycle coordinator ensuring in-flight `mpv_set_property`/`mpv_command`
/// accesses and the `mpv_wait_event` loop fully drain BEFORE `mpv_terminate_destroy`.
final class AppleMpvLifecycleCoordinator: @unchecked Sendable {
    enum State: Equatable {
        case idle
        case active
        case tearingDown
    }

    struct AttachedResources {
        let handle: OpaquePointer
        let wakeupHandle: (OpaquePointer) -> Void
        let destroyHandle: (OpaquePointer) -> Void
    }

    private let condition = NSCondition()
    private let teardownQueue: DispatchQueue
    private let teardownQueueKey = DispatchSpecificKey<UInt8>()
    private let eventLoopQueue: DispatchQueue
    private let eventLoopQueueKey = DispatchSpecificKey<UInt8>()

    private var state: State = .idle
    private var generation: UInt64 = 0
    private var activeOpenGeneration: UInt64 = 0
    private var lastRepliedLoadGeneration: UInt64 = 0
    private var acceptedOpenGeneration: UInt64 = 0
    private var currentResources: AttachedResources?
    private var inFlightAccessCount: Int = 0
    private var eventLoopActive: Bool = false

    init(labelSuffix: String = UUID().uuidString) {
        self.teardownQueue = DispatchQueue(label: "com.dialbird.mpv.teardown.\(labelSuffix)", qos: .userInitiated)
        self.eventLoopQueue = DispatchQueue(label: "com.dialbird.mpv.events.\(labelSuffix)", qos: .userInitiated)
        self.teardownQueue.setSpecific(key: teardownQueueKey, value: 1)
        self.eventLoopQueue.setSpecific(key: eventLoopQueueKey, value: 1)
    }

    var currentState: State {
        condition.lock()
        defer { condition.unlock() }
        return state
    }

    var isActive: Bool {
        currentState == .active
    }

    @discardableResult
    func attach(resources: AttachedResources, openGeneration: UInt64 = 0) -> UInt64 {
        // Prevent handle leak if caller attaches while a previous handle is still active.
        var displaced: AttachedResources? = nil
        condition.lock()
        while state == .tearingDown {
            condition.wait()
        }
        if state == .active, let existing = currentResources {
            displaced = existing
            currentResources = nil
            state = .tearingDown
            condition.broadcast()
        }
        condition.unlock()

        if let displaced {
            displaced.wakeupHandle(displaced.handle)
            let drainDisplaced = {
                self.condition.lock()
                while self.inFlightAccessCount > 0 || self.eventLoopActive {
                    self.condition.wait()
                }
                self.condition.unlock()
                displaced.destroyHandle(displaced.handle)
                self.condition.lock()
                self.state = .idle
                self.condition.broadcast()
                self.condition.unlock()
            }
            if DispatchQueue.getSpecific(key: teardownQueueKey) == nil,
               DispatchQueue.getSpecific(key: eventLoopQueueKey) == nil {
                teardownQueue.sync(execute: drainDisplaced)
            } else {
                drainDisplaced()
            }
        }

        condition.lock()
        while state == .tearingDown {
            condition.wait()
        }
        generation &+= 1
        activeOpenGeneration = openGeneration
        lastRepliedLoadGeneration = openGeneration
        acceptedOpenGeneration = openGeneration
        currentResources = resources
        state = .active
        let gen = generation
        condition.unlock()
        return gen
    }

    func prepareForReuse(expectedOpenGeneration: UInt64) -> Bool {
        condition.lock()
        defer { condition.unlock() }
        guard state == .active, expectedOpenGeneration != 0 else { return false }
        activeOpenGeneration = expectedOpenGeneration
        lastRepliedLoadGeneration = 0
        acceptedOpenGeneration = 0
        return true
    }

    func handleLoadCommandReply(replyGeneration: UInt64, status: Int32 = 0) -> (matched: Bool, activeGen: UInt64) {
        condition.lock()
        defer { condition.unlock() }
        guard state == .active, replyGeneration != 0, replyGeneration == activeOpenGeneration else {
            return (false, activeOpenGeneration)
        }
        if status < 0 {
            lastRepliedLoadGeneration = 0
            acceptedOpenGeneration = 0
        } else {
            lastRepliedLoadGeneration = replyGeneration
        }
        return (true, replyGeneration)
    }

    func handleStartFile() -> UInt64? {
        condition.lock()
        defer { condition.unlock() }
        guard state == .active, activeOpenGeneration != 0, lastRepliedLoadGeneration == activeOpenGeneration else {
            return nil
        }
        acceptedOpenGeneration = activeOpenGeneration
        return acceptedOpenGeneration
    }

    func acceptedOpenGenerationValue() -> UInt64? {
        condition.lock()
        defer { condition.unlock() }
        guard state == .active, acceptedOpenGeneration != 0 else { return nil }
        return acceptedOpenGeneration
    }

    func acceptedGenerationMatches(_ expected: UInt64) -> Bool {
        condition.lock()
        defer { condition.unlock() }
        return state == .active && expected != 0 && acceptedOpenGeneration == expected
    }

    func withActiveHandle<T>(_ body: (OpaquePointer) -> T) -> T? {
        condition.lock()
        guard state == .active, let handle = currentResources?.handle else {
            condition.unlock()
            return nil
        }
        inFlightAccessCount += 1
        condition.unlock()

        defer {
            condition.lock()
            inFlightAccessCount -= 1
            if inFlightAccessCount == 0 {
                condition.broadcast()
            }
            condition.unlock()
        }
        return body(handle)
    }

    func runEventLoop(
        generation expectedGen: UInt64,
        body: @escaping (_ handle: OpaquePointer, _ shouldContinue: @escaping () -> Bool) -> Void
    ) {
        condition.lock()
        guard state == .active, generation == expectedGen, let handle = currentResources?.handle else {
            condition.unlock()
            return
        }
        eventLoopActive = true
        condition.unlock()

        eventLoopQueue.async {
            defer {
                self.condition.lock()
                self.eventLoopActive = false
                self.condition.broadcast()
                self.condition.unlock()
            }
            body(handle) { [weak self] in
                guard let self else { return false }
                self.condition.lock()
                defer { self.condition.unlock() }
                return self.state == .active && self.generation == expectedGen
            }
        }
    }

    func teardown(waitForCompletion: Bool) {
        condition.lock()
        switch state {
        case .idle:
            condition.unlock()
            return
        case .tearingDown:
            if waitForCompletion,
               DispatchQueue.getSpecific(key: teardownQueueKey) == nil,
               DispatchQueue.getSpecific(key: eventLoopQueueKey) == nil {
                while state == .tearingDown {
                    condition.wait()
                }
            }
            condition.unlock()
            return
        case .active:
            state = .tearingDown
            activeOpenGeneration = 0
            lastRepliedLoadGeneration = 0
            acceptedOpenGeneration = 0
            let resources = currentResources
            currentResources = nil
            condition.broadcast()
            condition.unlock()

            guard let resources else {
                condition.lock()
                state = .idle
                condition.broadcast()
                condition.unlock()
                return
            }

            resources.wakeupHandle(resources.handle)

            let orderedTeardown = {
                self.condition.lock()
                while self.inFlightAccessCount > 0 || self.eventLoopActive {
                    self.condition.wait()
                }
                self.condition.unlock()

                resources.destroyHandle(resources.handle)

                self.condition.lock()
                self.state = .idle
                self.condition.broadcast()
                self.condition.unlock()
            }

            if waitForCompletion,
               DispatchQueue.getSpecific(key: teardownQueueKey) == nil,
               DispatchQueue.getSpecific(key: eventLoopQueueKey) == nil {
                teardownQueue.sync(execute: orderedTeardown)
            } else {
                teardownQueue.async(execute: orderedTeardown)
            }
        }
    }
}

struct AppleMpvStructuralKey: Equatable {
    static let runtimeResetOptionKeys: Set<String> = [
        "start",
        "pause",
        "sub-ass",
        "sub-use-margins",
        "sub-color",
    ]

    let metalWid: Int64?
    let options: [String: String]

    init(metalWid: Int64?, profileOptions: [String: String], omitStreamLavfO: Bool) {
        self.metalWid = metalWid
        var filtered = profileOptions
        for key in Self.runtimeResetOptionKeys {
            filtered.removeValue(forKey: key)
        }
        if omitStreamLavfO {
            filtered.removeValue(forKey: "stream-lavf-o")
        }
        self.options = filtered
    }
}

extension ApplePlayerSlotHandle {
    static func mpvAudioChannelCount(_ reported: Int64) -> Int32 {
        // Zero means unavailable to the shared stream matcher. Mono must remain distinct.
        Int32(clamping: max(0, reported))
    }

    func refreshAudioOutputRoute(isHdmi: Bool) {
        #if canImport(Libmpv) || canImport(MPVKit)
        stateLock.lock()
        let isMpv = (backend == .mpv)
        let cfg = currentConfig?.engineConfig
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        guard isMpv else { return }
        let channels = cfg.map { AppleMpvOptionBuilder.audioChannelsOption(engineConfig: $0, isHdmiOutput: isHdmi) }
            ?? (isHdmi ? "7.1,5.1,stereo" : "auto-safe")
        let downmix = cfg.map { AppleMpvOptionBuilder.audioDownmixOption(engineConfig: $0) } ?? "no"
        updateMpv(lifecycle) { mpv in
            _ = mpv_set_property_string(mpv, "audio-channels", channels)
            _ = mpv_set_property_string(mpv, "ad-lavc-downmix", downmix)
        }
        #else
        _ = isHdmi
        #endif
    }

    static func parseMpvSeekableRangeSeconds(
        fromCacheStateJson json: String,
        currentTimeSec: Double? = nil
    ) -> (start: Double, end: Double)? {
        if let pair = LibMpvLiveEdgeMath.shared.parseSeekableRangeSec(
            cacheStateJson: json,
            currentTimeSec: currentTimeSec.map { KotlinDouble(value: $0) }
        ),
           let start = pair.first?.doubleValue,
           let end = pair.second?.doubleValue,
           start.isFinite, end.isFinite, start >= 0, end > start {
            return (start: start, end: end)
        }
        return nil
    }

    static func parseMpvSeekableEndSeconds(fromCacheStateJson json: String) -> Double? {
        if let range = parseMpvSeekableRangeSeconds(fromCacheStateJson: json) {
            return range.end
        }
        guard let data = json.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let ranges = obj["seekable-ranges"] as? [[String: Any]],
              let lastRange = ranges.last,
              let endNum = lastRange["end"] as? NSNumber else {
            return nil
        }
        let end = endNum.doubleValue
        return (end.isFinite && end >= 0) ? end : nil
    }

    func startMpv(
        url: URL,
        headers: [String: String],
        config: SlotPlaybackConfig,
        renderView: AppleSlotRenderView?,
        expectedGeneration: UInt64,
        overrideStartPositionMs: Int64? = nil
    ) {
        dispatchPrecondition(condition: .onQueue(.main))
        guard isCurrentGeneration(expectedGeneration) else { return }
        guard Self.isAllowedMediaURL(url) else {
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .transportBlocked,
                localizedMessage: engine?.playbackMessage("apple_invalid_stream_url"),
                httpStatusCode: nil,
                transportErrorMessage: engine?.playbackMessage("apple_invalid_stream_url"),
                isBehindLiveWindow: false,
                isUnrecognizedFormat: true,
                isAudioDecoderError: false,
                isDecoderFailure: false,
                isCodecResourceExhausted: false,
                retryAfterHeader: nil
            )
            return
        }
        teardownBackends(syncMain: false, preserveMpvForReuse: true)
        guard isCurrentGeneration(expectedGeneration) else { return }
        stateLock.lock()
        boundRenderView = renderView
        stateLock.unlock()

        #if canImport(Libmpv) || canImport(MPVKit)
        // Clear any SwiftUI text cues since libmpv renders subtitles natively into the Metal/Vulkan frame.
        engine?.updateSlotCues(slotId: slotId, cues: [])

        renderView?.presentAvPlayer(nil, visible: false)

        // Capture the CAMetalLayer address on the Main Thread before handing off initialization to the
        // serial background mpvSessionQueue (ensuring prior mpv instances release the layer off-main).
        let keptRenderViewBox = renderView.map { UncheckedSendable(value: $0) }
        let metalWid: Int64? = renderView.map { rv in
            let layerAddress = Int(bitPattern: Unmanaged.passUnretained(rv.metalLayer).toOpaque())
            return Int64(layerAddress)
        }
        let isHdmiOutput = AppleMpvOptionBuilder.isHdmiRouteActive()
        let subUseMargins = engine?.subUseMargins ?? false
        let initialSubOffsetMs = engine?.captionOffsetMs ?? 0

        mpvSessionQueue.async { [weak self] in
            guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
            self.startMpvOnSessionQueue(
                url: url,
                headers: headers,
                config: config,
                keptRenderViewBox: keptRenderViewBox,
                metalWid: metalWid,
                isHdmiOutput: isHdmiOutput,
                subUseMargins: subUseMargins,
                initialSubOffsetMs: initialSubOffsetMs,
                expectedGeneration: expectedGeneration,
                overrideStartPositionMs: overrideStartPositionMs
            )
        }
        #else
        startAvPlayer(
            url: url,
            headers: headers,
            config: config,
            renderView: renderView,
            expectedGeneration: expectedGeneration
        )
        #endif
    }

    #if canImport(Libmpv) || canImport(MPVKit)
    private func latestPlayWhenReady(fallback config: SlotPlaybackConfig) -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return currentConfig?.playWhenReady ?? config.playWhenReady
    }

    /// Call after publishing `backend = .mpv`. play()/pause() store their intent before touching mpv, so once
    /// the stored intent matches what was written here, a later command's own write lands after this one.
    private func applyLatestPlayIntent(
        to lifecycle: AppleMpvLifecycleCoordinator,
        fallback config: SlotPlaybackConfig
    ) {
        var playWhenReady = latestPlayWhenReady(fallback: config)
        while true {
            let applied = playWhenReady
            mpvStateLock.lock()
            mpvPaused = !applied
            mpvStateLock.unlock()
            lifecycle.withActiveHandle { mpv in
                var pauseFlag: Int32 = applied ? 0 : 1
                _ = mpv_set_property(mpv, "pause", MPV_FORMAT_FLAG, &pauseFlag)
            }
            playWhenReady = latestPlayWhenReady(fallback: config)
            if playWhenReady == applied { return }
        }
    }

    private func startMpvOnSessionQueue(
        url: URL,
        headers: [String: String],
        config: SlotPlaybackConfig,
        keptRenderViewBox: UncheckedSendable<AppleSlotRenderView>?,
        metalWid: Int64?,
        isHdmiOutput: Bool,
        subUseMargins: Bool,
        initialSubOffsetMs: Int64,
        expectedGeneration: UInt64,
        overrideStartPositionMs: Int64? = nil
    ) {
        guard isCurrentGeneration(expectedGeneration) else { return }

        // M193: Load app-owned Companion / SMB loopback URLs directly (auth proxy forbids loopback upstreams).
        let isAppOwnedLoopback = LanDvrCompanionClient.shared.isRegisteredLoopbackUrl(url)
            || AppleSmbClient.shared.isRegisteredLoopbackUrl(url)
        let allowLan = currentAllowPrivateLanSnapshot()
        let needsAuthProxy = !isAppOwnedLoopback && AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: url, headers: headers, allowPrivateLan: allowLan
        )
        let loadUrl: URL
        let effectiveMpvHeaders: [String: String]
        var createdRouteId: String? = nil

        if isAppOwnedLoopback {
            loadUrl = url
            effectiveMpvHeaders = [:]
        } else if needsAuthProxy {
            guard let registered = AppleOriginBoundAuthProxy.shared.registerRoute(
                targetUrl: url,
                headers: headers,
                allowPrivateLan: allowLan
            ) else {
                teardownPreservedMpvIfCurrent(expectedGeneration: expectedGeneration)
                engine?.emitSlotError(
                    slotId: slotId,
                    errorCode: .unavailable,
                    localizedMessage: engine?.playbackMessage("apple_proxy_failed"),
                    httpStatusCode: nil,
                    transportErrorMessage: engine?.playbackMessage("apple_proxy_failed"),
                    isBehindLiveWindow: false,
                    isUnrecognizedFormat: false,
                    isAudioDecoderError: false,
                    isDecoderFailure: false,
                    isCodecResourceExhausted: false,
                    retryAfterHeader: nil
                )
                return
            }
            createdRouteId = registered.routeId
            loadUrl = registered.proxyUrl
            effectiveMpvHeaders = AppleStreamSecurity.nonSensitiveHeaders(from: headers)
        } else {
            loadUrl = url
            effectiveMpvHeaders = headers
        }

        guard isCurrentGeneration(expectedGeneration) else {
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            return
        }

        // The config was captured when the open began; a pause or play may have arrived since.
        let initialPlayWhenReady = latestPlayWhenReady(fallback: config)
        let profile = AppleMpvOptionBuilder.build(
            url: loadUrl,
            engineConfig: config.engineConfig,
            isHdmiOutput: isHdmiOutput,
            isMultiView: config.isMultiView,
            videoDecoderOverride: config.videoDecoderOverride,
            startPositionMs: overrideStartPositionMs ?? config.startPositionMs?.int64Value,
            playWhenReady: initialPlayWhenReady,
            subUseMargins: subUseMargins
        )
        let structuralKey = AppleMpvStructuralKey(
            metalWid: metalWid,
            profileOptions: profile.options,
            omitStreamLavfO: needsAuthProxy
        )
        let mpvHeaders = AppleMpvOptionBuilder.mpvHttpHeaders(from: effectiveMpvHeaders)
        let headerFields = mpvHeaders.headerFields
        let userAgentValue = mpvHeaders.userAgent
        let startPositionMs = overrideStartPositionMs ?? config.startPositionMs?.int64Value

        stateLock.lock()
        guard openGeneration == expectedGeneration else {
            stateLock.unlock()
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            return
        }
        let existingLifecycle = mpvLifecycle
        let existingKey = mpvStructuralKey
        let aspectSnapshot = currentAspectMode
        let loudnessSnapshot = currentLoudnessMode
        let speedSnapshot = currentSpeed
        let audioDelaySnapshot = currentAudioDelayMs
        let audioChoice = selectedAudioOverride.flatMap { $0.hasPrefix("av:") ? nil : $0 }
        let handoffForGen = (pendingTrackHandoff?.generation == expectedGeneration) ? pendingTrackHandoff : nil
        let subtitleChoice: String? = (handoffForGen?.subtitle?.isExplicitOff == true)
            ? "no"
            : (selectedSubtitleOverride.flatMap { $0.hasPrefix("av:") ? nil : $0 } ?? config.mpvSubtitleSelection)
        let bgAudioOnlySnapshot = (engine?.mpvVideoSuspended == true)
        stateLock.unlock()

        if let existingLifecycle, existingKey == structuralKey, existingLifecycle.isActive {
            let prepared = existingLifecycle.prepareForReuse(expectedOpenGeneration: expectedGeneration)
            let runtimeApplied: Bool = prepared ? (existingLifecycle.withActiveHandle { handle -> Bool in
                let startStr = (startPositionMs ?? 0) > 0
                    ? String(format: "%.3f", Double(startPositionMs ?? 0) / 1000.0)
                    : "none"
                var ok = true
                if mpv_set_property_string(handle, "start", startStr) < 0 { ok = false }
                var pauseFlag: Int32 = initialPlayWhenReady ? 0 : 1
                if mpv_set_property(handle, "pause", MPV_FORMAT_FLAG, &pauseFlag) < 0 { ok = false }
                if mpv_set_property_string(handle, "sub-ass", config.engineConfig.useLibassForAss ? "yes" : "no") < 0 { ok = false }
                if mpv_set_property_string(handle, "sub-use-margins", subUseMargins ? "yes" : "no") < 0 { ok = false }
                if let sid = subtitleChoice ?? (config.preserveTrackOverrides ? nil : "auto"),
                   mpv_set_property_string(handle, "sid", sid) < 0 { ok = false }
                if let aid = audioChoice ?? (config.preserveTrackOverrides ? nil : "auto"),
                   mpv_set_property_string(handle, "aid", aid) < 0 { ok = false }
                if mpv_set_property_string(handle, "vid", bgAudioOnlySnapshot ? "no" : "auto") < 0 { ok = false }
                if mpv_set_property_string(handle, "user-agent", userAgentValue) < 0 { ok = false }
                if !setMpvStringArrayProperty(handle, name: "http-header-fields", values: headerFields) {
                    ok = false
                }
                guard ok else { return false }
                applyMpvAspect(handle, aspectMode: aspectSnapshot)
                applyMpvPgsHdrBrightness(handle, percent: Int(config.engineConfig.clampedPgsHdrBrightnessPercent))
                if let pic = engine?.currentPictureAdjustmentsSnapshot() {
                    applyMpvPictureAdjustments(handle, adjustments: pic)
                }
                var speedVal = Double(speedSnapshot)
                _ = mpv_set_property(handle, "speed", MPV_FORMAT_DOUBLE, &speedVal)
                var audioDelaySec = Double(audioDelaySnapshot) / 1000.0
                _ = mpv_set_property(handle, "audio-delay", MPV_FORMAT_DOUBLE, &audioDelaySec)
                var subDelaySec = Double(initialSubOffsetMs) / 1000.0
                _ = mpv_set_property(handle, "sub-delay", MPV_FORMAT_DOUBLE, &subDelaySec)
                return true
            } ?? false) : false

            if runtimeApplied {
                stateLock.lock()
                guard openGeneration == expectedGeneration, mpvLifecycle === existingLifecycle else {
                    stateLock.unlock()
                    AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
                    return
                }
                backend = .mpv
                activeProxyRouteId = createdRouteId
                lastAppliedMpvAspectMode = aspectSnapshot
                stateLock.unlock()

                mpvStateLock.lock()
                lastObservedHttpStatus = nil
                lastObservedRetryAfter = nil
                mpvBuffering = false
                mpvLoadedGeneration = 0
                mpvStateLock.unlock()
                applyLatestPlayIntent(to: existingLifecycle, fallback: config)

                engine?.updateSlotEngineBackend(slotId: slotId, backendName: "libmpv")
                applyEffectiveVolume()
                setLoudnessMode(mode: loudnessSnapshot)
                applyCaptionOptions()
                let status = existingLifecycle.withActiveHandle { handle in
                    mpvCommand(handle, args: ["loadfile", loadUrl.absoluteString, "replace"], replyUserdata: expectedGeneration)
                } ?? -1
                if status < 0 {
                    handleLoadStatus(status, generation: expectedGeneration, coordinator: existingLifecycle)
                    return
                }
                updateNowPlayingInfo(isPlaying: latestPlayWhenReady(fallback: config))
                return
            }
        }

        // Cold path: drain any displaced handle before creating a new libmpv instance so CAMetalLayer is free.
        var lifecycleToDrain: AppleMpvLifecycleCoordinator? = nil
        stateLock.lock()
        if let current = mpvLifecycle {
            lifecycleToDrain = current
            mpvLifecycle = nil
            mpvStructuralKey = nil
            lastAppliedMpvAspectMode = nil
        }
        stateLock.unlock()
        lifecycleToDrain?.teardown(waitForCompletion: true)

        guard isCurrentGeneration(expectedGeneration) else {
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            return
        }

        mpvStateLock.lock()
        lastObservedHttpStatus = nil
        lastObservedRetryAfter = nil
        mpvPaused = !initialPlayWhenReady
        mpvBuffering = false
        mpvLoadedGeneration = 0
        mpvStateLock.unlock()

        guard let mpv = mpv_create() else {
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .codecExhausted,
                localizedMessage: engine?.playbackMessage("apple_mpv_start_failed"),
                httpStatusCode: nil,
                transportErrorMessage: nil,
                isBehindLiveWindow: false,
                isUnrecognizedFormat: false,
                isAudioDecoderError: false,
                isDecoderFailure: true,
                isCodecResourceExhausted: true,
                retryAfterHeader: nil
            )
            return
        }

        if var wid = metalWid {
            let widRc = mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &wid)
            if widRc < 0 {
                let errMsg = String(cString: mpv_error_string(widRc))
                Self.mpvLogger.error("mpv_set_option(wid) failed (\(widRc)): \(errMsg, privacy: .public)")
            }
        }
        let tlsVerificationEnabled = profile.applyStartupOptions(omitStreamLavfO: needsAuthProxy) { key, value in
            setMpvOption(mpv, key, value)
        }
        if let audioChoice { setMpvOption(mpv, "aid", audioChoice) }
        if let sidSelection = subtitleChoice {
            setMpvOption(mpv, "sid", sidSelection)
        }
        if !userAgentValue.isEmpty {
            setMpvOption(mpv, "user-agent", userAgentValue)
        }
        if !headerFields.isEmpty {
            setMpvStringArrayOption(mpv, name: "http-header-fields", values: headerFields)
        }

        // Warn level captures HTTP errors and failures without verbose info/per-frame log storms (matches Desktop/Android).
        mpv_request_log_messages(mpv, "warn")

        guard tlsVerificationEnabled, mpv_initialize(mpv) >= 0 else {
            mpv_terminate_destroy(mpv)
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: tlsVerificationEnabled ? .codecExhausted : .unavailable,
                localizedMessage: engine?.playbackMessage(tlsVerificationEnabled ? "apple_mpv_start_failed" : "apple_tls_start_failed"),
                httpStatusCode: nil,
                transportErrorMessage: tlsVerificationEnabled ? nil : engine?.playbackMessage("apple_tls_start_failed"),
                isBehindLiveWindow: false,
                isUnrecognizedFormat: false,
                isAudioDecoderError: false,
                isDecoderFailure: tlsVerificationEnabled,
                isCodecResourceExhausted: tlsVerificationEnabled,
                retryAfterHeader: nil
            )
            return
        }

        let coordinator = AppleMpvLifecycleCoordinator(labelSuffix: "slot.\(slotId).gen.\(expectedGeneration)")
        let lifecycleGeneration = coordinator.attach(
            resources: AppleMpvLifecycleCoordinator.AttachedResources(
                handle: mpv,
                wakeupHandle: { handle in mpv_wakeup(handle) },
                destroyHandle: { handle in
                    mpv_terminate_destroy(handle)
                    if let keptRenderViewBox {
                        DispatchQueue.main.async {
                            _ = keptRenderViewBox.value
                        }
                    }
                }
            ),
            openGeneration: expectedGeneration
        )

        stateLock.lock()
        guard openGeneration == expectedGeneration else {
            stateLock.unlock()
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            coordinator.teardown(waitForCompletion: true)
            return
        }
        let displaced = mpvLifecycle
        mpvLifecycle = coordinator
        mpvStructuralKey = structuralKey
        backend = .mpv
        activeProxyRouteId = createdRouteId
        // H31: Keep currentVolume set by openResolvedStream (focused audio slot = 1.0, others = 0.0).
        stateLock.unlock()

        if let displaced {
            displaced.teardown(waitForCompletion: false)
        }

        engine?.updateSlotEngineBackend(slotId: slotId, backendName: "libmpv")
        let aspectApplied = coordinator.withActiveHandle { handle -> Bool in
            applyMpvAspect(handle, aspectMode: aspectSnapshot)
            applyMpvPgsHdrBrightness(handle, percent: Int(config.engineConfig.clampedPgsHdrBrightnessPercent))
            if let pic = engine?.currentPictureAdjustmentsSnapshot() {
                applyMpvPictureAdjustments(handle, adjustments: pic)
            }
            if bgAudioOnlySnapshot {
                _ = mpv_set_property_string(handle, "vid", "no")
            }
            if speedSnapshot != 1.0 {
                var speedVal = Double(speedSnapshot)
                _ = mpv_set_property(handle, "speed", MPV_FORMAT_DOUBLE, &speedVal)
            }
            return true
        } ?? false
        if aspectApplied {
            stateLock.lock()
            if mpvLifecycle === coordinator {
                lastAppliedMpvAspectMode = aspectSnapshot
            }
            stateLock.unlock()
        }
        applyEffectiveVolume()
        setLoudnessMode(mode: loudnessSnapshot)
        applyCaptionOptions()
        // M233: Apply active global or per-channel A/V sync offset on every fresh mpv_create.
        if audioDelaySnapshot != 0 {
            setAudioDelayMs(delayMs: audioDelaySnapshot)
        }
        if initialSubOffsetMs != 0 {
            setSubtitleDelayMs(initialSubOffsetMs)
        }
        applyLatestPlayIntent(to: coordinator, fallback: config)
        startMpvEventLoop(
            coordinator: coordinator,
            lifecycleGeneration: lifecycleGeneration
        )
        let status = coordinator.withActiveHandle { handle in
            mpvCommand(handle, args: ["loadfile", loadUrl.absoluteString, "replace"], replyUserdata: expectedGeneration)
        } ?? -1
        if status < 0 {
            handleLoadStatus(status, generation: expectedGeneration, coordinator: coordinator)
            return
        }
        updateNowPlayingInfo(isPlaying: latestPlayWhenReady(fallback: config))
    }

    private func teardownPreservedMpvIfCurrent(expectedGeneration: UInt64) {
        stateLock.lock()
        guard openGeneration == expectedGeneration, let lifecycle = mpvLifecycle else {
            stateLock.unlock()
            return
        }
        mpvLifecycle = nil
        mpvStructuralKey = nil
        lastAppliedMpvAspectMode = nil
        stateLock.unlock()
        lifecycle.teardown(waitForCompletion: true)
    }

    func applyMpvPgsHdrBrightness(_ mpv: OpaquePointer, percent: Int) {
        let clamped = max(30, min(100, percent))
        // Preserve the user's configured caption text color (defaults to reference white)
        // instead of clobbering sub-color; sub-hdr-peak handles HDR subtitle brightness.
        let subColor = engine?.captionOptions["sub-color"] ?? "#FFFFFFFF"
        _ = mpv_set_property_string(mpv, "sub-color", subColor)
        // Apply libplacebo HDR subtitle peak nits (203 nits = 100% SDR reference white in HDR)
        // when supported by the linked libmpv build, affecting PGS/VobSub bitmap overlays too.
        let peakNits = clamped >= 100 ? "auto" : "\(max(60, Int((Double(clamped) * 2.03).rounded())))"
        _ = mpv_set_property_string(mpv, "sub-hdr-peak", peakNits)
    }

    func applyMpvPictureAdjustments(_ mpv: OpaquePointer, adjustments: PictureAdjustments) {
        let norm = adjustments.normalized()
        var contrast = Int64(norm.contrast)
        var brightness = Int64(norm.brightness)
        var saturation = Int64(norm.saturation)
        var gamma = Int64(norm.gamma)
        var hue = Int64(norm.hue)
        var sharpen = Double(norm.sharpen)
        _ = mpv_set_property(mpv, "contrast", MPV_FORMAT_INT64, &contrast)
        _ = mpv_set_property(mpv, "brightness", MPV_FORMAT_INT64, &brightness)
        _ = mpv_set_property(mpv, "saturation", MPV_FORMAT_INT64, &saturation)
        _ = mpv_set_property(mpv, "gamma", MPV_FORMAT_INT64, &gamma)
        _ = mpv_set_property(mpv, "hue", MPV_FORMAT_INT64, &hue)
        _ = mpv_set_property(mpv, "sharpen", MPV_FORMAT_DOUBLE, &sharpen)
    }

    func setPictureAdjustments(_ adjustments: PictureAdjustments) {
        stateLock.lock()
        let isMpvBackend = (backend == .mpv)
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        #if canImport(Libmpv) || canImport(MPVKit)
        if isMpvBackend {
            updateMpv(lifecycle) { mpv in
                self.applyMpvPictureAdjustments(mpv, adjustments: adjustments)
            }
        } else if !adjustments.isDefault && !isPictureInPictureActive() && currentAvPlayerRef()?.isExternalPlaybackActive != true {
            handoffToMpvForAudioProcessing()
        }
        #endif
    }
    #endif

    #if canImport(Libmpv) || canImport(MPVKit)
    private static let mpvLogger = Logger(subsystem: "com.dialbird.app", category: "ApplePlaybackEngine")

    @discardableResult
    private func setMpvOption(_ mpv: OpaquePointer, _ key: String, _ value: String) -> Int32 {
        let rc = mpv_set_option_string(mpv, key, value)
        if rc < 0 {
            let errMsg = String(cString: mpv_error_string(rc))
            Self.mpvLogger.error("mpv_set_option_string(\(key, privacy: .public)) failed (\(rc)): \(errMsg, privacy: .public)")
        }
        return rc
    }

    private func setMpvStringArrayOption(_ mpv: OpaquePointer, name: String, values: [String]) {
        var cStrings: [UnsafeMutablePointer<CChar>?] = values.map { strdup($0) }
        defer {
            for ptr in cStrings where ptr != nil {
                free(ptr)
            }
        }
        var nodes = cStrings.map { ptr -> mpv_node in
            var n = mpv_node()
            n.format = MPV_FORMAT_STRING
            n.u.string = ptr
            return n
        }
        nodes.withUnsafeMutableBufferPointer { buf in
            var nodeList = mpv_node_list(
                num: Int32(buf.count),
                values: buf.baseAddress,
                keys: nil
            )
            withUnsafeMutablePointer(to: &nodeList) { listPtr in
                var rootNode = mpv_node()
                rootNode.format = MPV_FORMAT_NODE_ARRAY
                rootNode.u.list = listPtr
                let rc = mpv_set_option(mpv, name, MPV_FORMAT_NODE, &rootNode)
                if rc < 0 {
                    let errMsg = String(cString: mpv_error_string(rc))
                    Self.mpvLogger.error("mpv_set_option(\(name, privacy: .public)) failed (\(rc)): \(errMsg, privacy: .public)")
                }
            }
        }
    }

    func applyMpvAspect(_ mpv: OpaquePointer, aspectMode: VideoAspectMode) {
        switch aspectMode {
        case .fit:
            mpv_set_property_string(mpv, "panscan", "0.0")
            mpv_set_property_string(mpv, "video-aspect-override", "-1")
        case .fill:
            mpv_set_property_string(mpv, "panscan", "1.0")
            mpv_set_property_string(mpv, "video-aspect-override", "-1")
        case .ratio169:
            mpv_set_property_string(mpv, "panscan", "0.0")
            mpv_set_property_string(mpv, "video-aspect-override", "16:9")
        case .ratio43:
            mpv_set_property_string(mpv, "panscan", "0.0")
            mpv_set_property_string(mpv, "video-aspect-override", "4:3")
        default:
            break
        }
    }

    @discardableResult
    private func setMpvStringArrayProperty(_ mpv: OpaquePointer, name: String, values: [String]) -> Bool {
        if values.isEmpty {
            var nodeList = mpv_node_list(num: 0, values: nil, keys: nil)
            return withUnsafeMutablePointer(to: &nodeList) { listPtr in
                var rootNode = mpv_node()
                rootNode.format = MPV_FORMAT_NODE_ARRAY
                rootNode.u.list = listPtr
                let rc = mpv_set_property(mpv, name, MPV_FORMAT_NODE, &rootNode)
                if rc < 0 {
                    let errMsg = String(cString: mpv_error_string(rc))
                    Self.mpvLogger.error("mpv_set_property(\(name, privacy: .public)) failed (\(rc)): \(errMsg, privacy: .public)")
                }
                return rc >= 0
            }
        }
        let cStrings: [UnsafeMutablePointer<CChar>?] = values.map { strdup($0) }
        defer {
            for ptr in cStrings where ptr != nil {
                free(ptr)
            }
        }
        var nodes = cStrings.map { ptr -> mpv_node in
            var n = mpv_node()
            n.format = MPV_FORMAT_STRING
            n.u.string = ptr
            return n
        }
        return nodes.withUnsafeMutableBufferPointer { buf in
            var nodeList = mpv_node_list(
                num: Int32(buf.count),
                values: buf.baseAddress,
                keys: nil
            )
            return withUnsafeMutablePointer(to: &nodeList) { listPtr in
                var rootNode = mpv_node()
                rootNode.format = MPV_FORMAT_NODE_ARRAY
                rootNode.u.list = listPtr
                let rc = mpv_set_property(mpv, name, MPV_FORMAT_NODE, &rootNode)
                if rc < 0 {
                    let errMsg = String(cString: mpv_error_string(rc))
                    Self.mpvLogger.error("mpv_set_property(\(name, privacy: .public)) failed (\(rc)): \(errMsg, privacy: .public)")
                }
                return rc >= 0
            }
        }
    }

    private func handleLoadStatus(_ status: Int32, generation: UInt64, coordinator: AppleMpvLifecycleCoordinator) {
        let reply = coordinator.handleLoadCommandReply(replyGeneration: generation, status: status)
        guard reply.matched, status < 0 else { return }
        let message = String(cString: mpv_error_string(status))
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            guard let self, self.isCurrentGeneration(generation) else { return }
            self.engine?.emitSlotError(
                slotId: self.slotId,
                errorCode: .unavailable,
                localizedMessage: message,
                httpStatusCode: nil,
                transportErrorMessage: nil,
                isBehindLiveWindow: false,
                isUnrecognizedFormat: false,
                isAudioDecoderError: false,
                isDecoderFailure: false,
                isCodecResourceExhausted: false,
                retryAfterHeader: nil
            )
        }
    }

    @discardableResult
    func mpvCommand(_ mpv: OpaquePointer, args: [String], replyUserdata: UInt64 = 0) -> Int32 {
        var cStrings = args.map { strdup($0) }
        cStrings.append(nil)
        defer {
            for ptr in cStrings where ptr != nil {
                free(ptr)
            }
        }
        var constPtrs = cStrings.map { UnsafePointer($0) }
        return mpv_command_async(mpv, replyUserdata, &constPtrs)
    }

    private func startMpvEventLoop(
        coordinator: AppleMpvLifecycleCoordinator,
        lifecycleGeneration: UInt64
    ) {
        coordinator.withActiveHandle { mpv in
            mpv_observe_property(mpv, 1, "pause", MPV_FORMAT_FLAG)
            mpv_observe_property(mpv, 2, "paused-for-cache", MPV_FORMAT_FLAG)
            mpv_observe_property(mpv, 3, "width", MPV_FORMAT_INT64)
            mpv_observe_property(mpv, 4, "height", MPV_FORMAT_INT64)
            mpv_observe_property(mpv, 5, "seekable", MPV_FORMAT_FLAG)
            // Do NOT observe "sub-text" into SwiftUI cues while libmpv renders subtitles natively
            // into the Metal/Vulkan frame (prevents duplicated overlapping subtitles).
            mpv_observe_property(mpv, 7, "video-params/colormatrix", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 8, "video-params/primaries", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 9, "video-params/gamma", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 10, "video-codec", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 11, "audio-codec-name", MPV_FORMAT_STRING)
            mpv_observe_property(mpv, 12, "aid", MPV_FORMAT_INT64)
            mpv_observe_property(mpv, 13, "track-list/count", MPV_FORMAT_INT64)
            // A-BUG-1: Observe timing & demuxer cache properties asynchronously on the mpv event thread
            // so @MainActor readers never block on `mpv_get_property`.
            mpv_observe_property(mpv, 14, "time-pos", MPV_FORMAT_DOUBLE)
            mpv_observe_property(mpv, 15, "duration", MPV_FORMAT_DOUBLE)
            mpv_observe_property(mpv, 16, "demuxer-cache-time", MPV_FORMAT_DOUBLE)
            mpv_observe_property(mpv, 17, "demuxer-cache-duration", MPV_FORMAT_DOUBLE)
            mpv_observe_property(mpv, 18, "container-fps", MPV_FORMAT_DOUBLE)
            mpv_observe_property(mpv, 19, "video-params/aspect", MPV_FORMAT_DOUBLE)
        }

        coordinator.runEventLoop(generation: lifecycleGeneration) { [weak self, weak coordinator] mpv, shouldContinue in
            while shouldContinue() {
                guard let event = mpv_wait_event(mpv, 0.25) else { continue }
                if !shouldContinue() { break }
                guard let self, let coordinator else { break }
                let id = event.pointee.event_id
                switch id {
                case MPV_EVENT_NONE:
                    if let eventOpenGen = coordinator.acceptedOpenGenerationValue(),
                       self.isCurrentGeneration(eventOpenGen) {
                        self.refreshCachedMpvDiagnosticsIfDue(mpv, generation: eventOpenGen, minIntervalSec: 0.75)
                    }
                    continue
                case MPV_EVENT_COMMAND_REPLY:
                    let userdata = event.pointee.reply_userdata
                    guard userdata != 0 else { break }
                    if let seekSeq = Self.decodeMpvSeekSequence(fromReplyUserdata: userdata) {
                        if let eventOpenGen = coordinator.acceptedOpenGenerationValue(),
                           self.isCurrentGeneration(eventOpenGen) {
                            self.handleMpvSeekCommandReply(
                                generation: eventOpenGen,
                                sequence: seekSeq,
                                error: event.pointee.error
                            )
                        }
                    } else {
                        self.handleLoadStatus(event.pointee.error, generation: userdata, coordinator: coordinator)
                    }
                case MPV_EVENT_START_FILE:
                    if let startedGen = coordinator.handleStartFile(),
                       self.isCurrentGeneration(startedGen) {
                        self.recordTuneTimingStage(generation: startedGen, stage: .responseHeaders)
                    }
                case MPV_EVENT_SEEK:
                    if let gen = coordinator.acceptedOpenGenerationValue() {
                        self.beginSeek(generation: gen)
                    }
                case MPV_EVENT_LOG_MESSAGE:
                    guard let eventOpenGen = coordinator.acceptedOpenGenerationValue(),
                          self.isCurrentGeneration(eventOpenGen) else { break }
                    if let msgPtr = event.pointee.data?.assumingMemoryBound(to: mpv_event_log_message.self),
                       let textPtr = msgPtr.pointee.text {
                        let prefix = msgPtr.pointee.prefix.map { String(cString: $0).lowercased() } ?? ""
                        let isHttpRelevantPrefix = prefix.isEmpty
                            || prefix.contains("ffmpeg")
                            || prefix.contains("lavf")
                            || prefix.contains("http")
                            || prefix.contains("stream")
                            || prefix.contains("tcp")
                            || prefix.contains("tls")
                            || prefix.contains("demux")
                            || msgPtr.pointee.log_level.rawValue <= MPV_LOG_LEVEL_WARN.rawValue
                        if isHttpRelevantPrefix {
                            let line = String(cString: textPtr)
                            let parsed = Self.extractMpvHttpDiagnostics(from: line)
                            if parsed.status != nil || parsed.retryAfter != nil {
                                self.mpvStateLock.lock()
                                if let st = parsed.status { self.lastObservedHttpStatus = st }
                                if let ra = parsed.retryAfter { self.lastObservedRetryAfter = ra }
                                self.mpvStateLock.unlock()
                            }
                        }
                    }
                case MPV_EVENT_FILE_LOADED:
                    guard let eventOpenGen = coordinator.acceptedOpenGenerationValue(),
                          self.isCurrentGeneration(eventOpenGen) else { break }
                    self.recordTuneTimingStage(generation: eventOpenGen, stage: .firstPacket)
                    self.attachExternalSubtitlesToMpv(mpv, expectedOpenGeneration: eventOpenGen)
                case MPV_EVENT_PLAYBACK_RESTART:
                    guard shouldContinue(),
                          let eventOpenGen = coordinator.acceptedOpenGenerationValue(),
                          self.isCurrentGeneration(eventOpenGen) else { break }
                    self.recordTuneTimingStage(generation: eventOpenGen, stage: .firstKeyframe)
                    let paused = self.mpvGetFlag(mpv, "pause")
                    var restartedPosSec: Double = 0
                    let restartedPosMs: Int64? = (mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, &restartedPosSec) >= 0 && restartedPosSec.isFinite && restartedPosSec >= 0)
                        ? Int64(restartedPosSec * 1000.0)
                        : nil
                    self.confirmMpvSeekIfPending(generation: eventOpenGen, actualPosMs: restartedPosMs)
                    self.mpvStateLock.lock()
                    self.mpvPaused = paused
                    self.mpvLoadedGeneration = eventOpenGen
                    let buffering = self.mpvBuffering
                    self.mpvStateLock.unlock()
                self.observeBufferState(
                    generation: eventOpenGen, playing: !paused && !buffering,
                    buffering: buffering && !paused, playbackStarted: true
                )
                    self.engine?.updateSlotPlaybackStatus(
                        slotId: self.slotId,
                        status: buffering ? .buffering : .ready,
                        isPlaying: !paused && !buffering,
                        isBuffering: buffering,
                        isConnecting: false
                    )
                self.sampleMpvFirstOutput(mpv, generation: eventOpenGen)
                    self.refreshMpvTracks(mpv, expectedGeneration: eventOpenGen)
                    self.refreshMpvFormatTelemetry(mpv, bumpRevision: true)
                    self.refreshCachedMpvDiagnosticsIfDue(mpv, generation: eventOpenGen, minIntervalSec: 0)
                    self.updateNowPlayingInfo(isPlaying: !paused)
                case MPV_EVENT_END_FILE:
                    guard let eventOpenGen = coordinator.acceptedOpenGenerationValue(),
                          self.isCurrentGeneration(eventOpenGen) else { break }
                    if let endPtr = event.pointee.data?.assumingMemoryBound(to: mpv_event_end_file.self) {
                        let endInfo = endPtr.pointee
                        if endInfo.reason == MPV_END_FILE_REASON_ERROR {
                            var mpvResumeMs: Int64? = nil
                            var sec: Double = 0
                            if mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, &sec) >= 0,
                               sec.isFinite && sec > 0 {
                                mpvResumeMs = Int64(sec * 1000.0)
                            }
                            let errCode = endInfo.error != 0 ? endInfo.error : event.pointee.error
                            let msg = errCode < 0 ? String(cString: mpv_error_string(errCode)) : self.engine?.playbackMessage("apple_playback_failed")
                            self.mpvStateLock.lock()
                            let httpStatus = self.lastObservedHttpStatus
                            let retryAfter = self.lastObservedRetryAfter
                            self.mpvStateLock.unlock()

                            // Dispatch off eventLoopQueue so KMP listeners calling stop()/openResolvedStream()
                            // never re-enter or deadlock on eventLoopQueue teardown.
                            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                                guard let self, self.isCurrentGeneration(eventOpenGen) else { return }
                                if self.attemptSmbHttpFallbackIfEligible(
                                    resumePositionMs: mpvResumeMs,
                                    expectedGeneration: eventOpenGen
                                ) {
                                    return
                                }
                                self.stateLock.lock()
                                let isNonLive = (self.currentConfig?.isLive == false)
                                self.stateLock.unlock()
                                self.engine?.recordSlotHttpError(slotId: self.slotId, statusCode: httpStatus)
                                self.engine?.emitSlotError(
                                    slotId: self.slotId,
                                    errorCode: .unavailable,
                                    localizedMessage: msg,
                                    httpStatusCode: httpStatus.map { KotlinInt(value: $0) },
                                    // H20: Generic END_FILE errors are not transport blocks; allow core retry/failover.
                                    transportErrorMessage: nil,
                                    isBehindLiveWindow: false,
                                    isUnrecognizedFormat: errCode == Int32(MPV_ERROR_UNKNOWN_FORMAT.rawValue)
                                        && httpStatus == nil && isNonLive,
                                    isAudioDecoderError: false,
                                    isDecoderFailure: false,
                                    isCodecResourceExhausted: false,
                                    retryAfterHeader: retryAfter
                                )
                            }
                        } else if endInfo.reason == MPV_END_FILE_REASON_EOF {
                            self.markMpvEnded(generation: eventOpenGen)
                            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                                guard let self, self.isCurrentGeneration(eventOpenGen) else { return }
                                self.engine?.notifyStreamEnded(slotId: self.slotId)
                            }
                        }
                    }
                case MPV_EVENT_PROPERTY_CHANGE:
                    guard shouldContinue(),
                          let eventOpenGen = coordinator.acceptedOpenGenerationValue(),
                          self.isCurrentGeneration(eventOpenGen) else { break }
                    self.handleMpvPropertyEvent(mpv, event: event, generation: eventOpenGen)
                case MPV_EVENT_SHUTDOWN:
                    return
                default:
                    break
                }
            }
        }
    }

    private func attachExternalSubtitlesToMpv(_ mpv: OpaquePointer, expectedOpenGeneration: UInt64) {
        stateLock.lock()
        guard openGeneration == expectedOpenGeneration else {
            stateLock.unlock()
            return
        }
        let subs = currentConfig?.activeSubtitles ?? []
        let mainUrl = URL(string: activeSmbFallbackUrl ?? currentUrl)
        let headersSnapshot = currentHeaders
        let allowLanSnapshot = currentAllowPrivateLan
        stateLock.unlock()
        guard !subs.isEmpty else { return }

        var newRouteIds: [String] = []
        var newAttachedByUrl: [String: ExternalSubtitleConfig] = [:]
        for sub in subs where !sub.url.isEmpty {
            guard let resolution = Self.resolveSidecarSubtitle(
                sub: sub,
                mainUrl: mainUrl,
                headers: headersSnapshot,
                allowPrivateLan: allowLanSnapshot
            ) else { continue }
            if let routeId = resolution.routeId {
                newRouteIds.append(routeId)
            }
            let effectiveSubUrlString = resolution.effectiveUrlString
            newAttachedByUrl[effectiveSubUrlString] = sub
            let mode = sub.isDefault ? "select" : "auto"
            let title = Self.mpvSidecarTitle(for: sub)
            mpvCommand(mpv, args: ["sub-add", effectiveSubUrlString, mode, title, sub.language])
        }

        if !newRouteIds.isEmpty || !newAttachedByUrl.isEmpty {
            stateLock.lock()
            if openGeneration == expectedOpenGeneration {
                activeSubtitleProxyRouteIds.append(contentsOf: newRouteIds)
                for (k, v) in newAttachedByUrl {
                    attachedSidecarsByEffectiveUrl[k] = v
                }
                stateLock.unlock()
            } else {
                stateLock.unlock()
                newRouteIds.forEach { AppleOriginBoundAuthProxy.shared.revokeRoute($0) }
            }
        }
    }

    private func handleMpvPropertyEvent(_ mpv: OpaquePointer, event: UnsafePointer<mpv_event>, generation: UInt64) {
        guard let prop = event.pointee.data?.assumingMemoryBound(to: mpv_event_property.self).pointee,
              let namePtr = prop.name else { return }
        let name = String(cString: namePtr)
        switch name {
        case "pause", "paused-for-cache", "seekable":
            handleMpvFlagProperty(
                name: name,
                hasFlagFormat: prop.format == MPV_FORMAT_FLAG,
                data: prop.data,
                generation: generation
            )
        case "width", "height", "container-fps", "video-params/aspect",
             "video-params/colormatrix", "video-params/primaries", "video-params/gamma", "video-codec":
            // Format metadata can arrive after dimensions. Publish one coherent sample
            // and let MoltenVK own layer negotiation for the entire swapchain lifetime.
            let tel = refreshMpvFormatTelemetry(mpv, bumpRevision: true)
            guard isCurrentGeneration(generation), tel.width > 0, tel.height > 0 else { return }
            let aspect = Float(mpvGetDouble(mpv, "video-params/aspect"))
            engine?.updateSlotVideoFormat(
                slotId: slotId,
                width: tel.width,
                height: tel.height,
                fps: Int32(tel.fps.rounded()),
                fpsFloat: tel.fps,
                displayAspectRatio: aspect.isFinite && aspect > 0 ? aspect : Float(tel.width) / Float(tel.height),
                hdrFormat: tel.hdrFormat
            )
            applyDisplayCriteriaAfrIfNeeded(
                fps: tel.fps, hdrFormat: tel.hdrFormat, width: tel.width, height: tel.height,
                expectedGeneration: generation
            )
        case "track-list/count":
            refreshMpvTracks(mpv, expectedGeneration: generation)
        case "audio-codec-name", "aid":
            _ = refreshMpvFormatTelemetry(mpv, bumpRevision: false)
            refreshCachedMpvDiagnosticsIfDue(mpv, generation: generation, minIntervalSec: 0)
        case "time-pos", "duration", "demuxer-cache-time", "demuxer-cache-duration":
            if prop.format == MPV_FORMAT_DOUBLE, let data = prop.data {
                let sec = data.assumingMemoryBound(to: Double.self).pointee
                if sec.isFinite && sec >= 0 {
                    rememberMpvTime(name, Int64(sec * 1000.0), generation: generation)
                }
            }
            if name == "time-pos" {
                sampleMpvFirstOutput(mpv, generation: generation)
                refreshCachedMpvDiagnosticsIfDue(mpv, generation: generation, minIntervalSec: 0.75)
            }
        default:
            break
        }
    }

    private func sampleMpvFirstOutput(_ mpv: OpaquePointer, generation: UInt64) {
        stateLock.lock()
        let pending = openGeneration == generation && firstMpvOutputGeneration != generation
        stateLock.unlock()
        guard pending else { return }
        guard let engine, let state = engine.slotState(slotId: slotId), !state.firstFrameRendered,
              state.isPlaying, !state.isBuffering, isCurrentGeneration(generation) else { return }
        mpvStateLock.lock()
        let started = mpvLoadedGeneration == generation
        mpvStateLock.unlock()
        guard started else { return }
        var pts: Double = 0
        let hasVideo = mpv_get_property(mpv, "video-pts", MPV_FORMAT_DOUBLE, &pts) >= 0 && pts.isFinite
        let audioOnly = !hasVideo && mpvGetString(mpv, "vid") == "no" && mpvGetInt64(mpv, "aid") > 0
        guard hasVideo || audioOnly else { return }
        self.recordTuneTimingStage(generation: generation, stage: .firstRenderedFrame)
        engine.reportFirstOutput(slotId: slotId, generation: state.prepGen, streamUrl: state.currentStreamUrl)
        stateLock.lock()
        if openGeneration == generation { firstMpvOutputGeneration = generation }
        stateLock.unlock()
    }
    private func refreshCachedMpvDiagnosticsIfDue(_ mpv: OpaquePointer, generation: UInt64, minIntervalSec: TimeInterval) {
        let now = ProcessInfo.processInfo.systemUptime
        stateLock.lock()
        let elapsed = now - lastMpvDiagSampleUptime
        let matchesGen = (openGeneration == generation)
        if !matchesGen || (minIntervalSec > 0 && elapsed < minIntervalSec) {
            stateLock.unlock()
            return
        }
        lastMpvDiagSampleUptime = now
        stateLock.unlock()

        var diag = MpvCachedDiagnostics()
        diag.bufferAheadMs = Self.bufferMilliseconds(mpvGetDouble(mpv, "demuxer-cache-duration"))
        if let vc = mpvGetString(mpv, "video-codec"), !vc.isEmpty {
            diag.videoCodec = vc
        }
        if let ac = mpvGetString(mpv, "audio-codec-name"), !ac.isEmpty {
            diag.audioMime = ac
        }
        let ch = mpvGetInt64(mpv, "audio-params/channel-count")
        if ch > 0 { diag.audioChannels = Int32(ch) }
        let sr = mpvGetInt64(mpv, "audio-params/samplerate")
        if sr > 0 { diag.audioSampleRate = Int32(sr) }
        let vb = mpvGetDouble(mpv, "video-bitrate")
        if vb > 0 { diag.videoBitrateKbps = Int32(vb / 1000.0) }
        let drops = mpvGetInt64(mpv, "frame-drop-count")
        if drops >= 0 { diag.droppedFrames = Int32(drops) }

        var liveBehindMs: Int64? = nil
        var seekableEndSec: Double? = nil
        var seekableRangeSec: (start: Double, end: Double)? = nil
        if let cacheJson = mpvGetString(mpv, "demuxer-cache-state") {
            var posSec: Double = 0
            let hasPos = mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, &posSec) >= 0 && posSec.isFinite
            if let range = Self.parseMpvSeekableRangeSeconds(
                fromCacheStateJson: cacheJson,
                currentTimeSec: hasPos ? posSec : nil
            ) {
                seekableRangeSec = range
                seekableEndSec = range.end
                if hasPos {
                    liveBehindMs = max(0, Int64((range.end - posSec) * 1000.0))
                }
            } else if let seekableEnd = Self.parseMpvSeekableEndSeconds(fromCacheStateJson: cacheJson) {
                seekableEndSec = seekableEnd
                if hasPos {
                    liveBehindMs = max(0, Int64((seekableEnd - posSec) * 1000.0))
                }
            }
        }
        updateCachedMpvDiagnostics(
            diag,
            liveBehindMs: liveBehindMs,
            seekableEndSec: seekableEndSec,
            seekableRangeSec: seekableRangeSec,
            generation: generation
        )
    }

    /// mpv reports an observed property it cannot read yet without a value. That is not the same as `false`.
    func handleMpvFlagProperty(
        name: String,
        hasFlagFormat: Bool,
        data: UnsafeMutableRawPointer?,
        generation: UInt64
    ) {
        guard hasFlagFormat, let data else { return }
        let value = data.assumingMemoryBound(to: Int32.self).pointee != 0
        switch name {
        case "pause":
            let paused = value
            mpvStateLock.lock()
            mpvPaused = paused
            let buffering = mpvBuffering
            let loaded = mpvLoadedGeneration == generation
            mpvStateLock.unlock()
            observeBufferState(generation: generation, playing: !paused && !buffering, buffering: buffering && !paused)
            engine?.updateSlotPlayWhenReady(
                slotId: slotId,
                playWhenReady: !paused,
                isPlaying: !paused && !buffering && loaded
            )
            updateNowPlayingInfo(isPlaying: !paused)
        case "paused-for-cache":
            let buffering = value
            mpvStateLock.lock()
            mpvBuffering = buffering
            let paused = mpvPaused
            let started = mpvLoadedGeneration == generation
            mpvStateLock.unlock()
            guard started else { return }
            observeBufferState(generation: generation, playing: !paused && !buffering, buffering: buffering && !paused)
            engine?.updateSlotPlaybackStatus(
                slotId: slotId,
                status: buffering ? .buffering : .ready,
                isPlaying: !buffering && !paused,
                isBuffering: buffering,
                isConnecting: false
            )
        case "seekable":
            engine?.updateSlotSeekable(slotId: slotId, isSeekable: value)
        default:
            break
        }
    }

    @discardableResult
    private func refreshMpvFormatTelemetry(_ mpv: OpaquePointer, bumpRevision: Bool) -> AppleFormatBadgeTelemetry {
        var w: Int64 = 0
        var h: Int64 = 0
        mpv_get_property(mpv, "width", MPV_FORMAT_INT64, &w)
        mpv_get_property(mpv, "height", MPV_FORMAT_INT64, &h)
        let estFps = mpvGetDouble(mpv, "estimated-vf-fps")
        let containerFps = mpvGetDouble(mpv, "container-fps")
        let rawFps = [containerFps, estFps].first { $0.isFinite && $0 > 0 && $0 < 1000 } ?? 0
        let colormatrix = mpvGetString(mpv, "video-params/colormatrix") ?? ""
        let primaries = mpvGetString(mpv, "video-params/primaries") ?? ""
        let gamma = mpvGetString(mpv, "video-params/gamma") ?? ""
        let videoCodec = mpvGetString(mpv, "video-codec") ?? ""
        let videoFormat = mpvGetString(mpv, "video-format") ?? ""
        let maxCll = mpvGetString(mpv, "video-params/max-cll") ?? ""
        let hasDynamicPeak = ["r", "g", "b"].contains { mpvGetDouble(mpv, "video-params/scene-max-\($0)") > 0 }
        let audioCodec = mpvGetString(mpv, "audio-codec-name") ?? ""
        let audioCodecDesc = mpvGetString(mpv, "audio-codec") ?? audioCodec
        let audioChannels = Int32(max(0, mpvGetInt64(mpv, "audio-params/channel-count")))
        let audioSampleRate = Int32(max(0, mpvGetInt64(mpv, "audio-params/samplerate")))
        let mediaTitle = mpvGetString(mpv, "media-title") ?? ""
        let aspectVal = Float(mpvGetDouble(mpv, "video-params/aspect"))

        var selectedAudioTitle = ""
        var trackCount: Int64 = 0
        if mpv_get_property(mpv, "track-list/count", MPV_FORMAT_INT64, &trackCount) >= 0 {
            for idx in 0..<Int(trackCount) {
                let typeStr = mpvGetString(mpv, "track-list/\(idx)/type") ?? ""
                if typeStr == "audio" && mpvGetFlag(mpv, "track-list/\(idx)/selected") {
                    selectedAudioTitle = mpvGetString(mpv, "track-list/\(idx)/title") ?? ""
                    break
                }
            }
        }

        // A requested mapping is not evidence of a completed DV bitstream conversion.
        let tel = AppleStreamFormatClassifier.classify(
            colormatrix: colormatrix,
            primaries: primaries,
            gamma: gamma,
            videoCodec: videoCodec,
            videoFormat: videoFormat,
            dynamicHdr10Plus: hasDynamicPeak ? "HDR10+" : "",
            maxCllHint: maxCll,
            audioCodec: audioCodec,
            audioCodecDesc: audioCodecDesc,
            audioTrackTitle: selectedAudioTitle,
            audioChannels: audioChannels,
            audioSampleRateHz: audioSampleRate,
            mediaTitle: mediaTitle,
            aspectRatio: aspectVal > 0 ? aspectVal : ((w > 0 && h > 0) ? Float(Double(w) / Double(h)) : 0),
            width: Int32(clamping: max(0, w)),
            height: Int32(clamping: max(0, h)),
            fps: Float(rawFps)
        )
        engine?.updateFormatTelemetry(slotId: slotId, tel, bumpRevision: bumpRevision && w > 0 && h > 0)
        return tel
    }

    func refreshMpvTracks(_ mpv: OpaquePointer, expectedGeneration: UInt64? = nil) {
        var count: Int64 = 0
        guard mpv_get_property(mpv, "track-list/count", MPV_FORMAT_INT64, &count) >= 0 else { return }
        var audioOpts: [MediaTrackOption] = []
        var subOpts: [MediaTrackOption] = []
        var externalFilenamesByTrackId: [String: String] = [:]
        for idx in 0..<Int(count) {
            let typeStr = mpvGetString(mpv, "track-list/\(idx)/type") ?? ""
            let idVal = mpvGetInt64(mpv, "track-list/\(idx)/id")
            let lang = mpvGetString(mpv, "track-list/\(idx)/lang") ?? ""
            let title = mpvGetString(mpv, "track-list/\(idx)/title") ?? ""
            let codec = mpvGetString(mpv, "track-list/\(idx)/codec") ?? ""
            let selected = mpvGetFlag(mpv, "track-list/\(idx)/selected")
            let isDefault = mpvGetFlag(mpv, "track-list/\(idx)/default")
            let isForced = mpvGetFlag(mpv, "track-list/\(idx)/forced")
            let isHearingImpaired = mpvGetFlag(mpv, "track-list/\(idx)/hearing-impaired")
            let channels = Self.mpvAudioChannelCount(mpvGetInt64(mpv, "track-list/\(idx)/demux-channel-count"))
            let label = !title.isEmpty ? title : (!lang.isEmpty ? lang.uppercased() : "Track \(idVal)")
            if typeStr == "audio" {
                audioOpts.append(
                    AppleModelBuilders.shared.makeMediaTrackOption(
                        groupIndex: 0,
                        trackIndex: Int32(audioOpts.count),
                        label: label,
                        language: lang,
                        isSelected: selected,
                        trackType: 1,
                        rawLabel: title,
                        channelCount: channels,
                        mimeType: codec,
                        isDefault: isDefault,
                        trackId: "\(idVal)",
                        isForced: isForced,
                        isHearingImpaired: isHearingImpaired
                    )
                )
            } else if typeStr == "sub" {
                subOpts.append(
                    AppleModelBuilders.shared.makeMediaTrackOption(
                        groupIndex: 1,
                        trackIndex: Int32(subOpts.count),
                        label: label,
                        language: lang,
                        isSelected: selected,
                        trackType: 3,
                        rawLabel: title,
                        channelCount: 0,
                        mimeType: codec,
                        isDefault: isDefault,
                        trackId: "\(idVal)",
                        isForced: isForced,
                        isHearingImpaired: isHearingImpaired
                    )
                )
            } else {
                continue
            }
            let external = mpvGetFlag(mpv, "track-list/\(idx)/external")
            if external && typeStr == "sub",
               let extFilename = mpvGetString(mpv, "track-list/\(idx)/external-filename"),
               !extFilename.isEmpty {
                externalFilenamesByTrackId["\(idVal)"] = extFilename
            }
            var ffIndex: Int64 = -1
            _ = mpv_get_property(mpv, "track-list/\(idx)/ff-index", MPV_FORMAT_INT64, &ffIndex)
            let index = Int32(exactly: ffIndex) ?? -1
            if typeStr == "audio", let track = audioOpts.popLast() {
                audioOpts.append(AppleModelBuilders.shared.withTrackIdentity(track: track, external: external, index: index))
            } else if let track = subOpts.popLast() {
                subOpts.append(AppleModelBuilders.shared.withTrackIdentity(track: track, external: external, index: index))
            }
        }
        stateLock.lock()
        let sidecars = currentConfig?.activeSubtitles ?? []
        let attachedByUrl = attachedSidecarsByEffectiveUrl
        stateLock.unlock()
        let tagged = Self.attachSidecarRoles(
            tracks: subOpts,
            sidecars: sidecars,
            attachedByExternalFilename: attachedByUrl,
            externalFilenamesByTrackId: externalFilenamesByTrackId
        )
        if let expectedGeneration, !isCurrentGeneration(expectedGeneration) { return }

        // U04: Resolve audio, subtitle, and paused handoff INDEPENDENTLY so early audio tracks
        // never drop late-arriving external/embedded subtitles, and stale wasPaused never overwrites
        // newer user play()/pause() or track selections performed while MPV was loading.
        var resolutionPlan: PendingMpvTrackHandoff.ResolutionPlan? = nil
        var handoffGeneration: UInt64 = 0
        if !audioOpts.isEmpty || !tagged.isEmpty {
            stateLock.lock()
            let curGen = expectedGeneration ?? openGeneration
            if var pending = pendingTrackHandoff, pending.generation == curGen, openGeneration == curGen {
                let plan = pending.resolveAvailableTracks(audioTracks: audioOpts, subtitleTracks: tagged)
                handoffGeneration = pending.generation
                pendingTrackHandoff = pending.isFullyResolved ? nil : pending
                if plan.didResolveAny {
                    resolutionPlan = plan
                }
            }
            stateLock.unlock()
        }
        if let plan = resolutionPlan {
            var reselectNeeded = false
            if let matchedAudioId = plan.matchedAudioTrackId {
                if mpv_set_property_string(mpv, "aid", matchedAudioId) >= 0 {
                    stateLock.lock()
                    if openGeneration == handoffGeneration { selectedAudioOverride = matchedAudioId }
                    stateLock.unlock()
                    reselectNeeded = true
                }
            }
            if let matchedSubId = plan.matchedSubtitleTrackId {
                if mpv_set_property_string(mpv, "sid", matchedSubId) >= 0 {
                    stateLock.lock()
                    if openGeneration == handoffGeneration { selectedSubtitleOverride = matchedSubId }
                    stateLock.unlock()
                    reselectNeeded = true
                }
            }
            if plan.shouldApplyPaused {
                stateLock.lock()
                let stillWantsPaused = (openGeneration == handoffGeneration) && (currentConfig?.playWhenReady == false)
                stateLock.unlock()
                if stillWantsPaused {
                    var pauseFlag: Int32 = 1
                    _ = mpv_set_property(mpv, "pause", MPV_FORMAT_FLAG, &pauseFlag)
                    mpvStateLock.lock()
                    mpvPaused = true
                    mpvStateLock.unlock()
                }
            }
            if reselectNeeded {
                refreshMpvTracks(mpv, expectedGeneration: expectedGeneration)
                return
            }
        }

        engine?.updateSlotTracks(slotId: slotId, audioTracks: audioOpts, subtitleTracks: tagged)
    }

    func mpvGetString(_ mpv: OpaquePointer, _ key: String) -> String? {
        guard let cStr = mpv_get_property_string(mpv, key) else { return nil }
        defer { mpv_free(cStr) }
        return String(cString: cStr)
    }

    func mpvGetInt64(_ mpv: OpaquePointer, _ key: String) -> Int64 {
        var val: Int64 = 0
        mpv_get_property(mpv, key, MPV_FORMAT_INT64, &val)
        return val
    }

    func mpvGetDouble(_ mpv: OpaquePointer, _ key: String) -> Double {
        var val: Double = 0
        mpv_get_property(mpv, key, MPV_FORMAT_DOUBLE, &val)
        return val
    }

    func mpvGetFlag(_ mpv: OpaquePointer, _ key: String) -> Bool {
        var val: Int32 = 0
        mpv_get_property(mpv, key, MPV_FORMAT_FLAG, &val)
        return val != 0
    }
    #endif

    struct ResolvedSidecarSubtitle {
        let effectiveUrlString: String
        let routeId: String?
    }

    /// M001: Preserve `sub.label` verbatim for `sub-add` title so `MpvTrackList` lookup never
    /// mismatches an empty label against `sub.language`.
    static func mpvSidecarTitle(for sub: ExternalSubtitleConfig) -> String {
        sub.label
    }

    /// M011 / H06 / M046: Admits sandbox-verified `file://` sidecars alongside local media or
    /// validates & proxies external network subtitle URLs.
    static func resolveSidecarSubtitle(
        sub: ExternalSubtitleConfig,
        mainUrl: URL?,
        headers: [String: String],
        allowPrivateLan: Bool,
        dohEnabled: Bool = IptvHttpClient.Companion.shared.isDohEnabled(),
        registerProxyRoute: (URL, [String: String], Bool) -> AppleOriginBoundAuthProxy.RegisteredRoute? = { url, hdrs, allowLan in
            AppleOriginBoundAuthProxy.shared.registerRoute(targetUrl: url, headers: hdrs, allowPrivateLan: allowLan)
        }
    ) -> ResolvedSidecarSubtitle? {
        guard !sub.url.isEmpty, let subUrl = URL(string: sub.url) else { return nil }
        if subUrl.isFileURL {
            guard let mainUrl,
                  AppleStreamSecurity.isAllowedLocalMediaFileURL(mainUrl),
                  AppleStreamSecurity.isAllowedLocalMediaFileURL(subUrl) else {
                return nil
            }
            return ResolvedSidecarSubtitle(effectiveUrlString: subUrl.absoluteString, routeId: nil)
        }
        guard AppleStreamSecurity.isAllowedNetworkMediaURLString(sub.url) else { return nil }
        if AppleOriginBoundAuthProxy.shouldProxyForMpv(
            url: subUrl, headers: headers, allowPrivateLan: allowPrivateLan, dohEnabled: dohEnabled
        ) {
            let scopedHeaders = AppleStreamSecurity.subtitleHeaders(headers, main: mainUrl, subtitle: subUrl)
            guard let registered = registerProxyRoute(subUrl, scopedHeaders, allowPrivateLan) else {
                return nil
            }
            return ResolvedSidecarSubtitle(effectiveUrlString: registered.proxyUrl.absoluteString, routeId: registered.routeId)
        }
        return ResolvedSidecarSubtitle(effectiveUrlString: subUrl.absoluteString, routeId: nil)
    }

    /// M001: Applies `MpvTrackList.attachSidecarRoles` first, then resolves empty-label or duplicate-label
    /// external sidecars via mpv's `external-filename` or unique empty-label language match.
    static func attachSidecarRoles(
        tracks: [MediaTrackOption],
        sidecars: [ExternalSubtitleConfig],
        attachedByExternalFilename: [String: ExternalSubtitleConfig] = [:],
        externalFilenamesByTrackId: [String: String] = [:]
    ) -> [MediaTrackOption] {
        let tagged = AppleModelBuilders.shared.withSidecarRoles(tracks: tracks, sidecars: sidecars)
        guard !sidecars.isEmpty else { return tagged }
        return tagged.map { track in
            guard track.isExternal, track.externalStreamId == nil else { return track }
            let matchedByFilename = externalFilenamesByTrackId[track.trackId].flatMap { attachedByExternalFilename[$0] }
            let matchedEmptyLabel: ExternalSubtitleConfig?
            if matchedByFilename == nil,
               track.rawLabel.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                let emptyLabelSidecars = sidecars.filter {
                    $0.label.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                }
                let lang = track.language.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
                let langMatches = lang.isEmpty
                    ? emptyLabelSidecars
                    : emptyLabelSidecars.filter {
                        $0.language.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() == lang
                    }
                matchedEmptyLabel = langMatches.count == 1 ? langMatches.first : nil
            } else {
                matchedEmptyLabel = nil
            }
            guard let sidecar = matchedByFilename ?? matchedEmptyLabel else { return track }
            return track.doCopy(
                groupIndex: track.groupIndex,
                trackIndex: track.trackIndex,
                label: track.label,
                language: track.language,
                isSelected: track.isSelected,
                trackType: track.trackType,
                rawLabel: track.rawLabel,
                channelCount: track.channelCount,
                mimeType: track.mimeType,
                isDefault: track.isDefault,
                trackId: track.trackId,
                isForced: track.isForced || sidecar.isForced,
                isHearingImpaired: track.isHearingImpaired || sidecar.isHearingImpaired,
                isExternal: track.isExternal,
                streamIndex: track.streamIndex,
                externalStreamId: sidecar.streamId ?? track.externalStreamId
            )
        }
    }

    private static let httpStatusRegexes: [NSRegularExpression] = [
        try? NSRegularExpression(
            pattern: #"(?:HTTP\s+error|Server\s+returned|status(?:\s+code)?[:=\s]+)\s*(\d{3})\b"#,
            options: [.caseInsensitive]
        ),
        try? NSRegularExpression(
            pattern: #"\bHTTP/\d(?:\.\d)?\s+(\d{3})\b"#,
            options: [.caseInsensitive]
        )
    ].compactMap { $0 }

    private static let retryAfterRegex = try? NSRegularExpression(
        pattern: #"(?i)retry-after\s*:\s*([^\r\n]+)"#
    )

    static func extractMpvHttpDiagnostics(from line: String) -> (status: Int32?, retryAfter: String?) {
        var foundStatus: Int32?
        var foundRetryAfter: String?
        let fullRange = NSRange(line.startIndex..., in: line)

        for regex in httpStatusRegexes {
            if let match = regex.firstMatch(in: line, range: fullRange),
               let range = Range(match.range(at: 1), in: line),
               let code = Int32(line[range]),
               code >= 400 && code <= 599 {
                foundStatus = code
                break
            }
        }

        if let raRegex = retryAfterRegex,
           let match = raRegex.firstMatch(in: line, range: fullRange),
           let range = Range(match.range(at: 1), in: line) {
            let trimmed = line[range].trimmingCharacters(in: .whitespacesAndNewlines)
            if !trimmed.isEmpty {
                foundRetryAfter = trimmed
            }
        }

        return (foundStatus, foundRetryAfter)
    }
}
