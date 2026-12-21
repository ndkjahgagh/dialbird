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
    private var pending: [String: UUID] = [:]
    private var submissions: [String: Task<Void, Never>] = [:]

    private init() {}

    private func isCurrent(_ id: String, _ token: UUID) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return pending[id] == token
    }

    private func finish(_ id: String, _ token: UUID, accepted: Bool) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard pending[id] == token else {
            if pending[id] == nil {
                submissions[id] = nil
                if accepted {
                    UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: [id])
                }
            }
            return false
        }
        pending[id] = nil
        submissions[id] = nil
        return accepted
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

    func submit(reminder: ReminderEntity, immediate: Bool, result: AppleReminderCompletion) {
        let id = notificationIdentifier(reminder.reminderId)
        let token = UUID()
        let center = UNUserNotificationCenter.current()
        let content = buildContent(for: reminder)
        let triggerTime = Double(reminder.triggerEpochSec)
        // Serialize re-submissions for this identifier. A late completion must
        // never overwrite or cancel an already accepted newer request.
        lock.lock()
        defer { lock.unlock() }
        let previous = submissions[id]
        pending[id] = token
        submissions[id] = Task {
            await previous?.value
            var accepted = false
            defer { result.complete(accepted: finish(id, token, accepted: accepted)) }
            guard isCurrent(id, token) else { return }
            do {
                let settings = await center.notificationSettings()
                switch settings.authorizationStatus {
                case .notDetermined:
                    guard try await center.requestAuthorization(options: [.alert, .sound, .badge]) else { return }
                case .authorized, .provisional, .ephemeral: break
                default: return
                }
                guard isCurrent(id, token) else { return }
                let delay = immediate ? 1.0 : max(1.0, triggerTime - Date().timeIntervalSince1970)
                let trigger = UNTimeIntervalNotificationTrigger(timeInterval: delay, repeats: false)
                try await center.add(UNNotificationRequest(identifier: id, content: content, trigger: trigger))
                accepted = true
            } catch {
                // Report the queue failure through the shared in-app warning.
            }
        }
    }

    func cancel(reminderId: String) {
        let id = notificationIdentifier(reminderId)
        lock.lock()
        defer { lock.unlock() }
        pending[id] = nil
        let center = UNUserNotificationCenter.current()
        center.removePendingNotificationRequests(withIdentifiers: [id])
        center.removeDeliveredNotifications(withIdentifiers: [id])
    }

    func warnsOnInexactAlarm() -> Bool { true }

    func inexactAlarmWarningMessage() -> String? {
        "The reminder is saved in Dialbird. iOS could not schedule the notification. Check Notifications in Settings."
    }
    #else
    private init() {}

    func submit(reminder: ReminderEntity, immediate: Bool, result: AppleReminderCompletion) {
        result.complete(accepted: false)
    }

    func cancel(reminderId: String) {}

    func warnsOnInexactAlarm() -> Bool {
        true
    }

    func inexactAlarmWarningMessage() -> String? {
        "Reminders on Apple TV appear while Dialbird is open."
    }
    #endif
}
