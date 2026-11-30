# Dialbird — Google Play Console Submission Kit (`v2.5.4`)

Ready-to-paste store metadata, Policy & Data Safety declarations, IARC Content Rating responses, Android TV / Leanback compliance checks, and pre-release domain swap instructions for **Dialbird** (`com.dialbird.app`, `versionCode = 254`, `versionName = "2.5.4"`).

---

## 1. Store Listing Copy (Ready to Paste)

### App Identity
- **App Name:** `Dialbird`
- **Package ID:** `com.dialbird.app`
- **Primary Category:** Video Players & Editors
- **Target Platforms:** Android TV, Google TV, Android Tablets, Android Phones (`minSdk = 29`, `targetSdk = 36`)
- **Pricing / Monetization:** Free / No Ads / No In-App Purchases (adjust in Play Console if adding paid tiers later)

### Short Description (`76 / 80` characters)

```text
Live TV, EPG guide, sports replays & DVR player for your own IPTV playlists.
```

### Full Description (`<= 4,000` characters — Ready to Paste)

```text
IMPORTANT NOTICE — BRING YOUR OWN PLAYLIST:
Dialbird is a standalone media player only. Dialbird does NOT supply, bundle, host, sell, or promote any TV channels, playlists, IPTV subscriptions, guide feeds, or video streams. You must connect your own legally authorized M3U/M3U8 playlist, Xtream Codes account, or Stalker Portal subscription. Dialbird has no affiliation with any third-party provider and does not endorse streaming copyrighted material without authorization.

Watch your own Live TV, EPG Catch-Up, and Sports Game Replays in a fast, private player built for Android TV, Google TV, tablets, and phones.

CONNECT YOUR OWN SOURCES & CLONE BETWEEN TVS
• Add M3U/M3U8 URLs, local M3U files, Xtream Codes accounts (with optional XMLTV EPG override), Stalker Portals, or a local Silicondust HDHomeRun OTA network tuner (LAN-only).
• Selective Channel-Group Sync lets you choose which playlist groups to import before database sync, keeping large playlists fast and clean.
• Attach extra XMLTV EPG feeds, assign a dedicated Backup Failover Feed per channel, and customize channel names, groups, and EPG mappings.
• Pair a phone or laptop via encrypted local HTTPS QR setup, or clone your layout and settings directly to another TV on the same Wi-Fi using certificate-fingerprint-pinned LAN transfer + 6-digit PIN.
• Built strictly for Live TV, EPG Catch-Up, and Sports Game Replays (general movie and TV series libraries are excluded).

LIVE SPORTS HUB & RECURRING AUTO-DVR
• Personalize local stations across 49 US markets in 6 regions, 13 sports leagues, and 166 ESPN-backed teams (0 pre-selected by default).
• Follow live scoreboards, find matching live feeds and date-aware game replays, and switch alternates with automatic failover protection.
• Create recurring Auto-DVR rules for favorite teams, keywords, or shows with configurable pre-roll and sports overtime post-padding.

FLEXIBLE DVR, COMMERCIAL SKIP & SHARED NAS LIBRARY
• Record live TV immediately, schedule from the EPG or a manual time, watch active captures right away with Chase-Play, and stay protected with seamless mid-recording backup feed failover.
• Detect broadcast SCTE-35 commercial break cues in MPEG-TS captures with Off / Prompt / Auto-Skip modes plus configurable quick commercial jump (30s–3m).
• Save to private device storage, an external USB/SD folder via Android Storage Access Framework (SAF), or a local-network SMB2/SMB3 NAS share (LAN-only) with Whole-Home Shared DVR library sync across household TVs.

BROADCAST-GRADE PLAYBACK, LIVE TIMESHIFT & OLED THEMES
• Media3 ExoPlayer with FFmpeg software audio/video fallback, True Auto Frame Rate (AFR), HDMI passthrough / Stereo Downmix, audio sync offset, and custom caption styling.
• "Stats for Nerds" HUD with real-time HDR format badges (Dolby Vision, HDR10+, HDR10, HLG, SDR).
• Opt-in in-memory live timeshift buffering (up to 2 minutes) with behind-live offset badge, ±15s live scrubbing, and one-tap Jump to Live.
• Continue Watching auto-resume, 0.75x–2.0x playback speed for replays/catch-up/recordings, and one-tap live Catch-Up Start Over.
• Five themes: Broadcast Dark (true #000000 OLED), Charcoal Dark, Clubhouse Light, Follow System, and Scheduled Light / OLED Dark.

MULTI-VIEW, REMINDERS & LIVING-ROOM CONTROLS
• Watch up to 4 streams in Multi-View (2-Split, 2x2, 1+3) with saved presets and per-tile audio isolation when provider connections and hardware decoders permit.
• Background alarm-backed broadcast reminders with direct tune-in notifications.
• TV Voice Search, customizable TV remote key bindings, Android TV Home "Watch Next" integration, foldable tabletop playback, handheld Picture-in-Picture (phones & tablets), opt-in mobile background live audio, and mobile/tablet Chromecast casting (automatically hidden on TV devices).
• Fast Startup Channel Cache and configurable background EPG/playlist auto-refresh (Full Catalog or EPG Guide Only, 2h–24h schedule).
• Local parental PIN lock (plus optional biometric unlock) protecting settings, channel groups, channels, recordings, and sports replays.

7 LANGUAGES + FULL ARABIC RTL
• Native UI in English, Español, 简体中文, हिन्दी, العربية (full RTL layout & Western 0–9 digits), Português (Brasil), and Français — switchable in-app or via Android per-app language settings.

PRIVATE BY DESIGN
• No Dialbird account required, no ads, no Ad ID permission, and no central viewing-history server.
• Provider and NAS credentials stay encrypted on your device via Android Keystore.
```

