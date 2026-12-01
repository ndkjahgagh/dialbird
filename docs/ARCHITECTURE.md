# Dialbird Architecture (`v3.1.0`)

**Dialbird** (`com.dialbird.app`) is a 100% standalone Live TV, EPG, Sports Hub, and DVR application for Android TV, Google TV, tablets, and phones.
- Build targets: `minSdk = 29`, `targetSdk = 36`, `versionCode = 310`, Room schema v8.
- Everything runs natively on the device, with no companion server:
  - playlist ingestion and channel classification;
  - XMLTV EPG parsing and ESPN scoreboard matching;
  - encrypted credential storage;
  - multi-target DVR recording;
  - 7-language RTL localization;
  - multi-stream playback.

---

## Package Structure (`android/app/src/main/java/com/dialbird/app/`)

```text
com/dialbird/app/
├── DialbirdApplication.kt           # Application entry point
├── MainActivity.kt                  # AppCompatActivity host, PiP (handheld), AFR, deep-links, Voice Search & SAF launchers
├── MainViewModel.kt                 # Single MainUiState owner: player core (open/close/failover/timeshift), cast
│                                    #   execute/commit core, catalogue projection and thin facades over vm/ controllers
├── NavSection.kt                    # Top-level navigation destinations
├── vm/                              # Domain controllers composed by MainViewModel (see "Controller Architecture")
│   ├── SourceSyncController.kt      # Source CRUD, sync jobs, group picker, HDHomeRun/Dispatcharr probes & Dispatcharr watcher
│   ├── DvrController.kt             # Recordings, Auto-DVR rules, SAF/SMB storage config & NAS library
│   ├── ReminderController.kt        # Broadcast reminders & foreground reminder handler
│   ├── SportsController.kt          # Leagues/teams/markets, scoreboards, replay matching & score alerts
│   ├── MultiViewController.kt       # Multi-View tiles, presets, decoder cap & audio focus
│   ├── CastSessionController.kt     # Cast session lifecycle, resume rehydration & sleep-timer handoff
│   ├── JellyfinController.kt        # Jellyfin login, libraries, shelves, artwork auth & playback requests
│   ├── IptvVodController.kt         # IPTV provider VOD (Xtream/Stalker/M3U) browsing, paging & detail sheet
│   ├── LanOnboardingController.kt   # LAN QR phone setup and TV-to-TV clone sessions
│   ├── ToastController.kt           # Transient toast queue & timing
│   └── core/                        # DomainController base, UiStateAccess, PlaybackHost, Strings and
│                                    #   per-domain platform ports (DvrPlatform, SourceSyncPlatform, CastPorts, ...)
├── cast/
│   ├── CastStreamPlanner.kt         # Validates/adapts playback URLs for the Google Default Media Receiver
│   ├── CastUiComponents.kt          # Route picker, mini-controller & Cast remote overlay
│   ├── DialbirdCastController.kt    # Handheld-only Cast SDK wrapper (never initialized on TV)
│   └── DialbirdCastOptionsProvider.kt
├── i18n/
│   ├── DialbirdI18n.kt              # 7 supported locales, UiText, AppLocaleContext, Western-digit LocaleFormatters
│   └── DialbirdStringMappers.kt     # Maps canonical DB tokens (buckets, recording status/detail codes) to @StringRes
├── data/
│   ├── config/
│   │   ├── ConfigBackupCodec.kt     # Backup schema v8 (v7 when no Dispatcharr source) + v6 encrypted envelope
│   │   ├── CredentialStore.kt       # Android Keystore AES-256 secret store (dialbird_secrets), SourceSecrets & SmbDvrConfig
│   │   ├── FeatureConfigs.kt        # Remote key bindings, caption style, Multi-View presets, timeshift policies
│   │   ├── LanOnboardingServer.kt   # 7-language local HTTPS pairing (cert fingerprint, LanPinAttemptLimiter, Origin check)
│   │   ├── LanPlaylistEditorHandler.kt # LAN web playlist/EPG editor (/editor) & SMB NAS tab
│   │   ├── LanTvCloneClient.kt      # TV-to-TV clone client (typed Security Code before certificate pinning)
│   │   ├── PairingTls.kt            # Ephemeral EC P-256 TLS certificate & SHA-256 fingerprint generator
│   │   ├── ParentalControls.kt      # Salted PIN verifier, fail-closed biometric key & restriction rules
│   │   ├── ParentalGate.kt          # Single parental evaluator for catalog, TV Home, DVR, search, VOD & imports
│   │   ├── StartupCatalogCache.kt   # Secret-free fast-startup channel cache
│   │   ├── StreamFieldCipher.kt     # Local AES encryption for private stream & catch-up URLs in Room
│   │   └── StreamUrlResolver.kt     # Live/catch-up/VOD URL builder, SSRF guard, source-scoped private-LAN policy
│   ├── db/
│   │   ├── Daos.kt                  # Room DAOs, FTS4 + Unicode LIKE search queries & atomic catalog swaps
│   │   ├── DialbirdDatabase.kt      # Room v8 database (dialbird.db), MIGRATION_1_2..7_8 & exported schemas 1..8.json
│   │   └── Entities.kt              # SourceType (incl. DISPATCHARR), Sources, Channels, Programs, ExtraEpg, Reminders, ...
│   ├── ingest/
│   │   ├── DispatcharrClient.kt     # Dispatcharr version/discover/M3U fetch, connection probe & LAN discovery
│   │   ├── DispatcharrIngest.kt     # Unmodified M3U ingest, origin pinning, XC EPG id remap & change fingerprint
│   │   ├── DispatcharrModels.kt     # DispatcharrConfig, probe result & error types
│   │   ├── DispatcharrPolicies.kt   # Connection budget (TunerCount), refresh decision & failover-hop policy
│   │   ├── DispatcharrUrls.kt       # Base-URL normalization and /output/m3u, /output/epg, get.php, xmltv.php, /hdhr URLs
│   │   ├── HdHomeRunClient.kt       # UDP discovery, discover.json & lineup.json (host[:port][/path] bases)
│   │   ├── IptvHttpClient.kt        # Shared OkHttp pool, 90s IPv4 DNS cache, HTTP 304, origin-zone/LAN tagging
│   │   ├── M3uChannelStorage.kt     # Local SAF M3U document import & staging helper
│   │   ├── M3uStreamParser.kt       # Streaming M3U/M3U8 parser with per-stream pipe header priority
│   │   ├── SourceGroupFilter.kt     # Selective channel-group allowlist (includedGroupsJson)
│   │   ├── StalkerPortal.kt         # Stalker/Ministra portal handshake, catalog, EPG & on-demand link resolver
│   │   ├── SyncRepository.kt        # Playlist/EPG/replay sync coordinator, Dispatcharr change check & PeriodicSyncWorker
│   │   ├── SyncRequests.kt          # Cancellable in-flight request registry
│   │   ├── XmltvStreamParser.kt     # SAX streaming XMLTV parser (interleaved <channel>/<programme> safe)
│   │   └── XtreamClient.kt          # Streaming Xtream player_api client, timezone & archive days handling
│   ├── mapping/
│   │   ├── CatalogSortPolicy.kt     # Shared catalog filtering & sorting (Dispatcharr rows skip title optimisation)
│   │   ├── CountryChannelFilter.kt  # Country detection & filter (never applied to Dispatcharr)
│   │   ├── SmartChannelMapper.kt    # Local/regional/sports/news/kids categorization; mapDispatcharrCandidate keeps server metadata
│   │   ├── SportsReplayFilter.kt    # Allowlist filtering of sports game replays
│   │   └── TitleOptimizer.kt        # Display-time channel title cleaner
│   └── sync/
│       └── PlaybackActivityGate.kt  # Defers heavy background writes while playback/Cast is active
├── jellyfin/                        # JellyfinClient & models (user's own Jellyfin server, On-Demand tab)
├── vod/                             # IptvVodRepository (lazy, in-memory IPTV provider VOD) & models
├── player/
│   ├── DeviceMediaCapabilities.kt   # Prewarmed decoder snapshot + live HDMI/HDR/passthrough queries
│   ├── DeviceProfile.kt             # Device memory tiering & resource budgets
│   ├── DynamicAdaptiveLoadControl.kt # In-place live/VOD/Multi-View buffering policies
│   ├── ExternalPlayerLauncher.kt    # Optional external player handoff behind a credential-disclosure gate
│   ├── FailoverCircuitBreaker.kt    # Alternate feed promotion, BehindLiveWindow cap & cooldown backoff
│   ├── IptvPlayerPool.kt            # Media3 ExoPlayer pool (HDR detection, AFR, speed, timeshift, captions, SMB, MediaSession)
│   ├── MediaPlaybackService.kt      # Opt-in handheld background live audio: Media3 MediaSessionService (mediaPlayback FGS) adopting the pool session
│   ├── MultiViewBudgetPolicy.kt     # Source connection slots (shared per Dispatcharr server), <=1080p preference & decoder cap
│   ├── VerifiedStreamStatsStore.kt  # Bounded verified resolution/FPS/HDR badges per channel
│   ├── VodReplayCache.kt            # Storage-budgeted disk cache for progressive Sports Replay VOD
│   └── ViewerTransport.kt           # Playback transport state & capacity coordination
├── recording/
│   ├── AutoDvrRuleEvaluator.kt      # Recurring TEAM / KEYWORD / CHANNEL_SHOW matcher & overlap deduplicator
│   ├── CommercialSkipDetector.kt    # SCTE-35 splice cue scanner
│   ├── LiveCapture.kt               # Resilient MPEG-TS & HLS/fMP4 capture with throttled HLS playlist writes
│   ├── Recording.kt                 # Room Recording entity, DetailCodes, storage labels & Chase-Play URI resolver
│   ├── RecordingScheduler.kt        # Exact/inexact alarms, background-start policy, overtime padding & cleanup
│   ├── RecordingService.kt          # specialUse foreground service with SMB -> SAF -> Internal storage cascade
│   ├── SmbRecordingStorage.kt       # Pure-Java SMB2/SMB3 LAN NAS writer, probe & SmbMedia3DataSource
│   ├── SmbSharedDvrIndex.kt         # Whole-home shared NAS DVR index
│   └── StreamCapacity.kt            # Shared provider connection budget (ProviderQuota.DEVICE_LIMIT = 5)
├── reminder/
│   ├── ReminderAlarmReceiver.kt     # Localized reminder notifications & tune-in intents
│   └── ReminderScheduler.kt         # AlarmManager scheduling & boot/time-change restoration
├── sports/
│   ├── EspnClient.kt                # ESPN scoreboard polling & cache eviction
│   ├── FeedHealthStore.kt           # Per-channel stream health & failover scoring
│   ├── GuideSummaryCache.kt         # Fast guide summary & current/next show cache
│   ├── ProviderEvents.kt            # Provider live-event channel parsing & matching
│   ├── ScoreAlertMonitor.kt         # Opt-in score alert pill (cooldown with pending-change coalescing)
│   ├── SportsChannelMatcher.kt      # Local/regional buckets, live feed & date-aware VOD matching
│   ├── SportsConfigLoader.kt        # Loads 49 US DMAs / 13 leagues / 166 teams (defaultEnabled = false)
│   └── SportsModels.kt              # Typed game status, primary actions & locale-aware formatting
├── tvhome/
│   ├── TvHomeChannelPublisher.kt    # Android TV Home "Watch Next" / Preview Channel publisher
│   ├── TvHomeInitializeReceiver.kt  # INITIALIZE_PROGRAMS handler
│   ├── TvHomeLiveExpiryReceiver.kt  # Live-card expiry alarm (re-armed on boot / package replace)
│   └── TvPosterContentProvider.kt   # Poster provider with HMAC-SHA256 file names
└── ui/
    ├── AdaptiveDialog.kt            # Responsive TV / Tablet / Phone dialog container with safe insets
    ├── BadgeVectors.kt              # Vector badges & channel/league indicators
    ├── DialbirdRootApp.kt           # Root navigation UI, remote key routing, PiP, Sleep Timer & Voice Search
    ├── PlayQualityPolicies.kt       # TV overscan, handheld-only PiP & other Play quality policies
    ├── browse/BrowseScreens.kt      # Live Channels, Sports Replays, Continue Watching & Unicode search
    ├── guide/TvGuideScreen.kt       # Virtualized EPG grid, Preview-in-Guide, Guide Search, Date Jump & reminders
    ├── multiview/MultiViewScreen.kt # Multi-stream grid, saved presets & per-tile audio isolation
    ├── onboarding/OnboardingScreen.kt # 5-step onboarding with endonym language picker & BYOP disclaimer
    ├── player/PlayerScreen.kt       # Fullscreen OSD, Stats for Nerds, speed, Start Over & AV controls
    ├── recording/RecordingsScreen.kt # Recordings, Auto-DVR rules, Chase-Play & saved player
    ├── settings/
    │   ├── DispatcharrEditorValidation.kt # Pure validation for the Dispatcharr source editor
    │   ├── FeedbackDialog.kt        # Redacted support feedback & opt-in enum-only diagnostics
    │   ├── LicensesScreen.kt        # Open-source licences list and full licence texts (assets/licenses/)
    │   ├── ParentalSettings.kt      # Local PIN, biometric unlock & restriction selectors
    │   ├── SettingsScreen.kt        # Language, themes, DVR/SMB NAS, Extra EPG, key bindings & Privacy Policy
    │   └── SourceSetupDialogs.kt    # Xtream, M3U, Stalker, HDHomeRun, Dispatcharr & LAN QR setup dialogs
    ├── sports/SportsScreen.kt       # Live Sports Center with scoreboards, replays & feed pickers
    ├── vod/OnDemandScreen.kt        # On-Demand tab: IPTV provider VOD & Jellyfin
    └── theme/
        ├── ClubhouseTextField.kt    # Predictive-Back & TV D-pad-safe text fields (forceLtr for URLs/hosts)
        ├── DialbirdTheme.kt         # 5 adaptive palettes (OLED Dark, Charcoal, Light, System, Scheduled)
        └── DialbirdComponents.kt    # Script-aware typography, RTL shimmer, focus rings & channel context menu
```

