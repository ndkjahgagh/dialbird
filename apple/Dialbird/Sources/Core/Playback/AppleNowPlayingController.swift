import Foundation
import AVFoundation
import DialbirdCore
#if canImport(MediaPlayer)
import MediaPlayer
#endif

extension ApplePlaybackEngine {
    func installAudioSessionObservers() {
        let center = NotificationCenter.default
        audioInterruptionObserver = center.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] note in
            self?.handleAudioSessionInterruption(note)
        }
        audioRouteChangeObserver = center.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: AVAudioSession.sharedInstance(),
            queue: .main
        ) { [weak self] note in
            self?.handleAudioSessionRouteChange(note)
        }
    }

    private func handleAudioSessionInterruption(_ note: Notification) {
        guard let info = note.userInfo,
              let typeRaw = info[AVAudioSessionInterruptionTypeKey] as? UInt,
              let type = AVAudioSession.InterruptionType(rawValue: typeRaw) else {
            return
        }
        handlesLock.lock()
        let current = handles
        handlesLock.unlock()
        switch type {
        case .began:
            audioSessionLock.lock()
            audioSessionActive = false
            audioSessionLock.unlock()
            for (id, handle) in current where slotState(slotId: id)?.playWhenReady == true {
                interruptedSlots[id] = (handle, handle.currentOpenGeneration())
                notifyExternalPlaybackCommand(slotId: id, wantPlay: false)
                handle.pause()
            }
        case .ended:
            let shouldResume: Bool
            if let optsRaw = info[AVAudioSessionInterruptionOptionKey] as? UInt {
                shouldResume = AVAudioSession.InterruptionOptions(rawValue: optsRaw).contains(.shouldResume)
            } else {
                shouldResume = false
            }
            let resume = interruptedSlots
            interruptedSlots.removeAll()
            if shouldResume && !resume.isEmpty {
                activateAudioSessionIfNeeded()
                for (id, entry) in resume where current[id] === entry.handle && entry.handle.isCurrentGeneration(entry.generation) {
                    notifyExternalPlaybackCommand(slotId: id, wantPlay: true)
                    entry.handle.play()
                }
            }
        @unknown default:
            break
        }
    }

    private func handleAudioSessionRouteChange(_ note: Notification) {
        let reasonRaw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt
        let reason = reasonRaw.flatMap(AVAudioSession.RouteChangeReason.init(rawValue:))

        handlesLock.lock()
        let allHandles = Array(handles.values)
        handlesLock.unlock()

        if reason == .oldDeviceUnavailable {
            // Pause playback when headphones / AirPods / Bluetooth audio disconnect (Apple HIG).
            interruptedSlots.removeAll()
            for handle in allHandles {
                if slotState(slotId: handle.slotId)?.playWhenReady == true {
                    notifyExternalPlaybackCommand(slotId: handle.slotId, wantPlay: false)
                }
                handle.pause()
            }
        }

        let isHdmi = AppleMpvOptionBuilder.isHdmiRouteActive()
        audioSessionLock.lock()
        let wasActive = audioSessionActive
        let prevHdmi = audioSessionConfiguredForHdmi
        if prevHdmi != isHdmi {
            audioSessionConfiguredForHdmi = nil
        }
        audioSessionLock.unlock()
        if wasActive && prevHdmi != isHdmi {
            activateAudioSessionIfNeeded()
        } else {
            let session = AVAudioSession.sharedInstance()
            if isHdmi {
                let maxChannels = session.maximumOutputNumberOfChannels
                if maxChannels > 2 {
                    try? session.setPreferredOutputNumberOfChannels(min(8, maxChannels))
                }
            } else {
                try? session.setPreferredOutputNumberOfChannels(min(2, max(1, session.maximumOutputNumberOfChannels)))
            }
        }
        allHandles.forEach { $0.refreshAudioOutputRoute(isHdmi: isHdmi) }
    }

    func activateAudioSessionIfNeeded() {
        let isHdmi = AppleMpvOptionBuilder.isHdmiRouteActive()
        audioSessionLock.lock()
        let needsCategoryUpdate = (audioSessionConfiguredForHdmi != isHdmi)
        let needsActivation = !audioSessionActive
        audioSessionLock.unlock()

        guard needsCategoryUpdate || needsActivation else { return }

        let session = AVAudioSession.sharedInstance()
        let options: AVAudioSession.CategoryOptions = []
        var categoryOk = true
        if needsCategoryUpdate {
            do {
                try session.setCategory(
                    .playback,
                    mode: .moviePlayback,
                    policy: isHdmi ? .longFormAudio : .default,
                    options: options
                )
            } catch {
                categoryOk = false
            }
        }
        var activeOk = true
        if needsActivation || needsCategoryUpdate {
            do {
                try session.setActive(true)
            } catch {
                activeOk = false
            }
        }
        if isHdmi {
            let maxChannels = session.maximumOutputNumberOfChannels
            if maxChannels > 2 {
                try? session.setPreferredOutputNumberOfChannels(min(8, maxChannels))
            }
        } else if needsCategoryUpdate {
            try? session.setPreferredOutputNumberOfChannels(min(2, max(1, session.maximumOutputNumberOfChannels)))
        }
        audioSessionLock.lock()
        if categoryOk {
            audioSessionConfiguredForHdmi = isHdmi
        }
        if activeOk {
            audioSessionActive = true
        }
        audioSessionLock.unlock()
    }

    func deactivateAudioSessionIfNoActiveSlots() {
        handlesLock.lock()
        let snapshot = Array(handles.values)
        handlesLock.unlock()
        let anyActive = snapshot.contains { $0.currentBackend() != .none }
        guard !anyActive else { return }

        audioSessionLock.lock()
        guard audioSessionActive else {
            audioSessionLock.unlock()
            return
        }
        audioSessionActive = false
        audioSessionLock.unlock()

        try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
    }
}

