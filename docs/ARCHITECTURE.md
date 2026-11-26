# Dialbird — Architecture Overview (`v2.4.0`)

**Dialbird** (`com.dialbird.app`) is a 100% standalone Android TV, Google TV, and Tablet/Phone Live TV, EPG, Sports Hub, and DVR application (`minSdk = 29`, `targetSdk = 36`, `versionCode = 240`). Playlist ingestion, channel classification, XMLTV EPG parsing, ESPN scoreboard matching, encrypted credential storage, multi-target DVR recording, 7-language RTL localization, and multi-stream playback run natively on-device.

---

## Package Structure (`android/app/src/main/java/com/dialbird/app/`)

```text
com/dialbird/app/
├── MainActivity.kt                  # AppCompatActivity host, PiP (TV & handheld), AFR, deep-links, Voice Search & SAF launchers
├── MainViewModel.kt                 # App StateFlows, onboarding, guide/player/sports/multiview/DVR/Auto-DVR/NAS orchestration
├── NavSection.kt                    # Top-level navigation destinations
├── i18n/
│   ├── DialbirdI18n.kt              # 7 supported locales, UiText, AppLocaleContext, Western-digit LocaleFormatters
│   └── DialbirdStringMappers.kt     # Maps canonical DB tokens (buckets, recording status/detail codes) to @StringRes
├── data/
│   ├── config/
│   │   ├── ConfigBackupCodec.kt     # DialbirdBackupPayload v4 JSON export/import (backward-compatible with 2.3.x)
│   │   ├── CredentialStore.kt       # Android Keystore AES-256 secret store (dialbird_secrets) & SmbDvrConfig
│   │   ├── FeatureConfigs.kt        # Remote key bindings, caption style, Multi-View presets, timeshift policies
│   │   ├── LanOnboardingServer.kt   # 7-language local HTTPS pairing with cert fingerprint, PIN lockout & Origin check
│   │   ├── PairingTls.kt            # Ephemeral EC P-256 TLS certificate & SHA-256 fingerprint generator
│   │   ├── ParentalControls.kt      # Local salted PIN verifier, Biometric prompt bridge & content restriction rules
│   │   ├── StreamFieldCipher.kt     # Local AES encryption for private stream & catch-up URLs in Room
│   │   └── StreamUrlResolver.kt     # Live, catch-up & VOD URL builder with SSRF guard & configured-secret protection
│   ├── db/
│   │   ├── Daos.kt                  # Room DAOs, FTS4 + Unicode LIKE search queries & atomic catalog swaps
│   │   ├── DialbirdDatabase.kt      # Room v4 database (dialbird.db), MIGRATION_1_2..3_4 & exported schemas 1..4.json
│   │   └── Entities.kt              # Sources, Channels, Programs, ExtraEpg, Reminders, PlaybackProgress, AutoDvrRules
│   ├── ingest/
│   │   ├── IptvHttpClient.kt        # Shared OkHttp pool, 90s IPv4 DNS cache, HTTP 304 & cross-zone redirect guard
│   │   ├── M3uChannelStorage.kt     # Local SAF M3U document import & staging helper
│   │   ├── M3uStreamParser.kt       # Streaming M3U/M3U8 parser with per-stream pipe header priority
│   │   ├── StalkerPortal.kt         # Stalker/Ministra portal handshake, catalog, EPG & on-demand link resolver
│   │   ├── SyncRepository.kt        # Playlist, primary/extra EPG & Sports Replay VOD sync coordinator
│   │   ├── SyncRequests.kt          # Typed sync request/result contracts
│   │   ├── XmltvStreamParser.kt     # SAX streaming XMLTV parser, SanitizingXmlReader & zero-alloc timestamps
│   │   └── XtreamClient.kt          # Streaming Xtream player_api client, timezone & archive days handling
│   └── mapping/
│       ├── SmartChannelMapper.kt    # Dynamic US local/regional, sports, news, kids & general categorization
│       └── SportsReplayFilter.kt    # Strict allowlist filtering VOD to sports game replays (excludes movies/series)
├── player/
│   ├── ExternalPlayerLauncher.kt    # Optional handoff to external video players with credential-disclosure prompt
│   ├── FailoverCircuitBreaker.kt    # Alternate feed promotion, BehindLiveWindow cap & cooldown backoff
│   ├── IptvPlayerPool.kt            # Media3 ExoPlayer pool (HDR detection, AFR, speed, timeshift, captions, SMB)
│   ├── MediaPlaybackService.kt      # Opt-in handheld background live audio ForegroundService (mediaPlayback)
│   ├── MultiViewBudgetPolicy.kt     # Source connection slots, <=1080p preference & hardware decoder cap planner
│   └── ViewerTransport.kt           # Playback transport state & capacity coordination
├── recording/
│   ├── AutoDvrRuleEvaluator.kt      # Recurring TEAM / KEYWORD / CHANNEL_SHOW matcher & overlap deduplicator
│   ├── LiveCapture.kt               # Resilient MPEG-TS (with reconnect) & HLS/fMP4 stream capture engine
│   ├── Recording.kt                 # Room Recording entity, DetailCodes, storage labels & Chase-Play URI resolver
│   ├── RecordingScheduler.kt        # Exact/inexact AlarmManager scheduling, overtime padding & SMB/SAF/local cleanup
│   ├── RecordingService.kt          # dataSync ForegroundService with SMB -> SAF -> Internal storage cascade
│   ├── SmbRecordingStorage.kt       # Pure-Java SMB2/SMB3 LAN NAS writer, probe & Media3 SmbMedia3DataSource
│   └── StreamCapacity.kt            # Shared provider connection budget arbiter between Live, Multi-View & DVR
├── reminder/
│   ├── ReminderAlarmReceiver.kt     # Broadcast receiver posting localized reminder notifications & tune-in intents
│   └── ReminderScheduler.kt         # AlarmManager scheduling & boot/time-change restoration for reminders
├── sports/
│   ├── EspnClient.kt                # ESPN scoreboard polling, cache eviction & ThreadLocal ISO formatters
│   ├── FeedHealthStore.kt           # Per-channel stream health & failover scoring
│   ├── GuideSummaryCache.kt         # Fast guide summary & current/next show cache
│   ├── ProviderEvents.kt            # Provider live-event channel parsing & matching
│   ├── SportsChannelMatcher.kt      # Dynamic local/regional buckets, live feed & date-aware VOD matching
│   ├── SportsConfigLoader.kt        # Loads 49 US DMAs / 13 leagues / 166 teams (defaultEnabled = false)
│   └── SportsModels.kt              # Typed GameStatusCategory, PrimaryActionKind & locale-aware date formatting
├── tvhome/
│   └── TvHomeChannelPublisher.kt    # Android TV Home "Watch Next" / Preview Channel publisher (androidx.tvprovider)
└── ui/
    ├── AdaptiveDialog.kt            # Responsive TV / Tablet / Phone dialog container with safe insets
    ├── BadgeVectors.kt              # Vector badges & channel/league indicators
    ├── DialbirdRootApp.kt           # Root navigation UI, remote key routing, PiP, Sleep Timer & Voice Search
    ├── browse/
    │   └── BrowseScreens.kt         # Live Channels, Sports Replays VOD, Continue Watching & Unicode search
    ├── guide/
    │   └── TvGuideScreen.kt         # Virtualized EPG grid, Preview-in-Guide, Guide Search, Date Jump & reminders
    ├── multiview/
    │   └── MultiViewScreen.kt       # Dynamic multi-stream grid, saved presets & per-tile audio isolation
    ├── onboarding/
    │   └── OnboardingScreen.kt      # 5-step onboarding with 7-language endonym picker & BYOP disclaimer
    ├── player/
    │   └── PlayerScreen.kt          # Fullscreen OSD, Stats for Nerds (HDR badge), speed, Start Over & AV controls
    ├── recording/
    │   └── RecordingsScreen.kt      # Saved/active/scheduled recordings, Auto-DVR rules, Chase-Play & SavedPlayer
    ├── settings/
    │   ├── FeedbackDialog.kt        # Redacted support feedback & opt-in enum-only diagnostics submission
    │   ├── ParentalSettings.kt      # Local PIN, Biometric unlock & content restriction selectors
    │   ├── SettingsScreen.kt        # Language, themes, DVR/SMB NAS config, Extra EPG, key bindings & Privacy Policy
    │   └── SourceSetupDialogs.kt    # Xtream (+ XMLTV override), M3U, Stalker & 7-language LAN QR setup dialogs
    ├── sports/
    │   └── SportsScreen.kt          # Live Sports Center with scoreboards, replays & feed pickers
    └── theme/
        ├── ClubhouseTextField.kt    # Predictive-Back & TV D-pad-safe text fields (forceLtr for URLs/hosts)
        ├── DialbirdTheme.kt         # 5 adaptive palettes (OLED Dark, Charcoal, Light, System, Scheduled)
        └── PlexTheme.kt             # Script-aware typography, RTL shimmer, focus rings & channel context menu
```

