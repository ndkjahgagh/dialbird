# Changelog

All notable changes to **Dialbird** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and release versions correspond to `versionName` (`versionCode`) in `android/app/build.gradle.kts`.

---

## [3.4.1] - 2026-12-09 (`versionCode 341`)

Cross-platform live channel preview expansion across Android, Android TV, Windows Desktop (MSIX `3.4.1.0`), Linux Desktop (`3.4.1`), and Apple (`iOS`, `iPadOS`, `tvOS`).

### Added
- **Live Channel Video Previews in Channel Lists (`TV Guide -> List view`, `Favorites`, and `All Channels`):**
  - Extended `GuideAutoPreviewPolicy` (`PreviewSurfaceMode.GUIDE_TIME_GRID` vs `CHANNEL_LIST`), `NavSection.supportsLiveChannelPreview`, `DialbirdStore`, and shared UI (`ChannelListPreviewBanner`, `TvGuideScreen`, `BrowseScreens`, and `LiveGuideView.swift`) to support both **`750ms` dwell Auto-Preview While Scrolling** and **1st-press Mini-Preview -> 2nd-press Fullscreen** in all 1D channel list surfaces across phones, tablets, TVs, and desktops (suppressing compact phone previews while the soft keyboard is open or while reordering favorites).
  - Enabled compact `72dp`-scale pinned channel list preview bars on phones alongside standard/TV pinned preview banners on `slot 0`, fixed Apple `inspectorPane` `VideoSlotSurface` slot alignment (`0`), exposed live preview settings toggles in Apple `SettingsView.swift`, and updated unified preview labels across all 7 Compose locales and 18 Apple locales.
- **Desktop Mini-Preview Surface Routing:** Gated `preferNativeWid` in `DesktopMain.kt` on `isSinglePlayerOpen` so Windows & Linux Desktop channel list previews render inside the inline Compose video surface.

---

## [3.4.0] - 2026-12-05 (`versionCode 340`)

Cross-platform Kotlin Multiplatform & LGPL playback release: unified `:core-model`, `:core-player-api`, `:core-data`, `:core-vm`, and `:shared-ui` modules powering Android, Windows Desktop (`:app-desktop`, MSIX `3.4.0.0`, `:dvr-agent`), and Apple (`iOS`, `iPadOS`, `tvOS`), Room schema `v10`, native Plex integration, and zero-GPL LGPL playback across all targets.

### Added
- **Kotlin Multiplatform Core & Desktop / Apple Targets:** Extracted shared domain models, parsers, Room KMP `v10` database (`DialbirdDatabase`), `DialbirdStore` / controllers, and Compose Multiplatform UI (`:shared-ui`), adding the Windows Desktop player (`LibMpvPlaybackEngine`), standalone `:dvr-agent` scheduler/companion server, and `DialbirdCore.xcframework` for Apple platforms.
- **Plex Media Server, Household Profiles, Offline VOD & Encrypted Sync:** Added native Plex library integration (`PlexController`, `PlexLibraryViews`), Household Profiles & Kids Mode, Offline VOD Downloads, TMDB enrichment, and encrypted SMB/WebDAV settings/progress sync.

### Changed & Licensing Compliance
- **Zero-GPL LGPL Playback Stack (`libmpv` + Media3/FFmpeg 9.0.1):** Removed `org.jellyfin.media3` GPL FFmpeg decoder and `libvlc-all`. Android now ships LGPL-2.1+ `libmpv` (`0.41.0`, `libmpv-lgpl-0.41.0-3.aar`) + `libplacebo`, custom Apache-2.0 Media3 `1.11.1` FFmpeg audio decoder JNI (`libffmpegJNI.so`) dynamically linked against LGPL-3.0 FFmpeg `9.0.1` (`--enable-version3`, no `--enable-gpl`), `ExoplayerHdrUtils` (`0.3.0`) + `libdovi` (MIT), and `libass-android` (`0.5.1`, MIT / `libass` ISC).
- **Open-Source Licences & Notices (`LicensesScreen.kt`, `WindowsPlatformUiBridge.kt`, `THIRD-PARTY-NOTICES.txt`):**
  - Replaced `GPL-3.0.txt` with `LGPL-3.0-GPL-reference.txt` (LGPLv3 Section 4(b) base license reference alongside `LGPL-3.0.txt` on Android) and ensured zero `GPL-3.0.txt` files anywhere in the repository.
  - Split `OpenSourceLicenses` into shared, Android and desktop component lists. Android and desktop both bundle the six required license files.
  - Added `OssLicense.ISC` and `OssLicense.GPL_2_CPE` (`GPL-2.0-with-classpath-exception`), and accurately attributed `libass` (ISC), OpenJDK 17 Runtime (`GPL-2.0-with-classpath-exception`), Skia (`BSD-3-Clause`), ICU, Skiko, Ktor, `kotlinx-datetime`, and `kotlinx-atomicfu`.
- **Unified 7-Locale Android Packaging:** `androidResources.localeFilters` and `locales_config.xml` ship the unified 7 locales (`en`, `es`, `fr`, `pt-BR`, `zh-CN`, `hi`, `ar`).

### Build, Security & CI
- **Fail-Closed CI Guards (`android/scripts/ci_guards.py`, `.github/workflows/android.yml`, `.gitlab-ci.yml`):**
  - Centralized shared CI verification in `android/scripts/ci_guards.py`: `git ls-files -z` credential-leak checks (covering both `username=...&password=...` and `password=...&username=...` parameter orders without blanket substring exemptions, failing closed if `git` errors), repo-wide `GPL-3.0.txt` checks, required non-empty LGPL-2.1/LGPL-3.0/`LGPL-3.0-GPL-reference.txt` license assets, zero `jniLibs/x86/`, case-insensitive 8-marker zero-GPL/nonfree binary scans across AAR/JNI/APK `.so`s, unified 7-locale XML/`.xcstrings` key and `printf` format-specifier parity (`en`, `es`, `fr`, `pt-BR`, `zh-CN`/`zh-Hans`, `hi`, `ar`), instrumentation result verification requiring non-zero executed (non-skipped) tests, pinned GitHub Action commit SHAs and GitLab `cmdtools.zip` SHA-256 / `release-cli:v0.21.0`, a `windows-latest` CI test job (`:core-data:jvmTest`, `:core-vm:jvmTest`, `:dvr-agent:test`, `:app-desktop:test`), and strict opt-in TestFlight gating on `.github/workflows/apple-ci.yml`.
  - Retained `requireBundledMpv` checks and non-empty artifact verification on provisioned Linux packaging runners and simulator test execution on optional self-hosted macOS runners.
