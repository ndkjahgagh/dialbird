# Code Signing Policy

Free code signing provided by [SignPath.io](https://signpath.io/), certificate by [SignPath Foundation](https://signpath.org/).

## Signed Artifacts

Official Windows x64 releases of **Dialbird** distributed via [GitHub Releases](https://github.com/ndkjahgagh/dialbird/releases) are signed through SignPath Foundation:

- `DialbirdDesktop-<version>-windows-x86_64-portable.zip` — Authenticode signatures applied to `DialbirdDesktop/DialbirdDesktop.exe` and `DialbirdDesktop/dialbird-dvr-agent.exe` (bundled LGPL `libmpv-2.dll` and trimmed JDK 17 runtime remain unmodified for LGPL relinking compliance).
- `DialbirdDesktop-<version>-windows-x86_64.msix` — Authenticode-signed Windows MSIX installer package.

## Build and Signing Process

- **Clean-Room Automation:** All signed Windows release artifacts are built exclusively on GitHub-hosted `windows-latest` runners via [`.github/workflows/windows-signpath-release.yml`](.github/workflows/windows-signpath-release.yml) directly from the public source repository (`https://github.com/ndkjahgagh/dialbird`).
- **Pinned Native Dependencies & Verification:** The dynamically loaded LGPL-only `libmpv-2.dll` is fetched from its pinned upstream release (`zhongfly/mpv-winbuild`) and verified against its exact SHA-256 recorded in [`android/app-desktop/src/main/resources/licenses/WINDOWS-NATIVE-INVENTORY.json`](android/app-desktop/src/main/resources/licenses/WINDOWS-NATIVE-INVENTORY.json). Every staged package passes `windows/scripts/verify_windows_lgpl_release.py` and `android/scripts/verify-release-media.py` before signing.
- **Provenance & HSM Key Security:** SignPath verifies that unsigned artifacts originate directly from the trusted GitHub Actions workflow before signing inside SignPath Foundation's Hardware Security Module (HSM). Project maintainers never have direct access to the private signing key.

## Team Roles

Multi-factor authentication (MFA) is enforced on both GitHub and SignPath accounts:

- **Committers and Reviewers:** `@ndkjahgagh` — responsible for code development and reviewing external pull requests prior to merge.
- **Approvers:** `@ndkjahgagh` — responsible for reviewing and approving release signing requests in SignPath.

## Privacy Policy

Dialbird is a 100% standalone media player operated with **zero telemetry, zero analytics, zero advertising SDKs, and zero Dialbird-operated cloud servers**. All playlists, EPG data, credentials, household profiles, recordings, and playback state remain strictly local on the user's device or on user-configured self-hosted servers (such as Plex, Jellyfin, Dispatcharr, HDHomeRun, or LAN SMB NAS).

## Verifying Signatures and Checksums

On Windows, verify any official signed executable or MSIX before running it:

1. Right-click the file (`DialbirdDesktop.exe`, `dialbird-dvr-agent.exe`, or `DialbirdDesktop-<version>-windows-x86_64.msix`) → **Properties** → **Digital Signatures**, and confirm **SignPath Foundation** is listed as the signer.
2. Or run PowerShell:
   ```powershell
   Get-AuthenticodeSignature .\DialbirdDesktop.exe | Format-List Status, SignerCertificate, TimeStamperCertificate
   Get-FileHash -Algorithm SHA256 .\DialbirdDesktop-<version>-windows-x86_64-portable.zip
   ```
3. Compare the SHA-256 hash against the checksum table published in the corresponding [GitHub Release](https://github.com/ndkjahgagh/dialbird/releases).

## Reporting Issues

If you suspect tampering, a security vulnerability, or an unauthorized binary, please report it immediately via [GitHub Security Advisories](https://github.com/ndkjahgagh/dialbird/security/advisories) or open an issue at https://github.com/ndkjahgagh/dialbird/issues.