---

## Core Design Flows

1. **7-Language Localization & RTL Architecture (`i18n/`)**
   - `AppCompatActivity` + `AppCompatDelegate.setApplicationLocales` + `res/xml/locales_config.xml` govern locale switching across `en`, `es`, `zh-rCN`, `hi`, `ar` (RTL), `pt-rBR`, and `fr`.
   - `androidResources.localeFilters` strips third-party AAR locales while `bundle.language.enableSplit = false` guarantees instant offline switching.
   - `LocaleFormatters` enforces Western numerals (`-u-nu-latn`) for scores, resolutions, and broadcast clocks in Arabic and Hindi; `DialbirdAppTheme` switches to system fonts with relaxed line heights for non-Latin scripts while preserving the serif `Dialbird` brand wordmark.
2. **Market Personalization & Scoped Content Pipeline (`SyncRepository` + `SportsReplayFilter`)**
   - `assets/default_sports_config.json` ships **49 US DMAs across 6 regions**, **13 leagues**, and **166 teams** with `defaultEnabled = false` (`0` pre-enabled favorites).
   - **Live TV**: Ingested via `M3uStreamParser`, `XtreamClient`, or `StalkerPortal`, categorized by `SmartChannelMapper`, and persisted via `__stg__` atomic staging swaps in `DialbirdDatabase`.
   - **EPG & Catch-Up**: Parsed via streaming SAX in `XmltvStreamParser` (primary provider EPG + `ExtraEpgSourceEntity` feeds), with `SanitizingXmlReader` entity handling and Howard Hinnant zero-allocation date math.
   - **Sports Replays Only**: VOD passes strictly through `SportsReplayFilter` so general Movies and TV Series libraries are excluded.
