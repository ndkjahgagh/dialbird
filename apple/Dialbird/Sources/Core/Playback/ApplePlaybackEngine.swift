import Foundation
import AVFoundation
import AVKit
import CoreMedia
import UIKit
import DialbirdCore
#if canImport(MediaPlayer)
import MediaPlayer
#endif
#if canImport(Libmpv)
import Libmpv
#elseif canImport(MPVKit)
import MPVKit
#endif

/// Hybrid Apple playback engine combining:
/// - `MPVKit` (`libmpv` + Metal/MoltenVK `gpu-next` + `videotoolbox` / software fallback) for MPEG-TS, MKV, AC3/EAC3/DTS, custom headers, and Multi-View tiles
/// - `AVPlayer` (`AVURLAsset` + `AVPictureInPictureController` + AirPlay 2) for clean HLS `.m3u8` / progressive MP4 playback on iOS/iPadOS/tvOS
final class ApplePlaybackEngine: ApplePlaybackEngineBase, @unchecked Sendable {
    let handlesLock = NSLock()
    var handles: [Int32: ApplePlayerSlotHandle] = [:]
    /// When the last stream of each provider account was closed. Released slots do not live long enough to know.
    private var closeTimes: [String: DispatchTime] = [:]
    // A sheet can temporarily present the same slot as the screen beneath it.
    // The engine keeps the render view alive but must not retain dismissed hosts.
    private final class SurfaceRef {
        weak var view: AppleVideoSurfaceView?
        init(_ view: AppleVideoSurfaceView) { self.view = view }
    }
    private var surfaceRefs: [Int32: [SurfaceRef]] = [:]
    private var slotRenderViews: [Int32: AppleSlotRenderView] = [:]
    private var surfaceLock = NSLock()
    private var _focusedAudioSlotId: Int32 = 0
    private var _singlePlayerVolume: Float = 1

    var singlePlayerVolume: Float {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return _singlePlayerVolume
    }
    private var _backgroundAudioOnly: Bool = false
    private var sceneSuspendsMpv = false

    var mpvVideoSuspended: Bool {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return sceneSuspendsMpv || _backgroundAudioOnly
    }

    // Stop Metal presentation before the background transition. AVPlayer PiP is
    // managed separately and must not be detached during inactive transitions.
    func setMpvSceneSuspended(_ suspended: Bool) {
        telemetryLock.lock()
        let changed = sceneSuspendsMpv != suspended && !_backgroundAudioOnly
        sceneSuspendsMpv = suspended
        telemetryLock.unlock()
        guard changed else { return }
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        for handle in copy { handle.refreshMpvVideoVisibility() }
    }
    private var _captionOffsetMs: Int64 = 0
    private var _pictureAdjustments: PictureAdjustments = PictureAdjustments.companion.DEFAULT
    private var _subUseMargins: Bool = false
    private var _captionOptions: [String: String] = [:]
    private var avCaptionStyle: AppleCaptionStyle?

    func avCaptionRules() -> [AVTextStyleRule]? {
        telemetryLock.lock()
        let style = avCaptionStyle
        telemetryLock.unlock()
        guard let rule = style?.textStyleRule() else { return nil }
        return [rule]
    }
    private var _audioSyncOffsetMs: Int32 = 0
    private var _loudnessMode: BroadcastLoudnessMode = .off
    private let telemetryLock = NSLock()
    private var formatTelemetryBySlot: [Int32: AppleFormatBadgeTelemetry] = [:]
    private var streamLockRevisionCounter: UInt64 = 0

    let audioSessionLock = NSLock()
    var audioSessionActive: Bool = false
    var audioSessionConfiguredForHdmi: Bool? = nil
    /// H40: Invoked on main queue when slot 0 exits Picture-in-Picture (used to suspend playback if backgrounded).
    var onSlot0PipEnded: (() -> Void)? = nil
    var onPipAvailabilityChanged: (() -> Void)?

    var backgroundAudioOnly: Bool {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return _backgroundAudioOnly
    }

    var captionOffsetMs: Int64 {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return _captionOffsetMs
    }

    var subUseMargins: Bool {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return _subUseMargins
    }

    internal var focusedAudioSlotId: Int32 {
        get {
            telemetryLock.lock()
            defer { telemetryLock.unlock() }
            return _focusedAudioSlotId
        }
        set {
            telemetryLock.lock()
            _focusedAudioSlotId = newValue
            telemetryLock.unlock()
        }
    }

    private var audioSyncOffsetMs: Int32 {
        get {
            telemetryLock.lock()
            defer { telemetryLock.unlock() }
            return _audioSyncOffsetMs
        }
        set {
            telemetryLock.lock()
            _audioSyncOffsetMs = newValue
            telemetryLock.unlock()
        }
    }

    private var loudnessMode: BroadcastLoudnessMode {
        get {
            telemetryLock.lock()
            defer { telemetryLock.unlock() }
            return _loudnessMode
        }
        set {
            telemetryLock.lock()
            _loudnessMode = newValue
            telemetryLock.unlock()
        }
    }

    var playbackMessage: (String) -> String = { AppleStringsBridge().string(forKey: $0) }
    var externalHandoffAllowed: (() -> Bool)?

    func allowsAirPlayVideo(slotId: Int32) -> Bool {
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        return handle?.currentAvPlayerRef()?.allowsExternalPlayback == true
    }

    func revokeExternalPlayback() {
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        ApplePlayerSlotHandle.runOnMainAsync {
            for handle in copy {
                handle.currentAvPlayerRef()?.allowsExternalPlayback = false
                #if !os(tvOS)
                handle.stateLock.lock()
                let pip = handle.pipController
                handle.stateLock.unlock()
                pip?.canStartPictureInPictureAutomaticallyFromInline = false
                if pip?.isPictureInPictureActive == true { pip?.stopPictureInPicture() }
                #endif
            }
        }
    }

    var plexConfigProvider: (() -> PlexConfig?)?
    var plexActiveTargetFallbackProvider: (() -> String?)?
    var plexActiveBaseUrlProvider: (() -> String)?
    var nowPlayingTitleProvider: ((Int32) -> (title: String, subtitle: String)?)?
    var afrScopeProvider: (() -> AfrScope)?
    var afrSwitchDelayMsProvider: (() -> Int32)?

    var audioInterruptionObserver: NSObjectProtocol?
    var audioRouteChangeObserver: NSObjectProtocol?
    var interruptedSlots: [Int32: (handle: ApplePlayerSlotHandle, generation: UInt64)] = [:]

    override init() {
        super.init()
        installAudioSessionObservers()
    }

    deinit {
        if let audioInterruptionObserver {
            NotificationCenter.default.removeObserver(audioInterruptionObserver)
        }
        if let audioRouteChangeObserver {
            NotificationCenter.default.removeObserver(audioRouteChangeObserver)
        }
        teardownAllHandles(syncMain: false, clearKotlinState: false)
    }

    override func releaseAll() {
        super.releaseAll()
        teardownAllHandles(syncMain: false, clearKotlinState: true)
    }

    private func teardownAllHandles(syncMain: Bool, clearKotlinState: Bool) {
        handlesLock.lock()
        let remaining = Array(handles.values)
        handles.removeAll()
        handlesLock.unlock()

        for handle in remaining {
            handle.teardown(syncMain: syncMain)
            handle.clearDisplayCriteriaAfrIfNeeded()
            if clearKotlinState {
                removeSlotState(slotId: handle.cachedSlotId)
            }
        }

        telemetryLock.lock()
        formatTelemetryBySlot.removeAll()
        telemetryLock.unlock()

        surfaceLock.lock()
        surfaceRefs.removeAll()
        let renderViewsToRemove = Array(slotRenderViews.values)
        slotRenderViews.removeAll()
        surfaceLock.unlock()

        if !renderViewsToRemove.isEmpty {
            let cleanup: () -> Void = {
                for renderView in renderViewsToRemove {
                    renderView.presentAvPlayer(nil, visible: false)
                    renderView.removeFromSuperview()
                }
            }
            if Thread.isMainThread {
                cleanup()
            } else {
                DispatchQueue.main.async(execute: cleanup)
            }
        }
        deactivateAudioSessionIfNoActiveSlots()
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

    func recordClose(account: String) {
        handlesLock.lock()
        closeTimes[account] = .now()
        handlesLock.unlock()
    }

    func takeCloseTime(account: String) -> DispatchTime? {
        handlesLock.lock()
        defer { handlesLock.unlock() }
        return closeTimes.removeValue(forKey: account)
    }

    override func releaseSlot(slotId: Int32) {
        handlesLock.lock()
        let existing = handles.removeValue(forKey: slotId)
        handlesLock.unlock()
        existing?.teardown(syncMain: false)
        existing?.clearDisplayCriteriaAfrIfNeeded()

        surfaceLock.lock()
        surfaceRefs.removeValue(forKey: slotId)
        let renderViewToRemove = slotRenderViews.removeValue(forKey: slotId)
        surfaceLock.unlock()

        if let renderViewToRemove {
            let cleanup: () -> Void = {
                renderViewToRemove.presentAvPlayer(nil, visible: false)
                renderViewToRemove.removeFromSuperview()
            }
            if Thread.isMainThread {
                cleanup()
            } else {
                DispatchQueue.main.async(execute: cleanup)
            }
        }

        telemetryLock.lock()
        formatTelemetryBySlot.removeValue(forKey: slotId)
        telemetryLock.unlock()
        removeSlotState(slotId: slotId)
        deactivateAudioSessionIfNoActiveSlots()
        notifyPoolChanged()
        notifyPlaybackActivityChanged()
    }

    override func supportsSoftwareVideoDecoder() -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
        return true
        #else
        return false
        #endif
    }

