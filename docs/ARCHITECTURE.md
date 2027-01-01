# Dialbird Architecture (`v3.11.0`)

**Dialbird** (`com.dialbird.app`) is a 100% standalone Live TV, EPG, Sports Hub, and DVR application for Android TV, Google TV, Android tablets, phones, and Windows/Linux/macOS Desktop (`:app-desktop`, `:dvr-agent`), built with Kotlin Multiplatform (`:core-model`, `:core-player-api`, `:core-data`, `:core-vm`, `:shared-ui`) and Apple `DialbirdCore.xcframework` compatibility.
- Build targets: `minSdk = 29`, `targetSdk = 36`, `versionCode = 396`, `versionName = "3.11.0"`, Windows MSIX `3.11.0.0`, Apple `3.11.0` / `396`, Room schema `v24`.
- Everything runs natively on the device, with no central proxy or developer account:
  - playlist ingestion and channel classification;
  - XMLTV EPG parsing and ESPN scoreboard matching;
  - encrypted credential storage;
  - multi-target DVR recording;
  - 7-language RTL localization;
  - multi-stream playback.

---

## Logical module & package map

Dialbird `v3.11.0` is organized across eight Gradle modules under `android/` plus `apple/` and `windows/`:

```text
android/
├── core-model/src/commonMain/kotlin/com/dialbird/app/
│   ├── NavSection.kt, vod/VodModels.kt, player/{FailoverCircuitBreaker,StreamBitrateEstimator}.kt
│   ├── data/config/{CoroutineSafety,FeatureConfigs,PureAes256Gcm,PureSha256Pbkdf2,QrMatrix,SourceExpiryPolicy,SourceSecretModels,StreamFieldCipher}.kt
│   ├── data/ingest/{CalmWorkGate,DispatcharrModels,DispatcharrPolicies/Refresh,SourceGroupFilter}.kt
│   ├── recording/{CommercialSkipDetector,PlaylistPolicies,RecordingRemoveResult,StreamCapacity}.kt
│   └── ui/{PlayQualityPolicies,guide/GuideAutoPreviewPolicy,theme/{AppThemeMode,DialbirdPaletteTokens}}.kt
├── core-player-api/src/commonMain/kotlin/com/dialbird/app/player/
│   ├── api/PlaybackEngine.kt        # Multiplatform PlaybackEngine, PlayerSlotHandle, SlotPlaybackConfig
│   └── {BackgroundAudioPolicy,MultiViewModels,PlaybackRecoveryPolicy,PlayerModels,PremiumFormatFormatter,VerifiedStreamStats,VodTrackModels}.kt
├── core-data/src/
│   ├── commonMain/kotlin/com/dialbird/app/
│   │   ├── data/config/{ConfigBackupCodec,LanOnboardingModels,LanPlaylistEditorHandler,LanTvCloneClient,ParentalControls,ParentalGate,PreferencesStore,SecretStores,StartupCatalogCache,StreamUrlResolver,UserSyncModels,UserSyncRepository,WebDavSyncTransport}.kt
│   │   ├── data/db/{Daos,DialbirdDatabase,Entities,PlatformExpects}.kt  # Room v24 KMP (1..24.json)
│   │   ├── data/ingest/{Dispatcharr*,GuideHealthStore,HdHomeRun*,IptvHttpClient,LanArtworkOriginPolicy,M3u*,Pure*,StalkerPortal,SyncRepository,SyncRequests,XmltvStreamParser,XtreamClient}.kt
│   │   ├── data/mapping/{CatalogSortPolicy,CountryChannelFilter,SmartChannelMapper,SportsReplayFilter,TitleOptimizer}.kt
│   │   ├── data/net/{DialbirdIpUtils,LanHostAddressPolicy,ParsedHttpUrl}.kt
│   │   ├── jellyfin/, plex/ ({PlexClient,PlexEndpointRacer,PlexModels,PlexOfflineOutboxSyncer,PlexPlaybackPlanner,PlexSmartDownloadManager,PlexTranscodeDownloader}.kt)
│   │   ├── recording/{AutoDvrRuleEvaluator,HlsManifestParser,MultipartTimeline,Recording,SmbRecordingStorage,SmbSharedDvrIndex,StreamCapacity}.kt
│   │   ├── sports/, vod/{IntroDbClient,IptvVodRepository,OfflineDownloadMetadata,VodDownloadManager,VodMetadataEnricher}.kt
│   │   └── jvmAndAndroidMain/ & jvmMain/windows|desktop/ (LanOnboardingServer, PairingTls, WindowsDpapi/Tls/Preferences/PlatformPaths, DesktopCredentialStore/PlatformPaths)
├── core-vm/src/
│   ├── commonMain/kotlin/com/dialbird/app/
│   │   ├── DialbirdStore.kt         # State owner, catalog projection, profile/parental/playback orchestration
│   │   ├── MainUiState.kt           # Immutable UI state slices & offline/Plex/profile sub-states
│   │   └── vm/ ({SourceSync,Dvr,Reminder,Sports,MultiView,CastSession,Jellyfin,IptvVod,Plex,Profile,UserSync,VodDownload,UxPersonalizationAndDiagnostics,LanOnboarding,Toast}Controller.kt, ExternalProfilePolicy.kt, OfflineDownloadPolicy.kt, core/ host/port interfaces)
│   └── appleMain/kotlin/com/dialbird/app/apple/ ({ApplePlaybackEngineSupport,DialbirdAppleContainer}.kt)
├── shared-ui/src/
│   ├── commonMain/composeResources/values*/strings.xml + font/  # Unified 7-locale Compose resources & IBM Plex Sans
│   └── jvmAndAndroidMain/kotlin/com/dialbird/app/
│       ├── i18n/{DialbirdI18n,DialbirdStringMappers}.kt
│       └── ui/ ({DialbirdRootApp,WatchNowHomeScreen,ProfilePickerDialog,AdaptiveDialog,browse/,guide/,multiview/,onboarding/,player/,recording/,settings/,sports/,theme/,vod/}.kt)
├── app/src/main/java/com/dialbird/app/
│   ├── {DialbirdApplication,MainActivity,MainViewModel}.kt
│   ├── cast/, data/, i18n/AndroidLocaleSupport.kt, recording/, reminder/, sports/, tvhome/, vod/VodDownloadService.kt
│   ├── player/{AndroidDualPlaybackEngine,AndroidMedia3PlaybackEngine,AndroidMpvPlaybackEngine,IptvPlayerPool,LiveTimeshiftCache,MediaPlaybackService,MpvSerialExecutor,MpvStreamSecurity,AssOverlayController,DeviceMediaCapabilities,VodReplayCache,...}.kt
│   └── ui/{AndroidDialbirdRootApp,AndroidPlatformUiBridge,AndroidVideoSurfaces,onboarding/AndroidOnboardingScreen}.kt
├── app-desktop/src/main/kotlin/com/dialbird/app/windows/desktop/
│   ├── {DesktopMain,DesktopPowerInhibitor,DesktopPreferenceWriter,DesktopSingleInstanceAndTray,WindowsDisplayAfrManager,WindowsMediaAndTaskbarBridge,WindowsPlatformHosts,WindowsPlatformUiBridge,WindowsRecordingScheduler}.kt
│   └── player/{DesktopCaBundleExporter,DesktopGlContext,LibMpvNative,LibMpvPlaybackEngine,LinuxEglGlContext,MacOsCglGlContext,OriginBoundPlaybackProxy,Win32GlContext,WindowsDisplayHdrController,WindowsSavedRecordingPlayer,WindowsVideoSurfaces}.kt
└── dvr-agent/src/main/kotlin/com/dialbird/app/windows/agent/
    └── {DesktopDvrScheduler,DvrAgentMain,LanDvrCompanionServer,LinuxSystemdScheduler,MacOsLaunchdScheduler,MdnsCompanionAdvertiser,WindowsDvrExecutor,WindowsRecordingStorage,WindowsTaskScheduler,WindowsToastNotifier}.kt
```

