# Dialbird

**Dialbird** (`com.dialbird.app`) is a 100% standalone Live TV, EPG, Sports Hub, and DVR player for Android TV, Google TV, Android tablets, phones, Windows/Linux/macOS Desktop, and Apple (`iOS`, `iPadOS`, `tvOS`), built with Kotlin Multiplatform, Jetpack Compose / Compose Multiplatform, SwiftUI, Room (`v12`), Media3 ExoPlayer (`1.11.1`), and LGPL `libmpv` (`0.41.0`) + FFmpeg `9.0.1`.

> **Bring Your Own Playlist:** Dialbird is a standalone media player only. It does **not** supply, bundle, host, or link to any TV channels, playlists, or video streams. You connect your own legally authorized sources directly on the device: **M3U / M3U8 + XMLTV**, **Xtream Codes**, **Stalker Portal**, a local **HDHomeRun OTA network tuner**, a self-hosted **[Dispatcharr](docs/DISPATCHARR.md)** server, or your own **Plex** / **Jellyfin** media libraries.

No companion server or user account is required. Playlist ingestion, XMLTV guide parsing, sports matching, encrypted credential storage, DVR recording, and multi-stream playback all run natively on your device.

---

## Key Features (`v3.5.4`)

- **100% Standalone Play Store App (`com.dialbird.app`)**
  - On-device ingestion of all of these sources:
    - **M3U/M3U8** from a remote URL or a local document.
    - **Xtream Codes** (`player_api.php`, with an optional custom XMLTV override).
    - **Stalker Portal**.
    - **HDHomeRun OTA network tuner**: LAN UDP discovery, `/discover.json` and `/lineup.json`. DRM channels are skipped, the tuner must be on a private LAN, and `host[:port][/path]` bases such as `192.168.1.50:9191/hdhr` are accepted.
    - **Dispatcharr**: Dispatcharr stays the single source of truth for numbers, names, groups, logos and order. Changes are picked up automatically, and the connection budget comes from `TunerCount`. See [docs/DISPATCHARR.md](docs/DISPATCHARR.md).
    - **Extra XMLTV EPG** feeds.
  - Sync fundamentals: HTTP 304 conditional caching, 90s IPv4 DNS caching, and atomic Room catalog swaps.
  - **Fast Startup Channel Cache** (`StartupCatalogCache`): instant launch without storing secrets.
  - **Background EPG / Playlist Auto-Refresh**: configurable `2h–24h` schedule, Full Catalog or EPG-Only, with metered-network and launch-sync toggles.
  - **Selective Channel-Group Sync**: a channel-group allowlist (`includedGroupsJson`) is applied before data reaches the database. A searchable group picker shows channel counts, so huge playlists sync only the groups you actually watch.
  - **Handheld-Only Google Chromecast**: casts from phones and tablets to the Google Default Media Receiver.
    - Palette-aware route picker, persistent mini-controller bar, and Broadcast-Dark remote overlay.
    - Xtream live `.ts` → `.m3u8` adaptation, hardware volume routing, and a 1-connection quota handoff.
    - Automatically hidden and never initialized on Android TV, Google TV, or Fire TV.
  - **Privacy & security**: credentials are stored encrypted on the device (`CredentialStore` via Android Keystore AES-256, plus `StreamFieldCipher`). Private-LAN access is scoped per source: provider fetches are public-only unless that source is configured on your LAN. Zero ads, zero analytics SDKs, and no ad-ID permission.
- **Unified 7 Languages & Full Arabic RTL**
  - Complete native localization in **English (`en`)**, **Español (`es`)**, **Français (`fr`)**, **Português (Brasil) (`pt-BR`)**, **简体中文 (`zh-CN`)**, **हिन्दी (`hi`)**, and **العربية (`ar`)** (full RTL layout mirroring + Western `0–9` numerals).
  - Switch instantly from Onboarding Step 0, Settings → Appearance, or Android 13+ per-app language settings (`locales_config.xml` & `localeFilters`).
  - Script-aware typography, Unicode channel and guide search, and a 7-language LAN QR setup web UI.
- **5 Adaptive OLED & Daylight Themes**
  - **Broadcast Dark (OLED)**: a `#000000` true-black canvas with warm off-white anti-halation typography.
  - **Charcoal Dark (Low-Smear)**, **Clubhouse Light**, **Follow System**, and **Scheduled Light / OLED Dark**.
  - All five themes are engineered to WCAG AA text contrast and `>= 3.0:1` non-text contrast targets.
