import Foundation
import DialbirdCore
@testable import Dialbird

/// Shared KMP entity & container test fixture factories for Swift unit tests (`APPLE-14`).
enum AppleTestFixtures {
    static func makeChannel(
        channelId: String = "ch-1",
        sourceId: String = "src-1",
        streamRef: String = "https://cdn.example.com/live.m3u8",
        tvgId: String = "",
        tvgIdLower: String? = nil,
        tvgName: String = "",
        title: String = "Channel",
        rawGroup: String = "General",
        bucket: String? = nil,
        visibility: String = "visible",
        channelNumber: KotlinInt? = nil,
        logoUrl: String = "",
        callSign: String = "",
        network: String = "",
        canonicalKey: String = "",
        secondaryNetworkKey: String = "",
        fpsTier: Int32 = 1,
        heightPx: Int32 = 1080,
        hasCatchup: Bool = false,
        catchupType: String = "",
        catchupDays: Int32 = 0,
        catchupSource: String = "",
        streamUserAgent: String = "",
        streamReferer: String = "",
        normBlob: String = "",
        paddedBlob: String = " ",
        sortOrder: Int32 = 0,
        drmScheme: String = "",
        drmLicenseRef: String = "",
        tvgShiftMinutes: Int32 = 0,
        catchupCorrectionMinutes: Int32 = 0,
        streamHeadersRef: String = "",
        isAdult: Bool = false,
        catchupDisabled: Bool = false
    ) -> ChannelEntity {
        ChannelEntity(
            channelId: channelId,
            sourceId: sourceId,
            streamRef: streamRef,
            tvgId: tvgId,
            tvgIdLower: tvgIdLower ?? tvgId.lowercased(),
            tvgName: tvgName,
            title: title,
            rawGroup: rawGroup,
            bucket: bucket ?? rawGroup,
            visibility: visibility,
            channelNumber: channelNumber,
            logoUrl: logoUrl,
            callSign: callSign,
            network: network,
            canonicalKey: canonicalKey,
            secondaryNetworkKey: secondaryNetworkKey,
            fpsTier: fpsTier,
            heightPx: heightPx,
            hasCatchup: hasCatchup,
            catchupType: catchupType,
            catchupDays: catchupDays,
            catchupSource: catchupSource,
            streamUserAgent: streamUserAgent,
            streamReferer: streamReferer,
            normBlob: normBlob,
            paddedBlob: paddedBlob,
            sortOrder: sortOrder,
            drmScheme: drmScheme,
            drmLicenseRef: drmLicenseRef,
            tvgShiftMinutes: tvgShiftMinutes,
            catchupCorrectionMinutes: catchupCorrectionMinutes,
            streamHeadersRef: streamHeadersRef,
            isAdult: isAdult,
            catchupDisabled: catchupDisabled
        )
    }

    static func makeProgram(
        id: Int64 = 1,
        sourceId: String = "src",
        tvgIdLower: String = "ch",
        startEpochSec: Int64 = 10,
        endEpochSec: Int64 = 20,
        title: String = "Program",
        subtitle: String = "",
        description: String = "",
        category: String = "",
        isLive: Bool = false,
        isNew: Bool = false,
        iconUrl: String = "",
        normBlob: String = "",
        isSpecificMatchup: Bool = false,
        feedKey: Int64 = 0,
        catchupId: String = "",
        contentRating: String = "",
        isPreviouslyShown: Bool = false,
        isPremiere: Bool = false,
        originalAirDate: String = "",
        isEndTimeInferred: Bool = false
    ) -> EpgProgramEntity {
        EpgProgramEntity(
            id: id,
            sourceId: sourceId,
            tvgIdLower: tvgIdLower,
            startEpochSec: startEpochSec,
            endEpochSec: endEpochSec,
            title: title,
            subtitle: subtitle,
            description: description,
            category: category,
            isLive: isLive,
            isNew: isNew,
            iconUrl: iconUrl,
            normBlob: normBlob,
            isSpecificMatchup: isSpecificMatchup,
            feedKey: feedKey,
            catchupId: catchupId,
            contentRating: contentRating,
            isPreviouslyShown: isPreviouslyShown,
            isPremiere: isPremiere,
            originalAirDate: originalAirDate,
            isEndTimeInferred: isEndTimeInferred
        )
    }

