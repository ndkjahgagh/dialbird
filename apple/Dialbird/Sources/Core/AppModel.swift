import Foundation
import AVFoundation
import Darwin
import os
import Network
import SwiftUI
import Observation
import UIKit
import DialbirdCore
#if os(tvOS)
import TVServices
#endif

private final class AppleProcessMemoryProvider: NSObject, AppleMemoryInfoProvider, @unchecked Sendable {
    func availableRamBytes() -> Int64 {
        let avail = os_proc_available_memory()
        guard avail > 0 else { return -1 }
        return Int64(clamping: avail)
    }
}

enum AppleVideoOutput {
    static func supportsDolbyVision(modes: AVPlayer.HDRMode) -> Bool {
        modes.contains(.dolbyVision)
    }
}

/// Shared App Group Top Shelf snapshot model consumed by `DialbirdTopShelf`.
struct TopShelfChannelEntry: Codable, Equatable, Sendable {
    var channelId: String
    var title: String
    var programTitle: String
    var badge: String
    var logoUrl: String? = nil
}

struct TopShelfResumeEntry: Codable, Equatable, Sendable {
    var itemKey: String
    var title: String
    var progressFraction: Double
    var artworkUrl: String? = nil
}

struct TopShelfSnapshot: Codable, Equatable, Sendable {
    var parentalRestricted: Bool
    var favoriteChannels: [TopShelfChannelEntry]
    var continueWatching: [TopShelfResumeEntry]
    var updatedAtEpochSec: Int64
    var hasFavorites: Bool? = nil
    var sportsEnabled: Bool? = nil
}

/// Swift-friendly channel-grouping choice avoiding direct SKIE nested-protocol type spellings in UI code.
enum AppleChannelGroupingChoice: Equatable, Sendable {
    case merge(primaryId: String, peerId: String)
    case split(primaryId: String, peerId: String)
}

/// Both the selected profile and the full pairing (including any re-pair at
/// the same address) own the result. The pairing callback can lag the client.
struct CompanionLibrary {
    struct Owner: Equatable {
        let server: CompanionServerRecord
        let profileId: String
    }

    struct Snapshot {
        var status: CompanionStatusResponse?
        var recordings: [CompanionRecordingItem] = []
    }

    private var selected: Owner?
    private var contents = Snapshot()

    mutating func select(_ owner: Owner?) {
        guard owner != selected else { return }
        selected = owner
        contents = Snapshot()
    }

    func snapshot(for current: Owner?) -> Snapshot? {
        current != nil && current == selected ? contents : nil
    }

    mutating func publish(_ request: Owner, current: Owner?, update: (inout Snapshot) -> Void) -> Bool {
        guard request == selected, request == current else { return false }
        update(&contents)
        return true
    }
}

@MainActor
@Observable
final class AppModel {
    static let appGroupId = "group.com.dialbird.app"
    #if os(tvOS)
    private static let catalogInitializedKey = "dialbird.catalog.initialized"
    var showCatalogRecovery = false
    #endif
    static let topShelfDefaultsKey = "dialbird_top_shelf_snapshot_v1"

    let keychain: AppleKeychainStore
    let stringsBridge: AppleStringsBridge
    let companionClient: LanDvrCompanionClient
    let playbackEngine: ApplePlaybackEngine
    let vodDownloadManager: AppleVodDownloadManager
    let userSyncBridge: AppleUserSyncBridge
    let localMediaPlatform: AppleLocalMediaPlatform
    let container: DialbirdAppleContainer
    private(set) var dvrBridge: AppleDvrBridge?

    private(set) var uiState: MainUiState
    /// Non-tracked snapshot for views that subscribe exclusively to a domain slice (`A-PERF-1`).
    @ObservationIgnored private var _latestUiState: MainUiState
    @ObservationIgnored private var cachedSideGuide: [ChannelEntity]?

    func sideGuideChannels() -> [ChannelEntity] {
        if let cachedSideGuide { return cachedSideGuide }
        let channels = container.sideGuideChannels(
            state: _latestUiState, activeChannelId: _latestUiState.singlePlayer.activeChannelId, limit: 250
        )
        cachedSideGuide = channels
        return channels
    }
    var currentState: MainUiState { _latestUiState }
    private(set) var downloadsByItem: [String: [VodDownloadEntity]] = [:]
    private(set) var appLanguageTag: String
    private(set) var shellSlice: AppleShellSlice
    private(set) var catalogSlice: AppleCatalogSlice
    private(set) var epgSlice: AppleEpgSlice
    private(set) var playerSlice: ApplePlayerSlice
    private(set) var syncSlice: AppleSyncSlice
    private(set) var plexSlice: ApplePlexSlice
    private(set) var jellyfinSlice: AppleJellyfinSlice
    private(set) var settingsSlice: AppleSettingsSlice
    private(set) var localMediaSlice: AppleLocalMediaSlice
    private(set) var playbackDiagnosticsSlice: ApplePlaybackDiagnosticsSlice
    private(set) var profilePickerRevision: UInt64 = 0
    private(set) var multiViewRevision: UInt64 = 0
    private(set) var onboardingRevision: UInt64 = 0
    private(set) var sportsRevision: UInt64 = 0
    private(set) var homePlexRevision: UInt64 = 0
    private var recordingRevision: UInt64 = 0
    private var sourceSettingsRevision: UInt64 = 0

    var recordingsState: MainUiState {
        _ = recordingRevision
        return currentState
    }

    var sourceSettingsState: MainUiState {
        _ = sourceSettingsRevision
        return currentState
    }

    private(set) var toastState: ToastState?
    private(set) var syncStatusText: String
    private(set) var subtitleCues: [TextCue] = []
    private(set) var providerHealthBySource: [String: ProviderHealth] = [:]
    private(set) var upNextCountdownSec = 0
    private(set) var offlineStorageCapGb: Int = 0
    /// The guide's chosen time window, kept while the player replaces the guide. Nil follows the current time.
    var guideWindowStartSec: Int64?
    private var companionLibrary = CompanionLibrary()
    private(set) var companionPairingRevision: Int = 0

    private var currentCompanionOwner: CompanionLibrary.Owner? {
        _ = companionPairingRevision
        guard let server = companionClient.currentServer else { return nil }
        return CompanionLibrary.Owner(server: server, profileId: _latestUiState.activeProfile.id)
    }

    var companionStatus: CompanionStatusResponse? {
        companionLibrary.snapshot(for: currentCompanionOwner)?.status
    }

    private var lastCompanionProfileId: String?
    private var isAppBackgrounded: Bool = false
    private var lastNetworkPathSignature: String?
    @ObservationIgnored nonisolated(unsafe) private var pendingNetworkChangeWork: DispatchWorkItem?
    @ObservationIgnored private let dnsPathObserverToken: UUID
    @ObservationIgnored private var appPathObserverToken: UUID?

    var isMpvActiveOnPrimarySlot: Bool {
        playbackEngine.isMpvBackendActive(slotId: 0)
    }

    var isPictureAdjustmentsAvailableOnPrimarySlot: Bool {
        playbackEngine.isPictureAdjustmentsAvailable(slotId: 0)
    }

    private var pipRevision: UInt64 = 0
    var isPictureInPictureAvailable: Bool {
        _ = pipRevision
        return playbackEngine.canStartPictureInPicture(slotId: 0)
    }

    var isPictureInPictureActive: Bool {
        playbackEngine.isPictureInPictureActive(slotId: 0)
    }

    var canUseSavedGuideSearches: Bool {
        container.savedGuideSearches.allowed(owner: catalogSlice.activeProfileId)
    }

    var isCompanionPaired: Bool {
        _ = companionPairingRevision
        return companionClient.currentServer != nil
    }

    /// LAN DVR Companion recordings the active profile may see: gated through the same
    /// parental/profile policy as local recordings (`DialbirdStore.canAccessRecording`, which fails
    /// closed for unknown channels while restricted), and hidden entirely while replays are locked.
    var companionRecordings: [CompanionRecordingItem] {
        guard let snapshot = companionLibrary.snapshot(for: currentCompanionOwner),
              !isCompanionReplayLocked else { return [] }
        return snapshot.recordings.filter { canAccessCompanionRecording($0) }
    }

    var isCompanionReplayLocked: Bool {
        let rules = recordingsState.effectiveParentRules
        return rules.restricted && rules.lockReplays
    }

    func canAccessCompanionRecording(_ item: CompanionRecordingItem) -> Bool {
        guard !isCompanionReplayLocked else { return false }
        return store.canAccessRecording(item: Self.toRecording(from: item))
    }

    static func toRecording(from item: CompanionRecordingItem) -> Recording {
        Recording(
            id: item.id,
            channelId: item.channelId,
            sourceId: item.sourceId,
            channelTitle: item.channelTitle,
            groupKey: item.groupKey ?? "",
            feedKey: item.feedKey ?? "",
            title: item.title,
            startMs: item.startMs,
            endMs: item.endMs,
            status: item.status,
            detail: item.detail,
            safDocumentUri: nil,
            prePaddingMinutes: Int32(clamping: item.prePaddingMinutes ?? 0),
            postPaddingMinutes: Int32(clamping: item.postPaddingMinutes ?? 0),
            detailCode: item.detailCode,
            smbRelativePath: item.smbRelativePath,
            adMarkersJson: item.adMarkersJson,
            failoverCount: Int32(clamping: item.failoverCount ?? 0),
            originDevice: nil,
            smbTargetId: nil,
            contentRating: item.contentRating ?? "",
            autoRuleId: nil,
            userOverridden: false,
            programUid: "",
            alarmRevision: 0,
            appliedAlarmRevision: 0
        )
    }

