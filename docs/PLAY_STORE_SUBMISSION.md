# Dialbird: Google Play Console Submission Kit (`v3.6.4`)

This kit covers everything needed to submit **Dialbird** (`com.dialbird.app`, `versionCode = 364`, `versionName = "3.6.4"`) to Google Play:
- ready-to-paste store listing text;
- Policy and Data Safety declarations;
- IARC content rating responses;
- Android TV / Leanback compliance checks;
- pre-release domain swap instructions.

---

## 1. Store Listing Copy (Ready to Paste)

### Listing policy notes (read before editing the copy)
- **Lead with bring-your-own-content.** The disclaimer must stay the first paragraph of the full description. Dialbird ships no channels, playlists, subscriptions or streams.
- **Describe protocols generically.** Use "M3U/M3U8 playlists", "Xtream-compatible API accounts", "MAC-portal (Stalker-compatible) services", "HDHomeRun-compatible network tuners" and "self-hosted IPTV managers". Do not name or promote specific IPTV providers or services.
- **Keep third-party trademarks out of the short and full descriptions.** Do not name sports leagues, broadcasters, networks, or the scores data source. Say "live scores" and "sports schedules" instead. Technical format names (Dolby Vision, HDR10+, Google Cast) are only used descriptively.
- **Describe On-Demand accurately.** Dialbird is **not** live-only. Its On-Demand tab can display content from these sources:
  - the movie and series catalog from the user's own IPTV provider (Xtream-compatible, Stalker-compatible or M3U VOD, off by default);
  - libraries from the user's configured Jellyfin or Plex media server.
- **Self-hosted servers** such as Dispatcharr may be named in project docs. In the store listing, call them "self-hosted IPTV managers".

### App Identity
- **App Name:** `Dialbird`
- **Package ID:** `com.dialbird.app`
- **Primary Category:** Video Players & Editors
- **Target Platforms:** Android TV, Google TV, Android Tablets, Android Phones (`minSdk = 29`, `targetSdk = 36`)
- **Pricing / Monetization:** Free / No Ads / No In-App Purchases (adjust in Play Console if adding paid tiers later)

### Short Description (`74 / 80` characters)

```text
Live TV, guide, DVR and sports scores for your own IPTV and media sources.
```

### Full Description (`~3,950 / 4,000` characters, Ready to Paste)

```text
IMPORTANT, BRING YOUR OWN CONTENT:
Dialbird is a media player only. It does NOT supply, bundle, host, sell or promote any TV channels, playlists, IPTV subscriptions, guide feeds, movies, series or video streams. You must connect your own sources and be legally authorized to use them: an M3U/M3U8 playlist, an Xtream-compatible API account, a MAC-portal (Stalker-compatible) service, a network OTA tuner, a self-hosted IPTV manager, or your own media server. Dialbird is not affiliated with any content provider and does not condone unauthorized use of copyrighted content.

A fast, private player for Android TV, Google TV, tablets and phones: live TV, guide, catch-up, recordings and on-demand.

CONNECT YOUR OWN SOURCES
• M3U/M3U8 playlists (URL or local file), Xtream-compatible API accounts with an optional custom XMLTV guide, and MAC-portal (Stalker-compatible) services.
• HDHomeRun-compatible OTA network tuners on your home network.
• Self-hosted IPTV managers on your home server. Channel numbers, names, groups, logos and order are kept exactly as you set them, and changes appear automatically.
• Extra XMLTV guide feeds, selective channel-group import for large playlists, per-channel renaming, regrouping and guide mapping, and a backup feed per channel.
• Set up from your phone or laptop over encrypted local HTTPS (QR code + PIN), or copy your setup to another TV on the same network.

LIVE TV, GUIDE & ON DEMAND
• Fast channel zapping, a virtualized programme guide with search, date jump and preview, catch-up Start Over where your source supports it, and broadcast reminders.
• On-Demand tab: browse your own IPTV provider's movies and series (optional, off by default), or your own Plex Media Server or Jellyfin media server library.

SPORTS HUB
• Pick your local markets and favorite teams (none pre-selected) to see live scores and sports schedules, find matching live channels and game replays from your own sources, and switch between alternate feeds with automatic failover.
• Optional, spoiler-safe in-player score alerts for teams you follow.

DVR, AUTO-RECORD & SHARED NAS LIBRARY
• Record live TV, schedule from the guide, or create recurring auto-record rules for teams, keywords or shows, with pre-roll and overtime padding.
• Watch recordings while they are still capturing, with backup-feed failover mid-recording and broadcast ad-break cue detection (Off / Prompt / Auto-Skip).
• Save to device storage, a USB/SD folder (Android Storage Access Framework), or a home-network SMB NAS share, with a shared library across your household TVs.

PLAYBACK
• Media3 ExoPlayer with LGPL libmpv & FFmpeg 9.0.1 playback compatibility, Auto Frame Rate, HDMI passthrough or stereo downmix, audio sync offset, and custom captions.
• Stats overlay with HDR format detection (Dolby Vision, HDR10+, HDR10, HLG, SDR).
• Optional live timeshift (up to 2 minutes), Continue Watching, and 0.75x–2.0x speed for replays and recordings.
• Multi-View (2-Split, 2x2, 1+3) with per-tile audio when your sources and device allow it.
• Phones & tablets: Picture-in-Picture, optional background audio with system media controls, foldable tabletop mode, and Google Cast. Android TV: voice search, custom remote buttons, and Home screen "Watch Next" cards.
• Five themes, including true-black OLED.

7 LANGUAGES
• English, Español, Français, Português (Brasil), 简体中文, हिन्दी and العربية (full right-to-left layout), switchable in-app or in Android's per-app language settings.

PRIVATE BY DESIGN
• No account required, no ads, no ad SDKs or developer analytics SDKs, no advertising ID, and no viewing-history server. (On handhelds, Google's Cast Sender SDK sends its own encrypted session diagnostics; Cast is omitted on Android TV.)
• Credentials are encrypted on your device with the Android Keystore.
• Feedback is sent only when you choose to send it. A diagnostic log is attached only if you tick the box.
• Local parental PIN lock (optional biometric unlock) for settings, channel groups, channels, recordings, replays and on-demand libraries.
```