---

## Controller Architecture (`com.dialbird.app.vm`)

In 3.1.0 `MainViewModel` was split into plain-Kotlin **domain controllers**; in 3.4.0 those controllers and `DialbirdStore` moved into shared KMP `:core-vm` while `MainViewModel` became a thin Android adapter and `DesktopMain` hosts the Compose Desktop entrypoint alongside `:dvr-agent`.

- **State ownership.** `DialbirdStore` owns the shared `MainUiState` flow. Android's `MainViewModel.uiState` forwards `store.uiState`. Controllers update their slices through `UiStateAccess`.
- **Platform integration.** The Android ViewModel supplies framework services, player and Cast adapters to the shared store. Desktop supplies its own platform adapters. The store coordinates playback, catalog projection and the domain controllers.
- **Controller lifetime.** `DomainController` inherits the supplied scope's dispatcher and parents its own `SupervisorJob` to that scope. Its `onCleared()` cancels the controller scope. Subclasses also release their own resources.
- **Ports.** Controllers receive narrow interfaces for playback, localized strings, platform operations and communication with the store. JVM tests supply local implementations of these ports.
- **State slicing.**
  - Screens take UI-state sub-objects rather than the whole `MainUiState`.
  - `android/app/compose_stability.conf` declares read-only Kotlin collections, Media3 `Cue`, the LAN QR `Bitmap` and `EpgProgramEntity` stable, so unchanged sections skip recomposition.
  - The file documents the contract: collections placed in UI state are never mutated afterwards.

---

## Core Design Flows

1. **7-Language Localization & RTL Architecture (`shared-ui/.../composeResources/` + `app/src/main/res/` + `i18n/`)**
   - Shared Compose Multiplatform UI strings (`shared-ui/src/commonMain/composeResources/values*/strings.xml`, 7 locales) and `DialbirdLocales` drive both `:shared-ui` and Desktop/Android via `LocalDialbirdLocale`, paired with Android's `AppCompatActivity`, `AppCompatDelegate.setApplicationLocales`, and `app/src/main/res/xml/locales_config.xml`. The `:app` task `generateSharedStrings` writes the Android copy of every shared string that `:app` refers to; `app/src/main/res/values*/strings.xml` holds only Android-only text.
   - `androidResources.localeFilters` strips third-party AAR locales, and `bundle.language.enableSplit = false` guarantees instant offline switching.
   - `LocaleFormatters` enforces Western numerals (`-u-nu-latn`) for scores, resolutions and broadcast clocks in Arabic and Hindi.
