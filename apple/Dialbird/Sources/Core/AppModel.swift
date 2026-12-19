import Foundation
import Network
import SwiftUI
import Observation
import CoreImage
import UIKit
import DialbirdCore
#if os(tvOS)
import TVServices
#endif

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
}

/// Swift-friendly channel-grouping choice avoiding direct SKIE nested-protocol type spellings in UI code.
enum AppleChannelGroupingChoice: Equatable, Sendable {
    case merge(primaryId: String, peerId: String)
    case split(primaryId: String, peerId: String)
}

@MainActor
@Observable
final class AppModel {
    static let appGroupId = "group.com.dialbird.app"
    static let topShelfDefaultsKey = "dialbird_top_shelf_snapshot_v1"

    let keychain: AppleKeychainStore
    let stringsBridge: AppleStringsBridge
    let companionClient: LanDvrCompanionClient
    let playbackEngine: ApplePlaybackEngine
    let vodDownloadManager: AppleVodDownloadManager
    let userSyncBridge: AppleUserSyncBridge
    let container: DialbirdAppleContainer
    private var dvrBridge: AppleDvrBridge?

    private(set) var uiState: MainUiState
    private(set) var toastState: ToastState?
    private(set) var syncStatusText: String
    private(set) var subtitleCues: [TextCue] = []
    private(set) var providerHealthBySource: [String: ProviderHealth] = [:]
    private(set) var offlineStorageCapGb: Int = 0
    var companionStatus: CompanionStatusResponse?
    private(set) var companionPairingRevision: Int = 0
    /// Raw `/api/dvr/recordings` reply. Never render this directly: use `companionRecordings`.
    private var companionRecordingsRaw: [CompanionRecordingItem] = []
    private var lastCompanionProfileId: String?
    private var isAppBackgrounded: Bool = false
    private let networkPathMonitor = NWPathMonitor()
    private let networkMonitorQueue = DispatchQueue(label: "com.dialbird.net.monitor")
    private var lastNetworkPathSignature: String?
    @ObservationIgnored nonisolated(unsafe) private var pendingNetworkChangeWork: DispatchWorkItem?

    var isMpvActiveOnPrimarySlot: Bool {
        playbackEngine.isMpvBackendActive(slotId: 0)
    }

    var isPictureInPictureActive: Bool {
        playbackEngine.isPictureInPictureActive(slotId: 0)
    }

    var canUseSavedGuideSearches: Bool {
        container.savedGuideSearches.allowed(owner: uiState.activeProfile.id)
    }

    var isCompanionPaired: Bool {
        _ = companionPairingRevision
        return companionClient.currentServer != nil
    }

    /// LAN DVR Companion recordings the active profile may see: gated through the same
    /// parental/profile policy as local recordings (`DialbirdStore.canAccessRecording`, which fails
    /// closed for unknown channels while restricted), and hidden entirely while replays are locked.
    var companionRecordings: [CompanionRecordingItem] {
        guard !isCompanionReplayLocked else { return [] }
        return companionRecordingsRaw.filter { canAccessCompanionRecording($0) }
    }

    var isCompanionReplayLocked: Bool {
        let rules = uiState.effectiveParentRules
        return rules.restricted && rules.lockReplays
    }

    func canAccessCompanionRecording(_ item: CompanionRecordingItem) -> Bool {
        guard !isCompanionReplayLocked else { return false }
        return store.canAccessRecording(item: Self.gateRecording(from: item))
    }