    override func supportsSoftwareVideoOrAudioDecoding() -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
        return true
        #else
        return false
        #endif
    }

    override func supportsJellyfinFfmpegAudio() -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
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
        telemetryLock.lock()
        let refreshVideo = _backgroundAudioOnly != enabled && !sceneSuspendsMpv
        _backgroundAudioOnly = enabled
        telemetryLock.unlock()
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        for handle in copy {
            if refreshVideo { handle.refreshMpvVideoVisibility() }
            handle.setBackgroundAudioOnly(enabled)
        }
    }

    override func setFocusedAudioSlot(slotId: Int32) {
        focusedAudioSlotId = slotId
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        for handle in copy {
            handle.applyAudioFocus(focused: handle.slotId == slotId, singleVolume: singlePlayerVolume)
        }
    }

    override func updateCaptionOffsetMs(offsetMs: Int64) {
        let clamped = max(-10_000, min(10_000, offsetMs))
        telemetryLock.lock()
        _captionOffsetMs = clamped
        telemetryLock.unlock()
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.setSubtitleDelayMs(clamped) }
    }

    func currentPictureAdjustmentsSnapshot() -> PictureAdjustments {
        telemetryLock.lock()
        let cur = _pictureAdjustments
        telemetryLock.unlock()
        return cur
    }

    override func updatePictureAdjustments(slotId: Int32, adjustments: PictureAdjustments) {
        let norm = adjustments.normalized()
        telemetryLock.lock()
        _pictureAdjustments = norm
        telemetryLock.unlock()
        handlesLock.lock()
        let target = handles[slotId]
        handlesLock.unlock()
        #if canImport(Libmpv) || canImport(MPVKit)
        target?.setPictureAdjustments(norm)
        #endif
    }

    var captionOptions: [String: String] {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return _captionOptions
    }

    func setCaptionStyle(_ style: CaptionStylePrefs) {
        let caption = AppleCaptionStyle(
            scale: Int(style.textScalePercent),
            background: Int(style.bgAlphaPercent),
            edge: Int(style.edgeType),
            textColorArgb: style.textColorArgb
        )
        let options = AppleMpvOptionBuilder.captionOptions(
            scale: caption.scale,
            background: caption.background,
            edge: caption.edge,
            textColorArgb: caption.textColorArgb
        )
        telemetryLock.lock()
        let changed = caption != avCaptionStyle
        avCaptionStyle = caption
        _captionOptions = options
        telemetryLock.unlock()
        if changed {
            handlesLock.lock()
            let copy = Array(handles.values)
            handlesLock.unlock()
            copy.forEach { $0.applyCaptionOptions() }
        }
    }
    func setSubUseMargins(_ enabled: Bool) {
        telemetryLock.lock()
        _subUseMargins = enabled
        telemetryLock.unlock()
        handlesLock.lock()
        let copy = Array(handles.values)
        handlesLock.unlock()
        copy.forEach { $0.applySubUseMargins(enabled) }
    }

    func formatTelemetry(forSlotId slotId: Int32 = 0) -> AppleFormatBadgeTelemetry {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return formatTelemetryBySlot[slotId] ?? AppleFormatBadgeTelemetry()
    }

    func updateFormatTelemetry(slotId: Int32, _ telemetry: AppleFormatBadgeTelemetry, bumpRevision: Bool) {
        telemetryLock.lock()
        var next = telemetry
        if bumpRevision {
            streamLockRevisionCounter &+= 1
            next.streamLockRevision = streamLockRevisionCounter
        } else {
            next.streamLockRevision = formatTelemetryBySlot[slotId]?.streamLockRevision ?? 0
        }
        let changed = formatTelemetryBySlot[slotId] != next
        formatTelemetryBySlot[slotId] = next
        telemetryLock.unlock()
        if changed {
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                NotificationCenter.default.post(
                    name: .dialbirdFormatTelemetryDidChange,
                    object: self,
                    userInfo: ["slotId": slotId]
                )
            }
        }
    }

    func clearFormatTelemetry(slotId: Int32) {
        telemetryLock.lock()
        formatTelemetryBySlot.removeValue(forKey: slotId)
        telemetryLock.unlock()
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
        handle?.setAudioGainPercent(percent: config.clampedAudioGainPercent)
        handle?.applyPlexAvSettings(config: config)
    }

    func canStartPictureInPicture(slotId: Int32 = 0) -> Bool {
        #if !os(tvOS)
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        return handle?.canStartPictureInPicture() ?? false
        #else
        return false
        #endif
    }

    func isPictureInPictureActive(slotId: Int32 = 0) -> Bool {
        #if !os(tvOS)
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        return handle?.isPictureInPictureActive() ?? false
        #else
        _ = slotId
        return false
        #endif
    }

    func isMpvBackendActive(slotId: Int32 = 0) -> Bool {
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        return handle?.isMpvBackendActive() ?? false
    }

    /// Picture adjustments work on libmpv and automatically hand off AVPlayer -> libmpv
    /// whenever libmpv is linked and neither PiP nor AirPlay is active.
    func isPictureAdjustmentsAvailable(slotId: Int32 = 0) -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        guard let handle else { return true }
        if handle.isMpvBackendActive() { return true }
        return !handle.isPictureInPictureActive() && handle.currentAvPlayerRef()?.isExternalPlaybackActive != true
        #else
        _ = slotId
        return false
        #endif
    }

    func setSlotVolume(_ volume: Float, slotId: Int32 = 0) {
        if slotId == 0 {
            telemetryLock.lock()
            _singlePlayerVolume = max(0.0, min(1.0, volume))
            telemetryLock.unlock()
        }
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        handle?.setVolume(volume: max(0.0, min(1.0, volume)))
    }

    func togglePictureInPicture(slotId: Int32 = 0) {
        #if !os(tvOS)
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        handle?.togglePictureInPicture()
        #endif
    }

    func slotRenderViewOnMain(forSlotId slotId: Int32) -> AppleSlotRenderView {
        dispatchPrecondition(condition: .onQueue(.main))
        surfaceLock.lock()
        if let existing = slotRenderViews[slotId] {
            surfaceLock.unlock()
            return existing
        }
        surfaceLock.unlock()

        let created = AppleSlotRenderView(frame: .zero)
        created.autoresizingMask = [.flexibleWidth, .flexibleHeight]

        surfaceLock.lock()
        if let raced = slotRenderViews[slotId] {
            surfaceLock.unlock()
            return raced
        }
        slotRenderViews[slotId] = created
        surfaceLock.unlock()
        return created
    }

    func attachSurface(_ view: AppleVideoSurfaceView, forSlotId slotId: Int32, aspectMode: VideoAspectMode) {
        let apply: () -> Void = { [weak self] in
            guard let self else { return }
            let renderView = self.slotRenderViewOnMain(forSlotId: slotId)
            let alreadyAttached = (view.attachedEngine === self)
                && (view.attachedSlotId == slotId)
                && (renderView.superview === view)
            let aspectChanged = (view.attachedAspectMode != aspectMode)

            view.attachedEngine = self
            view.attachedSlotId = slotId
            view.attachedAspectMode = aspectMode

            self.surfaceLock.lock()
            var hosts = self.surfaceRefs[slotId, default: []].filter { $0.view != nil }
            if !hosts.contains(where: { $0.view === view }) {
                hosts.append(SurfaceRef(view))
            }
            self.surfaceRefs[slotId] = hosts
            self.surfaceLock.unlock()
            // A SwiftUI refresh of the obscured host must not steal video from a sheet.
            guard hosts.last?.view === view else { return }

            var needsLayout = false
            if renderView.superview !== view {
                renderView.removeFromSuperview()
                renderView.frame = view.bounds
                renderView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
                view.addSubview(renderView)
                needsLayout = true
            } else if renderView.frame != view.bounds {
                renderView.frame = view.bounds
                needsLayout = true
            }
            if needsLayout {
                renderView.setNeedsLayout()
            }

            self.handlesLock.lock()
            let handle = self.handles[slotId]
            self.handlesLock.unlock()
            if !alreadyAttached || aspectChanged || handle?.boundRenderView !== renderView {
                handle?.bindRenderView(renderView, aspectMode: aspectMode)
            }
        }
        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async(execute: apply)
        }
    }

    func detachSurface(_ view: AppleVideoSurfaceView, forSlotId slotId: Int32) {
        guard slotId >= 0 else { return }
        let apply: () -> Void = { [weak self] in
            guard let self else { return }
            self.surfaceLock.lock()
            let hosts = self.surfaceRefs[slotId, default: []].filter {
                $0.view != nil && $0.view !== view
            }
            self.surfaceRefs[slotId] = hosts.isEmpty ? nil : hosts
            let renderView = self.slotRenderViews[slotId]
            self.surfaceLock.unlock()

            guard let renderView, renderView.superview === view else { return }
            renderView.removeFromSuperview()
            if let previous = hosts.last?.view, previous.attachedEngine === self,
               previous.attachedSlotId == slotId, let aspect = previous.attachedAspectMode {
                self.attachSurface(previous, forSlotId: slotId, aspectMode: aspect)
            }
        }
        if Thread.isMainThread {
            apply()
        } else {
            DispatchQueue.main.async(execute: apply)
        }
    }
}

/// Concrete [ApplePlayerSlotHandleBase] driving AVPlayer or Libmpv for a single playback slot.
final class ApplePlayerSlotHandle: ApplePlayerSlotHandleBase, @unchecked Sendable {
    enum Backend {
        case none
        case avPlayer
        case mpv
    }

    /// Pure Swift mirror of Kotlin's `super.slotId` so `deinit`/`teardown` never dereference Kotlin
    /// properties after `releaseAsAssociatedObject` clears the Kotlin backref (avoids SIGSEGV at 0x8).
    let cachedSlotId: Int32
    weak var engine: ApplePlaybackEngine?
    let stateLock = NSLock()

    var backend: Backend = .none
    var currentConfig: SlotPlaybackConfig?
    var selectedAudioOverride: String?
    var selectedSubtitleOverride: String?
    var currentUrl: String = ""
    var currentHeaders: [String: String] = [:]
    var currentVolume: Float = 1.0
    var currentAudioGainPercent: Int32 = PlaybackConstants.shared.MIN_AUDIO_GAIN_PERCENT
    var currentSpeed: Float = 1.0
    var currentAudioDelayMs: Int64 = 0
    private var currentSubtitleDelayMs: Int64 = 0
    var currentAspectMode: VideoAspectMode = .fit
    var currentAllowPrivateLan: Bool = false
    private var currentDecoderOverride: VideoDecoderMode?
    var currentLoudnessMode: BroadcastLoudnessMode = .off
    var activeSmbFallbackUrl: String?
    private var activeSmbLoopbackUrl: String?
    private var smbFallbackAttempted: Bool = false
    private enum BufferPhase { case starting, playing, interrupted }
    private var bufferPhase: BufferPhase = .starting
    private var rebufferCount: Int32 = 0
    struct MpvCachedDiagnostics: Sendable {
        var videoCodec: String = "libmpv"
        var audioMime: String = ""
        var audioChannels: Int32 = 0
        var audioSampleRate: Int32 = 0
        var videoBitrateKbps: Int32 = 0
        var droppedFrames: Int32 = 0
        var bufferAheadMs: Int64 = 0
    }

    var openGeneration: UInt64 = 0 {
        didSet {
            bufferPhase = .starting
            rebufferCount = 0
            lastMpvTimes.removeAll()
            firstMpvOutputGeneration = nil
            cachedMpvDiagnostics = MpvCachedDiagnostics()
            cachedMpvLiveBehindMs = nil
            cachedMpvSeekableEndSec = nil
            lastMpvDiagSampleUptime = 0
            pendingAvStartPositionMs = nil
        }
    }
    /// mpv unloads a file before it reports the end, so its last times stay readable until the next open.
    private var lastMpvTimes: [String: Int64] = [:]
    private var cachedMpvDiagnostics = MpvCachedDiagnostics()
    private var cachedMpvLiveBehindMs: Int64? = nil
    private var cachedMpvSeekableEndSec: Double? = nil
    var lastMpvDiagSampleUptime: TimeInterval = 0
    var pendingAvStartPositionMs: (generation: UInt64, positionMs: Int64)? = nil
    private var openAccount: String?
    private var stallTimer: DispatchSourceTimer?
    private var stallKey: String?
    var activeProxyRouteId: String?
    var activeSubtitleProxyRouteIds: [String] = []
    var attachedSidecarsByEffectiveUrl: [String: ExternalSubtitleConfig] = [:]
    weak var boundRenderView: AppleSlotRenderView?
    var lastAppliedMpvAspectMode: VideoAspectMode? = nil

