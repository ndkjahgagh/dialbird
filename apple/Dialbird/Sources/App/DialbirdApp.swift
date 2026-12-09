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
                .onChange(of: scenePhase) { _, newPhase in
                    model.handleScenePhase(newPhase)
                }
        }
    }
}