3. **Resilient Playback, HDR Telemetry & Multi-View (`IptvPlayerPool` + `MultiViewBudgetPolicy`)**
   - Supports True AFR (`Off`, `Seamless Only`, `Always Match`), real-time HDR format inspection (`Dolby Vision`, `HDR10+`, `HDR10`, `HLG`, `SDR`), `PlaybackProgressEntity` Continue Watching resume, `0.75x–2.0x` playback speed, live Catch-Up Start Over, opt-in live timeshift back-buffer, custom captions, HDMI passthrough / Stereo Downmix, Audio Sync Offset, HW/SW codec selection (with Jellyfin FFmpeg), `prepGen`-fenced retries, and a 14s stall watchdog.
   - **Multi-View** activates dynamically when enabled sources supply `>= 2` concurrent connections and `probeRecommendedDecoderCap` reports `>= 2` hardware decoders, preferring `<= 1080p` peers during auto-fill and keeping non-focused tiles muted.
4. **Multi-Target DVR, Auto-DVR & LAN SMB Storage (`recording/`)**
   - `AutoDvrRuleEvaluator` runs after EPG syncs and rule updates to schedule non-overlapping upcoming programs matching `TEAM`, `KEYWORD`, or `CHANNEL_SHOW` rules while respecting parental restrictions.
   - `RecordingService` executes a clean storage cascade: **LAN SMB2/SMB3 NAS** (private RFC1918/LAN-only via `SmbRecordingStorage`) → **External SAF Folder** (`ACTION_OPEN_DOCUMENT_TREE`) → **Internal `noBackupFilesDir`**. Saved NAS recordings stream with full seek and playback speed via `SmbMedia3DataSource`; active recordings support immediate Chase-Play.
5. **Security, Privacy & Play Policy Boundaries**
   - Secrets (`dialbird_secrets`) and stream URLs (`StreamFieldCipher`) are encrypted locally with Android Keystore AES-256 (`allowBackup="false"`, `data_extraction_rules.xml`).
   - `StreamUrlResolver` & `IptvHttpClient` enforce SSRF/cross-zone redirect guards, block configured secrets (raw and URL-encoded) over plaintext HTTP, and resolve relative catch-up templates prior to HTTPS-only secret expansion.
   - Zero ads, zero analytics SDKs, zero `MANAGE_EXTERNAL_STORAGE`, zero `SYSTEM_ALERT_WINDOW`, and zero `RECORD_AUDIO`.
