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
    <a href="#downloads-v364">Downloads</a> ·
    <a href="#screenshots">Screenshots</a> ·
    <a href="#platform-parity">Platforms</a> ·
    <a href="#key-features-v364">Features</a> ·
    <a href="#recording-auto-dvr-commercial-skip--whole-home-nas-library">DVR &amp; NAS</a> ·
    <a href="#build--release-output">Build from Source</a>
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

### What changed in v3.6.6

Set up repeating recordings by channel, days and time. Team rules skip guide filler and local news, and live channel changes on Android can keep the decoder running. Public streams in the mpv engine can no longer be redirected to devices on your home network. The first launch upgrades the local database, and 3.6.5 cannot open it afterwards, so export a backup before updating. [Read the release notes](https://github.com/ndkjahgagh/dialbird/releases/tag/v3.6.6).

### Playlist groups and channel titles

Choose groups before importing and clear a saved selection even when the provider's group list fails to load. In **Settings → Channel Filter & Title Cleanup → Clean Up Channel Titles**, `VIP - ESPN 4K` becomes `ESPN`, while `BBC One +1 [HEVC]` keeps its time shift. The cleaner preserves the original title, stream identity and guide mapping. Turn it off to restore provider names without importing again.

## Downloads (`v3.6.6`)

[Latest release and SHA-256 checksums](https://github.com/ndkjahgagh/dialbird/releases/latest) · [Changelog](CHANGELOG.md)

| Platform | Package | Notes / Quick Install |
| :--- | :--- | :--- |
| **Android TV / Google TV / Android (64-bit)** | [`dialbird-release-arm64-v8a.apk`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/dialbird-release-arm64-v8a.apk) | **Recommended** for modern phones, tablets, Nvidia Shield, Chromecast w/ Google TV & Android 10+ devices |
| **Android TV / Fire TV (32-bit)** | [`dialbird-release-armeabi-v7a.apk`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/dialbird-release-armeabi-v7a.apk) | Requires Android 10 (API 29) or later. For Fire OS 7, use the preview below. |
| **Android Universal** | [`dialbird-release.apk`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/dialbird-release.apk) | Combined `arm64-v8a` + `armeabi-v7a` APK if unsure of device ABI |
| **Fire TV Cube (3rd gen) · Fire OS 7** | [Download the 32-bit Android 9 preview](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/Dialbird-3.6.6-Fire-TV-Cube-armeabi-v7a.apk) | This separate preview supports Fire OS 7 (API 28). Physical Cube testing is still pending. |
| **Windows x64 (Portable)** | [`DialbirdDesktop-3.6.6-windows-x86_64-portable.zip`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/DialbirdDesktop-3.6.6-windows-x86_64-portable.zip) | Unsigned portable build for Windows 10/11 — extract anywhere and launch `DialbirdDesktop.exe` (includes bundled JDK 17 runtime, DVR agent & LGPL `libmpv-2.dll`) |
| **Linux x64 (Debian / Ubuntu)** | [`dialbird-desktop_3.6.6-1_amd64.deb`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/dialbird-desktop_3.6.6-1_amd64.deb) | Ubuntu 22.04+ / Debian 12+ (`GLIBC <= 2.35`): `sudo apt install ./dialbird-desktop_3.6.6-1_amd64.deb` |
| **Linux x64 (Fedora / RHEL / openSUSE)** | [`dialbird-desktop-3.6.6-1.x86_64.rpm`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/dialbird-desktop-3.6.6-1.x86_64.rpm) | `sudo dnf install ./dialbird-desktop-3.6.6-1.x86_64.rpm` |
| **Linux x64 (Portable)** | [`DialbirdDesktop-3.6.6-linux-x86_64-portable.tar.gz`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/DialbirdDesktop-3.6.6-linux-x86_64-portable.tar.gz) | Extract & run `./DialbirdDesktop/bin/DialbirdDesktop` |
| **macOS Desktop** | Source-only build (`:app-desktop`) | No pre-built macOS binary is currently distributed. Build on macOS with JDK 17 + an **LGPL-only** `libmpv`/`FFmpeg` prefix (`-Dgpl=false`, staged in `macos/.tools/mpv-lgpl` or passed via `-Pdialbird.mpv.dir=<dir>` / `DIALBIRD_MPV_DIR`), then run `./gradlew :app-desktop:packageDmg`. *(Stock Homebrew `mpv` links GPL FFmpeg/x264/x265 and is refused by Dialbird's LGPL preflight.)* |
| **Apple (`iOS`, `iPadOS`, `tvOS`)** | Native SwiftUI (`apple/`) | Build via `xcodegen generate` in `apple/` or GitHub Actions TestFlight workflow (see [docs/APPLE_CLOUD_CI_SETUP.md](docs/APPLE_CLOUD_CI_SETUP.md)) |

> **LGPL Corresponding Sources:** Companion LGPL source & relink archives ([`DialbirdDesktop-3.6.6-windows-x86_64-lgpl-sources.zip`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/DialbirdDesktop-3.6.6-windows-x86_64-lgpl-sources.zip) and [`DialbirdDesktop-3.6.6-linux-x86_64-lgpl-sources.zip`](https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.6/DialbirdDesktop-3.6.6-linux-x86_64-lgpl-sources.zip)) are published alongside every Windows and Linux binary release, with SHA-256 checksums listed in the [v3.6.6 release notes](https://github.com/ndkjahgagh/dialbird/releases/tag/v3.6.6). Android packages embed `ANDROID-NATIVE-INVENTORY.json` and `ANDROID-NATIVE-SOURCE-OFFER.txt` pinning `kunai974/libmpv-android-lgpl` (`aar-0.41.0-3`).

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

## Key Features (`v3.6.6`)

- **100% Standalone Multi-Source Ingestion**
  - **M3U / M3U8** from a remote URL or local file, with **Extra XMLTV EPG** feeds.
  - **Xtream Codes** (`player_api.php`, with optional custom XMLTV override).
  - **Stalker Portal** (HTTPS portal URL + MAC authentication, live channels, EPG & VOD).
  - **HDHomeRun OTA network tuner**: LAN UDP discovery, `/discover.json` and `/lineup.json`, automatic DRM channel skip, private-LAN enforcement, and custom `host[:port][/path]` bases.
  - **Dispatcharr**: single source of truth for channel numbers, names, groups, logos, order, guide mapping, stream failover, and connection budget (`TunerCount`). See [docs/DISPATCHARR.md](docs/DISPATCHARR.md).
  - **Playlist and guide sync.** Dialbird uses HTTP conditional requests, selective channel imports and scheduled refreshes every 2–24 hours. Room schema `v18` uses `channels_staging` and `epg_programs_staging` for atomic catalog updates.
  - **Handheld-Only Google Chromecast:** casts from Android phones and tablets to Google Default Media Receiver with Xtream `.ts` → `.m3u8` adaptation, hardware volume routing, and 1-connection quota handoff (never initialized on TVs).
  - **Privacy & Security First:** Credentials encrypted on-device (Android Keystore AES-256, Windows DPAPI, Apple/macOS Keychain, plus `StreamFieldCipher`). Strict per-source private-LAN / SSRF / DNS-rebinding origin fencing (`OriginZonePolicy`). Zero ads, zero analytics SDKs, zero tracking.
- **Unified 7 Languages & Full Arabic RTL**
  - Complete native localization in **English (`en`)**, **Español (`es`)**, **Français (`fr`)**, **Português (Brasil) (`pt-BR`)**, **简体中文 (`zh-CN`)**, **हिन्दी (`hi`)**, and **العربية (`ar`)** (full RTL layout mirroring + Western `0–9` numerals).
  - Switch instantly from Onboarding Step 1, Settings → Appearance, or Android 13+ per-app language settings — including a 7-language LAN QR setup web UI.
- **Cinema Glass Design System (OLED Dark &amp; Light)**
  - Unified Arctic Teal + IBM Plex Sans interface with **OLED Dark** (`#000000` true-black canvas), **OLED Light** (`#E2E8EE` cool mist canvas), **Follow System** (default on new installs), and **Scheduled Light / Dark** switching, plus dark-only video playback overlays in both modes.
  - Engineered to WCAG AA text contrast and `>= 3.0:1` non-text contrast targets.
- **First-Run Personalization, LAN QR Setup & TV-to-TV Quick Clone**
  - Guided onboarding across **49 US DMAs in 6 regions**, **13 sports leagues**, and **166 ESPN-backed teams** (starting with **0 pre-enabled teams**).
  - **QR / Phone Setup** (`LanOnboardingServer`): paste playlists from a phone or laptop keyboard over certificate-pinned local HTTPS with an ephemeral PIN and brute-force limiter.
  - **TV-to-TV Quick LAN Clone ("Easy Setup")**: opt in from Settings → **Share to Another TV** / **Import from Another TV** over certificate-fingerprint-pinned local HTTPS + 6-digit PIN + LAN UDP discovery (port `49812`).
- **Live TV, Catch-Up, Sports Replays & On-Demand**
  - Built around **Live TV**, **EPG Catch-Up**, and **Sports Game Replays** (`SportsReplayFilter`).
  - **On-Demand & Library** integrates your own **Plex** Media Server (with `plex.tv` PIN/QR sign-in, Collections, Watch History, Trickplay seek previews, Intro/Credits auto-skip, and smart offline downloads), your own **Jellyfin** server, and optional **IPTV provider Movies & Series** (Xtream, Stalker, M3U VOD).
  - Smart channel categorization (`Local TV`, `Regional TV`, Sports, News, Kids, etc.), custom renames/groups, manual EPG mapping, and explicit **Backup Failover Feed** assignment for live playback and mid-recording failover.
- **Live Sports Center & Multi-View**
  - ESPN scoreboard sync across 13 leagues, date-aware Sports Replay matching, `FeedHealthStore` + `FailoverCircuitBreaker`, Android TV Home "Watch Next", and opt-in in-player score alert pills.
  - **Multi-View** (`2-Split`, `2x2`, `1+3`, and **Picture-in-Picture**) with saved presets, per-tile audio isolation, software-decoder override support, and `MultiViewBudgetPolicy`.
- **Broadcast-Grade Playback Engine & Live Timeshift**
  - **HDR Format Detection:** real-time **Stats for Nerds** overlay (`Dolby Vision`, `HDR10+`, `HDR10`, `HLG`, `SDR`, resolution, codec, bitrate, FPS, buffer health) plus verified stream quality badges.
  - **True Auto Frame Rate (AFR):** `Off`, `Seamless Only`, and `Always Match` display mode switching on Android TV, Windows Desktop, and Apple TV (`tvOS`).
  - **In-Memory Live Timeshift (`0 / 30s / 2m`):** bounded live back-buffer with `-MM:SS` behind-live badge, `-15s/+15s` scrubbing, and one-tap **Jump to Live** (HLS & MPEG-TS).
  - **Audio Boost (`100–200%`), Captions & Routing:** system & custom caption styles, live caption/audio sync offsets, `Auto` / `HDMI Passthrough` / `Software PCM`, Stereo Downmix, hardware/software codec preference, and Tunneled Playback (Android TV).
  - **Accessibility, TV Remotes & Desktop Controls:** TV `focusRestorer()`, 5% overscan margins, customizable TV remote key bindings, TV Voice Search, Windows Java Access Bridge (`jdk.accessibility`) screen-reader support, hardware media keys + Windows SMTC flyout, and system tray support.
- **TV Guide, Reminders & Encrypted Portable Backup**
  - Virtualized EPG grid with edge-to-edge D-pad/keyboard time paging, `CH±`/`PgUp`/`PgDn` row paging, Preview-in-Guide, Date Jump, and Saved Guide Searches.
  - Alarm-backed broadcast reminders (`ReminderScheduler`) and desktop tray notifications.
  - **Portable JSON backups.** `ConfigBackupCodec` imports schemas `v1`–`v10`. Export sanitized settings or include credentials in a passphrase-encrypted envelope (`PBKDF2-HMAC-SHA256` and `AES-256-GCM`).

---

## Recording, Auto-DVR, Commercial Skip & Whole-Home NAS Library

Start a recording four ways: **Record** in the live player, schedule from the TV Guide, open **Recordings → New recording**, or create **Auto-Record Rules** (`TEAM`, `KEYWORD`, `CHANNEL_SHOW`, including one-tap **Auto-Record My Teams**), with configurable pre-roll and sports overtime post-padding.

- **Flexible Storage Cascade & Whole-Home Shared NAS Library:**
  1. **LAN SMB2/SMB3 NAS** *(optional)*: pure-Java SMB client (`SmbRecordingStorage`) restricted to private LAN/RFC1918 hosts with encrypted NAS credentials and a shared `dialbird-dvr-index.json` (`SmbSharedDvrIndex`), so recordings captured on one device appear and play across every Dialbird device in the home.
  2. **External USB / SD Folder (SAF)** *(optional on Android)*: Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`, no `MANAGE_EXTERNAL_STORAGE`).
  3. **Internal Private Storage** *(default fallback)*.
- **Background Desktop DVR Agent (`dialbird-dvr-agent`):** runs scheduled and Auto-DVR captures on Windows/Linux/macOS even when the desktop GUI is closed, and acts as a **LAN DVR Companion** for Apple (`iOS`, `iPadOS`, `tvOS`) devices over pinned TLS.
- **Mid-Recording Backup Failover:** switches seamlessly to the channel's backup feed (or cross-source canonical peer) if the primary stream stalls or drops mid-capture.
- **DVR Commercial Skip & Quick Jump:** zero-overhead MPEG-TS scanner detects SCTE-35 (`0xFC`) splice cues for **Off / Prompt / Auto-Skip** modes, plus configurable one-click commercial jumps (`30s / 1m / 2m / 3m`).
- **Chase-Play & Resilient Capture:** watch recordings while still capturing; supports MPEG-TS and HLS (including fMP4 and alternate audio); preserves playable **Partial** captures on interruption.

---

## Parental Controls & Household Profiles

1. In **Settings → Parental controls**, set a 4- to 8-digit PIN (plus optional **Biometric unlock** on Android/iOS, failing closed if the keystore key is invalidated).
2. Configure **Restricted content** across channel groups, individual channels, Sports Replays, and **Block adult content** (across live TV, Plex, Jellyfin, IPTV VOD, and DVR recordings), plus **Maximum rating** (`G/TV-G`, `PG/TV-PG`, `PG-13/TV-14`, `R/TV-MA`) across Plex, Jellyfin, and IPTV on-demand titles, and across live TV, catch-up and app recordings when the guide supplies a rating.
3. Create **Household Profiles** (including PIN-protected profiles and **Kids Mode** with per-profile watch history and last channel). **Lock now**, app backgrounding, Windows session lock / minimize, and configurable idle timeout automatically re-lock restricted viewing.

---

### User Sync compatibility on the development branch

Update all devices sharing a sync file before the first sync with this build. It reads User Sync schemas 1 through 3 and writes schema 3. Older builds reject the newer file. Keep a copy of the previous file if you need to roll back.

Configure the same provider and account on each device. Dialbird can now match separately added sources and channels by identifiers inside the encrypted sync file. Ambiguous matches are skipped. A sync file does not configure a playlist on a new device.

## Stalker Portal & Dispatcharr

- **Stalker Portal:** Select **Stalker Portal** in source setup or LAN QR pairing, enter the HTTPS portal URL and registered MAC (plus optional username/password), and import live channels, EPG, and optional VOD / sports replays.
- **Dispatcharr:** Connect natively to a self-hosted [Dispatcharr](https://github.com/Dispatcharr/Dispatcharr) server at `http://<server-ip>:9191`. Dispatcharr remains the single source of truth for channel numbers, names, groups, logos, order, guide mapping, stream failover, and DVR scheduling. See [docs/DISPATCHARR.md](docs/DISPATCHARR.md).

---

## Build & Release Output

Dialbird `v3.6.6` builds as `com.dialbird.app` with `versionCode = 366`, `minSdk = 29`, `targetSdk = 36`, and Room schema `v18` (Windows Desktop MSIX `3.6.6.0`, Linux/macOS Desktop `3.6.6`, Apple `3.6.6` / `366`).

- **Toolchain:** Checked-in Gradle wrapper (`9.9.4`, JDK 17), Python 3, Android SDK 37.2 + build-tools + cmdline-tools, and NDK `30.0.16248370`.
- **Android Local Build:** [`android/build-local.ps1`](android/build-local.ps1) builds, tests, lints, R8-minifies, and verifies signed APKs/AAB locally on Windows.
- **Fire OS 7 preview** — From `android/`, run `./gradlew -PdialbirdApi28Preview=true -PdialbirdAbiSplits=true :app:assembleRelease` with the release keystore configured. Use the `armeabi-v7a` APK for the third-generation Cube. Regular builds retain the API 29 minimum.
- **Windows Desktop Packaging:** [`windows/scripts/build-msix.ps1`](windows/scripts/build-msix.ps1) builds portable ZIPs and/or signed MSIX packages (supporting `.pfx`, Windows Certificate Store / USB HSM `-CertThumbprint`, and Microsoft Azure Artifact Signing with RFC 3161 SHA-256 timestamping), bundling `DialbirdDesktop.exe`, `dialbird-dvr-agent.exe`, a trimmed JDK 17 `jlink` runtime (`jdk.charsets`, `jdk.localedata`, `jdk.crypto.mscapi`, `jdk.accessibility`), LGPL `libmpv-2.dll`, and LGPL notices.
- **CI Verification:** GitHub Actions ([`android.yml`](.github/workflows/android.yml), [`apple-ci.yml`](.github/workflows/apple-ci.yml)) and GitLab CI ([`.gitlab-ci.yml`](.gitlab-ci.yml)) share [`android/scripts/ci_guards.py`](android/scripts/ci_guards.py) to enforce credential-leak prevention, LGPL-only compliance, 7-locale parity, multi-module JVM/Android/Windows/Apple tests, lints, and R8 minification.
- **Reproducible LGPL Media Builds:** [`android/scripts/build-media3-ffmpeg-lgpl.ps1`](android/scripts/build-media3-ffmpeg-lgpl.ps1) builds LGPL FFmpeg `9.0.1` JNI for `arm64-v8a`, `armeabi-v7a`, and `x86_64` with pinned upstream SHA-256 checksums and 8-marker zero-GPL/nonfree binary verification.

> **Windows path note:** KSP cannot handle commas in the project path. `build-local.ps1` and `build-msix.ps1` map a free `subst` drive automatically. For manual Gradle runs, map one yourself (e.g. `subst W: "<repo root>"`) and run `gradlew` from `W:\android`.

| Local Build Artifact | Path | Purpose |
| :--- | :--- | :--- |
| **Play Store App Bundle** | `dist/dialbird-release.aab` | Signed upload bundle for Google Play Console (with native debug symbols & all 7 locales) |
| **Universal Release APK** | `dist/dialbird-release.apk` | Signed, 16 KiB page-aligned universal APK (`arm64-v8a` + `armeabi-v7a`) |
| **Per-ABI Sideload APKs** | `dist/dialbird-release-arm64-v8a.apk`, `dist/dialbird-release-armeabi-v7a.apk` | Smaller signed single-ABI APKs |
| **Windows Portable ZIP** | `windows/dist/DialbirdDesktop-3.6.6-windows-x86_64-portable.zip` | Self-contained unpack-and-run Windows x64 Desktop bundle |
| **Windows MSIX** | `windows/dist/DialbirdDesktop.msix` | Store-ready / code-signable Windows MSIX installer |
| **Linux Packages** | `dist/linux/dialbird-desktop_3.6.6-1_amd64.deb`, `.rpm`, `-portable.tar.gz` | Ubuntu 22.04+ / Debian, Fedora / RHEL, and portable Linux x64 packages |

---

## License & Code Signing

- **License:** Dialbird is licensed under the [Apache License, Version 2.0](LICENSE). Dynamically loaded `libmpv` and companion media libraries remain under their respective LGPL-2.1+ / LGPL-3.0+ licenses with corresponding source archives published alongside every Windows and Linux release.
- **Windows signing.** The v3.6.6 portable ZIP is unsigned. The [Windows workflow](.github/workflows/windows-signpath-release.yml) supports optional signing through [SignPath](https://signpath.io/). See the [signing policy](CODE_SIGNING_POLICY.md) for signed builds.

### Documentation

- [LICENSE](LICENSE) — Apache License 2.0
- [CODE_SIGNING_POLICY.md](CODE_SIGNING_POLICY.md) — Windows code signing & provenance policy (SignPath Foundation)
- [CHANGELOG.md](CHANGELOG.md) — full version history & `v3.6.6` release notes
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — module map and system architecture
- [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) — local builds, signing, and verification steps
- [docs/DISPATCHARR.md](docs/DISPATCHARR.md) — Dispatcharr setup and troubleshooting
- [docs/APPLE_CLOUD_CI_SETUP.md](docs/APPLE_CLOUD_CI_SETUP.md) — Apple iOS/tvOS CI & TestFlight setup
- [docs/PLAY_STORE_SUBMISSION.md](docs/PLAY_STORE_SUBMISSION.md) — Play Store listing copy & Data Safety guide