---

## 2. Google Play Data Safety Form Mapping

Accurately aligned with `PrivacyPolicyDialog` (`SettingsScreen.kt`), `FeedbackDialog` (`FeedbackDialog.kt`), `CredentialStore.kt`, and `AndroidManifest.xml`.

### High-Level Questionnaire Answers

| Play Console Question | Answer | Rationale / Code Verification |
| :--- | :--- | :--- |
| Does your app collect or share any of the required user data types? | **Yes** | Voluntary user-initiated Feedback (`FeedbackDialog`) / privacy inquiries, plus automatic encrypted Cast discovery/session diagnostics sent to Google by the Google Cast SDK (`play-services-cast-framework`) on mobile/tablet devices with Google Play Services (never initialized on Android TV). Zero ad SDKs, zero Ad ID (`AD_ID` removed), zero developer analytics. |
| Is all of the user data collected by your app encrypted in transit? | **Yes** | Feedback (`POST` JSON) and privacy contact pages use HTTPS/TLS only (`followRedirects = false`). |
| Which of the following methods of account creation does your app support? | **My app does not allow users to create an account** | Dialbird requires no user account or login. |
| Do you provide a way for users to request that their data is deleted? | **Yes** | Local data is cleared via Settings, Android app storage reset, or uninstall. Optional feedback/privacy inquiries return a **Case Reference ID** that users can cite on the publisher privacy form to request deletion. |
| Does your app contain ads? | **No** | Zero ad SDKs, zero ad networks, zero sponsorships. |

### Data Types Mapping Table