---

## Controller Architecture (`com.dialbird.app.vm`)

`MainViewModel` used to hold every domain. In 3.1.0 it was split into plain-Kotlin **domain controllers**, while the UI contract stayed the same.

- **One state flow.** `MainViewModel` still owns the single `MainUiState` `StateFlow`, and the UI keeps reading `viewModel.uiState`.
  - Controllers read and update only their own sub-fields, through `vm.core.UiStateAccess`.
  - The UI stays unaware of the split.
- **What stays in `MainViewModel`:**
  - the player core: open/close, failover, timeshift and the `IptvPlayerPool` slots;
  - the cast execute/commit/handoff core;
  - catalogue projection;
  - thin public facades, so existing call sites are unchanged.
- **`DomainController` base.**
  - Each controller's `scope` is a child of `viewModelScope`. It uses a `SupervisorJob` and inherits `Dispatchers.Main.immediate`, so launch ordering matches the pre-split code.
  - Controllers are cancelled together with the ViewModel.
  - `onCleared` only releases non-coroutine resources.
- **Ports, not references.** Each controller depends on narrow interfaces instead of the ViewModel:
  - a `*Host` interface, implemented by `MainViewModel`, for example `SourceSyncHost`, `DvrHost` or `CastHost`;
  - `vm.core.PlaybackHost`, a shared view of the player core;
  - `vm.core.Strings`, for localized strings;
  - platform ports over Android statics: `DvrPlatform`, `SourceSyncPlatform`, `ReminderAlarms`, `JellyfinPlatform`, `MultiViewPorts`, `SportsPorts` and `CastPorts`.

  Hosts are never called during construction. Production implementations make exactly the calls the ViewModel used to make. JVM tests (`src/test/.../vm/*ControllerTest.kt`) substitute fakes.
