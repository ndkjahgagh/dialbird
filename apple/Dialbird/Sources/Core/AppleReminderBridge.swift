import Foundation
import DialbirdCore
#if !os(tvOS)
import UserNotifications
#endif

/// Finds the pending reminder behind a programme or game, so its button can offer to cancel it.
enum ReminderLookup {
    static func forProgram(channelId: String, startEpochSec: Int64, in reminders: [ReminderEntity]) -> ReminderEntity? {
        reminders.first { $0.channelId == channelId && $0.triggerEpochSec == startEpochSec }
    }

    /// Programme reminders have an empty game id, so an empty id never matches.
    static func forGame(gameId: String, in reminders: [ReminderEntity]) -> ReminderEntity? {
        guard !gameId.isEmpty else { return nil }
        return reminders.first { $0.gameId == gameId }
    }
}

/// H52: Native Apple reminder delivery bridge implementing `AppleReminderDelegate`.
/// - On iOS/iPadOS: schedules/cancels/posts local notifications through `UNUserNotificationCenter`.
/// - On tvOS: local notifications support only badges, so scheduling returns `false` with an in-app notice.
final class AppleReminderBridge: NSObject, AppleReminderDelegate, @unchecked Sendable {
    static let shared = AppleReminderBridge()
    private weak var container: DialbirdAppleContainer?
    private var strings = AppleStringsBridge()

    func configure(container: DialbirdAppleContainer, strings: AppleStringsBridge) {
        self.container = container
        self.strings = strings
        #if !os(tvOS)
        UNUserNotificationCenter.current().delegate = self
        #endif
    }

    #if !os(tvOS)
    private let lock = NSLock()
    private var pending: [String: UUID] = [:]
    private var submissions: [String: Task<Void, Never>] = [:]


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

    func buildContent(for reminder: ReminderEntity) -> UNMutableNotificationContent {
        let content = UNMutableNotificationContent()
        let title = reminder.title.trimmingCharacters(in: .whitespacesAndNewlines)
        let body = reminder.subtitle.trimmingCharacters(in: .whitespacesAndNewlines)
        content.title = title.isEmpty ? "Dialbird" : title
        content.body = body.isEmpty ? strings.string(forKey: "notif_reminder_starting_soon", args: ["Dialbird"]) : body
        content.sound = .default
        content.userInfo = [
            "reminderId": reminder.reminderId,
            "channelId": reminder.channelId,
            "gameId": reminder.gameId,
            "triggerEpochSec": reminder.triggerEpochSec,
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
                if !immediate {
                    // D06: Remove any stale delivered notification before scheduling/rescheduling a future reminder.
                    center.removeDeliveredNotifications(withIdentifiers: [id])
                }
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
        strings.string(forKey: "apple_reminder_settings")
    }
    #else

    func submit(reminder: ReminderEntity, immediate: Bool, result: AppleReminderCompletion) {
        result.complete(accepted: false)
    }

    func cancel(reminderId: String) {}

    func warnsOnInexactAlarm() -> Bool {
        true
    }

    func inexactAlarmWarningMessage() -> String? {
        strings.string(forKey: "apple_tv_reminders")
    }
    #endif
}

#if !os(tvOS)
extension AppleReminderBridge: UNUserNotificationCenterDelegate {
    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        let info = notification.request.content.userInfo
        guard let container, let state = self.container?.uiState.value,
              Self.shouldPresent(
                  reminderId: info["reminderId"] as? String,
                  channelId: info["channelId"] as? String ?? "",
                  isPresentationBlocked: state.isReminderPresentationBlocked,
                  activeBannerId: state.activeReminderBanner?.reminder.reminderId,
                  allowsChannel: { container.store.isReminderChannelAllowed(channelId: $0) }
              ) else { return [] }
        return [.banner, .list, .sound]
    }

    static func shouldPresent(
        reminderId: String?,
        channelId: String,
        isPresentationBlocked: Bool,
        activeBannerId: String?,
        allowsChannel: (String) -> Bool
    ) -> Bool {
        guard let reminderId, !isPresentationBlocked, activeBannerId != reminderId else { return false }
        return allowsChannel(channelId)
    }

    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                didReceive response: UNNotificationResponse) async {
        guard let tap = Self.reminderTap(
            action: response.actionIdentifier, info: response.notification.request.content.userInfo
        ) else { return }
        await MainActor.run {
            container?.handleReminderDeepLink(
                reminderId: tap.reminderId,
                channelId: tap.channelId,
                gameId: tap.gameId,
                expectedTriggerEpochSec: tap.triggerEpochSec.map { KotlinLong(value: $0) }
            )
        }
    }

    static func reminderTap(
        action: String, info: [AnyHashable: Any]
    ) -> (reminderId: String, channelId: String, gameId: String, triggerEpochSec: Int64?)? {
        guard action == UNNotificationDefaultActionIdentifier,
              let reminderId = info["reminderId"] as? String,
              let channelId = info["channelId"] as? String else { return nil }
        let triggerEpochSec: Int64? = {
            if let v = info["triggerEpochSec"] as? Int64 { return v }
            if let n = info["triggerEpochSec"] as? NSNumber { return n.int64Value }
            if let v = info["triggerEpochSec"] as? Int { return Int64(v) }
            return nil
        }()
        return (reminderId, channelId, info["gameId"] as? String ?? "", triggerEpochSec)
    }
}
#endif
