import Foundation
import AVFoundation
import AVKit
import UIKit
import SwiftUI
import DialbirdCore
#if canImport(Libmpv)
import Libmpv
#endif

/// Backing metal surface view hosted inside SwiftUI slots (`VideoSlotSurface`) so both `MPVKit`
/// (`CAMetalLayer`) and `AVPlayer` (`AVPlayerLayer`) attach and resize cleanly on iOS, iPadOS, and tvOS.
final class AppleVideoSurfaceView: UIView {
    override class var layerClass: AnyClass { CAMetalLayer.self }

    var metalLayer: CAMetalLayer {
        // Guaranteed by `layerClass`.
        // swiftlint:disable:next force_cast
        layer as! CAMetalLayer
    }

    let avPlayerLayer = AVPlayerLayer()

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        avPlayerLayer.backgroundColor = UIColor.black.cgColor
        avPlayerLayer.videoGravity = .resizeAspect
        avPlayerLayer.isHidden = true
        layer.addSublayer(avPlayerLayer)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let scale = window?.screen.scale ?? 1.0
        metalLayer.contentsScale = scale
        metalLayer.drawableSize = CGSize(
            width: max(1, bounds.width * scale),
            height: max(1, bounds.height * scale)
        )
        avPlayerLayer.frame = bounds
    }
}

/// SwiftUI view binding a concrete `ApplePlaybackEngine` slot ID (`0` = primary/fullscreen, `0...3` = Multi-View, `10` = Guide preview).
struct VideoSlotSurface: UIViewRepresentable {
    let slotId: Int
    let engine: ApplePlaybackEngine
    let aspectMode: VideoAspectMode

    func makeUIView(context: Context) -> AppleVideoSurfaceView {
        let view = AppleVideoSurfaceView()
        engine.attachSurface(view, forSlotId: Int32(slotId), aspectMode: aspectMode)
        return view
    }

    func updateUIView(_ uiView: AppleVideoSurfaceView, context: Context) {
        engine.attachSurface(uiView, forSlotId: Int32(slotId), aspectMode: aspectMode)
    }

    static func dismantleUIView(_ uiView: AppleVideoSurfaceView, coordinator: ()) {
        uiView.avPlayerLayer.player = nil
    }
}

/// Hybrid Apple playback engine combining:
/// - `MPVKit` (`libmpv` + Metal `gpu-next` + `videotoolbox` / software fallback) for MPEG-TS, MKV, AC3/EAC3/DTS, custom headers, and Multi-View tiles
/// - `AVPlayer` (`AVURLAsset` + `AVPictureInPictureController` + AirPlay 2) for clean HLS `.m3u8` / progressive MP4 playback on iOS/iPadOS/tvOS
final class ApplePlaybackEngine: ApplePlaybackEngineBase {
    private let handlesLock = NSLock()
    private var handles: [Int32: ApplePlayerSlotHandle] = [:]
    private var surfaceRefs: [Int32: AppleVideoSurfaceView] = [:]
    private var surfaceLock = NSLock()
    private var focusedAudioSlotId: Int32 = 0
    private var backgroundAudioOnly: Bool = false
    private var captionOffsetMs: Int64 = 0
    private var audioSyncOffsetMs: Int32 = 0
    private var loudnessMode: BroadcastLoudnessMode = .off

    override init() {
        super.init()
    }

    override func acquireSlot(slotId: Int32) -> PlayerSlotHandle {
        handlesLock.lock()
        if let existing = handles[slotId] {
            handlesLock.unlock()
            return existing
        }
        let created = ApplePlayerSlotHandle(slotId: slotId, engine: self)
        handles[slotId] = created
        handlesLock.unlock()
        return created
    }

    override func releaseSlot(slotId: Int32) {
        handlesLock.lock()
        let existing = handles.removeValue(forKey: slotId)
        handlesLock.unlock()
        existing?.teardown()
        removeSlotState(slotId: slotId)
        notifyPoolChanged()
        notifyPlaybackActivityChanged()
    }

    override func supportsSoftwareVideoDecoder() -> Bool {
        #if canImport(Libmpv)
        return true
        #else
        return false
        #endif
    }

    override func supportsSoftwareVideoOrAudioDecoding() -> Bool {
        #if canImport(Libmpv)
        return true
        #else
        return false
        #endif
    }

    override func supportsJellyfinFfmpegAudio() -> Bool {
        #if canImport(Libmpv)
        return true
        #else
        return false
        #endif
    }

    override func recommendedMaxMultiViewSlots() -> Int32 {
        #if os(tvOS)
        return 4
        #else
        return UIDevice.current.userInterfaceIdiom == .pad ? 4 : 2
        #endif
    }

