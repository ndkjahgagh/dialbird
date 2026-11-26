# Dialbird

**Dialbird** (`com.dialbird.app`) is a 100% standalone Android TV, Google TV, Android Tablet, and Phone Live TV, EPG, Sports Hub, and DVR player built with Jetpack Compose, Room, and Media3 ExoPlayer.

> **Bring Your Own Playlist:** Dialbird is a standalone media player only. It does **not** supply, bundle, host, or link to any TV channels, playlists, or video streams. Connect your own legally authorized **M3U / M3U8 + XMLTV**, **Xtream Codes**, or **Stalker Portal** source directly on-device.

No companion server or user account is required: all playlist ingestion, XMLTV guide parsing, sports matching, encrypted credential storage, DVR recording, and multi-stream playback run natively on your device.

---

## Key Features (`v2.4.0`)

- **100% Standalone Play Store App (`com.dialbird.app`)**
  - Direct on-device **M3U/M3U8** (remote URL or local document), **Xtream Codes** (`player_api.php` with optional custom XMLTV override), **Stalker Portal**, and **Extra XMLTV EPG** ingestion with HTTP 304 conditional caching, 90s IPv4 DNS caching, and atomic Room catalog swaps.
  - Encrypted local credential storage (`CredentialStore` via Android Keystore AES-256 + `StreamFieldCipher`), strict private-LAN enforcement, zero ads, and zero third-party tracking SDKs.
- **7 Languages & Full Arabic RTL**
  - Complete native localization in **English**, **Español**, **简体中文**, **हिन्दी**, **العربية** (full RTL layout mirroring + Western `0–9` numerals), **Português (Brasil)**, and **Français**.
  - Instant switching from Onboarding Step 0, Settings → Appearance, or Android 13+ per-app language settings (`locales_config.xml`), with script-aware typography, Unicode channel/guide search, and a 7-language LAN QR setup web UI.
- **5 Adaptive OLED & Daylight Themes**
  - **Broadcast Dark (OLED)** (`#000000` true-black canvas with warm off-white anti-halation typography), **Charcoal Dark (Low-Smear)**, **Clubhouse Light**, **Follow System**, and **Scheduled Light / OLED Dark**, all engineered to WCAG AA text & `>= 3.0:1` non-text contrast targets.
- **First-Run Personalization & Encrypted LAN QR Setup**
  - Guided 5-step onboarding across **49 US DMAs in 6 regions**, **13 sports leagues**, and **166 ESPN-backed teams** (starting with **0 pre-enabled teams**).
  - Local HTTPS **QR / Phone Setup** (`LanOnboardingServer`) with device-verified certificate fingerprint and ephemeral PIN so mobile or laptop keyboards can send playlists to a TV over the local network.
- **Focused Scope: Live TV + EPG Catch-Up + Sports Game Replays**
  - Built strictly around **Live TV**, **EPG Catch-Up**, and **Sports Game Replays VOD** (`SportsReplayFilter` excludes general Movies and TV Series libraries).
  - Smart channel categorization (`Local TV`, `Regional TV`, Sports, News, Kids, etc.), plus per-channel custom rename, custom group assignment, and manual EPG mapping.
- **Live Sports Center & Multi-View**
  - ESPN scoreboard sync across 13 leagues, date-aware Sports Replay matching, live feed matching with `FeedHealthStore` & `FailoverCircuitBreaker` protection, and **Android TV Home "Watch Next"** channel integration.
  - **Multi-View** (`2-Split`, `2x2`, `1+3`) with saved presets, per-tile audio isolation, and automatic `<= 1080p` peer preference when active sources supply `>= 2` concurrent connections and hardware decoders permit (`MultiViewBudgetPolicy`).
