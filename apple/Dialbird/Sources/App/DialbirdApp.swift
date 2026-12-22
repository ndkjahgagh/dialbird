import SwiftUI
import DialbirdCore

@main
struct DialbirdApp: App {
    @State private var model = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            HybridRootView()
                .environment(model)
                .environment(\.locale, model.activeLocale)
                .environment(\.layoutDirection, model.activeLayoutDirection)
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
