import XCTest
import DialbirdCore
@testable import Dialbird

final class AppleLocalMediaRegressionTests: XCTestCase {
    func testTraversalDistinguishesAnEmptyRootFromAccessLossAndCanStopEarly() throws {
        let disk = FileManager.default
        let root = disk.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? disk.removeItem(at: root) }
        let bridge = AppleLocalMediaPlatform()
        XCTAssertNil(bridge.openDirectory(platformAccessRef: root.absoluteString))
        XCTAssertNil(bridge.openDirectory(platformAccessRef: "apple-bookmark://revoked"))
        try disk.createDirectory(at: root, withIntermediateDirectories: true)
        let empty = try XCTUnwrap(bridge.openDirectory(platformAccessRef: root.absoluteString))
        XCTAssertEqual(empty.readBatch(limit: 64)?.count, 0)
        empty.close()

        for index in 0..<130 {
            try Data([1, 2, 3]).write(to: root.appendingPathComponent("\(index).mkv"))
        }
        let reader = try XCTUnwrap(bridge.openDirectory(platformAccessRef: root.absoluteString))
        let batch = try XCTUnwrap(reader.readBatch(limit: 64))
        XCTAssertEqual(batch.count, 64)
        let first = try XCTUnwrap(batch.first)
        let url = root.appendingPathComponent(first.relativePath)
        let single = try XCTUnwrap(bridge.inspectSingleFile(platformAccessRef: url.absoluteString))
        XCTAssertEqual(first.providerFileId, single.providerFileId)
        reader.close()
        XCTAssertNil(reader.readBatch(limit: 64))

        let recovered = try XCTUnwrap(bridge.openDirectory(platformAccessRef: root.absoluteString))
        defer { recovered.close() }
        XCTAssertEqual(recovered.readBatch(limit: 64)?.count, 64)
        XCTAssertEqual(recovered.readBatch(limit: 64)?.count, 64)
        XCTAssertEqual(recovered.readBatch(limit: 64)?.count, 2)
        XCTAssertEqual(recovered.readBatch(limit: 64)?.count, 0)
        try disk.removeItem(at: root)
        XCTAssertNil(recovered.readBatch(limit: 64))
    }

    func testFingerprintRejectsUnavailableReadsAndSeeksButAcceptsEmptyFiles() {
        typealias Manager = AppleLocalMediaBookmarkManager
        let large = Int64(LocalMediaFingerprinter.shared.SAMPLE_WINDOW_BYTES) + 5
        XCTAssertFalse(Manager.fingerprint(sizeBytes: 0, read: { _ in nil }, seek: { _ in }).isEmpty)
        var first = true
        XCTAssertEqual(Manager.fingerprint(sizeBytes: 4, read: { _ in
            defer { first = false }
            return first ? Data([1]) : nil
        }, seek: { _ in }), "")
        XCTAssertEqual(Manager.fingerprint(
            sizeBytes: large, read: { Data(count: $0) }, seek: { _ in throw CocoaError(.fileReadUnknown) }
        ), "")
        var atTail = false
        XCTAssertEqual(Manager.fingerprint(sizeBytes: large, read: { count in
            if atTail { throw CocoaError(.fileReadUnknown) }
            return Data(count: count)
        }, seek: { _ in atTail = true }), "")
        XCTAssertFalse(Manager.fingerprint(sizeBytes: 4, read: { _ in Data([1]) }, seek: { _ in }).isEmpty)
    }

    #if !os(tvOS)
    func testRejectedReplacementSharedReferencesAndCommittedRemoval() throws {
        let suite = "bookmark-test-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let manager = AppleLocalMediaBookmarkManager(defaults: defaults)
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: root) }
        func register() throws -> String {
            try manager.registerUserPickedURL(root, isDirectory: true).platformAccessRef
        }
        let original = try register()
        let rejected = try register()
        manager.retireUnused([original, rejected], ownedRefs: [original], playing: false)
        XCTAssertNil(manager.resolveURL(forRef: rejected))
        XCTAssertNotNil(manager.resolveURL(forRef: original))
        let accepted = try register()
        manager.retireUnused([original, accepted], ownedRefs: [original, accepted], playing: false)
        XCTAssertNotNil(manager.acquirePlaybackURL(forRef: original, isDirectory: true))
        manager.retireUnused([original, accepted], ownedRefs: [accepted], playing: true)
        XCTAssertNil(manager.resolveURL(forRef: original))
        manager.releaseAllPlaybackLeases()
        let relaunched = AppleLocalMediaBookmarkManager(defaults: defaults)
        relaunched.restorePersistedSecurityGrants(ownedRefs: [accepted])
        XCTAssertNotNil(relaunched.resolveURL(forRef: accepted))
        relaunched.retireUnused([accepted], ownedRefs: [], playing: false)
        XCTAssertNil(manager.resolveURL(forRef: accepted))
    }
    #endif

    func testLegacyCompletedDownloadIsMovedWithoutSubmittingANewTransfer() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString, isDirectory: true)
        defer { try? FileManager.default.removeItem(at: root) }
        let manager = AppleVodDownloadManager(customDirectoryURL: root)
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let source = root.appendingPathComponent("incoming.tmp")
        try Data([4, 5, 6]).write(to: source)
        let task = session.downloadTask(with: try XCTUnwrap(URL(string: "https://example.invalid/legacy")))
        task.taskDescription = "legacy"
        manager.urlSession(session, downloadTask: task, didFinishDownloadingTo: source)
        XCTAssertEqual(try Data(contentsOf: root.appendingPathComponent("legacy.mp4")), Data([4, 5, 6]))
        XCTAssertNil(manager.transferRegistry)
    }
}
