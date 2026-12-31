import AVFoundation
import DialbirdCore
import SwiftUI
import XCTest
#if !os(tvOS)
import UserNotifications
#endif
@testable import Dialbird

final class AppleFindingRegressionTests: XCTestCase {
    func testCompanionSwitchRejectsLateStatusAndRecordingsEvenAtTheSameAddress() throws {
        let server = CompanionServerRecord(
            host: "192.0.2.1", port: 44789, friendlyName: "DVR",
            serverFingerprint: "A", bearerToken: "first", clientId: "client"
        )
        var other = server
        other.host = "192.0.2.2"
        var repaired = server
        repaired.bearerToken = "replacement"
        let initial = CompanionLibrary.Owner(server: server, profileId: "parent")
        let row = CompanionRecordingItem(
            id: "r1", channelId: "ch", sourceId: "src", channelTitle: "Channel",
            title: "Film", startMs: 1, endMs: 2, status: "Complete", detail: ""
        )

        for next in [
            CompanionLibrary.Owner(server: other, profileId: "parent"),
            CompanionLibrary.Owner(server: repaired, profileId: "parent"),
            CompanionLibrary.Owner(server: server, profileId: "child")
        ] {
            var library = CompanionLibrary()
            library.select(initial)
            XCTAssertTrue(library.publish(initial, current: initial) {
                $0.status = CompanionStatusResponse(ok: true, activeCount: 1)
                $0.recordings = [row]
            })
            library.select(initial)
            XCTAssertEqual(library.snapshot(for: initial)?.recordings, [row])
            XCTAssertEqual(library.snapshot(for: initial)?.status?.activeCount, 1)

            // The client changed before its main-actor notification ran.
            XCTAssertNil(library.snapshot(for: next))
            XCTAssertFalse(library.publish(initial, current: next) { _ in XCTFail("Old status accepted") })
            library.select(next)
            let empty = try XCTUnwrap(library.snapshot(for: next))
            XCTAssertNil(empty.status)
            XCTAssertTrue(empty.recordings.isEmpty)
            XCTAssertTrue(library.publish(next, current: next) { $0.status = CompanionStatusResponse(ok: true) })
            XCTAssertFalse(library.publish(initial, current: next) { $0.recordings = [row] })
            XCTAssertFalse(library.publish(initial, current: initial) { $0.recordings = [row] })
            let updated = try XCTUnwrap(library.snapshot(for: next))
            XCTAssertTrue(updated.recordings.isEmpty)
            XCTAssertEqual(updated.status?.activeCount, 0)
            library.select(nil)
            XCTAssertNil(library.snapshot(for: next))
            XCTAssertNil(library.snapshot(for: nil))
        }
    }

    @MainActor
    func testJellyfinPosterUsesSafeParentOrPlaceholderAndPreservesImageMetadata() {
        func episode(series: String, owner: String, played: Bool = false) -> JellyfinItem {
            JellyfinItem(
                id: "episode", name: "Finale", type: "Episode", overview: "",
                productionYear: nil, communityRating: nil, officialRating: "", runTimeTicks: 0,
                playbackPositionTicks: 0, played: played, primaryImageTag: "tag123",
                primaryImageItemId: owner, primaryImageType: "Thumb", backdropImageTag: "",
                backdropImageItemId: "", episodeStillImageTag: "spoiler", unwatchedItemCount: nil,
                childCount: nil, seriesId: series, seriesName: "", seasonId: "", seasonNumber: nil,
                episodeNumber: nil, genres: [], libraryViewName: "", lastPlayedEpochMs: 0, dateCreatedEpochMs: 0, primaryMediaSourceId: "", providerIds: [:]
            )
        }
        let base = "https://media.example"
        func poster(_ item: JellyfinItem, hide: Bool = true) -> String {
            OnDemandView.jellyfinPosterUrl(for: item, serverUrl: base, hideSpoilers: hide)
        }
        let unstarted = episode(series: "series", owner: "episode")
        XCTAssertEqual(poster(unstarted), "\(base)/Items/series/Images/Primary?maxWidth=360&quality=85")
        XCTAssertEqual(poster(episode(series: "", owner: "episode")), "")
        XCTAssertEqual(poster(episode(series: "series", owner: "season")),
                       "\(base)/Items/season/Images/Thumb?tag=tag123&maxWidth=360&quality=85")
        let own = "\(base)/Items/episode/Images/Thumb?tag=tag123&maxWidth=360&quality=85"
        XCTAssertEqual(poster(unstarted, hide: false), own)
        XCTAssertEqual(poster(episode(series: "series", owner: "episode", played: true)), own)
    }

    func testDolbyVisionRequiresAnExplicitOutputMode() {
        XCTAssertFalse(AppleVideoOutput.supportsDolbyVision(modes: []))
        XCTAssertFalse(AppleVideoOutput.supportsDolbyVision(modes: [.hdr10, .hlg]))
        XCTAssertTrue(AppleVideoOutput.supportsDolbyVision(modes: [.hdr10, .dolbyVision]))
        XCTAssertTrue(AppleVideoOutput.supportsDolbyVision(modes: .dolbyVision))
        XCTAssertFalse(AppleVideoOutput.supportsDolbyVision(modes: .hdr10))
    }