    // AVPlayer backend state (observers/PiP detached under `stateLock` for leak-free teardown)
    var avPlayer: AVPlayer?
    var statusObserver: NSKeyValueObservation?
    var presentationSizeObserver: NSKeyValueObservation?
    var tracksObserver: NSKeyValueObservation?
    var lastAvPresentationSize: CGSize = .zero
    var lastAppliedAfrKey: String? = nil
    var pendingAfr: (generation: UInt64, key: String)?
    var rateObserver: NSKeyValueObservation?
    var displayReadyObserver: NSKeyValueObservation?
    weak var observedDisplayLayer: AVPlayerLayer?
    var firstMpvOutputGeneration: UInt64?
    var endObserver: NSObjectProtocol?
    var stallObserver: NSObjectProtocol?
    var errorObserver: NSObjectProtocol?
    #if !os(tvOS)
    final class PipStateDelegate: NSObject, AVPictureInPictureControllerDelegate {
        weak var owner: ApplePlayerSlotHandle?
        init(owner: ApplePlayerSlotHandle) {
            self.owner = owner
            super.init()
        }
        func pictureInPictureControllerWillStartPictureInPicture(_ controller: AVPictureInPictureController) {
            guard let owner else { return }
            owner.stateLock.lock()
            if owner.pipController === controller { owner.pipStarting = true }
            owner.stateLock.unlock()
        }
        func pictureInPictureController(
            _ controller: AVPictureInPictureController,
            restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
        ) {
            guard let owner, let view = owner.currentBoundRenderView(),
                  let player = owner.currentAvPlayerRef(), controller.playerLayer === view.avPlayerLayer,
                  view.window != nil, owner.engine?.externalHandoffAllowed?() == true else {
                completionHandler(false)
                return
            }
            view.presentAvPlayer(player, visible: true)
            completionHandler(true)
        }
        func pictureInPictureControllerDidStartPictureInPicture(_ pictureInPictureController: AVPictureInPictureController) {
            guard let owner else { return }
            owner.stateLock.lock()
            let current = owner.pipController === pictureInPictureController
            let primary = ApplePlayerSlotHandle.primaryPipEligible(slotId: owner.cachedSlotId, isMultiView: owner.currentConfig?.isMultiView)
            owner.stateLock.unlock()
            guard current, primary, owner.engine?.externalHandoffAllowed?() == true else {
                pictureInPictureController.stopPictureInPicture()
                if current { owner.setPipActiveFlag(false) }
                return
            }
            owner.setPipActiveFlag(true)
        }
        func pictureInPictureControllerDidStopPictureInPicture(_ pictureInPictureController: AVPictureInPictureController) {
            owner?.setPipActiveFlag(false)
        }
        func pictureInPictureController(_ pictureInPictureController: AVPictureInPictureController, failedToStartPictureInPictureWithError error: Error) {
            owner?.setPipActiveFlag(false)
        }
    }
    var pipController: AVPictureInPictureController?
    var pipDelegate: PipStateDelegate?
    var pipActiveFlag: Bool = false
    var pipStarting = false
    var pipAvailabilityObserver: NSKeyValueObservation?
    #endif

    // MediaSession / NowPlaying state
    var remoteCommandsWanted = false
    var playCommandTarget: Any?
    var pauseCommandTarget: Any?
    var togglePlayPauseCommandTarget: Any?
    var removeRemoteSeekTargets: (() -> Void)?

    // Libmpv backend state — per-session coordinator prevents reuse races & main-thread watchdog stalls.
    let mpvSessionQueue = DispatchQueue(label: "com.dialbird.mpv.session")
    var mpvLifecycle: AppleMpvLifecycleCoordinator?
    var mpvStructuralKey: AppleMpvStructuralKey? = nil
    #if canImport(Libmpv) || canImport(MPVKit)
    let mpvStateLock = NSLock()
    var mpvPaused = false
    var mpvBuffering = false
    /// Open generation whose file mpv has finished loading; 0 while an open is still in progress.
    var mpvLoadedGeneration: UInt64 = 0
    var lastObservedHttpStatus: Int32?
    var lastObservedRetryAfter: String?
    #endif

    static func effectiveVideoDecoderMode(
        override: VideoDecoderMode?,
        defaultMode: VideoDecoderMode?
    ) -> VideoDecoderMode {
        override ?? defaultMode ?? .hardware
    }

    func currentOpenGeneration() -> UInt64 {
        stateLock.lock()
        defer { stateLock.unlock() }
        return openGeneration
    }