| Play Data Safety Category | Data Type | Collected? | Shared? | Optional? | Purpose(s) | Exact Dialbird Implementation |
| :--- | :--- | :---: | :---: | :---: | :--- | :--- |
| **App info and performance** | Diagnostics | **Yes** | No | **Yes** *(feedback log)* / **No** *(Google Cast SDK on mobile/tablet)* | App functionality, Developer communications | (1) When the user opens **Settings → Send feedback** and explicitly checks **"Include diagnostic log"**, sends strictly `BuildConfig.VERSION_NAME`, `Build.VERSION.SDK_INT`, and up to 16 fixed enum event codes. (2) On mobile phones and tablets with Google Play Services, `play-services-cast-framework` automatically transmits encrypted Cast discovery, session, and diagnostic telemetry to Google (never initialized on Android TV). |
| **App activity** | App interactions *(Google Cast SDK on mobile/tablet)* | **Yes** *(SDK automatic on handhelds)* | No | No | App functionality, Analytics *(Google Cast SDK)* | Automatic Cast button/session interaction metrics collected by Google Play Services Cast SDK on mobile/tablet devices per Google's Cast Android Sender Data Disclosure (not shared with third parties; never initialized on Android TV). |
| **Messages** | Other in-app messages (support feedback) | **Yes** | No | **Yes** (user-initiated only) | Developer communications | Only when the user voluntarily submits text in **Send feedback**. Client-side regex redacts URLs (`https?://...`), `user`/`pass`/`token`/`authorization`/`mac` fields, and MAC addresses before transmission. Stored in private support inbox with a returned case reference. |
| **Personal info** | Email address | **No** *(in-app)* / **Optional** *(web privacy form)* | No | **Yes** | Developer communications | Not requested inside the Android app. If a user submits the external web privacy inquiry form, their reply email, message, timestamp, and case reference are stored strictly to respond or process deletion requests. |
| **Device or other IDs** | Cast SDK device/app-set identifiers *(Google Cast SDK on mobile/tablet)* & transient IP address *(voluntary support contact & direct ESPN public scoreboard fetches)* | **Yes** *(Google Cast SDK on mobile/tablet)* / **Transient** *(support contact)* | No | **No** *(Google Cast SDK on mobile/tablet)* / **Yes** *(support contact)* | App functionality, Analytics *(Google Cast SDK)*, Developer communications, Fraud/abuse prevention | On mobile phones and tablets with Google Play Services, `play-services-cast-framework` (`datatransport`) automatically collects device/app-set identifiers and encrypted Cast diagnostics per Google's Cast Android Sender Data Disclosure (never initialized on Android TV; `com.google.android.gms.permission.AD_ID` is explicitly stripped via `tools:node="remove"`). Standard transient HTTPS IP metadata applies on voluntary feedback submission or direct HTTPS GET requests to ESPN's public scoreboard API (`site.api.espn.com`) containing only requested league/team codes — zero personal identifiers, zero account tokens, and zero viewing history. Direct connections to user-configured IPTV providers and local-network SMB NAS servers go directly from the user's device to those hosts under their respective policies (Dialbird operates no central proxy or viewing-history server). |
| **Location, Contacts, Photos/Videos, Audio, Files, Financial, Health, Web Browsing** | All other Play Data Safety types | **No** | No | N/A | N/A | Not collected or shared by Dialbird. `com.google.android.gms.permission.AD_ID` is explicitly stripped via `tools:node="remove"` and verified by `build-local.ps1`. |

### Strictly On-Device Data (Not Collected by Developer)
- **Provider & NAS Credentials:** Xtream passwords, M3U auth tokens, Stalker MAC/credentials, and LAN SMB/NAS credentials are encrypted locally via Android Keystore AES-256 (`EncryptedSharedPreferences` in `dialbird_secrets`), and private stream/catch-up URLs in Room are encrypted via `StreamFieldCipher`. `android:allowBackup="false"` and `data_extraction_rules.xml` prevent Google Drive cloud backup and D2D transfer of secrets.
- **Parental Controls:** Salted PIN verifier and restricted channel/group/replay rules remain strictly on-device (`dialbird_parental`) and are excluded from backups.
- **Library, Preferences & DVR Recordings:** Channels, EPG data, favorites, reminders, Continue Watching progress, Auto-DVR rules, Multi-View presets, and recorded media files stay exclusively on the user's device, user-selected SAF folder, or user-configured local LAN NAS.
- **Ephemeral LAN QR Setup & TV Quick Clone:** Local HTTPS pairing/cloning server (`LanOnboardingServer`) runs only while the user opens pairing or clone setup and stops immediately on close; protected by a screen-verified TLS certificate fingerprint (`>= 32` hex chars, never broadcast over UDP) and an ephemeral 6-digit PIN.
- **Config Backups & External Players:** Optional JSON exports default to sanitized (credentials omitted and credentialed EPG URLs redacted); full credential backups require a user passphrase (`PBKDF2-HMAC-SHA256` 600,000 iterations + `AES-256-GCM` v6 envelope) and cannot be exported or copied in plaintext. Launching an external video player displays a credential-disclosure warning first.

---

## 3. Content Rating (IARC) Guidance

Complete **App Content → Content ratings (IARC)** in Play Console under **Utility, Productivity, Communication, or Other** (Media Player):