- **State slicing.**
  - Screens take UI-state sub-objects rather than the whole `MainUiState`.
  - `android/app/compose_stability.conf` declares read-only Kotlin collections, Media3 `Cue`, the LAN QR `Bitmap` and `EpgProgramEntity` stable, so unchanged sections skip recomposition.
  - The file documents the contract: collections placed in UI state are never mutated afterwards.

---

## Core Design Flows

1. **7-Language Localization & RTL Architecture (`i18n/`)**
   - Locale switching across `en`, `es`, `zh-rCN`, `hi`, `ar` (RTL), `pt-rBR`, and `fr` is driven by three pieces:
     - `AppCompatActivity`;
     - `AppCompatDelegate.setApplicationLocales`;
     - `res/xml/locales_config.xml`.
   - `androidResources.localeFilters` strips third-party AAR locales, and `bundle.language.enableSplit = false` guarantees instant offline switching.
   - `LocaleFormatters` enforces Western numerals (`-u-nu-latn`) for scores, resolutions and broadcast clocks in Arabic and Hindi.
2. **Market Personalization & Content Pipeline (`SyncRepository`)**
   - `assets/default_sports_config.json` ships **49 US DMAs across 6 regions**, **13 leagues**, and **166 teams**, all with `defaultEnabled = false`.
   - **Live TV:**
     - Ingested via `M3uStreamParser`, `XtreamClient`, `StalkerPortal`, `HdHomeRunClient`, or the Dispatcharr ingest.
     - Categorized by `SmartChannelMapper`.
     - Persisted through `__stg__` atomic staging swaps.
   - **EPG & Catch-Up:**
     - Parsed with streaming SAX in `XmltvStreamParser`, covering the primary provider EPG plus `ExtraEpgSourceEntity` feeds.
     - `SanitizingXmlReader` handles entities.
     - Channel aliases resolve even when `<channel>` blocks follow or interleave with `<programme>` blocks.
   - **Sports Replays & On Demand:**
     - Sports replay VOD passes through `SportsReplayFilter`.
     - General IPTV provider Movies & Series load lazily into bounded in-memory caches (`IptvVodRepository`, off by default, never written to Room) for the **On-Demand** tab.
     - The tab also shows the user's own Jellyfin library.
