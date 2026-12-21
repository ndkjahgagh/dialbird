import XCTest
import DialbirdCore
@testable import Dialbird

final class AppleUserSyncReviewTests: XCTestCase {
    func testConfirmationRequiresAnExplicitPinAndPendingReview() {
        for pin in ["", "   ", "12", "12ab", "123456789"] {
            XCTAssertFalse(AppleUserSyncBridge.canSubmitReview(pin: pin, reviewId: 1))
        }
        XCTAssertFalse(AppleUserSyncBridge.canSubmitReview(pin: "1234", reviewId: 0))
        XCTAssertTrue(AppleUserSyncBridge.canSubmitReview(pin: "0012", reviewId: 1))
        XCTAssertTrue(AppleUserSyncBridge.canSubmitReview(pin: "12345678", reviewId: 1))
    }

    func testDeletingAnAdultProfileShowsTheDeletionWarningInsteadOfThePinChangeText() {
        let actions: [(SyncParentalRelaxationKind, String)] = [
            (.deleteProtectedProfile, "profiles_delete_confirm_body"),
            (.deleteKidsProfile, "profiles_delete_confirm_body"),
            (.changeProfilePin, "sync_review_pin"),
            (.widenKidsScope, "sync_review_scope"),
            (.turnOffKidsMode, "sync_review_kids_off")
        ]
        for (kind, key) in actions {
            XCTAssertEqual(AppleUserSyncBridge.reviewMessageKey(for: kind), key)
        }
    }

    func testDisconnectedReviewCannotReportSuccess() async {
        let bridge = AppleUserSyncBridge()
        bridge.dismissPendingParentalRelaxationSync(reviewId: 1)
        let result = await bridge.confirmPendingParentalRelaxationSync(authPin: "1234", reviewId: 1)
        XCTAssertTrue(result is UserSyncResult.NotConfigured)
    }
}