    func isCurrentGeneration(_ expected: UInt64) -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return openGeneration == expected
    }

    // A ready property at startup is not evidence of playback. Wait for AVPlayer's
    // playing state or mpv's PLAYBACK_RESTART before counting a playing-to-cache edge.
    func observeBufferState(generation: UInt64, playing: Bool, buffering: Bool, playbackStarted: Bool = false) {
        stateLock.lock()
        defer { stateLock.unlock() }
        guard openGeneration == generation, playbackStarted || bufferPhase != .starting else { return }
        let wantsPlayback = currentConfig?.playWhenReady != false
        // Live AVPlayer can pause on an empty buffer before the item reports a stall.
        // Keep the playing edge armed until that signal or an explicit pause/seek.
        if !playing && !buffering && wantsPlayback && backend == .avPlayer && currentConfig?.isLive == true {
            return
        }
        if bufferPhase == .playing && wantsPlayback && buffering && rebufferCount < Int32.max {
            rebufferCount += 1
        }
        bufferPhase = playing && wantsPlayback && !buffering ? .playing : .interrupted
    }

    func beginSeek(generation: UInt64) {
        stateLock.lock()
        if openGeneration == generation { bufferPhase = .starting }
        stateLock.unlock()
    }

    func currentBackend() -> Backend {
        stateLock.lock()
        defer { stateLock.unlock() }
        return backend
    }

    func currentAvPlayerRef() -> AVPlayer? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return avPlayer
    }

    func currentBoundRenderView() -> AppleSlotRenderView? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return boundRenderView
    }

    func currentAllowPrivateLanSnapshot() -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return currentAllowPrivateLan
    }

    func isMpvBackendActive() -> Bool {
        currentBackend() == .mpv
    }


    static func runOnMainAsync(_ block: @escaping () -> Void) {
        if Thread.isMainThread {
            block()
        } else {
            DispatchQueue.main.async(execute: block)
        }
    }

    static func isAllowedMediaURL(_ url: URL) -> Bool {
        if url.isFileURL {
            return AppleStreamSecurity.isAllowedLocalMediaFileURL(url)
        }
        return AppleStreamSecurity.isAllowedPlaybackURL(url) && url.scheme?.lowercased() != "smb"
    }

    static func isAllowedAvPlayerURL(_ url: URL) -> Bool {
        if url.isFileURL {
            return AppleStreamSecurity.isAllowedLocalMediaFileURL(url)
        }
        return AppleStreamSecurity.isAllowedNetworkMediaURL(url)
    }

    init(slotId: Int32, engine: ApplePlaybackEngine) {
        self.cachedSlotId = slotId
        self.engine = engine
        super.init(slotId: slotId)
    }

    deinit {
        teardown(syncMain: false)
    }

    override func beginResolving(request: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
        stateLock.lock()
        openGeneration &+= 1
        stateLock.unlock()
        clearMediaSessionIfIneligible(config)
        // currentConfig stays: openResolvedStream compares its channel to decide whether track choices are kept.
        engine?.beginOrUpdateSlotOpening(slotId: slotId, config: config, streamUrl: request.url)
        detachCurrentStream()
    }

    override func reportResolveFailure() {
        engine?.emitSlotError(
            slotId: slotId,
            errorCode: .unavailable,
            localizedMessage: engine?.playbackMessage("err_channel_could_not_play"),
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

    override func openResolvedStream(resolved: ResolvedPlaybackRequest, config: SlotPlaybackConfig) {
        let rawHeaders = buildRequestHeaders(resolved: resolved)
        let (headers, headerFallback) = ApplePlexSmbPlaybackPlanner.extractOutboundHeadersAndFallback(from: rawHeaders)
        let providerFallback = engine?.plexActiveTargetFallbackProvider?()?.trimmingCharacters(in: .whitespacesAndNewlines)
        let fallbackCandidate = (providerFallback?.isEmpty == false) ? providerFallback : headerFallback

        let closedAt = (resolved.quota?.account).flatMap { engine?.takeCloseTime(account: $0) }

        stateLock.lock()
        openGeneration &+= 1
        if openGeneration == 0 { openGeneration = 1 }
        let gen = openGeneration
        let oldLoopback = activeSmbLoopbackUrl
        activeSmbLoopbackUrl = nil
        attachedSidecarsByEffectiveUrl.removeAll()
        if !config.preserveTrackOverrides || currentConfig?.channelId != config.channelId {
            selectedAudioOverride = nil
            selectedSubtitleOverride = nil
        }
        currentConfig = config
        currentUrl = resolved.url
        currentHeaders = headers
        currentAllowPrivateLan = resolved.allowPrivateLan
        currentAudioDelayMs = Int64(config.engineConfig.audioSyncOffsetMs)
        currentSpeed = 1.0
        let settleUntil = Self.closeSettleDeadline(
            quota: resolved.quota, openAccount: openAccount, closedAt: closedAt
        )
        openAccount = resolved.quota?.account
        activeSmbFallbackUrl = ApplePlexSmbPlaybackPlanner.isSmbUrl(resolved.url) ? fallbackCandidate : nil
        smbFallbackAttempted = false
        // H31: Respect the engine's focused audio slot at Multi-View open instead of muting all tiles.
        currentVolume = config.isMultiView ? (engine?.focusedAudioSlotId == slotId ? 1.0 : 0.0) : (engine?.singlePlayerVolume ?? 1.0)
        currentAudioGainPercent = config.engineConfig.clampedAudioGainPercent
        currentAspectMode = config.aspectMode
        currentDecoderOverride = config.videoDecoderOverride
        currentLoudnessMode = config.loudnessMode
        stateLock.unlock()

        clearMediaSessionIfIneligible(config)
        AppleSmbClient.shared.revokeStreamingLoopbackUrl(oldLoopback)

        engine?.beginOrUpdateSlotOpening(slotId: slotId, config: config, streamUrl: resolved.url)
        if resolved.drmConfig != nil {
            teardownBackends(syncMain: false)
            guard isCurrentGeneration(gen) else { return }
            if let engine { engine.emitUnsupportedDrm(slotId: slotId, message: engine.playbackMessage("err_drm_unsupported")) }
            return
        }
        engine?.notifyPoolChanged()
        engine?.notifyPlaybackActivityChanged()
        startStallSampling()

        if ApplePlexSmbPlaybackPlanner.isSmbUrl(resolved.url) {
            let smbUri = resolved.url
            let plexCfgBox = engine?.plexConfigProvider?().map { UncheckedSendable(value: $0) }
            let configBox = UncheckedSendable(value: config)
            let activeBase = engine?.plexActiveBaseUrlProvider?() ?? ""
            Task.detached(priority: .userInitiated) { [weak self] in
                guard let self else { return }
                let loopback: String?
                if let plexCfgBox {
                    loopback = await AppleSmbClient.shared.plexStreamingLoopbackUrlAsync(
                        plexSmbUri: smbUri,
                        plexConfig: plexCfgBox.value,
                        activeBaseUrl: activeBase
                    )
                } else {
                    loopback = nil
                }
                let plan = ApplePlexSmbPlaybackPlanner.resolvePrePlaybackPlan(
                    loopbackUrl: loopback,
                    fallbackUrl: fallbackCandidate
                )

                self.stateLock.lock()
                guard self.openGeneration == gen else {
                    self.stateLock.unlock()
                    AppleSmbClient.shared.revokeStreamingLoopbackUrl(loopback)
                    return
                }
                self.currentUrl = plan.effectiveUrl
                self.activeSmbFallbackUrl = plan.activeFallbackUrl
                self.smbFallbackAttempted = plan.fallbackAttempted
                self.activeSmbLoopbackUrl = (plan.effectiveUrl == loopback) ? loopback : nil
                self.stateLock.unlock()

                self.startPreparedStream(
                    urlString: plan.effectiveUrl,
                    headers: headers,
                    config: configBox.value,
                    expectedGeneration: gen
                )
            }
            return
        }

        if settleUntil != nil { detachCurrentStream() }
        startPreparedStream(
            urlString: resolved.url,
            headers: headers,
            config: config,
            expectedGeneration: gen,
            notBefore: settleUntil
        )
    }

    /// An account that allows one connection can refuse the next stream until the provider sees the last one close.
    static func closeSettleDeadline(
        quota: ProviderQuota?, openAccount: String?, closedAt: DispatchTime?
    ) -> DispatchTime? {
        guard let quota, quota.limit == 1,
              let closing = quota.account == openAccount ? DispatchTime.now() : closedAt else { return nil }
        return closing + .milliseconds(250)
    }

    /// Closes the connection but keeps the players for the next open.
    private func detachCurrentStream() {
        teardownBackends(syncMain: false, preserveMpvForReuse: true, preserveAvPlayerForReuse: true)
        stateLock.lock()
        let player = avPlayer
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        #if canImport(Libmpv) || canImport(MPVKit)
        lifecycle?.withActiveHandle { mpv in
            _ = mpvCommand(mpv, args: ["stop"])
        }
        #endif
        Self.runOnMainAsync {
            player?.pause()
            player?.replaceCurrentItem(with: nil)
        }
    }

    private func startStallSampling() {
        stateLock.lock()
        defer { stateLock.unlock() }
        guard stallTimer == nil, currentConfig?.playWhenReady == true else { return }
        let detector = AppleModelBuilders.shared.makeVideoStallDetector()
        let timer = DispatchSource.makeTimerSource(queue: .main)
        timer.schedule(deadline: .now() + 1, repeating: 1, leeway: .milliseconds(200))
        timer.setEventHandler { [weak self] in
            if let self {
                self.sampleAvFirstOutput(generation: self.currentOpenGeneration())
            }
            self?.sampleVideoOutput(detector)
        }
        timer.resume()
        stallTimer = timer
    }


    /// The detector is only used on the main queue. mpv is read on its session queue because it can block.
    private func sampleVideoOutput(_ detector: VideoFrameStallDetector) {
        guard canObserveVideo() else {
            detector.suspendObservation()
            return
        }
        stateLock.lock()
        let generation = openGeneration
        let config = currentConfig
        stateLock.unlock()
        // One report per channel, or per open for a tile, whose retries are limited elsewhere.
        let key = config.map { $0.isMultiView ? "\($0.channelId)#\(generation)" : $0.channelId }
        if key != stallKey {
            detector.reset()
            stallKey = key
        }
        let isFile = config?.isLive == false
        mpvSessionQueue.async { [weak self] in
            let nearEnd = isFile && VideoFrameStallDetector.companion.isNearEnd(
                positionMs: self?.currentPositionMs(), durationMs: self?.durationMs()
            )
            let token = nearEnd ? nil : self?.videoProgressToken(generation: generation)
            DispatchQueue.main.async { [weak self] in
                guard let self, self.isCurrentGeneration(generation) else { return }
                let nowMs = Int64(DispatchTime.now().uptimeNanoseconds / 1_000_000)
                if detector.sample(nowMs: nowMs, frameCounter: token, eligible: self.canObserveVideo()) {
                    self.engine?.reportVideoStall(slotId: self.slotId)
                }
            }
        }
    }

    func canObserveVideo() -> Bool {
        dispatchPrecondition(condition: .onQueue(.main))
        guard let engine, let state = engine.slotState(slotId: slotId),
              state.status == .ready, state.isPlaying, state.playWhenReady, !state.isBuffering, !state.isConnecting,
              state.firstFrameRendered, state.videoWidth > 0, state.videoFpsFloat == 0 || state.videoFpsFloat >= 1,
              !engine.backgroundAudioOnly, !isPictureInPictureActive(),
              currentAvPlayerRef()?.isExternalPlaybackActive != true,
              currentBoundRenderView()?.window != nil else { return false }
        stateLock.lock()
        defer { stateLock.unlock() }
        return bufferPhase == .playing
    }

    /// AVPlayer exposes no frame counter, so only a clock that stops with media still buffered counts there.
    private func videoProgressToken(generation: UInt64) -> KotlinLong? {
        stateLock.lock()
        let activeBackend = backend
        let item = avPlayer?.currentItem
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            guard let item, Self.avBufferAheadMs(position: item.currentTime(), loadedRanges: item.loadedTimeRanges) > 2_000
            else { return nil }
            return currentPositionMs()
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            guard let lifecycle, lifecycle.acceptedGenerationMatches(generation) else { return nil }
            return lifecycle.withActiveHandle { mpv -> KotlinLong? in
                MpvRenderSample.companion.freshToken(raw: mpvGetString(mpv, "vo-passes"))
            } ?? nil
            #else
            return nil
            #endif
        case .none:
            return nil
        }
    }

    private func startPreparedStream(
        urlString: String,
        headers: [String: String],
        config: SlotPlaybackConfig,
        expectedGeneration: UInt64,
        notBefore: DispatchTime? = nil
    ) {
        guard isCurrentGeneration(expectedGeneration) else { return }
        guard !urlString.isEmpty,
              let url = URL(string: urlString),
              Self.isAllowedMediaURL(url) else {
            let blockedByScheme = !urlString.isEmpty && URL(string: urlString) != nil
            engine?.emitSlotError(
                slotId: slotId,
                errorCode: blockedByScheme ? .transportBlocked : .unavailable,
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

        configureAudioSessionIfNeeded(isPrimarySlot: !config.isMultiView)
        if slotId == 0 && config.enableMediaSession && !config.isMultiView {
            installRemoteCommandsIfNeeded()
        }

        let preferMpv = shouldUseMpvBackend(url: url, config: config)
        let start: @Sendable () -> Void = { [weak self] in
            guard let self, self.isCurrentGeneration(expectedGeneration) else { return }
            let renderView = self.currentBoundRenderView() ?? self.engine?.slotRenderViewOnMain(forSlotId: self.slotId)
            if preferMpv {
                self.startMpv(
                    url: url,
                    headers: headers,
                    config: config,
                    renderView: renderView,
                    expectedGeneration: expectedGeneration
                )
            } else {
                self.startAvPlayer(
                    url: url,
                    headers: headers,
                    config: config,
                    renderView: renderView,
                    expectedGeneration: expectedGeneration
                )
            }
        }
        // A timer can fire late on a busy device, so only a stream that has to wait uses one.
        if let notBefore {
            DispatchQueue.main.asyncAfter(deadline: notBefore, execute: start)
        } else {
            DispatchQueue.main.async(execute: start)
        }
    }

    func attemptSmbHttpFallbackIfEligible(
        resumePositionMs: Int64?,
        expectedGeneration: UInt64? = nil
    ) -> Bool {
        stateLock.lock()
        if let expectedGeneration, openGeneration != expectedGeneration {
            stateLock.unlock()
            return false
        }
        guard !smbFallbackAttempted,
              let smbFallbackStr = activeSmbFallbackUrl,
              !smbFallbackStr.isEmpty,
              let cfgSnapshot = currentConfig else {
            stateLock.unlock()
            return false
        }
        smbFallbackAttempted = true
        activeSmbFallbackUrl = nil
        let loopbackToRevoke = activeSmbLoopbackUrl
        activeSmbLoopbackUrl = nil
        let hdrSnapshot = currentHeaders
        let effectiveResumeMs = (resumePositionMs ?? 0) > 0
            ? resumePositionMs
            : cfgSnapshot.startPositionMs?.int64Value
        let effectiveConfig = ApplePlexSmbPlaybackPlanner.copyConfig(cfgSnapshot, resumePositionMs: effectiveResumeMs)
        currentConfig = effectiveConfig
        currentUrl = smbFallbackStr
        let gen = openGeneration
        stateLock.unlock()

        AppleSmbClient.shared.revokeStreamingLoopbackUrl(loopbackToRevoke)

        guard let fallbackUrl = URL(string: smbFallbackStr),
              Self.isAllowedMediaURL(fallbackUrl) else {
            return false
        }

        let preferMpv = shouldUseMpvBackend(url: fallbackUrl, config: effectiveConfig)
        DispatchQueue.main.async { [weak self] in
            guard let self, self.isCurrentGeneration(gen) else { return }
            let renderView = self.currentBoundRenderView() ?? self.engine?.slotRenderViewOnMain(forSlotId: self.slotId)
            if preferMpv {
                self.startMpv(
                    url: fallbackUrl,
                    headers: hdrSnapshot,
                    config: effectiveConfig,
                    renderView: renderView,
                    expectedGeneration: gen
                )
            } else {
                self.startAvPlayer(
                    url: fallbackUrl,
                    headers: hdrSnapshot,
                    config: effectiveConfig,
                    renderView: renderView,
                    expectedGeneration: gen
                )
            }
        }
        return true
    }

    func bindRenderView(_ renderView: AppleSlotRenderView, aspectMode: VideoAspectMode) {
        dispatchPrecondition(condition: .onQueue(.main))
        stateLock.lock()
        let hadRenderView = (boundRenderView === renderView)
        boundRenderView = renderView
        currentAspectMode = aspectMode
        let previousMpvAspectMode = lastAppliedMpvAspectMode
        let activeBackend = backend
        let cfgSnapshot = currentConfig
        let urlSnapshot = currentUrl
        let hdrSnapshot = currentHeaders
        let gen = openGeneration
        let lifecycle = mpvLifecycle
        let player = avPlayer
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            let bgOnly = engine?.backgroundAudioOnly == true && !isPictureInPictureActive()
            renderView.presentAvPlayer(bgOnly ? nil : player, visible: !bgOnly)
            renderView.setAvAspect(aspectMode)
            observeDisplayReadiness(renderView.avPlayerLayer, generation: gen)
            setupPipIfSupported(layer: renderView.avPlayerLayer)
        case .mpv:
            renderView.presentAvPlayer(nil, visible: false)
            #if canImport(Libmpv) || canImport(MPVKit)
            let shouldApplyAspect = !hadRenderView || previousMpvAspectMode != aspectMode
            guard shouldApplyAspect else { return }
            guard let lifecycle else { return }
            let layerAddress = Int(bitPattern: Unmanaged.passUnretained(renderView.metalLayer).toOpaque())
            updateMpv(lifecycle, generation: gen) { [weak self, renderView] mpv in
                guard let self, self.currentBoundRenderView() === renderView else { return }
                if !hadRenderView {
                    var wid = Int64(layerAddress)
                    if mpv_set_property(mpv, "wid", MPV_FORMAT_INT64, &wid) < 0 {
                        guard let url = URL(string: urlSnapshot), let cfg = cfgSnapshot else { return }
                        let position = cfg.isLive ? nil : self.currentPositionMs()?.int64Value
                        Self.runOnMainAsync { [weak self] in
                            guard let self, self.isCurrentGeneration(gen),
                                  self.currentBoundRenderView() === renderView else { return }
                            self.startMpv(url: url, headers: hdrSnapshot, config: cfg,
                                          renderView: renderView, expectedGeneration: gen,
                                          overrideStartPositionMs: position)
                        }
                        return
                    }
                }
                self.applyMpvAspect(mpv, aspectMode: aspectMode)
                self.stateLock.lock()
                if self.mpvLifecycle === lifecycle && self.openGeneration == gen {
                    self.lastAppliedMpvAspectMode = aspectMode
                }
                self.stateLock.unlock()
            }
            #endif
        case .none:
            break
        }
    }

    func applyAspectMode(_ mode: VideoAspectMode) {
        stateLock.lock()
        currentAspectMode = mode
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        Self.runOnMainAsync { [weak self] in
            guard let self else { return }
            self.currentBoundRenderView()?.setAvAspect(mode)
            #if canImport(Libmpv) || canImport(MPVKit)
            self.updateMpv(lifecycle) { [weak self] mpv in
                guard let self else { return }
                self.applyMpvAspect(mpv, aspectMode: mode)
                self.stateLock.lock()
                if self.mpvLifecycle === lifecycle {
                    self.lastAppliedMpvAspectMode = mode
                }
                self.stateLock.unlock()
            }
            #endif
        }
    }

    func applyPlexAvSettings(config: PlayerEngineConfig) {
        stateLock.lock()
        if let cur = currentConfig {
            currentConfig = SlotPlaybackConfig(
                channelId: cur.channelId,
                isLive: cur.isLive,
                isMultiView: cur.isMultiView,
                forcedFormat: cur.forcedFormat,
                playWhenReady: cur.playWhenReady,
                startPositionMs: cur.startPositionMs,
                isVodReplay: cur.isVodReplay,
                bypassVodDiskCache: cur.bypassVodDiskCache,
                preserveTrackOverrides: cur.preserveTrackOverrides,
                preferExtensionAudio: cur.preferExtensionAudio,
                enableMediaSession: cur.enableMediaSession,
                engineConfig: config,
                aspectMode: cur.aspectMode,
                videoDecoderOverride: cur.videoDecoderOverride,
                loudnessMode: cur.loudnessMode,
                backupDnsAttempted: cur.backupDnsAttempted,
                externalSubtitles: cur.externalSubtitles,
                subtitlesDisabled: cur.subtitlesDisabled
            )
        }
        let isMpvBackend = (backend == .mpv)
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        if !isMpvBackend && config.stereoDownmix { handoffToMpvForAudioProcessing() }
        #if canImport(Libmpv) || canImport(MPVKit)
        if isMpvBackend {
            let isHdmi = AppleMpvOptionBuilder.isHdmiRouteActive()
            let channels = AppleMpvOptionBuilder.audioChannelsOption(engineConfig: config, isHdmiOutput: isHdmi)
            let downmix = AppleMpvOptionBuilder.audioDownmixOption(engineConfig: config)
            updateMpv(lifecycle) { mpv in
                _ = mpv_set_property_string(mpv, "sub-ass", config.useLibassForAss ? "yes" : "no")
                _ = mpv_set_property_string(mpv, "audio-channels", channels)
                _ = mpv_set_property_string(mpv, "ad-lavc-downmix", downmix)
                self.applyMpvPgsHdrBrightness(mpv, percent: Int(config.clampedPgsHdrBrightnessPercent))
            }
        }
        #endif
    }

    /// Never wait for the media core on the UI thread. A warm player handle
    /// may survive a zap, so handle identity alone is insufficient.
    func updateMpv(
        _ lifecycle: AppleMpvLifecycleCoordinator?,
        generation: UInt64? = nil,
        _ update: @escaping (OpaquePointer) -> Void
    ) {
        guard let lifecycle else { return }
        let expected = generation ?? currentOpenGeneration()
        let apply = { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let current = self.openGeneration == expected && self.mpvLifecycle === lifecycle && self.backend == .mpv
            self.stateLock.unlock()
            guard current else { return }
            _ = lifecycle.withActiveHandle(update)
        }
        if Thread.isMainThread {
            mpvSessionQueue.async(execute: apply)
        } else {
            // Startup configures the handle here before issuing loadfile.
            apply()
        }
    }

    func refreshMpvVideoVisibility() {
        #if canImport(Libmpv) || canImport(MPVKit)
        stateLock.lock()
        let lifecycle = mpvLifecycle
        let generation = openGeneration
        stateLock.unlock()
        updateMpv(lifecycle, generation: generation) { [weak self] mpv in
            guard let engine = self?.engine else { return }
            _ = mpv_set_property_string(mpv, "vid", engine.mpvVideoSuspended ? "no" : "auto")
        }
        #endif
    }

    func setBackgroundAudioOnly(_ enabled: Bool) {
        Self.runOnMainAsync { [weak self] in
            guard let self else { return }
            let renderView = self.currentBoundRenderView()
            if enabled && !self.isPictureInPictureActive() {
                renderView?.presentAvPlayer(nil, visible: false)
            } else if self.currentBackend() == .avPlayer {
                renderView?.presentAvPlayer(self.currentAvPlayerRef(), visible: true)
            }
        }
    }

    func setSubtitleDelayMs(_ offsetMs: Int64) {
        let clamped = max(-10_000, min(10_000, offsetMs))
        stateLock.lock()
        currentSubtitleDelayMs = clamped
        let isMpvBackend = (backend == .mpv)
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        #if canImport(Libmpv) || canImport(MPVKit)
        if isMpvBackend {
            updateMpv(lifecycle) { mpv in
                var seconds = Double(clamped) / 1000.0
                mpv_set_property(mpv, "sub-delay", MPV_FORMAT_DOUBLE, &seconds)
            }
        }
        #endif
    }

    func applyCaptionOptions() {
        if currentBackend() == .avPlayer {
            Self.runOnMainAsync { [weak self] in
                guard let self, self.currentBackend() == .avPlayer else { return }
                self.currentAvPlayerRef()?.currentItem?.textStyleRules = self.engine?.avCaptionRules()
            }
            return
        }
        #if canImport(Libmpv) || canImport(MPVKit)
        mpvSessionQueue.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let lifecycle = self.backend == .mpv ? self.mpvLifecycle : nil
            self.stateLock.unlock()
            lifecycle?.withActiveHandle { mpv in
                for (key, value) in self.engine?.captionOptions ?? [:] {
                    _ = mpv_set_property_string(mpv, key, value)
                }
            }
        }
        #endif
    }
    func applySubUseMargins(_ enabled: Bool) {
        #if canImport(Libmpv) || canImport(MPVKit)
        stateLock.lock()
        let isMpvBackend = (backend == .mpv)
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        if isMpvBackend {
            updateMpv(lifecycle) { mpv in
                mpv_set_property_string(mpv, "sub-use-margins", enabled ? "yes" : "no")
            }
        }
        #else
        _ = enabled
        #endif
    }

    override func play() {
        stateLock.lock()
        let activeBackend = backend
        let generation = openGeneration
        let lifecycle = mpvLifecycle
        // M09: keep currentConfig.playWhenReady synchronized with play() as well as pause().
        if let cfg = currentConfig {
            currentConfig = cfg.withPlayWhenReady(playWhenReady: true)
        }
        stateLock.unlock()
        startStallSampling()
        switch activeBackend {
        case .avPlayer:
            Self.runOnMainAsync { [weak self] in
                self?.applyAvPlaybackIntent(expectedGeneration: generation)
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvStateLock.lock()
            mpvPaused = false
            mpvStateLock.unlock()
            updateMpv(lifecycle, generation: generation) { mpv in
                var pauseFlag: Int32 = 0
                mpv_set_property(mpv, "pause", MPV_FORMAT_FLAG, &pauseFlag)
            }
            updateNowPlayingInfo(isPlaying: true)
            #endif
        case .none:
            break
        }
        engine?.updateSlotPlayWhenReady(slotId: slotId, playWhenReady: true, isPlaying: true)
    }

    override func pause() {
        stateLock.lock()
        let activeBackend = backend
        let generation = openGeneration
        if activeBackend == .avPlayer { bufferPhase = .starting }
        let lifecycle = mpvLifecycle
        // M09: keep currentConfig.playWhenReady synchronized with pause() so AVPlayer -> libmpv
        // Audio Boost handoff never restarts paused playback.
        if let cfg = currentConfig {
            currentConfig = cfg.withPlayWhenReady(playWhenReady: false)
        }
        stallTimer?.cancel()
        stallTimer = nil
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            Self.runOnMainAsync { [weak self] in
                self?.applyAvPlaybackIntent(expectedGeneration: generation)
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            mpvStateLock.lock()
            mpvPaused = true
            mpvStateLock.unlock()
            updateMpv(lifecycle, generation: generation) { mpv in
                var pauseFlag: Int32 = 1
                mpv_set_property(mpv, "pause", MPV_FORMAT_FLAG, &pauseFlag)
            }
            updateNowPlayingInfo(isPlaying: false)
            #endif
        case .none:
            break
        }
        engine?.updateSlotPlayWhenReady(slotId: slotId, playWhenReady: false, isPlaying: false)
    }

    override func setPlayWhenReady(playWhenReady: Bool) {
        if playWhenReady { play() } else { pause() }
    }

    private func seekAvPlayer(to target: CMTime, generation: UInt64) {
        Self.runOnMainAsync { [weak self] in
            guard let self, self.isCurrentGeneration(generation), let player = self.currentAvPlayerRef() else { return }
            self.beginSeek(generation: generation)
            player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self, weak player] finished in
                // A seek within loaded media can finish without a timeControlStatus change.
                guard finished else { return }
                Self.runOnMainAsync {
                    guard let self, let player, self.isCurrentGeneration(generation), self.currentAvPlayerRef() === player else { return }
                    let playing = player.timeControlStatus == .playing
                    self.updateNowPlayingInfo(isPlaying: playing)
                    if playing {
                        self.observeBufferState(generation: generation, playing: true, buffering: false, playbackStarted: true)
                    }
                }
            }
        }
    }

    override func seekTo(positionMs: Int64) {
        let sec = Double(max(0, positionMs)) / 1000.0
        stateLock.lock()
        let generation = openGeneration
        let activeBackend = backend
        let lifecycle = mpvLifecycle
        if activeBackend == .avPlayer, pendingAvStartPositionMs?.generation == generation {
            // Readiness consumes this once and restores the latest play/pause intent.
            // Zero is a valid replacement when the viewer scrubs to the beginning.
            pendingAvStartPositionMs = (generation, max(0, positionMs))
            stateLock.unlock()
            return
        }
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            let time = CMTime(seconds: sec, preferredTimescale: 1000)
            seekAvPlayer(to: time, generation: generation)
        case .mpv:
            // A seek past the end finishes the file before a new time can be read.
            rememberMpvTime("time-pos", max(0, positionMs), generation: generation)
            updateNowPlayingInfo(isPlaying: engine?.slotState(slotId: slotId)?.isPlaying == true)
            #if canImport(Libmpv) || canImport(MPVKit)
            updateMpv(lifecycle, generation: generation) { mpv in
                let secStr = String(format: "%.3f", sec)
                self.mpvCommand(mpv, args: ["seek", secStr, "absolute"])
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
        teardown(syncMain: false)
        clearDisplayCriteriaAfrIfNeeded()
        engine?.deactivateAudioSessionIfNoActiveSlots()
        engine?.updateSlotPlaybackStatus(
            slotId: slotId,
            status: .idle,
            isPlaying: false,
            isBuffering: false,
            isConnecting: false
        )
        engine?.notifyPlaybackActivityChanged()
    }

    func teardown(syncMain: Bool = false) {
        stateLock.lock()
        openGeneration &+= 1
        let closedAccount = openAccount
        openAccount = nil
        stallTimer?.cancel()
        stallTimer = nil
        let loopbackToRevoke = activeSmbLoopbackUrl
        activeSmbLoopbackUrl = nil
        activeSmbFallbackUrl = nil
        stateLock.unlock()
        if let closedAccount { engine?.recordClose(account: closedAccount) }
        AppleSmbClient.shared.revokeStreamingLoopbackUrl(loopbackToRevoke)
        uninstallRemoteCommands(syncMain: syncMain)
        teardownBackends(syncMain: syncMain)
    }

    func applyAudioFocus(focused: Bool, singleVolume: Float) {
        stateLock.lock()
        currentVolume = focused ? (currentConfig?.isMultiView == true ? 1 : singleVolume) : 0
        stateLock.unlock()
        applyEffectiveVolume()
    }

    override func setVolume(volume: Float) {
        stateLock.lock()
        currentVolume = max(0.0, min(1.0, volume))
        stateLock.unlock()
        applyEffectiveVolume()
    }

    override func setAudioGainPercent(percent: Int32) {
        let clamped = PlaybackConstants.shared.clampAudioGainPercent(percent: percent)
        stateLock.lock()
        let previousGain = currentAudioGainPercent
        currentAudioGainPercent = clamped
        stateLock.unlock()
        engine?.updateSlotAudioGainPercent(slotId: slotId, percent: clamped)
        if clamped > 100 && previousGain <= 100 { handoffToMpvForAudioProcessing() }
        applyEffectiveVolume()
    }

    func handoffToMpvForAudioProcessing() {
        #if canImport(Libmpv) || canImport(MPVKit)
        // Never tear down AVPlayer while Picture-in-Picture or AirPlay external playback is active.
        guard !isPictureInPictureActive(), currentAvPlayerRef()?.isExternalPlaybackActive != true else {
            return
        }
        let snapshotPosMs = currentPositionMs()?.int64Value
        stateLock.lock()
        var mpvHandoff: (url: URL, headers: [String: String], config: SlotPlaybackConfig, gen: UInt64, resumeMs: Int64?)?
        if backend == .avPlayer,
           let cfg = currentConfig,
           !currentUrl.isEmpty,
           let url = URL(string: currentUrl),
           Self.isAllowedMediaURL(url) {
            openGeneration &+= 1
            let resumeMs: Int64? = cfg.isLive ? nil : snapshotPosMs
            mpvHandoff = (url: url, headers: currentHeaders, config: cfg, gen: openGeneration, resumeMs: resumeMs)
        }
        stateLock.unlock()
        if let handoff = mpvHandoff {
            DispatchQueue.main.async { [weak self] in
                guard let self, self.isCurrentGeneration(handoff.gen) else { return }
                let renderView = self.currentBoundRenderView() ?? self.engine?.slotRenderViewOnMain(forSlotId: self.slotId)
                self.startMpv(
                    url: handoff.url,
                    headers: handoff.headers,
                    config: handoff.config,
                    renderView: renderView,
                    expectedGeneration: handoff.gen,
                    overrideStartPositionMs: handoff.resumeMs
                )
            }
        }
        #endif
    }

    static func computeMpvVolumePercent(baseVolume: Float, audioGainPercent: Int32) -> Double {
        let clampedVol = Double(max(0.0, min(1.0, baseVolume)))
        let clampedGain = Double(PlaybackConstants.shared.clampAudioGainPercent(percent: audioGainPercent))
        return min(200.0, max(0.0, clampedVol * clampedGain))
    }


    func applyEffectiveVolume() {
        stateLock.lock()
        let activeBackend = backend
        let vol = currentVolume
        let gain = currentAudioGainPercent
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            let scaled = Self.computeAvPlayerVolume(baseVolume: vol, audioGainPercent: gain)
            Self.runOnMainAsync { [weak self] in
                guard let self, let player = self.currentAvPlayerRef() else { return }
                player.volume = scaled
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            updateMpv(lifecycle) { mpv in
                var pct = Self.computeMpvVolumePercent(baseVolume: vol, audioGainPercent: gain)
                mpv_set_property(mpv, "volume", MPV_FORMAT_DOUBLE, &pct)
            }
            #endif
        case .none:
            break
        }
    }

    override func setPlaybackSpeed(speed: Float) {
        let clamped = (speed.isFinite && speed > 0) ? speed : 1.0
        stateLock.lock()
        currentSpeed = clamped
        let activeBackend = backend
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            Self.runOnMainAsync { [weak self] in
                guard let self, let player = self.currentAvPlayerRef() else { return }
                player.defaultRate = clamped
                if player.timeControlStatus != .paused {
                    player.rate = clamped
                }
            }
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            updateMpv(lifecycle) { mpv in
                var sp = Double(clamped)
                mpv_set_property(mpv, "speed", MPV_FORMAT_DOUBLE, &sp)
            }
            #endif
        case .none:
            return
        }
        updateNowPlayingInfo(isPlaying: engine?.slotState(slotId: slotId)?.isPlaying == true)
    }

    override func setAudioDelayMs(delayMs: Int64) {
        stateLock.lock()
        currentAudioDelayMs = delayMs
        let isMpvBackend = (backend == .mpv)
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        if !isMpvBackend && delayMs != 0 { handoffToMpvForAudioProcessing() }
        #if canImport(Libmpv) || canImport(MPVKit)
        if isMpvBackend {
            updateMpv(lifecycle) { mpv in
                var sec = Double(delayMs) / 1000.0
                mpv_set_property(mpv, "audio-delay", MPV_FORMAT_DOUBLE, &sec)
            }
        }
        #endif
    }

    override func setLoudnessMode(mode: BroadcastLoudnessMode) {
        stateLock.lock()
        currentLoudnessMode = mode
        let isMpvBackend = (backend == .mpv)
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        if !isMpvBackend && mode != .off { handoffToMpvForAudioProcessing() }
        #if canImport(Libmpv) || canImport(MPVKit)
        if isMpvBackend {
            updateMpv(lifecycle) { mpv in
                let filter: String
                switch mode {
                case .off: filter = ""
                case .standard: filter = "lavfi=[loudnorm=I=-16:TP=-1.5:LRA=11]"
                case .speech: filter = "lavfi=[dynaudnorm=f=150:g=15]"
                case .night: filter = "lavfi=[acompressor=threshold=-18dB:ratio=4:attack=20:release=250]"
                default: filter = ""
                }
                mpv_set_property_string(mpv, "af", filter)
            }
        }
        #endif
    }

    override func selectTrack(type: TrackType, trackId: String?) {
        stateLock.lock()
        let selection = trackId.flatMap { $0.isEmpty ? nil : $0 } ?? "no"
        if type == .audio { selectedAudioOverride = selection }
        if type == .text { selectedSubtitleOverride = selection }
        let activeBackend = backend
        let lifecycle = mpvLifecycle
        let generation = openGeneration
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            selectAvPlayerTrack(type: type, trackId: trackId)
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            let property = type == .audio ? "aid" : "sid"
            mpvSessionQueue.async { [weak self] in
                guard let self, self.isCurrentGeneration(generation), let lifecycle,
                      lifecycle.acceptedGenerationMatches(generation) else { return }
                lifecycle.withActiveHandle { mpv in
                    guard self.isCurrentGeneration(generation) else { return }
                    if mpv_set_property_string(mpv, property, selection) >= 0 {
                        self.refreshMpvTracks(mpv, expectedGeneration: generation)
                    }
                }
            }
            #endif
        case .none:
            break
        }
    }

    override func setVideoDecoderOverride(mode: VideoDecoderMode?) {
        stateLock.lock()
        currentDecoderOverride = mode
        let effectiveMode = Self.effectiveVideoDecoderMode(
            override: mode,
            defaultMode: currentConfig?.engineConfig.videoDecoderMode
        )
        let isMpvBackend = (backend == .mpv)
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        #if canImport(Libmpv) || canImport(MPVKit)
        if isMpvBackend {
            updateMpv(lifecycle) { mpv in
                mpv_set_property_string(mpv, "hwdec", effectiveMode == .software ? "no" : "videotoolbox")
            }
        }
        #endif
    }

    static func bufferMilliseconds(_ seconds: Double) -> Int64 {
        let ms = seconds * 1000
        guard ms.isFinite, ms > 0, ms < Double(Int64.max) else { return 0 }
        return Int64(ms)
    }

    // Loaded ranges can be discontinuous after a seek. Only the range containing
    // the playhead contributes playable time to the diagnostics HUD.
    static func avBufferAheadMs(position: CMTime, loadedRanges: [NSValue]) -> Int64 {
        let now = CMTimeGetSeconds(position)
        guard now.isFinite else { return 0 }
        for value in loadedRanges {
            let range = value.timeRangeValue
            let start = CMTimeGetSeconds(range.start)
            let end = CMTimeGetSeconds(CMTimeAdd(range.start, range.duration))
            if start <= now && now < end {
                return bufferMilliseconds(end - now)
            }
        }
        return 0
    }

    static func avBufferedPositionMs(position: CMTime, loadedRanges: [NSValue]) -> Int64 {
        let playhead = bufferMilliseconds(CMTimeGetSeconds(position))
        let ahead = avBufferAheadMs(position: position, loadedRanges: loadedRanges)
        return playhead + min(ahead, Int64.max - playhead)
    }

    static func thermalSeverity(_ state: ProcessInfo.ThermalState) -> Int32 {
        switch state {
        case .nominal: return 0
        case .fair: return 1
        case .serious: return 3
        case .critical: return 4
        @unknown default: return 0
        }
    }

    override func snapshotDiagnostics() -> StreamDiagnosticsSnapshot {
        let st = engine?.slotState(slotId: slotId)
        stateLock.lock()
        let activeBackend = backend
        let cfgSnapshot = currentConfig
        let overrideSnapshot = currentDecoderOverride
        let speedSnapshot = currentSpeed
        let playerRef = avPlayer
        let stalls = rebufferCount
        let mpvDiag = cachedMpvDiagnostics
        stateLock.unlock()

        var audioMime = ""
        let telemetry = engine?.formatTelemetry(forSlotId: slotId) ?? AppleFormatBadgeTelemetry()
        let videoCodec = activeBackend == .avPlayer ? telemetry.videoCodec : mpvDiag.videoCodec
        var audioChannels: Int32 = telemetry.audioChannels > 0 ? telemetry.audioChannels : 2
        var audioSampleRate: Int32 = telemetry.audioSampleRateHz > 0 ? telemetry.audioSampleRateHz : 48000
        var bufferAheadMs: Int64 = 0
        var videoBitrateKbps: Int32 = 0
        var droppedFrames: Int32 = 0
        let decoderLabel: String

        if activeBackend == .avPlayer {
            decoderLabel = "AVPlayer (VideoToolbox)"
            if let item = playerRef?.currentItem {
                bufferAheadMs = Self.avBufferAheadMs(position: item.currentTime(), loadedRanges: item.loadedTimeRanges)
                if let event = item.accessLog()?.events.last {
                    if event.indicatedBitrate > 0 {
                        videoBitrateKbps = Int32(event.indicatedBitrate / 1000.0)
                    }
                    droppedFrames = Int32(max(0, event.numberOfDroppedVideoFrames))
                }
            }
        } else {
            let effectiveDecoder = Self.effectiveVideoDecoderMode(
                override: overrideSnapshot,
                defaultMode: cfgSnapshot?.engineConfig.videoDecoderMode
            )
            if effectiveDecoder == .software {
                decoderLabel = "MPVKit (Software FFmpeg + gpu-next)"
            } else {
                decoderLabel = "MPVKit (gpu-next / MoltenVK + VideoToolbox)"
            }
            // A-BUG-1: Serve cached libmpv diagnostics populated on the mpv event thread (never block @MainActor).
            bufferAheadMs = mpvDiag.bufferAheadMs
            if !mpvDiag.audioMime.isEmpty { audioMime = mpvDiag.audioMime }
            if mpvDiag.audioChannels > 0 { audioChannels = mpvDiag.audioChannels }
            if mpvDiag.audioSampleRate > 0 { audioSampleRate = mpvDiag.audioSampleRate }
            videoBitrateKbps = mpvDiag.videoBitrateKbps
            droppedFrames = mpvDiag.droppedFrames
        }

        let effectiveAudioMime = audioMime.isEmpty ? telemetry.audioMime : audioMime
        let effectiveHdr = (st?.hdrFormat ?? "SDR") != "SDR" ? (st?.hdrFormat ?? "SDR") : telemetry.hdrFormat

        return StreamDiagnosticsSnapshot(
            videoWidth: st?.videoWidth ?? telemetry.width,
            videoHeight: st?.videoHeight ?? telemetry.height,
            frameRate: st?.videoFpsFloat ?? telemetry.fps,
            videoMime: "",
            videoCodec: videoCodec,
            videoBitrateKbps: videoBitrateKbps,
            bitrateEstimated: false,
            audioMime: effectiveAudioMime,
            audioChannels: audioChannels,
            audioSampleRateHz: audioSampleRate,
            bufferedDurationMs: bufferAheadMs,
            droppedFrames: droppedFrames,
            decoderMode: decoderLabel,
            isLive: cfgSnapshot?.isLive ?? true,
            playbackSpeed: speedSnapshot,
            hdrFormat: effectiveHdr,
            audioUnderrunCount: 0,
            rebufferCount: stalls,
            hdr10PlusPresent: telemetry.hdr10PlusPresent,
            dolbyVisionProfile: telemetry.dolbyVisionProfile,
            audioObjectFormat: telemetry.audioObjectFormat,
            isImaxEnhanced: telemetry.isImaxEnhanced,
            thermalStatus: Self.thermalSeverity(ProcessInfo.processInfo.thermalState),
            audioOutput: nil
        )
    }

    override func currentPositionMs() -> KotlinLong? {
        stateLock.lock()
        let activeBackend = backend
        let gen = openGeneration
        let playerRef = avPlayer
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            guard let player = playerRef else { return nil }
            let sec = CMTimeGetSeconds(player.currentTime())
            guard sec.isFinite && sec >= 0 else { return nil }
            return KotlinLong(value: Int64(sec * 1000.0))
        case .mpv:
            return mpvTime("time-pos", lifecycle: lifecycle, generation: gen).map { KotlinLong(value: $0) }
        case .none:
            return nil
        }
    }

    override func durationMs() -> KotlinLong? {
        stateLock.lock()
        let activeBackend = backend
        let gen = openGeneration
        let playerRef = avPlayer
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            guard let item = playerRef?.currentItem else { return nil }
            let sec = CMTimeGetSeconds(item.duration)
            guard sec.isFinite && sec > 0 else { return nil }
            return KotlinLong(value: Int64(sec * 1000.0))
        case .mpv:
            guard let ms = mpvTime("duration", lifecycle: lifecycle, generation: gen), ms > 0 else { return nil }
            return KotlinLong(value: ms)
        case .none:
            return nil
        }
    }

    private func mpvTime(_ property: String, lifecycle _: AppleMpvLifecycleCoordinator?, generation: UInt64) -> Int64? {
        // A-BUG-1: Serve strictly from cached observed-property state populated on the mpv event thread
        // (never call blocking synchronous `mpv_get_property` on `@MainActor`).
        stateLock.lock()
        defer { stateLock.unlock() }
        return openGeneration == generation ? lastMpvTimes[property] : nil
    }

    func rememberMpvTime(_ property: String, _ milliseconds: Int64, generation: UInt64) {
        stateLock.lock()
        defer { stateLock.unlock() }
        if openGeneration == generation { lastMpvTimes[property] = milliseconds }
    }

    func updateCachedMpvDiagnostics(
        _ snapshot: MpvCachedDiagnostics,
        liveBehindMs: Int64?,
        seekableEndSec: Double? = nil,
        generation: UInt64
    ) {
        stateLock.lock()
        defer { stateLock.unlock() }
        if openGeneration == generation {
            cachedMpvDiagnostics = snapshot
            cachedMpvLiveBehindMs = liveBehindMs
            if let seekableEndSec, seekableEndSec.isFinite, seekableEndSec > 0 {
                cachedMpvSeekableEndSec = seekableEndSec
            }
        }
    }

    override func bufferedPositionMs() -> Int64 {
        stateLock.lock()
        let activeBackend = backend
        let playerRef = avPlayer
        let cacheTimeMs = lastMpvTimes["demuxer-cache-time"]
        let posMs = lastMpvTimes["time-pos"]
        let aheadMs = lastMpvTimes["demuxer-cache-duration"]
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            guard let item = playerRef?.currentItem else { return 0 }
            return Self.avBufferedPositionMs(position: item.currentTime(), loadedRanges: item.loadedTimeRanges)
        case .mpv:
            if let cacheTimeMs, cacheTimeMs >= 0 {
                return cacheTimeMs
            }
            if posMs != nil || aheadMs != nil {
                return max(0, (posMs ?? 0) + (aheadMs ?? 0))
            }
            return 0
        case .none:
            return 0
        }
    }

    override func currentLiveOffsetMs() -> KotlinLong? {
        stateLock.lock()
        let activeBackend = backend
        let playerRef = avPlayer
        let cachedBehind = cachedMpvLiveBehindMs
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            guard let item = playerRef?.currentItem,
                  let range = item.seekableTimeRanges.last?.timeRangeValue else { return nil }
            let liveEdgeSec = CMTimeGetSeconds(CMTimeAdd(range.start, range.duration))
            let curSec = CMTimeGetSeconds(item.currentTime())
            guard liveEdgeSec.isFinite, curSec.isFinite else { return nil }
            return KotlinLong(value: max(0, Int64((liveEdgeSec - curSec) * 1000.0)))
        case .mpv:
            return cachedBehind.map { KotlinLong(value: $0) }
        case .none:
            return nil
        }
    }

    override func liveBehindOffsetMs() -> Int64 {
        currentLiveOffsetMs()?.int64Value ?? 0
    }

    static func liveEdgeTarget(range: CMTimeRange?) -> CMTime? {
        guard let range, range.start.isNumeric, range.duration.isNumeric, range.duration.seconds > 0 else { return nil }
        let end = CMTimeAdd(range.start, range.duration)
        guard end.isNumeric else { return nil }
        return CMTimeMaximum(range.start, CMTimeSubtract(end, CMTime(seconds: 1.5, preferredTimescale: 1000)))
    }

    override func jumpToLiveEdge() -> Bool {
        stateLock.lock()
        let generation = openGeneration
        let activeBackend = backend
        let playerRef = avPlayer
        let lifecycle = mpvLifecycle
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            guard let item = playerRef?.currentItem else { return false }
            if let target = Self.liveEdgeTarget(range: item.seekableTimeRanges.last?.timeRangeValue) {
                seekAvPlayer(to: target, generation: generation)
                return true
            }
            if let dur = durationMs()?.int64Value, dur > 0 {
                seekTo(positionMs: max(0, dur - 1500))
                return true
            }
            return false
        case .mpv:
            #if canImport(Libmpv) || canImport(MPVKit)
            if let dur = durationMs()?.int64Value, dur > 0 {
                seekTo(positionMs: max(0, dur - 1500))
                return true
            }
            // M137 / A-BUG-1: Never block @MainActor with synchronous mpv_get_property_string.
            // Use the cached seekable end (populated by the mpv event thread) to decide availability,
            // then dispatch the fresh demuxer-cache-state query + seek off-main via updateMpv.
            stateLock.lock()
            let cachedEnd = (openGeneration == generation)
                ? (cachedMpvSeekableEndSec ?? lastMpvTimes["demuxer-cache-time"].map { Double($0) / 1000.0 })
                : nil
            stateLock.unlock()
            guard let fallbackEnd = cachedEnd, fallbackEnd.isFinite, fallbackEnd > 0, lifecycle != nil else {
                return false
            }
            updateMpv(lifecycle, generation: generation) { [weak self] mpv in
                guard let self else { return }
                let liveEnd: Double
                if let cacheJson = self.mpvGetString(mpv, "demuxer-cache-state"),
                   let freshEnd = Self.parseMpvSeekableEndSeconds(fromCacheStateJson: cacheJson),
                   freshEnd.isFinite, freshEnd > 0 {
                    liveEnd = freshEnd
                } else {
                    liveEnd = fallbackEnd
                }
                let targetSec = max(0, liveEnd - 1.5)
                self.mpvCommand(mpv, args: ["seek", String(format: "%.3f", targetSec), "absolute"])
            }
            return true
            #else
            return false
            #endif
        case .none:
            return true
        }
    }

    override func resetRetryFlags() { engine?.resetSlotRetryFlags(slotId: slotId) }
    override func markFormatFlipAttempted() { engine?.markSlotFormatFlipAttempted(slotId: slotId) }
    override func markAudioExtensionRetryAttempted() { engine?.markSlotAudioExtensionRetryAttempted(slotId: slotId) }
    override func markCodecRetryAttempted() { engine?.markSlotCodecRetryAttempted(slotId: slotId) }
    override func markJellyfinTranscodeFallbackAttempted() { engine?.markSlotJellyfinTranscodeFallbackAttempted(slotId: slotId) }
    override func ownsCapacityLease() -> Bool { true }


    // MARK: - Backend Selection & Setup

    static func resolveBackendName(
        forUrlString urlString: String,
        preference: PlaybackEnginePreference,
        hasLibmpv: Bool,
        forcedFormat: StreamFormat = .auto,
        isMultiView: Bool = false,
        preferExtensionAudio: Bool = false,
        forceSoftwareDecoder: Bool = false,
        hasExternalSubtitles: Bool = false,
        requiresAudioBoost: Bool = false,
        requiresAudioDsp: Bool = false,
        requiresPictureAdjustments: Bool = false
    ) -> String {
        guard hasLibmpv else { return "AVPlayer" }
        // M234/M236: Route HLS to libmpv when Broadcast Loudness, Audio Sync, or Stereo Downmix is active.
        if forceSoftwareDecoder || isMultiView || preferExtensionAudio || requiresAudioBoost || requiresAudioDsp || requiresPictureAdjustments {
            return "libmpv"
        }
        switch preference {
        case .compatibility:
            return "libmpv"
        case .primary:
            let ext = URL(string: urlString)?.pathExtension.lowercased() ?? ""
            if hasExternalSubtitles || forcedFormat == .progressiveTs || forcedFormat == .dash ||
                (forcedFormat != .hls && ["ts", "m2ts", "mkv", "mpd", "webm"].contains(ext)) {
                return "libmpv"
            }
            return "AVPlayer"
        default:
            if hasExternalSubtitles || forcedFormat == .progressiveTs || forcedFormat == .dash {
                return "libmpv"
            }
            let lower = urlString.lowercased()
            if lower.contains(".m3u8") || forcedFormat == .hls {
                return "AVPlayer"
            }
            // All other formats use MPVKit, including raw transport streams and Matroska.
            return "libmpv"
        }
    }

    private func shouldUseMpvBackend(url: URL, config: SlotPlaybackConfig) -> Bool {
        #if canImport(Libmpv) || canImport(MPVKit)
        let hasLibmpv = true
        #else
        let hasLibmpv = false
        #endif
        let effectiveSoftware = Self.effectiveVideoDecoderMode(
            override: config.videoDecoderOverride,
            defaultMode: config.engineConfig.videoDecoderMode
        ) == .software
        stateLock.lock()
        let effectiveGain = max(config.engineConfig.clampedAudioGainPercent, currentAudioGainPercent)
        let effectiveLoudnessActive = config.loudnessMode != .off
            || currentLoudnessMode != .off
            || config.engineConfig.broadcastLoudnessMode != .off
        let effectiveAudioDelayActive = config.engineConfig.audioSyncOffsetMs != 0
            || currentAudioDelayMs != 0
        stateLock.unlock()
        return Self.resolveBackendName(
            forUrlString: url.absoluteString,
            preference: config.engineConfig.playbackEnginePreference,
            hasLibmpv: hasLibmpv,
            forcedFormat: config.forcedFormat,
            isMultiView: config.isMultiView,
            preferExtensionAudio: config.preferExtensionAudio,
            forceSoftwareDecoder: effectiveSoftware,
            hasExternalSubtitles: !config.activeSubtitles.isEmpty,
            requiresAudioBoost: effectiveGain > 100,
            requiresAudioDsp: effectiveLoudnessActive || effectiveAudioDelayActive || config.engineConfig.stereoDownmix,
            requiresPictureAdjustments: engine?.currentPictureAdjustmentsSnapshot().isDefault == false
        ) == "libmpv"
    }

    private func buildRequestHeaders(resolved: ResolvedPlaybackRequest) -> [String: String] {
        // H12: omit remote provider User-Agent / headers for verified app-owned Companion or SMB loopback URLs.
        if let parsedUrl = URL(string: resolved.url),
           (LanDvrCompanionClient.shared.isRegisteredLoopbackUrl(parsedUrl)
               || AppleSmbClient.shared.isRegisteredLoopbackUrl(parsedUrl)) {
            return [:]
        }
        var headers: [String: String] = [:]
        for (k, v) in resolved.headers {
            let ck = Self.stripCrlf(k)
            let cv = Self.stripCrlf(v)
            if !ck.isEmpty { headers[ck] = cv }
        }
        if !resolved.userAgent.isEmpty {
            headers["User-Agent"] = Self.stripCrlf(resolved.userAgent)
        }
        return headers
    }


    static func stripCrlf(_ raw: String) -> String {
        raw.replacingOccurrences(of: "\r", with: "").replacingOccurrences(of: "\n", with: "")
    }


    func teardownBackends(
        syncMain: Bool,
        preserveMpvForReuse: Bool = false,
        preserveAvPlayerForReuse: Bool = false
    ) {
        _ = syncMain
        stateLock.lock()
        backend = .none
        bufferPhase = .starting
        let routeToRevoke = activeProxyRouteId
        activeProxyRouteId = nil
        let subRoutesToRevoke = activeSubtitleProxyRouteIds
        activeSubtitleProxyRouteIds.removeAll()
        attachedSidecarsByEffectiveUrl.removeAll()
        let shouldClearMediaSession = (currentConfig?.enableMediaSession == true && currentConfig?.isMultiView != true)
        let oldLifecycle: AppleMpvLifecycleCoordinator?
        if preserveMpvForReuse {
            oldLifecycle = nil
        } else {
            oldLifecycle = mpvLifecycle
            mpvLifecycle = nil
            mpvStructuralKey = nil
            lastAppliedMpvAspectMode = nil
        }
        let playerToRelease: AVPlayer?
        if preserveAvPlayerForReuse {
            playerToRelease = nil
        } else {
            playerToRelease = avPlayer
            avPlayer = nil
        }
        let statusObsToInvalidate = statusObserver
        statusObserver = nil
        pendingAvStartPositionMs = nil
        let presentationSizeObsToInvalidate = presentationSizeObserver
        presentationSizeObserver = nil
        let tracksObsToInvalidate = tracksObserver
        tracksObserver = nil
        lastAvPresentationSize = .zero
        let displayReadyToInvalidate = displayReadyObserver
        displayReadyObserver = nil
        observedDisplayLayer = nil
        let rateObsToInvalidate = rateObserver
        rateObserver = nil
        let endObsToRemove = endObserver
        endObserver = nil
        let stallObsToRemove = stallObserver
        stallObserver = nil
        let errorObsToRemove = errorObserver
        errorObserver = nil
        let renderViewToClear = boundRenderView
        boundRenderView = nil
        #if !os(tvOS)
        let pipControllerToClear: AVPictureInPictureController?
        let pipDelegateToClear: PipStateDelegate?
        let pipAvailabilityToClear: NSKeyValueObservation?
        if preserveAvPlayerForReuse {
            pipControllerToClear = nil
            pipDelegateToClear = nil
            pipAvailabilityToClear = nil
        } else {
            pipAvailabilityToClear = pipAvailabilityObserver
            pipAvailabilityObserver = nil
            pipStarting = false
            pipControllerToClear = pipController
            pipController = nil
            pipDelegateToClear = pipDelegate
            pipDelegate = nil
            pipActiveFlag = false
        }
        #endif
        stateLock.unlock()

        AppleOriginBoundAuthProxy.shared.revokeRoute(routeToRevoke)
        subRoutesToRevoke.forEach { AppleOriginBoundAuthProxy.shared.revokeRoute($0) }
        engine?.clearFormatTelemetry(slotId: cachedSlotId)

        // All AVPlayer, KVO, NotificationCenter, PiP, and UIView/CALayer teardown is confined
        // to the Main Thread using detached local references (never depending on `[weak self]`,
        // so observers and layers are always cleaned up even during `deinit`).
        Self.runOnMainAsync {
            playerToRelease?.pause()
            playerToRelease?.replaceCurrentItem(with: nil)
            statusObsToInvalidate?.invalidate()
            presentationSizeObsToInvalidate?.invalidate()
            tracksObsToInvalidate?.invalidate()
            displayReadyToInvalidate?.invalidate()
            rateObsToInvalidate?.invalidate()
            if let endObsToRemove {
                NotificationCenter.default.removeObserver(endObsToRemove)
            }
            if let stallObsToRemove {
                NotificationCenter.default.removeObserver(stallObsToRemove)
            }
            if let errorObsToRemove {
                NotificationCenter.default.removeObserver(errorObsToRemove)
            }
            if !preserveAvPlayerForReuse,
               let renderViewToClear,
               renderViewToClear.avPlayerLayer.player == nil || renderViewToClear.avPlayerLayer.player === playerToRelease {
                renderViewToClear.presentAvPlayer(nil, visible: false)
            }
            #if !os(tvOS)
            pipAvailabilityToClear?.invalidate()
            if let pipControllerToClear {
                pipControllerToClear.canStartPictureInPictureAutomaticallyFromInline = false
                if pipControllerToClear.isPictureInPictureActive {
                    pipControllerToClear.stopPictureInPicture()
                }
                pipControllerToClear.delegate = nil
            }
            _ = pipDelegateToClear
            #endif
        }

        // Drain the displaced libmpv lifecycle asynchronously on the slot's serial mpvSessionQueue
        // so the Main Thread is never blocked AND any subsequent startMpv waits cleanly for the old
        // Vulkan/MoltenVK swapchain to release CAMetalLayer before initializing the new handle.
        if let oldLifecycle {
            mpvSessionQueue.async {
                oldLifecycle.teardown(waitForCompletion: true)
            }
        }

        // M149: Keep tvOS preferredDisplayCriteria across zaps; stop(clearItems:)/releaseSlot clear it on exit.
        #if canImport(MediaPlayer)
        if shouldClearMediaSession && !preserveMpvForReuse && !preserveAvPlayerForReuse {
            Self.runOnMainAsync {
                MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
            }
        }
        #endif
    }
}