    override func setBackgroundAudioOnly(enabled: Bool) {
        backgroundAudioOnly = enabled
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setBackgroundAudioOnly(enabled) }
    }

    override func setFocusedAudioSlot(slotId: Int32) {
        focusedAudioSlotId = slotId
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        for handle in copy {
            handle.setVolume(volume: handle.slotId == slotId ? 1.0 : 0.0)
        }
    }

    override func updateCaptionOffsetMs(offsetMs: Int64) {
        captionOffsetMs = offsetMs
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setSubtitleDelayMs(offsetMs) }
    }

    override func updateAudioSyncOffsetMs(offsetMs: Int32) {
        audioSyncOffsetMs = offsetMs
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setAudioDelayMs(delayMs: Int64(offsetMs)) }
    }

    override func updateBroadcastLoudnessMode(mode: BroadcastLoudnessMode) {
        loudnessMode = mode
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setLoudnessMode(mode: mode) }
    }

    override func applyLiveSettings(slotId: Int32, config: PlayerEngineConfig, aspectMode: VideoAspectMode) {
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        handle?.applyAspectMode(aspectMode)
        handle?.setAudioDelayMs(delayMs: Int64(config.audioSyncOffsetMs))
        handle?.setLoudnessMode(mode: config.broadcastLoudnessMode)
        handle?.setVideoDecoderOverride(mode: config.videoDecoderMode)
    }

    func attachSurface(_ view: AppleVideoSurfaceView, forSlotId slotId: Int32, aspectMode: VideoAspectMode) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.surfaceLock.lock()
            self.surfaceRefs[slotId] = view
            self.surfaceLock.unlock()

            self.handlesLock.lock()
            let handle = self.handles[slotId]
            self.handlesLock.unlock()
            handle?.bindSurface(view, aspectMode: aspectMode)
        }
    }

    fileprivate func currentSurface(forSlotId slotId: Int32) -> AppleVideoSurfaceView? {
        surfaceLock.lock()
        defer { surfaceLock.unlock() }
        return surfaceRefs[slotId]
    }
}

/// Concrete [ApplePlayerSlotHandleBase] driving AVPlayer or Libmpv for a single playback slot.
final class ApplePlayerSlotHandle: ApplePlayerSlotHandleBase {
    private enum Backend {
        case none
        case avPlayer
        case mpv
    }

    private weak var engine: ApplePlaybackEngine?
    private let stateQueue = DispatchQueue(label: "com.dialbird.player.slot", qos: .userInitiated)
    private var backend: Backend = .none
    private var currentConfig: SlotPlaybackConfig?
    private var currentUrl: String = ""
    private var currentVolume: Float = 1.0
    private var currentSpeed: Float = 1.0
    private var currentAudioDelayMs: Int64 = 0
    private var currentSubtitleDelayMs: Int64 = 0
    private var currentAspectMode: VideoAspectMode = .fit
    private var currentDecoderOverride: VideoDecoderMode?
    private var currentLoudnessMode: BroadcastLoudnessMode = .off
    private weak var boundSurface: AppleVideoSurfaceView?

    // AVPlayer backend state
    private var avPlayer: AVPlayer?
    private var statusObserver: NSKeyValueObservation?
    private var rateObserver: NSKeyValueObservation?
    private var endObserver: NSObjectProtocol?
    private var errorObserver: NSObjectProtocol?

    // Libmpv backend state
    #if canImport(Libmpv)
    private var mpvHandle: OpaquePointer?
    private var mpvEventLoopRunning = false
    #endif

    init(slotId: Int32, engine: ApplePlaybackEngine) {
        self.engine = engine
        super.init(slotId: slotId)
    }

    deinit {
        teardown()
    }

    override func openResolvedStream(resolved: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
        currentConfig = config
        currentUrl = resolved.url
        currentAspectMode = config.aspectMode
        currentDecoderOverride = config.videoDecoderOverride
        currentLoudnessMode = config.loudnessMode

        engine?.initOrUpdateSlotOpening(slotId: slotId, config: config, streamUrl: resolved.url)
        engine?.notifyPoolChanged()
        engine?.notifyPlaybackActivityChanged()

        guard !resolved.url.isEmpty, let url = URL(string: resolved.url) else {
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: .unavailable,
                localizedMessage: "Empty or invalid stream URL",
                httpStatusCode: nil,
                transportErrorMessage: "Invalid stream URL",
                isBehindLiveWindow: false,
                isUnrecognizedFormat: true,
                isAudioDecoderError: false,
                isDecoderFailure: false,
                isCodecResourceExhausted: false
            )
            return
        }

        let headers = buildRequestHeaders(resolved: resolved)
        configureAudioSessionIfNeeded(isPrimarySlot: !config.isMultiView)

