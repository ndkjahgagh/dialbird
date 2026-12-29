# Dialbird: Google Play Console Submission Kit (`v3.9.1`)

Use this checklist to prepare **Dialbird 3.9.1** (`com.dialbird.app`) for Google Play. The source defaults to version code `394`. Verification uses provisional code `395`. Check every track and draft for an unused code before signing the final bundle, and confirm the version in its manifest before upload.

### Materials for review

- Store listing text
- Policy and Data Safety declarations
- IARC content rating questions
- Android TV and Leanback checks
- Public privacy policy and private feedback service checks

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
- **Pricing** is free, with no ads, in-app purchases or paywalls.

### Short Description (80 characters maximum)

```text
Live TV, guide, DVR and sports scores for your own IPTV and media sources.
```

### Full Description (4,000 characters maximum)

```text
BRING YOUR OWN CONTENT
Dialbird plays media from sources you are authorized to use. It supplies no channels, playlists, subscriptions, program guides, movies or streams. Dialbird is independent of content providers.

Watch live TV, search the guide and schedule recordings on Android TV, Google TV, tablets and phones. Dialbird is free and will never have paywalls.

CONNECT YOUR OWN SOURCES
• M3U/M3U8 playlists (URL or local file), Xtream-compatible API accounts with an optional custom XMLTV guide, and MAC-portal (Stalker-compatible) services.
• HDHomeRun-compatible OTA network tuners on your home network.
• Sync channel numbers, names, groups, logos and order from a self-hosted IPTV manager.
• Extra XMLTV guide feeds, selective channel-group import for large playlists, per-channel renaming, regrouping and guide mapping, and a backup feed per channel.
• Set up from your phone or laptop over encrypted local HTTPS (QR code + PIN), or copy your setup to another TV on the same network.

LIVE TV, GUIDE & ON DEMAND
• Fast channel zapping, a virtualized programme guide with search, date jump and preview, catch-up Start Over where your source supports it, and broadcast reminders.
• Browse movies and series from a personal media server or enable your provider’s optional on-demand library.

SPORTS HUB
• Pick your local markets and favorite teams (none pre-selected) to see live scores and sports schedules, find matching live channels and game replays from your own sources, and switch between alternate feeds with automatic failover.
• Optional, spoiler-safe in-player score alerts for teams you follow.

DVR, AUTO-RECORD & SHARED NAS LIBRARY
• Record live TV, schedule from the guide, or create recurring auto-record rules for teams, keywords or shows, with pre-roll and overtime padding.
• Watch recordings while they are still capturing, with backup-feed failover mid-recording and broadcast ad-break cue detection (Off / Prompt / Auto-Skip).
• Save to device storage, a USB/SD folder (Android Storage Access Framework), or a home-network SMB NAS share, with a shared library across your household TVs.

PLAYBACK
• Automatic frame rate switching, HDMI passthrough, stereo downmix, audio sync offset and custom captions.
• Stats overlay with HDR format detection (Dolby Vision, HDR10+, HDR10, HLG, SDR).
• Optional live timeshift (up to 2 minutes), Continue Watching, and 0.75x–2.0x speed for replays and recordings.
• Multi-View (2-Split, 2x2, 1+3) with per-tile audio when your sources and device allow it.
• Phones & tablets: Picture-in-Picture, optional background audio with system media controls, foldable tabletop mode, and Google Cast. Android TV: voice search, custom remote buttons, and Home screen "Watch Next" cards.
• Four themes (Light, Dark OLED, System, Scheduled).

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

Review these draft answers against the release build, SDK configuration and hosted support service before submitting. See `PrivacyPolicyDialog.kt`, `FeedbackDialog.kt`, `CredentialStore.kt` and `AndroidManifest.xml`.

### High-Level Questionnaire Answers

| Play Console Question | Answer | Rationale / Code Verification |
| :--- | :--- | :--- |
| Does your app collect or share any of the required user data types? | **Yes** | Voluntary user-initiated Feedback (`FeedbackDialog`) / privacy inquiries, plus automatic encrypted Cast discovery/session diagnostics sent to Google by the Google Cast SDK (`play-services-cast-framework`) on mobile/tablet devices with Google Play Services (never initialized on Android TV). Zero ad SDKs, zero Ad ID (`AD_ID` removed), zero developer analytics. |
| Is all of the user data collected by your app encrypted in transit? | **Yes** | The app submits feedback directly over HTTPS with redirects disabled. The web privacy form also uses HTTPS. Review the data flows of bundled SDKs separately. |
| Which of the following methods of account creation does your app support? | **My app does not allow users to create an account** | Dialbird requires no user account or login. |
| Do you provide a way for users to request that their data is deleted? | **Yes** | Local data is cleared via Settings, Android app storage reset, or uninstall. Optional feedback/privacy inquiries return a **Case Reference ID** that users can cite on the publisher privacy form to request deletion. |
| Does your app contain ads? | **No** | Zero ad SDKs, zero ad networks, zero sponsorships. |

### Data Types Mapping Table

| Play Data Safety Category | Data Type | Collected? | Shared? | Optional? | Purpose(s) | Exact Dialbird Implementation |
| :--- | :--- | :---: | :---: | :---: | :--- | :--- |
| **App info and performance** | Diagnostics | **Yes** | No | **Yes** *(feedback log)* / **No** *(Google Cast SDK on mobile/tablet)* | App functionality, Developer communications | (1) When the user selects **Include diagnostic log** and sends feedback, Android includes the app version, Android API level and up to 16 timestamped event codes. An event can include a failure reason. (2) On mobile phones and tablets with Google Play Services, `play-services-cast-framework` automatically transmits encrypted Cast discovery, session, and diagnostic telemetry to Google (never initialized on Android TV). |
| **App activity** | App interactions *(Google Cast SDK on mobile/tablet)* | **Yes** *(SDK automatic on handhelds)* | No | No | App functionality, Analytics *(Google Cast SDK)* | Automatic Cast button/session interaction metrics collected by Google Play Services Cast SDK on mobile/tablet devices per Google's Cast Android Sender Data Disclosure (not shared with third parties; never initialized on Android TV). |
| **Messages** | Other in-app messages (support feedback) | **Yes** | No | **Yes** (user-initiated only) | Developer communications | Only when the user voluntarily submits text in **Send feedback**. Client-side regex redacts URLs (`https?://...`), `user`/`pass`/`token`/`authorization`/`mac` fields, and MAC addresses before transmission. The site stores the redacted message, optional diagnostic text, submission time and case reference in a private Cloudflare D1 database in the publisher account. The app displays the reference after delivery. |
| **Personal info** | Email address | **No** *(in-app)* / **Optional** *(web privacy form)* | No | **Yes** | Developer communications | The app feedback form does not request an email address. The separate [privacy inquiry form](https://dialbird.pages.dev/privacy#contact) requires a reply email and message. The private database stores both with the submission time and case reference for responses and deletion requests. |
| **Device or other IDs** | Cast SDK device/app-set identifiers *(Google Cast SDK on mobile/tablet)* & transient IP address *(voluntary support contact & user-initiated / public API fetches)* | **Yes** *(Google Cast SDK on mobile/tablet)* / **Transient** *(support contact & API fetches)* | No | **No** *(Google Cast SDK on mobile/tablet)* / **Yes** *(support contact & opt-in services)* | App functionality, Analytics *(Google Cast SDK)*, Developer communications, Fraud/abuse prevention | On mobile phones and tablets with Google Play Services, `play-services-cast-framework` (`datatransport`) automatically collects device/app-set identifiers and encrypted Cast diagnostics per Google's Cast Android Sender Data Disclosure (never initialized on Android TV; `com.google.android.gms.permission.AD_ID` is explicitly stripped via `tools:node="remove"`). The support service derives an hourly rotating rate-limit key from the request IP. Neither the raw IP nor that key is stored in the support case table. HTTPS request metadata also applies to direct GET requests to ESPN's public scoreboard API (`site.api.espn.com`) containing only requested league/team codes, and user-enabled integrations: Plex (`plex.tv` PIN sign-in and the user's own Plex Media Server), TMDB (`api.themoviedb.org` when the user supplies their own token), IntroDB (`api.introdb.app` when intro skip markers are enabled), user-configured DNS-over-HTTPS (DoH), and user-configured SMB NAS or WebDAV servers for encrypted personal sync — zero developer analytics, zero account tokens collected by Dialbird, and zero viewing history server. Direct connections to user-configured IPTV providers and self-hosted servers (Dispatcharr, Jellyfin, HDHomeRun tuners, Plex, SMB/WebDAV) go directly from the user's device to those hosts under their respective policies. |
| **Location, Contacts, Photos/Videos, Audio, Files, Financial, Health, Web Browsing** | All other Play Data Safety types | **No** | No | N/A | N/A | Not collected or shared by Dialbird. `com.google.android.gms.permission.AD_ID` is explicitly stripped via `tools:node="remove"` and verified by `build-local.ps1`. |

### Strictly On-Device Data (Not Collected by Developer)
- **Provider, Server & NAS Credentials:** Xtream passwords, M3U auth tokens, Stalker MAC/credentials, Dispatcharr URLs/XC credentials, Plex tokens, Jellyfin access tokens, optional TMDB token, WebDAV sync credentials, and LAN SMB/NAS credentials are encrypted locally via Android Keystore AES-256 (`EncryptedSharedPreferences` in `dialbird_secrets`), and private stream/catch-up URLs in Room are encrypted via `StreamFieldCipher`. `android:allowBackup="false"` and `data_extraction_rules.xml` prevent Google Drive cloud backup and D2D transfer of secrets.
- **Parental Controls:** Salted PIN verifier and restricted channel/group/replay rules remain strictly on-device (`dialbird_parental`) and are excluded from backups.
- **Library, Preferences & DVR Recordings:** Channels, EPG data, favorites, reminders, Continue Watching progress, Auto-DVR rules, Multi-View presets, and recorded media files stay exclusively on the user's device, user-selected SAF folder, or user-configured local LAN NAS.
- **Ephemeral LAN QR Setup & TV Quick Clone:** Local HTTPS pairing/cloning server (`LanOnboardingServer`) runs only while the user opens pairing or clone setup and stops immediately on close; protected by a screen-verified TLS certificate fingerprint (`>= 32` hex chars, never broadcast over UDP) and an ephemeral 6-digit PIN.
- **Config Backups & External Players:** Optional JSON exports default to sanitized (credentials omitted and credentialed EPG URLs redacted); full credential backups require a user passphrase (`PBKDF2-HMAC-SHA256` 600,000 iterations + `AES-256-GCM` v10 envelope) and cannot be exported or copied in plaintext. Launching an external video player displays a credential-disclosure warning first.

---

## 3. Content Rating (IARC) Guidance

Review **App Content → Content ratings (IARC)** against the Android build you intend to submit. Record the category and answers shown in Play Console.

- Review the included demo video, the offline Family Library and access to user-configured sources separately when answering content questions.
- **User Interaction / Social Sharing:** **No** — no chat rooms, user-generated public feeds, or social messaging.
- **Shares User Location:** **No**.
- **Digital Purchases:** **No** (unless monetization is added in a future release).
- **Parental Controls:** Supported locally via PIN (and optional biometric unlock) and Household Profiles (including Kids Mode), restricting Settings, channel groups, individual channels, associated recordings, sports replays, and On-Demand libraries.
- Record the assigned regional ratings after the questionnaire is complete.

### Family Library and audience review

- [ ] Check the first-launch year-of-birth screen on phone and TV. The app remembers the selected experience and discards the year. Verify this behavior after a restart.
- [ ] Verify that managing the offline library and leaving the restricted experience require the appropriate adult access. Test PIN setup, incorrect PINs and recovery.
- [ ] Add a parent-reviewed MP4 and play it offline. Confirm that removal deletes the private copy and leaves the original file intact.
- [ ] Review the target audience, Families, Data Safety and privacy answers against these flows, the bundled demo and the SDKs enabled in the submitted build.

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
- [ ] Verify DVR progress and stop actions, interrupted-recording notices, scheduled tune-in reminders, video download progress and the optional background audio controls. Check notification behavior with `POST_NOTIFICATIONS` both granted and denied.
- [x] **Foreground Service Declarations (Play Console → App Content → Foreground service permissions):**
  - `FOREGROUND_SERVICE_SPECIAL_USE` (`RecordingService`, `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`: `"User-initiated and user-scheduled local/LAN DVR live television stream recording to device, external USB/SAF, or private LAN SMB NAS storage."`): Long-running user-initiated or user-scheduled live TV DVR stream capture writing MPEG-TS/HLS segments to device, SAF, or private LAN SMB storage with a persistent user-visible stoppable notification. Uses `specialUse` rather than `dataSync` because API 35/36 enforces a 6-hour rolling `dataSync` timeout that would prematurely abort marathon sports/event DVR schedules, and `mediaPlayback` does not apply to headless stream capture.
  - `FOREGROUND_SERVICE_MEDIA_PLAYBACK` (`MediaPlaybackService`, `foregroundServiceType="mediaPlayback"`, not exported): Strictly opt-in, handheld-only continuation of live TV audio after the user leaves the app on a phone/tablet (Settings → background live audio; off by default). The service is a Media3 `MediaSessionService` that adopts the app's single player `MediaSession` (it never creates a second one), so the foreground notification is the standard Media3 media notification (`DefaultMediaNotificationProvider`, MediaStyle with the session token, Dialbird small icon) with Play/Pause and Stop, and Android shows the system media controls / lockscreen controls / Android 13+ media carousel entry. It starts only when the user backgrounds active, unpaused live playback; it never runs on Android TV/Google TV, while casting, or while a parental-controls session is unlocked, and only for content allowed under the locked parental rules. It stops when the user returns to the app, taps Stop, swipes the app away, closes or switches the player, starts casting, disables the setting, or when playback stays stopped/ended (no long-running idle service).
  - `VodDownloadService` declares `dataSync` and uses `FOREGROUND_SERVICE_DATA_SYNC` for user-initiated offline video downloads.
  - Play Console video/description for the `mediaPlayback` declaration: show enabling background live audio on a phone, starting a live channel, pressing Home, the media notification/lockscreen controls continuing audio, and Stop dismissing the notification and ending playback.

### Binary, Native Alignment, Debug Symbols & Localization Gates
- [x] **API Level:** `minSdk = 29` (Android 10), `compileSdk = 37.2`, `targetSdk = 36` (Android 16).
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

## 5. Privacy and feedback release checks

| Destination | URL |
| --- | --- |
| Play Console privacy policy and TV QR code | [https://dialbird.pages.dev/privacy](https://dialbird.pages.dev/privacy) |
| Privacy inquiries and deletion requests | [https://dialbird.pages.dev/privacy#contact](https://dialbird.pages.dev/privacy#contact) |
| App feedback (JSON POST only) | `https://dialbird.pages.dev/api/feedback` |

Android, Android TV, Google TV, Fire TV and desktop builds share `privacy_policy_url` and `feedback_endpoint_url` in [Compose resources](../android/shared-ui/src/commonMain/composeResources/values/strings.xml). The contact action appends `#contact` to the policy URL. The [Apple string catalog](../apple/Dialbird/Resources/Localizable.xcstrings) has a separate `privacy_policy_url`. iOS and iPadOS open that link and tvOS displays it. When changing hosts, update both resource files, rebuild the clients and check the packaged URLs.

1. Open the policy from a signed-out browser on another network. Confirm an anonymous HTTPS GET returns HTTP 200 and readable Dialbird policy text without a login or challenge. Scan the privacy QR code on the TV and check the same page opens. Follow the contact link and confirm the form is visible.
2. Send a synthetic test message to the feedback endpoint from an authorized test client. Use `Content-Type: application/json` and `{"message":"Dialbird release check","diagnostics":"Synthetic example"}`. The diagnostics field is optional. The app expects HTTP 201 and a JSON body such as `{"reference":"case-id"}` with a nonempty reference, at most 8 KiB and no redirect. A browser GET to the feedback endpoint should return HTTP 405.
3. Test the web inquiry form separately with a controlled reply address. Verify both returned references against the private inbox. Keep provider URLs, credentials, real diagnostics and customer information out of test messages. A deletion request needs staff follow-up.
4. In **Google Play Console → App content → Privacy policy**, save the policy URL above. Review the Data safety answers against the deployed service and the exact build being submitted.