- **Reproducible LGPL FFmpeg, Local Build & MSIX Tooling (`build-media3-ffmpeg-lgpl.ps1`, `build-local.ps1`, `build-msix.ps1`):**
  - Pinned upstream `FFmpeg n9.0.1` and `Media3 1.11.1` `ffmpeg_jni.cc` SHA-256 defaults in `android/scripts/build-media3-ffmpeg-lgpl.ps1`, dropped unused `x86` target (`arm64-v8a`, `armeabi-v7a`, `x86_64` retained), and added 8-marker zero-GPL/nonfree scanning on extracted AAR `libav*.so` / `libmpv.so` binaries.
  - Expanded `android/build-local.ps1` to run all 8 module unit tests + 4 module lints, `aapt2` 7-locale filter verification, AAB `proguard.map` and `SYMBOL_TABLE` native debug symbol verification, license asset checks, and 8-marker zero-GPL/nonfree native `.so` scans.
  - Relocated Windows staging tools to `windows/.tools/` (removing `spikes/`), documented Decision A4 pure in-process Desktop media keys (zero `powershell.exe`/`csc.exe`) and `jlink` `jdk.charsets` + `jdk.localedata`, centralized `androidx.window` (`1.5.1`) in `android/gradle/libs.versions.toml`, and aligned `androidTest` suites (`OnDemandTvFocusTest`, `AdaptiveUiTest`, `Phase0aAndMultiViewTvTest`, `SavedRecordingPlayerUiTest`, `SourceEditorWindowTest`) with `v3.4.0` modules and UI layout.

---

## [3.1.0] - 2026-12-01 (`versionCode 310`)

Feature, security, and architecture release: native **Dispatcharr** source support, a security-hardening pass across LAN setup, TV clone, parental controls and private-LAN networking, background-work reliability fixes, and the `MainViewModel` split into testable domain controllers. Room stays at schema v8 (no new migration) and no new Android permissions are added. Verified at integration: 665 JVM unit tests pass (1 gated live test skipped unless `DIALBIRD_DISPATCHARR_URL` is set; it passes against a live Dispatcharr server), `lintDebug`, `assembleDebug`, and `compileDebugAndroidTestKotlin` all pass.

