import Foundation
import os
import DialbirdCore
#if canImport(Libmpv)
import Libmpv
#elseif canImport(MPVKit)
import MPVKit
#endif

/// Serialized per-holder lifecycle coordinator ensuring in-flight `mpv_set_property`/`mpv_command`/render
/// accesses and the `mpv_wait_event` loop fully drain BEFORE `mpv_render_context_free` and `mpv_terminate_destroy`.
final class AppleMpvLifecycleCoordinator: @unchecked Sendable {
    enum State: Equatable {
        case idle
        case active
        case tearingDown
    }

    struct AttachedResources {
        let handle: OpaquePointer
        let renderContext: OpaquePointer?
        let wakeupHandle: (OpaquePointer) -> Void
        let freeRenderContext: ((OpaquePointer) -> Void)?
        let destroyHandle: (OpaquePointer) -> Void
    }

    private let condition = NSCondition()
    private let teardownQueue: DispatchQueue
    private let teardownQueueKey = DispatchSpecificKey<UInt8>()
    private let eventLoopQueue: DispatchQueue
    private let eventLoopQueueKey = DispatchSpecificKey<UInt8>()

    private var state: State = .idle
    private var generation: UInt64 = 0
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
    func attach(resources: AttachedResources) -> UInt64 {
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
                if let ctx = displaced.renderContext, let freeCtx = displaced.freeRenderContext {
                    freeCtx(ctx)
                }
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
        currentResources = resources
        state = .active
        let gen = generation
        condition.unlock()
        return gen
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

    func withActiveRenderContext<T>(_ body: (OpaquePointer) -> T) -> T? {
        condition.lock()
        guard state == .active, let renderContext = currentResources?.renderContext else {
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
        return body(renderContext)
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

                if let ctx = resources.renderContext, let freeCtx = resources.freeRenderContext {
                    freeCtx(ctx)
                }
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

extension ApplePlayerSlotHandle {
    func refreshAudioOutputRoute(isHdmi: Bool) {
        #if canImport(Libmpv) || canImport(MPVKit)
        guard currentBackend() == .mpv else { return }
        let channels = isHdmi ? "7.1,5.1,stereo" : "auto-safe"
        currentMpvLifecycle()?.withActiveHandle { mpv in
            _ = mpv_set_property_string(mpv, "audio-channels", channels)
        }
        #else
        _ = isHdmi
        #endif
    }

    static func parseMpvSeekableEndSeconds(fromCacheStateJson json: String) -> Double? {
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
                localizedMessage: "Blocked unsupported stream URL scheme",
                httpStatusCode: nil,
                transportErrorMessage: "Blocked unsupported stream URL scheme",
                isBehindLiveWindow: false,
                isUnrecognizedFormat: true,
                isAudioDecoderError: false,
                isDecoderFailure: false,
                isCodecResourceExhausted: false,
                retryAfterHeader: nil
            )
            return
        }
        teardownBackends(syncMain: false)
        guard isCurrentGeneration(expectedGeneration) else { return }
        stateLock.lock()
        boundRenderView = renderView
        stateLock.unlock()

        #if canImport(Libmpv) || canImport(MPVKit)
        // Clear any SwiftUI text cues since libmpv renders subtitles natively into the Metal/Vulkan frame.
        engine?.updateSlotCues(slotId: slotId, cues: [])

        renderView?.avPlayerLayer.isHidden = true
        renderView?.avPlayerLayer.player = nil
        renderView?.configureMetalLayerForHdr(enabled: !config.isMultiView)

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
        let needsAuthProxy = !isAppOwnedLoopback && AppleOriginBoundAuthProxy.shouldProxy(url: url, headers: headers)
        let loadUrl: URL
        let effectiveMpvHeaders: [String: String]
        var createdRouteId: String? = nil

        if isAppOwnedLoopback {
            loadUrl = url
            effectiveMpvHeaders = [:]
        } else if needsAuthProxy {
            let allowLan = currentAllowPrivateLanSnapshot()
            guard let registered = AppleOriginBoundAuthProxy.shared.registerRoute(
                targetUrl: url,
                headers: headers,
                allowPrivateLan: allowLan
            ) else {
                engine?.emitSlotError(
                    slotId: slotId,
                    errorCode: .unavailable,
                    localizedMessage: "Failed to start origin-bound transport proxy",
                    httpStatusCode: nil,
                    transportErrorMessage: "Origin-bound transport proxy unavailable",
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

        let profile = AppleMpvOptionBuilder.build(
            url: loadUrl,
            engineConfig: config.engineConfig,
            isHdmiOutput: isHdmiOutput,
            isMultiView: config.isMultiView,
            videoDecoderOverride: config.videoDecoderOverride,
            startPositionMs: overrideStartPositionMs ?? config.startPositionMs?.int64Value,
            playWhenReady: config.playWhenReady,
            subUseMargins: subUseMargins
        )

        mpvStateLock.lock()
        lastObservedHttpStatus = nil
        lastObservedRetryAfter = nil
        mpvPaused = !config.playWhenReady
        mpvBuffering = false
        mpvStateLock.unlock()

        guard let mpv = mpv_create() else {
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .codecExhausted,
                localizedMessage: "Failed to create libmpv player",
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
        for (optKey, optVal) in profile.options {
            if needsAuthProxy && optKey == "stream-lavf-o" {
                continue
            }
            setMpvOption(mpv, optKey, optVal)
        }
        setMpvOption(mpv, "load-unsafe-playlists", "no")
        setMpvOption(mpv, "input-default-bindings", "no")
        if let sidSelection = config.mpvSubtitleSelection {
            setMpvOption(mpv, "sid", sidSelection)
        }
        if let ua = effectiveMpvHeaders["User-Agent"], !ua.isEmpty {
            setMpvOption(mpv, "user-agent", Self.stripCrlf(ua))
        }
        let headerFields = effectiveMpvHeaders
            .filter { $0.key.lowercased() != "user-agent" }
            .map { "\(Self.stripCrlf($0.key)): \(Self.stripCrlf($0.value))" }
        if !headerFields.isEmpty {
            setMpvStringArrayOption(mpv, name: "http-header-fields", values: headerFields)
        }

        // Info level captures HTTP errors and Retry-After headers without verbose per-frame log storms.
        mpv_request_log_messages(mpv, "info")

        guard mpv_initialize(mpv) >= 0 else {
            mpv_terminate_destroy(mpv)
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .codecExhausted,
                localizedMessage: "libmpv initialization failed",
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

        let coordinator = AppleMpvLifecycleCoordinator(labelSuffix: "slot.\(slotId).gen.\(expectedGeneration)")
        let lifecycleGeneration = coordinator.attach(
            resources: AppleMpvLifecycleCoordinator.AttachedResources(
                handle: mpv,
                renderContext: nil,
                wakeupHandle: { handle in mpv_wakeup(handle) },
                freeRenderContext: nil,
                destroyHandle: { handle in
                    mpv_terminate_destroy(handle)
                    if let keptRenderViewBox {
                        DispatchQueue.main.async {
                            _ = keptRenderViewBox.value
                        }
                    }
                }
            )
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
        backend = .mpv
        activeProxyRouteId = createdRouteId
        let aspectSnapshot = currentAspectMode
        let loudnessSnapshot = currentLoudnessMode
        let audioDelaySnapshot: Int64 = (currentAudioDelayMs != 0)
            ? currentAudioDelayMs
            : Int64(config.engineConfig.audioSyncOffsetMs)
        let bgAudioOnlySnapshot = (engine?.backgroundAudioOnly == true)
        // H31: Keep currentVolume set by openResolvedStream (focused audio slot = 1.0, others = 0.0).
        stateLock.unlock()

        if let displaced {
            displaced.teardown(waitForCompletion: false)
        }

        engine?.updateSlotEngineBackend(slotId: slotId, backendName: "libmpv")
        let aspectApplied = coordinator.withActiveHandle { handle -> Bool in
            applyMpvAspect(handle, aspectMode: aspectSnapshot)
            applyMpvPgsHdrBrightness(handle, percent: Int(config.engineConfig.clampedPgsHdrBrightnessPercent))
            if bgAudioOnlySnapshot {
                _ = mpv_set_property_string(handle, "vid", "no")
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
        // M233: Apply active global or per-channel A/V sync offset on every fresh mpv_create.
        if audioDelaySnapshot != 0 {
            setAudioDelayMs(delayMs: audioDelaySnapshot)
        }
        if initialSubOffsetMs != 0 {
            setSubtitleDelayMs(initialSubOffsetMs)
        }
        startMpvEventLoop(
            coordinator: coordinator,
            lifecycleGeneration: lifecycleGeneration,
            expectedOpenGeneration: expectedGeneration
        )
        coordinator.withActiveHandle { handle in
            mpvCommand(handle, args: ["loadfile", loadUrl.absoluteString, "replace"])
        }
        updateNowPlayingInfo(isPlaying: config.playWhenReady)
    }

    func applyMpvPgsHdrBrightness(_ mpv: OpaquePointer, percent: Int) {
        let clamped = max(30, min(100, percent))
        let alpha = Double(clamped) / 100.0
        let subColor = String(format: "%.2f/%.2f/%.2f/1.00", alpha, alpha, alpha)
        let propRc = mpv_set_property_string(mpv, "sub-color", subColor)
        if propRc < 0 {
            let errMsg = String(cString: mpv_error_string(propRc))
            Self.mpvLogger.error("mpv_set_property_string(sub-color) failed (\(propRc)): \(errMsg, privacy: .public)")
        }
        // Apply libplacebo HDR subtitle peak nits (203 nits = 100% SDR reference white in HDR)
        // when supported by the linked libmpv build, affecting PGS/VobSub bitmap overlays too.
        let peakNits = clamped >= 100 ? "auto" : "\(max(60, Int((Double(clamped) * 2.03).rounded())))"
        _ = mpv_set_property_string(mpv, "sub-hdr-peak", peakNits)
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

    func mpvCommand(_ mpv: OpaquePointer, args: [String]) {
        var cStrings = args.map { strdup($0) }
        cStrings.append(nil)
        defer {
            for ptr in cStrings where ptr != nil {
                free(ptr)
            }
        }
        var constPtrs = cStrings.map { UnsafePointer($0) }
        mpv_command_async(mpv, 0, &constPtrs)
    }

    private func startMpvEventLoop(
        coordinator: AppleMpvLifecycleCoordinator,
        lifecycleGeneration: UInt64,
        expectedOpenGeneration: UInt64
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
        }

        coordinator.runEventLoop(generation: lifecycleGeneration) { [weak self] mpv, shouldContinue in
            while shouldContinue() {
                guard let event = mpv_wait_event(mpv, 0.25) else { continue }
                if !shouldContinue() { break }
                guard let self else { break }
                let id = event.pointee.event_id
                switch id {
                case MPV_EVENT_NONE:
                    continue
                case MPV_EVENT_LOG_MESSAGE:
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
                    self.attachExternalSubtitlesToMpv(mpv, expectedOpenGeneration: expectedOpenGeneration)
                    fallthrough
                case MPV_EVENT_PLAYBACK_RESTART:
                    guard shouldContinue(), self.isCurrentGeneration(expectedOpenGeneration) else { break }
                    let paused = self.mpvGetFlag(mpv, "pause")
                    self.mpvStateLock.lock()
                    self.mpvPaused = paused
                    let buffering = self.mpvBuffering
                    self.mpvStateLock.unlock()
                    self.stateLock.lock()
                    let urlSnapshot = self.currentUrl
                    self.stateLock.unlock()
                    self.engine?.updateSlotPlaybackStatus(
                        slotId: self.slotId,
                        status: buffering ? .buffering : .ready,
                        isPlaying: !paused && !buffering,
                        isBuffering: buffering,
                        isConnecting: false
                    )
                    self.engine?.updateSlotFirstFrame(slotId: self.slotId, streamUrl: urlSnapshot)
                    self.refreshMpvTracks(mpv)
                    self.refreshMpvFormatTelemetry(mpv, bumpRevision: true)
                    self.updateNowPlayingInfo(isPlaying: !paused)
                case MPV_EVENT_END_FILE:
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
                            let msg = errCode < 0 ? String(cString: mpv_error_string(errCode)) : "Stream playback error"
                            self.mpvStateLock.lock()
                            let httpStatus = self.lastObservedHttpStatus
                            let retryAfter = self.lastObservedRetryAfter
                            self.mpvStateLock.unlock()

                            // Dispatch off eventLoopQueue so KMP listeners calling stop()/openResolvedStream()
                            // never re-enter or deadlock on eventLoopQueue teardown.
                            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                                guard let self, self.isCurrentGeneration(expectedOpenGeneration) else { return }
                                if self.attemptSmbHttpFallbackIfEligible(
                                    resumePositionMs: mpvResumeMs,
                                    expectedGeneration: expectedOpenGeneration
                                ) {
                                    return
                                }
                                self.engine?.emitSlotError(
                                    slotId: self.slotId,
                                    errorCode: .unavailable,
                                    localizedMessage: msg,
                                    httpStatusCode: httpStatus.map { KotlinInt(value: $0) },
                                    // H20: Generic END_FILE errors are not transport blocks; allow core retry/failover.
                                    transportErrorMessage: nil,
                                    isBehindLiveWindow: false,
                                    isUnrecognizedFormat: false,
                                    isAudioDecoderError: false,
                                    isDecoderFailure: false,
                                    isCodecResourceExhausted: false,
                                    retryAfterHeader: retryAfter
                                )
                            }
                        } else if endInfo.reason == MPV_END_FILE_REASON_EOF {
                            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                                guard let self, self.isCurrentGeneration(expectedOpenGeneration) else { return }
                                self.engine?.notifyStreamEnded(slotId: self.slotId)
                            }
                        }
                    }
                case MPV_EVENT_PROPERTY_CHANGE:
                    guard shouldContinue(), self.isCurrentGeneration(expectedOpenGeneration) else { break }
                    self.handleMpvPropertyEvent(mpv, event: event)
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
        let headersSnapshot = currentHeaders
        let allowLanSnapshot = currentAllowPrivateLan
        stateLock.unlock()
        guard !subs.isEmpty else { return }

        var newRouteIds: [String] = []
        for sub in subs where !sub.url.isEmpty {
            // Only permit HTTP(S) external sidecar subtitles (never file:// or arbitrary schemes).
            guard AppleStreamSecurity.isAllowedNetworkMediaURLString(sub.url),
                  let subUrl = URL(string: sub.url) else {
                continue
            }
            let effectiveSubUrlString: String
            if !headersSnapshot.isEmpty && AppleOriginBoundAuthProxy.shouldProxy(url: subUrl, headers: headersSnapshot) {
                guard let registered = AppleOriginBoundAuthProxy.shared.registerRoute(
                    targetUrl: subUrl,
                    headers: headersSnapshot,
                    allowPrivateLan: allowLanSnapshot
                ) else {
                    continue
                }
                newRouteIds.append(registered.routeId)
                effectiveSubUrlString = registered.proxyUrl.absoluteString
            } else {
                effectiveSubUrlString = subUrl.absoluteString
            }
            let mode = sub.isDefault ? "select" : "auto"
            let title = sub.label.isEmpty ? sub.language : sub.label
            mpvCommand(mpv, args: ["sub-add", effectiveSubUrlString, mode, title, sub.language])
        }

        if !newRouteIds.isEmpty {
            stateLock.lock()
            if openGeneration == expectedOpenGeneration {
                activeSubtitleProxyRouteIds.append(contentsOf: newRouteIds)
                stateLock.unlock()
            } else {
                stateLock.unlock()
                newRouteIds.forEach { AppleOriginBoundAuthProxy.shared.revokeRoute($0) }
            }
        }
    }

    private func handleMpvPropertyEvent(_ mpv: OpaquePointer, event: UnsafePointer<mpv_event>) {
        guard let prop = event.pointee.data?.assumingMemoryBound(to: mpv_event_property.self).pointee,
              let namePtr = prop.name else { return }
        let name = String(cString: namePtr)
        switch name {
        case "pause":
            let paused = (prop.data?.assumingMemoryBound(to: Int32.self).pointee ?? 0) != 0
            mpvStateLock.lock()
            mpvPaused = paused
            let buffering = mpvBuffering
            mpvStateLock.unlock()
            engine?.updateSlotPlayWhenReady(slotId: slotId, playWhenReady: !paused, isPlaying: !paused && !buffering)
            updateNowPlayingInfo(isPlaying: !paused)
        case "paused-for-cache":
            let buffering = (prop.data?.assumingMemoryBound(to: Int32.self).pointee ?? 0) != 0
            mpvStateLock.lock()
            mpvBuffering = buffering
            let paused = mpvPaused
            mpvStateLock.unlock()
            engine?.updateSlotPlaybackStatus(
                slotId: slotId,
                status: buffering ? .buffering : .ready,
                isPlaying: !buffering && !paused,
                isBuffering: buffering,
                isConnecting: false
            )
        case "width", "height":
            var w: Int64 = 0
            var h: Int64 = 0
            mpv_get_property(mpv, "width", MPV_FORMAT_INT64, &w)
            mpv_get_property(mpv, "height", MPV_FORMAT_INT64, &h)
            if w > 0 && h > 0 {
                let estFps = mpvGetDouble(mpv, "estimated-vf-fps")
                let containerFps = mpvGetDouble(mpv, "container-fps")
                let rawFps = estFps > 0 ? estFps : (containerFps > 0 ? containerFps : 0)
                let fpsFloat = Float(rawFps)
                let fpsInt = Int32(rawFps.rounded())
                let tel = refreshMpvFormatTelemetry(mpv, bumpRevision: true)
                let hdr = tel.hdrFormat
                engine?.updateSlotVideoFormat(
                    slotId: slotId,
                    width: Int32(w),
                    height: Int32(h),
                    fps: fpsInt,
                    fpsFloat: fpsFloat,
                    displayAspectRatio: Float(Double(w) / Double(h)),
                    hdrFormat: hdr
                )
                stateLock.lock()
                let allowHdr = (currentConfig?.isMultiView != true)
                stateLock.unlock()
                let shouldEnableHdr = allowHdr && hdr != "SDR"
                DispatchQueue.main.async { [weak self] in
                    self?.currentBoundRenderView()?.configureMetalLayerForHdr(enabled: shouldEnableHdr)
                }
                applyDisplayCriteriaAfrIfNeeded(fps: fpsFloat, hdrFormat: hdr, width: Int32(w), height: Int32(h))
            }
        case "video-params/colormatrix", "video-params/primaries", "video-params/gamma", "video-codec":
            let tel = refreshMpvFormatTelemetry(mpv, bumpRevision: true)
            let hdr = tel.hdrFormat
            stateLock.lock()
            let allowHdr = (currentConfig?.isMultiView != true)
            stateLock.unlock()
            let shouldEnableHdr = allowHdr && hdr != "SDR"
            DispatchQueue.main.async { [weak self] in
                self?.currentBoundRenderView()?.configureMetalLayerForHdr(enabled: shouldEnableHdr)
            }
        case "audio-codec-name", "aid":
            _ = refreshMpvFormatTelemetry(mpv, bumpRevision: false)
        case "seekable":
            let seekable = (prop.data?.assumingMemoryBound(to: Int32.self).pointee ?? 0) != 0
            engine?.updateSlotSeekable(slotId: slotId, isSeekable: seekable)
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
        let rawFps = estFps > 0 ? estFps : (containerFps > 0 ? containerFps : 0)
        let colormatrix = mpvGetString(mpv, "video-params/colormatrix") ?? ""
        let primaries = mpvGetString(mpv, "video-params/primaries") ?? ""
        let gamma = mpvGetString(mpv, "video-params/gamma") ?? ""
        let videoCodec = mpvGetString(mpv, "video-codec") ?? ""
        let videoFormat = mpvGetString(mpv, "video-format") ?? ""
        let maxCll = mpvGetString(mpv, "video-params/max-cll") ?? ""
        let hdrPeak = mpvGetString(mpv, "video-params/hdr-peak") ?? ""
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

        stateLock.lock()
        let doviMode = currentConfig?.engineConfig.doviProfile7Mode.name ?? ""
        stateLock.unlock()
        let tel = AppleStreamFormatClassifier.classify(
            colormatrix: colormatrix,
            primaries: primaries,
            gamma: gamma,
            videoCodec: videoCodec,
            videoFormat: videoFormat,
            dynamicHdr10Plus: hdrPeak,
            maxCllHint: maxCll,
            audioCodec: audioCodec,
            audioCodecDesc: audioCodecDesc,
            audioTrackTitle: selectedAudioTitle,
            audioChannels: audioChannels,
            audioSampleRateHz: audioSampleRate,
            mediaTitle: mediaTitle,
            aspectRatio: aspectVal > 0 ? aspectVal : ((w > 0 && h > 0) ? Float(Double(w) / Double(h)) : 0),
            width: Int32(max(0, w)),
            height: Int32(max(0, h)),
            fps: Float(rawFps),
            doviConversionMode: doviMode
        )
        engine?.updateFormatTelemetry(slotId: slotId, tel, bumpRevision: bumpRevision && w > 0 && h > 0)
        return tel
    }

    func refreshMpvTracks(_ mpv: OpaquePointer) {
        var count: Int64 = 0
        guard mpv_get_property(mpv, "track-list/count", MPV_FORMAT_INT64, &count) >= 0 else { return }
        var audioOpts: [MediaTrackOption] = []
        var subOpts: [MediaTrackOption] = []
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
            let channels = Int32(max(2, mpvGetInt64(mpv, "track-list/\(idx)/demux-channel-count")))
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
            }
        }
        engine?.updateSlotTracks(slotId: slotId, audioTracks: audioOpts, subtitleTracks: subOpts)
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