    @ObservationIgnored nonisolated(unsafe) private var stateTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var toastTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var syncStatusTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var subtitleCuesTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var providerHealthTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var playbackDiagnosticsTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var upNextTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var companionRefreshTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var toastDismissWork: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var topShelfPersistWork: Task<Void, Never>?
    private enum PendingVodDeepLink: Equatable {
        case jellyfin(targetId: String, enqueuedUptime: TimeInterval)
        case iptvVod(key: String, enqueuedUptime: TimeInterval)

        var enqueuedUptime: TimeInterval {
            switch self {
            case .jellyfin(_, let t), .iptvVod(_, let t): return t
            }
        }
    }

    private var lastAppliedLanguageTag: String?
    private var lastPlexArtworkAuthSignature: String?
    private var lastTopShelfKey: TopShelfSnapshot?
    private var didPublishShelfSports = false
    private var lastJellyfinArtworkSignature: String?
    private var lastShelfChannels: AppleTopShelfChannels?
    @ObservationIgnored private var pendingVodDeepLink: PendingVodDeepLink?
    @ObservationIgnored private var pendingVodDeepLinkHeldByProfilePicker: Bool = false
    @ObservationIgnored private var pendingVodDeepLinkRequestedJellyfinLoad: Bool = false

    var store: DialbirdStore { container.store }

    /// Live active instance for background URLSession handoff and hosted unit tests.
    static weak var running: AppModel?

    init() {
        AppleMemoryBridge.shared.register(provider: AppleProcessMemoryProvider())
        AppleCryptoBridge.shared.register()
        ApplePinnedHttpBridge.shared.register(provider: ApplePinnedHttpProvider.shared)
        self.dnsPathObserverToken = Self.flushDnsOnNetworkPathChange()
        AppleSmbClient.shared.register()

        let keychainStore = AppleKeychainStore()
        self.keychain = keychainStore
        let strings = AppleStringsBridge()
        self.stringsBridge = strings
        let companion = LanDvrCompanionClient(keychain: keychainStore)
        self.companionClient = companion
        let engine = ApplePlaybackEngine()
        self.playbackEngine = engine
        let downloadManager = AppleVodDownloadManager.shared
        self.vodDownloadManager = downloadManager
        let syncBridge = AppleUserSyncBridge()
        self.userSyncBridge = syncBridge
        let localMedia = AppleLocalMediaPlatform()
        self.localMediaPlatform = localMedia

        let appVersion = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "3.11.0"
        #if os(tvOS)
        let dbBaseDir = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        #else
        let dbBaseDir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        #endif
        let storageDir = dbBaseDir.appendingPathComponent("Dialbird", isDirectory: true)
        try? FileManager.default.createDirectory(at: storageDir, withIntermediateDirectories: true)
        let dbPath = storageDir.appendingPathComponent("dialbird.db").path

        #if os(tvOS)
        let missingCatalog = UserDefaults.standard.bool(forKey: Self.catalogInitializedKey)
            && !FileManager.default.fileExists(atPath: dbPath)
        let isTvDevice = true
        let supportsPip = false
        let deviceLabel = "Apple TV"
        #else
        let isTvDevice = false
        let supportsPip = true
        let deviceLabel = UIDevice.current.userInterfaceIdiom == .pad ? "iPad" : "iPhone"
        #endif

        weak var weakContainerRef: DialbirdAppleContainer?
        let dvrBridge = AppleDvrBridge(
            companion: companion,
            smb: .shared,
            originLabel: deviceLabel,
            smbSecretProvider: {
                weakContainerRef?.secretStore.getSmbDvrConfig()
            }
        )
        self.dvrBridge = dvrBridge

        let builtContainer = DialbirdAppleContainer(
            dbPath: dbPath,
            playbackEngine: engine,
            isTvDevice: isTvDevice,
            appVersion: appVersion,
            supportsPip: supportsPip,
            deviceModelName: UIDevice.current.model,
            keychainStore: keychainStore,
            dvrDelegate: dvrBridge,
            lanBridgeDelegate: AppleLanBridge.shared,
            preferencesSuiteName: Self.appGroupId,
            strings: AppleStringsBridgeFactory.shared.create(delegate: strings),
            sportsBundleJsonLoader: {
                AppleLanBridge.shared.readAssetText(assetName: "default_sports_config.json")
            },
            onLocaleChanged: { tag in
                strings.setLanguageTag(tag)
                if tag.isEmpty {
                    UserDefaults.standard.removeObject(forKey: "AppleLanguages")
                } else {
                    UserDefaults.standard.set([tag], forKey: "AppleLanguages")
                }
            },
            onClearJellyfinArtworkCache: {
                ApplePlexArtworkAuthStore.shared.invalidatePrivateImages()
            },
            onClearPlexArtworkCache: {
                ApplePlexArtworkAuthStore.shared.clearAndPurgeCache()
            },
            dolbyVisionAvailable: {
                // Query on each negotiation so a route change never reuses the prior
                // display. Generic HDR eligibility alone cannot identify Dolby Vision.
                return KotlinBoolean(bool: AppleVideoOutput.supportsDolbyVision(modes: AVPlayer.availableHDRModes))
            },
            onLocalPlaybackActive: { active in
                let on = active.boolValue
                DispatchQueue.main.async {
                    UIApplication.shared.isIdleTimerDisabled = on && UIApplication.shared.applicationState == .active
                }
            },
            platformDownloadsDir: downloadManager.downloadsDirPath(),
            vodDownloadPlatformHost: downloadManager,
            reminderDelegate: AppleReminderBridge.shared
        )
        weakContainerRef = builtContainer
        builtContainer.setLocalMediaDelegate(delegate: localMedia)
        self.container = builtContainer
        companion.setMutationRestrictedProvider { [weak weakContainerRef] in
            // Fail closed if the container is gone.
            weakContainerRef?.uiState.value.isMutationRestricted ?? true
        }
        dvrBridge.setCompanionReplayLockedProvider { [weak weakContainerRef] in
            // Fail closed if the container is gone.
            guard let state = weakContainerRef?.uiState.value else { return true }
            let rules = state.effectiveParentRules
            return (rules.restricted && rules.lockReplays) || !state.enabledModules.effectiveDvr
        }
        engine.playbackMessage = { strings.string(forKey: $0) }
        engine.externalHandoffAllowed = { [weak weakContainerRef] in
            guard let rules = weakContainerRef?.uiState.value.effectiveParentRules else { return false }
            return ParentalGate.shared.allowsExternalHandoff(rules: rules)
        }
        engine.plexConfigProvider = { [weak weakContainerRef] in
            weakContainerRef?.store.plexSecretStore.getPlexConfig()
        }
        engine.plexActiveTargetFallbackProvider = { [weak weakContainerRef] in
            (weakContainerRef?.store.activeTarget as? ActivePlaybackTargetPlexItemTarget)?.plan.fallbackUrl
        }
        engine.plexActiveBaseUrlProvider = { [weak weakContainerRef] in
            weakContainerRef?.uiState.value.plex.activeBaseUrl ?? ""
        }
        engine.nowPlayingTitleProvider = { [weak weakContainerRef] slotId in
            guard slotId == 0, let sp = weakContainerRef?.uiState.value.singlePlayer else { return nil }
            let title = sp.title.trimmingCharacters(in: .whitespacesAndNewlines)
            let subtitle = sp.subtitle.trimmingCharacters(in: .whitespacesAndNewlines)
            return title.isEmpty ? nil : (title, subtitle)
        }
        engine.afrScopeProvider = { [weak weakContainerRef] in
            weakContainerRef?.uiState.value.afrScope ?? .all
        }
        engine.afrSwitchDelayMsProvider = { [weak weakContainerRef] in
            weakContainerRef?.uiState.value.afrSwitchDelayMs ?? 0
        }
        downloadManager.setMaxOfflineStorageBytesProvider { [weak weakContainerRef] in
            weakContainerRef?.maxOfflineStorageBytes ?? 0
        }
        syncBridge.attach(container: builtContainer)
        let initialState = builtContainer.uiState.value
        engine.setCaptionStyle(initialState.captionStyle)
        self.uiState = initialState
        self._latestUiState = initialState
        self.downloadsByItem = Dictionary(grouping: initialState.vodDownloads, by: \.itemId)
        self.appLanguageTag = initialState.appLanguageTag
        self.shellSlice = AppleShellSlice(state: initialState)
        self.catalogSlice = AppleCatalogSlice(state: initialState)
        self.epgSlice = AppleEpgSlice(state: initialState)
        self.playerSlice = ApplePlayerSlice(state: initialState)
        self.syncSlice = AppleSyncSlice(state: initialState)
        self.plexSlice = ApplePlexSlice(state: initialState)
        self.jellyfinSlice = AppleJellyfinSlice(state: initialState)
        self.settingsSlice = AppleSettingsSlice(state: initialState)
        self.localMediaSlice = AppleLocalMediaSlice(state: initialState)
        self.playbackDiagnosticsSlice = ApplePlaybackDiagnosticsSlice(state: builtContainer.playbackDiagnosticsState.value)
        self.toastState = builtContainer.toastState.value
        self.syncStatusText = builtContainer.syncStatusText.value
        self.providerHealthBySource = builtContainer.providerHealth.value
        self.offlineStorageCapGb = Int(builtContainer.offlineStorageCapGb)
        self.lastCompanionProfileId = initialState.activeProfile.id
        let initialTag = initialState.appLanguageTag
        self.lastAppliedLanguageTag = initialTag
        strings.setLanguageTag(initialTag)
        #if os(tvOS)
        showCatalogRecovery = missingCatalog
        #endif
        AppleReminderBridge.shared.configure(container: builtContainer, strings: strings)
        engine.onPipAvailabilityChanged = { [weak self] in
            Task { @MainActor [weak self] in self?.pipRevision &+= 1 }
        }
        engine.onSlot0PipEnded = { [weak self] pipOwnerToken in
            Task { @MainActor [weak self] in
                guard let self, self.isAppBackgrounded else { return }
                let resolvedToken = Self.resolvedPipEndedToken(
                    captured: pipOwnerToken,
                    isSinglePlayerOpen: self.currentState.singlePlayer.isSinglePlayerOpen
                )
                self.container.onPictureInPictureStoppedWhileBackgrounded(
                    generation: resolvedToken.map { KotlinLong(value: $0) }
                )
            }
        }
        companion.setOnPairingChanged { [weak self] in
            Task { @MainActor [weak self] in
                guard let self else { return }
                self.companionPairingRevision &+= 1
                self.refreshCompanionStatus()
            }
        }

        Task { @MainActor [weak self] in
            guard let self, let refs = try? await self.container.localMediaAccessRefs() else { return }
            self.localMediaPlatform.bookmarkManager.restorePersistedSecurityGrants(ownedRefs: Set(refs))
        }
        startObservers()
        startNetworkMonitor()
        Self.running = self
    }