    static func makeRecording(
        id: String = "rec-1",
        channelId: String = "ch-1",
        sourceId: String = "src-1",
        channelTitle: String = "News",
        groupKey: String = "grp",
        feedKey: String = "feed",
        title: String = "Evening News",
        startMs: Int64 = 1_000,
        endMs: Int64 = 2_000,
        status: String = Recording.Companion.shared.COMPLETE,
        detail: String = "",
        safDocumentUri: String? = nil,
        prePaddingMinutes: Int32 = 0,
        postPaddingMinutes: Int32 = 0,
        detailCode: String? = nil,
        smbRelativePath: String? = nil,
        adMarkersJson: String? = nil,
        failoverCount: Int32 = 0,
        originDevice: String? = "iPhone",
        smbTargetId: String? = nil,
        contentRating: String = "",
        autoRuleId: String? = nil,
        userOverridden: Bool = false,
        programUid: String = "",
        alarmRevision: Int64 = 0,
        appliedAlarmRevision: Int64 = 0
    ) -> Recording {
        Recording(
            id: id,
            channelId: channelId,
            sourceId: sourceId,
            channelTitle: channelTitle,
            groupKey: groupKey,
            feedKey: feedKey,
            title: title,
            startMs: startMs,
            endMs: endMs,
            status: status,
            detail: detail,
            safDocumentUri: safDocumentUri,
            prePaddingMinutes: prePaddingMinutes,
            postPaddingMinutes: postPaddingMinutes,
            detailCode: detailCode,
            smbRelativePath: smbRelativePath,
            adMarkersJson: adMarkersJson,
            failoverCount: failoverCount,
            originDevice: originDevice,
            smbTargetId: smbTargetId,
            contentRating: contentRating,
            autoRuleId: autoRuleId,
            userOverridden: userOverridden,
            programUid: programUid,
            alarmRevision: alarmRevision,
            appliedAlarmRevision: appliedAlarmRevision
        )
    }

    static func makeEngineConfig(
        liveBufferProfile: LiveBufferProfile = .normal,
        audioOutputMode: AudioOutputMode = .auto,
        videoDecoderMode: VideoDecoderMode = .hardware,
        abrPolicy: AbrPolicy = .autoAbr,
        tunneledPlayback: Bool = false,
        stereoDownmix: Bool = false,
        afrMode: AfrMode = .seamlessOnly,
        audioSyncOffsetMs: Int32 = 0,
        multiViewTileCount: Int32 = 1,
        liveBackBufferMs: Int32 = 0,
        liveTimeshiftSec: Int32 = 0,
        broadcastLoudnessMode: BroadcastLoudnessMode = .off,
        audioGainPercent: Int32 = 100,
        playbackEnginePreference: PlaybackEnginePreference = .auto,
        doviProfile7Mode: DoviProfile7Mode = DoviProfile7Mode.companion.fromString(raw: "CONVERT_TO_8_1"),
        pgsHdrBrightnessPercent: Int32 = 70,
        useLibassForAss: Bool = true,
        forceTrueHdPassthrough: Bool = false,
        plexAudioPassthroughCodecs: Set<PlexAudioPassthroughCodec> = PlayerEngineConfig.Companion.shared.DEFAULT_PLEX_PASSTHROUGH_CODECS,
        plexSubtitlePolicy: PlexSubtitlePolicy = .clientSideNeverBurn
    ) -> PlayerEngineConfig {
        PlayerEngineConfig(
            liveBufferProfile: liveBufferProfile,
            audioOutputMode: audioOutputMode,
            videoDecoderMode: videoDecoderMode,
            abrPolicy: abrPolicy,
            tunneledPlayback: tunneledPlayback,
            stereoDownmix: stereoDownmix,
            afrMode: afrMode,
            audioSyncOffsetMs: audioSyncOffsetMs,
            multiViewTileCount: multiViewTileCount,
            liveBackBufferMs: liveBackBufferMs,
            liveTimeshiftSec: liveTimeshiftSec,
            broadcastLoudnessMode: broadcastLoudnessMode,
            audioGainPercent: audioGainPercent,
            playbackEnginePreference: playbackEnginePreference,
            doviProfile7Mode: doviProfile7Mode,
            pgsHdrBrightnessPercent: pgsHdrBrightnessPercent,
            useLibassForAss: useLibassForAss,
            forceTrueHdPassthrough: forceTrueHdPassthrough,
            plexAudioPassthroughCodecs: plexAudioPassthroughCodecs,
            plexSubtitlePolicy: plexSubtitlePolicy
        )
    }