- **Broadcast-Grade Playback Engine**
  - **HDR Format Detection**: Real-time **Stats for Nerds** telemetry displaying `Dolby Vision`, `HDR10+`, `HDR10`, `HLG`, or `SDR` alongside resolution, codec, bitrate, FPS, and buffer health.
  - **True Auto Frame Rate (AFR)**: `Off`, `Seamless Only`, and `Always Match` display mode switching synced cleanly in `MainActivity`.
  - **Continue Watching, Speed & Timeshift**: Persisted resume positions across Replays, Catch-Up, and Recordings, `0.75x–2.0x` playback speed, one-tap Catch-Up **Start Over**, and an opt-in live timeshift buffer.
  - **Audio, Captions & Hardware Controls**: Custom caption styling, `Auto` / `HDMI Passthrough` / `Software PCM` audio routing, per-stream audio sync offset, Stereo Downmix, Hardware/Software codec preference (with Jellyfin FFmpeg fallback), Tunneled Playback, Android TV & handheld Picture-in-Picture, opt-in mobile background live audio, and customizable TV remote key bindings + **TV Voice Search**.
- **TV Guide, Background Reminders & Portable Backup (v4)**
  - Virtualized EPG grid with Preview-in-Guide, Date Jump, Guide Program Search (with Voice Search), long-press OK / `MENU` channel actions, Sleep Timer, background alarm-backed broadcast reminders (`ReminderScheduler`) with tune-in deep-links, and portable JSON backup/restore (`ConfigBackupCodec` v4 with backward-compatible 2.3.x import).

---

## Recording, Auto-DVR & NAS Storage

Choose **Record** in the live player, schedule from the TV guide, open **Recordings → New recording**, or create **Auto-Record Rules** (`TEAM`, `KEYWORD`, `CHANNEL_SHOW` — including one-tap **Auto-Record My Teams**) with configurable pre-roll and sports overtime post-padding.

- **Flexible Storage Cascade (Play-Safe):**
  1. **LAN SMB2/SMB3 NAS** *(optional)* — pure-Java SMB client (`SmbRecordingStorage`) restricted strictly to private LAN/RFC1918 hosts, storing NAS credentials encrypted in `dialbird_secrets`, with direct seeking playback via `SmbMedia3DataSource`.
  2. **External USB / SD Folder (SAF)** *(optional)* — configured via Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`, no `MANAGE_EXTERNAL_STORAGE`).
  3. **Internal Private Storage** *(default fallback)* — stored inside app-private `noBackupFilesDir`.
- **Chase-Play & Resilient Capture:** Start watching active recordings while capture is still in progress. Supports clear HTTP/HTTPS MPEG-TS (with automatic reconnect) and HLS (including fMP4 and alternate audio). Incomplete captures are marked **Partial** and keep any playable portion.
- **Alarms & Connection Budget:** On Android 12+, grant **Alarms and reminders** when prompted for exact-time scheduled captures. Each active recording uses one provider connection (Multi-View pauses muted tiles first if needed).

## Parental Controls

In **Settings → Parental controls**, set a 4- to 8-digit PIN (and optionally enable **Biometric unlock** on supported phones/tablets), then choose **Restricted content** across channel groups, individual channels, or the Sports Replays library. **Lock now** switches immediately to restricted viewing, and Dialbird automatically re-locks when backgrounded. PIN verifiers and restrictions stay strictly local to each device, and recordings inherit their channel's restrictions.

## Stalker Portal

In source setup or encrypted LAN QR pairing, select **Stalker Portal**, enter the HTTPS portal URL and provider-registered device MAC (plus optional username/password), and optionally enable sports replay import. Dialbird imports live channels and portal EPG (or your custom XMLTV guide), requests fresh playback links on demand, and excludes general movie and TV series libraries.

---

## Build & Release Output

Dialbird `v2.4.0` (`com.dialbird.app`, `versionCode = 240`, `minSdk = 29`, `targetSdk = 36`) is built and verified locally on Windows via [`android/build-local.ps1`](android/build-local.ps1):

| Artifact | Path | Purpose |
| :--- | :--- | :--- |
| **Play Store App Bundle** | `dist/Dialbird-2.4.0.aab` | Signed upload bundle for Google Play Console (with `SYMBOL_TABLE` native debug symbols & all 7 locales) |
| **Release APK** | `dist/Dialbird-2.4.0.apk` | Signed, 16 KiB page-aligned universal APK (`arm64-v8a` + `armeabi-v7a`) for local testing |

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for package and design details, [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) for local build and verification steps, and [docs/PLAY_STORE_SUBMISSION.md](docs/PLAY_STORE_SUBMISSION.md) for ready-to-paste Google Play Console listing copy, Data Safety mapping, and domain swap instructions.