- **Violence / Fear / Sexual Content / Profanity / Controlled Substances / Gambling:** **No** across all categories — Dialbird ships zero media channels, video files, or third-party catalog feeds.
- **User Interaction / Social Sharing:** **No** — no chat rooms, user-generated public feeds, or social messaging.
- **Shares User Location:** **No**.
- **Digital Purchases:** **No** (unless monetization is added in a future release).
- **Parental Controls:** Supported locally via PIN (and optional biometric unlock) restricting Settings, channel groups, individual channels, associated recordings, and sports replays.
- **Expected Rating:** **Everyone (ESRB) / PEGI 3 / USK 0 / Generic 3+**.

---

## 4. Android TV / Leanback & Play Store Technical Checklist

### Android TV & Google TV Requirements
- [x] **Launcher Intent Filters:** `MainActivity` declares both `android.intent.category.LEANBACK_LAUNCHER` and `android.intent.category.LAUNCHER`.
- [x] **Hardware Feature Flags:** `android.software.leanback`, `android.hardware.touchscreen`, and `android.hardware.wifi` all declared `android:required="false"` so a single AAB serves Android TV, Google TV, tablets, and phones.
- [x] **TV Banner & Launcher Icon:** `android:banner="@drawable/dialbird_banner"` (`320x180` / TV banner) and `android:icon="@drawable/dialbird_mark"`.
- [x] **10-Foot Navigation, Overscan & Linear Back:** 100% 5-way D-pad navigable UI (including visible channel options buttons + TalkBack `customActions`), official `5%` TV overscan safe margins (`48 dp × 27 dp` on `960×540 dp`), `focusRestorer()`, strictly linear root Back (`TV-DB` + Android 16 Predictive Back-to-Home), desktop `Space`/`Escape` shortcuts, and customizable remote key bindings.
- [x] **TV Voice Search (Privacy-Safe):** Uses `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (system voice dialog) — **zero `RECORD_AUDIO` permission** required.
- [x] **Android TV Home, Handheld-Only PiP & Foldables:** Publishes "Watch Next" / Preview Channel items via `androidx.tvprovider` with `dialbird://` deep-links; restricts media Picture-in-Picture strictly to phones and tablets (compliant with Play TV multitasking guidelines); supports foldable tabletop split playback and large-screen content width caps (`<= 1120 dp`).