    @MainActor
    func testRailAvatarRendersDarkInitialOnDefaultBlueAndLightInitialOnDarkSwatch() throws {
        // Render the rail's actual label, then inspect only the opaque interior of its circle.
        for color in ["#38BDF8", "#101010"] {
            let renderer = ImageRenderer(content: RailAvatar(name: "Default", color: color))
            renderer.scale = 3
            let image = try XCTUnwrap(renderer.cgImage)
            let size = image.width
            let context = try XCTUnwrap(CGContext(
                data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: size,
                space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue
            ))
            context.draw(image, in: CGRect(x: 0, y: 0, width: CGFloat(size), height: CGFloat(size)))
            let pixels = try XCTUnwrap(context.data).assumingMemoryBound(to: UInt8.self)
            let middle = (size / 5)..<(size * 4 / 5)
            var dark = 0
            var light = 0
            for y in middle {
                for x in middle {
                    let value = pixels[y * context.bytesPerRow + x]
                    if value < 50 { dark += 1 }
                    if value > 220 { light += 1 }
                }
            }
            XCTAssertGreaterThan(color == "#38BDF8" ? dark : light, 10, color)
        }
    }

    func testLogoCacheEnforcesByteAndFileBudgetsAcrossShortLaunches() throws {
        let fm = FileManager.default
        let root = fm.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? fm.removeItem(at: root) }
        let queue = DispatchQueue(label: "test.logos")
        for bytesLimited in [true, false] {
            let dir = root.appendingPathComponent(bytesLimited ? "bytes" : "files", isDirectory: true)
            try fm.createDirectory(at: dir, withIntermediateDirectories: true)
            func launch() -> ApplePlexArtworkAuthStore {
                ApplePlexArtworkAuthStore(
                    diskLogoCacheDir: dir, maxDiskLogoCacheBytes: bytesLimited ? 8 : 100,
                    maxDiskLogoCacheFiles: bytesLimited ? 100 : 4, diskQueue: queue
                )
            }
            func seed(_ index: Int) throws {
                let url = dir.appendingPathComponent("logo\(index)")
                try Data([0, UInt8(index)]).write(to: url)
                try fm.setAttributes([.modificationDate: Date(timeIntervalSince1970: Double(index + 1))],
                                     ofItemAtPath: url.path)
            }
            func files() throws -> Set<String> { Set(try fm.contentsOfDirectory(atPath: dir.path)) }

            // Starting above the cap must prune even when this launch writes nothing.
            for i in 0..<5 { try seed(i) }
            withExtendedLifetime(launch()) { queue.sync {} }
            XCTAssertEqual(try files(), ["logo2", "logo3", "logo4"])

            // Relaunch exactly at the cap. A single new write must trim to three quarters.
            try seed(5)
            let cache = launch()
            let key = "https://logos.example/one"
            let logo = Data([1, 2])
            cache.storeDiskCachedPublicLogoData(logo, forUrl: key)
            queue.sync {}
            XCTAssertEqual(cache.readDiskCachedPublicLogoData(forUrl: key), logo)
            let remaining = try files()
            XCTAssertEqual(remaining.count, 3)
            XCTAssertTrue(remaining.isSuperset(of: ["logo4", "logo5"]))
        }
    }

    #if !os(tvOS)
    func testSportsNotificationTapPreservesGameAndAcceptsLegacyPayloads() throws {
        let reminder = ReminderEntity(
            reminderId: "r1", title: "Sport", subtitle: "Match", channelId: "c1", gameId: "game7",
            triggerEpochSec: 100, fired: false
        )
        var info = AppleReminderBridge.shared.buildContent(for: reminder).userInfo
        let action = UNNotificationDefaultActionIdentifier
        let tap = try XCTUnwrap(AppleReminderBridge.reminderTap(action: action, info: info))
        XCTAssertEqual(tap.reminderId, "r1")
        XCTAssertEqual(tap.channelId, "c1")
        XCTAssertEqual(tap.gameId, "game7")
        XCTAssertNil(AppleReminderBridge.reminderTap(action: UNNotificationDismissActionIdentifier, info: info))
        info.removeValue(forKey: "gameId")
        let legacy = try XCTUnwrap(AppleReminderBridge.reminderTap(action: action, info: info))
        XCTAssertEqual(legacy.channelId, "c1")
        XCTAssertEqual(legacy.gameId, "")
        info.removeValue(forKey: "channelId")
        XCTAssertNil(AppleReminderBridge.reminderTap(action: action, info: info))
    }
    #endif

    @MainActor
    func testKidsModeIsDisabledOnlyForTheDefaultAdministrator() {
        XCTAssertFalse(ProfilePickerSheet.canEditKidsMode(editingProfileId: UserProfileEntity.companion.DEFAULT_ID))
        XCTAssertTrue(ProfilePickerSheet.canEditKidsMode(editingProfileId: nil))
        XCTAssertTrue(ProfilePickerSheet.canEditKidsMode(editingProfileId: "other-profile"))
        let bridge = AppleStringsBridge()
        for locale in DialbirdLocales.supported {
            bridge.setLanguageTag(locale.tag)
            let hint = bridge.string(forKey: "profile_kids_admin_hint")
            XCTAssertFalse(hint.isEmpty, locale.tag)
            XCTAssertNotEqual(hint, "profile_kids_admin_hint", locale.tag)
        }
    }
}
