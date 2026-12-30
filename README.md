<div align="center">
  <img src="android/app-desktop/src/main/packaging/DialbirdDesktop.png" alt="Dialbird logo" width="96" />
  <h1>Dialbird</h1>
  <p>
    <strong>Live TV, program guide, Multi-View and DVR for your own sources</strong><br />
    Android TV · Google TV · Android · Windows · Linux · macOS · iOS · iPadOS · tvOS
  </p>
  <p>
    <a href="https://github.com/ndkjahgagh/dialbird/releases/latest">
      <img src="https://img.shields.io/github/v/release/ndkjahgagh/dialbird?display_name=tag&style=flat-square&color=52d1e8" alt="Latest Release" />
    </a>
    <a href="https://github.com/ndkjahgagh/dialbird/actions/workflows/android.yml">
      <img src="https://img.shields.io/github/actions/workflow/status/ndkjahgagh/dialbird/android.yml?branch=main&style=flat-square&label=Android%20%26%20Desktop%20CI" alt="Android & Desktop CI" />
    </a>
    <a href="https://github.com/ndkjahgagh/dialbird/actions/workflows/apple-ci.yml">
      <img src="https://img.shields.io/github/actions/workflow/status/ndkjahgagh/dialbird/apple-ci.yml?branch=main&style=flat-square&label=Apple%20CI" alt="Apple CI" />
    </a>
    <img src="https://img.shields.io/badge/Languages-7%20(incl.%20Arabic%20RTL)-2563eb?style=flat-square" alt="7 Languages including Arabic RTL" />
    <img src="https://img.shields.io/badge/Media%20Engine-Media3%20%2B%20LGPL%20libmpv-16a34a?style=flat-square" alt="Media3 + LGPL libmpv" />
    <a href="LICENSE">
      <img src="https://img.shields.io/badge/License-Apache--2.0-0ea5e9?style=flat-square" alt="Apache-2.0 License" />
    </a>
  </p>
  <p>
    <a href="#downloads">Downloads</a> ·
    <a href="#screenshots">Screenshots</a> ·
    <a href="#platform-parity">Platforms</a> ·
    <a href="#features">Features</a> ·
    <a href="docs/DEPLOYMENT.md">Build from Source</a>
  </p>
</div>

---

**Dialbird** is an open-source player for live TV and on-demand media. Combine multiple sources in one guide, watch up to four streams at once, and schedule recordings. Sports Hub matches games to the channels in your lineup.

> [!NOTE]
> **Bring your own sources.** Dialbird supplies no channels, playlists, streams or subscriptions. Connect an authorized M3U/M3U8 playlist, XMLTV guide, Xtream or Stalker account, HDHomeRun tuner, [Dispatcharr server](docs/DISPATCHARR.md), Plex or Jellyfin library. **Demo Mode** works without a source.

**Dialbird is free and will never have paywalls.** Multi-View and DVR are included. Your provider’s fees and connection limits still apply.

No Dialbird account or cloud server is required. Playlist import, guide parsing and playback run on the device. The clients use Kotlin Multiplatform, Compose and SwiftUI. Android playback uses Media3 and LGPL libmpv.

---

## Screenshots

Explore these screens in **Demo Mode** without connecting an account. The title cleanup example uses a sample playlist.