- **First-Run Personalization, LAN QR Setup & TV-to-TV Quick Clone**
  - Guided 5-step onboarding across **49 US DMAs in 6 regions**, **13 sports leagues**, and **166 ESPN-backed teams** (starting with **0 pre-enabled teams**).
  - **QR / Phone Setup** (`LanOnboardingServer`): type playlists on a phone or laptop keyboard and send them to the TV over local HTTPS. Protected by a device-verified certificate fingerprint, an ephemeral PIN, and a per-peer + session-wide PIN brute-force limiter.
  - **TV-to-TV Quick LAN Clone ("Easy Setup")**: opt in from Settings → **Share to Another TV** / **Import from Another TV**.
    - Transfers over certificate-fingerprint-pinned local HTTPS with a 6-digit PIN and LAN UDP discovery (port `49812`).
    - The receiving TV pins the certificate only after you type the Security Code shown on the sharing TV.
    - Supports both sanitized settings-only and full credentialed cloning.
- **Live TV, Catch-Up, Sports Replays & On Demand**
  - Built around **Live TV**, **EPG Catch-Up**, and **Sports Game Replays** (`SportsReplayFilter`).
  - An **On-Demand** tab adds your own **Plex** Media Server (with optional `plex.tv` PIN sign-in), your own **Jellyfin** server library, and your own **IPTV provider Movies & Series** (Xtream, Stalker and M3U VOD, off by default and loaded lazily).
  - Smart channel categorization (`Local TV`, `Regional TV`, Sports, News, Kids, etc.).
  - Per-channel custom rename, custom group assignment, and manual EPG mapping.
  - Explicit **Backup Failover Feed** assignment, used automatically for both live playback failover and mid-recording failover.
- **Live Sports Center & Multi-View**
  - ESPN scoreboard sync across 13 leagues and date-aware Sports Replay matching.
  - Live feed matching protected by `FeedHealthStore` and `FailoverCircuitBreaker`.
  - **Android TV Home "Watch Next"** channel integration. Live cards auto-expire, and their expiry alarms are re-armed after a reboot or app update.
  - An opt-in in-player score alert pill for followed teams.
  - **Multi-View** (`2-Split`, `2x2`, `1+3`) with saved presets and per-tile audio isolation. When active sources supply `>= 2` concurrent connections and hardware decoders permit, it automatically prefers `<= 1080p` peers (`MultiViewBudgetPolicy`).
- **Broadcast-Grade Playback Engine & Live Timeshift**
  - **HDR Format Detection**: the real-time **Stats for Nerds** overlay shows `Dolby Vision`, `HDR10+`, `HDR10`, `HLG`, or `SDR` alongside resolution, codec, bitrate, FPS, and buffer health.
  - **True Auto Frame Rate (AFR)**: `Off`, `Seamless Only`, and `Always Match` display mode switching, applied in `MainActivity`.
  - **In-Memory Live Timeshift (`0 / 30s / 2m`)**: a bounded ExoPlayer live back-buffer with a `-MM:SS` behind-live badge, `-15s/+15s` live scrubbing, and one-tap **Jump to Live**. Works with both HLS and progressive MPEG-TS streams.
  - **Continue Watching, Speed & Catch-Up**: resume positions persist across Replays, Catch-Up, and Recordings. Also includes `0.75x–2.0x` playback speed and one-tap Catch-Up **Start Over**.
  - **Audio & Captions**:
    - Captions use the system `CaptioningManager` style by default, with optional in-app caption styling and a live caption timing offset.
    - `Auto` / `HDMI Passthrough` / `Software PCM` audio routing, a per-stream audio sync offset, and Stereo Downmix.
    - Hardware or software codec preference (LGPL `libmpv 0.41.0` + Media3 FFmpeg `9.0.1` audio decoder JNI, zero GPL media/codec components) and Tunneled Playback.
  - **Phones, Tablets & Foldables**:
    - Handheld Picture-in-Picture and foldable tabletop split playback.
    - Opt-in mobile background live audio (a Media3 `MediaSession` with system media controls).
    - Desktop `Space`/`Escape` shortcuts.
  - **TV Remote & Accessibility**:
    - TV `focusRestorer()` and 5% TV overscan margins.
    - Visible 5-way D-pad channel options, plus TalkBack `customActions`.
    - Customizable TV remote key bindings and **TV Voice Search**.