### Play Policy & Permissions Hygiene
- [x] **NO `MANAGE_EXTERNAL_STORAGE`:** External USB/SD DVR uses Play-approved Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE` + persistable URI permission); NAS DVR uses pure-Java SMB2/SMB3 restricted to private LAN/RFC1918 addresses.
- [x] **NO `SYSTEM_ALERT_WINDOW`:** Boot Auto-Launch intentionally omitted to remain 100% compliant with Android Background Activity Launch (BAL) restrictions.
- [x] **NO `USE_EXACT_ALARM`:** Uses user-granted `SCHEDULE_EXACT_ALARM` (Android 12+ Alarms & Reminders toggle) for user-scheduled DVR recordings and broadcast reminders, with graceful inexact fallback if revoked.
- [x] **NO `REQUEST_INSTALL_PACKAGES` / `RECORD_AUDIO` / Legacy Storage Permissions.**
- [x] **Notifications (`POST_NOTIFICATIONS`):** Requested strictly for active DVR capture progress/stop notifications, interrupted-recording notices after device restart, and opt-in user-scheduled broadcast tune-in reminders. Zero promotional or marketing notifications.
- [x] **Foreground Service Declarations (Play Console → App Content → Foreground service permissions):**
  - `FOREGROUND_SERVICE_SPECIAL_USE` (`RecordingService`, `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`: `"User-initiated and user-scheduled local/LAN DVR live television stream recording to device, external USB/SAF, or private LAN SMB NAS storage."`): Long-running user-initiated or user-scheduled live TV DVR stream capture writing MPEG-TS/HLS segments to device, SAF, or private LAN SMB storage with a persistent user-visible stoppable notification. Uses `specialUse` rather than `dataSync` because API 35/36 enforces a 6-hour rolling `dataSync` timeout that would prematurely abort marathon sports/event DVR schedules, and `mediaPlayback` does not apply to headless stream capture.
  - `FOREGROUND_SERVICE_MEDIA_PLAYBACK` (`MediaPlaybackService`): Strictly opt-in handheld-only background live TV audio continuation (`MediaSession` notification with Play/Pause/Stop controls when user switches apps on phone/tablet).

### Binary, Native Alignment, Debug Symbols & Localization Gates
- [x] **API Level:** `minSdk = 29` (Android 10), `compileSdk = 36`, `targetSdk = 36` (Android 16).
- [x] **16 KiB Native Page Alignment & Release ABIs:** `useLegacyPackaging = false`, `zipalign -c -P 16 4`, dual-ABI `arm64-v8a` + `armeabi-v7a` ELF `PT_LOAD >= 0x4000`, uncompressed `STORED` `.so` (`libandroidx.graphics.path.so`, `libffmpegJNI.so`). Release AAB/APK targets ARM Android TV, Google TV, phones, and ARM tablets (`x86`/`x86_64` Chromebooks without ARM translation are not targeted by release builds; debug retains `x86_64` for local emulator testing). Zero extra native `.so` bloat added by SMBJ (pure Java).
- [x] **Native Debug Symbols & ProGuard Mapping:** `ndk { debugSymbolLevel = "SYMBOL_TABLE" }` is configured in release builds and R8's `proguard.map` is bundled inside `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` (Dialbird ships zero custom C/C++ code; both upstream AAR `.so` libraries are pre-stripped).
- [x] **7-Locale Packaging:** `androidResources.localeFilters` + `bundle.language.enableSplit = false` + `res/xml/locales_config.xml` ship exactly our 7 verified locales (`en`, `es`, `zh-rCN`, `hi`, `ar`, `pt-rBR`, `fr`) with zero leaked library locales and instant offline language switching.
- [x] **Signing:** Signed with RSA-4096 Play Store Upload Key (APK Signature Scheme v3) for Google Play App Signing.

### Play Console Store Graphics Checklist (Prepare Before Submitting)
- [ ] **App Icon:** `512 × 512 px` 32-bit PNG (alpha supported).
- [ ] **Feature Graphic:** `1024 × 500 px` PNG/JPEG.
- [ ] **Android TV Banner:** `1280 × 720 px` PNG/JPEG (required to opt into **Android TV** form factor in Play Console → Release → Setup → Advanced settings → Form factors).
- [ ] **Android TV Screenshots:** At least 2 screenshots at `1920 × 1080 px` (16:9) showing OLED onboarding/guide, Sports Hub, Multi-View, or Settings (no personal provider URLs or copyrighted channel streams visible).
- [ ] **Phone & Tablet Screenshots:** At least 2 phone screenshots (9:16) and 7-inch / 10-inch tablet screenshots (optional but recommended for full multi-form-factor approval).

---

## 5. Customizing `privacy_policy_url` & `feedback_endpoint_url`

Both URLs default to `https://dialbird.app/privacy` and `https://dialbird.app/api/feedback` inside a single resource file — `android/app/src/main/res/values/strings.xml` — marked `translatable="false"` so **zero Kotlin source files or translations need changes** if you host them on a different domain.

### Option A — Edit 2 lines directly in `android/app/src/main/res/values/strings.xml`

Update lines 5–6 with your domain:

```xml
<string name="privacy_policy_url" translatable="false">https://dialbird.app/privacy</string>
<string name="feedback_endpoint_url" translatable="false">https://dialbird.app/api/feedback</string>
```

### Option B — One-Line PowerShell Swap (from repository root)

```powershell
$p='android\app\src\main\res\values\strings.xml'; (Get-Content -Raw $p) -replace '(<string name="privacy_policy_url" translatable="false">)[^<]+(</string>)', '${1}https://dialbird.app/privacy${2}' -replace '(<string name="feedback_endpoint_url" translatable="false">)[^<]+(</string>)', '${1}https://dialbird.app/api/feedback${2}' | Set-Content -NoNewline -Encoding UTF8 $p
```

After swapping:
1. Ensure `POST https://<your-dialbird-domain>/api/feedback` accepts JSON `{"message": "...", "diagnostics": "..."}` and responds with HTTP `201` and `{"reference": "<case-id>"}` (matching `FeedbackDialog.kt`).
2. Update the **Privacy policy URL** in **Google Play Console → App Content → Privacy Policy** to the exact same `privacy_policy_url`.
3. Rebuild and verify signed artifacts via `powershell -ExecutionPolicy Bypass -File .\android\build-local.ps1`.