<table>
  <tr>
    <td align="center" width="50%">
      <img src="docs/screenshots/home-dark.png" alt="Cinema Glass OLED Dark Home Screen" /><br />
      <strong>Cinema Glass — OLED Dark</strong><br />
      <sub>True-black <code>#000000</code> canvas, Arctic Teal accents, IBM Plex Sans &amp; live channel rails</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/screenshots/home-light.png" alt="Cinema Glass OLED Light Home Screen" /><br />
      <strong>Cinema Glass — OLED Light</strong><br />
      <sub>Cool mist <code>#E2E8EE</code> surface, high-contrast Arctic Teal &amp; WCAG AA contrast targets</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="50%">
      <img src="docs/screenshots/tv-guide.png" alt="TV Guide with Live Preview (OLED Dark)" /><br />
      <strong>TV Guide — OLED Dark</strong><br />
      <sub>Preview-in-Guide card, dedicated playhead track, whole-row TV fit &amp; virtualized EPG</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/screenshots/tv-guide-light.png" alt="TV Guide with Live Preview (OLED Light)" /><br />
      <strong>TV Guide — OLED Light</strong><br />
      <sub>Cool mist <code>#E2E8EE</code> surface with scoped video overlays &amp; full WCAG AA readability</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="50%">
      <img src="docs/screenshots/tv-guide-compact.png" alt="Compact TV Guide Grid" /><br />
      <strong>Compact TV Guide Grid</strong><br />
      <sub>Dense timeline view with focused summary bar &amp; edge-to-edge D-pad navigation</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/screenshots/library.png" alt="On-Demand Library — Plex, Jellyfin, Downloads" /><br />
      <strong>On-Demand &amp; Library</strong><br />
      <sub>Themed Plex PIN/QR sign-in, Jellyfin &amp; SMB setup, IPTV VOD &amp; offline downloads</sub>
    </td>
  </tr>
  <tr>
    <td align="center" width="50%">
      <img src="docs/screenshots/onboarding.png" alt="7-Language First-Run Onboarding & Demo Mode" /><br />
      <strong>7-Language Onboarding &amp; Demo Mode</strong><br />
      <sub>Instant language switching (incl. Arabic RTL), guided DMA/sports setup &amp; one-tap demo</sub>
    </td>
    <td align="center" width="50%">
      <img src="docs/screenshots/channel-title-cleanup.png" alt="Channel title cleanup preview showing US| ESPN HD (HEVC) [VIP] displayed as ESPN" /><br />
      <strong>Channel Filter &amp; Title Cleanup</strong><br />
      <sub>Preview a shorter display name, keep country tags or edit the list of words to hide.</sub>
    </td>
  </tr>
</table>

---

### What changed in v3.9.1