    private func startNetworkMonitor() {
        // A-BUG-3: Share the single consolidated AppleNetworkPathObserver instead of spinning a duplicate NWPathMonitor.
        appPathObserverToken = AppleNetworkPathObserver.shared.addPathObserver(deliverInitial: true) { [weak self] snapshot, _ in
            guard let self else { return }
            let signature = snapshot.appSignature
            let online = snapshot.isOnline
            Task { @MainActor [weak self] in
                guard let self else { return }
                // Not debounced: playback must know about an outage before its own error arrives.
                self.container.setNetworkOnline(online: online)
                let previous = self.lastNetworkPathSignature
                self.lastNetworkPathSignature = signature
                // Skip the initial path callback on startup so cold-start racing is undisturbed.
                guard previous != nil, previous != signature else { return }
                self.pendingNetworkChangeWork?.cancel()
                let work = DispatchWorkItem { [weak self] in
                    self?.store.onNetworkConnectivityChanged()
                }
                self.pendingNetworkChangeWork = work
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.5, execute: work)
            }
        }
    }

    /// Flushes the shared Kotlin client at once, and also when only the gateway changes, as when moving between two
    /// Wi-Fi networks. The store's own network hook is debounced and does not tell those apart.
    /// Nonisolated because the observer runs on the path monitor's queue.
    nonisolated private static func flushDnsOnNetworkPathChange() -> UUID {
        AppleNetworkPathObserver.shared.addObserver {
            IptvHttpClient.Companion.shared.clearDnsCaches()
        }
    }

    deinit {
        AppleNetworkPathObserver.shared.removeObserver(dnsPathObserverToken)
        if let appPathObserverToken {
            AppleNetworkPathObserver.shared.removeObserver(appPathObserverToken)
        }
        pendingNetworkChangeWork?.cancel()
        DispatchQueue.main.async {
            UIApplication.shared.isIdleTimerDisabled = false
        }
        stateTask?.cancel()
        toastTask?.cancel()
        syncStatusTask?.cancel()
        subtitleCuesTask?.cancel()
        providerHealthTask?.cancel()
        playbackDiagnosticsTask?.cancel()
        upNextTask?.cancel()
        companionRefreshTask?.cancel()
        toastDismissWork?.cancel()
        topShelfPersistWork?.cancel()
    }

    var activeLocale: Locale {
        let clean = appLanguageTag.trimmingCharacters(in: .whitespacesAndNewlines)
        return clean.isEmpty ? .autoupdatingCurrent : Locale(identifier: clean)
    }

    var activeLayoutDirection: LayoutDirection {
        let resolved = DialbirdLocales.resolvedTag(appLanguageTag)
        let langCode = resolved.split(separator: "-").first.map(String.init) ?? "en"
        return Locale.characterDirection(forLanguage: langCode) == .rightToLeft ? .rightToLeft : .leftToRight
    }

    func loc(_ key: String, fallback: String? = nil, _ args: Any...) -> String {
        // A-PERF-1: Track only `appLanguageTag` instead of monolithic `uiState`.
        _ = appLanguageTag
        return stringsBridge.string(forKey: key, fallback: fallback, args: args)
    }

    func pluralLoc(_ key: String, count: Int, _ args: Any...) -> String {
        _ = appLanguageTag
        return stringsBridge.pluralString(forKey: key, count: count, args: args)
    }

    static func foregroundDownloadsToPause(_ rows: [VodDownloadEntity], profileId: String) -> Set<String> {
        Set(rows.compactMap { row in
            guard row.profileId == profileId,
                  row.status == VodDownloadEntity.companion.STATUS_DOWNLOADING ||
                    row.status == VodDownloadEntity.companion.STATUS_QUEUED else { return nil }
            return row.downloadId
        })
    }

    func pauseForegroundDownloads() {
        guard isAppBackgrounded else { return }
        let state = currentState
        for id in Self.foregroundDownloadsToPause(state.vodDownloads, profileId: state.activeProfile.id) {
            pauseVodDownload(downloadId: id)
        }
    }

    func handleScenePhase(_ phase: ScenePhase) {
        playbackEngine.setMpvSceneSuspended(phase != .active)
        switch phase {
        case .active:
            isAppBackgrounded = false
            UIApplication.shared.isIdleTimerDisabled = container.displayPlaybackActive
            container.onForeground()
            vodDownloadManager.handleSceneActive()
            refreshCompanionStatus()
        case .background:
            isAppBackgrounded = true
            #if !os(tvOS)
            // The shared downloader checkpoints asynchronously. Start while iOS still grants
            // background time and before parental relock can remove rows from the visible list.
            pauseForegroundDownloads()
            #endif
            let keepLiveAudio = uiState.bgAudioEnabled && uiState.singlePlayer.isSinglePlayerOpen && uiState.singlePlayer.isLiveStream && !uiState.singlePlayer.isPaused
            let keepPipAlive = playbackEngine.isPictureInPictureActive(slotId: 0)
            UIApplication.shared.isIdleTimerDisabled = false
            container.onBackground(keepLiveAudioAlive: keepLiveAudio, keepPictureInPicture: keepPipAlive)
        default:
            break
        }
    }

    func handleDeepLink(_ url: URL) {
        guard url.scheme?.lowercased() == "dialbird" else { return }
        let host = url.host?.lowercased() ?? ""
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let query = Dictionary(
            (components?.queryItems ?? []).compactMap { item in
                item.value.map { (item.name, $0) }
            },
            uniquingKeysWith: { _, latest in latest }
        )
        let targetId = query["id"] ?? url.pathComponents.dropFirst().first ?? ""
        switch host {
        case "channel":
            clearPendingVodDeepLink()
            if !targetId.isEmpty { store.handleDeepLinkChannel(channelId: targetId) }
        case "replay":
            clearPendingVodDeepLink()
            if !targetId.isEmpty { store.handleDeepLinkReplay(replayId: targetId) }
        case "recording":
            clearPendingVodDeepLink()
            if !targetId.isEmpty { store.handleDeepLinkRecording(recordingId: targetId) }
        case "catchup":
            clearPendingVodDeepLink()
            if let ch = query["channelId"], let startSec = query["startSec"].flatMap(Int64.init) {
                store.handleDeepLinkCatchup(channelId: ch, startEpochSec: startSec)
            }
        case "plex":
            clearPendingVodDeepLink()
            let segments = url.pathComponents.filter { $0 != "/" }
            let machineId = query["serverMachineId"] ?? (segments.count >= 2 ? segments[0] : _latestUiState.plex.serverMachineId)
            let ratingKey = query["ratingKey"] ?? (segments.count >= 2 ? segments[1] : targetId)
            if !ratingKey.isEmpty {
                store.openPlexDeepLink(serverMachineId: machineId, ratingKey: ratingKey)
            }
        case "offline_vod":
            clearPendingVodDeepLink()
            if !targetId.isEmpty {
                store.handleDeepLinkOfflineVod(downloadId: targetId)
            }
        case "jellyfin":
            if !targetId.isEmpty {
                pendingVodDeepLinkHeldByProfilePicker = false
                pendingVodDeepLinkRequestedJellyfinLoad = false
                pendingVodDeepLink = .jellyfin(
                    targetId: targetId,
                    enqueuedUptime: ProcessInfo.processInfo.systemUptime
                )
                if !tryFulfillPendingVodDeepLink(with: _latestUiState),
                   !_latestUiState.isProfileSelectionRequired {
                    _ = store.refreshUnifiedContinueWatching()
                    if _latestUiState.jellyfin.isConfigured && _latestUiState.jellyfin.resumeItems.isEmpty {
                        pendingVodDeepLinkRequestedJellyfinLoad = true
                        store.loadJellyfinHome(forceRefresh: false)
                    }
                }
            }
        case "vod", "iptv_vod":
            let key = query["key"] ?? targetId
            if !key.isEmpty {
                pendingVodDeepLinkHeldByProfilePicker = false
                pendingVodDeepLinkRequestedJellyfinLoad = false
                pendingVodDeepLink = .iptvVod(
                    key: key,
                    enqueuedUptime: ProcessInfo.processInfo.systemUptime
                )
                if !tryFulfillPendingVodDeepLink(with: _latestUiState),
                   !_latestUiState.isProfileSelectionRequired {
                    _ = store.refreshUnifiedContinueWatching()
                }
            }
        case "home":
            clearPendingVodDeepLink()
            store.selectSection(section: .home)
        default:
            break
        }
    }

    private func clearPendingVodDeepLink() {
        pendingVodDeepLink = nil
        pendingVodDeepLinkHeldByProfilePicker = false
        pendingVodDeepLinkRequestedJellyfinLoad = false
    }

    @discardableResult
    private func tryFulfillPendingVodDeepLink(with st: MainUiState) -> Bool {
        guard var pending = pendingVodDeepLink else { return false }
        // D-17 / APL-M-10: hold deep links while PIN-gated profile selection is required
        // instead of discarding them; reset the 30 s freshness window once profile unlock completes.
        if st.isProfileSelectionRequired {
            pendingVodDeepLinkHeldByProfilePicker = true
            return false
        }
        let nowUptime = ProcessInfo.processInfo.systemUptime
        if pendingVodDeepLinkHeldByProfilePicker {
            pendingVodDeepLinkHeldByProfilePicker = false
            switch pending {
            case .jellyfin(let targetId, _):
                pending = .jellyfin(targetId: targetId, enqueuedUptime: nowUptime)
            case .iptvVod(let key, _):
                pending = .iptvVod(key: key, enqueuedUptime: nowUptime)
            }
            pendingVodDeepLink = pending
            _ = store.refreshUnifiedContinueWatching()
        }
        if nowUptime - pending.enqueuedUptime > 30.0 {
            clearPendingVodDeepLink()
            return false
        }
        let externalRules = ParentalGate.shared.forExternalLauncher(rules: st.effectiveParentRules)
        switch pending {
        case .jellyfin(let targetId, _):
            if !st.enabledModules.jellyfin || (externalRules.restricted && externalRules.lockReplays) {
                clearPendingVodDeepLink()
                store.selectSection(section: .settings)
                return true
            }
            if let cw = st.unifiedContinueWatching.first(where: {
                $0.source == .jellyfin && ($0.jellyfinItem?.id == targetId || $0.key == "jellyfin:\(targetId)")
            }) {
                clearPendingVodDeepLink()
                store.openUnifiedContinueWatchingItem(item: cw, startOver: false)
                return true
            }
            if let item = st.jellyfin.resumeItems.first(where: { $0.id == targetId }) {
                clearPendingVodDeepLink()
                store.openJellyfinPlayback(
                    item: item,
                    nextEpisode: nil,
                    episodeQueue: [],
                    startOver: false,
                    forceTranscode: false,
                    overrideStartPositionMs: PlaybackConstants.shared.TIME_UNSET
                )
                return true
            }
            // APL-M-10: Cold-launch deep link may arrive before jellyfin.isConfigured hydrates;
            // trigger loadJellyfinHome once hydration completes so resumeItems populate.
            if st.jellyfin.isConfigured && st.jellyfin.resumeItems.isEmpty && !pendingVodDeepLinkRequestedJellyfinLoad {
                pendingVodDeepLinkRequestedJellyfinLoad = true
                store.loadJellyfinHome(forceRefresh: false)
            }
            return false
        case .iptvVod(let key, _):
            if !st.enabledModules.iptvVod || (externalRules.restricted && externalRules.lockReplays) {
                clearPendingVodDeepLink()
                store.selectSection(section: .settings)
                return true
            }
            if let cw = st.unifiedContinueWatching.first(where: {
                $0.source == .iptvVod && ($0.key == key || $0.progressEntity?.itemId == key)
            }) {
                clearPendingVodDeepLink()
                store.openUnifiedContinueWatchingItem(item: cw, startOver: false)
                return true
            }
            return false
        }
    }

    func refreshCompanionStatus() {
        companionRefreshTask?.cancel()
        companionRefreshTask = nil
        let current = currentCompanionOwner
        companionLibrary.select(current)
        guard let request = current else {
            AppleDvrBridge.pruneOrphanedReceipts(retainingIds: Set(_latestUiState.recordings.map(\.id)))
            return
        }
        companionRefreshTask = Task { @MainActor [weak self] in
            guard let self else { return }
            let status = try? await self.companionClient.fetchStatus()
            guard !Task.isCancelled, self.companionLibrary.publish(
                request, current: self.currentCompanionOwner, update: { $0.status = status }
            ) else { return }
            guard let recs = try? await self.companionClient.fetchRecordings(server: request.server),
                  !Task.isCancelled, self.companionLibrary.publish(
                      request, current: self.currentCompanionOwner, update: { $0.recordings = recs }
                  ) else { return }

            // H11: Reconcile local Apple-scheduled rows in Room against the authoritative Companion list.
            let mapped: [Recording] = recs.map(Self.toRecording(from:))
            try? await self.container.reconcileCompanionRecordings(items: mapped)
            guard !Task.isCancelled, self.currentCompanionOwner == request else { return }
            let activeIds = Set(recs.map(\.id)).union(self._latestUiState.recordings.map(\.id))
            AppleDvrBridge.pruneOrphanedReceipts(retainingIds: activeIds)
        }
    }

    func buildRedactedPlaybackDetailsText() -> String {
        container.buildRedactedPlaybackDetailsText()
    }

    func copyRedactedDiagnosticsToClipboard() {
        #if !os(tvOS)
        let text = buildRedactedPlaybackDetailsText()
        guard !text.isEmpty else { return }
        UIPasteboard.general.string = text
        store.showToast(msg: stringsBridge.string(forKey: "player_details_copied"), action: nil)
        #endif
    }

    // MARK: - Wave 2B Bridge Wrappers (P01, T01, T05, D01, D06, S01-S04, G01-G03)

    func confirmPlayPlexOfflineAlternate() {
        container.confirmPlayPlexOfflineAlternate()
    }

    func dismissPlexOfflineAlternatePrompt() {
        container.dismissPlexOfflineAlternatePrompt()
    }

    @discardableResult
    func downloadActiveIptvVodItem() -> Bool {
        container.downloadActiveIptvVodItem()
    }

    func acceptHeldGuideFeed(sourceId: String, feedKey: String = "*") async {
        try? await container.acceptHeldGuideFeed(sourceId: sourceId, feedKey: feedKey)
    }

    func handleReminderDeepLink(
        reminderId: String,
        channelId: String = "",
        gameId: String = "",
        expectedTriggerEpochSec: Int64? = nil
    ) {
        container.handleReminderDeepLink(
            reminderId: reminderId,
            channelId: channelId,
            gameId: gameId,
            expectedTriggerEpochSec: expectedTriggerEpochSec.map { KotlinLong(value: $0) }
        )
    }

    /// C-M19: When a PiP session captured no saved-recording owner token (`nil`) and single player is
    /// no longer open, return sentinel `0` so Kotlin rejects the stale event instead of wildcarding an
    /// active saved-recording PiP session.
    static func resolvedPipEndedToken(captured: Int64?, isSinglePlayerOpen: Bool) -> Int64? {
        if let captured { return captured }
        return isSinglePlayerOpen ? nil : 0
    }

    @discardableResult
    func beginSavedRecordingPipSession() -> Int64 {
        let token = container.beginSavedRecordingPipSession()
        playbackEngine.setSlot0PipOwnerToken(token)
        return token
    }

    func endSavedRecordingPipSession(token: Int64?) {
        playbackEngine.clearSlot0PipOwnerToken(matching: token)
        store.setSavedRecordingOpen(open: false)
    }

    func reportChannelLogoLoadFailed(channelId: String, sourceId: String = "") {
        container.onChannelLogoLoadFailed(channelId: channelId, sourceId: sourceId)
    }

    func onPictureInPictureStoppedWhileBackgrounded(generation: Int64? = nil) {
        container.onPictureInPictureStoppedWhileBackgrounded(
            generation: generation.map { KotlinLong(value: $0) }
        )
    }

    @discardableResult
    func openUnifiedContinueWatchingCopy(_ copy: WorkCopyOption, startOver: Bool = false) -> Bool {
        container.openUnifiedContinueWatchingCopy(copy: copy, startOver: startOver)
    }

    func groupWorkCopies(_ copyKeys: [String], targetGroupId: String) async {
        try? await container.groupWorkCopies(copyKeys: copyKeys, targetGroupId: targetGroupId)
    }

    func ungroupWorkCopy(_ copyKey: String) async {
        try? await container.ungroupWorkCopy(copyKey: copyKey)
    }

    func resetWorkCopyGroupingOverride(_ copyKey: String) async {
        try? await container.resetWorkCopyGroupingOverride(copyKey: copyKey)
    }

    @discardableResult
    func refreshUnifiedWorkCopyGroups() async -> [UnifiedWorkCopyGroup] {
        (try? await container.refreshUnifiedWorkCopyGroups()) ?? []
    }

    @discardableResult
    func repairPersonalizationStore(
        watchlist: Bool,
        followed: Bool,
        keepRecoverableBase: Bool
    ) -> PersonalizationHealthState {
        container.repairPersonalizationStore(
            watchlist: watchlist,
            followed: followed,
            keepRecoverableBase: keepRecoverableBase
        )
    }

    @discardableResult
    func repairPersonalizationPerStore(
        repairWatchlist: Bool,
        keepWatchlistBase: Bool,
        repairFollowed: Bool,
        keepFollowedBase: Bool
    ) -> PersonalizationHealthState {
        container.repairPersonalizationPerStore(
            repairWatchlist: repairWatchlist,
            keepWatchlistBase: keepWatchlistBase,
            repairFollowed: repairFollowed,
            keepFollowedBase: keepFollowedBase
        )
    }

    @discardableResult
    func refreshOutboxSyncStatus() async -> OutboxSyncStatus {
        (try? await container.refreshOutboxSyncStatus()) ?? currentState.outboxSyncStatus
    }

    @discardableResult
    func resolveOutboxConflictUseLocal(_ entry: PlexOfflineProgressOutboxEntity) async -> Bool {
        do {
            return dialbirdUnwrapBool(try await container.resolveOutboxConflictUseLocal(entry: entry))
        } catch {
            return false
        }
    }

    @discardableResult
    func resolveOutboxConflictUseServer(_ entry: PlexOfflineProgressOutboxEntity) async -> Bool {
        do {
            return dialbirdUnwrapBool(try await container.resolveOutboxConflictUseServer(entry: entry))
        } catch {
            return false
        }
    }

    @discardableResult
    func retryBlockedOutboxEntry(_ entry: PlexOfflineProgressOutboxEntity) async -> Bool {
        do {
            return dialbirdUnwrapBool(try await container.retryBlockedOutboxEntry(entry: entry))
        } catch {
            return false
        }
    }

    func dismissPendingDispatcharrBooking(requestId: String) async {
        try? await container.dismissPendingDispatcharrBooking(requestId: requestId)
    }

    @discardableResult
    func retryPendingDispatcharrBooking(requestId: String) async -> String? {
        try? await container.retryPendingDispatcharrBooking(requestId: requestId)
    }

    func reconcilePendingDispatcharrBookings(sourceId: String? = nil) async {
        try? await container.reconcilePendingDispatcharrBookings(sourceId: sourceId)
    }

    // MARK: - Local Media Library (G01)

    private(set) var localMediaOperationError: String?

    /// Recheck durable ownership, even after cancellation. An import can commit before
    /// the subsequent UI refresh throws, and another root can share an existing grant.
    private func retireUnusedBookmarks(_ candidates: [String?]) async {
        let refs = Set(candidates.compactMap { $0 })
        guard !refs.isEmpty else { return }
        await Task { @MainActor in
            guard let owned = try? await container.localMediaAccessRefs() else { return }
            localMediaPlatform.bookmarkManager.retireUnused(
                refs, ownedRefs: owned, playing: currentState.singlePlayer.isSinglePlayerOpen
            )
        }.value
    }

    @discardableResult
    func openLocalMediaSingleFile(url: URL) async -> Bool {
        var pending: String?
        localMediaOperationError = nil
        do {
            let registered = try localMediaPlatform.bookmarkManager.registerUserPickedURL(url, isDirectory: false)
            pending = registered.platformAccessRef
            let res = try await container.openLocalMediaSingleFile(
                platformAccessRef: registered.platformAccessRef,
                displayName: registered.displayName
            )
            if dialbirdUnwrapBool(res) { return true }
        } catch { localMediaOperationError = error.localizedDescription }
        await retireUnusedBookmarks([pending])
        return false
    }

    @discardableResult
    func addLocalMediaRoot(url: URL) async -> LocalMediaRootEntity? {
        var pending: String?
        localMediaOperationError = nil
        do {
            let registered = try localMediaPlatform.bookmarkManager.registerUserPickedURL(url, isDirectory: true)
            pending = registered.platformAccessRef
            let root = try await container.addLocalMediaRoot(
                platformAccessRef: registered.platformAccessRef,
                displayName: registered.displayName
            )
            if root.platformAccessRef != pending { await retireUnusedBookmarks([pending]) }
            return root
        } catch {
            localMediaOperationError = error.localizedDescription
            await retireUnusedBookmarks([pending])
            return nil
        }
    }

    func scanLocalMediaRoot(rootId: String) {
        container.scanLocalMediaRoot(rootId: rootId)
    }

    func cancelLocalMediaScan() {
        container.cancelLocalMediaScan()
    }

    @discardableResult
    func reconnectLocalMediaRoot(rootId: String, url: URL) async -> Bool {
        let previous = currentState.localMedia.roots.first(where: { $0.rootId == rootId })?.platformAccessRef
        var pending: String?
        localMediaOperationError = nil
        do {
            let registered = try localMediaPlatform.bookmarkManager.registerUserPickedURL(url, isDirectory: true)
            pending = registered.platformAccessRef
            let res = try await container.reconnectLocalMediaRoot(
                rootId: rootId,
                newPlatformAccessRef: registered.platformAccessRef,
                newDisplayName: registered.displayName
            )
            await retireUnusedBookmarks([previous, pending])
            return dialbirdUnwrapBool(res)
        } catch {
            localMediaOperationError = error.localizedDescription
            await retireUnusedBookmarks([previous, pending])
            return false
        }
    }

    func forgetLocalMediaRoot(rootId: String, clearProgress: Bool = false) async {
        let accessRef = currentState.localMedia.roots.first(where: { $0.rootId == rootId })?.platformAccessRef
        localMediaOperationError = nil
        do {
            try await container.forgetLocalMediaRoot(rootId: rootId, clearProgress: clearProgress)
            await retireUnusedBookmarks([accessRef])
        } catch {
            localMediaOperationError = error.localizedDescription
        }
    }

    func playLocalMediaEdition(editionId: String, startOver: Bool = false) {
        container.playLocalMediaEdition(editionId: editionId, startOver: startOver)
    }

    // MARK: - Profiles & Kids Mode

    func openProfilePicker() {
        container.openProfilePicker()
    }

    func dismissProfilePicker() {
        container.dismissProfilePicker()
    }

    /// `pinInput`: Kids-exit (parent/admin) PIN when leaving Kids Mode, otherwise the target's PIN.
    /// `targetPinInput`: second step of a Kids exit to a PIN-protected profile (the target's own PIN).
    func switchProfile(profileId: String, pinInput: String? = nil, targetPinInput: String? = nil) async -> Bool {
        do {
            let res = try await container.switchProfile(profileId: profileId, pinInput: pinInput, targetPinInput: targetPinInput)
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func createProfile(
        name: String,
        avatarColor: String = "#38BDF8",
        isKidsProfile: Bool = false,
        allowedGroupsJson: String? = nil,
        countryFilterJson: String? = nil,
        pin: String? = nil
    ) async throws -> UserProfileEntity {
        try await container.createProfile(
            name: name,
            avatarColor: avatarColor,
            isKidsProfile: isKidsProfile,
            allowedGroupsJson: allowedGroupsJson,
            countryFilterJson: countryFilterJson,
            pin: pin
        )
    }

    func updateProfile(
        profileId: String,
        name: String? = nil,
        avatarColor: String? = nil,
        isKidsProfile: Bool? = nil,
        allowedGroupsJson: String? = nil,
        countryFilterJson: String? = nil,
        pin: String? = nil,
        clearPin: Bool = false,
        clearAllowedGroups: Bool = false,
        clearCountryFilter: Bool = false,
        authPin: String? = nil
    ) async throws -> UserProfileEntity? {
        try await container.updateProfile(
            profileId: profileId,
            name: name,
            avatarColor: avatarColor,
            isKidsProfile: isKidsProfile.map { KotlinBoolean(bool: $0) },
            allowedGroupsJson: allowedGroupsJson,
            countryFilterJson: countryFilterJson,
            pin: pin,
            clearPin: clearPin,
            clearAllowedGroups: clearAllowedGroups,
            clearCountryFilter: clearCountryFilter,
            authPin: authPin
        )
    }

    /// Deletes a profile; a PIN-protected profile needs its own PIN or the admin/parent PIN in `authPin`.
    func deleteProfile(profileId: String, authPin: String? = nil) async -> Bool {
        do {
            let res = try await container.deleteProfile(profileId: profileId, authPin: authPin)
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    /// D-19 step 1: checks the Kids-exit (parent/admin) PIN without switching profiles.
    func verifyKidsExitPin(pinInput: String?) async -> Bool {
        do {
            let res = try await container.verifyKidsExitPin(pinInput: pinInput)
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func unlockKidsSettings(pinInput: String?) async -> Bool {
        do {
            let res = try await container.unlockKidsSettings(pinInput: pinInput)
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func lockKidsSettings() {
        container.lockKidsSettings()
    }

    // MARK: - Manual Catch-Up & Diagnostics

    func playManualCatchup(channel: ChannelEntity, startEpochSec: Int64, durationMinutes: Int = 120) {
        container.playManualCatchup(channel: channel, startEpochSec: startEpochSec, durationMinutes: Int32(durationMinutes))
    }

    func runCatchupDiagnostics(channel: ChannelEntity) {
        container.runCatchupDiagnostics(channel: channel)
    }

    func dismissCatchupDiagnostics() {
        container.dismissCatchupDiagnostics()
    }

    // MARK: - Audio Boost & Dual Engine Preference

    func setAudioGainPercent(_ percent: Int, channelId: String? = nil) {
        container.setAudioGainPercent(percent: Int32(percent), channelId: channelId)
    }

    func setPlaybackEnginePreference(_ pref: PlaybackEnginePreference, channelId: String? = nil) {
        container.setPlaybackEnginePreference(pref: pref, channelId: channelId)
    }

    // MARK: - Jellyfin MediaSegments

    func skipActiveMediaSegment() {
        container.skipActiveMediaSegment()
    }

    // MARK: - Offline VOD Downloads

    @discardableResult
    func enqueueIptvVodDownload(item: VodCatalogItem, episode: VodEpisodeItem? = nil) -> String {
        container.enqueueIptvVodDownload(item: item, episode: episode)
    }

    func enqueueJellyfinDownload(item: JellyfinItem) {
        container.enqueueJellyfinDownload(item: item)
    }

    func enqueuePlexDownload(
        item: PlexMediaItem,
        mode: PlexDownloadMode = .original,
        onSettled: @escaping @MainActor () -> Void
    ) {
        vodDownloadManager.enqueuePlexDownload(container: container, item: item, mode: mode, onSettled: onSettled)
    }

    // MARK: - Modular App Features & Plex Media Server

    func setEnabledAppModules(_ modules: EnabledAppModules) {
        store.setEnabledAppModules(next: modules)
    }

    func startPlexPinAuth() {
        store.startPlexPinAuth()
    }

    func cancelPlexAuth() {
        store.cancelPlexAuth()
    }

    func loadPlexHomeUsers() {
        store.loadPlexHomeUsers()
    }

    func switchPlexHomeUser(userUuid: String, pin: String? = nil) async -> Bool {
        do {
            let res = try await store.switchPlexHomeUser(userUuid: userUuid, pin: pin)
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func configurePlexServerManually(
        baseUrl: String,
        token: String,
        serverName: String = "",
        machineId: String = ""
    ) async -> Bool {
        do {
            let res = try await store.configurePlexServerManually(
                baseUrl: baseUrl,
                token: token,
                serverName: serverName,
                machineId: machineId,
                allowSmbDirectPath: nil,
                smbHostOverride: nil
            )
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func upsertPlexSmbMapping(_ mapping: PlexSmbPathMapping) {
        store.upsertPlexSmbMapping(mapping: mapping)
    }

    func removePlexSmbMapping(_ mappingIdOrPrefix: String) {
        store.removePlexSmbMapping(mappingIdOrPrefix: mappingIdOrPrefix)
    }

    func setPlexPreferredPlaybackMode(_ mode: PlexPlaybackMode) {
        store.setPlexPreferredPlaybackMode(mode: mode)
    }

    func setPlexRemoteMaxBitrateKbps(_ kbps: Int) {
        store.setPlexRemoteMaxBitrateKbps(kbps: Int32(kbps))
    }

    func setPlexTranscodeMaxBitrateKbps(_ kbps: Int) {
        store.setPlexTranscodeMaxBitrateKbps(kbps: Int32(kbps))
    }

    func disconnectPlex() {
        store.disconnectPlex()
    }

    func racePlexEndpoints(forceRefresh: Bool = false) {
        store.racePlexEndpoints(forceRefresh: forceRefresh)
    }

    func loadPlexHomeHubs(forceRefresh: Bool = false) {
        store.loadPlexHomeHubs(forceRefresh: forceRefresh)
    }

    func selectPlexSection(_ sectionKey: String?) {
        store.selectPlexSection(sectionKey: sectionKey)
    }

    func loadPlexSectionItems(sectionKey: String, limit: Int = 60, offset: Int = 0) {
        store.loadPlexSectionItems(sectionKey: sectionKey, limit: Int32(limit), offset: Int32(offset))
    }

    func loadPlexChildren(ratingKey: String) {
        store.loadPlexChildren(ratingKey: ratingKey)
    }

    func openPlexItemDetail(_ item: PlexMediaItem) {
        store.openPlexItemDetail(item: item)
    }

    func dismissPlexDetail() {
        store.dismissPlexDetail()
    }

    func searchPlex(_ query: String) {
        store.searchPlex(query: query)
    }

    /// Remembers the version that starts with `partId` for this session. False when the title may not be opened.
    func selectPlexVersion(item: PlexMediaItem, partId: Int64) -> Bool {
        store.plexController.selectPlaybackPart(item: item, partId: partId)
    }

    func selectedPlexPartId(ratingKey: String) -> Int64? {
        store.plexController.selectedPartIdFor(ratingKey: ratingKey)?.int64Value
    }

    @discardableResult
    func persistSelectedPartStreams(
        partId: Int64,
        audioStreamId: Int64? = nil,
        subtitleStreamId: Int64? = nil,
        allParts: Bool = false
    ) async -> Bool {
        do {
            let res = try await container.persistSelectedPartStreams(
                partId: partId,
                audioStreamId: audioStreamId.map { KotlinLong(value: $0) },
                subtitleStreamId: subtitleStreamId.map { KotlinLong(value: $0) },
                allParts: allParts
            )
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func openPlexPlayback(
        item: PlexMediaItem,
        nextEpisode: PlexMediaItem? = nil,
        episodeQueue: [PlexMediaItem] = [],
        startOver: Bool = false,
        modeOverride: PlexPlaybackMode? = nil,
        overrideStartPositionMs: Int64 = PlaybackConstants.shared.TIME_UNSET,
        selectedAudioStreamId: Int64? = nil,
        selectedSubtitleStreamId: Int64? = nil,
        automaticSubtitles: Bool = false
    ) {
        store.openPlexPlayback(
            item: item,
            nextEpisode: nextEpisode,
            episodeQueue: episodeQueue,
            startOver: startOver,
            modeOverride: modeOverride,
            overrideStartPositionMs: overrideStartPositionMs,
            selectedAudioStreamId: selectedAudioStreamId.map { KotlinLong(value: $0) },
            selectedSubtitleStreamId: selectedSubtitleStreamId.map { KotlinLong(value: $0) },
            automaticSubtitles: automaticSubtitles
        )
    }

    func upsertPlexSmartRule(_ rule: PlexDownloadRuleEntity) async {
        try? await store.upsertPlexSmartRule(rule: rule)
    }

    func deletePlexSmartRule(serverMachineId: String, seriesRatingKey: String) async {
        try? await store.deletePlexSmartRule(
            profileId: uiState.activeProfile.id,
            serverMachineId: serverMachineId,
            seriesRatingKey: seriesRatingKey
        )
    }

    // MARK: - Volume, Provider Health, Channel Grouping, Saved Searches, Plex, Dispatcharr & Settings

    func setPrimarySlotVolume(_ volume: Float) {
        playbackEngine.setSlotVolume(volume, slotId: 0)
    }

    func checkProvider(sourceId: String) {
        container.checkProvider(sourceId: sourceId)
    }

    func clearProviderHealth() {
        container.clearProviderHealth()
    }

    func refreshGuideHealth() {
        store.refreshGuideHealth()
    }

    func applyChannelGroupingChoice(_ choice: AppleChannelGroupingChoice) {
        switch choice {
        case let .merge(primaryId, peerId):
            mergeChannelIntoGroup(primaryId: primaryId, peerId: peerId)
        case let .split(primaryId, peerId):
            splitChannelFromGroup(primaryId: primaryId, peerId: peerId)
        }
    }

    func mergeChannelIntoGroup(primaryId: String, peerId: String) {
        let profileId = uiState.channelGroupingProfileId ?? uiState.activeProfile.id
        guard !profileId.isEmpty else { return }
        container.editChannelGrouping(
            profileId: profileId,
            edit: AppleModelBuilders.shared.makeChannelGroupingMerge(primaryId: primaryId, peerId: peerId)
        )
    }

    func splitChannelFromGroup(primaryId: String, peerId: String) {
        let profileId = uiState.channelGroupingProfileId ?? uiState.activeProfile.id
        guard !profileId.isEmpty else { return }
        container.editChannelGrouping(
            profileId: profileId,
            edit: AppleModelBuilders.shared.makeChannelGroupingSplit(primaryId: primaryId, peerId: peerId)
        )
    }

    func resetChannelGrouping(channelId: String) {
        let profileId = uiState.channelGroupingProfileId ?? uiState.activeProfile.id
        guard !profileId.isEmpty else { return }
        container.editChannelGrouping(
            profileId: profileId,
            edit: AppleModelBuilders.shared.makeChannelGroupingReset(primaryId: channelId)
        )
    }

    func savedGuideSearches() -> [SavedGuideSearch] {
        container.savedGuideSearches.list(owner: catalogSlice.activeProfileId)
    }

    @discardableResult
    func saveGuideSearch(
        name: String,
        query: String,
        category: String = "",
        time: GuideSearchTime = .any,
        excludeRecorded: Bool = false
    ) -> Bool {
        let search = AppleModelBuilders.shared.makeSavedGuideSearch(
            name: name,
            query: query,
            category: category,
            time: time,
            excludeRecorded: excludeRecorded
        )
        return container.savedGuideSearches.save(owner: currentState.activeProfile.id, search: search)
    }

    @discardableResult
    func removeGuideSearch(_ search: SavedGuideSearch) -> Bool {
        container.savedGuideSearches.remove(owner: currentState.activeProfile.id, search: search)
    }

    func runSavedGuideSearch(_ search: SavedGuideSearch, limit: Int = 150) async -> [EpgSearchResult] {
        do {
            return try await container.runSavedGuideSearch(
                owner: currentState.activeProfile.id,
                search: search,
                limit: Int32(max(1, limit))
            )
        } catch {
            return []
        }
    }

    func openPlexCollections(sectionKey: String) {
        let clean = sectionKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        if PlexCollectionRoute.shared.isIndex(key: clean) {
            store.selectPlexSection(sectionKey: clean)
            return
        }
        guard clean.allSatisfy(\.isNumber), (Int64(clean) ?? 0) > 0 else { return }
        let route = PlexCollectionRoute.shared.index(sectionKey: clean)
        store.selectPlexSection(sectionKey: route)
    }

    func buildActivePlexSeekPreview(positionMs: Int64) -> JellyfinTrickplayTileSpec? {
        container.buildActivePlexSeekPreview(positionMs: positionMs)
    }

    func buildActiveJellyfinTrickplayTileSpec(positionMs: Int64) -> JellyfinTrickplayTileSpec? {
        container.buildActiveJellyfinTrickplayTileSpec(positionMs: positionMs)
    }

    func setJellyfinSkipSegmentMode(_ mode: JellyfinSkipSegmentMode) {
        container.setJellyfinSkipSegmentMode(mode: mode)
    }

    func evaluateJellyfinAutoSkipAtPosition(positionMs: Int64) -> JellyfinMediaSegment? {
        container.evaluateJellyfinAutoSkipAtPosition(positionMs: positionMs)
    }

    func refreshDispatcharrDvr(silent: Bool = true) {
        container.refreshDispatcharrDvr(silent: silent)
    }

    func setVideoDecoderMode(_ mode: VideoDecoderMode) {
        container.setVideoDecoderMode(mode: mode)
    }

    func setAfrMode(_ mode: AfrMode) {
        store.setAfrMode(mode: mode)
    }

    func setAfrScope(_ scope: AfrScope) {
        store.setAfrScope(scope: scope)
    }

    func setAfrSwitchDelayMs(_ delayMs: Int) {
        store.setAfrSwitchDelayMs(delayMs: Int32(delayMs))
    }

    func setLiveBufferProfile(_ profile: LiveBufferProfile) {
        store.setLiveBufferProfile(profile: profile)
    }

    func setLiveTimeshiftSeconds(_ seconds: Int) {
        store.setLiveTimeshiftSeconds(sec: Int32(seconds))
    }

    func setAudioSyncOffsetMs(_ offsetMs: Int) {
        store.setAudioSyncOffsetMs(offsetMs: Int32(offsetMs))
    }

    func setBroadcastLoudnessMode(_ mode: BroadcastLoudnessMode) {
        store.setBroadcastLoudnessMode(mode: mode)
    }

    func setUseDeviceLocalTimezone(_ useLocal: Bool) {
        store.setUseDeviceLocalTimezone(useLocal: useLocal)
    }

    func setManualTimezoneId(_ tzId: String) {
        store.setManualTimezoneId(tzId: tzId)
    }

    func setUse24HourTime(_ use24h: Bool) {
        store.setUse24HourTime(use24h: use24h)
    }

    func setDvrPadding(preMin: Int, postMin: Int) {
        store.setDvrPadding(preMin: Int32(preMin), postMin: Int32(postMin))
    }

    @discardableResult
    func setOfflineStorageCapGb(_ gb: Int) -> Bool {
        let ok = container.setOfflineStorageCapGb(gb: Int32(max(0, gb)))
        if ok {
            offlineStorageCapGb = Int(container.offlineStorageCapGb)
        }
        return ok
    }

    func setThemeMode(_ mode: AppThemeMode) {
        store.setThemeMode(mode: mode)
    }

    func setThemeLightStartMin(_ minuteOfDay: Int) {
        store.setThemeLightStartMin(minuteOfDay: Int32(minuteOfDay))
    }

    func setThemeDarkStartMin(_ minuteOfDay: Int) {
        store.setThemeDarkStartMin(minuteOfDay: Int32(minuteOfDay))
    }

    private func syncTopShelfSports() {
        #if os(tvOS)
        let st = _latestUiState
        let spoilerSafe = st.scoreAlertsSpoilerSafe
        let restricted = ParentalGate.shared.forExternalLauncher(rules: st.effectiveParentRules).restricted
        let refreshed = st.lastScoresRefreshEpochSec
        let refreshedAt = refreshed.isFinite && refreshed > 0 && refreshed < Double(Int64.max) ? Int64(refreshed) : 0
        let games = st.enabledModules.effectiveSports && !restricted ? st.games : []
        let entries: [TopShelfSportsEntry] = games.lazy.filter { $0.isLive }.prefix(8).map { g in
            let detail: String
            if spoilerSafe {
                detail = g.isLive ? loc("common_live") : (g.isCompleted ? loc("sports_status_final") : "")
            } else {
                detail = g.statusDetail
            }
            return TopShelfSportsEntry(
                gameId: g.gameId,
                title: g.title,
                leagueLabel: g.leagueLabel,
                statusDetail: detail,
                channelId: g.primaryChannelId ?? g.feeds.first?.channelId,
                artworkUrl: nil
            )
        }
        TopShelfSportsStore.sync(
            sportsEnabled: st.enabledModules.effectiveSports,
            parentalRestricted: restricted,
            games: entries,
            now: refreshedAt
        )
        #endif
    }

    func pauseVodDownload(downloadId: String) {
        container.pauseVodDownload(downloadId: downloadId)
    }

    func resumeVodDownload(downloadId: String) {
        container.resumeVodDownload(downloadId: downloadId)
    }

    func deleteVodDownload(downloadId: String) {
        container.deleteVodDownload(downloadId: downloadId)
    }

    func playOfflineDownload(downloadId: String) {
        container.playOfflineDownload(downloadId: downloadId)
    }

    // MARK: - Opt-In TMDB Enrichment & Cast Filter

    func setTmdbReadToken(_ token: String) {
        container.setTmdbReadToken(token: token)
    }

    func enrichVodMetadata(kind: VodKind, title: String, year: String = "") {
        container.enrichVodMetadata(kind: kind, title: title, year: year)
    }

    func filterVodByPerson(_ personName: String) {
        container.filterVodByPerson(personName: personName)
    }

    func filteredIptvVodItems() -> [VodCatalogItem] {
        container.filteredIptvVodItems()
    }

    func filteredJellyfinBrowseItems() -> [JellyfinItem] {
        container.filteredJellyfinBrowseItems()
    }

    // MARK: - Self-Hosted Encrypted User Sync

    func saveUserSyncConfig(
        config: UserSyncConfig,
        passwordOrToken: String? = nil,
        passphrase: String? = nil
    ) async -> Bool {
        await userSyncBridge.saveConfig(config: config, passwordOrToken: passwordOrToken, passphrase: passphrase)
    }

    func clearUserSyncConfig() {
        userSyncBridge.clearConfig()
    }

    func testUserSyncConnectionNow() async -> Bool {
        await userSyncBridge.testConnectionNow()
    }

    func syncNowWithUserRemote() {
        userSyncBridge.syncNow()
    }

    func syncNowWithUserRemoteAsync() async -> UserSyncResult {
        await userSyncBridge.syncNowAsync()
    }

    func confirmPendingParentalRelaxationSync(authPin: String, reviewId: Int64) async -> UserSyncResult {
        await userSyncBridge.confirmPendingParentalRelaxationSync(authPin: authPin, reviewId: reviewId)
    }

    func dismissPendingParentalRelaxationSync(reviewId: Int64) {
        userSyncBridge.dismissPendingParentalRelaxationSync(reviewId: reviewId)
    }

    private func startObservers() {
        // Keep the flows alive, but release this model between emissions so deinit can cancel the tasks.
        stateTask = Task { @MainActor [weak self] in
            guard let flow = self?.container.uiState else { return }
            for await state in flow {
                guard !Task.isCancelled, let self else { break }
                let previousState = self._latestUiState
                let changes = AppleScreenChanges(previous: previousState, current: state)
                if changes.sideGuide { self.cachedSideGuide = nil }
                self._latestUiState = state
                self.uiState = state
                if changes.profilePicker { self.profilePickerRevision &+= 1 }
                if changes.multiView { self.multiViewRevision &+= 1 }
                if changes.onboarding { self.onboardingRevision &+= 1 }
                if changes.sports { self.sportsRevision &+= 1 }
                if changes.homePlex { self.homePlexRevision &+= 1 }
                if changes.recordings ||
                    previousState.pendingDispatcharrBookings != state.pendingDispatcharrBookings ||
                    previousState.autoDvrRuleExplanations != state.autoDvrRuleExplanations {
                    self.recordingRevision &+= 1
                }
                if changes.sourceSettings ||
                    previousState.guideHealth != state.guideHealth ||
                    previousState.guideHealthBySource != state.guideHealthBySource {
                    self.sourceSettingsRevision &+= 1
                }
                if state.appLanguageTag != self.appLanguageTag {
                    self.appLanguageTag = state.appLanguageTag
                }
                let nextShell = AppleShellSlice(state: state)
                if nextShell != self.shellSlice { self.shellSlice = nextShell }
                let previousCatalog = self.catalogSlice
                let nextCatalog = changes.catalogProjection ? AppleCatalogSlice(state: state) : previousCatalog
                if changes.catalogProjection && nextCatalog != previousCatalog { self.catalogSlice = nextCatalog }
                let nextEpg = AppleEpgSlice(state: state)
                if nextEpg != self.epgSlice { self.epgSlice = nextEpg }
                let nextPlayer = ApplePlayerSlice(state: state)
                if nextPlayer.captionStyle != self.playerSlice.captionStyle { self.playbackEngine.setCaptionStyle(nextPlayer.captionStyle) }
                if previousState.singlePlayer.isSinglePlayerOpen && !state.singlePlayer.isSinglePlayerOpen {
                    self.localMediaPlatform.bookmarkManager.releaseAllPlaybackLeases()
                }
                if nextPlayer != self.playerSlice { self.playerSlice = nextPlayer }
                if changes.syncProjection {
                    let nextSync = AppleSyncSlice(state: state)
                    if nextSync != self.syncSlice { self.syncSlice = nextSync }
                }
                if changes.plexProjection {
                    let nextPlex = ApplePlexSlice(state: state)
                    if nextPlex.vodDownloads != self.plexSlice.vodDownloads {
                        self.downloadsByItem = Dictionary(grouping: nextPlex.vodDownloads, by: \.itemId)
                    }
                    if nextPlex != self.plexSlice { self.plexSlice = nextPlex }
                }
                if changes.jellyfinProjection {
                    let nextJellyfin = AppleJellyfinSlice(state: state)
                    if nextJellyfin != self.jellyfinSlice { self.jellyfinSlice = nextJellyfin }
                }
                if changes.settingsProjection {
                    let nextSettings = AppleSettingsSlice(state: state)
                    if nextSettings != self.settingsSlice { self.settingsSlice = nextSettings }
                }
                if changes.localMediaProjection {
                    let nextLocalMedia = AppleLocalMediaSlice(state: state)
                    if nextLocalMedia != self.localMediaSlice { self.localMediaSlice = nextLocalMedia }
                }
                let syncedOfflineCapGb = Int(state.offlineMaxStorageGb)
                if self.offlineStorageCapGb != syncedOfflineCapGb {
                    self.offlineStorageCapGb = syncedOfflineCapGb
                }
                if self.pendingVodDeepLink != nil {
                    _ = self.tryFulfillPendingVodDeepLink(with: state)
                }
                #if os(tvOS)
                if state.hasLoadedCatalog && !UserDefaults.standard.bool(forKey: Self.catalogInitializedKey) {
                    UserDefaults.standard.set(true, forKey: Self.catalogInitializedKey)
                }
                #endif
                if !ParentalGate.shared.allowsExternalHandoff(rules: state.effectiveParentRules) {
                    self.playbackEngine.revokeExternalPlayback()
                }
                let profileChanged = state.activeProfile.id != self.lastCompanionProfileId
                if profileChanged {
                    // Never carry one profile's companion recordings into another profile.
                    self.lastCompanionProfileId = state.activeProfile.id
                    self.guideWindowStartSec = nil
                }
                if profileChanged ||
                    (state.effectiveParentRules.restricted && state.effectiveParentRules.lockReplays) ||
                    !state.enabledModules.effectiveDvr {
                    self.companionClient.revokeLoopbackStreams()
                }
                if profileChanged {
                    self.refreshCompanionStatus()
                }
                if state.appLanguageTag != self.lastAppliedLanguageTag {
                    self.lastAppliedLanguageTag = state.appLanguageTag
                    self.stringsBridge.setLanguageTag(state.appLanguageTag)
                }
                let jf = state.jellyfin
                let jfSignature = "\(state.activeProfile.id)|\(state.enabledModules.jellyfin)|\(jf.isConfigured)|\(jf.serverUrl)|\(jf.userId)|\(jf.sessionRevision)"
                if self.lastJellyfinArtworkSignature != jfSignature {
                    self.lastJellyfinArtworkSignature = jfSignature
                    ApplePlexArtworkAuthStore.shared.invalidatePrivateImages()
                }
                let plexState = state.plex
                let plexAuthSig = "\(state.enabledModules.plex)|\(plexState.isConfigured)|\(plexState.homeSessionLocked)|\(plexState.activeBaseUrl)|\(plexState.activeHomeUserUuid)|\(plexState.sessionRevision)"
                if plexAuthSig != self.lastPlexArtworkAuthSignature {
                    self.lastPlexArtworkAuthSignature = plexAuthSig
                    if state.enabledModules.plex &&
                        plexState.isConfigured &&
                        !plexState.homeSessionLocked &&
                        !plexState.activeBaseUrl.isEmpty {
                        let targetUuid = plexState.activeHomeUserUuid.isEmpty ? nil : plexState.activeHomeUserUuid
                        let tok = self.store.plexSecretStore.getPlexConfig().effectiveTokenForUser(
                            userUuid: targetUuid,
                            strict: true
                        )
                        ApplePlexArtworkAuthStore.shared.update(baseUrl: plexState.activeBaseUrl, token: tok)
                    } else {
                        ApplePlexArtworkAuthStore.shared.clearAndPurgeCache()
                    }
                }
                #if os(tvOS)
                // P36: Top Shelf extension only exists on tvOS; skip snapshot building on iOS/iPadOS.
                if changes.catalogProjection {
                    let shelfChanged = previousCatalog.catalogRevision != nextCatalog.catalogRevision ||
                        previousCatalog.favoriteOrderIds != nextCatalog.favoriteOrderIds ||
                        previousCatalog.hiddenUnhealthy != nextCatalog.hiddenUnhealthy ||
                        previousCatalog.activeProfileId != nextCatalog.activeProfileId ||
                        previousCatalog.enabledModules != nextCatalog.enabledModules ||
                        previousCatalog.effectiveParentRules != nextCatalog.effectiveParentRules
                    if shelfChanged { self.lastShelfChannels = nil }
                }
                self.scheduleTopShelfSnapshotUpdate(from: state)
                if !self.didPublishShelfSports || changes.shelfSports {
                    self.didPublishShelfSports = true
                    self.syncTopShelfSports()
                }
                #endif
            }
        }
        toastTask = Task { @MainActor [weak self] in
            guard let flow = self?.container.toastState else { return }
            for await toast in flow {
                guard !Task.isCancelled, let self else { break }
                self.toastState = toast
                self.toastDismissWork?.cancel()
                if toast != nil {
                    self.toastDismissWork = Task { @MainActor [weak self] in
                        try? await Task.sleep(nanoseconds: 4_500_000_000)
                        guard !Task.isCancelled else { return }
                        self?.store.dismissToast()
                    }
                }
            }
        }
        syncStatusTask = Task { @MainActor [weak self] in
            guard let flow = self?.container.syncStatusText else { return }
            for await status in flow {
                guard !Task.isCancelled, let self else { break }
                self.syncStatusText = status
            }
        }
        subtitleCuesTask = Task { @MainActor [weak self] in
            guard let flow = self?.container.store.subtitleCues else { return }
            for await cues in flow {
                guard !Task.isCancelled, let self else { break }
                self.subtitleCues = cues
            }
        }
        upNextTask = Task { @MainActor [weak self] in
            guard let flow = self?.container.upNextCountdownSec else { return }
            for await _ in flow {
                guard !Task.isCancelled, let self else { break }
                self.upNextCountdownSec = Int(self.container.currentUpNextCountdownSec)
            }
        }
        providerHealthTask = Task { @MainActor [weak self] in
            guard let flow = self?.container.providerHealth else { return }
            for await healthMap in flow {
                guard !Task.isCancelled, let self else { break }
                self.providerHealthBySource = healthMap
            }
        }
        playbackDiagnosticsTask = Task { @MainActor [weak self] in
            guard let flow = self?.container.playbackDiagnosticsState else { return }
            for await diagState in flow {
                guard !Task.isCancelled, let self else { break }
                let next = ApplePlaybackDiagnosticsSlice(state: diagState)
                if next != self.playbackDiagnosticsSlice {
                    self.playbackDiagnosticsSlice = next
                }
            }
        }
    }

    private func scheduleTopShelfSnapshotUpdate(from state: MainUiState) {
        let restricted = ParentalGate.shared.forExternalLauncher(rules: state.effectiveParentRules).restricted
        let mods = state.enabledModules
        // Redact immediately, but never replace a populated shelf with a transient empty catalog.
        guard restricted || (!state.isProfileSelectionRequired && (!mods.iptvLive || state.hasLoadedCatalog)) else { return }

        // A-PERF-2 & A-BUG-4: Resolve Top Shelf channels in one bounded Kotlin pass (zero 40k bridging,
        // zero wasted EPG bridge, zero epgRevision snapshot churn).
        let shelfChannels: AppleTopShelfChannels = (!restricted && mods.iptvLive)
            ? lastShelfChannels ?? container.shelfChannels(state: state, limit: 8)
            : AppleTopShelfChannels(channels: [], hasFavorites: false)
        lastShelfChannels = restricted || !mods.iptvLive ? nil : shelfChannels

        let plexMachineId = state.plex.serverMachineId.trimmingCharacters(in: .whitespacesAndNewlines)
        let supportedUnified: [(itemKey: String, item: UnifiedContinueWatchingItem)] = restricted ? [] : Array(
            state.unifiedContinueWatching.lazy.compactMap { cw -> (String, UnifiedContinueWatchingItem)? in
                let routeKey: String
                if cw.source == .plex, let pItem = cw.plexItem, !pItem.ratingKey.isEmpty {
                    routeKey = plexMachineId.isEmpty
                        ? "plex:\(pItem.ratingKey)"
                        : "plex:\(plexMachineId):\(pItem.ratingKey)"
                } else {
                    routeKey = cw.key
                }
                guard TopShelfDeepLink.deepLinkUrl(forItemKey: routeKey) != nil else { return nil }
                return (routeKey, cw)
            }.prefix(6)
        )

        var favEntries: [TopShelfChannelEntry] = []
        var resumeEntries: [TopShelfResumeEntry] = []
        if !restricted {
            if mods.iptvLive {
                favEntries = shelfChannels.channels.map { ch in
                    let safeLogo = TopShelfImageUrlValidator.validatedHttpImageUrl(ch.logoUrl)?.absoluteString
                    return TopShelfChannelEntry(
                        channelId: ch.channelId,
                        title: ch.title,
                        programTitle: "",
                        badge: ChannelDirectoryPolicy.shared.formatChannelHint(heightPx: ch.heightPx, title: ch.title, tvgName: ch.tvgName),
                        logoUrl: safeLogo
                    )
                }
            }
            resumeEntries = supportedUnified.map { pair in
                let cw = pair.item
                let fraction = cw.durationMs > 0
                    ? min(1.0, max(0.0, Double(cw.positionMs) / Double(cw.durationMs)))
                    : Double(cw.completionPercent) / 100.0
                let safeArt = TopShelfImageUrlValidator.validatedHttpImageUrl(cw.posterUrl)?.absoluteString ?? ""
                return TopShelfResumeEntry(
                    itemKey: pair.itemKey,
                    title: cw.title,
                    progressFraction: fraction,
                    artworkUrl: safeArt
                )
            }
        }

        let content = TopShelfSnapshot(
            parentalRestricted: restricted,
            favoriteChannels: favEntries,
            continueWatching: resumeEntries,
            updatedAtEpochSec: 0,
            hasFavorites: shelfChannels.hasFavorites,
            sportsEnabled: !restricted && mods.effectiveSports
        )
        guard lastTopShelfKey != content else { return }
        lastTopShelfKey = content
        topShelfPersistWork?.cancel()
        topShelfPersistWork = Task { @MainActor in
            if !restricted { try? await Task.sleep(nanoseconds: 350_000_000) }
            guard !Task.isCancelled else { return }
            var snapshot = content
            snapshot.updatedAtEpochSec = Int64(Date().timeIntervalSince1970)
            if let defaults = UserDefaults(suiteName: Self.appGroupId),
               let data = try? JSONEncoder().encode(snapshot) {
                defaults.set(data, forKey: Self.topShelfDefaultsKey)
                #if os(tvOS)
                TVTopShelfContentProvider.topShelfContentDidChange()
                #endif
            }
        }
    }
}
