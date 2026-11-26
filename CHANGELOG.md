# Changelog

All notable changes to **Dialbird** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and release versions correspond to `versionName` (`versionCode`) in `android/app/build.gradle.kts`.

---

## [2.4.0] - 2026-11-26 (`versionCode 240`)

Major release finalizing the `com.dialbird.app` standalone architecture, full 7-language internationalization with Arabic RTL, HDR stream telemetry, recurring Team Auto-DVR, LAN SMB2/SMB3 NAS + SAF external DVR storage, background alarm-backed reminders, Continue Watching with playback speed, Android 16 edge-to-edge polish, and multi-model adversarial review hardening.

### Changed — `com.dialbird.app` Platform & Packaging
- Standardized `applicationId`, `namespace`, and all `main` / `test` / `androidTest` source trees under `com.dialbird.app` (`rootProject.name = "Dialbird"`).
- Standardized core classes, resources, database, and storage namespaces: `DialbirdDatabase` (`dialbird.db`, Room schema v4), `DialbirdRootApp`, `DialbirdAppTheme` / `DialbirdTypography`, `Theme.Dialbird`, `DialbirdBackupPayload` (schema v4 with backward-compatible 2.3.x import), `dialbird_prefs`, `dialbird_secrets`, `dialbird_parental`, `dialbird_pairing_tls_ec_p256`, and `dialbird_*` notification channels.
- Isolated `privacy_policy_url` (`https://dialbird.app/privacy`) and `feedback_endpoint_url` (`https://dialbird.app/api/feedback`) as `translatable="false"` entries in `res/values/strings.xml` for one-line domain configuration without Kotlin edits.
- Synchronized Android 16 edge-to-edge window background and status/navigation bar icon appearance directly with the active OLED/Charcoal/Light palette in `MainActivity` and `themes.xml`.
- Configured `ndk { debugSymbolLevel = "SYMBOL_TABLE" }` for release bundles alongside R8 mapping packaging and 16 KiB dual-ABI ELF alignment.

### Added
- **7-Language Internationalization & Full Arabic RTL (`i18n/`):**
  - Extracted 1,150 UI strings and 24 full-sentence `<plurals>` across **English (`en`)**, **Spanish (`es`)**, **Simplified Chinese (`zh-rCN`)**, **Hindi (`hi`)**, **Arabic (`ar` — all 6 CLDR plural forms, full RTL mirroring, Western `0–9` digits)**, **Brazilian Portuguese (`pt-rBR`)**, and **French (`fr`)**.
  - Added native-endonym language switcher on Onboarding Step 0 and Settings → Appearance backed by `AppCompatActivity` + `AppCompatDelegate.setApplicationLocales` + `res/xml/locales_config.xml`, `localeFilters`, and `bundle.language.enableSplit = false`.
  - Added script-aware typography (system fonts & relaxed line height for Chinese/Hindi/Arabic), Unicode-aware channel/EPG search, 7-language LAN QR pairing UI, and strict `MissingTranslation` / `ExtraTranslation` / `StringFormatMatches` / `StringFormatCount` / `RtlHardcoded` Lint gates.
- **HDR Format Detection & Stats for Nerds (`IptvPlayerPool`, `PlayerScreen`):**
  - Added `detectHdrFormat` surfacing `Dolby Vision`, `HDR10+`, `HDR10`, `HLG`, and `SDR` directly inside the player Stats HUD.
- **Recurring Team & Keyword Auto-DVR (`AutoDvrRuleEvaluator`, `AutoDvrRuleEntity`):**
  - Added recurring rules (`TEAM`, `KEYWORD`, `CHANNEL_SHOW`) with one-tap **Auto-Record My Teams**, configurable pre/post overtime padding, parental-lock awareness, overlap deduplication, and automatic scheduling after EPG sync.
- **SMB2/SMB3 NAS & SAF External DVR Storage (`SmbRecordingStorage`, `RecordingService`):**
  - Added pure-Java SMB2/SMB3 LAN NAS recording & direct seeking playback (`SmbMedia3DataSource`) with strict private-LAN/RFC1918 host enforcement, share/path traversal sanitization, encrypted credential storage in `dialbird_secrets`, and a live connection write probe.
  - Added Play-safe external USB/SD DVR folder selection via Android Storage Access Framework (`ACTION_OPEN_DOCUMENT_TREE`), automatic **SMB/NAS → SAF External → Internal** storage cascade, storage badges on recording cards, and **Chase-Play** for active recordings.