> Re-check the 4,000-character limit in Play Console after any edit.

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
| **Device or other IDs** | Cast SDK device/app-set identifiers *(Google Cast SDK on mobile/tablet)* & transient IP address *(voluntary support contact & user-initiated / public API fetches)* | **Yes** *(Google Cast SDK on mobile/tablet)* / **Transient** *(support contact & API fetches)* | No | **No** *(Google Cast SDK on mobile/tablet)* / **Yes** *(support contact & opt-in services)* | App functionality, Analytics *(Google Cast SDK)*, Developer communications, Fraud/abuse prevention | On mobile phones and tablets with Google Play Services, `play-services-cast-framework` (`datatransport`) automatically collects device/app-set identifiers and encrypted Cast diagnostics per Google's Cast Android Sender Data Disclosure (never initialized on Android TV; `com.google.android.gms.permission.AD_ID` is explicitly stripped via `tools:node="remove"`). Standard transient HTTPS IP metadata applies on voluntary feedback submission, direct HTTPS GET requests to ESPN's public scoreboard API (`site.api.espn.com`) containing only requested league/team codes, and strictly opt-in user-enabled v3.4.3 integrations: Plex (`plex.tv` PIN sign-in and the user's own Plex Media Server), TMDB (`api.themoviedb.org` when the user supplies their own token), IntroDB (`api.introdb.app` when intro skip markers are enabled), user-configured DNS-over-HTTPS (DoH), and user-configured SMB NAS or WebDAV servers for encrypted personal sync — zero developer analytics, zero account tokens collected by Dialbird, and zero viewing history server. Direct connections to user-configured IPTV providers and self-hosted servers (Dispatcharr, Jellyfin, HDHomeRun tuners, Plex, SMB/WebDAV) go directly from the user's device to those hosts under their respective policies. |
| **Location, Contacts, Photos/Videos, Audio, Files, Financial, Health, Web Browsing** | All other Play Data Safety types | **No** | No | N/A | N/A | Not collected or shared by Dialbird. `com.google.android.gms.permission.AD_ID` is explicitly stripped via `tools:node="remove"` and verified by `build-local.ps1`. |

### Strictly On-Device Data (Not Collected by Developer)
- **Provider, Server & NAS Credentials:** Xtream passwords, M3U auth tokens, Stalker MAC/credentials, Dispatcharr URLs/XC credentials, Plex tokens, Jellyfin access tokens, optional TMDB token, WebDAV sync credentials, and LAN SMB/NAS credentials are encrypted locally via Android Keystore AES-256 (`EncryptedSharedPreferences` in `dialbird_secrets`), and private stream/catch-up URLs in Room are encrypted via `StreamFieldCipher`. `android:allowBackup="false"` and `data_extraction_rules.xml` prevent Google Drive cloud backup and D2D transfer of secrets.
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
- **Parental Controls:** Supported locally via PIN (and optional biometric unlock) and Household Profiles (including Kids Mode), restricting Settings, channel groups, individual channels, associated recordings, sports replays, and On-Demand libraries.
- **Expected Rating:** **Everyone (ESRB) / PEGI 3 / USK 0 / Generic 3+**.

---

## 4. Android TV / Leanback & Play Store Technical Checklist

### Android TV & Google TV Requirements
- [x] **Launcher Intent Filters:** `MainActivity` declares both `android.intent.category.LEANBACK_LAUNCHER` and `android.intent.category.LAUNCHER`.
- [x] **Hardware Feature Flags:** `android.software.leanback`, `android.hardware.touchscreen`, and `android.hardware.wifi` all declared `android:required="false"` so a single AAB serves Android TV, Google TV, tablets, and phones.
- [x] **TV Banner & Launcher Icon:** `android:banner="@drawable/dialbird_banner"` (`320x180` / TV banner) and `android:icon="@mipmap/ic_launcher"` (`@drawable/ic_launcher_foreground`).
- [x] **10-Foot Navigation, Overscan & Linear Back:** 100% 5-way D-pad navigable UI (including visible channel options buttons + TalkBack `customActions`), official `5%` TV overscan safe margins (`48 dp × 27 dp` on `960×540 dp`), `focusRestorer()`, strictly linear root Back (`TV-DB` + Android 16 Predictive Back-to-Home), desktop `Space`/`Escape` shortcuts, and customizable remote key bindings.
- [x] **TV Voice Search (Privacy-Safe):** Uses `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (system voice dialog) — **zero `RECORD_AUDIO` permission** required.
- [x] **Android TV Home, Handheld-Only PiP & Foldables:** Publishes "Watch Next" / Preview Channel items via `androidx.tvprovider` with `dialbird://` deep-links; restricts media Picture-in-Picture strictly to phones and tablets (compliant with Play TV multitasking guidelines); supports foldable tabletop split playback and large-screen content width caps (`<= 1120 dp`).

### Play Policy & Permissions Hygiene
- [x] **NO `MANAGE_EXTERNAL_STORAGE`:** External USB/SD DVR uses Play-approved Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE` + persistable URI permission); NAS DVR uses pure-Java SMB2/SMB3 restricted to private LAN/RFC1918 addresses.
- [x] **NO `SYSTEM_ALERT_WINDOW`:** Boot Auto-Launch intentionally omitted to remain 100% compliant with Android Background Activity Launch (BAL) restrictions.
- [x] **NO `USE_EXACT_ALARM`:** Uses user-granted `SCHEDULE_EXACT_ALARM` (Android 12+ Alarms & Reminders toggle) for user-scheduled DVR recordings and broadcast reminders. Broadcast reminders notify on app open if denied, while unattended background scheduled DVR recordings require exact-alarm access.
- [x] **NO `REQUEST_INSTALL_PACKAGES` / `RECORD_AUDIO` / Legacy Storage Permissions.**
- [x] **Notifications (`POST_NOTIFICATIONS`):** Requested strictly for active DVR capture progress/stop notifications, interrupted-recording notices after device restart, and opt-in user-scheduled broadcast tune-in reminders. Zero promotional or marketing notifications.
- [x] **Foreground Service Declarations (Play Console → App Content → Foreground service permissions):**
  - `FOREGROUND_SERVICE_SPECIAL_USE` (`RecordingService`, `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`: `"User-initiated and user-scheduled local/LAN DVR live television stream recording to device, external USB/SAF, or private LAN SMB NAS storage."`): Long-running user-initiated or user-scheduled live TV DVR stream capture writing MPEG-TS/HLS segments to device, SAF, or private LAN SMB storage with a persistent user-visible stoppable notification. Uses `specialUse` rather than `dataSync` because API 35/36 enforces a 6-hour rolling `dataSync` timeout that would prematurely abort marathon sports/event DVR schedules, and `mediaPlayback` does not apply to headless stream capture.
  - `FOREGROUND_SERVICE_MEDIA_PLAYBACK` (`MediaPlaybackService`, `foregroundServiceType="mediaPlayback"`, not exported): Strictly opt-in, handheld-only continuation of live TV audio after the user leaves the app on a phone/tablet (Settings → background live audio; off by default). The service is a Media3 `MediaSessionService` that adopts the app's single player `MediaSession` (it never creates a second one), so the foreground notification is the standard Media3 media notification (`DefaultMediaNotificationProvider`, MediaStyle with the session token, Dialbird small icon) with Play/Pause and Stop, and Android shows the system media controls / lockscreen controls / Android 13+ media carousel entry. It starts only when the user backgrounds active, unpaused live playback; it never runs on Android TV/Google TV, while casting, or while a parental-controls session is unlocked, and only for content allowed under the locked parental rules. It stops when the user returns to the app, taps Stop, swipes the app away, closes or switches the player, starts casting, disables the setting, or when playback stays stopped/ended (no long-running idle service).
  - `VodDownloadService` declares `dataSync` and uses `FOREGROUND_SERVICE_DATA_SYNC` for user-initiated offline video downloads.
  - Play Console video/description for the `mediaPlayback` declaration: show enabling background live audio on a phone, starting a live channel, pressing Home, the media notification/lockscreen controls continuing audio, and Stop dismissing the notification and ending playback.

### Binary, Native Alignment, Debug Symbols & Localization Gates
- [x] **API Level:** `minSdk = 29` (Android 10), `compileSdk = 36`, `targetSdk = 36` (Android 16).
- [x] **16 KiB Native Page Alignment & Release ABIs**. The release uses uncompressed `STORED` native libraries, `useLegacyPackaging = false`, and `zipalign -c -P 16 4`. Both `arm64-v8a` and `armeabi-v7a` require ELF `PT_LOAD` alignment of at least `0x4000` and congruent offsets and addresses. The AAB includes matching symbol tables for all five project-built ARMv7 libraries. The LGPL/permissive dependency checks cover libmpv, FFmpeg, Dolby Vision, subtitles and AndroidX graphics. Release AAB/APK targets ARM Android TV, Google TV, phones, and ARM tablets. Debug builds retain `x86_64` for local emulators. SMBJ uses Java.
- [x] **Native Debug Symbols & ProGuard Mapping:** `ndk { debugSymbolLevel = "SYMBOL_TABLE" }` is configured in release builds and R8's `proguard.map` is bundled inside `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map`.
- [x] **7-Locale Packaging:** `androidResources.localeFilters` (`en`, `es`, `fr`, `pt-BR`, `zh-CN`, `hi`, `ar`) + `bundle.language.enableSplit = false` + `res/xml/locales_config.xml` ship our 7 verified locales with zero leaked library locales and instant offline language switching.
- [x] **Signing:** Signed with RSA-4096 Play Store Upload Key (APK Signature Scheme v3) for Google Play App Signing.

### Play Console Store Graphics Checklist (Prepare Before Submitting)
- [ ] **App Icon:** `512 × 512 px` 32-bit PNG (alpha supported).
- [ ] **Feature Graphic:** `1024 × 500 px` PNG/JPEG.
- [ ] **Android TV Banner:** `1280 × 720 px` PNG/JPEG (required to opt into **Android TV** form factor in Play Console → Release → Setup → Advanced settings → Form factors).
- [ ] **Android TV Screenshots:** At least 2 screenshots at `1920 × 1080 px` (16:9) showing OLED onboarding/guide, Sports Hub, Multi-View, or Settings (no personal provider URLs or copyrighted channel streams visible).
- [ ] **Phone & Tablet Screenshots:** At least 2 phone screenshots (9:16) and 7-inch / 10-inch tablet screenshots (optional but recommended for full multi-form-factor approval).

---

## 5. Customizing `privacy_policy_url` & `feedback_endpoint_url`

Both URLs default to `https://dialbird.app/privacy` and `https://dialbird.app/api/feedback` inside a single shared Compose Multiplatform resource file — `android/shared-ui/src/commonMain/composeResources/values/strings.xml` — marked `translatable="false"` so **zero Kotlin source files or translations need changes** if you host them on a different domain.

### Option A — Edit 2 lines directly in `android/shared-ui/src/commonMain/composeResources/values/strings.xml`

Update lines 5–6 with your domain:

```xml
<string name="privacy_policy_url" translatable="false">https://dialbird.app/privacy</string>
<string name="feedback_endpoint_url" translatable="false">https://dialbird.app/api/feedback</string>
```

### Option B — One-Line PowerShell Swap (from repository root)

```powershell
$p='android\shared-ui\src\commonMain\composeResources\values\strings.xml'; (Get-Content -Raw $p) -replace '(<string name="privacy_policy_url" translatable="false">)[^<]+(</string>)', '${1}https://dialbird.app/privacy${2}' -replace '(<string name="feedback_endpoint_url" translatable="false">)[^<]+(</string>)', '${1}https://dialbird.app/api/feedback${2}' | Set-Content -NoNewline -Encoding UTF8 $p
```

After swapping:
1. Ensure `POST https://<your-dialbird-domain>/api/feedback` accepts JSON `{"message": "...", "diagnostics": "..."}` and responds with HTTP `201` and `{"reference": "<case-id>"}` (matching `FeedbackDialog.kt`).
2. Update the **Privacy policy URL** in **Google Play Console → App Content → Privacy Policy** to the exact same `privacy_policy_url`.
3. Rebuild and verify signed artifacts via `powershell -ExecutionPolicy Bypass -File .\android\build-local.ps1`.