3. **Dispatcharr Sources (`data/ingest/Dispatcharr*.kt`)**
   - **Endpoints.** Dialbird reads Dispatcharr's own output endpoints:
     - no auth: `/output/m3u[/<profile>]` and `/output/epg[/<profile>]`;
     - with an XC user: `get.php` and `xmltv.php`;
     - always: `/api/core/version/` (detection) and `/hdhr[/<profile>]/discover.json` (`TunerCount`).
   - **Single source of truth.** `SmartChannelMapper.mapDispatcharrCandidate` keeps title, group, logo, `tvg-chno` and M3U order exactly as published.
     - Country filtering, title optimization and cross-source dedup never touch these rows.
     - Canonical keys are `dsp:<channelId>`, and channel IDs derive from Dispatcharr's channel UUID.
   - **Origin pinning.**
     - Only streams on the configured Dispatcharr origin are accepted.
     - Private-LAN logos are allowed only from that origin.
     - On an HTTPS base, same-origin `http://` streams are upgraded to `https://`.
   - **Change pickup.** Two paths use `DispatcharrRefreshPolicy` to fingerprint the M3U (`sha256(scope + bytes)`):
     - a foreground watcher in `SourceSyncController`: first check after 3 s, then every 5 min;
     - the regular sync and background refresh paths.

     A changed fingerprint triggers a full source refresh. A guide older than 3 h triggers an EPG-only refresh. Both are deferred while playback, Cast or a recording is active.
   - **Budget and failover.**
     - `DispatcharrConnectionBudget` uses a `TunerCount` of 1–5 as the limit and falls back to 2 for larger, aggregated counts.
     - `DispatcharrFailoverPolicy` blocks Dialbird from hopping between two Dispatcharr channels, because Dispatcharr already fails over internally.
   - User guide: [DISPATCHARR.md](DISPATCHARR.md).
