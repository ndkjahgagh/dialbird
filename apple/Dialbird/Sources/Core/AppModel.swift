import Foundation
import SwiftUI
import Observation
import DialbirdCore

/// Shared App Group Top Shelf snapshot model consumed by `DialbirdTopShelf`.
struct TopShelfChannelEntry: Codable {
    var channelId: String
    var title: String
    var programTitle: String
    var badge: String
}

struct TopShelfResumeEntry: Codable {
    var itemKey: String
    var title: String
    var progressFraction: Double
}

struct TopShelfSnapshot: Codable {
    var parentalRestricted: Bool
    var favoriteChannels: [TopShelfChannelEntry]
    var continueWatching: [TopShelfResumeEntry]
    var updatedAtEpochSec: Int64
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
    let container: DialbirdAppleContainer
    private var dvrBridge: AppleDvrBridge?

    private(set) var uiState: MainUiState
    private(set) var toastState: ToastState?
    private(set) var syncStatusText: String
    var companionStatus: CompanionStatusResponse?
    var companionRecordings: [CompanionRecordingItem] = []

    private var stateTask: Task<Void, Never>?
    private var toastTask: Task<Void, Never>?
    private var syncStatusTask: Task<Void, Never>?
    private var toastDismissWork: Task<Void, Never>?

    var store: DialbirdStore { container.store }

    init() {
        AppleCryptoBridge.shared.register()
        AppleSmbClient.shared.register()

        let keychainStore = AppleKeychainStore()
        self.keychain = keychainStore
        let strings = AppleStringsBridge()
        self.stringsBridge = strings
        let companion = LanDvrCompanionClient(keychain: keychainStore)
        self.companionClient = companion
        let engine = ApplePlaybackEngine()
        self.playbackEngine = engine

        let appVersion = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "3.2.0"
        let supportDir = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? FileManager.default.temporaryDirectory
        try? FileManager.default.createDirectory(at: supportDir, withIntermediateDirectories: true)
        let dbPath = supportDir.appendingPathComponent("dialbird.db").path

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
            onLocalPlaybackActive: { _ in }
        )
        weakContainerRef = builtContainer
        self.container = builtContainer
        self.uiState = builtContainer.uiState.value
        self.toastState = builtContainer.toastState.value
        self.syncStatusText = builtContainer.syncStatusText.value
        strings.setLanguageTag(builtContainer.uiState.value.appLanguageTag)

        startObservers()
    }

    func loc(_ key: String, fallback: String? = nil, _ args: Any...) -> String {
        stringsBridge.string(forKey: key, fallback: fallback, args: args)
    }

    func pluralLoc(_ key: String, count: Int) -> String {
        stringsBridge.pluralString(forKey: key, count: count)
    }

    func handleScenePhase(_ phase: ScenePhase) {
        switch phase {
        case .active:
            container.onForeground()
            refreshCompanionStatus()
        case .background:
            container.onBackground(keepLiveAudioAlive: uiState.bgAudioEnabled && uiState.singlePlayer.isSinglePlayerOpen && uiState.singlePlayer.isLiveStream)
        default:
            break
        }
    }

    func handleDeepLink(_ url: URL) {
        guard url.scheme?.lowercased() == "dialbird" else { return }
        let host = url.host?.lowercased() ?? ""
        let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
        let query = Dictionary(
            uniqueKeysWithValues: (components?.queryItems ?? []).compactMap { item in
                item.value.map { (item.name, $0) }
            }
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
        case "home":
            store.selectSection(section: .home)
        default:
            break
        }
    }

    func refreshCompanionStatus() {
        guard companionClient.currentServer != nil else {
            companionStatus = nil
            companionRecordings = []
            return
        }
        Task {
            companionStatus = try? await companionClient.fetchStatus()
            if let recs = try? await companionClient.fetchRecordings() {
                companionRecordings = recs
            }
        }
    }

    func copyRedactedDiagnosticsToClipboard() {
        let text = store.buildRedactedPlaybackDetailsText()
        guard !text.isEmpty else { return }
        #if !os(tvOS)
        UIPasteboard.general.string = text
        #endif
        store.showToast(msg: stringsBridge.string(forKey: "player_details_copied"), action: nil)
    }

    private func startObservers() {
        stateTask = Task { @MainActor [weak self] in
            guard let self else { return }
            for await state in self.container.uiState {
                self.uiState = state
                self.stringsBridge.setLanguageTag(state.appLanguageTag)
                self.persistTopShelfSnapshot(from: state)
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
    }

    private func persistTopShelfSnapshot(from state: MainUiState) {
        let restricted = state.parent.restricted
        var favEntries: [TopShelfChannelEntry] = []
        var resumeEntries: [TopShelfResumeEntry] = []

        if !restricted {
            let nowSec = Int64(Date().timeIntervalSince1970)
            let channelById = Dictionary(uniqueKeysWithValues: state.visibleChannels.map { ($0.channelId, $0) })
            let favOrdered = state.favoriteOrderIds.compactMap { channelById[$0] }
            let channelsForShelf = favOrdered.isEmpty ? Array(state.visibleChannels.prefix(8)) : Array(favOrdered.prefix(8))
            favEntries = channelsForShelf.map { ch in
                let curProg = state.epgByChannelId[ch.channelId]?.first { $0.startEpochSec <= nowSec && $0.endEpochSec > nowSec }
                return TopShelfChannelEntry(
                    channelId: ch.channelId,
                    title: ch.title,
                    programTitle: curProg?.title ?? ch.bucket,
                    badge: ChannelDirectoryPolicy.shared.formatQualityBadge(heightPx: ch.heightPx, fpsTier: ch.fpsTier)
                )
            }
            resumeEntries = state.continueWatching.prefix(6).map { item in
                let fraction = item.durationMs > 0 ? min(1.0, max(0.0, Double(item.positionMs) / Double(item.durationMs))) : 0.0
                return TopShelfResumeEntry(itemKey: item.itemKey, title: item.title, progressFraction: fraction)
            }
        }

        let snapshot = TopShelfSnapshot(
            parentalRestricted: restricted,
            favoriteChannels: favEntries,
            continueWatching: resumeEntries,
            updatedAtEpochSec: Int64(Date().timeIntervalSince1970)
        )
        if let defaults = UserDefaults(suiteName: Self.appGroupId),
           let data = try? JSONEncoder().encode(snapshot) {
            defaults.set(data, forKey: Self.topShelfDefaultsKey)
        }
    }
}
