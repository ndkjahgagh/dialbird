import Foundation
import DialbirdCore
#if !os(tvOS)
import UserNotifications
#endif

/// H52: Native Apple reminder delivery bridge implementing `AppleReminderDelegate`.
/// - On iOS/iPadOS: schedules/cancels/posts local notifications through `UNUserNotificationCenter`.
/// - On tvOS: local notifications support only badges, so scheduling returns `false` with an in-app notice.
final class AppleReminderBridge: AppleReminderDelegate, @unchecked Sendable {
    static let shared = AppleReminderBridge()

    #if !os(tvOS)
    private let lock = NSLock()
    private var authorizationStatus: UNAuthorizationStatus = .notDetermined
    private var requestedAuthorization = false

    private init() {
        refreshAuthorizationStatus()
    }

    private func refreshAuthorizationStatus() {
        UNUserNotificationCenter.current().getNotificationSettings { [weak self] settings in
            guard let self else { return }
            self.lock.lock()
            self.authorizationStatus = settings.authorizationStatus
            self.lock.unlock()
        }
    }

    private func ensureAuthorizationRequested() {
        lock.lock()
        let shouldRequest = !requestedAuthorization && authorizationStatus == .notDetermined
        if shouldRequest { requestedAuthorization = true }
        lock.unlock()
        guard shouldRequest else { return }
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { [weak self] granted, _ in
            guard let self else { return }
            self.lock.lock()
            self.authorizationStatus = granted ? .authorized : .denied
            self.lock.unlock()
        }
    }

    private func isExplicitlyDenied() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return authorizationStatus == .denied
    }

    private func notificationIdentifier(_ reminderId: String) -> String {
        "dialbird_rem_\(reminderId)"
    }

    private func buildContent(for reminder: ReminderEntity) -> UNMutableNotificationContent {
        let content = UNMutableNotificationContent()
        let title = reminder.title.trimmingCharacters(in: .whitespacesAndNewlines)
        let body = reminder.subtitle.trimmingCharacters(in: .whitespacesAndNewlines)
        content.title = title.isEmpty ? "Dialbird" : title
        content.body = body.isEmpty ? "Starting soon on Dialbird" : body
        content.sound = .default
        content.userInfo = [
            "reminderId": reminder.reminderId,
            "channelId": reminder.channelId,
        ]
        return content
    }

    func schedule(reminder: ReminderEntity) -> Bool {
        refreshAuthorizationStatus()
        ensureAuthorizationRequested()
        if isExplicitlyDenied() {
            return false
        }
        let delay = max(1.0, Double(reminder.triggerEpochSec) - Date().timeIntervalSince1970)
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval: delay, repeats: false)
        let request = UNNotificationRequest(
            identifier: notificationIdentifier(reminder.reminderId),
            content: buildContent(for: reminder),
            trigger: trigger
        )
        UNUserNotificationCenter.current().add(request, withCompletionHandler: nil)
        return true
    }

    func cancel(reminderId: String) {
        let id = notificationIdentifier(reminderId)
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: [id])
        center.removeDeliveredNotifications(withIdentifiers: [id])
    }

    func postNotificationNow(reminder: ReminderEntity) -> Bool {
        refreshAuthorizationStatus()
        ensureAuthorizationRequested()
        if isExplicitlyDenied() {
            return false
        }
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval: 1.0, repeats: false)
        let request = UNNotificationRequest(
            identifier: notificationIdentifier(reminder.reminderId),
            content: buildContent(for: reminder),
            trigger: trigger
        )
        UNUserNotificationCenter.current().add(request, withCompletionHandler: nil)
        return true
    }

    func warnsOnInexactAlarm() -> Bool {
        isExplicitlyDenied()
    }

    func inexactAlarmWarningMessage() -> String? {
        isExplicitlyDenied() ? "Enable Notifications in Settings to receive Dialbird reminders." : nil
    }
    #else
    private init() {}

    func schedule(reminder: ReminderEntity) -> Bool {
        false
    }

    func cancel(reminderId: String) {}

    func postNotificationNow(reminder: ReminderEntity) -> Bool {
        false
    }

    func warnsOnInexactAlarm() -> Bool {
        true
    }

    func inexactAlarmWarningMessage() -> String? {
        "Reminders on Apple TV appear while Dialbird is open."
    }
    #endif
}