4. **Resilient Playback, HDR Telemetry & Multi-View (`IptvPlayerPool` + `MultiViewBudgetPolicy`)**
   - **Playback features:**
     - True AFR;
     - real-time HDR format inspection;
     - Continue Watching resume and `0.75x–2.0x` speed;
     - Catch-Up Start Over and opt-in live timeshift;
     - custom captions;
     - HDMI passthrough or Stereo Downmix, and an audio sync offset;
     - HW/SW codec selection (with Jellyfin FFmpeg).
   - **Recovery:** retries are fenced by `prepGen`, and a 14 s stall watchdog catches frozen streams.
   - The primary single-player slot exposes a Media3 `MediaSession`. The opt-in handheld `MediaPlaybackService` (a `MediaSessionService`) adopts that session through `BackgroundSessionRegistry` for system media controls.
   - **Multi-View** activates when two conditions hold:
     - enabled sources supply `>= 2` concurrent connections;
     - `probeRecommendedDecoderCap` reports `>= 2` hardware decoders.

     Dialbird sources pointing at the same Dispatcharr server and user share one connection budget.
5. **Multi-Target DVR, Auto-DVR & LAN SMB Storage (`recording/`)**
   - `AutoDvrRuleEvaluator` schedules non-overlapping programs that match `TEAM`, `KEYWORD`, or `CHANNEL_SHOW` rules, while respecting parental restrictions.
   - **Background starts.** When Dialbird is in the background, recordings start through the exact-alarm path when that is allowed, or a best-effort start otherwise. Starts refused by an Android limit are retryable.
   - **Storage cascade.** `RecordingService` (`specialUse` foreground service) tries the targets in this order:
     1. **LAN SMB2/SMB3 NAS**, private LAN only.
     2. **External SAF folder**.
     3. **Internal `noBackupFilesDir`**.
   - `LiveCapture` throttles HLS media-playlist rewrites without ever stalling Chase-Play.