extension ApplePlayerSlotHandle {
    static func remoteSeekPositionMs(seconds: Double, durationMs: Int64?, isLive: Bool) -> Int64? {
        guard !isLive, seconds.isFinite, let durationMs, durationMs > 0 else { return nil }
        let requested = max(0, seconds * 1_000).rounded()
        return requested >= Double(durationMs) ? durationMs : Int64(requested)
    }

    func clearMediaSessionIfIneligible(_ config: SlotPlaybackConfig) {
        #if canImport(MediaPlayer)
        guard slotId == 0, !config.enableMediaSession || config.isMultiView else { return }
        uninstallRemoteCommands(syncMain: false)
        let generation = currentOpenGeneration()
        Self.runOnMainAsync { [weak self] in
            guard self?.isCurrentGeneration(generation) == true else { return }
            MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        }
        #endif
    }

    #if canImport(MediaPlayer)
    private var acceptsRemoteCommands: Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return remoteCommandsWanted && slotId == 0 && backend != .none &&
            currentConfig?.isMultiView == false && currentConfig?.enableMediaSession == true
    }

    private func remoteSeek(seconds: Double, relative: Bool) -> MPRemoteCommandHandlerStatus {
        guard seconds.isFinite, acceptsRemoteCommands else { return .commandFailed }
        let generation = currentOpenGeneration()
        stateLock.lock()
        let live = currentConfig?.isLive ?? true
        stateLock.unlock()
        var target = seconds
        if relative {
            guard let elapsed = currentPositionMs()?.int64Value else { return .commandFailed }
            target += Double(elapsed) / 1_000
        }
        guard let position = Self.remoteSeekPositionMs(seconds: target, durationMs: durationMs()?.int64Value, isLive: live),
              isCurrentGeneration(generation) else { return .commandFailed }
        seekTo(positionMs: position)
        return .success
    }
    #endif

    func installRemoteCommandsIfNeeded() {
        #if canImport(MediaPlayer)
        stateLock.lock()
        if remoteCommandsWanted {
            stateLock.unlock()
            return
        }
        remoteCommandsWanted = true
        stateLock.unlock()
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let stillWanted = self.remoteCommandsWanted && self.playCommandTarget == nil
            self.stateLock.unlock()
            guard stillWanted else { return }

            let cc = MPRemoteCommandCenter.shared()
            cc.playCommand.isEnabled = true
            let playTarget = cc.playCommand.addTarget { [weak self] _ in
                guard let self, self.acceptsRemoteCommands else { return .commandFailed }
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: true)
                self.play()
                return .success
            }
            cc.pauseCommand.isEnabled = true
            let pauseTarget = cc.pauseCommand.addTarget { [weak self] _ in
                guard let self, self.acceptsRemoteCommands else { return .commandFailed }
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: false)
                self.pause()
                return .success
            }
            cc.togglePlayPauseCommand.isEnabled = true
            let toggleTarget = cc.togglePlayPauseCommand.addTarget { [weak self] _ in
                guard let self, self.acceptsRemoteCommands else { return .commandFailed }
                let currentlyPlaying = self.engine?.slotState(slotId: self.slotId)?.playWhenReady ?? false
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: !currentlyPlaying)
                if currentlyPlaying { self.pause() } else { self.play() }
                return .success
            }

            cc.skipBackwardCommand.preferredIntervals = [15]
            cc.skipForwardCommand.preferredIntervals = [30]
            let previous = cc.skipBackwardCommand.addTarget { [weak self] event in
                guard let event = event as? MPSkipIntervalCommandEvent else { return .commandFailed }
                return self?.remoteSeek(seconds: -event.interval, relative: true) ?? .commandFailed
            }
            let next = cc.skipForwardCommand.addTarget { [weak self] event in
                guard let event = event as? MPSkipIntervalCommandEvent else { return .commandFailed }
                return self?.remoteSeek(seconds: event.interval, relative: true) ?? .commandFailed
            }
            let seek = cc.changePlaybackPositionCommand.addTarget { [weak self] event in
                guard let event = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
                return self?.remoteSeek(seconds: event.positionTime, relative: false) ?? .commandFailed
            }
            let removeSeekTargets = {
                cc.skipBackwardCommand.removeTarget(previous)
                cc.skipForwardCommand.removeTarget(next)
                cc.changePlaybackPositionCommand.removeTarget(seek)
            }

            self.stateLock.lock()
            if self.remoteCommandsWanted {
                self.removeRemoteSeekTargets = removeSeekTargets
                self.playCommandTarget = playTarget
                self.pauseCommandTarget = pauseTarget
                self.togglePlayPauseCommandTarget = toggleTarget
            } else {
                removeSeekTargets()
                cc.playCommand.removeTarget(playTarget)
                cc.pauseCommand.removeTarget(pauseTarget)
                cc.togglePlayPauseCommand.removeTarget(toggleTarget)
                cc.playCommand.isEnabled = false
                cc.pauseCommand.isEnabled = false
                cc.togglePlayPauseCommand.isEnabled = false
                cc.skipBackwardCommand.isEnabled = false
                cc.skipForwardCommand.isEnabled = false
                cc.changePlaybackPositionCommand.isEnabled = false
            }
            self.stateLock.unlock()
        }
        #endif
    }

    func uninstallRemoteCommands(syncMain: Bool) {
        _ = syncMain
        #if canImport(MediaPlayer)
        stateLock.lock()
        remoteCommandsWanted = false
        let playTarget = playCommandTarget
        let pauseTarget = pauseCommandTarget
        let toggleTarget = togglePlayPauseCommandTarget
        let removeSeekTargets = removeRemoteSeekTargets
        removeRemoteSeekTargets = nil
        playCommandTarget = nil
        pauseCommandTarget = nil
        togglePlayPauseCommandTarget = nil
        stateLock.unlock()

        guard playTarget != nil || pauseTarget != nil || toggleTarget != nil else { return }
        Self.runOnMainAsync { [weak self] in
            let cc = MPRemoteCommandCenter.shared()
            removeSeekTargets?()
            if let playTarget { cc.playCommand.removeTarget(playTarget) }
            if let pauseTarget { cc.pauseCommand.removeTarget(pauseTarget) }
            if let toggleTarget { cc.togglePlayPauseCommand.removeTarget(toggleTarget) }
            let stillWanted: Bool
            if let self {
                self.stateLock.lock()
                stillWanted = self.remoteCommandsWanted
                self.stateLock.unlock()
            } else {
                stillWanted = false
            }
            if !stillWanted {
                cc.playCommand.isEnabled = false
                cc.pauseCommand.isEnabled = false
                cc.togglePlayPauseCommand.isEnabled = false
                cc.skipBackwardCommand.isEnabled = false
                cc.skipForwardCommand.isEnabled = false
                cc.changePlaybackPositionCommand.isEnabled = false
            }
        }
        #endif
    }

    func updateNowPlayingInfo(isPlaying: Bool) {
        #if canImport(MediaPlayer)
        stateLock.lock()
        let cfg = currentConfig
        let speed = currentSpeed
        let generation = openGeneration
        stateLock.unlock()
        guard acceptsRemoteCommands else { return }
        if !Thread.isMainThread {
            DispatchQueue.main.async { [weak self] in
                guard let self, self.isCurrentGeneration(generation) else { return }
                self.updateNowPlayingInfo(isPlaying: isPlaying)
            }
            return
        }
        let provided = engine?.nowPlayingTitleProvider?(slotId)
        let titleCandidate = provided?.title.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let subtitleCandidate = provided?.subtitle.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let title = !titleCandidate.isEmpty
            ? titleCandidate
            : (engine?.slotState(slotId: slotId)?.channelId ?? "Dialbird")
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: title,
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? Double(speed) : 0.0,
            MPNowPlayingInfoPropertyIsLiveStream: cfg?.isLive ?? true,
        ]
        if !subtitleCandidate.isEmpty {
            info[MPMediaItemPropertyArtist] = subtitleCandidate
        }
        if let posMs = currentPositionMs()?.int64Value {
            info[MPNowPlayingInfoPropertyElapsedPlaybackTime] = Double(posMs) / 1000.0
        }
        let duration = durationMs()?.int64Value
        if let duration, duration > 0 {
            info[MPMediaItemPropertyPlaybackDuration] = Double(duration) / 1000.0
        }
        guard isCurrentGeneration(generation), acceptsRemoteCommands else { return }
        let seekable = cfg?.isLive == false && (duration ?? 0) > 0
        let center = MPRemoteCommandCenter.shared()
        center.skipBackwardCommand.isEnabled = seekable
        center.skipForwardCommand.isEnabled = seekable
        center.changePlaybackPositionCommand.isEnabled = seekable
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
        #endif
    }

    func configureAudioSessionIfNeeded(isPrimarySlot: Bool) {
        guard isPrimarySlot else { return }
        engine?.activateAudioSessionIfNeeded()
    }
}
