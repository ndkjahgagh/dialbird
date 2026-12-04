import XCTest
import DialbirdCore
@testable import Dialbird

final class DialbirdAppleTests: XCTestCase {

    override func setUp() {
        super.setUp()
        AppleCryptoBridge.shared.register()
        AppleSmbClient.shared.register()
    }

    func testAppleCryptoBridgeAesGcmRoundTrip() throws {
        let keyBytes = AppleCryptoBridge.shared.randomBytes(count: 32)
        let ivBytes = AppleCryptoBridge.shared.randomBytes(count: 12)
        let plaintext = Data("dialbird-apple-secret-payload".utf8).toKotlinByteArray()

        let sealed = AppleCryptoBridge.shared.seal(keyBytes: keyBytes, iv: ivBytes, plaintext: plaintext)
        XCTAssertGreaterThan(sealed.size, 16)

        let opened = AppleCryptoBridge.shared.open(keyBytes: keyBytes, iv: ivBytes, ciphertextWithTag: sealed)
        XCTAssertEqual(String(data: Data(kotlinByteArray: opened), encoding: .utf8), "dialbird-apple-secret-payload")

        // Flip one byte to verify authentication tag enforcement returns empty data.
        var tamperedData = Data(kotlinByteArray: sealed)
        tamperedData[0] ^= 0xFF
        let rejected = AppleCryptoBridge.shared.open(
            keyBytes: keyBytes,
            iv: ivBytes,
            ciphertextWithTag: tamperedData.toKotlinByteArray()
        )
        XCTAssertEqual(rejected.size, 0)
    }

    func testAppleCryptoBridgePbkdf2Deterministic() throws {
        let salt = Data("salt-value-12345".utf8).toKotlinByteArray()
        let first = AppleCryptoBridge.shared.pbkdf2HmacSha256(
            password: "passphrase-test",
            salt: salt,
            iterations: 1000,
            keyBitLen: 256
        )
        let second = AppleCryptoBridge.shared.pbkdf2HmacSha256(
            password: "passphrase-test",
            salt: salt,
            iterations: 1000,
            keyBitLen: 256
        )
        XCTAssertNotNil(first)
        XCTAssertEqual(first?.size, 32)
        XCTAssertEqual(first.map { Data(kotlinByteArray: $0) }, second.map { Data(kotlinByteArray: $0) })
    }

    func testDialbirdFormatStringAndStringsBridge() throws {
        let bridge = AppleStringsBridge()
        XCTAssertEqual(
            dialbirdFormatString("Synced %1$@ (%2$lld channels)", args: ["TestSource", NSNumber(value: 42)]),
            "Synced TestSource (42 channels)"
        )
        XCTAssertFalse(bridge.string(forKey: "nav_tv_guide").isEmpty)
        XCTAssertTrue(bridge.pluralString(forKey: "sources", count: 3).contains("3"))
    }

    func testPaletteTokensAndUserAgentPresets() throws {
        let tokens = DialbirdPaletteTokens.shared
        XCTAssertFalse(tokens.HybridTvDaylight.isDark)
        XCTAssertTrue(tokens.HybridTvOled.isDark)
        XCTAssertFalse(tokens.ClubhouseLight.isDark)
        XCTAssertTrue(tokens.BroadcastOledDark.isDark)

        let themeLight = DialbirdTheme.resolve(
            mode: .light,
            systemScheme: .dark,
            lightStartMin: 420,
            darkStartMin: 1200,
            isTv: true
        )
        XCTAssertFalse(themeLight.isDark)

        let presets = UserAgentPresets.shared.PRESETS
        XCTAssertGreaterThanOrEqual(presets.count, 3)
        XCTAssertTrue(presets.contains { $0.label == "TiviMate" })
    }

    func testLanBridgeQrMatrixGeneration() throws {
        let matrix = AppleLanBridge.shared.generateQrMatrix(url: "https://192.168.1.50:8443", sizePx: 128)
        XCTAssertNotNil(matrix)
        if let matrix {
            XCTAssertGreaterThan(matrix.width, 0)
            XCTAssertEqual(matrix.width, matrix.height)
            XCTAssertEqual(Int(matrix.bits.size), Int(matrix.width * matrix.height))
        }
    }

    func testContainerAndCountryExcludeModeLifecycle() throws {
        let tmpDb = FileManager.default.temporaryDirectory
            .appendingPathComponent("dialbird_test_\(UUID().uuidString).db")
            .path
        defer { try? FileManager.default.removeItem(atPath: tmpDb) }

        let engine = ApplePlaybackEngine()
        let keychain = AppleKeychainStore(service: "com.dialbird.test.\(UUID().uuidString)")
        let strings = AppleStringsBridge()

        let container = DialbirdAppleContainer(
            dbPath: tmpDb,
            playbackEngine: engine,
            isTvDevice: false,
            appVersion: "3.2.0",
            supportsPip: true,
            deviceModelName: "iPhoneTest",
            keychainStore: keychain,
            dvrDelegate: nil,
            lanBridgeDelegate: AppleLanBridge.shared,
            preferencesSuiteName: nil,
            strings: AppleStringsBridgeFactory.shared.create(delegate: strings),
            sportsBundleJsonLoader: { nil },
            onLocaleChanged: { _ in },
            onClearJellyfinArtworkCache: {},
            onLocalPlaybackActive: { _ in }
        )
        defer { container.dispose() }

        container.store.setCountryFilterMode(mode: .excludeSelected)
        container.store.toggleAllowedCountry(code: "UK")

        let slot = engine.acquireSlot(slotId: 0)
        XCTAssertTrue(slot.ownsCapacityLease())
        XCTAssertGreaterThanOrEqual(engine.recommendedMaxMultiViewSlots(), 2)
        engine.releaseSlot(slotId: 0)
    }
}