### Added
- **Dispatcharr Source (`SourceType.DISPATCHARR`, `data/ingest/Dispatcharr*.kt`, `DispatcharrEditorValidation`):** Connect a self-hosted [Dispatcharr](https://github.com/Dispatcharr/Dispatcharr) server by URL (e.g. `http://192.168.1.50:9191`), with an optional channel profile and optional Dispatcharr XC username/password (both or neither) for authenticated or remote access. Includes **Test connection** (version, tuner count, channel count, typed errors), **Find on network** (UDP HDHomeRun responders plus already-configured LAN hosts probed on port `9191`), LAN phone setup, and backup/clone support. See [docs/DISPATCHARR.md](docs/DISPATCHARR.md).
  - **Dispatcharr is the single source of truth:** channel numbers (`tvg-chno`), names, groups, logos and M3U order are imported unchanged. Smart renaming, regrouping, country filtering, title optimisation, and cross-source dedup are skipped for Dispatcharr rows, while hidden call-sign/network/quality metadata is still derived for sports matching, search and parental rules. Channel IDs are keyed on Dispatcharr's channel UUID (or XC stream id), so they stay stable across syncs.
  - **Follows server changes automatically:** while the app is in the foreground, a watcher fingerprints each Dispatcharr M3U (first check 3 s after foreground, then every 5 minutes) and runs a full catalog refresh only when the lineup changed, or a guide-only refresh when the guide is 3+ hours old. Guide-only syncs, manual or scheduled, run the same fingerprint check first, so lineup changes are never missed. Rebuilds wait while playback, Cast or a recording is active.
  - **Connection budget from Dispatcharr:** **Simultaneous streams** defaults to **Auto**, which uses Dispatcharr's `discover.json` `TunerCount` when it is between 1 and 5. A larger, aggregated count falls back to 2. A manual 1–5 override is capped by a usable `TunerCount`. Two Dialbird sources on the same Dispatcharr server and user share one budget in Multi-View planning.
  - **No double failover:** Dialbird does not hop between two Dispatcharr channels on stall because Dispatcharr already fails over between its own provider streams.
  - **Origin pinning:** only stream URLs on the configured Dispatcharr origin are accepted. Private-LAN logos are allowed only from that origin. Same-origin `http://` stream URLs are upgraded to `https://` when the configured base is HTTPS, so XC credentials in `/live/U/P/` paths never travel in cleartext.
  - **XC-mode guide matching:** re-derives Dispatcharr's `xmltv.php` collision-free integer channel ids for decimal and unnumbered channels so their guide data matches.
  - **Backup schema v8:** written only when a Dispatcharr source is present, so older app versions reject the backup instead of importing it as an empty M3U. Backups without Dispatcharr stay at v7 for compatibility with TVs still on 3.0.x.
- **HDHomeRun Base Path (`HdHomeRunClient`):** HDHomeRun sources accept `host[:port][/path]` (e.g. Dispatcharr's emulation at `192.168.1.50:9191/hdhr`). When `discover.json` identifies a Dispatcharr server, the editor offers **Use Dispatcharr** instead.
- **Media3 `MediaSession` Background Playback (`MediaPlaybackService`, `BackgroundSessionRegistry`):** Opt-in handheld background live audio now runs in a Media3 `MediaSessionService` that adopts the player pool's single `MediaSession` (it never creates a second one). The foreground notification is the standard Media3 media notification, so phones and tablets get system media controls, lockscreen controls and the Android 13+ media carousel. It never runs on Android TV, while casting, or while a parental session is unlocked.
- **Open-Source Licences Screen (`LicensesScreen.kt`, `OpenSourceLicenses`):** **Settings → Help → Open-source licenses** lists every bundled component by licence (Apache 2.0, GPL-3.0 Jellyfin FFmpeg decoder, LGPL-2.1 FFmpeg, OFL 1.1 IBM Plex Sans, MIT, BSD-3, 0BSD, Bouncy Castle) and shows the full texts shipped in `assets/licenses/` (plus `THIRD-PARTY-NOTICES.txt`), with D-pad scrolling on TV. The OFL text also ships in `LICENSES/`. Guarded by `OpenSourceLicensesTest` and `BuildHygieneTest`.

### Fixed
- **Auto-DVR Background Start (`RecordingScheduler`, `RecordingService`):** Recordings started while Dialbird is in the background (Auto-DVR passes, background refresh) no longer fail on Android's foreground-service background-start limits. They use the exempt exact-alarm path when exact alarms are allowed, or a best-effort start otherwise. Starts rejected by an Android limit are now retryable and are no longer marked as failed. Future windows never start immediately.
- **Score Alerts (`ScoreAlertMonitor`):** A score change for another game during the 15 s cooldown is no longer lost. Pending changes are coalesced, surfaced longest-pending first and only once, and dropped when the score is corrected back. Disabling alerts now clears baselines and pending changes, so turning them back on never fires stale alerts.
- **HLS DVR Playlist Write Throttling (`LiveCapture`):** The live HLS media playlist is no longer rewritten on every segment. Writes happen on a segment-count bound or a staleness bound (scaled to the target duration and capped). The first segment and structural changes still write immediately, so Chase-Play never sees a stuck playlist.
- **TV Home Live-Card Expiry Re-Arm (`TvHomeLiveExpiryReceiver`):** The expiry receiver now also runs on `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`. It prunes past-due cards and re-arms at the earliest remaining expiry (minimum 60 s), or cancels the alarm when none remain, so expired live cards no longer survive a reboot or update.
- **XMLTV Interleaved Channels (`XmltvStreamParser`):** Display-name aliases now resolve for guides that interleave `<channel>` and `<programme>` blocks or declare channels after their programmes.
- **Background Worker Cancellation (`SyncRepository` worker):** The background refresh worker rethrows `CancellationException` from each phase (legacy migration, extra EPG, Auto-DVR pass, startup cache) and returns `retry` when WorkManager stops it between phases, instead of finishing a cancelled run as a success.
- **Guide Recomposition Correctness (`EpgProgramEntity`):** `equals()` now includes the hidden display offset, so stable-type skipping cannot keep a programme copy with stale provider times.

### Security
- **Typed TV-Clone Security Code (`LanTvCloneClient`):** The receiving TV pins the probed certificate, and releases the PIN, only after the user types the Security Code shown on the sharing TV and it matches the probed certificate.
- **HMAC TV Home Poster Names (`TvPosterContentProvider`):** Poster files are named `hex(HMAC-SHA256(per-install secret, URL)).webp` instead of a guessable unsalted hash. Legacy posters are purged on rekey.
- **LAN Setup PIN Brute-Force Limiter (`LanPinAttemptLimiter`):** Adds a per-peer escalating lockout (5 attempts, then 60 s up to 10 min) and a session-wide guess budget (burst 20, then 1 every 3 s) that throttles without evaluating the PIN. Authenticated peers bypass the global throttle, and a hard ceiling of 1,000 wrong PINs burns the PIN. Rotating spoofed addresses cannot exceed about 220 evaluated guesses per 10-minute session.
- **Biometric Parental Unlock Fails Closed (`ParentalControls`):** A missing Keystore key disables biometric unlock instead of silently creating a new key. Only explicit enrolment creates the key. Transient Keystore errors fall back to the PIN.
- **External Player Disclosure Gate (`ExternalPlayerLauncher`):** Stream URLs carrying provider logins reach another app only after the one-time credential disclosure has been acknowledged.
- **Source-Scoped Private-LAN Policy (`IptvHttpClient`, `StreamUrlResolver`):** Provider fetches are public-only unless that specific source is configured on a private-LAN host. The shared HTTP client blocks untagged private-LAN requests. LAN artwork is pinned to the configured LAN source origins, so logos cannot reach other services on the same LAN machine.

### Changed
- **`MainViewModel` Split into Domain Controllers (`com.dialbird.app.vm`):** `MainViewModel` keeps the player core and thin facades and delegates to plain-Kotlin controllers: `SourceSyncController`, `DvrController`, `ReminderController`, `SportsController`, `MultiViewController`, `CastSessionController`, `JellyfinController`, `IptvVodController`, `LanOnboardingController`, and `ToastController`. They share a `DomainController` base (a child scope of `viewModelScope`) and narrow `*Host` / `vm.core` port interfaces (`UiStateAccess`, `PlaybackHost`, platform seams), each with its own JVM test suite.
- **Compose State Slicing:** Screens take UI-state sub-objects, and `compose_stability.conf` marks read-only collections and a few immutable value types as stable, so unchanged sections skip recomposition.
- **`Plex*` → `Dialbird*` Identifier Rename:** `PlexTheme.kt` is now `DialbirdComponents.kt`, and all `Plex*` UI tokens and components (colours, pills, glyphs, cards) are renamed to `Dialbird*`.

### Build & Tooling
- **Gradle Wrapper:** Checked-in `gradlew` / `gradlew.bat` pinned to Gradle `8.11.1` with `distributionSha256Sum`. `build-local.ps1` prefers the wrapper and runs it from the comma-free `subst` drive.
- **CI (`.github/workflows/android.yml`):** GitHub Actions runs `testDebugUnitTest`, `lintDebug`, `assembleDebug`, and `compileDebugAndroidTestKotlin` on JDK 17 and SDK 36, validating the wrapper and needing no signing secrets.
- **Keystore Gate Scope:** The release keystore check now guards only the tasks that package or sign a shippable APK/AAB, so `lintRelease`, `testReleaseUnitTest` and R8 run without the upload keystore.
- **R8 Rules:** Replaced the blanket Media3 / SMBJ keeps with audited, reflection-specific rules and dropped `-optimizationpasses 5`.
- **Dependency Bumps:** Compose BOM `2025.12.01`, Activity Compose `1.11.0`, Lifecycle `2.9.4`, AppCompat `1.7.1`, Core KTX `1.17.0`, Room `2.7.2`, WorkManager `2.10.5`, Coroutines `1.10.2`, security-crypto `1.1.0` (stable). Added test-only `kotlinx-coroutines-test` and `androidx.arch.core:core-testing`.
- **`.gitattributes`:** `gradlew` is pinned to LF, `*.bat` to CRLF, and `*.jar` to binary.

---

## [3.0.3] - 2026-11-30 (`versionCode 303`)

Android TV D-pad focus & selection hotfix (verified at 217/217 JVM unit tests, 0 release lint errors, and 34/34 Android TV 16 instrumentation tests including 11 new `OnDemandTvFocusTest` hardware-`KeyEvent` tests).

### Fixed
- **Android TV Focus-Slinging & Selection Regression (`PlexTheme`, `OnDemandScreen`, `AdaptiveDialog`):**
  - Kept `PlexDoubleRingCard`'s modifier chain structurally invariant across focus transitions (always-mounted `graphicsLayer`, outer focus ring drawn in `drawWithCache` `onDrawBehind`, and direct `ModifierNodeElement` `.clickable`/`.combinedClickable`) so first D-pad focus never detaches the active `FocusTargetNode` or slings focus back to the top bar.
  - Added horizontal `FocusRequester.Cancel` edge containment across `OnDemandScreen` source pills, `Refresh`, folder view/category pills, search bar, retry banners, `JellyfinShelfRow`, `Load more`, and `BoxWithConstraints` + `GridCells.Fixed(columns)` poster grids so `DPAD_RIGHT`/`DPAD_LEFT` never slings out to `Search` or `Settings`.
  - Wired deterministic vertical D-pad routing (`viewRow <-> searchField -> firstShelf/grid`, `kindRow <-> searchField <-> categoryRow <-> grid`) and kept the ≤3 Jellyfin Home shelves mounted in a `verticalScroll` `Column` (each shelf remains a lazy `LazyRow`) so `Movies -> DPAD_DOWN` never skips `Search`, `Search -> DPAD_DOWN` lands on item 1, and `DPAD_UP` never stalls on recycled shelves.
  - Fixed `RestoreFocusOnOverlayDismiss` in `AdaptiveDialog` to wait for `LocalWindowInfo.current.isWindowFocused`, one frame, and `hostView.requestFocus()` before restoring Compose focus (eliminating the swallowed first `DPAD_UP` after closing detail dialogs).
  - Moved Movie `Play`/`Resume`/`Play From Start` into `AdaptiveDialogScaffold`'s pinned `footer` with horizontal containment and capped Series overview to 5 lines so long-overview Movies always focus `Resume`/`Play`.
- **Remaining TV Interactive Controls (`DialbirdRootApp`, `TvGuideScreen`, `MultiViewScreen`, `OnboardingScreen`, `PlayerScreen`, `FeedbackDialog`, `SettingsScreen`, `SportsScreen`):** Converted remaining single-arg `.clickable`/`.combinedClickable`/`.selectable`/`.toggleable` `ComposedModifier` call sites to direct `ModifierNodeElement` overloads.

---

## [3.0.2] - 2026-11-29 (`versionCode 302`)

Stability hotfix, Jellyfin artwork remediation, HLS DVR fix, and full living-room UI polish + Compose efficiency pass (verified at 217/217 JVM unit tests, 0 release lint errors, 23/23 Android TV 16 instrumentation tests, and live multi-scenario Jellyfin TV verification).

### Fixed
- **Jellyfin Artwork Loading on Real Android TV & Proxy Setups (`IptvHttpClient`, `JellyfinClient`, `StreamUrlResolver`, `MainViewModel`, `OnDemandScreen`, `FeedbackDialog`, `DialbirdRootApp`):**
  - Disabled Coil's `RealNetworkObserver` (`.networkObserverEnabled(false)`) on both `jellyfinImageLoader` and `createCoilImageLoader` so VPN (WireGuard/NordVPN/Tailscale), Pi-hole, and unvalidated Ethernet Android TV devices no longer fail every poster with `HTTP 504 (only-if-cached)` while API metadata and playback succeed.
  - Separated Jellyfin auth origin (`isTrustedJellyfinAuthOrigin`) from safe redirect allowance (`isAllowedJellyfinArtworkUrl`) so same-host custom-port redirects (`:8443`, `:8920→:443`, etc.) and public CDN image redirects succeed with `Authorization` stripped cross-origin while preserving all SSRF/LAN isolation guards; added canonical post-redirect `serverUrl` capture (`probeServerCanonical`), Tailscale `.ts.net` + dual-stack LAN root support, HTTP/1.1 pinning with `StreamResetException` retry, and parental-unlock artwork auth re-sync.
  - Prevented permanent `DiskCache` poisoning from `2xx` HTML/empty responses (`NonImageArtworkResponseException`), rotated Jellyfin cache to `jellyfin_image_cache_v2` (wiping legacy upgrade caches), fixed `AsyncImagePainter` retry invalidation on `Refresh`/`Retry artwork`/reconnect, switched default poster URLs to native format with single-shot `rawOriginal` (HTTP 500) and `forceJpg` (decode failure) fallbacks plus tagless Movie/Series support, and added an R8-proof secret-free artwork error banner + `Retry artwork` action across all 7 locales.
  - Fixed TV `DPAD_DOWN` off-screen `LazyRow` focus targets and library-retry bounce-to-Home (`retryActiveJellyfinView`) in `OnDemandScreen`, and compacted the 8-tab 1080p TV top bar in `ClubhouseNavigation` so `Settings` never clips next to the clock.
- **Feedback Dialog Crash on Android 16 (`FeedbackDialog`, `FeedbackDialogDeviceTest`):** Replaced Android ICU-unsafe `[:` / `:]` character-class regex syntax that caused a main-thread `PatternSyntaxException` when opening **Settings → Backup & Privacy → Send feedback**, cached active secret matchers per dialog session, removed the duplicate `"Close"` pill, and added instrumentation test coverage.
- **HLS DVR Live Capture & Android TV Instrumentation Suite (`LiveCapture`, `RecorderDeviceTest`, `AdaptiveUiTest`, `SourceEditorWindowTest`):** Resolved HLS live recording startup timeout so HLS DVR reliably writes playable media alongside MPEG-TS, aligned onboarding/source-editor test selectors, and restored deterministic keyboard/TV initial dialog focus in `AdaptiveDialogScaffold` and `BroadcastPickerDialog`.
- **3-Theme Dark-Video Contrast & Parental Window Hardening (`PlexTheme`, `PlayerScreen`, `MultiViewScreen`, `RecordingsScreen`, `CastUiComponents`, `DialbirdRootApp`, `ParentalSettings`, `OnDemandScreen`):** Prevented Clubhouse Light dark ink/focus tokens from bleeding onto dark video overlays (`BroadcastOledDarkPalette` dark-room isolation), upgraded dark-theme `PlexMetadataTag` badges to WCAG AA `PlexAccentText`, added `FLAG_SECURE` to `ParentRestrictions`, fixed duplicate/stale `FocusRequester` bindings in VOD detail dialogs, and added RTL `bidiWrap` on player EPG time ranges.

### Improved (UI Polish & Compose Efficiency)
- **Zero-Regression Compose Efficiency (`MainActivity`, `PlexTheme`, `TvGuideScreen`, `PlayerScreen`, `MultiViewScreen`, `SportsScreen`, `OnDemandScreen`, `RecordingsScreen`, `SettingsScreen`, `ClubhouseTextField`, `DialbirdRootApp`):**
  - Removed redundant full-screen opaque black overdraw behind live hardware video in `PlayerScreen` and `MultiViewScreen`, and redundant poster/caption overdraw in `OnDemandScreen`.
  - Scoped 500ms/10s/30s/60s clocks, `TvFocusRestoreScope`, Sports spotlight focus, Settings category-rail scroll tracking, `WindowInsets.ime`, and 60–120fps swipe-gesture HUDs to leaf composables; replaced tick counters with conflated `Channel<Unit>` timers and moved non-UI key flags out of `mutableStateOf`.
  - Offloaded O(20k) modal channel searches (`ChannelContextMenuDialog`, `MultiViewPickerOverlay`, `ParentRestrictions`, `RecordingChannelPickerDialog`) to `Dispatchers.Default`, cut IPTV VOD poster bitmap decode RAM by ~40% (`280×420`), and upgraded custom badges/shimmers/glyphs to zero-allocation `drawWithCache`.
- **Living-Room Visual Polish:** Unified Clubhouse dialog accents & header/footer hairlines, crisp vector glyphs (`PlexCheckGlyph`, `PlexMoreGlyph`, `PlexChevronGlyph`, championship trophy `SPORTS` icon), RTL-safe live/status rails across Guide/Sports/DVR, draw-phase airing progress bars across Guide/Recents/Mini-Guide, floating Multi-View HUD & audio badges, two-deck Cast remote layout, and structured TV PIN keypad & feedback confirmation cards.

---

## [3.0.1] - 2026-11-28 (`versionCode 301`)

Hotfix & security-hardening release integrating Jellyfin artwork/TV card fixes with all findings from the 5-model Google max-effort adversarial review while preserving zero new Gradle dependencies, zero new Android permissions, and Room schema v8.

### Fixed & Improved
- **Jellyfin Artwork Rendering & Compact TV Cards (`OnDemandScreen`, `IptvHttpClient`, `JellyfinClient`, `MainViewModel`):**
  - Removed `image/avif` from `COIL_ACCEPT_HEADER` and added `&format=jpg`, `Bitmap.Config.ARGB_8888`, `.allowHardware(false)`, and `rememberAsyncImagePainter` state gating so Jellyfin posters decode reliably without black GPU textures or empty cards.
  - Added multi-type Jellyfin artwork fallbacks (`Thumb`, `Backdrop`, parent `SeriesId`/`ParentBackdropItemId`, and tagless `Episode` primary), preserved `Authorization` headers across same-host HTTP->HTTPS redirects, and keyed UI artwork fetches with `sessionRevision`.
  - Compacted Android TV VOD/Jellyfin poster card sizing (`114.dp` shelf cards, `118.dp` grid cards) and wired deterministic TV D-Pad focus targets (`refreshFocusRequester`, active source/view pills, and empty state).
- **Parental Gate & Jellyfin / IPTV VOD Isolation (`ParentalGate`, `JellyfinClient`, `MainViewModel`):**
  - Enforced `ParentRules.groups` across IPTV VOD and Jellyfin even when `lockReplays == false` (`allowsVodCategory` fails closed on blank categories, Home feed suppresses cross-library rails when any library is excluded, wildcard `"*"` searches scope strictly to allowed libraries, `libraryViewName` propagates through Series/Season/Episode detail & playback, and relock clears/cancels restricted jobs & playback).
  - Fixed `applyParentRules` so `shutdownJellyfinImageLoader` only runs when `rules.restricted` is true (never tearing down image auth on unlock), and closed config-mutation TOCTOU races inside `configMutex.withLock` and `NonCancellable` transactions.
- **LAN Web Editor, SSRF, SMB NAS DVR & Playback Polish (`LanPlaylistEditorHandler`, `assets/lan_editor.html`, `IptvHttpClient`, `SyncRepository`, `RecordingScheduler`, `SmbSharedDvrIndex`, `VerifiedStreamStatsStore`, `ScoreAlertMonitor`, `TvGuideScreen`, `IptvPlayerPool`):**
  - Fixed `/editor` DOM escaping & 250-item batch chunking, probe redirect/SSRF pinning (`.followRedirects(false)`, `OriginZonePolicy`), per-URL EPG private-LAN checks, and synchronous Jellyfin disk-cache deletion fallback.
  - Allowed deletion of expired stale `ACTIVE` shared-NAS DVR recordings without remote sync resurrection, enforced strict SMB password reuse & TLS downgrade guards, bounded `VerifiedStreamStatsStore` to `128 KB` with raw title hashing, and fixed `ScoreAlertMonitor` multi-game deltas, EPG `<60s` sliver gaps, and live edge offsets.

---

## [3.0.0] - 2026-11-28 (`versionCode 300`)

Major quality, stability, performance, and feature release combining full remediation of all 18 P1 and 40 high-ROI P2 audit findings with four VesperTV-inspired upgrades while preserving zero new Gradle dependencies, zero new Android permissions, and Room schema v8.

### Added
- **LAN Web Playlist & EPG Editor + SMB NAS Tab (`LanPlaylistEditorHandler`, `assets/lan_editor.html`):** Built-in dark OLED web editor served over LAN HTTPS at `/editor` with secret-free DTOs, 5 tabs (Channels, Groups, EPG Sources, Duplicates & Bounded Probe, Undo), parental-lock enforcement, and SMB NAS DVR configuration at `/api/smb`.
- **Android TV Home Live-Card Auto-Expiry (`TvHomeLiveExpiryReceiver`):** Schedules an inexact alarm when live sports cards are published to the Leanback channel row and prunes expired cards automatically.
- **Health-Aware & Title-Copy Auto-Failover + Verified Stream Badges (`VerifiedStreamStatsStore`):** Records actual decoded resolution, frame rate, and HDR/Dolby Vision format per channel (bounded 500-LRU, `< 25 KB` JSON, invalidated on rename), prefers healthy/verified peers on failover including `normalizeCopyFallbackKey` title-copy clusters, and renders verified badges (`4K60 ✓ · DV`, `1080p60 ✓ · HDR`) in the TV Guide and Player OSD.
- **Opt-In Play-Safe Live Score Alert Pill (`ScoreAlertMonitor`):** Disabled by default; shows non-focus-stealing top-end score update pills for followed teams during playback with silent initial seeding, 15s cooldown, and a Spoiler-Safe toggle.

### Fixed & Improved
- **Security & Parental Controls:** Hardened literal credential placeholder validation (`P1-SEC-01`), expanded TV-Clone SAS verification code to 80 bits (`P1-LAN-01`), gated external player handoffs & secondary raw-channel lookups (`P1-PAR-01`, `P2-PAR-01`), and bound biometric parental unlock to a hardware Keystore key invalidated on new enrollment (`P1-PAR-02`).
- **Config, I18N, Sync & Guide Stability:** Fixed snake/camel team-config restore parity (`P1-CFG-01`), preserved combining marks/accents in Hindi/French/Arabic titles with diacritic-folded search (`P1-I18N-01`), stabilized channel IDs across Xtream/HDHR/M3U syncs (`P1-SYNC-01/02`), tightened single-claimant XMLTV alias mapping (`P1-EPG-01`), stabilized timeline cell keys (`P1-GUIDE-01`), and reduced EPG/Auto-DVR/TV-Home CPU/heap work (`P1-STATE-01`, `P1-PERF-01`, `P2-PERF-01..12`, `P2-TVHOME-01/02`).
- **Playback, Jellyfin, DVR & SMB:** Restored legacy ASS/SSA/SRT/WebVTT subtitle decoding for Jellyfin side-loaded subtitles on Media3 1.8.0 (`P1-PLAY-01`), improved Jellyfin 120 Mbps auto direct-play + reverse-proxy path handling (`P1-JF-01`), prevented failover recording overwrites & added HLS live capture recovery (`P1-DVR-02/03`), and enforced stale-active/terminal monotonicity for shared NAS DVR indexes (`P2-SMB-03/07`).
- **TV D-Pad Navigation:** Fixed TV remote `DPAD_DOWN` focus bounce when moving from On-Demand to Jellyfin controls in both the top Navigation / `OnDemandScreen` header and the `SettingsScreen` category anchor rail.

---

## [2.5.5] - 2026-11-27 (`versionCode 255`)

Manual source expiration date tracking (Room schema v6) plus comprehensive remediation of all 48 UI & UX audit findings across Android TV, mobile phones, tablets, foldables, Arabic RTL, accessibility, Chromecast remote ergonomics, and the LAN Phone Setup web UI.

### Added
- **Source Expiration Dates (Room v6):** Added optional `manualExpiryEpochSec` support across Xtream, M3U, Stalker, and HDHomeRun sources (`SourceExpiryPolicy`, DB v5→v6 migration, backup codec persistence, quick `+30d / +90d / +6m / +1y` presets, and live midnight-ticking `Expired` / `Expires soon` status badges).
- **Adaptive Launcher Icon & Android 16 Monochrome Layer:** Added `mipmap-anydpi-v26/ic_launcher.xml` and `ic_launcher_round.xml` with crisp vector foreground (`ic_launcher_foreground.xml`), brand `#101217` background, and Material You `<monochrome>` silhouette (`ic_launcher_monochrome.xml`).
- **Interactive Touch Scrubbing & Handheld Polish:** Replaced static VOD/catch-up/replay timelines and Cast timeline/volume bars with interactive Material 3 `Slider`s (`48dp` targets, scrub-preview tooltip, haptic detents); added `PullToRefreshBox` on Guide/Sports/Channels, swipe-down collapse + drag handle on `CastRemotePlayerOverlay`, and a Settings quick-jump category chip rail.
- **Zero-Typing TV Quick Clone SAS Verification:** Added LAN-only TLS certificate probing (`LanTvCloneClient.probeServerCertificateFingerprint`) and an 8-character visual Security Code (`XXXX-XXXX`) + 128-bit prefix shown on both TVs for one-click verified cloning without 32-character hex typing, while preserving strict TLS certificate pinning and manual entry fallback.
- **True Negative Subtitle Timing Offset (`CaptionLeadOffsetTextRenderer`):** Wired negative caption offsets directly into Media3's `TextRenderer` via `IptvPlayerPool` and unified caption presets across Player Quick Options and Settings (`CaptionStylePresets`).

### Changed & Fixed
- **Critical P0 Fixes (TV, Phone, Tablet, Foldable, RTL):**
  - Fixed Arabic OS → LTR in-app language trap (`PlexTheme.kt` explicit `LayoutDirection.Ltr`).
  - Eliminated double IME subtraction and recursive nested-dialog shrinkage in `AdaptiveDialog` (measuring activity `WindowMetrics` + static system/cutout insets once) and kept Source Editor validation errors & HTTP warnings always visible in landscape.
  - Fixed Source Editor TV `focusProperties { down }` chain so `authHeaderValue` and `epgOffset` are never skipped.
  - Fixed TV EPG catch-up left paging (`windowStepOffset > -144`), focus-preserving `CH±`/`PG±` jumps, and persistent `anchorTimeEpoch` vertical navigation.
  - Split `PlaybackFrame` into `videoOverlays` + `content` so Foldable Tabletop Mode keeps subtitles, buffering, error recovery, corner clock, gesture HUD, and Stats for Nerds over the upper video pane.
  - Fixed TV Onboarding step focus (focusing step content on Steps 1–4), TV Back-to-Guide focus race (`pendingGuideTabFocus`), Multi-View TV Back trap (`BackHandler`), nested TV tile Fullscreen pill, and silent 150-channel picker truncation.
  - Migrated Player dialogs (`SleepTimerDialog`, `PlayerQuickOptionsDialog`, `TrackSelectionDialog`), `RecordDialog`, `AddAutoDvrRuleDialog` (inline channel picker step, no nested dialog), and Settings dialogs onto `AdaptiveDialogScaffold` with guaranteed initial TV focus and `TvFocusRestoreScope` restoration across all screens; fixed `SavedPlayer` top-bar focus auto-hide and narrow-phone clipping.
  - Fixed `CastRemotePlayerOverlay` Light Mode contrast collapse (`BroadcastOledDarkPalette` + `PlexAccentText`) and replaced `showTvCloneShareDialog` with a 3-option `AdaptiveDialogScaffold` including an explicit `Cancel` button focused first on TV.
- **Accessibility, Contrast, Typography & Layout Hygiene (P1–P3):**
  - Preserved navigation labels above `1.3x` font scale; added permanent `84dp` compact rail on medium tablets (`600–839dp`) and slim top utility bar in short landscape windows; upgraded global Toast with TV overscan margins, `MENU`/`Y` Undo shortcut, and ViewModel dismissal.
  - Standardized `ClubhouseFocus` rings, `dialbirdSwitchColors()`, HDR-safe BT.2408 `#E6E3DA` player white, `12sp` TV metadata tags, luminance-aware grapheme-safe `LocalVectorBadge`, non-color-only status glyphs (`PlexSyncStatusGlyph`, Grid `OFFLINE` tag, Mini-Guide `Now playing` glyph), and light/dark status-bar sync over fullscreen video.
  - Upgraded `ClubhouseTextField` with TV Browse/Edit mode indicators, hardware keyboard passthrough, and `isError` semantics; added TV-safe masked PIN keypad & localized group filtering in `ParentalSettings`; consolidated Player Bottom OSD, auto-faded Touch-Lock Unlock pill, enabled timeshift double-tap seek, and hid unsupported Rotate pills on Android 16+ large screens.
  - Added `selectableGroup()`, `heading()`, `LiveRegionMode.Polite`, Arabic BiDi wrapping & sign isolates, ESPN status token localization, Dialbird-themed Compose Date/Time & Confirm dialogs replacing legacy Holo/raw `AlertDialog`s, progressive disclosure in `ChannelContextMenuDialog`, and gated destructive Turn-off-PIN / SMB-Clear confirmations.
  - Hardened `LanOnboardingServer` web UI with `color-scheme: dark`, `#626E69` borders, `:focus-visible` outlines, `<label for>`, `type="url"`, `#restoreMsg` inside Card 2, `sessionStorage` draft persistence on language switches, quick expiry chips, password visibility toggles, safe-area viewport inset, and 7-language localized API error responses.

---

## [2.5.4] - 2026-11-27 (`versionCode 254`)

Fast cold-startup channel cache, configurable background EPG/playlist refresh, full line-by-line codebase hygiene audit, and handheld-only Google Chromecast support (strictly hidden and uninitialized on Android TV / Google TV / Fire TV).

### Added
- **Fast Startup Playlist/Channel Cache (`StartupCatalogCache`):** Added an atomic, secret-free JSON snapshot in `noBackupFilesDir/cache/startup_catalog_v1.json` (up to 2,500 channels prioritizing favorites & recents + 300 EPG summaries, `streamRef`/headers stripped, automatically paused & wiped whenever Parental Controls are enabled) for instant Frame-1 catalog rendering with seamless Room hydration on channel tune, lazy Coil/OkHttp/client initialization, combined DB observer, non-blocking Keystore connection-budget refresh, and shimmer loading skeletons before first catalog hydration.
- **Configurable Background EPG / Playlist / Channel Refresh:** Added dedicated **Background Refresh & Startup Cache** Settings card (localized across all 7 languages) with Background Auto-Refresh ON/OFF toggle, Scope (`Playlists, Channels & EPG` vs. `EPG Guide Only` via `SyncRepository.syncEpgOnlyEnabledSources`), refresh interval (`2h / 4h / 6h / 12h / 24h`), Refresh Stale Sources on Startup toggle, Metered Network toggle, Fast Startup Channel Cache toggle with live stats & Clear Cache action, and one-tap **Refresh EPG Only** button, persisted in `ConfigBackupCodec` backups and handled by `PeriodicSyncWorker`.
- **Handheld-Only Google Chromecast Support (`com.dialbird.app.cast`):**
  - Free Direct Casting via Google Default Media Receiver (`CC1AD845`) using `play-services-cast-framework:22.2.0` + `androidx.mediarouter:mediarouter:1.8.1` with zero native `.so` additions and `AD_ID` stripped via `tools:node="remove"` (zero `ACCESS_FINE_LOCATION` or TV-blocking `<uses-feature>` flags).
  - **Strict TV Detection & Zero TV Footprint:** Hardened `isTvDevice` (`UI_MODE_TYPE_TELEVISION || FEATURE_LEANBACK || FEATURE_TELEVISION`) and `PlayQualityPolicies.isCastAllowedForDevice`; on Android TV / Google TV / Fire TV devices, the Cast SDK and `MediaRouter` are never initialized and no Cast controls ever appear.
  - **Mobile & Tablet Cast UX:** Palette-aware route picker, top utility bar Cast button, landscape phone More sheet action, channel context menu **Cast to TV**, persistent mini-controller bar (with toast bottom-inset offset), in-player Broadcast-Dark **Cast Remote Controller** (play/pause, seek, TV volume/mute, CH±, Mini-Guide, Recents, Feed Picker, Sleep Timer, **Play on This Device** handoff), hardware volume key routing, one-time Direct Cast credential disclosure dialog, Xtream live `.ts` → `.m3u8` rewrite (`CastStreamPlanner`), `StreamCapacity` + `ViewerTransport.remoteCastClosed()` 1-connection handoff, Media3 `MediaSession` release on cast handoff, and PiP/AFR/orientation/parental-lock coordination.

### Changed & Fixed
- **Full Line-by-Line Hygiene Pass:** Cached `CredentialStore.allSecrets()` and `smbConfig`, eliminated per-card `Settings.Global` / `PackageManager` IPCs via `LocalMotionEnabled` / `LocalIsTvDevice`, moved `ConfigBackupCodec.decodeJson` off Main thread (preventing 600k PBKDF2 ANRs), deduplicated `StreamUrlResolver.sanitizePublicLogoUrl`, switched EPG search to `ASC` upcoming ordering, replaced deprecated `AudioCapabilities` / `SOFT_INPUT_ADJUST_RESIZE` APIs, cleaned dead code/unused strings across all 7 locales, and tightened `build-local.ps1` manifest checks against `AD_ID` and TV-blocking required features.
- **Privacy & Play Console Docs:** Updated `PrivacyPolicyDialog` across all 7 locales and `docs/PLAY_STORE_SUBMISSION.md` Data Safety disclosures for optional mobile/tablet Google Cast SDK telemetry.

---

## [2.5.3] - 2026-11-26 (`versionCode 253`)

Comprehensive Play Store release-readiness audit remediation across security, catalog ingestion, live playback & DVR resilience, state architecture, TV D-pad ergonomics, accessibility, 7-locale polish, and build verification.

### Security, Privacy & Parental Controls
- **Quick Clone Hardening:** Removed TLS certificate fingerprint broadcasting from unauthenticated LAN UDP discovery (`LanOnboardingServer` / `LanTvCloneClient`), raised mandatory on-screen fingerprint verification to `>= 32` hex characters (`>= 128` bits), rotated ephemeral clone keys per session, enforced clone-mode route isolation (`403` on non-clone endpoints), and added response-size caps.
- **Encrypted Credential Backups (`ConfigBackupCodec` v6):** Credentialed backup exports now require an `>= 8`-character passphrase encrypted with `PBKDF2-HMAC-SHA256` (600,000 iterations) + `AES-256-GCM`; plaintext clipboard/share of credentials is blocked while retaining backward-compatible v1–v5 import and stricter credential redaction on sanitized exports.
- **Transport, SSRF & Parental Gate:** Scoped HTTP allowlisting per configured source URL, initialized cold-worker secrets before network sync, blocked IPv6/IPv4-mapped/ULA/CGNAT/metadata redirects across public→LAN zones and Coil image loads, migrated `ParentalGate` to enforce locked rules on Android TV Home / Watch Next even while temporarily unlocked in-app, and sanitized `LanOnboardingServer` error responses and CSP headers.

### Catalog Ingest, EPG & Sports Hub
- **Empty-Catalog Protection & Atomic Swaps:** Prevented temporary empty Xtream/M3U/HDHomeRun/Stalker responses from wiping previously synced channels, favorites, or schedules; fixed streaming staging swaps, HTTP `304` handling, XMLTV entity/timezone edge cases, and ungrouped channel preservation in `SourceGroupFilter`.
- **Sports Matching & Replay Precision:** Tightened `SportsChannelMatcher` so bare pro city names no longer false-match unrelated sports/teams while preserving college university matches; routed `US| NBC SPORTS` / RSN groups cleanly into `US Sports`; preserved `NASCAR Cup Series`, `World Series`, and `Music City Bowl` replays in `SportsReplayFilter`.

### Playback, Timeshift, Audio & DVR/NAS Resilience
- **Live Timeshift & Progressive TS Edge Handling:** Retired URI-keyed disk `SimpleCache` on live streams (clamping legacy `> 120s` prefs safely to `2m` in-memory back-buffer and cleaning leftover cache dirs off-Main), and fixed progressive MPEG-TS Jump-to-Live and behind-live offset calculations.
- **DVR Foreground Service & SMB NAS Safety:** Migrated `RecordingService` from `FOREGROUND_SERVICE_DATA_SYNC` to `FOREGROUND_SERVICE_SPECIAL_USE` with explicit manifest subtype declaration; added SMB write reconnect-and-append recovery, opt-in SMB2 unencrypted LAN compatibility toggle (SMB3 encryption default), advisory lock + read-error abort protection on `dialbird-dvr-index.json`, `nas_shared` source isolation from local alarm scheduling, NFKD ASCII filename parity, HLS failover `#EXT-X-DISCONTINUITY` continuation, unpadded Auto-DVR overlap deduplication with back-to-back padding trim, and 90 kHz PTS + `time_signal` `CUEI` SCTE-35 commercial break detection.
- **Multi-View Hardware Decoder Budget:** Prevented single-instance experimental AV1 decoders from artificially capping 4-tile H.264/HEVC Multi-View on capable hardware.

### State Architecture, UI / TV D-Pad Ergonomics & Localization
- **Hot-State Isolation & Process-Death Persistence:** Split live subtitle cues and sleep-timer countdown into dedicated StateFlows, persisted active navigation/player/Multi-View IDs via `SavedStateHandle` (re-checked against `ParentalGate`), moved hardware codec probing & bundled sports config loading off the Main thread, and serialized source/backup writes with `configMutex`.
- **TV D-Pad Blockers & Focus Craft:** Added edge-to-edge D-pad time paging + `CH±`/`PgUp`/`PgDn` row paging + `focusRestorer()` to TV Guide (with exact absolute-positioned cell layout), fixed Player Recent Channels strip initial focus, wrapped Source Group Filter / Clone / Preset modals in pinned-footer `AdaptiveDialogScaffold`, added `RestoreFocusOnOverlayDismiss` across overlays/banners/Recordings player, and resolved OK long-press orphan key-up pauses.
- **Contrast, Accessibility & 7-Locale Polish:** Raised `BroadcastOledDarkPalette.accent` to `#2E946B` (`5.06:1` WCAG AA) and light-mode warning amber to `#A14A08`, separated focused vs selected pill styling with `✓` + `RadioButton` / `heading()` semantics, added accessibility-aware OSD timeouts, timestamped caption delay queue, scrollable TV Privacy Policy + QR, single-column TV Source Editor & tablet Settings layout, RTL `ClubhouseTextField` label alignment, destructive delete confirmations, and 7-locale `<plurals>` + localized error codes.

### Build, Docs & Regression Verification
- Upgraded matched Media3 `1.8.0` + Jellyfin FFmpeg `1.8.0+1`, pinned `bcprov-jdk18on:1.80`, tightened `proguard-rules.pro` and `verifyReleaseBuildConfig`, updated `android/build-local.ps1` manifest verification for `FOREGROUND_SERVICE_SPECIAL_USE`, updated `docs/PLAY_STORE_SUBMISSION.md` (ESPN Data Safety, `specialUse` FGS, notification rationale, ARM release ABIs), and added targeted regression suites (`SsrfAndTransportPolicyTest`, `QuickCloneAndBackupSecurityTest`, `CatalogAndSportsRegressionTest`, `DvrAndTimeshiftRegressionTest`, `ParentalGateAndWatchNextTest`, and `DialbirdMigrationTest`).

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