`v3.9.1` (`versionCode 394`, Room schema `v22`) delivers major playlist/EPG sync and Compose/SwiftUI responsiveness gains, Android Family Library and local Demo Mode support, Auto-DVR rule tracking, Smart Filter and SMB chase-play hardening, Apple timeline/Top Shelf parity, Linux/macOS desktop packaging improvements, and a full pre-release security, playback, and LGPL packaging remediation pass. If you update from `3.9.0` or earlier, export a backup first, because older releases cannot open an upgraded Room `v22` database. [Read the release notes](https://github.com/ndkjahgagh/dialbird/releases/tag/v3.9.1).

### Playlist groups and channel titles

Choose groups before importing and clear a saved selection even when the provider's group list fails to load. In **Settings → Channel Filter & Title Cleanup → Clean Up Channel Titles**, `VIP - ESPN 4K` becomes `ESPN`, while `BBC One +1 [HEVC]` keeps its time shift. The cleaner preserves the original title, stream identity and guide mapping. Turn it off to restore provider names without importing again.

## Downloads

[Latest release and SHA-256 checksums](https://github.com/ndkjahgagh/dialbird/releases/latest) · [Changelog](CHANGELOG.md)

| Platform | Package | Notes / Quick Install |
| :--- | :--- | :--- |
| **Android TV / Google TV / Android (64-bit)** | [`dialbird-release-arm64-v8a.apk`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/dialbird-release-arm64-v8a.apk) | **Recommended** for modern phones, tablets, Nvidia Shield, Chromecast w/ Google TV & Android 10+ devices |
| **Android TV / Fire TV (32-bit)** | [`dialbird-release-armeabi-v7a.apk`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/dialbird-release-armeabi-v7a.apk) | Requires Android 10 (API 29) or later. For Fire OS 7, use the preview below. |
| **Android Universal** | [`dialbird-release.apk`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/dialbird-release.apk) | Combined `arm64-v8a` + `armeabi-v7a` APK if unsure of device ABI |
| **Fire TV Cube (3rd gen) · Fire OS 7** | [Download the 32-bit Android 9 preview](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/Dialbird-3.9.1-Fire-TV-Cube-armeabi-v7a.apk) | This separate preview supports Fire OS 7 (API 28). Physical Cube testing is still pending. |
| **Windows x64 (Portable)** | [`DialbirdDesktop-3.9.1-windows-x86_64-portable.zip`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/DialbirdDesktop-3.9.1-windows-x86_64-portable.zip) | Unsigned portable build for Windows 10/11 — extract anywhere and launch `DialbirdDesktop.exe` (includes bundled JDK 17 runtime, DVR agent & LGPL `libmpv-2.dll`) |
| **Linux x64 (Debian / Ubuntu)** | [`dialbird-desktop_3.9.1-1_amd64.deb`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/dialbird-desktop_3.9.1-1_amd64.deb) | Ubuntu 22.04+ / Debian 12+ (`GLIBC <= 2.35`): `sudo apt install ./dialbird-desktop_3.9.1-1_amd64.deb` |
| **Linux x64 (Fedora / RHEL / openSUSE)** | [`dialbird-desktop-3.9.1-1.x86_64.rpm`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/dialbird-desktop-3.9.1-1.x86_64.rpm) | `sudo dnf install ./dialbird-desktop-3.9.1-1.x86_64.rpm` |
| **Linux x64 (Portable)** | [`DialbirdDesktop-3.9.1-linux-x86_64-portable.tar.gz`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/DialbirdDesktop-3.9.1-linux-x86_64-portable.tar.gz) | Extract & run `./DialbirdDesktop/bin/DialbirdDesktop` |
| **macOS Desktop (Apple Silicon)** | Source-only build (`:app-desktop`) | No pre-built macOS binary is currently distributed. The bundled SQLite driver requires Apple Silicon. Build on macOS with ARM64 JDK 17 + an **LGPL-only** `libmpv`/`FFmpeg` prefix (`-Dgpl=false`, staged in `macos/.tools/mpv-lgpl` or passed via `-Pdialbird.mpv.dir=<dir>` / `DIALBIRD_MPV_DIR`), then run `./gradlew :app-desktop:packageDmg`. *(Stock Homebrew `mpv` links GPL FFmpeg/x264/x265 and is refused by Dialbird's LGPL preflight.)* |
| **Apple (`iOS`, `iPadOS`, `tvOS`)** | Native SwiftUI (`apple/`) | Build via `xcodegen generate` in `apple/` or GitHub Actions TestFlight workflow (see [docs/APPLE_CLOUD_CI_SETUP.md](docs/APPLE_CLOUD_CI_SETUP.md)) |

> **LGPL Corresponding Sources:** Companion LGPL source & relink archives ([`DialbirdDesktop-3.9.1-windows-x86_64-lgpl-sources.zip`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/DialbirdDesktop-3.9.1-windows-x86_64-lgpl-sources.zip) and [`DialbirdDesktop-3.9.1-linux-x86_64-lgpl-sources.zip`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.9.1/DialbirdDesktop-3.9.1-linux-x86_64-lgpl-sources.zip)) are published alongside every Windows and Linux binary release, with SHA-256 checksums listed in the [v3.9.1 release notes](https://github.com/ndkjahgagh/dialbird/releases/tag/v3.9.1). Android packages embed `ANDROID-NATIVE-INVENTORY.json` and `ANDROID-NATIVE-SOURCE-OFFER.txt` pinning `kunai974/libmpv-android-lgpl` (`aar-0.41.0-3`).

---

## Platform Parity

| Capability | Android TV & Mobile | Windows / Linux / macOS Desktop | Apple (`iOS`, `iPadOS`, `tvOS`) |
| :--- | :---: | :---: | :---: |
| **Sources:** M3U/M3U8, XMLTV, Xtream, Stalker, HDHomeRun, Dispatcharr | Full | Full | Full |
| **On-Demand:** Plex (incl. Collections, Watch History, Trickplay, Intro/Credits Skip), Jellyfin, IPTV VOD | Full | Full | Full |
| **Playback Engine:** Hardware/Software Decode, HDR Detection, AFR, Live Timeshift, Audio Boost (`100–200%`) | Media3 + LGPL `libmpv` | LGPL `libmpv` (native + GL) | AVPlayer + LGPL `libmpv` |
| **Multi-View:** `2-Split`, `2x2`, `1+3`, Picture-in-Picture (PiP), Presets & Budget Policy | Full | Full | Full |
| **DVR & Storage:** Scheduled/Auto-DVR, Commercial Skip (SCTE-35), Chase-Play, Shared SMB2/3 NAS Index | Local / SAF / SMB NAS | Local / SMB NAS + Background DVR Agent | SMB NAS + LAN DVR Companion |
| **Personalization:** 7 Languages (incl. Arabic RTL), Cinema Glass (OLED Dark / Light + Auto), Household Profiles & Parental PIN | Full | Full (DPAPI / Keychain) | Full (Keychain) |
| **Zero-Friction Setup:** Built-in Demo Mode, Encrypted LAN QR Editor & TV-to-TV Quick Clone | Full | Full | Full |

---

## Features

- **Sources in one guide.** Choose the groups to import, add extra XMLTV feeds, rename or regroup channels, fix guide matches by hand and assign backup feeds. Playlists and guides refresh in the background every 2 to 24 hours.
- **TV Guide.** Preview a channel inside the guide, jump to a date, save searches and set reminders. Catch-up plays past programs where your provider offers it.
- **Playback.** Hardware or software decoding, HDR details and stream statistics, frame rate matching, rewind of up to 2 minutes on live TV, audio boost to 200%, caption styles and sync offsets.
- **Multi-View.** Two to four streams or picture-in-picture, with saved presets and sound from the tile you choose.
- **Sports Hub.** Scores for 13 leagues, 166 teams to follow, games matched to your channels, and replays. No team is followed until you choose one.
- **Recording.** Record from the player, the guide, a repeating schedule, or rules for teams, keywords and shows. Save to the device, a USB or SD folder on Android, or a network drive that every Dialbird device can play from. Watch while recording, skip commercials marked in the stream, and switch to a backup feed if the first one drops.
- **Desktop recording agent.** Records on Windows, Linux and macOS while the app is closed, and records for iPhone, iPad and Apple TV on the same network.
- **On demand.** Plex, Jellyfin and provider movies and series, with resume, intro and credit skipping, and offline downloads.
- **Parental controls and profiles.** A PIN with optional biometric unlock, limits by channel, group and rating, blocked adult content, a Kids Mode, and separate watch history for each profile. Dialbird locks again when idle or in the background.
- **Setup from a phone.** Scan a QR code to paste a playlist from a phone or computer, or copy the setup from another TV on your network. Both use a PIN and encrypted local connections.
- **Backup and sync.** Export settings to a file, with accounts included only if you set a passphrase. Sync between devices through your own network drive or WebDAV server.
- **Languages and accessibility.** English, Spanish, French, Brazilian Portuguese, Simplified Chinese, Hindi and Arabic with a right-to-left layout. Light and dark themes, remote and keyboard navigation, and screen reader support.
- **Casting.** Android phones and tablets can cast to Chromecast.
- **Privacy.** No ads, analytics or tracking. Account details are encrypted on the device.

### Updating devices that sync

Update every device that shares a sync file before the first sync with a new version. This version reads User Sync schemas 1 through 3 and writes schema 3, which older versions reject. Keep a copy of the previous file if you may need to go back.

Configure the same provider and account on each device. Dialbird matches separately added sources and channels, and skips a match that is ambiguous. A sync file does not set up a playlist on a new device.

---

## License & Code Signing

- **License:** Dialbird is licensed under the [Apache License, Version 2.0](LICENSE). Dynamically loaded `libmpv` and companion media libraries remain under their respective LGPL-2.1+ / LGPL-3.0+ licenses with corresponding source archives published alongside every Windows and Linux release.
- **Windows signing.** The v3.9.1 portable ZIP is unsigned. The [Windows workflow](.github/workflows/windows-signpath-release.yml) supports optional signing through [SignPath](https://signpath.io/). See the [signing policy](CODE_SIGNING_POLICY.md) for signed builds.

### Documentation

- [LICENSE](LICENSE) — Apache License 2.0
- [CODE_SIGNING_POLICY.md](CODE_SIGNING_POLICY.md) — Windows code signing & provenance policy (SignPath Foundation)
- [CHANGELOG.md](CHANGELOG.md) — full version history & `v3.9.1` release notes
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — module map and system architecture
- [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) — building from source, signing and release checks
- [docs/DISPATCHARR.md](docs/DISPATCHARR.md) — Dispatcharr setup and troubleshooting
- [docs/APPLE_CLOUD_CI_SETUP.md](docs/APPLE_CLOUD_CI_SETUP.md) — Apple iOS/tvOS CI & TestFlight setup
- [docs/PLAY_STORE_SUBMISSION.md](docs/PLAY_STORE_SUBMISSION.md) — Play Store listing copy & Data Safety guide
