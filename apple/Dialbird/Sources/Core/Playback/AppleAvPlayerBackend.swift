import Foundation
import AVFoundation
import AVKit
import CoreMedia
import UIKit
import DialbirdCore

extension ApplePlayerSlotHandle {
    #if !os(tvOS)
    func setPipActiveFlag(_ active: Bool) {
        let fallbackToken = engine?.currentSlot0PipOwnerToken()
        stateLock.lock()
        let wasActive = pipActiveFlag || pipStarting
        if active {
            if !pipSessionHasCapturedToken {
                pipSessionOwnerToken = fallbackToken
                pipSessionHasCapturedToken = true
            }
        }
        let endedToken: Int64? = (!active && wasActive)
            ? (pipSessionHasCapturedToken ? pipSessionOwnerToken : fallbackToken)
            : nil
        if !active {
            pipSessionOwnerToken = nil
            pipSessionHasCapturedToken = false
        }
        pipStarting = false
        pipActiveFlag = active
        let isPrimarySlot = (cachedSlotId == 0)
        stateLock.unlock()
        if isPrimarySlot && wasActive && !active {
            if engine?.backgroundAudioOnly == true { setBackgroundAudioOnly(true) }
            let callback = engine?.onSlot0PipEnded
            if let callback {
                DispatchQueue.main.async {
                    callback(endedToken)
                }
            }
        }
    }

    func isPictureInPictureActive() -> Bool {
        stateLock.lock()
        let pip = pipController
        let cachedFlag = pipActiveFlag
        let starting = pipStarting
        stateLock.unlock()
        if starting { return true }
        if Thread.isMainThread, let pip {
            let active = pip.isPictureInPictureActive
            setPipActiveFlag(active)
            return active
        }
        return cachedFlag
    }
    #else
    func isPictureInPictureActive() -> Bool {
        false
    }
    #endif

    static func computeAvPlayerVolume(baseVolume: Float, audioGainPercent: Int32) -> Float {
        let clampedVol = max(0.0, min(1.0, baseVolume))
        let clampedGain = Float(PlaybackConstants.shared.clampAudioGainPercent(percent: audioGainPercent)) / 100.0
        return min(1.0, max(0.0, clampedVol * clampedGain))
    }

    static func avPlayerBufferingPolicy(isLive: Bool) -> (automaticallyWaitsToMinimizeStalling: Bool, preferredForwardBufferDuration: TimeInterval) {
        if isLive {
            return (automaticallyWaitsToMinimizeStalling: true, preferredForwardBufferDuration: 1.5)
        }
        return (automaticallyWaitsToMinimizeStalling: true, preferredForwardBufferDuration: 0)
    }

    static func primaryPipEligible(slotId: Int32, isMultiView: Bool?) -> Bool {
        slotId == 0 && isMultiView == false
    }

    #if !os(tvOS)
    func canStartPictureInPicture() -> Bool {
        guard currentBackend() == .avPlayer, engine?.externalHandoffAllowed?() == true,
              AVPictureInPictureController.isPictureInPictureSupported() else { return false }
        if Thread.isMainThread {
            stateLock.lock()
            let pip = pipController
            let primary = Self.primaryPipEligible(slotId: cachedSlotId, isMultiView: currentConfig?.isMultiView)
            stateLock.unlock()
            return primary && pip?.isPictureInPicturePossible == true
        }
        return false
    }

    func togglePictureInPicture() {
        Self.runOnMainAsync { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let pip = self.pipController
            self.stateLock.unlock()
            guard let pip else { return }
            if pip.isPictureInPictureActive {
                pip.stopPictureInPicture()
            } else if self.canStartPictureInPicture() {
                pip.startPictureInPicture()
            }
        }
    }

    func setupPipIfSupported(layer: AVPlayerLayer) {
        dispatchPrecondition(condition: .onQueue(.main))
        stateLock.lock()
        let primary = Self.primaryPipEligible(slotId: cachedSlotId, isMultiView: currentConfig?.isMultiView)
        stateLock.unlock()
        guard primary, AVPictureInPictureController.isPictureInPictureSupported() else {
            stateLock.lock()
            let oldPip = pipController
            pipController = nil
            pipDelegate = nil
            pipActiveFlag = false
            pipStarting = false
            let observer = pipAvailabilityObserver
            pipAvailabilityObserver = nil
            stateLock.unlock()
            observer?.invalidate()
            oldPip?.delegate = nil
            oldPip?.canStartPictureInPictureAutomaticallyFromInline = false
            if oldPip?.isPictureInPictureActive == true { oldPip?.stopPictureInPicture() }
            if oldPip != nil { engine?.onPipAvailabilityChanged?() }
            return
        }
        stateLock.lock()
        let currentPip = pipController
        stateLock.unlock()
        let autoStart = engine?.externalHandoffAllowed?() == true
        currentPip?.canStartPictureInPictureAutomaticallyFromInline = autoStart
        if currentPip?.playerLayer !== layer {
            let controller = AVPictureInPictureController(playerLayer: layer)
            let delegate = PipStateDelegate(owner: self)
            controller?.delegate = delegate
            controller?.canStartPictureInPictureAutomaticallyFromInline = autoStart
            let observer = controller?.observe(\.isPictureInPicturePossible, options: [.initial, .new]) { [weak self] _, _ in
                self?.engine?.onPipAvailabilityChanged?()
            }
            let isActive = controller?.isPictureInPictureActive ?? false
            stateLock.lock()
            let displacedPip = pipController
            let previousObserver = pipAvailabilityObserver
            pipAvailabilityObserver = observer
            pipStarting = false
            pipDelegate = delegate
            pipController = controller
            pipActiveFlag = isActive
            stateLock.unlock()
            previousObserver?.invalidate()
            displacedPip?.delegate = nil
        }
    }
    #else
    func setupPipIfSupported(layer: AVPlayerLayer) {
        _ = layer
    }
    #endif

