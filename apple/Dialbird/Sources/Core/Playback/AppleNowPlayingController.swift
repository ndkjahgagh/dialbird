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
            allHandles.forEach { $0.pause() }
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
                guard let self else { return .commandFailed }
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: true)
                self.play()
                return .success
            }
            cc.pauseCommand.isEnabled = true
            let pauseTarget = cc.pauseCommand.addTarget { [weak self] _ in
                guard let self else { return .commandFailed }
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: false)
                self.pause()
                return .success
            }
            cc.togglePlayPauseCommand.isEnabled = true
            let toggleTarget = cc.togglePlayPauseCommand.addTarget { [weak self] _ in
                guard let self else { return .commandFailed }
                let currentlyPlaying = self.engine?.slotState(slotId: self.slotId)?.playWhenReady ?? false
                self.engine?.notifyExternalPlaybackCommand(slotId: self.slotId, wantPlay: !currentlyPlaying)
                if currentlyPlaying { self.pause() } else { self.play() }
                return .success
            }

            self.stateLock.lock()
            if self.remoteCommandsWanted {
                self.playCommandTarget = playTarget
                self.pauseCommandTarget = pauseTarget
                self.togglePlayPauseCommandTarget = toggleTarget
            } else {
                cc.playCommand.removeTarget(playTarget)
                cc.pauseCommand.removeTarget(pauseTarget)
                cc.togglePlayPauseCommand.removeTarget(toggleTarget)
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
        playCommandTarget = nil
        pauseCommandTarget = nil
        togglePlayPauseCommandTarget = nil
        stateLock.unlock()

        guard playTarget != nil || pauseTarget != nil || toggleTarget != nil else { return }
        Self.runOnMainAsync {
            let cc = MPRemoteCommandCenter.shared()
            if let playTarget { cc.playCommand.removeTarget(playTarget) }
            if let pauseTarget { cc.pauseCommand.removeTarget(pauseTarget) }
            if let toggleTarget { cc.togglePlayPauseCommand.removeTarget(toggleTarget) }
        }
        #endif
    }

    func updateNowPlayingInfo(isPlaying: Bool) {
        #if canImport(MediaPlayer)
        stateLock.lock()
        let cfg = currentConfig
        let speed = currentSpeed
        stateLock.unlock()
        guard cfg?.enableMediaSession == true && cfg?.isMultiView != true else { return }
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
        if let durMs = durationMs()?.int64Value, durMs > 0 {
            info[MPMediaItemPropertyPlaybackDuration] = Double(durMs) / 1000.0
        }
        Self.runOnMainAsync {
            MPNowPlayingInfoCenter.default().nowPlayingInfo = info
        }
        #endif
    }

    func configureAudioSessionIfNeeded(isPrimarySlot: Bool) {
        guard isPrimarySlot else { return }
        engine?.activateAudioSessionIfNeeded()
    }
}