- **TV Guide, Background Reminders & Encrypted Portable Backup**
  - Virtualized EPG grid with edge-to-edge D-pad time paging and `CH±`/`PgUp`/`PgDn` row paging.
  - Preview-in-Guide, Date Jump, and Guide Program Search (with Voice Search).
  - Long-press OK / `MENU` channel actions and a Sleep Timer.
  - Background alarm-backed broadcast reminders (`ReminderScheduler`) with tune-in deep links.
  - **Portable JSON backup/restore** (`ConfigBackupCodec`):
    - Exports use the current backup schema (`v8` when a Dispatcharr source is present, otherwise `v7`; `v1`–`v8` import) covering profiles, Plex/TMDB/sync settings, and Dispatcharr with sanitized plaintext or v6 passphrase-encrypted credential envelopes (`PBKDF2-HMAC-SHA256` + `AES-256-GCM`).

---

## Recording, Auto-DVR, Commercial Skip & Whole-Home NAS Library

You can start a recording four ways:
- Choose **Record** in the live player.
- Schedule from the TV guide.
- Open **Recordings → New recording**.
- Create **Auto-Record Rules** (`TEAM`, `KEYWORD`, `CHANNEL_SHOW`, including one-tap **Auto-Record My Teams**).

Every recording supports configurable pre-roll and sports overtime post-padding.

- **Flexible Storage Cascade (Play-Safe) & Whole-Home Shared NAS Library:**
  1. **LAN SMB2/SMB3 NAS** *(optional)*:
     - Uses a pure-Java SMB client (`SmbRecordingStorage`) restricted to private LAN/RFC1918 hosts.
     - NAS credentials are stored encrypted in `dialbird_secrets`, and playback seeks directly via `SmbMedia3DataSource`.
     - Publishes and syncs a sanitized `dialbird-dvr-index.json` (`SmbSharedDvrIndex`), so recordings captured on one TV automatically appear and play on every Dialbird device in the home.
  2. **External USB / SD Folder (SAF)** *(optional)*: configured through the Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`, no `MANAGE_EXTERNAL_STORAGE`).
  3. **Internal Private Storage** *(default fallback)*: stored inside the app-private `noBackupFilesDir`.
- **Mid-Recording Backup Failover:** If the primary stream stalls or drops mid-capture, `LiveCapture` switches to the channel's assigned backup feed (or a cross-source canonical peer) and keeps recording into the same file.
- **DVR Commercial Skip & Quick Jump:** While recording, a zero-overhead scanner reads 188-byte MPEG-TS packets for SCTE-35 (`0xFC`) splice cues to detect ad breaks. Playback offers **Off / Prompt / Auto-Skip** commercial skip modes, plus a configurable one-click quick commercial jump (`30s / 1m / 2m / 3m`).
- **Chase-Play & Resilient Capture:**
  - Start watching a recording while capture is still in progress.
  - Supports clear HTTP/HTTPS MPEG-TS (with automatic reconnect) and HLS (including fMP4 and alternate audio). The HLS playlist is rewritten on a throttled schedule, so long recordings write far less often.
  - Incomplete captures are marked **Partial** and keep any playable portion.
- **Alarms & Connection Budget:**
  - On Android 12+, grant **Alarms and reminders** when prompted for exact-time scheduled captures. That permission also lets Auto-DVR start recordings while Dialbird is in the background.
  - Each active recording uses one provider connection. If needed, Multi-View pauses muted tiles first.

## Parental Controls

1. In **Settings → Parental controls**, set a 4- to 8-digit PIN.
2. Optionally enable **Biometric unlock** on supported phones and tablets. Biometric unlock fails closed: if its Keystore key is missing, it is disabled and the PIN is required.
3. Choose **Restricted content** across channel groups, individual channels, or the Sports Replays library. Group rules also apply to On-Demand IPTV VOD and Jellyfin libraries.

**Lock now** switches immediately to restricted viewing, and Dialbird automatically re-locks when backgrounded. PIN verifiers and restrictions stay local to each device, and recordings inherit their channel's restrictions.

## Stalker Portal

In source setup or encrypted LAN QR pairing:
1. Select **Stalker Portal**.
2. Enter the HTTPS portal URL and the provider-registered device MAC, plus an optional username and password.
3. Optionally enable sports replay import.

Dialbird imports live channels and the portal EPG (or your custom XMLTV guide) and requests fresh playback links on demand. Portal Movies & Series appear in the **On-Demand** tab when **IPTV Movies & Series (VOD)** is enabled in Settings.

## Dispatcharr

Dialbird connects natively to a self-hosted [Dispatcharr](https://github.com/Dispatcharr/Dispatcharr) server at `http://<server-ip>:9191`.
- Dispatcharr stays the single source of truth for channel numbers, names, groups, logos, order, guide mapping and stream failover.
- Dialbird picks up changes automatically.

