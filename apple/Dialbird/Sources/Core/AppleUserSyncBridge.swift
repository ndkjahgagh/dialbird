import Foundation
import DialbirdCore

/// Swift bridge for 100% user-owned encrypted sync, delegating transport (SMB NAS / WebDAV),
/// merge, and AES-256-GCM encryption to KMP [DialbirdAppleContainer].
final class AppleUserSyncBridge {
    private weak var container: DialbirdAppleContainer?

    init(container: DialbirdAppleContainer? = nil) {
        self.container = container
    }

    func attach(container: DialbirdAppleContainer) {
        self.container = container
    }

    // MARK: - Container Sync Operations

    func saveConfig(
        config: UserSyncConfig,
        passwordOrToken: String? = nil,
        passphrase: String? = nil
    ) async -> Bool {
        guard let container else { return false }
        do {
            let res = try await container.saveUserSyncConfig(
                config: config,
                passwordOrToken: passwordOrToken,
                passphrase: passphrase
            )
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func clearConfig() {
        container?.clearUserSyncConfig()
    }

    func testConnectionNow() async -> Bool {
        guard let container else { return false }
        do {
            let res = try await container.testUserSyncConnectionNow()
            return dialbirdUnwrapBool(res)
        } catch {
            return false
        }
    }

    func syncNow() {
        container?.syncNowWithUserRemote()
    }

    func syncNowAsync() async -> UserSyncResult {
        guard let container else { return UserSyncResult.NotConfigured.shared }
        do {
            return try await container.syncNowWithUserRemoteAsync()
        } catch {
            let safe = Self.redactSyncError(error.localizedDescription)
            return UserSyncResult.Failed(reason: safe)
        }
    }

    static func canSubmitReview(pin: String, reviewId: Int64) -> Bool {
        reviewId > 0 && (4...8).contains(pin.utf8.count) && pin.utf8.allSatisfy { (48...57).contains($0) }
    }

    static func reviewMessageKey(for kind: SyncParentalRelaxationKind) -> String? {
        switch kind {
        case .deleteKidsProfile, .deleteProtectedProfile: return "profiles_delete_confirm_body"
        case .changeProfilePin: return "sync_review_pin"
        case .turnOffKidsMode: return "sync_review_kids_off"
        case .widenKidsScope: return "sync_review_scope"
        default: return nil
        }
    }

    func confirmPendingParentalRelaxationSync(authPin: String, reviewId: Int64) async -> UserSyncResult {
        guard let container, Self.canSubmitReview(pin: authPin, reviewId: reviewId) else {
            return UserSyncResult.NotConfigured.shared
        }
        do {
            return try await container.confirmPendingParentalRelaxationSync(authPin: authPin, reviewId: reviewId)
        } catch {
            return UserSyncResult.Failed(reason: Self.redactSyncError(error.localizedDescription, password: authPin))
        }
    }

    func dismissPendingParentalRelaxationSync(reviewId: Int64) {
        container?.dismissPendingParentalRelaxationSync(reviewId: reviewId)
    }

    static func redactSyncError(
        _ raw: String?,
        passphrase: String = "",
        password: String = ""
    ) -> String {
        var msg = PlaybackDiagnosticsClipboardFormatter.shared.scrubEndpointsAndCredentials(raw: raw ?? "Sync failed")
        if !passphrase.isEmpty {
            msg = msg.replacingOccurrences(of: passphrase, with: "***")
        }
        if !password.isEmpty {
            msg = msg.replacingOccurrences(of: password, with: "***")
        }
        return String(msg.prefix(240))
    }
}
