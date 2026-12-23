# Code Signing Policy

The [v3.6.5 release](https://github.com/ndkjahgagh/dialbird/releases/tag/v3.6.5) includes an **unsigned Windows x64 portable ZIP**. Its SHA-256 checksum is in the release notes. This release does not include an MSIX installer.

## Signed Artifacts

When the optional signing job runs, [SignPath.io](https://signpath.io/) provides free code signing with a certificate from [SignPath Foundation](https://signpath.org/). Check the release notes to see which packages were signed.

- `DialbirdDesktop-<version>-windows-x86_64-portable.zip` — Authenticode signatures applied to `DialbirdDesktop/DialbirdDesktop.exe` and `DialbirdDesktop/dialbird-dvr-agent.exe` (bundled LGPL `libmpv-2.dll` and trimmed JDK 17 runtime remain unmodified for LGPL relinking compliance).
- `DialbirdDesktop-<version>-windows-x86_64.msix` — Authenticode-signed Windows MSIX installer package, with inner `DialbirdDesktop.exe` and `dialbird-dvr-agent.exe` also Authenticode-signed.
- `SHA256SUMS-windows.txt` — SHA-256 checksum manifest covering the signed Portable ZIP, signed MSIX, and matching `DialbirdDesktop-<version>-windows-x86_64-lgpl-sources.zip` companion source archive.

## Build and Signing Process

- **Clean-Room Automation & Job Separation:** All signed Windows release artifacts are built exclusively on GitHub-hosted `windows-latest` runners via [`.github/workflows/windows-signpath-release.yml`](.github/workflows/windows-signpath-release.yml) directly from a validated semantic release tag (`vX.Y.Z`) whose commit is on `main` and matches `dialbirdVersionName` in `android/gradle.properties`. The `build` job runs with read-only `contents: read`, `persist-credentials: false`, and Gradle caching disabled; signing and release publication run in a separate `sign-and-publish` job guarded by the `signpath-release` GitHub environment.
- **Pinned Native Dependencies & Verification:** The dynamically loaded LGPL-only `libmpv-2.dll` is fetched from its pinned upstream release (`zhongfly/mpv-winbuild`) and verified against its exact SHA-256 recorded in [`android/app-desktop/src/main/resources/licenses/WINDOWS-NATIVE-INVENTORY.json`](android/app-desktop/src/main/resources/licenses/WINDOWS-NATIVE-INVENTORY.json). Every staged package passes `windows/scripts/verify_windows_lgpl_release.py` and `android/scripts/verify-release-media.py` before signing.
- **Provenance & HSM Key Security:** SignPath verifies that unsigned artifacts originate directly from the trusted GitHub Actions workflow before signing inside SignPath Foundation's Hardware Security Module (HSM). Project maintainers never have direct access to the private signing key.

## Team Roles

Multi-factor authentication (MFA) is enforced on both GitHub and SignPath accounts:

- **Committers and Reviewers:** `@ndkjahgagh` — responsible for code development and reviewing external pull requests prior to merge.
- **Approvers:** `@ndkjahgagh` — responsible for reviewing and approving release signing requests in SignPath.

## Privacy Policy

Dialbird has **no Dialbird-operated user-data cloud servers, no advertising SDKs, and no built-in Dialbird analytics**. Your playlists, EPG data, credentials, household profiles, recordings, and playback state remain on your device or on servers you explicitly configure (such as Plex, Jellyfin, Dispatcharr, HDHomeRun, or a LAN SMB NAS).

Certain optional or on-demand features connect directly from your device to third-party services (matching the in-app privacy disclosure in `android/shared-ui/src/commonMain/composeResources/values/strings.xml`):

- **Sports scoreboards and standings:** Public ESPN scoreboard/standings endpoints when Sports Hub or live score overlays are enabled.
- **Metadata and intro markers:** User-configured TMDB API keys and optional IntroDB intro-marker lookups when enabled.
- **Optional DNS-over-HTTPS (DoH):** User-selected public DoH resolvers when enabled in Network settings.
- **Google Cast (Android phones/tablets only):** Optional Google Cast SDK initialized only when you tap Cast on a handheld Android device (subject to Google's privacy policy). Not bundled on Windows, Linux, macOS, or Apple platforms.
- **Opt-in feedback:** Sent only when you explicitly choose to submit feedback.

## Verifying Signatures and Checksums

On Windows, verify any official signed executable or MSIX before running it:

1. Right-click the file (`DialbirdDesktop.exe`, `dialbird-dvr-agent.exe`, or `DialbirdDesktop-<version>-windows-x86_64.msix`) → **Properties** → **Digital Signatures**, and confirm **SignPath Foundation** is listed as the signer.
2. Or run PowerShell:
   ```powershell
   Get-AuthenticodeSignature .\DialbirdDesktop.exe | Format-List Status, SignerCertificate, TimeStamperCertificate
   Get-FileHash -Algorithm SHA256 .\DialbirdDesktop-<version>-windows-x86_64-portable.zip
   ```
3. Compare the SHA-256 hash with the one in the [release notes](https://github.com/ndkjahgagh/dialbird/releases) or the corresponding signed build’s `SHA256SUMS-windows.txt` manifest.

## Reporting Issues

If you suspect tampering, a security vulnerability, or an unauthorized binary, please report it immediately via [GitHub Security Advisories](https://github.com/ndkjahgagh/dialbird/security/advisories) or open an issue at https://github.com/ndkjahgagh/dialbird/issues.