    func startAvPlayer(
        url: URL,
        headers: [String: String],
        config: SlotPlaybackConfig,
        renderView: AppleSlotRenderView?,
        expectedGeneration: UInt64
    ) {
        dispatchPrecondition(condition: .onQueue(.main))
        guard isCurrentGeneration(expectedGeneration) else { return }
        guard Self.isAllowedAvPlayerURL(url) else {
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
        teardownBackends(syncMain: false, preserveAvPlayerForReuse: true)
        stateLock.lock()
        guard openGeneration == expectedGeneration else {
            stateLock.unlock()
            return
        }
        boundRenderView = renderView
        // Route registration can suspend before the player is attached. Queue
        // the resume now so a seek during that wait can replace it too.
        if let startMs = config.startPositionMs?.int64Value, startMs > 0 {
            pendingAvStartPositionMs = (expectedGeneration, startMs)
        }
        stateLock.unlock()

        // H12: App-owned Companion / SMB loopback proxies already enforce token auth and TLS pinning;
        // pass them directly to AVPlayer without provider headers or double-proxying through AppleOriginBoundAuthProxy
        // (which rightly blocks untrusted loopback SSRF upstreams with HTTP 403).
        let isAppOwnedLoopback = LanDvrCompanionClient.shared.isRegisteredLoopbackUrl(url)
            || AppleSmbClient.shared.isRegisteredLoopbackUrl(url)
        let isNetworkUrl = AppleStreamSecurity.isAllowedNetworkMediaURL(url)
        let allowLan = currentAllowPrivateLanSnapshot()
        let needsProxy = !isAppOwnedLoopback && isNetworkUrl && AppleOriginBoundAuthProxy.shouldProxyForPlayback(
            url: url, headers: headers, allowPrivateLan: allowLan
        )
        guard needsProxy else {
            attachAvPlayerItem(loadUrl: url, createdRouteId: nil, config: config, expectedGeneration: expectedGeneration,
                               headers: isNetworkUrl && !isAppOwnedLoopback ? headers : [:])
            return
        }

        // Binding the proxy listener can take seconds. Release the previous stream
        // before waiting so a single-connection account can tune the new channel.
        let previousPlayer = currentAvPlayerRef()
        previousPlayer?.pause()
        previousPlayer?.replaceCurrentItem(with: nil)
        let configBox = UncheckedSendable(value: config)
        Task { @MainActor [weak self] in
            guard self?.isCurrentGeneration(expectedGeneration) == true else { return }
            let proxy = AppleOriginBoundAuthProxy.shared
            let registered = await proxy.registerRouteAsync(targetUrl: url, headers: headers, allowPrivateLan: allowLan)
            guard let self, self.isCurrentGeneration(expectedGeneration) else {
                proxy.revokeRoute(registered?.routeId)
                return
            }
            guard let registered else {
                self.teardownBackends(syncMain: false)
                self.engine?.emitSlotError(
                    slotId: self.slotId,
                    errorCode: .unavailable,
                    localizedMessage: self.engine?.playbackMessage("apple_proxy_failed"),
                    httpStatusCode: nil,
                    transportErrorMessage: self.engine?.playbackMessage("apple_proxy_failed"),
                    isBehindLiveWindow: false,
                    isUnrecognizedFormat: false,
                    isAudioDecoderError: false,
                    isDecoderFailure: false,
                    isCodecResourceExhausted: false,
                    retryAfterHeader: nil
                )
                return
            }
            self.attachAvPlayerItem(
                loadUrl: registered.proxyUrl, createdRouteId: registered.routeId,
                config: configBox.value, expectedGeneration: expectedGeneration
            )
        }
    }

    static func assetOptions(headers: [String: String]) -> [String: Any]? {
        guard let agent = headers.first(where: { $0.key.lowercased() == "user-agent" })?.value,
              !agent.isEmpty, !agent.contains("\r"), !agent.contains("\n") else { return nil }
        return [AVURLAssetHTTPUserAgentKey: agent]
    }

    private func attachAvPlayerItem(
        loadUrl: URL, createdRouteId: String?, config: SlotPlaybackConfig, expectedGeneration: UInt64,
        headers: [String: String] = [:]
    ) {
        dispatchPrecondition(condition: .onQueue(.main))
        stateLock.lock()
        guard openGeneration == expectedGeneration else {
            stateLock.unlock()
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            return
        }
        let reusedPlayer = avPlayer
        let renderView = boundRenderView
        backend = .avPlayer
        activeProxyRouteId = createdRouteId
        let volSnapshot = currentVolume
        let gainSnapshot = currentAudioGainPercent
        let aspectSnapshot = currentAspectMode
        stateLock.unlock()
        engine?.updateSlotEngineBackend(slotId: slotId, backendName: "AVPlayer")

        let bufferPolicy = Self.avPlayerBufferingPolicy(isLive: config.isLive)
        let asset = AVURLAsset(url: loadUrl, options: Self.assetOptions(headers: headers))
        let item = AVPlayerItem(asset: asset)
        item.textStyleRules = engine?.avCaptionRules()
        item.preferredForwardBufferDuration = bufferPolicy.preferredForwardBufferDuration
        // M236: Honor ABR policy on AVPlayer (Force Max lifts peak bitrate caps).
        if config.engineConfig.abrPolicy == .forceMax {
            item.preferredPeakBitRate = 0
            if #available(iOS 15.0, tvOS 15.0, *) {
                item.preferredPeakBitRateForExpensiveNetworks = 0
            }
        }
        let player = reusedPlayer ?? AVPlayer(playerItem: item)
        // H31: Respect focused audio slot volume in Multi-View instead of unconditionally muting at open.
        let effectiveVolume = Self.computeAvPlayerVolume(baseVolume: volSnapshot, audioGainPercent: gainSnapshot)
        player.volume = effectiveVolume
        player.allowsExternalPlayback = !config.isMultiView && createdRouteId == nil
            && loadUrl.host.map { !AppleNetworkAddressPolicy.isLoopbackOrMetadataHost($0) } == true
            && engine?.externalHandoffAllowed?() == true
        player.automaticallyWaitsToMinimizeStalling = bufferPolicy.automaticallyWaitsToMinimizeStalling

        let newStatusObserver = item.observe(\.status, options: [.new]) { [weak self] item, _ in
            Self.runOnMainAsync {
                guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
                self.handleAvItemStatusChange(item, expectedGeneration: expectedGeneration)
            }
        }
        let newPresentationSizeObserver = item.observe(\.presentationSize, options: [.new]) { [weak self] item, _ in
            Self.runOnMainAsync {
                guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
                self.handleAvPresentationSizeChange(item, expectedGeneration: expectedGeneration)
            }
        }
        // M136: Re-inspect HLS video/audio format metrics once AVPlayerItem.tracks populates.
        let newTracksObserver = item.observe(\.tracks, options: [.new]) { [weak self] item, _ in
            Self.runOnMainAsync {
                guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
                self.refreshAvVideoFormatAndTelemetry(
                    item: item,
                    expectedGeneration: expectedGeneration,
                    requireNonZeroDimensions: false
                )
            }
        }
        let newRateObserver = player.observe(\.timeControlStatus, options: [.new]) { [weak self] player, change in
            let observedStatus = change.newValue
            Self.runOnMainAsync {
                guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
                // A short stall can end before this callback reaches the main queue.
                let status = observedStatus ?? player.timeControlStatus
                let playing = status == .playing
                let buffering = status == .waitingToPlayAtSpecifiedRate
                self.observeBufferState(
                    generation: expectedGeneration, playing: playing,
                    buffering: buffering, playbackStarted: playing
                )
                self.engine?.updateSlotPlaybackStatus(
                    slotId: self.slotId,
                    status: playing ? .ready : (buffering ? .buffering : .ready),
                    isPlaying: playing,
                    isBuffering: buffering,
                    isConnecting: false
                )
                self.updateNowPlayingInfo(isPlaying: playing)
                if playing {
                    self.sampleAvFirstOutput(generation: expectedGeneration)
                }
            }
        }
        let newEndObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
            self.cancelAvSeek(generation: expectedGeneration, sequence: nil)
            self.engine?.notifyStreamEnded(slotId: self.slotId)
        }
        let newStallObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemPlaybackStalled,
            object: item,
            queue: .main
        ) { [weak self] note in
            guard let self, self.isCurrentGeneration(expectedGeneration),
                  let stalledItem = note.object as? AVPlayerItem,
                  self.currentAvPlayerRef()?.currentItem === stalledItem else { return }
            // Share the waiting-state edge so a notification and KVO count only once.
            self.observeBufferState(generation: expectedGeneration, playing: false, buffering: true)
        }
        let newErrorObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] note in
            guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
            let err = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? NSError
            self.reportAvError(err, item: note.object as? AVPlayerItem, expectedGeneration: expectedGeneration)
        }

        stateLock.lock()
        guard openGeneration == expectedGeneration else {
            stateLock.unlock()
            AppleOriginBoundAuthProxy.shared.revokeRoute(createdRouteId)
            newStatusObserver.invalidate()
            newPresentationSizeObserver.invalidate()
            newTracksObserver.invalidate()
            newRateObserver.invalidate()
            NotificationCenter.default.removeObserver(newEndObserver)
            NotificationCenter.default.removeObserver(newStallObserver)
            NotificationCenter.default.removeObserver(newErrorObserver)
            if reusedPlayer == nil {
                player.pause()
                player.replaceCurrentItem(with: nil)
            }
            return
        }
        statusObserver = newStatusObserver
        presentationSizeObserver = newPresentationSizeObserver
        tracksObserver = newTracksObserver
        lastAvPresentationSize = .zero
        rateObserver = newRateObserver
        endObserver = newEndObserver
        stallObserver = newStallObserver
        errorObserver = newErrorObserver
        avPlayer = player
        let pauseBeforeReplace = currentConfig?.playWhenReady != true
        stateLock.unlock()

        if reusedPlayer != nil {
            if pauseBeforeReplace {
                player.pause()
            }
            player.replaceCurrentItem(with: item)
        }

        if let renderView {
            let bgOnly = (engine?.backgroundAudioOnly == true)
            renderView.presentAvPlayer(bgOnly ? nil : player, visible: !bgOnly)
            renderView.setAvAspect(aspectSnapshot)
            observeDisplayReadiness(renderView.avPlayerLayer, generation: expectedGeneration)
            setupPipIfSupported(layer: renderView.avPlayerLayer)
        }

        if item.status == .readyToPlay, (config.startPositionMs?.int64Value ?? 0) > 0 {
            startPendingAvSeek(expectedGeneration: expectedGeneration)
        } else {
            applyAvPlaybackIntent(expectedGeneration: expectedGeneration)
        }
    }

    // Both immediate readiness and a later KVO notification consume the same target once.
    private func startPendingAvSeek(expectedGeneration: UInt64) {
        stateLock.lock()
        guard openGeneration == expectedGeneration, let player = avPlayer,
              let pending = pendingAvStartPositionMs, pending.generation == expectedGeneration else {
            stateLock.unlock()
            return
        }
        pendingAvStartPositionMs = nil
        let seekSeq = seekTracker.beginSeek(generation: expectedGeneration, targetMs: pending.positionMs)
        stateLock.unlock()
        let target = CMTime(seconds: Double(pending.positionMs) / 1000.0, preferredTimescale: 1000)
        beginSeek(generation: expectedGeneration)
        player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self, weak player] finished in
            Self.runOnMainAsync {
                guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
                if finished, let player, self.currentAvPlayerRef() === player {
                    let actualSec = CMTimeGetSeconds(player.currentTime())
                    self.confirmAvSeek(generation: expectedGeneration, sequence: seekSeq, actualSec: actualSec)
                } else {
                    self.cancelAvSeek(generation: expectedGeneration, sequence: seekSeq)
                }
                self.applyAvPlaybackIntent(expectedGeneration: expectedGeneration)
            }
        }
    }

    // Proxy registration and queued transport commands can outlive the original play/pause intent.
    func applyAvPlaybackIntent(expectedGeneration: UInt64) {
        dispatchPrecondition(condition: .onQueue(.main))
        stateLock.lock()
        guard openGeneration == expectedGeneration, backend == .avPlayer, let player = avPlayer,
              let shouldPlay = currentConfig?.playWhenReady else {
            stateLock.unlock()
            return
        }
        let speed = currentSpeed
        let waitingForInitialSeek = (pendingAvStartPositionMs?.generation == expectedGeneration)
        stateLock.unlock()
        player.defaultRate = speed
        if waitingForInitialSeek {
            player.pause()
        } else if shouldPlay {
            player.playImmediately(atRate: speed)
        } else {
            player.pause()
        }
        guard isCurrentGeneration(expectedGeneration) else { return }
        updateNowPlayingInfo(isPlaying: shouldPlay && !waitingForInitialSeek)
    }

    func observeDisplayReadiness(_ layer: AVPlayerLayer, generation: UInt64) {
        dispatchPrecondition(condition: .onQueue(.main))
        stateLock.lock()
        let installed = observedDisplayLayer === layer && displayReadyObserver != nil
        stateLock.unlock()
        guard !installed else { return }
        let observer = layer.observe(\.isReadyForDisplay, options: [.initial, .new]) { [weak self] layer, _ in
            Self.runOnMainAsync { [weak self, weak layer] in
                guard let self, let layer, self.currentBoundRenderView()?.avPlayerLayer === layer else { return }
                self.sampleAvFirstOutput(generation: generation)
            }
        }
        stateLock.lock()
        guard openGeneration == generation else {
            stateLock.unlock()
            observer.invalidate()
            return
        }
        let previous = displayReadyObserver
        displayReadyObserver = observer
        observedDisplayLayer = layer
        stateLock.unlock()
        previous?.invalidate()
    }

    // A ready item or an advancing audio clock alone does not imply a decoded video frame.
    func sampleAvFirstOutput(generation: UInt64) {
        dispatchPrecondition(condition: .onQueue(.main))
        guard currentBackend() == .avPlayer,
              let engine, let state = engine.slotState(slotId: slotId), !state.firstFrameRendered,
              state.isPlaying, !state.isBuffering, isCurrentGeneration(generation),
              let player = currentAvPlayerRef(), player.timeControlStatus == .playing,
              let item = player.currentItem, item.status == .readyToPlay else { return }
        let layer = currentBoundRenderView()?.avPlayerLayer
        let displayed = layer?.player === player && layer?.isReadyForDisplay == true
        let audioOnly = item.presentationSize == .zero &&
            item.tracks.contains { $0.assetTrack?.mediaType == .audio } &&
            !item.tracks.contains { $0.assetTrack?.mediaType == .video }
        guard displayed || audioOnly || engine.backgroundAudioOnly || player.isExternalPlaybackActive else { return }
        recordTuneTimingStage(generation: generation, stage: .firstRenderedFrame)
        engine.reportFirstOutput(slotId: slotId, generation: state.prepGen, streamUrl: state.currentStreamUrl)
    }
    private func handleAvItemStatusChange(_ item: AVPlayerItem, expectedGeneration: UInt64) {
        dispatchPrecondition(condition: .onQueue(.main))
        guard isCurrentGeneration(expectedGeneration) else { return }
        switch item.status {
        case .readyToPlay:
            recordTuneTimingStage(generation: expectedGeneration, stage: .firstKeyframe)
            refreshAvVideoFormatAndTelemetry(
                item: item,
                expectedGeneration: expectedGeneration,
                requireNonZeroDimensions: false
            )
            engine?.updateSlotSeekable(slotId: slotId, isSeekable: !item.seekableTimeRanges.isEmpty)
            refreshAvTracks(item: item, expectedGeneration: expectedGeneration)
            stateLock.lock()
            let audio = selectedAudioOverride
            let subtitle = selectedSubtitleOverride
            stateLock.unlock()
            if let audio, audio == "no" || audio.hasPrefix("av:audio:") {
                selectAvPlayerTrack(type: .audio, trackId: audio)
            }
            if let subtitle, subtitle == "no" || subtitle.hasPrefix("av:sub:") {
                selectAvPlayerTrack(type: .text, trackId: subtitle)
            }
            startPendingAvSeek(expectedGeneration: expectedGeneration)
            let control = currentAvPlayerRef()?.timeControlStatus
            let waiting = control == .waitingToPlayAtSpecifiedRate
            engine?.updateSlotPlaybackStatus(
                slotId: slotId,
                status: waiting ? .buffering : .ready,
                isPlaying: control == .playing,
                isBuffering: waiting,
                isConnecting: false
            )
            sampleAvFirstOutput(generation: expectedGeneration)
        case .failed:
            reportAvError(item.error as NSError?, item: item, expectedGeneration: expectedGeneration)
        default:
            break
        }
    }

    private func handleAvPresentationSizeChange(_ item: AVPlayerItem, expectedGeneration: UInt64) {
        dispatchPrecondition(condition: .onQueue(.main))
        guard isCurrentGeneration(expectedGeneration), item.status == .readyToPlay else { return }
        let size = item.presentationSize
        guard size.width > 0, size.height > 0 else { return }
        stateLock.lock()
        let changed = (lastAvPresentationSize != size)
        stateLock.unlock()
        guard changed else { return }
        recordTuneTimingStage(generation: expectedGeneration, stage: .firstDecodedFrame)
        refreshAvVideoFormatAndTelemetry(
            item: item,
            expectedGeneration: expectedGeneration,
            requireNonZeroDimensions: true
        )
    }

    private func refreshAvVideoFormatAndTelemetry(
        item: AVPlayerItem,
        expectedGeneration: UInt64,
        requireNonZeroDimensions: Bool
    ) {
        let itemBox = UncheckedSendable(value: item)
        Task { @MainActor [weak self] in
            guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
            let metrics = await self.inspectAvMetrics(item: itemBox.value)
            guard self.isCurrentGeneration(expectedGeneration) else { return }
            let liveSize = itemBox.value.presentationSize
            let effectiveSize: CGSize
            if liveSize.width > 0 && liveSize.height > 0 {
                effectiveSize = liveSize
            } else if metrics.naturalSize.width > 0 && metrics.naturalSize.height > 0 {
                effectiveSize = metrics.naturalSize
            } else {
                effectiveSize = .zero
            }
            let w = effectiveSize.width > 0 ? Int32(effectiveSize.width.rounded()) : 0
            let h = effectiveSize.height > 0 ? Int32(effectiveSize.height.rounded()) : 0
            if requireNonZeroDimensions && (w <= 0 || h <= 0) {
                return
            }
            if w > 0 && h > 0 {
                self.stateLock.lock()
                let prevSize = self.lastAvPresentationSize
                self.lastAvPresentationSize = effectiveSize
                self.stateLock.unlock()
                if requireNonZeroDimensions && prevSize == effectiveSize {
                    return
                }
                self.engine?.updateSlotVideoFormat(
                    slotId: self.slotId,
                    width: w,
                    height: h,
                    fps: Int32(metrics.fps.rounded()),
                    fpsFloat: metrics.fps,
                    displayAspectRatio: Float(effectiveSize.width / effectiveSize.height),
                    hdrFormat: metrics.hdr
                )
                self.applyDisplayCriteriaAfrIfNeeded(
                    fps: metrics.fps, hdrFormat: metrics.hdr, width: w, height: h,
                    expectedGeneration: expectedGeneration, sourceDescription: metrics.description
                )
            }
            let tel = AppleStreamFormatClassifier.classify(
                gamma: metrics.hdr,
                videoCodec: metrics.videoSubType,
                audioCodec: metrics.audioCodec,
                audioCodecDesc: metrics.audioCodec,
                audioTrackTitle: metrics.audioTitle,
                audioChannels: metrics.audioChannels,
                audioSampleRateHz: metrics.audioSampleRateHz,
                mediaTitle: "",
                aspectRatio: (w > 0 && h > 0) ? Float(Double(w) / Double(h)) : 0,
                width: w,
                height: h,
                fps: metrics.fps
            )
            self.engine?.updateFormatTelemetry(slotId: self.slotId, tel, bumpRevision: w > 0 && h > 0)
        }
    }

    @MainActor
    private func inspectAvMetrics(item: AVPlayerItem) async -> (
        fps: Float,
        hdr: String,
        videoSubType: String,
        naturalSize: CGSize,
        description: CMVideoFormatDescription?,
        audioCodec: String,
        audioTitle: String,
        audioChannels: Int32,
        audioSampleRateHz: Int32
    ) {
        var nominalFps: Float = 0
        var hdr = "SDR"
        var videoSubType = ""
        var trackSize: CGSize = .zero
        var sourceDescription: CMVideoFormatDescription?
        // M136: For HLS assets, AVURLAsset exposes no tracks; fall back to AVPlayerItem.tracks[].assetTrack.
        var videoTrack: AVAssetTrack? = nil
        var liveTrackFps: Float = 0
        if let assetTracks = try? await item.asset.loadTracks(withMediaType: .video),
           let first = assetTracks.first {
            videoTrack = first
        } else if let itemTrack = item.tracks.first(where: { $0.assetTrack?.mediaType == .video }),
                  let assetTrack = itemTrack.assetTrack {
            videoTrack = assetTrack
            liveTrackFps = itemTrack.currentVideoFrameRate
        }
        if let videoTrack {
            let loadedFps = (try? await videoTrack.load(.nominalFrameRate)) ?? 0
            nominalFps = loadedFps > 0 ? loadedFps : liveTrackFps
            if let rawNatural = try? await videoTrack.load(.naturalSize),
               rawNatural.width > 0, rawNatural.height > 0 {
                let transform = (try? await videoTrack.load(.preferredTransform)) ?? .identity
                let transformed = rawNatural.applying(transform)
                trackSize = CGSize(width: abs(transformed.width), height: abs(transformed.height))
            }
            if let descs = try? await videoTrack.load(.formatDescriptions), let desc = descs.first {
                sourceDescription = desc
                videoSubType = Self.fourCCString(CMFormatDescriptionGetMediaSubType(desc))
                if ["dvh1", "dvhe", "dvav", "dva1", "dav1"].contains(videoSubType.lowercased()) {
                    hdr = "Dolby Vision"
                } else if let exts = CMFormatDescriptionGetExtensions(desc) as? [String: Any],
                          let transfer = exts[kCVImageBufferTransferFunctionKey as String] as? String {
                    if transfer == (kCVImageBufferTransferFunction_ITU_R_2100_HLG as String) {
                        hdr = "HLG"
                    } else if transfer == (kCVImageBufferTransferFunction_SMPTE_ST_2084_PQ as String) {
                        hdr = "HDR10"
                    }
                }
            }
        }
        var audioCodec = ""
        var audioTitle = ""
        var audioChannels: Int32 = 2
        var audioSampleRateHz: Int32 = 48000
        let audioTracks = try? await item.asset.loadTracks(withMediaType: .audio)
        let enabledAudio = item.tracks.first { $0.isEnabled && $0.assetTrack?.mediaType == .audio }
        if let aTrack = enabledAudio?.assetTrack ?? audioTracks?.first {
            if let descs = try? await aTrack.load(.formatDescriptions), let desc = descs.first {
                audioCodec = Self.fourCCString(CMFormatDescriptionGetMediaSubType(desc))
                if let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(desc)?.pointee {
                    if asbd.mChannelsPerFrame > 0 { audioChannels = Int32(asbd.mChannelsPerFrame) }
                    if asbd.mSampleRate > 0 { audioSampleRateHz = Int32(asbd.mSampleRate) }
                }
            }
        }
        if let group = try? await item.asset.loadMediaSelectionGroup(for: .audible),
           let selected = item.currentMediaSelection.selectedMediaOption(in: group) {
            audioTitle = selected.displayName
        }
        return (nominalFps > 0 ? nominalFps : 0, hdr, videoSubType, trackSize, sourceDescription, audioCodec, audioTitle, audioChannels, audioSampleRateHz)
    }

    private static func fourCCString(_ code: FourCharCode) -> String {
        let bytes: [UInt8] = [
            UInt8((code >> 24) & 0xff),
            UInt8((code >> 16) & 0xff),
            UInt8((code >> 8) & 0xff),
            UInt8(code & 0xff)
        ]
        return String(bytes: bytes, encoding: .ascii)?.trimmingCharacters(in: .controlCharacters) ?? ""
    }

    private func reportAvError(_ error: NSError?, item: AVPlayerItem?, expectedGeneration: UInt64) {
        guard isCurrentGeneration(expectedGeneration) else { return }
        let avPosMs: Int64?
        if let player = currentAvPlayerRef() {
            let sec = CMTimeGetSeconds(player.currentTime())
            avPosMs = (sec.isFinite && sec > 0) ? Int64(sec * 1000.0) : nil
        } else {
            avPosMs = nil
        }
        if attemptSmbHttpFallbackIfEligible(resumePositionMs: avPosMs, expectedGeneration: expectedGeneration) {
            return
        }
        let httpStatus = Self.extractAvHttpStatus(error: error, item: item)
        engine?.recordSlotHttpError(slotId: slotId, statusCode: httpStatus)
        let isAtsBlock = Self.isAppTransportSecurityError(error)
        let msg = error?.localizedDescription ?? "Stream playback failed"
        // H20: Only populate transportErrorMessage for actual transport/ATS blocks so transient playback
        // errors reach FailoverCircuitBreaker, backup DNS, format flip, 429 cooldown, and peer failover.
        let isUnrecognizedFmt = (error?.domain == AVFoundationErrorDomain &&
            error?.code == AVError.Code.fileFormatNotRecognized.rawValue) ||
            (error?.domain == NSOSStatusErrorDomain && (error?.code == -12847 || error?.code == -16170))
        engine?.emitSlotError(
            slotId: slotId,
            errorCode: isAtsBlock ? .transportBlocked : .unavailable,
            localizedMessage: msg,
            httpStatusCode: httpStatus.map { KotlinInt(value: $0) },
            transportErrorMessage: isAtsBlock ? msg : nil,
            isBehindLiveWindow: false,
            isUnrecognizedFormat: isUnrecognizedFmt,
            isAudioDecoderError: false,
            isDecoderFailure: (error?.domain == AVFoundationErrorDomain &&
                (error?.code == AVError.Code.decoderNotFound.rawValue || error?.code == AVError.Code.decodeFailed.rawValue)),
            isCodecResourceExhausted: false,
            retryAfterHeader: nil
        )
    }

    static func extractAvHttpStatus(error: NSError?, item: AVPlayerItem?) -> Int32? {
        if let events = item?.errorLog()?.events {
            for event in events.reversed() {
                let code = event.errorStatusCode
                if code >= 400 && code <= 599 {
                    return Int32(code)
                }
            }
        }
        var current: NSError? = error
        var depth = 0
        while let err = current, depth < 6 {
            if let resp = err.userInfo["HTTPResponse"] as? HTTPURLResponse,
               resp.statusCode >= 400 && resp.statusCode <= 599 {
                return Int32(resp.statusCode)
            }
            if err.domain == "NSHTTPPropertyStatusCodeKey" || err.domain == "CoreMediaErrorDomain" {
                // CoreMedia often wraps -12660 (403), -12661 (404), -12938 (404)
                switch err.code {
                case -12660: return 403
                case -12661, -12938: return 404
                default: break
                }
            }
            if let statusNum = err.userInfo["statusCode"] as? Int, statusNum >= 400 && statusNum <= 599 {
                return Int32(statusNum)
            }
            current = err.userInfo[NSUnderlyingErrorKey] as? NSError
            depth += 1
        }
        return nil
    }

    private static func isAppTransportSecurityError(_ error: NSError?) -> Bool {
        var current: NSError? = error
        var depth = 0
        while let err = current, depth < 6 {
            if err.domain == NSURLErrorDomain && err.code == NSURLErrorAppTransportSecurityRequiresSecureConnection {
                return true
            }
            current = err.userInfo[NSUnderlyingErrorKey] as? NSError
            depth += 1
        }
        return false
    }

    private func refreshAvTracks(item: AVPlayerItem, expectedGeneration: UInt64) {
        let itemBox = UncheckedSendable(value: item)
        Task { @MainActor [weak self] in
            guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
            let item = itemBox.value
            var audioOpts: [MediaTrackOption] = []
            var subOpts: [MediaTrackOption] = []
            if let audioGroup = try? await item.asset.loadMediaSelectionGroup(for: .audible) {
                guard self.isCurrentGeneration(expectedGeneration) else { return }
                let selected = item.currentMediaSelection.selectedMediaOption(in: audioGroup)
                let assetAudioTracks = (try? await item.asset.loadTracks(withMediaType: .audio)) ?? []
                var trackChannelsByIndex: [Int: Int32] = [:]
                var trackChannelsByLang: [String: Int32] = [:]
                for (tIdx, aTrack) in assetAudioTracks.enumerated() {
                    if let descs = try? await aTrack.load(.formatDescriptions),
                       let desc = descs.first,
                       let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(desc)?.pointee,
                       asbd.mChannelsPerFrame > 0 {
                        let ch = Int32(clamping: asbd.mChannelsPerFrame)
                        trackChannelsByIndex[tIdx] = ch
                        if let lang = (try? await aTrack.load(.languageCode))?.lowercased(), !lang.isEmpty,
                           trackChannelsByLang[lang] == nil {
                            trackChannelsByLang[lang] = ch
                        }
                    }
                }
                var selectedItemChannels: Int32 = 0
                if let enabledAudio = item.tracks.first(where: { $0.isEnabled && $0.assetTrack?.mediaType == .audio }),
                   let aTrack = enabledAudio.assetTrack,
                   let descs = try? await aTrack.load(.formatDescriptions),
                   let desc = descs.first,
                   let asbd = CMAudioFormatDescriptionGetStreamBasicDescription(desc)?.pointee,
                   asbd.mChannelsPerFrame > 0 {
                    selectedItemChannels = Int32(clamping: asbd.mChannelsPerFrame)
                }
                guard self.isCurrentGeneration(expectedGeneration) else { return }
                var audioRoles: [String: String] = [:]
                for (idx, opt) in audioGroup.options.enumerated() {
                    let bcp47Lang = opt.extendedLanguageTag ?? opt.locale?.identifier ?? ""
                    let optLang = (opt.extendedLanguageTag ?? opt.locale?.language.languageCode?.identifier ?? "").lowercased()
                    let baseLang = optLang.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init) ?? ""
                    let resolvedChannels: Int32
                    if assetAudioTracks.count == audioGroup.options.count, let byIdx = trackChannelsByIndex[idx] {
                        resolvedChannels = byIdx
                    } else if !optLang.isEmpty, let byLang = trackChannelsByLang[optLang] ?? trackChannelsByLang[baseLang] {
                        resolvedChannels = byLang
                    } else if opt == selected, selectedItemChannels > 0 {
                        resolvedChannels = selectedItemChannels
                    } else {
                        resolvedChannels = 0
                    }
                    let trackId = "av:audio:\(idx)"
                    if opt.hasMediaCharacteristic(.describesVideoForAccessibility) {
                        audioRoles[trackId] = "descriptive"
                    }
                    audioOpts.append(
                        AppleModelBuilders.shared.makeMediaTrackOption(
                            groupIndex: 0,
                            trackIndex: Int32(idx),
                            label: opt.displayName,
                            language: bcp47Lang,
                            isSelected: opt == selected,
                            trackType: 1,
                            rawLabel: opt.displayName,
                            channelCount: resolvedChannels,
                            mimeType: "",
                            isDefault: opt == audioGroup.defaultOption,
                            trackId: trackId,
                            isForced: false,
                            isHearingImpaired: false
                        )
                    )
                }
                self.stateLock.lock()
                if self.openGeneration == expectedGeneration {
                    self.avAudioRoleByTrackId = audioRoles
                }
                self.stateLock.unlock()
            }
            if let textGroup = try? await item.asset.loadMediaSelectionGroup(for: .legible) {
                guard self.isCurrentGeneration(expectedGeneration) else { return }
                let selected = item.currentMediaSelection.selectedMediaOption(in: textGroup)
                for (idx, opt) in textGroup.options.enumerated() {
                    let bcp47Lang = opt.extendedLanguageTag ?? opt.locale?.identifier ?? ""
                    let isForced = opt.hasMediaCharacteristic(.containsOnlyForcedSubtitles)
                    let isHearingImpaired = opt.hasMediaCharacteristic(.describesMusicAndSoundForAccessibility)
                        || opt.hasMediaCharacteristic(.transcribesSpokenDialogForAccessibility)
                    subOpts.append(
                        AppleModelBuilders.shared.makeMediaTrackOption(
                            groupIndex: 1,
                            trackIndex: Int32(idx),
                            label: opt.displayName,
                            language: bcp47Lang,
                            isSelected: opt == selected,
                            trackType: 3,
                            rawLabel: opt.displayName,
                            channelCount: 0,
                            mimeType: "",
                            isDefault: opt == textGroup.defaultOption,
                            trackId: "av:sub:\(idx)",
                            isForced: isForced,
                            isHearingImpaired: isHearingImpaired
                        )
                    )
                }
            }
            guard self.isCurrentGeneration(expectedGeneration) else { return }
            self.engine?.updateSlotTracks(slotId: self.slotId, audioTracks: audioOpts, subtitleTracks: subOpts)
        }
    }

    func selectAvPlayerTrack(type: TrackType, trackId: String?) {
        let gen = currentOpenGeneration()
        let char: AVMediaCharacteristic = type == .audio ? .audible : .legible
        Task { @MainActor [weak self] in
            guard let self, self.isCurrentGeneration(gen),
                  let item = self.currentAvPlayerRef()?.currentItem,
                  let group = try? await item.asset.loadMediaSelectionGroup(for: char),
                  self.isCurrentGeneration(gen) else { return }
            guard let trackId, !trackId.isEmpty,
                  let idxStr = trackId.split(separator: ":").last,
                  let idx = Int(idxStr),
                  idx >= 0 && idx < group.options.count else {
                item.select(nil, in: group)
                self.refreshAvTracks(item: item, expectedGeneration: gen)
                return
            }
            item.select(group.options[idx], in: group)
            self.refreshAvTracks(item: item, expectedGeneration: gen)
        }
    }

    func applyDisplayCriteriaAfrIfNeeded(
        fps: Float,
        hdrFormat: String,
        width: Int32 = 1920,
        height: Int32 = 1080,
        expectedGeneration: UInt64,
        sourceDescription: CMVideoFormatDescription? = nil
    ) {
        #if os(tvOS)
        guard slotId == 0 else { return }
        stateLock.lock()
        let cfg = currentConfig
        stateLock.unlock()
        guard isCurrentGeneration(expectedGeneration) else { return }
        let scope = engine?.afrScopeProvider?()
        // tvOS AVDisplayManager delegates QMS/seamless switching policy to the OS itself;
        // both `.seamlessOnly` (synced from Android TV) and `.alwaysMatch` enable Match Frame Rate.
        guard let cfg, cfg.engineConfig.afrMode != .off, !cfg.isMultiView,
              !(scope == .vodOnly && cfg.isLive), !(scope == .liveOnly && !cfg.isLive),
              fps.isFinite, fps > 1.0, fps < 1000 else {
            clearDisplayCriteriaAfrIfNeeded(expectedGeneration: expectedGeneration)
            return
        }

        let primaries: CFString
        let transfer: CFString
        let matrix: CFString
        let normalizedHdr = hdrFormat.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if normalizedHdr.contains("dolby") && sourceDescription == nil {
            // libmpv has no Dolby Vision sample description. A synthetic PQ
            // description would incorrectly force HDR10. Return control to tvOS.
            clearDisplayCriteriaAfrIfNeeded(expectedGeneration: expectedGeneration)
            return
        }
        if normalizedHdr == "hlg" || normalizedHdr.contains("hlg") {
            primaries = kCMFormatDescriptionColorPrimaries_ITU_R_2020
            transfer = kCMFormatDescriptionTransferFunction_ITU_R_2100_HLG
            matrix = kCMFormatDescriptionYCbCrMatrix_ITU_R_2020
        } else if normalizedHdr == "hdr10"
            || normalizedHdr == "hdr10+"
            || normalizedHdr == "hdr"
            || normalizedHdr.contains("hdr10") {
            primaries = kCMFormatDescriptionColorPrimaries_ITU_R_2020
            transfer = kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ
            matrix = kCMFormatDescriptionYCbCrMatrix_ITU_R_2020
        } else {
            primaries = kCMFormatDescriptionColorPrimaries_ITU_R_709_2
            transfer = kCMFormatDescriptionTransferFunction_ITU_R_709_2
            matrix = kCMFormatDescriptionYCbCrMatrix_ITU_R_709_2
        }

        let extDict: [CFString: Any] = [
            kCMFormatDescriptionExtension_ColorPrimaries: primaries,
            kCMFormatDescriptionExtension_TransferFunction: transfer,
            kCMFormatDescriptionExtension_YCbCrMatrix: matrix,
        ]
        var formatDesc = sourceDescription
        if formatDesc == nil {
            let status = CMVideoFormatDescriptionCreate(
                allocator: kCFAllocatorDefault,
                codecType: kCMVideoCodecType_HEVC,
                width: max(width, 1),
                height: max(height, 1),
                extensions: extDict as CFDictionary,
                formatDescriptionOut: &formatDesc
            )
            guard status == noErr else { return }
        }
        guard let desc = formatDesc else { return }

        // M149: Cache last applied AFR key so identical rate/dynamic range never triggers a redundant HDMI mode switch.
        let afrKey = "\(Int32((fps * 100.0).rounded()))|\(normalizedHdr)|\(width)x\(height)"
        stateLock.lock()
        guard openGeneration == expectedGeneration else { stateLock.unlock(); return }
        let expectedGen = expectedGeneration
        if lastAppliedAfrKey == afrKey {
            pendingAfr = nil
            stateLock.unlock()
            return
        }
        if pendingAfr?.generation == expectedGen && pendingAfr?.key == afrKey {
            stateLock.unlock()
            return
        }
        pendingAfr = (expectedGen, afrKey)
        stateLock.unlock()
        let switchDelayMs = max(0, Int(engine?.afrSwitchDelayMsProvider?() ?? 0))
        Self.runOnMainAsync { [weak self] in
            guard let self, self.isCurrentGeneration(expectedGen) else { return }
            let applyCriteria = {
                self.stateLock.lock()
                guard self.openGeneration == expectedGen, self.pendingAfr?.generation == expectedGen,
                      self.pendingAfr?.key == afrKey else {
                    self.stateLock.unlock()
                    return
                }
                self.pendingAfr = nil
                self.stateLock.unlock()
                guard let window = UIApplication.shared.connectedScenes
                    .compactMap({ $0 as? UIWindowScene })
                    .flatMap({ $0.windows })
                    .first(where: { $0.isKeyWindow }) else { return }
                window.avDisplayManager.preferredDisplayCriteria = AVDisplayCriteria(
                    refreshRate: fps,
                    formatDescription: desc
                )
                self.stateLock.lock()
                if self.openGeneration == expectedGen { self.lastAppliedAfrKey = afrKey }
                self.stateLock.unlock()
            }
            if switchDelayMs > 0 {
                DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(switchDelayMs), execute: applyCriteria)
            } else {
                applyCriteria()
            }
        }
        #else
        _ = (fps, hdrFormat, width, height)
        #endif
    }

    func clearDisplayCriteriaAfrIfNeeded(expectedGeneration: UInt64? = nil) {
        #if os(tvOS)
        guard cachedSlotId == 0 else { return }
        stateLock.lock()
        if let expectedGeneration, expectedGeneration != openGeneration {
            stateLock.unlock()
            return
        }
        let hadCriteria = lastAppliedAfrKey != nil || pendingAfr != nil
        lastAppliedAfrKey = nil
        pendingAfr = nil
        stateLock.unlock()
        guard hadCriteria else { return }
        Self.runOnMainAsync { [weak self] in
            if let self, let expectedGeneration, !self.isCurrentGeneration(expectedGeneration) { return }
            for scene in UIApplication.shared.connectedScenes {
                guard let ws = scene as? UIWindowScene else { continue }
                for window in ws.windows {
                    window.avDisplayManager.preferredDisplayCriteria = nil
                }
            }
        }
        #endif
    }

    static func videoGravity(for mode: VideoAspectMode) -> AVLayerVideoGravity {
        switch mode {
        case .fill: return .resizeAspectFill
        case .ratio169, .ratio43: return .resize
        default: return .resizeAspect
        }
    }
}