        let preferMpv = shouldUseMpvBackend(url: url, config: config)
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            let surface = self.boundSurface ?? self.engine?.currentSurface(forSlotId: self.slotId)
            self.boundSurface = surface
            if preferMpv {
                self.startMpv(url: url, headers: headers, config: config, surface: surface)
            } else {
                self.startAvPlayer(url: url, headers: headers, config: config, surface: surface)
            }
        }
    }

    func bindSurface(_ surface: AppleVideoSurfaceView, aspectMode: VideoAspectMode) {
        let hadSurface = (boundSurface === surface)
        boundSurface = surface
        currentAspectMode = aspectMode
        switch backend {
        case .avPlayer:
            surface.avPlayerLayer.isHidden = false
            surface.avPlayerLayer.player = avPlayer
            surface.avPlayerLayer.videoGravity = Self.videoGravity(for: aspectMode)
        case .mpv:
            surface.avPlayerLayer.isHidden = true
            surface.avPlayerLayer.player = nil
            #if canImport(Libmpv)
            if !hadSurface, let mpv = mpvHandle, let url = URL(string: currentUrl), let cfg = currentConfig {
                var wid = Int64(bitPattern: Unmanaged.passUnretained(surface.metalLayer).toOpaque())
                let err = mpv_set_property(mpv, "wid", MPV_FORMAT_INT64, &wid)
                if err < 0 {
                    startMpv(url: url, headers: [:], config: cfg, surface: surface)
                    return
                }
            }
            if let mpv = mpvHandle {
                applyMpvAspect(mpv, aspectMode: aspectMode)
            }
            #endif
        case .none:
            break
        }
    }

    func applyAspectMode(_ mode: VideoAspectMode) {
        currentAspectMode = mode
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.boundSurface?.avPlayerLayer.videoGravity = Self.videoGravity(for: mode)
            #if canImport(Libmpv)
            if let mpv = self.mpvHandle {
                self.applyMpvAspect(mpv, aspectMode: mode)
            }
            #endif
        }
    }

    func setBackgroundAudioOnly(_ enabled: Bool) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if enabled {
                self.boundSurface?.avPlayerLayer.player = nil
            } else if self.backend == .avPlayer {
                self.boundSurface?.avPlayerLayer.player = self.avPlayer
            }
        }
    }

    func setSubtitleDelayMs(_ offsetMs: Int64) {
        currentSubtitleDelayMs = offsetMs
        #if canImport(Libmpv)
        if backend == .mpv, let mpv = mpvHandle {
            let seconds = Double(offsetMs) / 1000.0
            mpv_set_option_string(mpv, "sub-delay", String(format: "%.3f", seconds))
        }
        #endif
    }

    override func play() {
        switch backend {
        case .avPlayer:
            DispatchQueue.main.async { [weak self] in
                self?.avPlayer?.playImmediately(atRate: self?.currentSpeed ?? 1.0)
            }
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                var pauseFlag: Int32 = 0
                mpv_set_property(mpv, "pause", MPV_FORMAT_FLAG, &pauseFlag)
            }
            #endif
        case .none:
            break
        }
        engine?.updateSlotPlayWhenReady(slotId: slotId, playWhenReady: true, isPlaying: true)
    }

    override func pause() {
        switch backend {
        case .avPlayer:
            DispatchQueue.main.async { [weak self] in
                self?.avPlayer?.pause()
            }
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                var pauseFlag: Int32 = 1
                mpv_set_property(mpv, "pause", MPV_FORMAT_FLAG, &pauseFlag)
            }
            #endif
        case .none:
            break
        }
        engine?.updateSlotPlayWhenReady(slotId: slotId, playWhenReady: false, isPlaying: false)
    }

    override func setPlayWhenReady(playWhenReady: Bool) {
        if playWhenReady { play() } else { pause() }
    }

    override func seekTo(positionMs: Int64) {
        let sec = Double(max(0, positionMs)) / 1000.0
        switch backend {
        case .avPlayer:
            let time = CMTime(seconds: sec, preferredTimescale: 1000)
            DispatchQueue.main.async { [weak self] in
                self?.avPlayer?.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero)
            }
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                let secStr = String(format: "%.3f", sec)
                mpvCommand(mpv, args: ["seek", secStr, "absolute"])
            }
            #endif
        case .none:
            break
        }
    }

    override func stop() {
        stop(clearItems: true)
    }

    override func stop(clearItems: Bool) {
        _ = clearItems
        teardownBackends()
        engine?.updateSlotPlaybackStatus(
            slotId: slotId,
            status: .idle,
            isPlaying: false,
            isBuffering: false,
            isConnecting: false
        )
        engine?.notifyPlaybackActivityChanged()
    }

    func teardown() {
        teardownBackends()
    }

    override func setVolume(volume: Float) {
        currentVolume = volume
        switch backend {
        case .avPlayer:
            DispatchQueue.main.async { [weak self] in
                self?.avPlayer?.volume = volume
            }
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                var pct = Double(max(0, min(1, volume)) * 100.0)
                mpv_set_property(mpv, "volume", MPV_FORMAT_DOUBLE, &pct)
            }
            #endif
        case .none:
            break
        }
    }

    override func setPlaybackSpeed(speed: Float) {
        currentSpeed = speed
        switch backend {
        case .avPlayer:
            DispatchQueue.main.async { [weak self] in
                guard let self, let player = self.avPlayer, player.rate != 0 else { return }
                player.rate = speed
            }
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                var sp = Double(speed)
                mpv_set_property(mpv, "speed", MPV_FORMAT_DOUBLE, &sp)
            }
            #endif
        case .none:
            break
        }
    }

    override func setAudioDelayMs(delayMs: Int64) {
        currentAudioDelayMs = delayMs
        #if canImport(Libmpv)
        if backend == .mpv, let mpv = mpvHandle {
            var sec = Double(delayMs) / 1000.0
            mpv_set_property(mpv, "audio-delay", MPV_FORMAT_DOUBLE, &sec)
        }
        #endif
    }

    override func setLoudnessMode(mode: BroadcastLoudnessMode) {
        currentLoudnessMode = mode
        #if canImport(Libmpv)
        if backend == .mpv, let mpv = mpvHandle {
            let filter: String
            switch mode {
            case .off: filter = ""
            case .standard: filter = "lavfi=[loudnorm=I=-16:TP=-1.5:LRA=11]"
            case .speech: filter = "lavfi=[dynaudnorm=f=150:g=15]"
            case .night: filter = "lavfi=[acompressor=threshold=-18dB:ratio=4:attack=20:release=250]"
            default: filter = ""
            }
            mpv_set_option_string(mpv, "af", filter)
        }
        #endif
    }

    override func selectTrack(type: TrackType, trackId: String?) {
        switch backend {
        case .avPlayer:
            selectAvPlayerTrack(type: type, trackId: trackId)
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                let prop = type == .audio ? "aid" : "sid"
                let val = (trackId?.isEmpty == false) ? (trackId ?? "auto") : "no"
                mpv_set_property_string(mpv, prop, val)
                refreshMpvTracks(mpv)
            }
            #endif
        case .none:
            break
        }
    }

    override func setVideoDecoderOverride(mode: VideoDecoderMode?) {
        currentDecoderOverride = mode
        #if canImport(Libmpv)
        if backend == .mpv, let mpv = mpvHandle {
            mpv_set_property_string(mpv, "hwdec", mode == .software ? "no" : "videotoolbox")
        }
        #endif
    }

    override func snapshotDiagnostics() -> StreamDiagnosticsSnapshot {
        let st = engine?.slotState(slotId: slotId)
        let decoderLabel: String
        if backend == .avPlayer {
            decoderLabel = "AVPlayer (VideoToolbox)"
        } else if currentDecoderOverride == .software {
            decoderLabel = "MPVKit (Software FFmpeg)"
        } else {
            decoderLabel = "MPVKit (Metal + VideoToolbox)"
        }
        return AppleModelBuilders.shared.makeDiagnosticsSnapshot(
            videoWidth: st?.videoWidth ?? 0,
            videoHeight: st?.videoHeight ?? 0,
            frameRate: st?.videoFpsFloat ?? 0,
            videoMime: "",
            videoCodec: backend == .avPlayer ? "HLS/AVFoundation" : "libmpv",
            videoBitrateKbps: 0,
            audioMime: "",
            audioChannels: 2,
            audioSampleRateHz: 48000,
            bufferedDurationMs: bufferedPositionMs(),
            droppedFrames: 0,
            decoderMode: decoderLabel,
            isLive: currentConfig?.isLive ?? true,
            playbackSpeed: currentSpeed,
            hdrFormat: st?.hdrFormat ?? "SDR"
        )
    }

    override func currentPositionMs() -> KotlinLong? {
        switch backend {
        case .avPlayer:
            guard let player = avPlayer else { return nil }
            let sec = CMTimeGetSeconds(player.currentTime())
            guard sec.isFinite && sec >= 0 else { return nil }
            return KotlinLong(value: Int64(sec * 1000.0))
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                var sec: Double = 0
                if mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, &sec) >= 0, sec.isFinite {
                    return KotlinLong(value: Int64(sec * 1000.0))
                }
            }
            #endif
            return nil
        case .none:
            return nil
        }
    }

    override func durationMs() -> KotlinLong? {
        switch backend {
        case .avPlayer:
            guard let item = avPlayer?.currentItem else { return nil }
            let sec = CMTimeGetSeconds(item.duration)
            guard sec.isFinite && sec > 0 else { return nil }
            return KotlinLong(value: Int64(sec * 1000.0))
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                var sec: Double = 0
                if mpv_get_property(mpv, "duration", MPV_FORMAT_DOUBLE, &sec) >= 0, sec.isFinite && sec > 0 {
                    return KotlinLong(value: Int64(sec * 1000.0))
                }
            }
            #endif
            return nil
        case .none:
            return nil
        }
    }

    override func bufferedPositionMs() -> Int64 {
        switch backend {
        case .avPlayer:
            guard let range = avPlayer?.currentItem?.loadedTimeRanges.first?.timeRangeValue else { return 0 }
            let endSec = CMTimeGetSeconds(CMTimeAdd(range.start, range.duration))
            return endSec.isFinite ? Int64(endSec * 1000.0) : 0
        case .mpv:
            #if canImport(Libmpv)
            if let mpv = mpvHandle {
                var sec: Double = 0
                if mpv_get_property(mpv, "demuxer-cache-duration", MPV_FORMAT_DOUBLE, &sec) >= 0, sec.isFinite {
                    return Int64(sec * 1000.0)
                }
            }
            #endif
            return 0
        case .none:
            return 0
        }
    }

    override func currentLiveOffsetMs() -> KotlinLong? { nil }
    override func liveBehindOffsetMs() -> Int64 { 0 }

    override func jumpToLiveEdge() -> Bool {
        guard let dur = durationMs()?.int64Value, dur > 0 else { return true }
        seekTo(positionMs: max(0, dur - 1500))
        return true
    }

    override func resetRetryFlags() { engine?.resetSlotRetryFlags(slotId: slotId) }
    override func markFormatFlipAttempted() { engine?.markSlotFormatFlipAttempted(slotId: slotId) }
    override func markAudioExtensionRetryAttempted() { engine?.markSlotAudioExtensionRetryAttempted(slotId: slotId) }
    override func markCodecRetryAttempted() { engine?.markSlotCodecRetryAttempted(slotId: slotId) }
    override func markJellyfinTranscodeFallbackAttempted() { engine?.markSlotJellyfinTranscodeFallbackAttempted(slotId: slotId) }
    override func ownsCapacityLease() -> Bool { true }

    // MARK: - Backend Selection & Setup

    private func shouldUseMpvBackend(url: URL, config: SlotPlaybackConfig) -> Bool {
        #if !canImport(Libmpv)
        return false
        #else
        if config.videoDecoderOverride == .software || config.isMultiView || config.preferExtensionAudio {
            return true
        }
        if config.forcedFormat == .progressiveTs || config.forcedFormat == .dash {
            return true
        }
        let lower = url.absoluteString.lowercased()
        if lower.contains(".m3u8") || config.forcedFormat == .hls {
            return false
        }
        // Raw MPEG-TS / MKV / Matroska / Samba-staged TS / generic IPTV transport streams route to MPVKit.
        return true
        #endif
    }

    private func buildRequestHeaders(resolved: ResolvedPlaybackRequest) -> [String: String] {
        var headers: [String: String] = [:]
        for (k, v) in resolved.headers {
            headers[k] = v
        }
        if !resolved.userAgent.isEmpty {
            headers["User-Agent"] = resolved.userAgent
        }
        return headers
    }

    private func startAvPlayer(
        url: URL,
        headers: [String: String],
        config: SlotPlaybackConfig,
        surface: AppleVideoSurfaceView?
    ) {
        teardownBackends()
        backend = .avPlayer

        var options: [String: Any] = [:]
        if !headers.isEmpty {
            options["AVURLAssetHTTPHeaderFieldsKey"] = headers
        }
        let asset = AVURLAsset(url: url, options: options)
        let item = AVPlayerItem(asset: asset)
        let player = AVPlayer(playerItem: item)
        player.volume = config.isMultiView ? 0.0 : currentVolume
        player.allowsExternalPlayback = !config.isMultiView

        surface?.avPlayerLayer.isHidden = false
        surface?.avPlayerLayer.player = player
        surface?.avPlayerLayer.videoGravity = Self.videoGravity(for: currentAspectMode)

        statusObserver = item.observe(\.status, options: [.new]) { [weak self] item, _ in
            self?.handleAvItemStatusChange(item)
        }
        rateObserver = player.observe(\.timeControlStatus, options: [.new]) { [weak self] player, _ in
            guard let self else { return }
            let playing = player.timeControlStatus == .playing
            let buffering = player.timeControlStatus == .waitingToPlayAtSpecifiedRate
            self.engine?.updateSlotPlaybackStatus(
                slotId: self.slotId,
                status: playing ? .ready : (buffering ? .buffering : .ready),
                isPlaying: playing,
                isBuffering: buffering,
                isConnecting: false
            )
            if playing {
                self.engine?.updateSlotFirstFrame(slotId: self.slotId, streamUrl: self.currentUrl)
            }
        }
        endObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemDidPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] _ in
            guard let self else { return }
            self.engine?.notifyStreamEnded(slotId: self.slotId)
        }
        errorObserver = NotificationCenter.default.addObserver(
            forName: .AVPlayerItemFailedToPlayToEndTime,
            object: item,
            queue: .main
        ) { [weak self] note in
            let err = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? NSError
            self?.reportAvError(err)
        }

        avPlayer = player
        if let startMs = config.startPositionMs?.int64Value, startMs > 0 {
            let t = CMTime(seconds: Double(startMs) / 1000.0, preferredTimescale: 1000)
            player.seek(to: t)
        }
        if config.playWhenReady {
            player.playImmediately(atRate: currentSpeed)
        }
    }

    private func handleAvItemStatusChange(_ item: AVPlayerItem) {
        switch item.status {
        case .readyToPlay:
            let size = item.presentationSize
            if size.width > 0 && size.height > 0 {
                engine?.updateSlotVideoFormat(
                    slotId: slotId,
                    width: Int32(size.width),
                    height: Int32(size.height),
                    fps: 30,
                    fpsFloat: 30,
                    displayAspectRatio: Float(size.width / size.height),
                    hdrFormat: "SDR"
                )
            }
            engine?.updateSlotSeekable(slotId: slotId, isSeekable: !item.seekableTimeRanges.isEmpty)
            refreshAvTracks(item: item)
            engine?.updateSlotPlaybackStatus(
                slotId: slotId,
                status: .ready,
                isPlaying: avPlayer?.rate ?? 0 > 0,
                isBuffering: false,
                isConnecting: false
            )
            engine?.updateSlotFirstFrame(slotId: slotId, streamUrl: currentUrl)
        case .failed:
            reportAvError(item.error as NSError?)
        default:
            break
        }
    }

    private func reportAvError(_ error: NSError?) {
        let httpStatus = extractHttpStatus(error: error)
        let msg = error?.localizedDescription ?? "Stream playback failed"
        engine?.emitSlotError(
            slotId: slotId,
            errorCode: httpStatus != nil ? .transportBlocked : .unavailable,
            localizedMessage: msg,
            httpStatusCode: httpStatus.map { KotlinInt(value: $0) },
            transportErrorMessage: msg,
            isBehindLiveWindow: false,
            isUnrecognizedFormat: (error?.domain == AVFoundationErrorDomain),
            isAudioDecoderError: false,
            isDecoderFailure: false,
            isCodecResourceExhausted: false
        )
    }

    private func extractHttpStatus(error: NSError?) -> Int32? {
        guard let error else { return nil }
        let desc = "\(error.localizedDescription) \(error.userInfo)"
        for code in [401, 403, 404, 429, 456, 500, 502, 503, 504] {
            if desc.contains("\(code)") {
                return Int32(code)
            }
        }
        return nil
    }

    private func refreshAvTracks(item: AVPlayerItem) {
        Task { @MainActor [weak self] in
            guard let self else { return }
            var audioOpts: [MediaTrackOption] = []
            var subOpts: [MediaTrackOption] = []
            if let audioGroup = try? await item.asset.loadMediaSelectionGroup(for: .audible) {
                let selected = item.currentMediaSelection.selectedMediaOption(in: audioGroup)
                for (idx, opt) in audioGroup.options.enumerated() {
                    audioOpts.append(
                        AppleModelBuilders.shared.makeMediaTrackOption(
                            groupIndex: 0,
                            trackIndex: Int32(idx),
                            label: opt.displayName,
                            language: opt.locale?.identifier ?? "",
                            isSelected: opt == selected,
                            trackType: 1,
                            rawLabel: opt.displayName,
                            channelCount: 2,
                            mimeType: "",
                            isDefault: idx == 0,
                            trackId: "av:audio:\(idx)"
                        )
                    )
                }
            }
            if let textGroup = try? await item.asset.loadMediaSelectionGroup(for: .legible) {
                let selected = item.currentMediaSelection.selectedMediaOption(in: textGroup)
                for (idx, opt) in textGroup.options.enumerated() {
                    subOpts.append(
                        AppleModelBuilders.shared.makeMediaTrackOption(
                            groupIndex: 1,
                            trackIndex: Int32(idx),
                            label: opt.displayName,
                            language: opt.locale?.identifier ?? "",
                            isSelected: opt == selected,
                            trackType: 3,
                            rawLabel: opt.displayName,
                            channelCount: 0,
                            mimeType: "",
                            isDefault: idx == 0,
                            trackId: "av:sub:\(idx)"
                        )
                    )
                }
            }
            self.engine?.updateSlotTracks(slotId: self.slotId, audioTracks: audioOpts, subtitleTracks: subOpts)
        }
    }

    private func selectAvPlayerTrack(type: TrackType, trackId: String?) {
        guard let item = avPlayer?.currentItem else { return }
        let char: AVMediaCharacteristic = type == .audio ? .audible : .legible
        Task { @MainActor [weak self] in
            guard let self, let group = try? await item.asset.loadMediaSelectionGroup(for: char) else { return }
            guard let trackId, !trackId.isEmpty,
                  let idxStr = trackId.split(separator: ":").last,
                  let idx = Int(idxStr),
                  idx >= 0 && idx < group.options.count else {
                item.select(nil, in: group)
                self.refreshAvTracks(item: item)
                return
            }
            item.select(group.options[idx], in: group)
            self.refreshAvTracks(item: item)
        }
    }

    private func startMpv(
        url: URL,
        headers: [String: String],
        config: SlotPlaybackConfig,
        surface: AppleVideoSurfaceView?
    ) {
        teardownBackends()
        #if canImport(Libmpv)
        backend = .mpv
        surface?.avPlayerLayer.isHidden = true
        surface?.avPlayerLayer.player = nil

        guard let mpv = mpv_create() else {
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
                isCodecResourceExhausted: true
            )
            return
        }

        if let surface {
            var wid = Int64(bitPattern: Unmanaged.passUnretained(surface.metalLayer).toOpaque())
            mpv_set_option(mpv, "wid", MPV_FORMAT_INT64, &wid)
        }
        mpv_set_option_string(mpv, "vo", "gpu-next")
        mpv_set_option_string(mpv, "hwdec", config.videoDecoderOverride == .software ? "no" : "videotoolbox")
        mpv_set_option_string(mpv, "keep-open", "yes")
        mpv_set_option_string(mpv, "tls-verify", "yes")
        if let ua = headers["User-Agent"], !ua.isEmpty {
            mpv_set_option_string(mpv, "user-agent", ua)
        }
        let extraHeaders = headers.filter { $0.key.lowercased() != "user-agent" }
            .map { "\($0.key): \($0.value)" }
            .joined(separator: ",")
        if !extraHeaders.isEmpty {
            mpv_set_option_string(mpv, "http-header-fields", extraHeaders)
        }
        if let startMs = config.startPositionMs?.int64Value, startMs > 0 {
            mpv_set_option_string(mpv, "start", String(format: "%.3f", Double(startMs) / 1000.0))
        }
        if !config.playWhenReady {
            mpv_set_option_string(mpv, "pause", "yes")
        }

        guard mpv_initialize(mpv) >= 0 else {
            mpv_terminate_destroy(mpv)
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
                isCodecResourceExhausted: true
            )
            return
        }

        mpvHandle = mpv
        applyMpvAspect(mpv, aspectMode: currentAspectMode)
        setVolume(volume: config.isMultiView ? 0.0 : currentVolume)
        setLoudnessMode(mode: currentLoudnessMode)
        startMpvEventLoop(mpv)
        mpvCommand(mpv, args: ["loadfile", url.absoluteString, "replace"])
        #else
        startAvPlayer(url: url, headers: headers, config: config, surface: surface)
        #endif
    }

    #if canImport(Libmpv)
    private func applyMpvAspect(_ mpv: OpaquePointer, aspectMode: VideoAspectMode) {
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

    private func mpvCommand(_ mpv: OpaquePointer, args: [String]) {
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

    private func startMpvEventLoop(_ mpv: OpaquePointer) {
        mpvEventLoopRunning = true
        mpv_observe_property(mpv, 1, "pause", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 2, "paused-for-cache", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 3, "width", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, 4, "height", MPV_FORMAT_INT64)
        mpv_observe_property(mpv, 5, "seekable", MPV_FORMAT_FLAG)
        mpv_observe_property(mpv, 6, "sub-text", MPV_FORMAT_STRING)

        stateQueue.async { [weak self] in
            while let self, self.mpvEventLoopRunning, let handle = self.mpvHandle {
                guard let event = mpv_wait_event(handle, 0.25) else { continue }
                let id = event.pointee.event_id
                switch id {
                case MPV_EVENT_NONE:
                    continue
                case MPV_EVENT_FILE_LOADED, MPV_EVENT_PLAYBACK_RESTART:
                    self.engine?.updateSlotPlaybackStatus(
                        slotId: self.slotId,
                        status: .ready,
                        isPlaying: true,
                        isBuffering: false,
                        isConnecting: false
                    )
                    self.engine?.updateSlotFirstFrame(slotId: self.slotId, streamUrl: self.currentUrl)
                    self.refreshMpvTracks(handle)
                case MPV_EVENT_END_FILE:
                    if event.pointee.error < 0 {
                        self.engine?.emitSlotError(
                            slotId: self.slotId,
                            errorCode: .unavailable,
                            localizedMessage: String(cString: mpv_error_string(event.pointee.error)),
                            httpStatusCode: nil,
                            transportErrorMessage: String(cString: mpv_error_string(event.pointee.error)),
                            isBehindLiveWindow: false,
                            isUnrecognizedFormat: false,
                            isAudioDecoderError: false,
                            isDecoderFailure: false,
                            isCodecResourceExhausted: false
                        )
                    } else {
                        self.engine?.notifyStreamEnded(slotId: self.slotId)
                    }
                case MPV_EVENT_PROPERTY_CHANGE:
                    self.handleMpvPropertyEvent(handle, event: event)
                case MPV_EVENT_SHUTDOWN:
                    self.mpvEventLoopRunning = false
                default:
                    break
                }
            }
        }
    }

    private func handleMpvPropertyEvent(_ mpv: OpaquePointer, event: UnsafePointer<mpv_event>) {
        guard let prop = event.pointee.data?.assumingMemoryBound(to: mpv_event_property.self).pointee,
              let namePtr = prop.name else { return }
        let name = String(cString: namePtr)
        switch name {
        case "paused-for-cache":
            let buffering = (prop.data?.assumingMemoryBound(to: Int32.self).pointee ?? 0) != 0
            engine?.updateSlotPlaybackStatus(
                slotId: slotId,
                status: buffering ? .buffering : .ready,
                isPlaying: !buffering,
                isBuffering: buffering,
                isConnecting: false
            )
        case "width", "height":
            var w: Int64 = 0
            var h: Int64 = 0
            mpv_get_property(mpv, "width", MPV_FORMAT_INT64, &w)
            mpv_get_property(mpv, "height", MPV_FORMAT_INT64, &h)
            if w > 0 && h > 0 {
                engine?.updateSlotVideoFormat(
                    slotId: slotId,
                    width: Int32(w),
                    height: Int32(h),
                    fps: 30,
                    fpsFloat: 30,
                    displayAspectRatio: Float(Double(w) / Double(h)),
                    hdrFormat: "SDR"
                )
            }
        case "seekable":
            let seekable = (prop.data?.assumingMemoryBound(to: Int32.self).pointee ?? 0) != 0
            engine?.updateSlotSeekable(slotId: slotId, isSeekable: seekable)
        case "sub-text":
            let textPtr = prop.data?.assumingMemoryBound(to: UnsafePointer<CChar>?.self).pointee
            let txt = textPtr.map { String(cString: $0) } ?? ""
            let cues = txt.isEmpty ? [] : [AppleModelBuilders.shared.makeTextCue(text: txt)]
            engine?.updateSlotCues(slotId: slotId, cues: cues)
        default:
            break
        }
    }

    private func refreshMpvTracks(_ mpv: OpaquePointer) {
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
                        channelCount: 2,
                        mimeType: codec,
                        isDefault: isDefault,
                        trackId: "\(idVal)"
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
                        trackId: "\(idVal)"
                    )
                )
            }
        }
        engine?.updateSlotTracks(slotId: slotId, audioTracks: audioOpts, subtitleTracks: subOpts)
    }

    private func mpvGetString(_ mpv: OpaquePointer, _ key: String) -> String? {
        guard let cStr = mpv_get_property_string(mpv, key) else { return nil }
        defer { mpv_free(cStr) }
        return String(cString: cStr)
    }

    private func mpvGetInt64(_ mpv: OpaquePointer, _ key: String) -> Int64 {
        var val: Int64 = 0
        mpv_get_property(mpv, key, MPV_FORMAT_INT64, &val)
        return val
    }

    private func mpvGetFlag(_ mpv: OpaquePointer, _ key: String) -> Bool {
        var val: Int32 = 0
        mpv_get_property(mpv, key, MPV_FORMAT_FLAG, &val)
        return val != 0
    }
    #endif

    private func teardownBackends() {
        backend = .none
        statusObserver?.invalidate()
        statusObserver = nil
        rateObserver?.invalidate()
        rateObserver = nil
        if let endObserver {
            NotificationCenter.default.removeObserver(endObserver)
            self.endObserver = nil
        }
        if let errorObserver {
            NotificationCenter.default.removeObserver(errorObserver)
            self.errorObserver = nil
        }
        DispatchQueue.main.async { [weak self] in
            self?.avPlayer?.pause()
            self?.avPlayer?.replaceCurrentItem(with: nil)
            self?.avPlayer = nil
            self?.boundSurface?.avPlayerLayer.player = nil
            self?.boundSurface?.avPlayerLayer.isHidden = true
        }
        #if canImport(Libmpv)
        mpvEventLoopRunning = false
        if let mpv = mpvHandle {
            mpvHandle = nil
            mpv_terminate_destroy(mpv)
        }
        #endif
    }

    private func configureAudioSessionIfNeeded(isPrimarySlot: Bool) {
        guard isPrimarySlot else { return }
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .moviePlayback, options: [.allowAirPlay])
        try? session.setActive(true)
    }

    private static func videoGravity(for mode: VideoAspectMode) -> AVLayerVideoGravity {
        switch mode {
        case .fill: return .resizeAspectFill
        default: return .resizeAspect
        }
    }
}