    private static func gateRecording(from item: CompanionRecordingItem) -> Recording {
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
            adMarkersJson: nil,
            failoverCount: 0,
            originDevice: nil,
            smbTargetId: nil
        )
    }

    private static let sharedQrCIContext = CIContext(options: [.useSoftwareRenderer: false])

    @ObservationIgnored nonisolated(unsafe) private var stateTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var toastTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var syncStatusTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var subtitleCuesTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var providerHealthTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var companionRefreshTask: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var toastDismissWork: Task<Void, Never>?
    @ObservationIgnored nonisolated(unsafe) private var topShelfPersistWork: Task<Void, Never>?
    private var lastAppliedLanguageTag: String?
    private var lastPlexArtworkAuthSignature: String?
    private var lastTopShelfKey: String = ""

    var store: DialbirdStore { container.store }

    init() {
        AppleCryptoBridge.shared.register()
        ApplePinnedHttpBridge.shared.register(provider: ApplePinnedHttpProvider.shared)
        AppleSmbClient.shared.register()

        let keychainStore = AppleKeychainStore()
        self.keychain = keychainStore
        let strings = AppleStringsBridge()
        self.stringsBridge = strings
        let companion = LanDvrCompanionClient(keychain: keychainStore)
        self.companionClient = companion
        let engine = ApplePlaybackEngine()
        self.playbackEngine = engine
        let downloadManager = AppleVodDownloadManager()
        self.vodDownloadManager = downloadManager
        let syncBridge = AppleUserSyncBridge()
        self.userSyncBridge = syncBridge

        let appVersion = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "3.6.1"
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
                URLCache.shared.removeAllCachedResponses()
            },
            onClearPlexArtworkCache: {
                ApplePlexArtworkAuthStore.shared.clearAndPurgeCache()
            },
            onLocalPlaybackActive: { active in
                let on = active.boolValue
                DispatchQueue.main.async {
                    UIApplication.shared.isIdleTimerDisabled = on
                }
            },
            platformDownloadsDir: downloadManager.downloadsDirPath(),
            vodDownloadPlatformHost: downloadManager,
            reminderDelegate: AppleReminderBridge.shared
        )
        weakContainerRef = builtContainer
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
        self.uiState = builtContainer.uiState.value
        self.toastState = builtContainer.toastState.value
        self.syncStatusText = builtContainer.syncStatusText.value
        self.providerHealthBySource = builtContainer.providerHealth.value
        self.offlineStorageCapGb = Int(builtContainer.offlineStorageCapGb)
        self.lastCompanionProfileId = builtContainer.uiState.value.activeProfile.id
        let initialTag = builtContainer.uiState.value.appLanguageTag
        self.lastAppliedLanguageTag = initialTag
        strings.setLanguageTag(initialTag)
        engine.onSlot0PipEnded = { [weak self] in
            Task { @MainActor [weak self] in
                guard let self, self.isAppBackgrounded else { return }
                self.container.onPictureInPictureStoppedWhileBackgrounded()
            }
        }
        companion.setOnPairingChanged { [weak self] in
            Task { @MainActor [weak self] in
                self?.companionPairingRevision &+= 1
            }
        }

        startObservers()
        startNetworkMonitor()
    }

    private func startNetworkMonitor() {
        networkPathMonitor.pathUpdateHandler = { [weak self] path in
            guard let self else { return }
            let iface: String
            if path.usesInterfaceType(.wifi) { iface = "wifi" }
            else if path.usesInterfaceType(.wiredEthernet) { iface = "eth" }
            else if path.usesInterfaceType(.cellular) { iface = "cell" }
            else { iface = "other" }
            let signature = "\(path.status)|\(iface)|\(path.isExpensive)|\(path.isConstrained)"
            Task { @MainActor [weak self] in
                guard let self else { return }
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
        networkPathMonitor.start(queue: networkMonitorQueue)
    }

    deinit {
        networkPathMonitor.cancel()
        pendingNetworkChangeWork?.cancel()
        DispatchQueue.main.async {
            UIApplication.shared.isIdleTimerDisabled = false
        }
        stateTask?.cancel()
        toastTask?.cancel()
        syncStatusTask?.cancel()
        subtitleCuesTask?.cancel()
        providerHealthTask?.cancel()
        companionRefreshTask?.cancel()
        toastDismissWork?.cancel()
        topShelfPersistWork?.cancel()
    }

    var activeLocale: Locale {
        let clean = uiState.appLanguageTag.trimmingCharacters(in: .whitespacesAndNewlines)
        return clean.isEmpty ? .autoupdatingCurrent : Locale(identifier: clean)
    }

    var activeLayoutDirection: LayoutDirection {
        let clean = uiState.appLanguageTag.trimmingCharacters(in: .whitespacesAndNewlines)
        let langCode = clean.split(whereSeparator: { $0 == "-" || $0 == "_" }).first.map(String.init)
            ?? Locale.autoupdatingCurrent.languageCode
            ?? "en"
        return Locale.characterDirection(forLanguage: langCode) == .rightToLeft ? .rightToLeft : .leftToRight
    }

    func loc(_ key: String, fallback: String? = nil, _ args: Any...) -> String {
        _ = uiState.appLanguageTag
        return stringsBridge.string(forKey: key, fallback: fallback, args: args)
    }

    func pluralLoc(_ key: String, count: Int, _ args: Any...) -> String {
        _ = uiState.appLanguageTag
        return stringsBridge.pluralString(forKey: key, count: count, args: args)
    }

    func handleScenePhase(_ phase: ScenePhase) {
        switch phase {
        case .active:
            isAppBackgrounded = false
            container.onForeground()
            refreshCompanionStatus()
        case .background:
            isAppBackgrounded = true
            let keepLiveAudio = uiState.bgAudioEnabled && uiState.singlePlayer.isSinglePlayerOpen && uiState.singlePlayer.isLiveStream && !uiState.singlePlayer.isPaused
            let keepPipAlive = playbackEngine.isPictureInPictureActive(slotId: 0)
            if !keepLiveAudio && !keepPipAlive {
                UIApplication.shared.isIdleTimerDisabled = false
            }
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
            if !targetId.isEmpty { store.handleDeepLinkChannel(channelId: targetId) }
        case "replay":
            if !targetId.isEmpty { store.handleDeepLinkReplay(replayId: targetId) }
        case "recording":
            if !targetId.isEmpty { store.handleDeepLinkRecording(recordingId: targetId) }
        case "catchup":
            if let ch = query["channelId"], let startSec = query["startSec"].flatMap(Int64.init) {
                store.handleDeepLinkCatchup(channelId: ch, startEpochSec: startSec)
            }
        case "plex":
            let segments = url.pathComponents.filter { $0 != "/" }
            let machineId = query["serverMachineId"] ?? (segments.count >= 2 ? segments[0] : uiState.plex.serverMachineId)
            let ratingKey = query["ratingKey"] ?? (segments.count >= 2 ? segments[1] : targetId)
            if !ratingKey.isEmpty {
                store.openPlexDeepLink(serverMachineId: machineId, ratingKey: ratingKey)
            }
        case "home":
            store.selectSection(section: .home)
        default:
            break
        }
    }

    func refreshCompanionStatus() {
        companionRefreshTask?.cancel()
        companionRefreshTask = nil
        guard companionClient.currentServer != nil else {
            companionStatus = nil
            companionRecordingsRaw = []
            return
        }
        let requestedProfileId = uiState.activeProfile.id
        companionRefreshTask = Task { @MainActor [weak self] in
            guard let self else { return }
            let status = try? await self.companionClient.fetchStatus()
            guard !Task.isCancelled else { return }
            self.companionStatus = status
            let recs = try? await self.companionClient.fetchRecordings()
            guard !Task.isCancelled else { return }
            if let recs, self.uiState.activeProfile.id == requestedProfileId {
                self.companionRecordingsRaw = recs
                // H11: Reconcile local Apple-scheduled rows in Room against the authoritative Companion list.
                let mapped: [Recording] = recs.map { r in
                    Recording(
                        id: r.id,
                        channelId: r.channelId,
                        sourceId: r.sourceId,
                        channelTitle: r.channelTitle,
                        groupKey: r.groupKey ?? "",
                        feedKey: r.feedKey ?? "",
                        title: r.title,
                        startMs: r.startMs,
                        endMs: r.endMs,
                        status: r.status,
                        detail: r.detail,
                        safDocumentUri: nil,
                        prePaddingMinutes: Int32(r.prePaddingMinutes ?? 0),
                        postPaddingMinutes: Int32(r.postPaddingMinutes ?? 0),
                        detailCode: r.detailCode,
                        smbRelativePath: r.smbRelativePath,
                        adMarkersJson: r.adMarkersJson,
                        failoverCount: Int32(r.failoverCount ?? 0),
                        originDevice: nil,
                        smbTargetId: nil
                    )
                }
                try? await self.container.reconcileCompanionRecordings(items: mapped)
            }
        }
    }

    func copyRedactedDiagnosticsToClipboard() {
        #if !os(tvOS)
        let text = store.buildRedactedPlaybackDetailsText()
        guard !text.isEmpty else { return }
        UIPasteboard.general.string = text
        store.showToast(msg: stringsBridge.string(forKey: "player_details_copied"), action: nil)
        #endif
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

    func activeSkipSegment(positionMs: Int64) -> JellyfinMediaSegment? {
        container.activeSkipSegment(positionMs: positionMs)
    }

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

    func enqueuePlexDownload(item: PlexMediaItem, mode: PlexDownloadMode = .original) {
        vodDownloadManager.enqueuePlexDownload(container: container, item: item, mode: mode)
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

    func updatePlexSmbCredentials(
        allowSmbDirectPath: Bool,
        smbHostOverride: String = "",
        smbUsername: String = "",
        smbPassword: String = "",
        keepExistingPassword: Bool = true,
        smbDomain: String = "",
        smbAllowUnencryptedSmb2Fallback: Bool = false
    ) {
        store.updatePlexSmbCredentials(
            allowSmbDirectPath: allowSmbDirectPath,
            smbHostOverride: smbHostOverride,
            smbUsername: smbUsername,
            smbPassword: smbPassword,
            keepExistingPassword: keepExistingPassword,
            smbDomain: smbDomain,
            smbAllowUnencryptedSmb2Fallback: smbAllowUnencryptedSmb2Fallback
        )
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

    @discardableResult
    func persistSelectedPartStreams(
        partId: Int64,
        audioStreamId: Int64? = nil,
        subtitleStreamId: Int64? = nil,
        allParts: Bool = true
    ) async -> Bool {
        do {
            let res = try await store.plexController.persistSelectedPartStreams(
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

    func flushPlexOfflineOutbox() async -> Int {
        await vodDownloadManager.flushPlexOfflineOutboxAndPrune(container: container)
    }

    func makeQrCodeImage(for urlString: String, dimension: CGFloat = 180) -> UIImage? {
        guard !urlString.isEmpty,
              let filter = CIFilter(name: "CIQRCodeGenerator") else {
            return nil
        }
        filter.setValue(Data(urlString.utf8), forKey: "inputMessage")
        filter.setValue("M", forKey: "inputCorrectionLevel")
        guard let output = filter.outputImage else { return nil }
        let scaleX = max(1.0, dimension / max(1.0, output.extent.width))
        let scaleY = max(1.0, dimension / max(1.0, output.extent.height))
        let scaled = output.transformed(by: CGAffineTransform(scaleX: scaleX, y: scaleY))
        guard let cgImg = Self.sharedQrCIContext.createCGImage(scaled, from: scaled.extent) else { return nil }
        return UIImage(cgImage: cgImg)
    }

    // MARK: - 3.5.4 Parity Helpers (Volume, Provider Health, Channel Grouping, Saved Searches, Plex, Dispatcharr, Multi-View, Settings)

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

    func channelGroupingChoice(primary: ChannelEntity, peer: ChannelEntity) -> AppleChannelGroupingChoice? {
        let grouping = uiState.channelGrouping
        let eligible = ChannelGrouping.Companion.shared.eligibleSources(sources: uiState.sources)
        guard grouping.choice(primary: primary, peer: peer, sources: eligible) != nil else {
            return nil
        }
        if !primary.canonicalKey.isEmpty && primary.canonicalKey == peer.canonicalKey {
            return .split(primaryId: primary.channelId, peerId: peer.channelId)
        }
        return .merge(primaryId: primary.channelId, peerId: peer.channelId)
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
        container.savedGuideSearches.list(owner: uiState.activeProfile.id)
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
        return container.savedGuideSearches.save(owner: uiState.activeProfile.id, search: search)
    }

    @discardableResult
    func removeGuideSearch(_ search: SavedGuideSearch) -> Bool {
        container.savedGuideSearches.remove(owner: uiState.activeProfile.id, search: search)
    }

    func runSavedGuideSearch(_ search: SavedGuideSearch, limit: Int = 150) async -> [EpgSearchResult] {
        do {
            return try await container.runSavedGuideSearch(
                owner: uiState.activeProfile.id,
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

    func openPlexCollectionMembers(originSectionKey: String, ratingKey: String) {
        let cleanRating = ratingKey.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !cleanRating.isEmpty else { return }
        let cleanOrigin = originSectionKey.trimmingCharacters(in: .whitespacesAndNewlines)
        let originRoute: String?
        if PlexCollectionRoute.shared.isIndex(key: cleanOrigin) {
            originRoute = cleanOrigin
        } else if !cleanOrigin.isEmpty && cleanOrigin.allSatisfy(\.isNumber) && (Int64(cleanOrigin) ?? 0) > 0 {
            originRoute = PlexCollectionRoute.shared.index(sectionKey: cleanOrigin)
        } else {
            originRoute = nil
        }
        if let route = PlexCollectionRoute.shared.members(origin: originRoute, ratingKey: cleanRating) {
            store.selectPlexSection(sectionKey: route)
        }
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

    func nextDispatcharrRefreshDelaySeconds(nowSec: Int64 = Int64(Date().timeIntervalSince1970)) -> Int64? {
        AppleDispatcharrRefreshSchedule.nextRefreshSeconds(
            recordings: uiState.dispatcharrRecordings,
            nowSec: nowSec
        )
    }

    func availableMultiViewLayoutPresets() -> [MultiViewLayoutPreset] {
        store.availableMultiViewLayoutPresets(budget: uiState.multiViewBudget)
    }

    func setMultiViewLayoutPreset(_ preset: MultiViewLayoutPreset) {
        container.setMultiViewLayoutPreset(preset: preset)
    }

    func focusMultiViewTile(_ index: Int) {
        store.focusMultiViewTile(tileIndex: Int32(index))
    }

    func focusAndZoomMultiViewTile(_ index: Int, toggleZoom: Bool = true) {
        store.focusAndZoomTileZeroRebuffer(tileIndex: Int32(index), toggleZoom: toggleZoom)
    }

    func swapMultiViewFocus(_ targetIndex: Int) {
        store.swapFocusBetweenTilesZeroRebuffer(targetTileIndex: Int32(targetIndex))
    }

    func clearMultiViewZoom() {
        store.clearTileZoomZeroRebuffer()
    }

    func setVideoDecoderMode(_ mode: VideoDecoderMode) {
        container.setVideoDecoderMode(mode: mode)
    }

    func setChannelDecoderOverride(channelId: String, mode: VideoDecoderMode?) {
        container.setChannelDecoderOverride(channelId: channelId, mode: mode)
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

    func syncTopShelfSports(games: [GameEventItem]) {
        let spoilerSafe = uiState.scoreAlertsSpoilerSafe
        let restricted = ParentalGate.shared.forExternalLauncher(rules: uiState.effectiveParentRules).restricted
        let entries: [TopShelfSportsEntry] = games.prefix(8).map { g in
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
            sportsEnabled: uiState.enabledModules.effectiveSports,
            parentalRestricted: restricted,
            games: entries
        )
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

    func enrichVodMetadataNow(kind: VodKind, title: String, year: String = "") async -> VodMetadataCacheEntity? {
        try? await container.enrichVodMetadataNow(kind: kind, title: title, year: year)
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

    func testUserSyncConnection() {
        userSyncBridge.testConnection()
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

    private func startObservers() {
        stateTask = Task { @MainActor [weak self] in
            guard let self else { return }
            for await state in self.container.uiState {
                self.uiState = state
                let profileChanged = state.activeProfile.id != self.lastCompanionProfileId
                if profileChanged {
                    // Never carry one profile's companion recordings into another profile.
                    self.lastCompanionProfileId = state.activeProfile.id
                    self.companionRecordingsRaw = []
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
                self.scheduleTopShelfSnapshotUpdate(from: state)
                #endif
            }
        }
        toastTask = Task { @MainActor [weak self] in
            guard let self else { return }
            for await toast in self.container.toastState {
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
            guard let self else { return }
            for await status in self.container.syncStatusText {
                self.syncStatusText = status
            }
        }
        subtitleCuesTask = Task { @MainActor [weak self] in
            guard let self else { return }
            for await cues in self.container.store.subtitleCues {
                self.subtitleCues = cues
            }
        }
        providerHealthTask = Task { @MainActor [weak self] in
            guard let self else { return }
            for await healthMap in self.container.providerHealth {
                self.providerHealthBySource = healthMap
            }
        }
    }

    private func scheduleTopShelfSnapshotUpdate(from state: MainUiState) {
        let restricted = ParentalGate.shared.forExternalLauncher(rules: state.effectiveParentRules).restricted
        let mods = state.enabledModules
        let favIds = mods.iptvLive ? Array(state.favoriteOrderIds.prefix(8)) : []
        let cwKeys = state.continueWatching.prefix(6).map { "\($0.itemKey):\($0.positionMs)" }
        let fallbackIds = (mods.iptvLive && favIds.isEmpty) ? state.visibleChannels.prefix(8).map(\.channelId) : []
        let sig = "\(restricted)|\(mods.iptvLive)|\(favIds.joined(separator: ","))|\(fallbackIds.joined(separator: ","))|\(cwKeys.joined(separator: ","))|\(state.epgRevision)"
        guard sig != lastTopShelfKey else { return }
        lastTopShelfKey = sig

        var favEntries: [TopShelfChannelEntry] = []
        var resumeEntries: [TopShelfResumeEntry] = []
        if !restricted {
            if mods.iptvLive {
                let nowSec = Int64(Date().timeIntervalSince1970)
                // P36: Single bounded pass over visibleChannels instead of building a 40k-entry Dictionary.
                let wantedIds = Set(state.favoriteOrderIds.prefix(8))
                var matchedById: [String: ChannelEntity] = [:]
                matchedById.reserveCapacity(wantedIds.count)
                if !wantedIds.isEmpty {
                    for ch in state.visibleChannels {
                        if wantedIds.contains(ch.channelId), matchedById[ch.channelId] == nil {
                            matchedById[ch.channelId] = ch
                            if matchedById.count == wantedIds.count { break }
                        }
                    }
                }
                let favOrdered = state.favoriteOrderIds.compactMap { matchedById[$0] }
                let channelsForShelf = favOrdered.isEmpty ? Array(state.visibleChannels.prefix(8)) : Array(favOrdered.prefix(8))
                let epgByChannel: [String: [EpgProgramEntity]] = channelsForShelf.isEmpty ? [:] : state.epgByChannelId
                favEntries = channelsForShelf.map { ch in
                    let curProg = epgByChannel[ch.channelId]?.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
                    let safeLogo = TopShelfImageUrlValidator.validatedHttpImageUrl(ch.logoUrl)?.absoluteString
                    return TopShelfChannelEntry(
                        channelId: ch.channelId,
                        title: ch.title,
                        programTitle: curProg?.title ?? ch.bucket,
                        badge: ChannelDirectoryPolicy.shared.formatQualityBadge(heightPx: ch.heightPx, fpsTier: ch.fpsTier),
                        logoUrl: safeLogo
                    )
                }
            }
            var posterByKey: [String: String] = [:]
            for unified in state.unifiedContinueWatching where !unified.posterUrl.isEmpty {
                if let safeArt = TopShelfImageUrlValidator.validatedHttpImageUrl(unified.posterUrl)?.absoluteString {
                    posterByKey[unified.key] = safeArt
                    if let entityKey = unified.progressEntity?.itemKey, !entityKey.isEmpty {
                        posterByKey[entityKey] = safeArt
                    }
                }
            }
            resumeEntries = state.continueWatching.prefix(6).map { item in
                let fraction = item.durationMs > 0 ? min(1.0, max(0.0, Double(item.positionMs) / Double(item.durationMs))) : 0.0
                return TopShelfResumeEntry(
                    itemKey: item.itemKey,
                    title: item.title,
                    progressFraction: fraction,
                    artworkUrl: posterByKey[item.itemKey] ?? ""
                )
            }
        }

        let favSnapshot = favEntries
        let resumeSnapshot = resumeEntries
        topShelfPersistWork?.cancel()
        topShelfPersistWork = Task.detached(priority: .utility) {
            try? await Task.sleep(nanoseconds: 350_000_000)
            guard !Task.isCancelled else { return }
            let snapshot = TopShelfSnapshot(
                parentalRestricted: restricted,
                favoriteChannels: favSnapshot,
                continueWatching: resumeSnapshot,
                updatedAtEpochSec: Int64(Date().timeIntervalSince1970)
            )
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
