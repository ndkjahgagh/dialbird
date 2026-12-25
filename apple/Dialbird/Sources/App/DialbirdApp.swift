import SwiftUI
import UIKit
import DialbirdCore

/// Forwards system background URLSession completion events into `AppleVodDownloadManager` (`A-BUG-3`).
@MainActor
final class DialbirdAppDelegate: NSObject, UIApplicationDelegate {
    #if !os(tvOS)
    func application(
        _ application: UIApplication,
        handleEventsForBackgroundURLSession identifier: String,
        completionHandler: @escaping () -> Void
    ) {
        if let model = AppModel.running {
            model.vodDownloadManager.handleBackgroundSessionEvents(
                identifier: identifier,
                completionHandler: completionHandler
            )
        } else {
            completionHandler()
        }
    }
    #endif
}

@main
struct DialbirdApp: App {
    @UIApplicationDelegateAdaptor(DialbirdAppDelegate.self) private var appDelegate
    @State private var model = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            // A-PERF-1: `.locale` and `.layoutDirection` are applied inside `HybridRootView` so the root
            // WindowGroup does not re-evaluate on every `MainUiState` emission.
            HybridRootView()
                .environment(model)
                .onOpenURL { url in
                    model.handleDeepLink(url)
                }
                .onChange(of: scenePhase, initial: true) { oldPhase, newPhase in
                    if oldPhase != newPhase || newPhase == .active { model.handleScenePhase(newPhase) }
                }
                #if os(tvOS)
                .alert(model.loc("settings_backup_restore_dialog_title"), isPresented: $model.showCatalogRecovery) {
                    Button(model.loc("tv_clone_import_title")) {
                        model.store.openOnboardingWizard(step: .playlist)
                    }
                    Button(model.loc("common_cancel"), role: .cancel) {}
                } message: {
                    Text(model.loc("apple_catalog_missing"))
                }
                #endif
        }
    }
}