2. **Market Personalization & Content Pipeline (`SyncRepository`)**
   - `assets/default_sports_config.json` ships **49 US DMAs across 6 regions**, **13 leagues**, and **166 teams**, all with `defaultEnabled = false`.
   - **Live TV:**
     - Ingested via `M3uStreamParser`, `XtreamClient`, `StalkerPortal`, `HdHomeRunClient`, or the Dispatcharr ingest.
     - Categorized by `SmartChannelMapper`.
     - Persisted through dedicated staging tables (`channels_staging`, `epg_programs_staging`, with secondary EPG staging indexes) and atomic live-table swaps.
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
     - `DispatcharrConnectionBudget` defaults to `SERVER_MANAGED = 0` (letting Dispatcharr manage upstream concurrency automatically, or honoring an explicit user override clamped to `1..ProviderQuota.DEVICE_LIMIT` = `1..5`), while HDHomeRun sources clamp probed `TunerCount` to `1..ProviderQuota.DEVICE_LIMIT` (`5`).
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
     - HW/SW codec selection (Media3 ExoPlayer `1.11.1` + Apache-2.0 FFmpeg `9.0.1` audio decoder JNI `libffmpegJNI.so` + LGPL-2.1+ `libmpv` `0.41.0`; zero GPL/nonfree media components);
    - Windows Desktop playback (`LibMpvPlaybackEngine` offscreen WGL FBO + async PBO, in-process `Win32MediaKeyHook` + active-playback `DesktopGlobalMediaKeys` (`RegisterHotKey`) + WinRT `WindowsSystemMediaControls` (SMTC) + JNA COM `ITaskbarList3` with zero `powershell.exe`/`csc.exe`, and `jlink` runtime bundling `jdk.charsets` + `jdk.localedata` + `jdk.crypto.mscapi` (Windows `ROOT` trust store) + `jdk.accessibility` (Java Access Bridge)).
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
   - Desktop parental PIN state is stored in `parental-prefs.json`. The desktop UI and DVR companion migrate existing parental keys from `prefs.json` before reading the policy. On Windows the file is DPAPI-protected (current user plus Dialbird entropy); the `parental_store_sealed` marker in `prefs.json` makes a deleted, replaced or PIN-stripped store fail closed (Parental Controls on and locked). A local administrator can still reset Parental Controls by removing both the file and that marker.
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

- **Gradle wrapper.** `android/gradlew` and `gradlew.bat` are pinned to Gradle `9.9.4`, with `distributionSha256Sum`. Use JDK 17.
- **Comma paths on Windows.** KSP breaks when the project path contains commas.
  - `android/build-local.ps1` maps a free `subst` drive and runs the wrapper from it.
  - For manual runs, map a drive yourself, for example `subst W: "<repo root>"`, then run `cd /w/android && ./gradlew --no-daemon <tasks>` (Git Bash) or `W:\android\gradlew.bat` (cmd / PowerShell).
- **CI.** `.github/workflows/android.yml` runs on every push, pull request and manual dispatch:
  - `build` job (`ubuntu-latest`, JDK 17, SDK 37.2, SHA-pinned actions): fail-closed credential leak guard, LGPL compliance & 7-locale parity guard (`LGPL-2.1`/`LGPL-3.0`/`LGPL-3.0-GPL-reference.txt`, zero `GPL-3.0.txt`, canonical 20-marker zero-GPL/nonfree binary scan across AAR/JNI `.so`s via `gpl-prohibited-markers.json`, zero `jniLibs/x86`), `:core-model:jvmTest :core-player-api:jvmTest :core-data:jvmTest :core-vm:jvmTest :shared-ui:jvmTest :dvr-agent:test :app-desktop:test :app:testReleaseUnitTest`, `:core-data:lint :core-vm:lint :shared-ui:lint :app:lintRelease`, `:app:assembleDebug`, `:app:compileDebugAndroidTestKotlin`, and `:app:minifyReleaseWithR8`.
  - `windows-desktop-test` job (`windows-latest`, JDK 17): `:core-data:jvmTest :core-vm:jvmTest :dvr-agent:test :app-desktop:test`.
  - No signing secrets are needed. The release keystore gate covers only the tasks that package or sign a shippable APK/AAB (`assembleRelease`, `bundleRelease`, `packageRelease*`, `sign*Release*`).
- **R8.** `proguard-rules.pro` keeps only audited reflective and JNI entry points: the Media3 FFmpeg decoder package and SMBJ enum/handler reflection. It no longer uses blanket package keeps.
- **Gated live test.** `DispatcharrLiveSmokeTest` runs against a real server only when `DIALBIRD_DISPATCHARR_URL` is set. Otherwise it is skipped.