    static func makeSlotConfig(
        channelId: String = "live-fixture",
        isLive: Bool = true,
        isMultiView: Bool = false,
        forcedFormat: StreamFormat = .auto,
        playWhenReady: Bool = true,
        startPositionMs: KotlinLong? = nil,
        isVodReplay: Bool = false,
        bypassVodDiskCache: Bool = true,
        preserveTrackOverrides: Bool = false,
        preferExtensionAudio: Bool = false,
        enableMediaSession: Bool = false,
        engineConfig: PlayerEngineConfig = makeEngineConfig(),
        aspectMode: VideoAspectMode = .fit,
        videoDecoderOverride: VideoDecoderMode? = nil,
        loudnessMode: BroadcastLoudnessMode = .off,
        backupDnsAttempted: Bool = false,
        externalSubtitles: [ExternalSubtitleConfig] = [],
        subtitlesDisabled: Bool = false
    ) -> SlotPlaybackConfig {
        SlotPlaybackConfig(
            channelId: channelId,
            isLive: isLive,
            isMultiView: isMultiView,
            forcedFormat: forcedFormat,
            playWhenReady: playWhenReady,
            startPositionMs: startPositionMs,
            isVodReplay: isVodReplay,
            bypassVodDiskCache: bypassVodDiskCache,
            preserveTrackOverrides: preserveTrackOverrides,
            preferExtensionAudio: preferExtensionAudio,
            enableMediaSession: enableMediaSession,
            engineConfig: engineConfig,
            aspectMode: aspectMode,
            videoDecoderOverride: videoDecoderOverride,
            loudnessMode: loudnessMode,
            backupDnsAttempted: backupDnsAttempted,
            externalSubtitles: externalSubtitles,
            subtitlesDisabled: subtitlesDisabled
        )
    }

    static func makeContainer(
        prefix: String = "test",
        playbackEngine: ApplePlaybackEngine = ApplePlaybackEngine(),
        appVersion: String = "3.11.0",
        usePreferencesSuite: Bool = true
    ) -> (container: DialbirdAppleContainer, engine: ApplePlaybackEngine, cleanup: () -> Void) {
        let token = UUID().uuidString
        let tmpDb = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_\(prefix)_\(token).db")
            .path
        let suite: String? = usePreferencesSuite ? "group.com.dialbird.\(prefix).\(token)" : nil
        let keychain = AppleKeychainStore(service: "com.dialbird.\(prefix).\(token)")
        let strings = AppleStringsBridge()
        let container = DialbirdAppleContainer(
            dbPath: tmpDb,
            playbackEngine: playbackEngine,
            isTvDevice: false,
            appVersion: appVersion,
            supportsPip: true,
            deviceModelName: "iPhoneTest",
            keychainStore: keychain,
            dvrDelegate: nil,
            lanBridgeDelegate: AppleLanBridge.shared,
            preferencesSuiteName: suite,
            strings: AppleStringsBridgeFactory.shared.create(delegate: strings),
            sportsBundleJsonLoader: { nil },
            onLocaleChanged: { _ in },
            onClearJellyfinArtworkCache: { },
            onClearPlexArtworkCache: { },
            dolbyVisionAvailable: { KotlinBoolean(bool: false) },
            onLocalPlaybackActive: { _ in },
            platformDownloadsDir: nil,
            vodDownloadPlatformHost: nil,
            reminderDelegate: nil
        )
        let cleanup = {
            container.dispose()
            try? FileManager.default.removeItem(atPath: tmpDb)
            if let suite {
                UserDefaults(suiteName: suite)?.removePersistentDomain(forName: suite)
            }
        }
        return (container, playbackEngine, cleanup)
    }
}