- **Background Reminders & Android TV Integration (`reminder/`, `tvhome/`):**
  - Added alarm-backed background broadcast reminders (`ReminderScheduler`, `ReminderAlarmReceiver`) delivering notifications with direct tune-in deep-links (`dialbird://channel/`, `dialbird://replay/`, `dialbird://recording/`).
  - Added **Android TV Home "Watch Next"** preview channel publishing (`TvHomeChannelPublisher` via `androidx.tvprovider`), opt-in Android TV Picture-in-Picture, **TV Voice Search** (`RecognizerIntent.ACTION_RECOGNIZE_SPEECH`, zero `RECORD_AUDIO`), opt-in handheld background live audio (`MediaPlaybackService`), and customizable TV remote key bindings.
- **Continue Watching, Playback Speed & Power-User Controls:**
  - Added persisted `PlaybackProgressEntity` ("Continue Watching") with auto-resume (auto-cleared at `>= 95%`), `0.75x–2.0x` playback speed for replays/catch-up/recordings, one-tap live Catch-Up **Start Over**, opt-in live timeshift buffer, custom caption styling, Multi-View presets, Extra XMLTV EPG sources, on-device Xtream XMLTV override, per-channel rename/custom group/EPG reassignment, and optional Biometric parental unlock.
- **Play Console Submission Kit (`docs/PLAY_STORE_SUBMISSION.md`):**
  - Added ready-to-paste Play Store listing copy, Bring-Your-Own-Playlist policy disclaimer, Data Safety mapping table, IARC & Leanback compliance checklist, and domain customization instructions.

### Fixed (Adversarial Review & QA Hardening)
- **Transport Security & HTTP/HLS Compatibility:** Replaced the over-broad 3-segment HTTP path block with configured-secret matching (raw and URL-encoded) and explicit credential parameter checks, allowed `Referer`/`Origin` in `PUBLIC_HTTP_HEADERS` (still stripped on cross-origin/downgrade), and resolved relative catch-up templates prior to HTTPS-only secret expansion.
- **TV Remote & Accessibility:** Moved `PlexDoubleRingCard` long-press OK detection into `onPreviewKeyEvent` (plus `KEYCODE_MENU`/`KEYCODE_INFO` shortcuts) so holding OK on a TV remote reliably opens the channel context menu; raised unfocused input field outlines to `>= 3.0:1` WCAG non-text contrast across OLED, Charcoal, and Light themes; removed TV focus auto-steal on the Undo toast banner; fixed 1080p TV Welcome Step top clipping.
- **Multi-View, Failover, Replays & Pairing:** Multi-View auto-fill prefers `<= 1080p` peers over 4K; added `BehindLiveWindow` retry cap and backoff in `FailoverCircuitBreaker`; switched `SportsReplayFilter` dedupe to date+category preferring newer `addedEpochSec`; hardened `LanOnboardingServer` with `Origin` validation, payload bounds, and typed `PinCheckResult`.

---

## [2.3.4] - 2026-11-26 (`versionCode 234`)

True-black OLED & adaptive theme system, UI craft upgrades, in-app privacy/feedback flows, and multi-model adversarial review hardening.

### Added & Changed
- **Dialbird Brand & Theme System (`DialbirdTheme.kt`):** Introduced the Dialbird icon/banner assets and 5 adaptive palettes (`Broadcast Dark (OLED)` true `#000000` canvas, `Charcoal Dark`, `Clubhouse Light`, `Follow System`, `Scheduled Light / OLED Dark`) with OLED-safe contrast tokens (`PlexAccentText`, `LocalVideoOverlaySurface`).
- **UI & Feedback Craft (`ClubhouseTextField.kt`, `AdaptiveDialog.kt`, `FeedbackDialog.kt`):** Added Android 16 Predictive Back & TV D-pad-safe text inputs, responsive dialog geometry, in-app redacted feedback submission with enum-only optional diagnostics, and offline `PrivacyPolicyDialog`.
- **Resilience & Test Coverage (`Dialbird232PoliciesTest`, `PlaybackRecoveryRegressionTest`, `GuideSummaryCacheTest`, `ProviderEventsTest`, `androidTest/`):** Expanded unit and instrumentation tests covering Room schema upgrades (`2.json`, `3.json`), TLS pairing, parental access, Stalker imports, partial guide sync, HLS/MPEG-TS recording faults, and Multi-View tile regions.
