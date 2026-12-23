# Dialbird Apple CI & TestFlight Setup

Dialbird's unified Apple Multiplatform app (**iPhone, iPad, and Apple TV + Top Shelf extension**, `v3.7.0 / 370`) supports both:
- **GitLab Static and Native CI (`.gitlab-ci.yml`):** GitLab runs the static catalog and licensing checks on Linux. Provision a macOS runner tagged `macos-self-hosted` with Xcode, both simulator runtimes, Python 3, and XcodeGen. The native job runs for Apple/KMP changes in merge requests and on the default branch, and for every `v*` tag. The GitLab release job requires the native iOS and tvOS tests to pass. `ENABLE_SELF_HOSTED_MACOS=true` enables optional manual checks on other branches.
- **GitHub Mirror Free macOS Runners (`.github/workflows/apple-ci.yml`):** Automated `macos-15` simulator verification on pushes to `main`, `v*` tags, and PRs touching `apple/**` or `android/core-*` (plus manual `workflow_dispatch`), which compiles `DialbirdCore.xcframework`, runs `Dialbird-iOS` + `Dialbird-tvOS` simulator tests, and uploads to TestFlight when explicitly dispatched with `release_testflight = true`.

## 1. Automated Verification Without Any Secrets
[`.github/workflows/apple-ci.yml`](../.github/workflows/apple-ci.yml) runs `apple-core-and-xcode-test` automatically on `main`, `v*` tags, Apple/KMP PRs, and manual `workflow_dispatch` (with `release_testflight = false`) on `macos-15`:
- Runs Kotlin Multiplatform common + Apple simulator unit tests (`:core-model:allTests`, `:core-player-api:allTests`, `:core-data:iosSimulatorArm64Test`, `:core-data:tvosSimulatorArm64Test`, `:core-vm:iosSimulatorArm64Test`, `:core-vm:tvosSimulatorArm64Test`).
- Links `iosSimulatorArm64` and `tvosSimulatorArm64` with Gradle and Touchlab SKIE, then assembles the debug `DialbirdCore.xcframework` with Xcode. The release framework also includes `iosArm64` and `tvosArm64` for physical devices.
- Generates `Dialbird.xcodeproj` from [project.yml](../apple/project.yml) via `XcodeGen`, fetching `MPVKit` and `AMSMB2`.
- Compiles and runs `Dialbird-iOS` (`DialbirdTests`) and `Dialbird-tvOS` (`DialbirdTVTests`, embedding `DialbirdTopShelf`) on iOS and tvOS Simulators.

## 2. One-Time Apple Developer & App Store Connect Setup (For TestFlight Installs)
1. Sign in to **developer.apple.com** and register:
   - App Group: `group.com.dialbird.app`
   - Primary App ID (iOS + tvOS): `com.dialbird.app` (enable **App Groups** -> attach `group.com.dialbird.app`)
   - Top Shelf Extension App ID (tvOS): `com.dialbird.app.TopShelfExtension` (enable **App Groups** -> attach `group.com.dialbird.app`)
   - **Networking Multicast** (`com.apple.developer.networking.multicast`): apply for this restricted entitlement **only on `com.dialbird.app` (iOS + tvOS)** — never on `com.dialbird.app.TopShelfExtension` (Top Shelf only reads the App Group `UserDefaults` snapshot). Physical iOS 14+ / tvOS 17+ App Store/TestFlight builds require this entitlement for raw UDP broadcast discovery (HDHomeRun, Jellyfin LAN, and TV Quick Clone). `apple-ci.yml` automatically inspects `Dialbird_iOS.mobileprovision` and `Dialbird_tvOS.mobileprovision` during `testflight-release`: when approved it signs with `Dialbird.entitlements` / `DialbirdTV.entitlements`, and if a provisioning profile lacks approval yet it falls back to `Dialbird-NoMulticast.entitlements` / `DialbirdTV-NoMulticast.entitlements` with a CI warning. The chosen file name is written to `DialbirdEntitlementsFile` in the app Info.plist, and builds signed without the entitlement hide "Find servers on my network" in Jellyfin sign-in.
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
- Review and publish the corresponding native source and relink ZIP for the release commit at a publicly accessible HTTPS URL. Use the Apple native inventory in `apple/Dialbird/Resources/Licenses/APPLE-NATIVE-INVENTORY.json`. Include the pinned source trees, release patches, build scripts and configuration for the listed components. Include iOS and tvOS relink inputs and instructions covering replacement of the libraries and a test build for each platform. Test those instructions with the release toolchain before distributing the app.
- Put a `MANIFEST.json` at the ZIP root with the full `app_revision` SHA and the inventory's `packages` and `package_revisions` objects. The `sources` object maps every inventory `source_components` ID to its ZIP entry. The `relink` object has `ios` and `tvos` entries. The `instructions` entry identifies the relink instructions. The `distribution_reviews` object maps each inventory review ID to a public release record. Record the review of the pinned uavs3d terms, including Section V and applicable registration, before supplying the `uavs3d` entry. Each entry has a relative `path` and a lowercase `sha256` for that file. Each source and relink entry can be an archive of files.
- Open **GitHub → Actions → Apple Multiplatform CI & TestFlight → Run workflow** on that commit with `release_testflight = true`, `native_materials_url` and `native_materials_sha256`. The workflow checks the downloaded materials and adds their URL and digest to the in-app licenses. It inspects both signed exports against the approved native inventory and runs App Store Connect validation on both before uploading the verified IPAs. The workflow removes temporary signing credentials on exit.
- Install **TestFlight** from the App Store on iPhone, iPad, and Apple TV to install Dialbird over-the-air.

## 5. Pairing with Windows Desktop Closed-App DVR
1. On your Windows PC, open **Dialbird Desktop -> Settings -> Closed-App DVR & Companion Server** and enable the **LAN DVR Companion Server**.
2. On iPhone, iPad, or Apple TV, open **Settings -> Windows LAN DVR Companion**, tap **Scan Local Network**, verify the pinned TLS SHA-256 fingerprint, and enter the Pairing Secret shown on Windows.
3. Scheduled recordings from any Apple device now run headlessly on Windows (`dialbird-dvr-agent.exe`) even when both Windows UI and Apple apps are closed, and stream back or share via your SMB NAS.
