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
                .background(IdleInputObserver())
                .environment(model)
                .onOpenURL { url in
                    model.handleDeepLink(url)
                }
                .onChange(of: scenePhase, initial: true) { oldPhase, newPhase in
                    if oldPhase != newPhase || newPhase == .active { model.handleScenePhase(newPhase) }
                }
        }
    }
}

/// Listen at the window so input in sheets and full-screen covers also counts.
/// The delegate declines every event before recognition, leaving controls untouched.
private struct IdleInputObserver: UIViewRepresentable {
    func makeUIView(context: Context) -> InputView { InputView() }
    func updateUIView(_ uiView: InputView, context: Context) {}

    final class InputView: UIView, UIGestureRecognizerDelegate {
        private lazy var observer: UITapGestureRecognizer = {
            let tap = UITapGestureRecognizer()
            tap.delegate = self
            tap.cancelsTouchesInView = false
            #if os(tvOS)
            tap.allowedPressTypes = [
                UIPress.PressType.upArrow, .downArrow, .leftArrow, .rightArrow, .select, .menu, .playPause
            ].map { NSNumber(value: $0.rawValue) }
            #endif
            return tap
        }()

        override func willMove(toWindow newWindow: UIWindow?) {
            window?.removeGestureRecognizer(observer)
            super.willMove(toWindow: newWindow)
            newWindow?.addGestureRecognizer(observer)
        }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive touch: UITouch) -> Bool {
            AppModel.running?.container.noteParentalActivity()
            return false
        }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldReceive press: UIPress) -> Bool {
            AppModel.running?.container.noteParentalActivity()
            return false
        }
    }
}
