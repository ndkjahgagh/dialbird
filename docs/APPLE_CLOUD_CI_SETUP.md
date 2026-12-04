# Dialbird Apple Cloud CI & TestFlight Setup (Zero Local Mac Required)

Dialbird's unified Apple Multiplatform app (**iPhone, iPad, and Apple TV + Top Shelf extension**) builds, runs unit tests, archives `.ipa` bundles, and uploads directly to **TestFlight** using GitHub Actions `macos-15` runners — no local Mac or Xcode installation is required.

## 1. What Runs Automatically Without Any Secrets
Every push or pull request touching `apple/`, `android/core-*`, or `.github/workflows/apple-ci.yml` executes the `apple-core-and-xcode-test` job on `macos-15`:
- Runs Kotlin Multiplatform common + Apple simulator unit tests (`:core-model:allTests`, `:core-player-api:allTests`, `:core-data:iosSimulatorArm64Test`, `:core-data:tvosSimulatorArm64Test`, `:core-vm:iosSimulatorArm64Test`, `:core-vm:tvosSimulatorArm64Test`).
- Assembles `DialbirdCore.xcframework` via Gradle + Touchlab SKIE (`iosArm64`, `iosSimulatorArm64`, `tvosArm64`, `tvosSimulatorArm64`).
- Generates `Dialbird.xcodeproj` from [project.yml](../apple/project.yml) via `XcodeGen`, fetching `MPVKit` and `AMSMB2`.
- Compiles and runs `Dialbird-iOS` (`DialbirdTests`) and `Dialbird-tvOS` (`DialbirdTVTests`, embedding `DialbirdTopShelf`) on iOS and tvOS Simulators.

## 2. One-Time Apple Developer & App Store Connect Setup (For TestFlight Installs)
1. Sign in to **developer.apple.com** and register:
   - App Group: `group.com.dialbird.app`
   - Primary App ID (iOS + tvOS): `com.dialbird.app` (enable **App Groups** -> attach `group.com.dialbird.app`)
   - Top Shelf Extension App ID (tvOS): `com.dialbird.app.TopShelfExtension` (enable **App Groups** -> attach `group.com.dialbird.app`)
   - Optional (recommended once approved by Apple): apply for the restricted **Networking Multicast** (`com.apple.developer.networking.multicast`) entitlement for both bundle IDs so LAN UDP SSDP/HDHomeRun discovery works reliably on iOS 17+/tvOS 17+ App Store builds.
2. In **App Store Connect**:
   - Create one app record matching bundle ID `com.dialbird.app` (supports iOS, iPadOS, and tvOS under the same Apple app record).
   - Generate an **App Store Connect API Key** (`App Manager` role) and note its **Key ID**, **Issuer ID**, and download the `.p8` file.
3. Generate an **Apple Distribution** `.p12` certificate and **App Store** provisioning profiles for `com.dialbird.app` (iOS), `com.dialbird.app` (tvOS), and `com.dialbird.app.TopShelfExtension` (tvOS).

## 3. GitHub Repository Secrets Required for `testflight-release`
Add these under **GitHub Repository -> Settings -> Secrets and variables -> Actions**:

| Secret | Description |
| --- | --- |
| `APPLE_TEAM_ID` | Your 10-character Apple Developer Team ID |
| `ASC_KEY_ID` | App Store Connect API Key ID |
| `ASC_ISSUER_ID` | App Store Connect Issuer UUID |
| `ASC_KEY_BASE64` | Base64-encoded contents of `AuthKey_<KEY_ID>.p8` |
| `APPLE_DIST_CERT_P12_BASE64` | Base64-encoded Apple Distribution `.p12` certificate |
| `APPLE_DIST_CERT_PASSWORD` | Password used to export the `.p12` file |
| `APPLE_PROFILE_IOS_BASE64` | Base64-encoded iOS App Store `.mobileprovision` for `com.dialbird.app` |
| `APPLE_PROFILE_TVOS_BASE64` | Base64-encoded tvOS App Store `.mobileprovision` for `com.dialbird.app` |
| `APPLE_PROFILE_TOPSHELF_BASE64` | Base64-encoded tvOS App Store `.mobileprovision` for `com.dialbird.app.TopShelfExtension` |

## 4. Publishing a TestFlight Build
- Either push a tag `v*` (e.g., `v3.2.0-apple1`) OR open **GitHub -> Actions -> Apple Multiplatform CI & TestFlight -> Run workflow** with `release_testflight = true`.
- Install **TestFlight** from the App Store on iPhone, iPad, and Apple TV to install Dialbird over-the-air.

## 5. Pairing with Windows Desktop Closed-App DVR
1. On your Windows PC, open **Dialbird Desktop -> Settings -> Closed-App DVR & Companion Server** and enable the **LAN DVR Companion Server**.
2. On iPhone, iPad, or Apple TV, open **Settings -> Windows LAN DVR Companion**, tap **Scan Local Network**, verify the pinned TLS SHA-256 fingerprint, and enter the Pairing Secret shown on Windows.
3. Scheduled recordings from any Apple device now run headlessly on Windows (`dialbird-dvr-agent.exe`) even when both Windows UI and Apple apps are closed, and stream back or share via your SMB NAS.