See [docs/DISPATCHARR.md](docs/DISPATCHARR.md) for setup and troubleshooting.

---

## Build & Release Output

Dialbird `v3.5.4` builds as `com.dialbird.app` with `versionCode = 354`, `minSdk = 29`, `targetSdk = 36`, and Room schema `v12` (Windows Desktop MSIX `3.5.4.0`, Apple `3.5.4` / `354`).
- Builds use the checked-in Gradle wrapper (Gradle `8.11.1`, JDK 17).
- [`android/build-local.ps1`](android/build-local.ps1) builds and verifies the release locally on Windows (requires Python 3, JDK 17, Android SDK 36 + build-tools + cmdline-tools, and NDK `30.0.16248370`).
- GitHub Actions CI ([`.github/workflows/android.yml`](.github/workflows/android.yml)) and GitLab CI ([`.gitlab-ci.yml`](.gitlab-ci.yml)) share [`android/scripts/ci_guards.py`](android/scripts/ci_guards.py) and run credential-leak guards, LGPL/7-locale parity checks, multi-module JVM/Android/Windows Desktop unit tests (`ubuntu-latest` + `windows-latest`), lints, debug APK, R8 release minification, and instrumented-test compile.
- Windows Desktop MSIX packaging (`windows/scripts/build-msix.ps1`, staging tools under `windows/.tools/`) bundles `DialbirdDesktop.exe`, `dialbird-dvr-agent.exe`, a `jlink` runtime with `jdk.charsets` + `jdk.localedata`, `jdk.crypto.mscapi` (Windows `ROOT` certificate store trust) and `jdk.accessibility` (Java Access Bridge for screen readers), LGPL `libmpv-2.dll`, Decision A4 pure in-process media keys (zero `powershell.exe`/`csc.exe`), and `LGPL-2.1` / `LGPL-3.0` notices (plus OpenJDK `GPL-2.0-with-classpath-exception` runtime notices).
- Reproducible LGPL FFmpeg `9.0.1` JNI builds (`android/scripts/build-media3-ffmpeg-lgpl.ps1`) target `arm64-v8a`, `armeabi-v7a`, and `x86_64` (`x86` removed) with pinned upstream SHA-256s and 8-marker zero-GPL/nonfree verification across AAR `.so`s.

> **Windows path note:** KSP cannot handle commas in the project path. `build-local.ps1` maps a free `subst` drive automatically. For manual Gradle runs, map one yourself (for example `subst W: "<repo root>"`) and run `gradlew` from `W:\android`.

| Artifact | Path | Purpose |
| :--- | :--- | :--- |
| **Play Store App Bundle** | `dist/dialbird-release.aab` (+ `dist/Dialbird-3.5.4.aab`) | Signed upload bundle for Google Play Console (with `SYMBOL_TABLE` native debug symbols & all 7 unified locales) |
| **Release APK** | `dist/dialbird-release.apk` (+ `dist/Dialbird-3.5.4.apk`) | Signed, 16 KiB page-aligned universal APK (`arm64-v8a` + `armeabi-v7a`) for local testing |
| **Per-ABI Sideload APKs** | `dist/dialbird-release-arm64-v8a.apk`, `dist/dialbird-release-armeabi-v7a.apk` | Smaller signed single-ABI APKs for sideloading |
| **Windows Desktop MSIX** | `windows/dist/DialbirdDesktop.msix` | Signed/test MSIX installer bundling `DialbirdDesktop.exe`, `dialbird-dvr-agent.exe`, trimmed JDK 17 runtime, and LGPL `libmpv-2.dll` |

Further documentation:
- [CHANGELOG.md](CHANGELOG.md): release notes.
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): package and design details.
- [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md): local build and verification steps.
- [docs/DISPATCHARR.md](docs/DISPATCHARR.md): the Dispatcharr guide.
- [docs/PLAY_STORE_SUBMISSION.md](docs/PLAY_STORE_SUBMISSION.md): ready-to-paste Google Play Console listing copy, Data Safety mapping, and domain swap instructions.