6. **Security, Privacy & Play Policy Boundaries**
   - Secrets (`dialbird_secrets`) and stream URLs (`StreamFieldCipher`) are encrypted locally with Android Keystore AES-256. `allowBackup="false"` and `data_extraction_rules.xml` keep them out of cloud backup and device-to-device transfer.
   - **Network boundaries:**
     - `StreamUrlResolver` and `IptvHttpClient` enforce SSRF and cross-zone redirect guards.
     - Configured secrets are never sent over plaintext HTTP.
     - The private-LAN policy is **source-scoped**: provider fetches are public-only unless that source is configured on a private-LAN host, untagged private-LAN requests are blocked, and LAN artwork is pinned to configured LAN source origins.
   - **LAN setup and clone:**
     - LAN setup PIN guesses are limited per peer and per session (`LanPinAttemptLimiter`).
     - The TV clone pins the certificate only after the user types the Security Code.
   - **Device-local protections:**
     - TV Home poster files use HMAC-SHA256 names.
     - Biometric parental unlock fails closed.
     - External players receive credentialed URLs only after a one-time disclosure.
   - **Declared exclusions:** zero ads, zero analytics SDKs, no `MANAGE_EXTERNAL_STORAGE`, no `SYSTEM_ALERT_WINDOW`, and no `RECORD_AUDIO`.

---

## Build, Tooling & CI

- **Gradle wrapper.** `android/gradlew` and `gradlew.bat` are pinned to Gradle `8.11.1`, with `distributionSha256Sum`. Use JDK 17.
- **Comma paths on Windows.** KSP breaks when the project path contains commas.
  - `android/build-local.ps1` maps a free `subst` drive and runs the wrapper from it.
  - For manual runs, map a drive yourself, for example `subst W: "<repo root>"`, then run `cd /w/android && ./gradlew --no-daemon <tasks>` (Git Bash) or `W:\android\gradlew.bat` (cmd / PowerShell).
- **CI.** `.github/workflows/android.yml` runs on every push, pull request and manual dispatch. It uses Ubuntu, JDK 17 and SDK 36, and validates the wrapper JAR.
  - Tasks: `:app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:compileDebugAndroidTestKotlin`.
  - No signing secrets are needed. The release keystore gate covers only the tasks that package or sign a shippable APK/AAB (`assembleRelease`, `bundleRelease`, `packageRelease*`, `sign*Release*`).
- **R8.** `proguard-rules.pro` keeps only audited reflective and JNI entry points: the Media3 FFmpeg decoder package and SMBJ enum/handler reflection. It no longer uses blanket package keeps.
- **Gated live test.** `DispatcharrLiveSmokeTest` runs against a real server only when `DIALBIRD_DISPATCHARR_URL` is set. Otherwise it is skipped.
