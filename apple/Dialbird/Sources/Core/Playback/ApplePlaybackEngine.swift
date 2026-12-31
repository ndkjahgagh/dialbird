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
    private var lastErrorHttpStatusBySlot: [Int32: Int32] = [:]
    private var streamLockRevisionCounter: UInt64 = 0

    let audioSessionLock = NSLock()
    var audioSessionActive: Bool = false
    var audioSessionConfiguredForHdmi: Bool? = nil
    /// H40 / U02: Invoked on main queue with the opaque Kotlin PiP owner token (or nil for single player) when slot 0 exits Picture-in-Picture.
    var onSlot0PipEnded: ((Int64?) -> Void)? = nil
    var onPipAvailabilityChanged: (() -> Void)?
    private var _slot0PipOwnerToken: Int64? = nil

    func setSlot0PipOwnerToken(_ token: Int64?) {
        telemetryLock.lock()
        _slot0PipOwnerToken = token
        telemetryLock.unlock()
    }

    func currentSlot0PipOwnerToken() -> Int64? {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return _slot0PipOwnerToken
    }

    func clearSlot0PipOwnerToken(matching expectedToken: Int64?) {
        telemetryLock.lock()
        if expectedToken == nil || _slot0PipOwnerToken == expectedToken {
            _slot0PipOwnerToken = nil
        }
        telemetryLock.unlock()
    }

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

    // KT-93147: Override NSObject.description in pure Swift on subclasses of abstract Kotlin classes
    // so Foundation/XCTest/logging string interpolation never enters -[KotlinBase description].
    override var description: String {
        "ApplePlaybackEngine"
    }

    override var debugDescription: String {
        description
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

    override func isSlotAudibleForCapacity(slotId: Int32) -> Bool {
        if slotState(slotId: slotId)?.isMultiView == true {
            return focusedAudioSlotId == slotId
        }
        if slotId == 0 { return true }
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        guard let handle else { return false }
        handle.stateLock.lock()
        let audible = handle.currentVolume > 0
        handle.stateLock.unlock()
        return audible
    }

    override func stopForCapacityPreemption(slotId: Int32) {
        handlesLock.lock()
        let handle = handles[slotId]
        handlesLock.unlock()
        handle?.teardown(syncMain: false)
        handle?.clearDisplayCriteriaAfrIfNeeded()
        super.stopForCapacityPreemption(slotId: slotId)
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
            handle.teardown(syncMain: syncMain, releaseLease: clearKotlinState)
            handle.clearDisplayCriteriaAfrIfNeeded()
            if clearKotlinState {
                removeSlotState(slotId: handle.cachedSlotId)
            }
        }

        telemetryLock.lock()
        formatTelemetryBySlot.removeAll()
        lastErrorHttpStatusBySlot.removeAll()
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
        lastErrorHttpStatusBySlot.removeValue(forKey: slotId)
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

    func recordSlotHttpError(slotId: Int32, statusCode: Int32?) {
        telemetryLock.lock()
        if let statusCode {
            lastErrorHttpStatusBySlot[slotId] = statusCode
        } else {
            lastErrorHttpStatusBySlot.removeValue(forKey: slotId)
        }
        telemetryLock.unlock()
    }

    func lastSlotHttpError(slotId: Int32 = 0) -> Int32? {
        telemetryLock.lock()
        defer { telemetryLock.unlock() }
        return lastErrorHttpStatusBySlot[slotId]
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

/// Generation- and sequence-scoped tracker separating backend-confirmed presentation position from
/// in-flight seek targets so optimistic seeks never leak into persistence or remote progress (P06).
struct AppleSeekPositionTracker: Equatable, Sendable {
    struct PendingSeek: Equatable, Sendable {
        let generation: UInt64
        let sequence: UInt64
        let targetMs: Int64
    }

    private static let maxSequenceValue: UInt64 = (UInt64.max >> 1)

    private(set) var generation: UInt64 = 0
    private(set) var nextSequence: UInt64 = 0
    private(set) var confirmedMs: Int64? = nil
    private(set) var pendingSeek: PendingSeek? = nil
    private(set) var lastCompletedSequence: UInt64 = 0
    private(set) var restartObservedSequence: UInt64 = 0

    mutating func reset(generation newGeneration: UInt64) {
        generation = newGeneration
        confirmedMs = nil
        pendingSeek = nil
        lastCompletedSequence = 0
        restartObservedSequence = 0
    }

    @discardableResult
    mutating func beginSeek(generation gen: UInt64, targetMs: Int64) -> UInt64? {
        guard gen == generation else { return nil }
        if nextSequence >= Self.maxSequenceValue {
            nextSequence = 1
        } else {
            nextSequence &+= 1
            if nextSequence == 0 { nextSequence = 1 }
        }
        pendingSeek = PendingSeek(generation: gen, sequence: nextSequence, targetMs: max(0, targetMs))
        return nextSequence
    }

    mutating func markSeekCommandCompleted(generation gen: UInt64, sequence: UInt64, succeeded: Bool) {
        guard gen == generation, sequence > 0 else { return }
        if sequence > lastCompletedSequence {
            lastCompletedSequence = sequence
        }
        if !succeeded, let active = pendingSeek, active.sequence == sequence {
            // Rejected/aborted seek clears pending without promoting targetMs into confirmedMs.
            pendingSeek = nil
        }
    }

    mutating func markPlaybackRestartObserved(generation gen: UInt64) {
        guard gen == generation else { return }
        if lastCompletedSequence > restartObservedSequence {
            restartObservedSequence = lastCompletedSequence
        }
    }

    func canConfirmPendingSeekFromTimePos(generation gen: UInt64) -> Bool {
        guard gen == generation, let active = pendingSeek, active.generation == gen else { return false }
        return lastCompletedSequence >= active.sequence && restartObservedSequence >= active.sequence
    }

    @discardableResult
    mutating func confirmSeek(
        generation gen: UInt64,
        sequence: UInt64?,
        confirmedPositionMs: Int64?,
        requireCompletedCommand: Bool = false
    ) -> Int64? {
        guard gen == generation else { return nil }
        if let sequence, let active = pendingSeek, active.sequence != sequence {
            return nil
        }
        if requireCompletedCommand {
            guard let active = pendingSeek, active.generation == gen else { return nil }
            guard lastCompletedSequence >= active.sequence else { return nil }
        }
        // P06: Never promote pendingSeek.targetMs into confirmedMs when confirmedPositionMs is nil or invalid.
        guard let confirmedPositionMs, confirmedPositionMs >= 0 else {
            return nil
        }
        pendingSeek = nil
        confirmedMs = confirmedPositionMs
        return confirmedPositionMs
    }

    mutating func cancelSeek(generation gen: UInt64, sequence: UInt64? = nil) {
        guard gen == generation else { return }
        if let sequence, let active = pendingSeek, active.sequence != sequence {
            return
        }
        pendingSeek = nil
    }

    mutating func observeConfirmedTime(_ ms: Int64, generation gen: UInt64) {
        guard gen == generation, ms >= 0 else { return }
        // Ignore pre-seek stale clock ticks while a seek is awaiting backend confirmation.
        guard pendingSeek == nil else { return }
        confirmedMs = ms
    }

    func confirmedPositionMs(for gen: UInt64) -> Int64? {
        generation == gen ? confirmedMs : nil
    }

    func pendingSeekPositionMs(for gen: UInt64) -> Int64? {
        guard generation == gen, let pending = pendingSeek, pending.generation == gen else { return nil }
        return pending.targetMs
    }

    func effectivePositionMs(for gen: UInt64) -> Int64? {
        pendingSeekPositionMs(for: gen) ?? confirmedPositionMs(for: gen)
    }
}

/// Semantic track descriptor captured before AVPlayer -> libmpv handoff (U04).
struct PendingMpvTrackDescriptor: Equatable, Sendable {
    let languageTag: String
    let role: String
    let title: String
    let channelCount: Int32
    let isForced: Bool
    let isSdh: Bool
    let isExplicitOff: Bool
}

/// Generation-scoped track and pause state carried across AVPlayer -> libmpv handoff (U04).
/// Tracks audio, subtitle, and paused handoff independently while honoring newer user actions.
struct PendingMpvTrackHandoff: Equatable, Sendable {
    static let defaultTimeoutSec: TimeInterval = 5.0

    struct ResolutionPlan: Equatable, Sendable {
        let matchedAudioTrackId: String?
        let matchedSubtitleTrackId: String?
        let shouldApplyPaused: Bool
        let didResolveAny: Bool
    }

    let generation: UInt64
    private(set) var pendingAudio: PendingMpvTrackDescriptor?
    private(set) var pendingSubtitle: PendingMpvTrackDescriptor?
    private(set) var pendingPausedState: Bool?
    private(set) var userOverrodePlayPauseDuringHandoff: Bool = false
    private(set) var userSelectedAudioDuringHandoff: Bool = false
    private(set) var userSelectedSubtitleDuringHandoff: Bool = false
    let createdAtUptimeSec: TimeInterval
    let timeoutSec: TimeInterval

    init(
        generation: UInt64,
        audio: PendingMpvTrackDescriptor?,
        subtitle: PendingMpvTrackDescriptor?,
        wasPaused: Bool,
        createdAtUptimeSec: TimeInterval = ProcessInfo.processInfo.systemUptime,
        timeoutSec: TimeInterval = defaultTimeoutSec
    ) {
        self.generation = generation
        self.pendingAudio = audio
        self.pendingSubtitle = subtitle
        self.pendingPausedState = wasPaused ? true : nil
        self.createdAtUptimeSec = createdAtUptimeSec
        self.timeoutSec = timeoutSec
    }

    var audio: PendingMpvTrackDescriptor? { pendingAudio }
    var subtitle: PendingMpvTrackDescriptor? { pendingSubtitle }
    var wasPaused: Bool { pendingPausedState == true }

    var isFullyResolved: Bool {
        pendingAudio == nil && pendingSubtitle == nil && pendingPausedState == nil
    }

    func isExpired(nowUptimeSec: TimeInterval = ProcessInfo.processInfo.systemUptime) -> Bool {
        timeoutSec > 0 && (nowUptimeSec - createdAtUptimeSec) >= timeoutSec
    }

    mutating func recordUserPlayPauseOverride() {
        userOverrodePlayPauseDuringHandoff = true
        pendingPausedState = nil
    }

    mutating func recordUserTrackSelection(isAudio: Bool) {
        if isAudio {
            userSelectedAudioDuringHandoff = true
            pendingAudio = nil
        } else {
            userSelectedSubtitleDuringHandoff = true
            pendingSubtitle = nil
        }
    }

    mutating func resolveAvailableTracks(
        audioTracks: [MediaTrackOption],
        subtitleTracks: [MediaTrackOption],
        nowUptimeSec: TimeInterval = ProcessInfo.processInfo.systemUptime,
        matchTrack: (PendingMpvTrackDescriptor, [MediaTrackOption]) -> String? = { desc, candidates in
            AppleModelBuilders.shared.matchHandoffTrack(
                languageTag: desc.languageTag,
                role: desc.role,
                title: desc.title,
                channelCount: desc.channelCount,
                isForced: desc.isForced,
                isSdh: desc.isSdh,
                isExplicitOff: desc.isExplicitOff,
                candidates: candidates
            )
        }
    ) -> ResolutionPlan {
        let expired = isExpired(nowUptimeSec: nowUptimeSec)
        var resolvedAudioId: String? = nil
        var resolvedSubtitleId: String? = nil
        var applyPaused = false
        var resolvedAny = false

        // Resolve audio handoff independently once audio tracks appear (never drops pendingSubtitle).
        if let audioDesc = pendingAudio, !userSelectedAudioDuringHandoff {
            if !audioTracks.isEmpty {
                resolvedAudioId = matchTrack(audioDesc, audioTracks)
                pendingAudio = nil
                resolvedAny = true
            } else if expired {
                pendingAudio = nil
            }
        }

        // Resolve subtitle handoff independently once subtitle tracks appear (keeps waiting for late sidecars until matched or timeout).
        if let subDesc = pendingSubtitle, !userSelectedSubtitleDuringHandoff {
            if subDesc.isExplicitOff {
                resolvedSubtitleId = "no"
                pendingSubtitle = nil
                resolvedAny = true
            } else if !subtitleTracks.isEmpty {
                if let matched = matchTrack(subDesc, subtitleTracks) {
                    resolvedSubtitleId = matched
                    pendingSubtitle = nil
                    resolvedAny = true
                } else if expired {
                    pendingSubtitle = nil
                }
            } else if expired {
                pendingSubtitle = nil
            }
        }

        // Apply paused state only if user did not explicitly call play()/pause() during MPV load.
        if let shouldPause = pendingPausedState {
            if !userOverrodePlayPauseDuringHandoff && (!audioTracks.isEmpty || !subtitleTracks.isEmpty) {
                applyPaused = shouldPause
                pendingPausedState = nil
                resolvedAny = true
            } else if expired || userOverrodePlayPauseDuringHandoff {
                pendingPausedState = nil
            }
        }

        return ResolutionPlan(
            matchedAudioTrackId: resolvedAudioId,
            matchedSubtitleTrackId: resolvedSubtitleId,
            shouldApplyPaused: applyPaused,
            didResolveAny: resolvedAny
        )
    }
}

/// Per-open stage latency tracker bridged to `TuneTimingBreakdown` (Live Dispatcharr).
enum AppleTuneTimingStage: Sendable {
    case responseHeaders
    case firstPacket
    case firstKeyframe
    case firstDecodedFrame
    case firstRenderedFrame
}

struct AppleTuneTimingState: Equatable, Sendable {
    let requestStartMs: Int64
    var responseHeadersMs: Int64? = nil
    var firstPacketMs: Int64? = nil
    var firstKeyframeMs: Int64? = nil
    var firstDecodedFrameMs: Int64? = nil
    var firstRenderedFrameMs: Int64? = nil

    static func nowEpochMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000.0)
    }

    mutating func mark(_ stage: AppleTuneTimingStage, nowMs: Int64 = nowEpochMs()) {
        let ts = max(requestStartMs, nowMs)
        switch stage {
        case .responseHeaders:
            if responseHeadersMs == nil { responseHeadersMs = ts }
        case .firstPacket:
            if responseHeadersMs == nil { responseHeadersMs = ts }
            if firstPacketMs == nil { firstPacketMs = ts }
        case .firstKeyframe:
            if responseHeadersMs == nil { responseHeadersMs = ts }
            if firstPacketMs == nil { firstPacketMs = ts }
            if firstKeyframeMs == nil { firstKeyframeMs = ts }
        case .firstDecodedFrame:
            if responseHeadersMs == nil { responseHeadersMs = ts }
            if firstPacketMs == nil { firstPacketMs = ts }
            if firstKeyframeMs == nil { firstKeyframeMs = ts }
            if firstDecodedFrameMs == nil { firstDecodedFrameMs = ts }
        case .firstRenderedFrame:
            if responseHeadersMs == nil { responseHeadersMs = ts }
            if firstPacketMs == nil { firstPacketMs = ts }
            if firstKeyframeMs == nil { firstKeyframeMs = ts }
            if firstDecodedFrameMs == nil { firstDecodedFrameMs = ts }
            if firstRenderedFrameMs == nil { firstRenderedFrameMs = ts }
        }
    }

    func toKotlin() -> TuneTimingBreakdown {
        TuneTimingBreakdown(
            requestStartMs: requestStartMs,
            responseHeadersMs: responseHeadersMs.map { KotlinLong(value: $0) },
            firstPacketMs: firstPacketMs.map { KotlinLong(value: $0) },
            firstKeyframeMs: firstKeyframeMs.map { KotlinLong(value: $0) },
            firstDecodedFrameMs: firstDecodedFrameMs.map { KotlinLong(value: $0) },
            firstRenderedFrameMs: firstRenderedFrameMs.map { KotlinLong(value: $0) }
        )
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

    static let mpvSeekReplyTag: UInt64 = 1 << 63

    static func encodeMpvSeekReplyUserdata(_ sequence: UInt64) -> UInt64 {
        mpvSeekReplyTag | (sequence & ~mpvSeekReplyTag)
    }

    static func decodeMpvSeekSequence(fromReplyUserdata userdata: UInt64) -> UInt64? {
        guard (userdata & mpvSeekReplyTag) != 0 else { return nil }
        let seq = userdata & ~mpvSeekReplyTag
        return seq > 0 ? seq : nil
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
            cachedMpvSeekableRangeSec = nil
            lastMpvDiagSampleUptime = 0
            pendingAvStartPositionMs = nil
            seekTracker.reset(generation: openGeneration)
            pendingTrackHandoff = nil
            tuneTimingState = nil
            avAudioRoleByTrackId.removeAll()
            mpvEndedGeneration = 0
        }
    }
    /// mpv unloads a file before it reports the end, so its last times stay readable until the next open.
    private var lastMpvTimes: [String: Int64] = [:]
    private var cachedMpvDiagnostics = MpvCachedDiagnostics()
    private var cachedMpvLiveBehindMs: Int64? = nil
    private var cachedMpvSeekableEndSec: Double? = nil
    private var cachedMpvSeekableRangeSec: (start: Double, end: Double)? = nil
    var lastMpvDiagSampleUptime: TimeInterval = 0
    var pendingAvStartPositionMs: (generation: UInt64, positionMs: Int64)? = nil
    var seekTracker = AppleSeekPositionTracker()
    var pendingTrackHandoff: PendingMpvTrackHandoff? = nil
    var tuneTimingState: AppleTuneTimingState? = nil
    var avAudioRoleByTrackId: [String: String] = [:]
    var mpvEndedGeneration: UInt64 = 0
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
            let token = owner.engine?.currentSlot0PipOwnerToken()
            owner.stateLock.lock()
            if owner.pipController === controller {
                owner.pipStarting = true
                owner.pipSessionOwnerToken = token
                owner.pipSessionHasCapturedToken = true
            }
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
    var pipSessionOwnerToken: Int64? = nil
    var pipSessionHasCapturedToken: Bool = false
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

    // T05: Break strong retain cycle between ApplePlaybackEngine.handles and Kotlin capacityEngine
    // by returning Swift's weak `engine` through `ownerEngine` while passing `nil` to `super.init`.
    override var ownerEngine: ApplePlaybackEngineBase? {
        engine
    }

    // KT-93147: Override NSObject.description in pure Swift on subclasses of abstract Kotlin classes
    // so Foundation/XCTest/logging string interpolation never enters -[KotlinBase description].
    override var description: String {
        "ApplePlayerSlotHandle(slotId: \(cachedSlotId))"
    }

    override var debugDescription: String {
        description
    }

    init(slotId: Int32, engine: ApplePlaybackEngine) {
        self.cachedSlotId = slotId
        self.engine = engine
        super.init(slotId: slotId, capacityEngine: nil)
    }

    deinit {
        // Never invoke Kotlin methods on `self` (e.g. `releaseCapacityLease()`) during deinit:
        // Kotlin/Native's `releaseAsAssociatedObject` clears the Kotlin backref before Swift
        // deinit runs, so calling into Kotlin on `self` triggers SIGSEGV in Kotlin_Any_getTypeInfo.
        teardown(syncMain: false, releaseLease: false)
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
        releaseCapacityLease()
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
        tuneTimingState = AppleTuneTimingState(requestStartMs: AppleTuneTimingState.nowEpochMs())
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

        engine?.recordSlotHttpError(slotId: slotId, statusCode: nil)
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
            releaseCapacityLease()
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
        let slotState = engine?.slotState(slotId: slotId)
        stateLock.lock()
        let activeBackend = backend
        let generation = openGeneration
        let lifecycle = mpvLifecycle
        let isEnded = (mpvEndedGeneration == generation && generation != 0)
            || (slotState?.status == .ended)
        if isEnded {
            stateLock.unlock()
            return
        }
        // M09 / U04: keep currentConfig.playWhenReady synchronized with play() and clear any stale handoff pause.
        if let cfg = currentConfig {
            currentConfig = cfg.withPlayWhenReady(playWhenReady: true)
        }
        pendingTrackHandoff?.recordUserPlayPauseOverride()
        if pendingTrackHandoff?.isFullyResolved == true {
            pendingTrackHandoff = nil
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
        // M09 / U04: keep currentConfig.playWhenReady synchronized with pause() and record explicit user intent.
        if let cfg = currentConfig {
            currentConfig = cfg.withPlayWhenReady(playWhenReady: false)
        }
        pendingTrackHandoff?.recordUserPlayPauseOverride()
        if pendingTrackHandoff?.isFullyResolved == true {
            pendingTrackHandoff = nil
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

    func confirmAvSeek(generation: UInt64, sequence: UInt64?, actualSec: Double?) {
        let actualMs: Int64? = actualSec.flatMap { ($0.isFinite && $0 >= 0) ? Int64($0 * 1000.0) : nil }
        stateLock.lock()
        let confirmed: Int64?
        if let actualMs {
            confirmed = seekTracker.confirmSeek(generation: generation, sequence: sequence, confirmedPositionMs: actualMs)
        } else {
            // P06: Never promote pendingSeek.targetMs on invalid/nil AVPlayer time; cancel pending without mutating confirmedMs.
            seekTracker.cancelSeek(generation: generation, sequence: sequence)
            confirmed = nil
        }
        stateLock.unlock()
        if let confirmed {
            engine?.notifySeekCompleted(slotId: slotId, confirmedPositionMs: confirmed)
        }
    }

    func cancelAvSeek(generation: UInt64, sequence: UInt64?) {
        stateLock.lock()
        seekTracker.cancelSeek(generation: generation, sequence: sequence)
        stateLock.unlock()
    }

    func handleMpvSeekCommandReply(generation: UInt64, sequence: UInt64, error: Int32) {
        stateLock.lock()
        if openGeneration == generation {
            seekTracker.markSeekCommandCompleted(generation: generation, sequence: sequence, succeeded: error >= 0)
        }
        stateLock.unlock()
    }

    func confirmMpvSeekIfPending(generation: UInt64, actualPosMs: Int64?) {
        stateLock.lock()
        guard openGeneration == generation else {
            stateLock.unlock()
            return
        }
        seekTracker.markPlaybackRestartObserved(generation: generation)
        guard seekTracker.pendingSeekPositionMs(for: generation) != nil else {
            stateLock.unlock()
            return
        }
        let confirmed = seekTracker.confirmSeek(
            generation: generation,
            sequence: nil,
            confirmedPositionMs: actualPosMs,
            requireCompletedCommand: true
        )
        if let confirmed {
            lastMpvTimes["time-pos"] = confirmed
        }
        stateLock.unlock()
        if let confirmed {
            engine?.notifySeekCompleted(slotId: slotId, confirmedPositionMs: confirmed)
        }
    }

    func recordTuneTimingStage(generation: UInt64, stage: AppleTuneTimingStage) {
        stateLock.lock()
        if openGeneration == generation {
            tuneTimingState?.mark(stage)
        }
        stateLock.unlock()
    }

    override func tuneTimingBreakdown() -> TuneTimingBreakdown? {
        stateLock.lock()
        defer { stateLock.unlock() }
        return tuneTimingState?.toKotlin()
    }

    func markMpvEnded(generation: UInt64) {
        stateLock.lock()
        if openGeneration == generation {
            mpvEndedGeneration = generation
            seekTracker.cancelSeek(generation: generation, sequence: nil)
        }
        stateLock.unlock()
    }

    private func seekAvPlayer(to target: CMTime, targetMs: Int64, generation: UInt64) {
        Self.runOnMainAsync { [weak self] in
            guard let self, self.isCurrentGeneration(generation), let player = self.currentAvPlayerRef() else { return }
            let currentSec = CMTimeGetSeconds(player.currentTime())
            self.stateLock.lock()
            if self.openGeneration == generation {
                if currentSec.isFinite && currentSec >= 0 {
                    self.seekTracker.observeConfirmedTime(Int64(currentSec * 1000.0), generation: generation)
                }
                self.bufferPhase = .starting
            }
            let seekSeq = self.seekTracker.beginSeek(generation: generation, targetMs: targetMs)
            self.stateLock.unlock()
            player.seek(to: target, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self, weak player] finished in
                Self.runOnMainAsync {
                    guard let self, let player, self.isCurrentGeneration(generation), self.currentAvPlayerRef() === player else { return }
                    if finished {
                        let actualSec = CMTimeGetSeconds(player.currentTime())
                        self.confirmAvSeek(generation: generation, sequence: seekSeq, actualSec: actualSec)
                        let playing = player.timeControlStatus == .playing
                        self.updateNowPlayingInfo(isPlaying: playing)
                        if playing {
                            self.observeBufferState(generation: generation, playing: true, buffering: false, playbackStarted: true)
                        }
                    } else {
                        self.cancelAvSeek(generation: generation, sequence: seekSeq)
                    }
                }
            }
        }
    }

    override func seekTo(positionMs: Int64) {
        let clampedMs = max(0, positionMs)
        let sec = Double(clampedMs) / 1000.0
        let slotStatus = engine?.slotState(slotId: slotId)?.status
        stateLock.lock()
        let generation = openGeneration
        let activeBackend = backend
        let lifecycle = mpvLifecycle
        let isLive = currentConfig?.isLive ?? false
        let isEnded = (slotStatus == .ended) || (mpvEndedGeneration == generation && generation != 0)
        if isEnded {
            stateLock.unlock()
            return
        }
        if activeBackend != .mpv, pendingAvStartPositionMs?.generation == generation {
            // Readiness consumes this once and restores the latest play/pause intent.
            // Zero is a valid replacement when the viewer scrubs to the beginning.
            pendingAvStartPositionMs = (generation, clampedMs)
            stateLock.unlock()
            return
        }
        if activeBackend == .none {
            stateLock.unlock()
            return
        }
        var mpvSeekSeq: UInt64? = nil
        if activeBackend == .mpv {
            // P06: Record pending seek target & sequence without mutating confirmedPositionMs;
            // wait for matching COMMAND_REPLY + PLAYBACK_RESTART + finite time-pos.
            if seekTracker.generation != generation {
                seekTracker.reset(generation: generation)
            }
            mpvSeekSeq = seekTracker.beginSeek(generation: generation, targetMs: clampedMs)
        }
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            let time = CMTime(seconds: sec, preferredTimescale: 1000)
            seekAvPlayer(to: time, targetMs: clampedMs, generation: generation)
        case .mpv:
            updateNowPlayingInfo(isPlaying: engine?.slotState(slotId: slotId)?.isPlaying == true)
            #if canImport(Libmpv) || canImport(MPVKit)
            let seekMode = isLive ? "absolute" : "absolute+exact"
            let replyData = mpvSeekSeq.map { Self.encodeMpvSeekReplyUserdata($0) } ?? 0
            updateMpv(lifecycle, generation: generation) { [weak self] mpv in
                guard let self else { return }
                let secStr = String(format: "%.3f", sec)
                let rc = self.mpvCommand(mpv, args: ["seek", secStr, seekMode], replyUserdata: replyData)
                if rc < 0, let mpvSeekSeq {
                    self.handleMpvSeekCommandReply(generation: generation, sequence: mpvSeekSeq, error: rc)
                }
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
        releaseCapacityLease()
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

    func teardown(syncMain: Bool = false, releaseLease: Bool = true) {
        if releaseLease {
            releaseCapacityLease()
        }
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

    static func buildPendingMpvTrackHandoff(
        generation: UInt64,
        slotState: PlayerSlotState?,
        selectedSubtitleOverride: String?,
        audioRoleByTrackId: [String: String],
        wasPaused: Bool
    ) -> PendingMpvTrackHandoff {
        let audioDescriptor: PendingMpvTrackDescriptor? = slotState?.audioTracks.first(where: { $0.isSelected }).map { track in
            PendingMpvTrackDescriptor(
                languageTag: track.language,
                role: audioRoleByTrackId[track.trackId] ?? "",
                title: track.rawLabel.isEmpty ? track.label : track.rawLabel,
                channelCount: track.channelCount,
                isForced: track.isForced,
                isSdh: track.isHearingImpaired,
                isExplicitOff: false
            )
        }
        let subtitleDescriptor: PendingMpvTrackDescriptor?
        if selectedSubtitleOverride == "no" {
            subtitleDescriptor = PendingMpvTrackDescriptor(
                languageTag: "",
                role: "",
                title: "",
                channelCount: 0,
                isForced: false,
                isSdh: false,
                isExplicitOff: true
            )
        } else if let selectedSub = slotState?.subtitleTracks.first(where: { $0.isSelected }) {
            subtitleDescriptor = PendingMpvTrackDescriptor(
                languageTag: selectedSub.language,
                role: "",
                title: selectedSub.rawLabel.isEmpty ? selectedSub.label : selectedSub.rawLabel,
                channelCount: 0,
                isForced: selectedSub.isForced,
                isSdh: selectedSub.isHearingImpaired,
                isExplicitOff: false
            )
        } else if let tracks = slotState?.subtitleTracks, !tracks.isEmpty {
            subtitleDescriptor = PendingMpvTrackDescriptor(
                languageTag: "",
                role: "",
                title: "",
                channelCount: 0,
                isForced: false,
                isSdh: false,
                isExplicitOff: true
            )
        } else {
            subtitleDescriptor = nil
        }
        return PendingMpvTrackHandoff(
            generation: generation,
            audio: audioDescriptor,
            subtitle: subtitleDescriptor,
            wasPaused: wasPaused
        )
    }

    func handoffToMpvForAudioProcessing() {
        #if canImport(Libmpv) || canImport(MPVKit)
        // Never tear down AVPlayer while Picture-in-Picture or AirPlay external playback is active (U04).
        guard !isPictureInPictureActive(), currentAvPlayerRef()?.isExternalPlaybackActive != true else {
            return
        }
        let snapshotPosMs = confirmedPositionMs()?.int64Value ?? currentPositionMs()?.int64Value
        let slotStateSnapshot = engine?.slotState(slotId: slotId)
        stateLock.lock()
        var mpvHandoff: (url: URL, headers: [String: String], config: SlotPlaybackConfig, gen: UInt64, resumeMs: Int64?)?
        if backend == .avPlayer,
           let cfg = currentConfig,
           !currentUrl.isEmpty,
           let url = URL(string: currentUrl),
           Self.isAllowedMediaURL(url) {
            let roleSnapshot = avAudioRoleByTrackId
            let subOverrideSnapshot = selectedSubtitleOverride
            let wasPaused = (cfg.playWhenReady == false)
            openGeneration &+= 1
            if openGeneration == 0 { openGeneration = 1 }
            let nextGen = openGeneration
            let handoffState = Self.buildPendingMpvTrackHandoff(
                generation: nextGen,
                slotState: slotStateSnapshot,
                selectedSubtitleOverride: subOverrideSnapshot,
                audioRoleByTrackId: roleSnapshot,
                wasPaused: wasPaused
            )
            pendingTrackHandoff = handoffState
            let updatedCfg = cfg.withPlayWhenReady(playWhenReady: !wasPaused)
            currentConfig = updatedCfg
            let resumeMs: Int64? = updatedCfg.isLive ? nil : snapshotPosMs
            mpvHandoff = (url: url, headers: currentHeaders, config: updatedCfg, gen: nextGen, resumeMs: resumeMs)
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
        // U04: Manual user track choice supersedes only that track type's pending handoff.
        pendingTrackHandoff?.recordUserTrackSelection(isAudio: type == .audio)
        if pendingTrackHandoff?.isFullyResolved == true {
            pendingTrackHandoff = nil
        }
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

    override func confirmedPositionMs() -> KotlinLong? {
        let slotStatus = engine?.slotState(slotId: slotId)?.status
        stateLock.lock()
        let activeBackend = backend
        let gen = openGeneration
        let playerRef = avPlayer
        let hasPendingStart = (pendingAvStartPositionMs?.generation == gen)
        let hasPendingSeek = (seekTracker.pendingSeekPositionMs(for: gen) != nil)
        let trackerConfirmed = seekTracker.confirmedPositionMs(for: gen)
        let isEnded = (slotStatus == .ended) || (mpvEndedGeneration == gen && gen != 0)
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            if hasPendingStart || hasPendingSeek || isEnded {
                return trackerConfirmed.map { KotlinLong(value: $0) }
            }
            guard let player = playerRef else {
                return trackerConfirmed.map { KotlinLong(value: $0) }
            }
            let sec = CMTimeGetSeconds(player.currentTime())
            guard sec.isFinite && sec >= 0 else {
                return trackerConfirmed.map { KotlinLong(value: $0) }
            }
            let ms = Int64(sec * 1000.0)
            stateLock.lock()
            seekTracker.observeConfirmedTime(ms, generation: gen)
            let updated = seekTracker.confirmedPositionMs(for: gen) ?? ms
            stateLock.unlock()
            return KotlinLong(value: updated)
        case .mpv:
            return trackerConfirmed.map { KotlinLong(value: $0) }
        case .none:
            return nil
        }
    }

    override func pendingSeekPositionMs() -> KotlinLong? {
        stateLock.lock()
        defer { stateLock.unlock() }
        let gen = openGeneration
        if let startPending = pendingAvStartPositionMs, startPending.generation == gen {
            return KotlinLong(value: startPending.positionMs)
        }
        return seekTracker.pendingSeekPositionMs(for: gen).map { KotlinLong(value: $0) }
    }

    override func currentPositionMs() -> KotlinLong? {
        if let pending = pendingSeekPositionMs() {
            return pending
        }
        return confirmedPositionMs()
    }

    static func avSeekableRangeMs(currentTime: CMTime, seekableRanges: [NSValue]) -> SeekableRangeMs? {
        var valid: [(start: Double, end: Double)] = []
        valid.reserveCapacity(seekableRanges.count)
        for value in seekableRanges {
            let range = value.timeRangeValue
            let start = CMTimeGetSeconds(range.start)
            let dur = CMTimeGetSeconds(range.duration)
            let end = start + dur
            if start.isFinite && dur.isFinite && end.isFinite && start >= 0 && end > start {
                valid.append((start, end))
            }
        }
        guard !valid.isEmpty else { return nil }
        let curSec = CMTimeGetSeconds(currentTime)
        let chosen: (start: Double, end: Double)
        if curSec.isFinite {
            if let containing = valid.last(where: { curSec >= $0.start && curSec <= $0.end }) {
                chosen = containing
            } else if let nearby = valid.min(by: { a, b in
                let da = curSec < a.start ? (a.start - curSec) : (curSec > a.end ? (curSec - a.end) : 0)
                let db = curSec < b.start ? (b.start - curSec) : (curSec > b.end ? (curSec - b.end) : 0)
                return da < db
            }) {
                let dist = curSec < nearby.start ? (nearby.start - curSec) : (curSec > nearby.end ? (curSec - nearby.end) : 0)
                chosen = dist <= 2.0 ? nearby : (valid.max(by: { $0.end < $1.end }) ?? valid[valid.count - 1])
            } else {
                chosen = valid.max(by: { $0.end < $1.end }) ?? valid[valid.count - 1]
            }
        } else {
            chosen = valid.max(by: { $0.end < $1.end }) ?? valid[valid.count - 1]
        }
        return SeekableRangeMs(startMs: Int64(chosen.start * 1000.0), endMs: Int64(chosen.end * 1000.0))
    }

    override func seekableRangeMs() -> SeekableRangeMs? {
        stateLock.lock()
        let activeBackend = backend
        let playerRef = avPlayer
        let mpvRange = cachedMpvSeekableRangeSec
        stateLock.unlock()
        switch activeBackend {
        case .avPlayer:
            guard let item = playerRef?.currentItem else { return nil }
            return Self.avSeekableRangeMs(currentTime: item.currentTime(), seekableRanges: item.seekableTimeRanges)
        case .mpv:
            guard let mpvRange,
                  mpvRange.start.isFinite, mpvRange.end.isFinite,
                  mpvRange.start >= 0, mpvRange.end > mpvRange.start else {
                return nil
            }
            return SeekableRangeMs(startMs: Int64(mpvRange.start * 1000.0), endMs: Int64(mpvRange.end * 1000.0))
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
        var confirmedSeekPos: Int64? = nil
        stateLock.lock()
        guard openGeneration == generation else {
            stateLock.unlock()
            return
        }
        if property == "time-pos" {
            let isMpvEnded = (mpvEndedGeneration == generation && generation != 0)
            guard !isMpvEnded else {
                stateLock.unlock()
                return
            }
            if seekTracker.pendingSeekPositionMs(for: generation) != nil {
                // P06: Only confirm a pending seek from time-pos once its own COMMAND_REPLY and PLAYBACK_RESTART arrived.
                guard seekTracker.canConfirmPendingSeekFromTimePos(generation: generation),
                      let confirmed = seekTracker.confirmSeek(
                        generation: generation,
                        sequence: nil,
                        confirmedPositionMs: milliseconds,
                        requireCompletedCommand: true
                      ) else {
                    stateLock.unlock()
                    return
                }
                confirmedSeekPos = confirmed
                lastMpvTimes[property] = confirmed
                stateLock.unlock()
                if let confirmedSeekPos {
                    engine?.notifySeekCompleted(slotId: slotId, confirmedPositionMs: confirmedSeekPos)
                }
                return
            }
            if seekTracker.generation != generation {
                seekTracker.reset(generation: generation)
            }
            seekTracker.observeConfirmedTime(milliseconds, generation: generation)
        }
        lastMpvTimes[property] = milliseconds
        stateLock.unlock()
    }

    func updateCachedMpvDiagnostics(
        _ snapshot: MpvCachedDiagnostics,
        liveBehindMs: Int64?,
        seekableEndSec: Double? = nil,
        seekableRangeSec: (start: Double, end: Double)? = nil,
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
            if let seekableRangeSec,
               seekableRangeSec.start.isFinite, seekableRangeSec.end.isFinite,
               seekableRangeSec.start >= 0, seekableRangeSec.end > seekableRangeSec.start {
                cachedMpvSeekableRangeSec = seekableRangeSec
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
                let targetMs = Int64(max(0.0, CMTimeGetSeconds(target)) * 1000.0)
                seekAvPlayer(to: target, targetMs: targetMs, generation: generation)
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
                let targetMs = Int64(targetSec * 1000.0)
                self.stateLock.lock()
                let seekSeq: UInt64?
                if self.openGeneration == generation {
                    if self.seekTracker.generation != generation {
                        self.seekTracker.reset(generation: generation)
                    }
                    seekSeq = self.seekTracker.beginSeek(generation: generation, targetMs: targetMs)
                } else {
                    seekSeq = nil
                }
                self.stateLock.unlock()
                guard let seekSeq else { return }
                let rc = self.mpvCommand(
                    mpv,
                    args: ["seek", String(format: "%.3f", targetSec), "absolute"],
                    replyUserdata: Self.encodeMpvSeekReplyUserdata(seekSeq)
                )
                if rc < 0 {
                    self.handleMpvSeekCommandReply(generation: generation, sequence: seekSeq, error: rc)
                }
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
    // T05: Inherit real live ownsCapacityLease() from ApplePlayerSlotHandleBase (do NOT override to true).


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
        cachedMpvSeekableRangeSec = nil
        cachedMpvSeekableEndSec = nil
        cachedMpvLiveBehindMs = nil
        seekTracker.cancelSeek(generation: openGeneration, sequence: nil)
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
            pipSessionOwnerToken = nil
            pipSessionHasCapturedToken = false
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
