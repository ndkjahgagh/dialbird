# Changelog

All notable changes to **Dialbird** are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and release versions correspond to `dialbirdVersionName` (`dialbirdVersionCode`) in `android/gradle.properties`, the single version source for Android, Desktop, the DVR agent, MSIX packaging and Plex/Jellyfin client headers.

---

## [Unreleased]

## [3.11.0] - 2026-12-31 (`versionCode 396`, Room schema `v24`)

### Added

- Start Multi-View from live TV with the current game in the first tile. Pick another live game or a specific broadcast, subject to device and provider limits.
- Pair a browser from Settings for local playback controls. Browse channels and current programs, resume an item, choose tracks or add a game without opening source administration. Changing profiles ends access.
- Review a provider refresh that loses favorites, scheduled recordings, followed-team coverage, sports channels or guide data. The previous lineup stays available until the matching change is accepted.
- Discover new episodes on Home after the first profile-specific catalog scan. Discovery uses available Plex, Jellyfin and IPTV metadata and excludes watched copies.
- Turn on the session dashboard under Network diagnostics. See rolling median and p95 timings, failed opens, playback errors, UI frame cadence, heap use and channel count.

### Changed

- Single playback, Multi-View and DVR honor up to three ordered backup choices. Each mode still checks eligibility, capacity and provider-specific fallback rules.
- Guide channel and library searches page through results, preserve focus by item ID, offer suggestions for sparse channel searches and limit concurrent channel artwork requests.
- No database migration is required. Existing Room schema v24 is unchanged.

## [3.10.0] - 2026-12-31 (`versionCode 395`, Room schema `v24`)

Quality, security, concurrency, and reliability hardening release resolving Round 2 review findings across household sync/outbox, Jellyfin/Plex offline playback, EPG health/narrow invalidation, Android/Desktop local media, DVR scheduling & Windows NAS continuity, Compose/Apple UI, and the G04 release verification gate. No Room schema migration (`v24` unchanged).

- **Sync & Outbox (`S01`–`S06`, `P03`)**: Zero-migration chunked `SyncApplyCheckpointStore` avoiding Android's 2 MB `CursorWindow` limit with full post-crash baselines for modules, UX settings, and tombstones; `SyncTombstonePolicy` preserving pre-S05 published tombstones and intersecting post-crash `validProfileIds`; explicit truncated-recovery handling and fail-closed `repair*Store(keepRecoverableBase = true)`; `queueRevision` optimistic locking across all 6 flush-side outbox updates; case-insensitive `homeUserId` and equal-timestamp `markedWatched` migration tie-breaks.
- **G04 & CI**: Fail-closed `jsonschema` enforcement (installed pinned in Android CI), table-driven semantic parity, release-gate evidence minimums, artifact path-traversal/symlink checks, and fail-closed relative-link validation for `RELEASE_VERIFICATION_MATRIX.md`.
- **Media, EPG, Local Media, DVR & UI**: Shared `TuneTimingTracker` and `LocalMediaFileUtils`, Jellyfin subtitle/negotiation hardening, MinHash station-overlap guide health, fail-closed volume identity & SAF/Desktop security, serialized Android DVR alarm retiming, unified `D04` segment availability and `rev` checks, Apple MPV seek correlation, and Compose/Apple `S01`/`P04`/`G02`/`G03`/`T04` polish.

## [3.9.1] - 2026-12-25 (`versionCode 394` pre-release, Room schema `v24`)

### Android and shared code

- Preserve the shape of video when filling a single-player surface, including heavily scaled, low-resolution sources. Picture-in-picture continues to use the visible video bounds.
- Give longer phone tabs more space without moving the buttons when selection changes. Make navigation labels easier to read at large font sizes on foldables and tablets. Keep destinations reachable when the navigation rail needs to scroll.
- Keep guide titles in view while panning, improve keyboard navigation in guide search and restore the selected station after catalog updates.
- Migrate Room from schema 20 to 21 (new automatic recordings track their rule while older recordings and dismissals keep their existing data) and from schema 21 to 22 (`DROP INDEX IF EXISTS index_channels_sourceId`, removing a redundant left-prefix index on `channels` already satisfied by `(sourceId, visibility, bucket)` and `(sourceId, channelId)`).
- Apply the selected language to source status messages during setup. Add a local demo that lets people try the guide and player without entering provider details.
- Keep the LAN editor’s change history when undo is interrupted and ask before removing an XMLTV feed.
- Pre-release `3.9.1` remediation fixes across core-data parsers, Plex/Jellyfin/DVR, TLS trust, proxy/LAN/SMB, core-vm parental controls and playback lifecycle, localized privacy policy effective dates and Xtream field copy, and synchronized release/architecture documentation.

### Desktop, Apple platforms, CI & packaging

- Improve desktop player recovery when the video output changes, fix Windows DXGI HDR slot 27 handling, restore pop-out window placement and update Windows package resources.
- Refine guide navigation, container lifecycle, sync, and playback controls on Apple devices. Add coverage for guide focus, replay selection, localized labels and saved recordings.
- Harden CI workflows (`testflight-release` GitHub Environment and `main`/`v*` ref guard, `persist-credentials: false`, fail-closed Linux LGPL exit gate on verification errors, SignPath signer `Subject` + RFC 3161 `TimeStamperCertificate` verification, tightened crash-log secret scrubbing), unify canonical 20-marker GPL scanning and all-occurrence feature checks across Android/Windows/Linux verifiers, harden upstream HTTPS/SHA-256/commit pinning in `build_linux_lgpl_mpv.sh`, and harden the Cloudflare Worker/Pages adapter and local support WSGI service.

## [3.9.1] - 2026-12-25 (`versionCode 391`, updated to `versionCode 394` in `[Unreleased]`)

Initially cut on Room schema `v20` (subsequently advanced to `versionCode 394` and Room schema `v22` in `[Unreleased]` above). This pre-Play-Console hardening release fixes a Smart Filter `rawLineupDigest` data-loss bug and targeted `3.9.0` regressions, improves Android/TV, Compose, ViewModel, and SMB playback efficiency, and cleans up Android manifest, ProGuard, dependency, and dead-code hygiene.

### Fixed

- **Smart Filter playlist data safety (`DATA-1`, `DATA-4`):** suppressed persisting `playlist_sources.rawLineupDigest` whenever Smart Filter discards `import_fallback` rows and disabled the M3U raw fast path and prefix adoption when channel `sortOrder` saturates at `999,999`, preventing partial or empty lineup commits on subsequent refreshes; aligned M3U raw config hashing with local calendar dates around midnight.
- **SMB chase-play & pooled session recovery (`DATA-2`):** refreshed file lengths on reused `SmbLoopbackHttpProxy` sessions before byte-range checks so growing recordings do not hit stale HTTP 416 errors, automatically replacing broken pooled sessions if a length refresh fails.
- **Audio routing, Cast, stream variants & guide consistency (`APP-2`, `APP-11`, `VM-2`, `VM-5`, `UI-10`):** cancelled in-flight `libmpv` audio-routing re-probes on stop/pause and guarded audio-output reloads against stopped or paused playback; fixed `DialbirdCastController` retry-cooldown queueing, cleared pending callbacks on release, and avoided retaining Activity references in route picker callbacks; trimmed `canonicalKey` when building channel stream variants; refreshed effective guide IDs inside running EPG loads when catalog revisions change; and unified macOS/Desktop fullscreen shortcut handling in pop-out windows.

### Changed

- **Store, guide & catalog efficiency (`VM-1`–`VM-4`, `VM-6`, `VM-9`, `DATA-6`):** shared and memoized `ensureEffectiveGuideIds` across EPG, DVR, and UX controllers (keeping steady-state empty overrides cached); pre-warmed `CatalogIndex` and sports failover lookups off the main thread and offloaded failover peer searches and large-catalog Multi-View budget calculations; replaced linear full-catalog scans in Multi-View restore and standby with O(1) index lookups; avoided unnecessary `catalogRevision` bumps on LAN editor channel/group edits, skipped redundant catalog reloads when sources are unchanged, reused previous EPG max-end timestamps on HTTP `304`, and coalesced display-setting reprojections via keyed jobs.
- **Android/TV playback & Compose responsiveness (`APP-1`, `APP-3`–`APP-5`, `APP-9`, `APP-10`, `UI-1`–`UI-9`, `UI-11`):** deduplicated per-slot audio capability probes and live-settings passes across Media3 and `libmpv`, switched `DeviceMediaCapabilities` prewarm to `Dispatchers.IO`, cached thermal status and resolved override locale, fast-pathed healthy `AudioTrack` buffers while preserving post-stall reset windows, and removed duplicate cold-start AFR/PiP work; cut unnecessary Compose recompositions and idle polling across TV Guide rows/modals/hover dwell, player timeline/OSD/stats/sleep widgets, VOD downloads, artwork loading, and focus cards while preserving TV D-pad focus-band navigation.
- **Manifest, ProGuard, dependencies & dead-code cleanup:** removed legacy `USE_FINGERPRINT` permission, redundant `usesCleartextTraffic`, and `mipmap-anydpi-v26` launcher qualifiers; normalized `dialbird://` intent data filters and excluded `META-INF/LICENSE.md`; pruned redundant ProGuard rules, unused Gradle dependencies in `:core-data` and `:shared-ui`, and verified unreferenced shims, wrappers, and dead code across `:app`, `:core-data`, `:core-vm`, and `:shared-ui`; unified `SharedMpvOptions.aspectModeProperties` across Android and Desktop; and added orphan cache cleanup in `VodReplayCache`.

## [3.9.0] - 2026-12-25 (`versionCode 390`)

The local database moves to Room schema `v20`. All existing channels, guide data, favorites, watch progress, recordings, and settings are preserved, but Dialbird `3.8.1` and earlier cannot open an upgraded `v20` database. This release focuses on major channel, playlist, and guide refresh speedups across every platform, Android/TV/Fire TV and Desktop/DVR Agent fixes, Windows/Linux/macOS packaging & LGPL compliance improvements, Apple performance/parity/CI upgrades, and deep internal architectural cleanup.

### Added

- **Room `v20` database upgrade:** added covering indexes on `epg_programs` (`(tvgIdLower, endEpochSec, startEpochSec, sourceId)` and `(sourceId, endEpochSec, tvgIdLower)`) for faster cold-start guide/supply queries and added `playlist_sources.rawLineupDigest` so unchanged M3U refreshes skip decrypting and re-sealing channel storage.
- **Cross-device Dispatcharr sync compatibility:** UserSync now identifies Dispatcharr sources by server URL, channel profile, and XC username (omitting the optional DVR API login) while emitting and recognizing legacy `3.8.1` digests so watch-only and DVR-configured devices—including mixed `3.8.1` and `3.9.0` households—sync favorites and deletions cleanly.
- **Apple feature parity & Top Shelf:** added the timeline grid on iPhone and Split-View iPad, 7-day guide jump pills with DST-safe slot math, background `URLSession` offline downloads that keep running past ~30 seconds in the background, unified Plex/Jellyfin/VOD Continue Watching deep links in tvOS Top Shelf, and parity settings for Dispatcharr, HDHomeRun, Extra EPG, per-channel EPG, storage maintenance, Jellyfin bitrate, and catch-up archives.
- **Linux & macOS desktop packaging and CI:** added reproducible Linux LGPL `libmpv.so.2` build/provisioning scripts, portable `.tar.gz` packaging alongside `.deb`/`.rpm`, a macOS `.icns` app icon, `NSLocalNetworkUsageDescription` and entitlements, a dedicated headless macOS `dialbird-dvr-agent` launcher, and a shared JDK 17 CI action with vendor fallback.

### Changed

- **Playlist, XMLTV & guide refresh speedups:** interned XMLTV tags/attributes and added raw-byte subtree skipping for unmatched `<programme>` elements; deferred `#EXTINF` attribute parsing until after VOD/series fast-reject; added a pre-digest fast path for unchanged M3U playlists and deferred per-row encryption to non-repeating flush batches; added initial-sync EPG staging and commit fast paths; trimmed duplicate titles out of `channels.normBlob`/`channels_fts`; made catalog/failover/guide reverse indexes lazy; avoided unnecessary catalog rebuilds on source metadata writes or HTTP `304`; and pooled pinned `NSURLSession` instances on Apple during syncs.
- **Shared SMB playback & Desktop RAM efficiency:** promoted the pooled SMB loopback proxy and read-ahead buffer into `core-data` so Desktop saved-recording playback shares Android's pooled SMB read-ahead without duplicating proxy code; Desktop `libmpv` now reclaims idle frame buffers and GL resources after playback stops; and `dvr-agent` uses a smaller SQLite cache (`8 MB`, zero `mmap`) to cut background memory usage.
- **Compose & SwiftUI responsiveness:** added synchronous unfiltered guide and mini-guide projections so opening the Live Guide avoids initial shimmer flashes; replaced full-list scans and unconditional map rebuilds with O(1) lookups and lifecycle-aware state collection across Compose screens; sliced Apple's `AppModel` into domain-scoped `@Observable` slices, removed `@MainActor` full-catalog KMP array bridges, added shared `URLSession` artwork loading with disk caching, and wired `os_proc_available_memory()` for Apple RAM budgeting.
- **Apple CI & asset deduplication:** single-sourced shared fonts and `default_sports_config.json` in `apple/project.yml` (removing ~977 KB of duplicate assets), built device-only Release XCFrameworks for TestFlight archives, cached SwiftPM checkouts, and ran `build-for-testing` once across iPhone and iPad simulator suites.
- **Architecture & codebase cleanup (Wave 7):** introduced domain facades on `DialbirdStore`, extracted a shared JVM `libmpv` stream-security/HDR/options core across Android and Desktop (unifying strict `rtsps`/`rtmps` URL rules), consolidated encrypted secret-store JSON serialization into a shared `commonMain` `BaseSecretStore`, unified GPL/LGPL marker lists across scanners, trimmed unused Gradle dependencies, and decomposed the largest Android/Compose, Desktop build, and SwiftUI files into cohesive modules.

### Fixed

- **Android, Android TV & Fire TV:** restored Fire TV Cube (Android 9 / API 28) HDMI bitstream passthrough via the legacy `AudioCapabilities` fallback; re-probed `libmpv` audio output off the main thread when audio routing switches toward HDMI passthrough; fixed TV Guide D-pad navigation through the health banner, vertical channel-column stepping, and `-30m` focus ping-pong; unified TV saved-recording scrubbing and coalesced held FF/RW seeks; preserved player format telemetry badges across pause/resume and OSD toggles; fixed Android SAF chase-play and sub-1s seek clamping; stopped double-wrapping SMB sources in `ReadAheadDataSource`; passed resolved `effectiveGuideIds` to all Auto-DVR and Followed Programme evaluators; ensured post-commit WAL visibility during syncs; and updated Android TV Watch Next when spoiler-hiding preferences change.
- **Desktop, DVR Agent & Windows LGPL packaging:** fixed Windows MSIX and Portable ZIP packaging so Linux/macOS source offers are never bundled into Windows archives, eliminated duplicate `licenses/` directories, and enforced `verify_windows_lgpl_release.py` on Portable ZIPs as well as MSIX; moved Desktop saved-recording teardown off the Swing EDT to prevent UI freezes on close; replaced the `powershell.exe`/`csc.exe` Windows folder picker with native COM `IFileOpenDialog`; cached SMB probes on companion `/api/dvr/recordings` requests; waited for `--record` completion notifications before agent exit; cleaned up background watchers on Desktop shutdown; fixed macOS `Cmd+F`, fullscreen, `F5`/`Ctrl+R`/`Cmd+R` shortcuts, `launchd` `bootout` cleanup, and system media controls; and hid Windows-only AFR settings on Linux and macOS.
- **Apple (iOS, iPadOS, tvOS):** eliminated synchronous `mpv_get_property` calls on `@MainActor`; updated Metal layer `contentsScale` on window attachment for crisp Retina playback; fixed the cold-start `NWPathMonitor` race for offline downloads; guarded tvOS Top Shelf sports sync and added staleness checks; hid the Plex playback-mode picker when a completed offline copy exists; and updated stale privacy copy and removed dead localization keys across Apple catalogs.
- **Plex & Dispatcharr:** enforced WAN/LAN/Relay route guards and startup pause/cancel safety in Plex transcode/smart downloads, avoided stamping Home Smart Download sync times while on Plex Relay, excluded Dispatcharr DVR API credentials from triggering unnecessary catalog re-syncs, switched Dispatcharr channel matching to O(1) snapshot reuse, and updated `docs/DISPATCHARR.md` to match current Dispatcharr DVR, connection-budget, and cross-device sync behavior.

## [3.8.1] - 2026-12-24 (`versionCode 381`)

Room schema stays `v19`. This release rolls up Groups 0–4 and adversarial audit fixes across Android, Desktop, Apple, Plex, Dispatcharr, EPG sync, and performance. Apple builds (`apple-ci.yml`), Android API 35 instrumentation, real Plex server transcode/subtitle checks, and real Dispatcharr 0.34 hardware/server tests remain to be verified before publishing.

### Added

- Apple devices gain a Hidden Channels sheet in the Live Guide to unhide previously hidden channels.
- Desktop and Android guide/channel views surface low-RAM warnings before compacting the database, using real available memory and file-backed temp storage during `VACUUM`.
- Android `libmpv` playback adds runtime fallback from `plexsmb://` to HTTP when direct SMB playback fails, and keeps Plex auth headers on external HTTP subtitles.

### Changed

- Improved EPG matching, per-provider sync queuing, and guide caching: A8 key recompute is paged and skips FTS4 updates on key-only changes; `EffectiveGuideIdResolver` stores sparse overrides; Apple views use scalar counts and targeted program lookups instead of bridging full channel/EPG maps.
- Improved TV/tvOS focus flow and compact iPhone portrait toolbars/headers across Guide, Home, Multi-View, Player, Recordings, On Demand, Onboarding, and Sources.
- Removed verified unused code residue without changing Room schema `v19`.

### Fixed

- **Apple build & localization:** fixed nonexistent `theme.danger` / `theme.textSecondary` references in `PlexViews.swift`, and fixed `%1$s`/`%2$s` placeholders to `%1$@`/`%2$@` across 18 locales in `Localizable.xcstrings`.
- **Guide, groups, and sync:** enforced parental `blockedGuideIds` in `EffectiveGuideIdResolver`, fixed `+1`/`+2` and call-sign regexes plus search/Follow/AutoDVR resolution, filtered distinct TVG IDs to enabled sources, preserved group `#1` `sortOrder` on All On, emitted WebDAV tombstones on group deletions, preserved Pass-2 EPG on interrupted Due syncs, and drained queued sources on sync failure/delete/cancel.
- **Plex & Jellyfin:** fixed `setItemWatched` offline progress key (`offline_vod:`), added pre-scrobble session/profile/lock checks and route retry, cleaned child container outbox/progress/Continue Watching entries, updated outbox retirement (`markedWatched = 0`, excluding `abandoned`, legacy blank owner), fixed download sizing, switched raw Material `AlertDialog`s to `DialbirdConfirmDialog`, prevented playback-plan races on profile switches, switched Plex SSE streams to unbounded raw stream timeouts, and fixed Jellyfin `ChildCount` / watched cleanup parity.
- **Dispatcharr:** invalidated cached DVR recordings/privileges/scopes when sources are disabled, deleted, or change secrets; fixed JWT refresh CAS tracking; cleared stored credentials/tokens when changing Dispatcharr server URL; enriched missing `channelName` on 0.34 list and playback fetches; fixed Desktop `guessStreamFormat` to inspect URL path only for extensionless live streams; and aligned Apple Dispatcharr playback/delete/stop/refresh behavior with Android/Desktop.
- **Playback, input, and UI:** preserved pending open on background stop, fixed RFC 6265 intra-response cookie deduplication, switched `ClubhouseTextField` to a bounded FIFO echo queue, aligned Desktop live `Left`/`Right` player keys with TV (and bound `F` to fullscreen with `Shift+F` for Alternate Feeds), tightened A8 backup/prefix matching, fixed `BackupSuggestionEngine` exact-key network check, fixed `GuideSpotlightBanner` / `BrowseGroupsDialog` / `OnDemandScreen` / `FavoritesScreen` / `ProfilePickerDialog` / `GlobalReminderBanner` issues, and stopped `SmbSessionPool` idle reaper when no sessions remain.

## [3.8.0] - 2026-12-24 (`versionCode 380`)

Plex Relay and live TV from Jellyfin tuners are **untested previews**: neither has been tried against a real relay connection or a real Jellyfin tuner yet.

### Added

- **Untested preview:** when no saved address of your Plex server answers, Dialbird asks Plex for its current addresses and uses a direct one if it can. Plex Relay is the last resort. It is labelled, limited to about 1.2 Mbps video at 720p, never saved, and cannot be used for downloads. While it is in use, Dialbird looks for a direct address again the next time you browse Plex or start something.
- The TV guide keeps up to 7 days when at most 750 guide channels are in use and the device has enough memory. On Android and desktop, day buttons appear as far as the guide reaches. Apple devices keep their +1 day button. Automatic recordings are still booked about two and a half days ahead.
- Stalker sources have optional fields for a serial number, two device IDs and a signature. They are sent only when filled in and are hidden in logs. They have not been tried on a real portal yet.
- **Untested preview:** channels from the TV tuners of your Jellyfin server can be shown with your other channels. The switch is in the Jellyfin settings and is off at first. A tuner is given back when you stop watching. These channels cannot be recorded, cast or opened in an external player. On Android they never use the compatibility player.

### Changed

- A live channel that was playing and then stalls is reconnected once by itself before Dialbird asks. When live rewind is on and you have rewound or paused, it still asks first, so you keep your place.

### Fixed

- When a recording is refused, the reason is shown beside the buttons. On a TV it was out of sight below the window.
- After a jump to another day, the TV guide shows which day it is.
- "Add source" on the empty guide and on Home opens the Sources section of Settings instead of App Features.
- On Apple devices, a portal channel that could not be opened now shows an error. In Multi-View it can no longer end the app.

## [3.7.0] - 2026-12-23 (`versionCode 370`)

The local database moves to Room schema `v19`. Existing data is kept, but 3.6.6 and earlier cannot open an upgraded database. Each M3U playlist is downloaded in full once after the update.

### Added

- Jellyfin progress made offline or while the server is unreachable is sent when the connection returns.
- A Plex file that no player can open is converted by the server once, automatically.
- Catch-up works with providers that only answer the `timeshift.php` address form, including downloads.
- Guides may use any time zone name. Unknown names count as UTC.
- The Apple TV guide stays in the same time column when you move up and down, and keeps its time window while you watch a channel.
- VoiceOver names icon-only buttons on Apple devices and can adjust the playback bar.

### Changed

- A guide refresh writes only the programmes that changed, and an unchanged guide or line-up no longer reloads the app's lists. The database stays smaller.
- Guides with several feeds, and extra guides, are downloaded again only when the server says they changed.
- Channel lookups, the guide's rows and channel list filters are prepared off the main thread.
- A live channel that shows nothing within about 30 seconds stops with an error you can retry.
- When a provider refuses a stream because the account is in use, Dialbird retries once and then skips other addresses on that account.
- On accounts with one connection, desktop and Apple devices close the old stream before opening the next.
- Android remembers for a few hours that a channel needs the compatibility player.
- Live rewind in the compatibility player on Android stays in memory and no longer writes to storage.
- Automatic frame rate switching holds playback until the display is ready, for up to 2 seconds.
- Start Over in a programme's details begins at the start instead of the saved position.
- Desktop packages include language data only for the app's own languages. On a system set to another language, dates and language names appear in English.

### Fixed

- Android could freeze the picture after a fraction of a second while the sound continued, in full-screen live TV, HLS streams and recordings on some decoders. Each video frame now reaches the decoder in one piece.
- A film or episode cut off by a lost connection keeps its position instead of being marked as watched, also while casting.
- Retry limits are reset only after 8 seconds of steady playback, so a failing stream no longer reopens endlessly.
- A picture that freezes while sound continues is noticed again after an earlier recovery on desktop, and is detected on Apple devices.
- Live channels on Apple devices no longer inherit the speed of the last film.
- Saved audio and subtitle choices are applied to tracks that appear late.
- One damaged programme no longer discards a whole guide.
- A playlist reply with less than half the usual channels is held until a second refresh confirms it.
- Favourites follow Xtream and portal channels when the provider changes their IDs and the match is unambiguous.
- Playlists with more than 150,000 entries can be used by choosing groups. Without a choice, the first 150,000 channels are imported with a warning.
- Portal and Dispatcharr refreshes share one sign-in with playback and recordings.
- Long downloads that keep making progress no longer stop after 64 reconnects.
- A slow Plex server is no longer mistaken for an unreachable one, and paused casts from Plex and Jellyfin stay connected.
- Jellyfin start and stop reports are sent in order, and Jellyfin is told the picture size and bit depth the device can decode.
- Provider logins inside stream addresses are hidden in every log.

## [3.6.6] - 2026-12-23 (`versionCode 366`)

The local database moves to Room schema `v18`. Existing watch progress is kept, but 3.6.5 and earlier cannot open an upgraded database.

### Added

- Create and edit repeating recordings by channel, days and time on phones, tablets, TV, desktop and Apple devices, including times that run past midnight.
- Android explains when reminders may be late because exact alarms are not allowed, with a button to the permission screen.

### Changed

- Changing live channels in single view on Android can keep the video and audio decoders running when the next channel uses a compatible format.
- Recordings and offline downloads ask Android to keep Wi-Fi out of power save while they run. Android 14 and later may ignore this while the screen is off.
- Desktop packages no longer contain about 11 MB of unused library code.
- Android messages take their wording from the same translations as the app's screens. Spanish, French and Brazilian Portuguese use the correct plural for counts in the millions.
- Apple devices open an IPTV series at the season you are watching.

### Fixed

- Guide filler such as "No game right now", "Next game: …", "Past: …" or an "event feed" waiting for the next scheduled game is no longer recorded by team and keyword rules, listed under Events or announced by follow alerts.
- A college team's rule no longer records local news and talk shows that only name its state, such as "Good Morning Arkansas".
- The recording notification no longer says "Dialbird is being recorded" in Spanish, French, Arabic, Hindi and Chinese.
- Public streams and subtitles played with the mpv engine on Android go through Dialbird's guarded connection, so a redirect or DNS change cannot send a request to a device on your home network. Sources on your own network still play directly.
- While parental controls are locked, Continue Watching and Android TV Watch Next hide catch-up programmes above the maximum rating. They return at the same position after unlocking.
- Channels you add to Android TV Watch Next yourself stay there.
- Resetting LAN DVR pairing on desktop also repairs a damaged companion certificate store or key file.
- A Linux recording timer that cannot start is disabled instead of leaving a broken link behind.
- Closing the last video on Linux no longer unloads the graphics driver, which could crash the app.

## [3.6.5] - 2026-12-22 (`versionCode 365`)

The local database moves to Room schema `v17`. Existing recordings are kept, but 3.6.4 and earlier cannot open an upgraded database.

### Added

- Filter a playlist's channels by include and exclude terms in the source editor. The filter is part of backups and TV cloning.
- Set a udpxy relay address for LAN multicast playlists.
- Find Jellyfin servers on the local network, open a title's chapters and see preview images while seeking.
- Choose between versions of a Plex title. Downloads stay with the version you picked.
- Reset LAN DVR pairing on desktop to disconnect every paired device.
- See what uses storage and clear temporary files.
- On Apple devices, playback resumes after a lost connection, reminders can be viewed and cancelled, and each channel can use its own decoder.

### Changed

- App recordings keep the guide's rating, so the maximum rating also applies to live TV, catch-up and recordings when the guide supplies one.
- Desktop packages contain only the native libraries for their own operating system and processor.
- Unchanged playlists and guides no longer rebuild the catalog.

### Removed

- The TV picture-in-picture setting, which had no effect. Phones and tablets keep picture-in-picture.

### Fixed

- Renaming or regrouping an M3U channel keeps its favorites, custom name and bookings.
- A maximum rating now applies in Multi-View and when playback switches to a backup channel.
- Team recordings no longer book the same game twice, and recurring recordings work without a search term.
- Desktop recordings create a missing recordings folder. Windows keeps wake tasks for bookings more than 48 hours away.
- Video no longer shows black on Linux when frames are drawn through an offscreen graphics context.
- Watch progress stays with the Plex or Jellyfin account it came from.
- A recurring rule or channel filter that cannot be used is reported when restoring a backup.

## [3.6.4] - 2026-12-21 (`versionCode 364`)

### Fixed

- Android DVR starts a booking that became due during a slow save while the app is open. At the end of a recording, the running service also checks for a back-to-back booking in case its alarm arrives late.
- A profile refresh can no longer undo a newer watchlist edit on screen.
- Apple playback waits for a valid position before skipping an intro and respects the timeline of multipart titles. The DVR companion preserves local recordings when a remote deletion is denied.
- Guide-only sync initializes new playlists without reloading existing catalogs. Retry Guide now refreshes only the selected source.
- DVR keeps separate start and end alarms, preserves recurring bookings across midnight and follows the booked station when a provider reuses its channel ID.
- Saved IPTV titles recover their source details after restart. Plex download qualities stay separate, and Jellyfin search continues across more than eight libraries.
- Synced watchlists preserve removals across devices. Guide events respect the current profile and channel mapping.
- Desktop recording playback detects growing HTTP files and bounds retries. Linux keeps the native playback library loaded through shutdown.
- Smart filtering retains saved channel settings when a group is hidden. Refreshes protect favorites, recent channels and custom titles when a provider returns less than half its usual lineup.
- Group selection handles accented labels and sports groups consistently. Custom cleanup words preserve station and programme names.
- An explicit Xtream category rejection can fall back to a locally filtered listing. A failed or inconsistent radio-only retry keeps the previous lineup.
- Manual Multi-View selections take precedence over pending Sports Auto Fill work. A rejected swap no longer leaves a tile idle.
- Offline removal targets the correct copy and can be retried when storage is busy. Deleting a profile preserves other profiles’ watchlists and follow rules.
- DVR recovery retains interrupted recordings on unavailable storage. HLS recording preserves repeated path separators, and Apple playback follows resumed recording parts.
- The Apple guide restores the selected replay after loading its schedule. Loopback startup handles late callbacks after cancellation and timeout.

### Changed

- Offline transfers restart when the server cannot confirm that a partial download belongs to the same file. Partial responses must identify the full file size. A server that only returns partial ranges must supply a strong ETag for the app to join them.

## [3.6.3] - 2026-12-21 (`versionCode 363`)

### Added

- Choose the live TV groups you want before importing a playlist. Edit the selection later or switch back to Import All.

### Changed

- Clean Up Channel Titles is on by default unless you saved a different preference. It removes common provider and quality tags such as VIP, 4K and 60 FPS from display names. Original playlist titles, custom names, channel IDs and guide links are preserved.
- The cleaner also recognizes superscript quality tags, provider tiers and routing labels. It keeps time shifts and station names such as GB News, Mirror Now and ESPN Premium intact.
- Smart filtering now applies within selected groups. If it would hide an entire selected group, Dialbird shows that group's original lineup.
- Larger Xtream group selections use a single stream listing with local filtering. Rate limits stop the request sequence.

### Fixed

- You can clear a saved group selection with Import all even when the provider returns no groups or fails to load. TV focus returns to the editor after cancelling or correcting a validation error.
- Complete automatic refreshes can clean up orphaned favorites, recents and channel settings. Filtered, incomplete and suspicious refreshes retain those records.
- A catalog refresh can no longer overwrite a newer playback bookmark or bring back a bookmark you just cleared.
- Resuming an offline download as soon as it shows Paused now waits for the previous transfer to finish stopping.
- Returning to a replay in the TV Guide restores focus to the selected program even when the filtered rows are still loading.
- Closing LAN pairing no longer crashes if the last connected client disconnects at the same time.
- Android multiview waits longer between unsuccessful attempts to restore full frame rate.
- Apple playback respects a pause during proxy setup and counts live stalls reported by AVPlayer.
- Android handles stalled UHD streams and suspends secondary audio tracks in four-tile mode. Desktop updates improve live playback pacing and multiview controls.

## [3.6.2] - 2026-12-19 (`versionCode 362`)

Comprehensive UI/UX, WCAG contrast, accessibility, playback, navigation, and cross-platform parity remediation resolving all **51 findings** (`9 P0`, `23 P1`, `17 P2`, `2 P3`) from the `v3.6.1` Cinema Glass UI/UX audit across Android, Android TV, Windows Desktop (MSIX `3.6.2.0`), Linux/macOS Desktop (`3.6.2`), DVR Agent, and Apple (`3.6.2` / `362`).

### Fixed — Critical (`P0`)
- **Live TV Guide Catch-Up Routing (`G01`):** Spotlight `Play catch-up` now calls `openCatchupProgram(channel, program)` with unified eligibility and parental replay-lock enforcement matching the detail dialog and search.
- **Light Mode Inline Preview Scrim (`G02`):** Removed the full-guide dark `#B80A1016` wash during inline preview so Light mode metadata keeps full contrast on `#E2E8EE`.
- **Light Mode Numeric Channel Entry (`G12`):** Bound dark overlay foreground tokens on the numeric tuning overlay (eliminating `1.04:1` ink-on-backing contrast) and added overflow clamping.
- **Plex PIN Sign-In Contrast (`L01`):** Themed `PlexQuickSignInCard` with accessible ink, added a dedicated white QR plate, and stacked QR above the code on narrow widths.
- **DVR Buffering & Play Intent (`D01`):** Exposed `playWhenReady` separately from `isPlaying` across Compose, Android, and Windows saved-recording adapters; `Space`/Play-Pause toggles intent properly and the spinner triggers after 250ms when `playWhenReady && isBuffering && !hasError`.
- **Apple Dark Video Overlays (`A01`):** Added `DialbirdTheme.darkOverlayTheme` / `darkOverlay(isTv:)` scoped to player overlays, HTTP error cards, active audio badges, Multi-View controls, and dark toast actions; gated engine/route badges behind Stats for Nerds.
- **Destructive Action & Onboarding Contrast (`C01`, `C02`):** Focused destructive pills use primary ink with a red border (`Keep` retains default focus); onboarding validation errors use primary ink inside a red outline with `LiveRegionMode.Assertive` and auto-scroll.
- **VOD Watchlist Accessibility Action (`L02`):** Removed the generic `Channel Options` fallback from `DialbirdDoubleRingCard` and passed explicit localized `Add to Watchlist` / `Remove from Watchlist` labels and saved state.

### Fixed — Guide, Home, Library, Player, Multi-View & Parity (`P1`–`P3`)
- **Guide & Search (`G03`–`G11`, `S01`–`S03`, `N01`, `F01`):** Fixed `Start Over` (`startOver = true`, secondary button), explicit schedule gap states (`GuideGapState`), grouped short 5-minute timeline entries with accessible 48dp targets, exact `channelId` + `programStartSec` focus restoration, channel-column entry before backward paging & visible-row CH± paging, dedicated 10dp playhead track clear of time labels + clock-mapped clipped progress, real first-frame preview state without dead-channel retry loops, whole-row TV fitting + single status line + non-duplicating `CompactGuideFocusedSummaryBar`, unified future recording action lists, explicit Search loading/error/Retry states, single filtered `Programs` result set, scrollable zero-channel sync errors, and 250ms desktop pointer hover dwell preview.
- **Home, Header, Navigation & Settings (`H01`–`H06`, `C03`–`C06`, `F02`, `F03`, `C07`):** Routed Home recording cards by ID with in-app `openRecording`, unified dark-track + overlay-teal LTR progress bars across Home and VOD, replaced the silent binary header toggle with `HeaderAppearanceDialog` (Light / Dark / Auto with System or Scheduled), kept the `Theme Mode` header shortcut visible on standard 1080p TV (`960dp`) when tabs fit, replaced `BringIntoViewRequester` in `ReimaginedHeader` with measured LTR/RTL-aware `scrollTo(...)` to eliminate Compose `uncancelled requests present` crashes, enforced configured timezone & non-equal times for Scheduled appearance across Compose & SwiftUI, replaced 8 schedule stop chips with 2 tvOS-safe `-30m`/`+30m` time rows, removed leftover `"Clubhouse Light"` copy across all 7 Android & 18 Apple locales, removed serif overrides, added shared `LocalShimmerProgress` + desktop reduced-motion probe, named focus/radius/motion tokens, and shared dark overlay color roles.
- **Library, Sports, DVR, Player & Multi-View (`L03`–`L06`, `T01`, `D02`, `D03`, `P01`, `M01`, `M02`):** Added `selectableGroup()` + `Role.Tab` + check markers on destination pills, removed duplicate Downloads pill, cleaned disconnected Plex copy, moved playback engine modes under `Playback Options` with bookmark saved-state icon, unified Sports multi-feed actions & explicit reminders, moved permanent deletion into secondary menu with irreversible copy, bound dark palette once on `SavedRecordingPlayer`, simplified `PlayerRecoveryCard` (single cause-based primary + fallback + `Back` + scrollable `Options`), fixed Multi-View toolbar focus timeout (`Stop` button included), and removed duplicate empty-state `Presets`.
- **Apple Native Parity (`A02`–`A06`):** Eliminated the 76pt `LiveGuideView` header-to-row drift via shared `GuideTimelineGeometry` (0.0pt drift), added programme-level focus & shared eligibility (moving `-1h` catch-up into channel options), capped compact iPhone tabs at 4 + More, bound `tvChromeFocus` across all tvOS player controls with Reduce Motion support & separating ring stroke, and hid duplicate expanded-rail Home status.
- **Screenshots & Tests:** Refreshed all 6 `1920×1080` Demo Mode screenshots plus new `docs/screenshots/tv-guide-light.png`; added `HomeNavSettingsRemediationTest`, `GuideRemediationPolicyTest`, and `AppleAuditRemediationTests`. *(Hardware-only verification items — physical OLED near-black smear, bright-room glare, HDR overlay compositing, and entry-level Fire TV 60 FPS traces — remain tracked for on-device testing.)*

---

## [3.6.1] - 2026-12-19 (`versionCode 361`)

Cinema Glass UI overhaul, Arctic Teal brand refresh, Live TV guide polish, legacy theme cleanup, and Apple iOS/tvOS CI & stability fixes across Android, Android TV, Windows Desktop (MSIX `3.6.1.0`), Linux/macOS Desktop (`3.6.1`), DVR Agent, and Apple (`3.6.1` / `361`).

### UI & Design System (Cinema Glass)
- **Unified Cinema Glass Design Language (`CinemaTokens.kt`, `DialbirdPaletteTokens.kt`, `Theme.swift`):** Consolidated all legacy appearance palettes (`ClubhouseLight`, `BroadcastOledDark`, `HybridTvOled`, `HybridTvDaylight`, `CharcoalDark`, `HybridTvCharcoal`, and `LocalReimagined`/`ReimaginedTheme.kt`) into two canonical appearances — **Cinema OLED Dark** (`#000000` canvas) and **Cinema OLED Light** (`#E2E8EE` cool mist canvas) — with Arctic Teal accents (`#52D1E8` dark / `#0B6285` light), `IBM Plex Sans` typography, dark playback overlays in both modes, and simplified Light/Dark + Auto (System/Scheduled) appearance settings. Preserves backward-compatible migration for legacy `DARK_CHARCOAL` saved preferences.
- **Arctic Teal PlayBird Brand Assets:** Regenerated all 20 icon and artwork assets across Android (XML/WebP), Desktop (PNG/ICO), Windows MSIX, and Apple (`AppIcon-1024.png`, `DialbirdMark.png`, and `TVAppIcon.brandassets` / Top Shelf layers).
- **Live TV Guide Polish (`GuideTimelineGrid.kt`, `GuideSpotlightBanner.kt`, `TvGuideScreen.kt`):** Suppressed redundant generic `"HD"` badges (keeping `verifiedBadge`, `4K`, `4K60`, `FHD`, `FHD60`, `HD60`, and `SD`), quieted the filter bar, fixed the truncated `"9:30 PM"` header slot, tightened TV row spacing/wrapping so 5 rows fit cleanly with row 6 peeking, and updated 6 `1920×1080` screenshots in `docs/screenshots/`.
- **Cleanup:** Replaced remaining legacy forest-green-black color literals with Cinema Glass slate-black tokens and removed obsolete appearance keys across all 7 Android locales and unused keys from `Localizable.xcstrings`.

### Fixed (Apple iOS & tvOS)
- **Playback Finalizer Crash (`ApplePlaybackEngine.swift`, `AppleAvPlayerBackend.swift`):** Fixed a `SIGSEGV` at `0x8` when Kotlin/Native's `RunLoopFinalizerProcessor` invoked `ApplePlayerSlotHandle.deinit` after clearing the associated-object backref by mirroring `slotId` into a pure-Swift `cachedSlotId` and skipping `removeSlotState(...)` inside `ApplePlaybackEngine.deinit`.
- **Security & Proxy Hardening (`AppleLocalTransportProxy.swift`, `AppleNetworkSecurity.swift`):** Checked `unicodeScalars` for CR/LF/NUL to close a Swift grapheme-cluster CRLF bypass, rejected control characters in LAN hosts before trimming whitespace, and raised loopback proxy bind wait timeout from `1s` to `5s`.
- **Build & tvOS Compatibility (`SettingsView.swift`, `RecordingsView.swift`, `AppModel.swift`, `project.yml`, `apple-ci.yml`):** Marked `settingsCard` content closure `@escaping`, read tvOS `afrSwitchDelayMs` via `engine.afrSwitchDelayMsProvider` instead of `PlayerEngineConfig`, replaced unavailable tvOS `Stepper` controls with `-`/`+` buttons in `EditAutoDvrRuleSheet`, enabled ad-hoc simulator signing with `GENERATE_INFOPLIST_FILE: YES` on test targets, and updated 3 stale XCTest assertions.

---

## [3.6.0] - 2026-12-18 (`versionCode 360`)

Feature, schema, performance, reliability, and roadmap rollout across Android, Android TV, Windows Desktop (MSIX `3.6.0.0`), Linux/macOS Desktop (`3.6.0`), DVR Agent, and Apple (`3.6.0` / `360`).

### Schema & Backup (`Room v16`, `ConfigBackupCodec v9`)
- **Room `v15` → `v16` (`DialbirdDatabase`, `Entities`, `Daos`, `XmltvStreamParser`, `PureXmltvPullParser`, `AutoDvrRuleEvaluator`):** Exported schema `16.json` with `MIGRATION_15_16`; parses and stores XMLTV `<rating>` (with whitelisted `rating.system`), `<previously-shown>`, `<premiere>`, and `<date>`; adds 3-slot backup channel IDs (`backupChannelIdsJson` / `effectiveBackupChannelIds()`), artwork paths, and Auto-DVR `newOnly` rerun deduplication plus `RECURRING` scheduling (`expandRecurringOccurrencesUtc`); drops redundant `P136` index and adds streamed `searchWinningProgramsLikeStreamed`.
- **Portable Backup `v8` → `v9` (`ConfigBackupCodec`, `BackupRestoreService`, `UserSyncRepository`):** Exports `v9` only when `v9` fields are used (keeping `v7`/`v8` backwards compatibility) covering 3-slot backup IDs, Auto-DVR `newOnly`/recurring fields, `FavoriteChannelFolder`, `VodCollection`, and redacted `BackupNetworkRelaySettings` (`proxyUrl` flagged in secret scans). Reuses derived PBKDF2-HMAC-SHA256 keys across `SMB_NAS` and `WEBDAV` sync (`P177`) with fresh random 12-byte GCM IVs, legacy iteration upgrades, and explicit key-byte zeroing.

### Added & Wired (`Batch 1A/1B`, `Tier 1 & 2`)
- **Transport, EPG, Auto-DVR & Playback Controls (`Batch 1B`):** Added frozen EPG horizon handling, `HeadUnsupportedCache`, `StreamFormatHintCache`, Xtream timeshift discovery (`CatchupTemplateEngine`), Auto-DVR rule editing UI (`AutoDvrRulesCard`, `AutoDvrDelegate`), Picture Adjustments including hue across Android libmpv / Desktop libmpv / Compose UI, localized strings across all 7 locales, and `M222`/`L308`/`L345`/`L357`/`M236` enhancements.
- **3-Slot Backup Recovery, Track Names, Fullscreen & Reduce Motion (`Tier 1 & 2`):** Wired 3-slot backup failover in `SinglePlaybackRecoveryDelegate`, localized ISO 639-2/B track language names in `MpvTrackController`, Desktop `--fullscreen` launch flag (`DesktopMain`, `DesktopMainWindow`), and Apple `dialbirdMotionAnimation` Reduce Motion helper (`Theme.swift`).
- **Tier 1 & 2 Engines Wired Across Hosts (`core-data`, `core-vm`, `shared-ui`, `app`, `app-desktop`, `dvr-agent`):**
  - `MpegTsRingFanOut`: passive `0x47`-aligned live TS tap in `LiveCapture` + `WindowsDvrExecutor` fan-out registry + authenticated `GET /api/dvr/recordings/{id}/live` companion share route (max 4 live subscribers).
  - `RecordingDiskSpacePolicy`: proactive low-disk warning & graceful `PARTIAL` stop in `LiveCapture`, Android `RecordingService` (parental-safe notification), and Desktop `WindowsDvrExecutor`.
  - `LiveHandoffStore`: profile/parental-gated 24 h Live Handoff bookmark saved on close/background/tray hide in `SinglePlaybackCoordinator`/`HostLifecycleCoordinator`, purged on profile delete, with `loadFreshLiveHandoff()`/`resumeLiveHandoff()`/`dismissLiveHandoff()`.
  - `ParentalGate.allowsEpgProgramRating`: enforced in `AutoDvrRuleEvaluator` (+ Android/Desktop callers), `SinglePlaybackCoordinator` (live open, catch-up, Start Over), and `EpgGuideCoordinator` (guide summaries, FTS/LIKE search, Live Now hits).
  - `BackupSuggestionEngine`: Jaccard backup suggestions merged into `BackupChannelOptions`/`ChannelContextMenuDialog` (excluding Dispatcharr & restricted channels) + `DialbirdStore.suggestBackupChannels()`.
  - `UdpxyRewritePolicy` & `SourceFilterDsl`: zero-migration prefs (`network_udpxy_base_url`, `source_filter_dsl_json`) wired into `SourcePlaylistIngest`, `SyncRepository`, `SourceSyncController` (with delete cleanup), and `DialbirdStore` (LAN-fenced `udpxy` only when `allowLanM3u == true`).
  - `CommunityPlaylistAdapter`: bounded (8 MiB) peek-and-fallback for `TXT #genre#` & JSON channel-array playlists inside `M3uStreamParser.parseStreamingWithCommunityFallbackAsync` (sanitized, pipe-header split, `strictHttpsCredentials`-checked).
  - `DummyEpgGenerator`: opt-in in-memory fallback (`enable_dummy_epg_fallback`) in `EpgGuideCoordinator.queryChannelPrograms` (zero DB/FTS/GuideHealth pollution).
  - `StorageMaintenancePolicy`: `DialbirdDatabase.measureSqlitePageStats` & guarded `runSafeVacuum`, Android/Desktop `StorePlatformHost.measureStorageDirSizes()`/`clearArtworkCache()`, and `DialbirdStore.measureStorageBreakdown()`/`quickCleanCaches()`/`runSafeVacuum()`.
  - `FuzzyEpgRemapper`: fixed JDK-only `putIfAbsent` for Apple KMP compatibility and wired `EpgGuideCoordinator.previewFuzzyEpgRemap()`/`DialbirdStore.previewFuzzyEpgRemap()`.
- **Partial Deferred Items Landed:**
  - `A3` lazy `normTitle` index (`CatalogProjectionCoordinator.rawChannelsByNormTitle`) avoids eagerly normalizing 50k+ channel titles on every catalog reload.
  - `D-26` Desktop ClearKey playback supports inline `kid:key` pairs only. Channels that need a ClearKey license server show the unsupported-DRM error. *(Widevine CDM remains unsupported on LGPL `libmpv`.)*

### Performance, Reliability & Cross-Platform Hardening (`Batch 1A`, `2A`, `2B`)
- **Batch 1A (`P99`/`P81`/`P154`/`P179`/`P108`/`P157`/`P117`/`P198`/`M77`/`P147`/`L347`/`P164`/`P138`):** Tightened artwork loading, Xtream client parsing, recording/recovery paths, Windows parental store sealing, `ci_guards.py` checks, and doc synchronization.
- **Batch 2A & 2B (Zero-Migration Perf & Reliability):** Landed cross-module performance and reliability improvements across `core-model`, `core-data`, `core-vm`, `shared-ui`, `app`, `app-desktop`, `dvr-agent`, and `apple` — including `P21`–`P199` / `M205` items, `LanPlaylistEditorHandler` / `lan_editor.html` updates, `LibMpvPlaybackEngine` slot flow view eviction on `releaseSlot`/`releaseAll` (fixing 2×2 Quad Multi-View reuse), `AppleStringsBridge` / `AppleLocalTransportProxy` / `LanDvrCompanionClient` hardening, and Swift compile fixes in `LiveGuideView.swift`.

---

## [3.5.9] - 2026-12-18 (`versionCode 359`)

Startup cold-load and channel-zapping performance overhaul across Android, Android TV, Windows Desktop (MSIX `3.5.9.0`), Linux/macOS Desktop (`3.5.9`), DVR Agent, and Apple (`3.5.9` / `359`).

### Performance & Startup (`A1`, `A2`, `A4`, `A5`, `A6`)
- **Parallel Fail-Closed Early Cache Hydration (`StartupCatalogCache`, `StoreBootstrapCoordinator`, `ProfileController`, `DialbirdAppleContainer`):** Required `version` field enables single-pass `Json.decodeFromStream` decoding on JVM/Android without header pre-parsing; parallel early startup cache load runs strictly fail-closed (requiring `!requiresPin`, `PREF_ACTIVE_PROFILE_RESTRICTED == false`, matching profile ID, and empty grouping; existing installs persist the flag on first launch). Removed redundant second `userProfileDao().getAll()` startup check, skipped unchanged `prefs.edit(commit = true)` commits (also handling closed-DB `JobCancellationException` fail-closed), throttled `playbackProgressDao().pruneOlderThan` to once per 24 h, checked Apple cache file size via `NSFileManager` before reading, and gated the legacy `saved_state_*` `NSUserDefaults` sweep behind a one-time migration flag.
- **Pooled SQLite Pragmas & Read Caching (`DialbirdDatabase`, `DeviceProfile`):** Moved `synchronous = NORMAL`, `temp_store = MEMORY`, `cache_size`, 64-bit `mmap_size`, and `busy_timeout = 10000` into `SQLiteDriver.open()` on JVM (`-64_000` / 256 MiB) and Apple (`-32_000` / 64 MiB), and raised Android `DeviceProfile` cache sizes (`LOW -4_000`, `STANDARD -16_000`, `HIGH -32_000`) with 64-bit `mmap_size` (`64`/`128 MiB`, disabled on 32-bit/LOW).
- **Prioritized Guide Hydration & Deferred Background Work (`EpgGuideCoordinator`, `SourceSyncController`, `WatchNowHomeView`):** Prioritizes favorites, active/Multi-View, recents, and the first visible bucket over a 3 h fast pass before filling the 18 h horizon; pauses background guide chunks while zapping; defers the 14-day sports sweep (`6 s` grace) and launch sync (`5 s` grace, cancelled immediately if playback starts); hoists `epgByChannel` once per Apple Home render.
- **Lean App Launch & Expanded Baseline Profile (`AndroidCaBundleExporter`, `IptvPlayerPool`, `AndroidDualPlaybackEngine`, `DialbirdApplication`, `DesktopCompositionRoot`, `baseline-prof.txt`):** Skips `AndroidCAStore` after Conscrypt APEX succeeds with atomic `0600` `.fp` fingerprint caching; reuses `DeviceMediaCapabilities.getCodecInfos()`; lazily instantiates `AndroidMpvPlaybackEngine` via `LazyMpvPlaybackEngineProxy` (including lazy `Dispatchers.Main.immediate` resolution); defers stale backup cache sweeping (`10 s`); moves desktop pairing secret and native DVR agent lookup off pre-window EDT while keeping tray copy fail-closed; expands `baseline-prof.txt` to cover `store/**`, player/source factories, Room `*_Impl`, `okhttp3/**`, and `kotlinx/serialization/**`.

### Channel Zapping & Transport (`B1`–`B9`)
- **Immediate Idle Zap & O(1) Lookups (`SinglePlaybackCoordinator`):** Fires `zapChannel` immediately when idle (`350 ms` idle window; `130 ms` debounce only during rapid repeats) and replaces linear `allEnabledChannels.firstOrNull` scans in fallback, `recallLastChannel`, and stream variant switching with `rawEnabledChannelsById[id]` O(1) lookups.
- **Quota-Aware Handoff (`StreamCapacity`, `ViewerTransport`, `IptvPlayerPool`):** Added `StreamCapacity.totalUsage()` and quota-aware `awaitHandoff` / `awaitHandoffForQuota`, skipping per-account `250 ms` settle sleeps when `accountUsage < quota.limit` and unrelated cross-account drain waits below `ProviderQuota.DEVICE_LIMIT` while staying fail-closed for callers without lease snapshots.
- **HTTP Keep-Alive & Parallel DoH DNS (`IptvHttpClient`, `MpvStreamSecurity`, `OriginBoundPlaybackProxy`):** Drains bounded small redirect bodies (`<= 4 KiB` / `100 ms`) before closing so HTTP/1.1 keep-alive sockets stay warm; avoids falling through from `HEAD` timeouts/network errors to `GET Range: bytes=0-0`; raises OkHttp `ConnectionPool` TTL from `2 min` to `5 min`; executes DoH `A` + `AAAA` queries concurrently (IPv4-first) with `240 s` positive DNS TTL on JVM/Android and Apple.
- **Warm Engine Reuse & Apple Pinned Route Pooling (`AndroidMpvPlaybackEngine`, `MpvOptionsBuilder`, `AppleMpvBackend`, `ApplePlaybackEngine`, `AppleAvPlayerBackend`, `ApplePinnedHttpRoute`, `AppleLocalTransportProxy`, `AppleNetworkSecurity`):** Reuses warm `libmpv` handles via `loadfile <url> replace` when structural options match (with generation fencing, runtime property resets, and safe cold fallback), lowers Apple libmpv log level from `"info"` to `"warn"`, sets `demuxer-lavf-probesize = 1048576` and `demuxer-lavf-analyzeduration = 1.2` on Android libmpv, adds redacted `DialbirdZap` phase timing logs, reuses `AVPlayer` + `AVPictureInPictureController` via `replaceCurrentItem(with:)` with live low-latency buffering (`automaticallyWaitsToMinimizeStalling = false`, `preferredForwardBufferDuration = 1.5`), stops non-sensitive headers like `User-Agent` alone from forcing AVPlayer through the loopback proxy, and pools `(origin, approvedIpSet)` pinned routes + `URLSession`s with bounded LRU, `60 s` idle TTL, and `NWPathMonitor` invalidation.

---

## [3.5.8] - 2026-12-18 (`versionCode 358`)

Real-world multi-provider Xtream compatibility and GitHub-only release hygiene update across Android, Android TV, Windows Desktop (MSIX `3.5.8.0`), Linux/macOS Desktop (`3.5.8`), DVR Agent, and Apple (`3.5.8` / `358`).

### Fixed & Improved
- **Reseller Smart Paste & Multi-Mirror Import (`XtreamSetupParser`, `SourceEditorDialog`):** Added support for `Account:`, `User:`, `Login:`, asterisk-suffixed labels (`Username*:`, `Password*:`, `URL*:`), `Host/Url:`, `Private domain URL:` (with trailing parenthetical notes stripped safely), `Alternate private domain URL:`, `Alternate URL:`, numbered `LINK N:` mirrors, semicolon-delimited inline orders stopping cleanly at `Additional Information:`, and emoji-prefixed VPN-only vs. no-VPN mirror lists (automatically prioritizing non-VPN hosts ahead of VPN-only fallbacks). Populates both primary backup DNS and additional fallback mirrors on paste while keeping strict conflict, credential-bearing backup, unsafe-host, and mixed-scheme rejection intact.
- **Duplicate Scheme Normalization (`StreamUrlResolver`):** Collapses repeated identical HTTP/HTTPS scheme prefixes (e.g., `https://https://...` → `https://`) across manual input, Smart Paste, and mirror normalization without altering mixed schemes.
- **Xtream Transient Radio-Only Edge Retry (`XtreamClient`):** Buffers up to 500 initial `radio_streams`-only rows during `get_live_streams` (zero extra RAM on normal TV lineups) and retries once if a provider with `>= 20` live categories transiently returns only radio streams on a cold edge cache.
- **GitHub-Only Release Channel Hygiene:** Switched remaining Dialbird-owned Windows LGPL release-channel and verifier references from GitLab to GitHub Releases.

---

## [3.5.7] - 2026-12-18 (`versionCode 357`)

Full multi-phase security, stability, performance, parity, and compliance overhaul across Android, Android TV, Windows Desktop (MSIX `3.5.7.0`), Linux/macOS Desktop (`3.5.7`), DVR Agent, and Apple (`3.5.7` / `357`), remediating all 4 Critical blockers, all 12 deployment blockers, all 58 High findings, and Phases 2–3 Medium hardening & optimization workstreams across the codebase.

### Fixed — Critical Release Blockers
- **Android Release Launch Crash (R8 8.13.25 Pin):** Pinned R8 `8.13.25` to prevent miscompilation of large sync code that caused `v3.5.5`/`v3.5.6` release APKs to crash at launch; added CI emulator launch gate.
- **Apple Compile & Parental Data Isolation:** Resolved all Apple `v3.5.6` Swift/KMP compile errors, fixed Kotlin/Native `\p{L}`/`\p{N}` regex initialization crashes via `UnicodeTextUtils`, isolated parental PIN disable so turning off the PIN no longer wipes app settings, and added Apple CI Simulator-only XCFramework caching and builds.
- **Windows LGPL Compliance & Companion Sources:** Added complete companion LGPL source verification and notices coverage for the published Windows `libmpv-2.dll` dependency closure (`verify_windows_lgpl_release.py`, `restamp_windows_lgpl_sources.py`), hardened SignPath/GitLab CI workflows, and synced license manifests across platforms.

### Added & Optimized
- **Architecture Modularization:** Split `SyncRepository`, `SinglePlaybackCoordinator`, `IptvPlayerPool`, and `DialbirdStore` into focused collaborators to improve maintainability and shrink hot-path complexity.
- **Room `v15` Persistent Adult Flags & Performance:** Added Room `v15` persistent `isAdult` flag & cached adult rules, gzip user sync v8 with monotonic stamps, streaming `StartupCatalogCache`, compiled secret matchers, streaming `StalkerPortal` scans, per-source due sync planning with exponential failure backoff, scoped EPG FTS4 refreshes, 3-minute active Watch Next throttling with hash diffing, `SmbSessionPool` reuse, deterministic origin+user Jellyfin disk cache (`v4_`), `AssOverlayController` daemon executor, off-EDT desktop proxy setup, per-slot Multi-View cap/pacing, batched chase-play growth cushions, `vid=no` background audio-only, Linux SONAME library staging, bounded Apple Home/Top Shelf scans, ImageIO 640px artwork downsampling, and throttled Apple player UI polls.
- **Cross-Platform Parity & UX:** Unified live-now search refresh without collapsing focus, tvOS `@FocusState` OSD auto-hide reset, live seek & `Jump to Live` pills on Apple, iOS `ShareLink`/`.fileImporter` backup import/export, `stallDetected` recovery overlay, Desktop live mpv `CaptionStylePrefs` mapping with HDR dimming, native mpv OSD for volume in WID mode, macOS `QuitHandler` & `AppReopenedListener`, Android 30s channel diagnostics auto-open, and `Display`/`Load more` parental-filter auto-advance.

### Fixed & Hardened
- **Security & Transport:** Hardened TV-to-TV clone security, HTTP/header/DoH/download origin fencing, libmpv allowlist redirect pre-resolution and auth-header stripping on HLS/DASH manifests, PLS playlist rewriting and blocking of `[reference]`/`[InternetShortcut]`/`# mpv EDL`/headerless M3U playlists, per-session `PlaybackProxyCookieJar`, Basic `Authorization` synthesis from URL userinfo, `no_proxy` loopback protection, SMB encrypted-first retry with mandatory signing on seal-0 fallback, companion pairing self-revoke (`POST /api/dvr/unpair`) & secret rotation, IPTV VOD poster auth isolation, Apple `savedState*` in-memory storage with legacy `NSUserDefaults` purge, Win32 CryptoAPI `Disallowed` filtering, and Linux `secret-tool` mapping.
- **Parental Controls, Profiles & Sync:** Enforced rating ceilings and replay locks consistently across Live TV, VOD, Sports Hub Replays, catch-up, and recordings; added Kids-delete `ADMIN_ONLY` and incoming User Sync parental-relaxation confirmation guards; fixed backup/restore survival, manual groupings, saved searches, score alerts, and household profile isolation.
- **Playback, Multi-View & Cast:** Fixed Android Media3/libmpv routing, DV profile-aware fallback (P5 to libmpv on non-DV displays), cueless MKV seek-to-0, `KODIPROP` `manifest_type`, Multi-View 8s software escalation & channel-ID remapping, Cast multi-part Plex progression & restart reattachment, desktop `positionGen` gating on `MPV_EVENT_START_FILE`, `aid`/`vid` resets across zaps, internal reopen state preservation, persistent Windows HDR crash marker + `monitorDevicePath`, fullscreen-only AFR default, `transferKnown` HDR guard, and Apple `AVPlayerItem.tracks` KVO, `jumpToLiveEdge`, tvOS `preferredDisplayCriteria` preservation, and `StreamCapacity` external-player leases.
- **DVR Agent, Companion & Storage:** Scoped OS scheduled tasks/units/labels by root digest across Windows/Linux/macOS, added clean `STOPPED_BY_USER` shutdown handling, Windows `<LogonTrigger><UserId>`, MSIX expiry/horizon and `Videos\Dialbird` roots, schedule-hash skip on reconcile, tri-state NAS checks keeping unreachable rows `PARTIAL`, split-growing SMB/SAF part handling, orphaned `DELETING`/recording-dir cleanup, `Recording.DISMISSED` tombstone parity across all platforms, `computeAppendedParts` dedup, cross-source failover `sourceId` preservation, and direct SMB preference with part-0 probe fallback when Companion is paired.

---

## [3.5.6] - 2026-12-17 (`versionCode 356`)

Unified **"Live now"** Live TV Search with local Sports Hub corroboration, Room `v14` persistent `{catchup-id}` & horizon index migration, full remediation of all 34 engineering review findings (`H01`–`H14`, `M01`–`M17`, `L01`–`L03`), and all 10 cross-platform performance/architecture optimizations across Android, Android TV, Windows Desktop (MSIX `3.5.6.0`), Linux/macOS Desktop (`3.5.6`), and Apple (`3.5.6` / `356`).

### Added & Optimized
- **Unified "Live now" Live TV Search & Sports Hub Corroboration:** Added `searchLiveNowMatches` and `liveNowSearchResults` in `core-vm`, surfacing a top **"Live now"** band across Android TV (`GuideSearchDialog` with automatic reveal when Channels has 0 hits), Android Mobile, Desktop (`AllChannelsScreen`, `GuideSearchDialog`), and Apple (`LiveGuideView`) with one-click live tuning, separate HD/SD/alternate feed rows, local Sports Hub corroboration for generic EPG listings (e.g., `"NFL Football"`), and full parental/profile enforcement.
- **Room `v14` Persistent `{catchup-id}` & Guide/Sync Optimizations (`M02`, `M14`, `Opt #1`–`#10`):**
  - Added `catchupId` column (`MIGRATION_13_14`, schema `14.json`) across `epg_programs`, `epg_programs_staging`, and `StartupCatalogCache`, raised `CatchupTemplateEngine` bucket cap to 60k, added DB fallback, and refused blank required `{catchup-id}` URLs.
  - Added composite EPG horizon index `(sourceId, feedKey, startEpochSec, endEpochSec)` (`Opt #3`, 158× faster) and skipped FTS rebuilds on 0-row EPG commits (`Opt #1` / `M14`, 0.011 ms / 0 WAL).
  - Replaced 50k-row backup peer scans with indexed SQL (`Opt #2`), moved read-only Companion prep outside DB write transactions (`Opt #6`), wired reactive `RecordingDao.observePending()` (`Opt #9`), split Compose Guide base vs. replay projection (`Opt #7`), memoized O(1) `channelEntriesById` lookups (`Opt #10`), added O(1) `catalogRevision` list keys on Apple (`Opt #5`), off-main-queue proxy registration (`Opt #4`), and streaming 16 MiB artwork cap (`Opt #8`).

### Fixed & Hardened
- **Core Data & Sync (`M01`, `M03`, `M15`, `L03`):** Case-sensitive `GLOB` cleanup in `MIGRATION_12_13`, atomic profile deletion sync signaling inside mutex, exclusive `.dialbird-sync.lock` serialization for `SMB_NAS` `UserSyncRepository`, and ESPN throttle/expiry regression coverage.
- **Android DVR, Playback, Thermal & Cast (`H01`, `H03`, `H09`, `H10`, `M04`, `M05`, `M07`, `M08`):** Tri-state `SafSizeProbe` preventing false empty-recording deletion; DB commit verification before SMB index publish; restart-resumed local-part continuation; `partIndex`-anchored commercial skip markers; non-colliding `slotFallbackPrepGenOffset` and preserved playback speed across Media3→libmpv fallback; separate thermal vs. drop-burst decimation; lazy `CastContext` initialization on explicit user Cast tap; and strict HTTPS non-LAN `X-Plex-Token` query stripping.
- **Desktop DVR Agent, Companion, Proxy, AFR & Packaging (`H02`, `H04`–`H08`, `H14`, `M06`, `M12`, `M13`, `L01`):** Recoverable `PARTIAL (INTERRUPTED)` mid-window shutdown & late-start (>60s) classification; master `index.m3u8` validation; HTTP `409` rejection for unmatched Companion schedules without fallback; cross-source failover quota checks; decoupled DVR recovery with bounded-backoff Companion bind retry; opaque session-only external-player proxy URLs with fail-closed credential guard; bounded-backoff chase-play; multi-monitor Windows AFR tracking; default-required LGPL source materials in `build-msix.ps1` with `-LocalDev` opt-out; and 7-locale DVR toast strings.
- **Apple DVR, HLS, Multi-Part, Commercial Skip, Audio Boost & Locale (`H12`–`H14`, `M09`–`M11`, `M17`, `L02`):** Verified app-owned loopback bypass for Companion/SMB proxies; nested HLS `.m3u8` URI rewriting and `..` rejection in `CompanionLoopbackStreamProxy`; optional `failoverCount`/`partCount`/`adMarkersJson` decoding and deduplicated Companion/SMB parts; EOF auto-advance, `(partIndex, partPositionMs)` resume, and `AUTO_SKIP`/`PROMPT` commercial skip in `SavedRecordingPlayerSheet`; synchronized `playWhenReady` on `pause()`/`play()`; EPG-only inspector resolution; and locale-aware `DialbirdTimeFormatter` across all Apple views.

## [3.5.5] - 2026-12-17 (`versionCode 355`)

Full-codebase adversarial audit remediation (80 verified security, stability, lifecycle, and performance fixes), Room `v13` dedicated unindexed staging tables, and upgraded Windows code-signing / portable packaging pipeline across Android, Android TV, Windows Desktop (MSIX `3.5.5.0`), Linux/macOS Desktop (`3.5.5`), and Apple (`3.5.5` / `355`).

### Added & Optimized
- **Room `v13` Dedicated Unindexed Staging Tables (`F-06`):** Moved bulk channel and XMLTV EPG staging into dedicated `channels_staging` and `epg_programs_staging` tables (`MIGRATION_12_13`, schema `13.json`), eliminating double FTS4 tokenization, secondary B-tree churn across 7 live indexes, and transient search pollution during sync.
- **EPG, Catalog, UI & Native Performance Optimizations:** Replaced O(N×M) warm EPG commit correlated subquery with O(N+M) `StagedFeedBounds`; reused `StreamFieldCipher` on pre-304 M3U scans; cached `WindowsTlsKeyStore.listPairedClients()`, `ExternalProfilePolicy`, `DeviceMediaCapabilities`, thermal status, and display mode off hot paths; replaced per-file `toRealPath()` walks with `Files.walkFileTree`; eliminated EPG grid/preview/Home/Browse/Favorites/Parental recomposition & allocation storms; deadbanded/latched desktop `estimated-vf-fps` & HDR10+ `scene-max` storms; paused hidden Linux/macOS dark-mode polling; reused JNA/GL scratch buffers; and added bulk native `AppleByteBridge` (`NSData` ↔ `ByteArray` `memcpy`), decoded public artwork `NSCache`, and memoized `AppleStringsBridge` locale resolution on Apple.
- **Windows Signing & Portable Pipeline (`build-msix.ps1`):** Added direct support for USB HSM / Windows Cert Store (`-CertThumbprint`) and Microsoft Azure Artifact Signing (`-AzureSigningDlibPath` + `-AzureSigningMetadataPath`), RFC 3161 SHA-256 timestamping (`/tr` / `/td`), automatic `<Identity Publisher>` subject synchronization, pre-pack Authenticode signing of `DialbirdDesktop.exe` and `dialbird-dvr-agent.exe`, and unified `-OutputPortableZipPath` packaging.

### Fixed & Hardened
- **Android & TV (`APP-01..06`):** Fixed unconditional Android 10–11 crash in expedited `TvHomeSyncWorker` and `ReminderRescheduleWorker`; guarded Widevine and URL-based ClearKey DRM license HTTP POSTs with OkHttp `OriginZonePolicy` (SSRF/LAN/DNS-rebinding), HTTPS-downgrade rejection, and cross-origin auth-header stripping; eliminated `MediaPlaybackService` FGS start/stop race and split-screen leak; wired Android 15+ `VodDownloadService` timeout reset; guarded `IptvPlayerPool.onTracksChanged` during Media3→libmpv failover; and added `ACTION_AUDIO_BECOMING_NOISY` + `WakeLock`/`WifiLock` parity to `AndroidMpvPlaybackEngine`.
- **Core Data & ViewModels (`F-01..04`, `CVM-01..09`, `UI-04b`):** Filtered `Windows-DISALLOWED` root CAs from bundled JDK trust anchors; chunked EPG search `IN` clauses `<= 900`; fixed Bluetooth `"iamf"` passthrough bypass; fixed multi-part Plex shutdown double `titleTime()`, Multi-View Tile 0 live settings, `enqueuePlexDownload` `lateinit` race, `setIptvVodEnabled` module desync, `PlexPlaybackDelegate` unmapped stream IDs, and `SourceSyncController` double-`endSync()`; fenced `unlockKidsSettings`, Xtream short-EPG, followed programme evaluations, and `ReminderController` mutations against parental/profile changes.
- **Shared Compose UI (`UI-01..13`):** Fixed PiP `FocusRequester` crash, `EdgeSubtitleSyncBar` TV D-pad trap, stale session touch-seek `pointerInput`, `AllChannelsScreen` parental/DVR/follow gates, Jellyfin backdrop cache key, atomic `0600`/ACL-before-write desktop backup export, Windows `DiskCache` race & shutdown purge, `FLAG_KEEP_SCREEN_ON` reset on dialog updates, `SettingTarget.Captions` Plex gate, `RecordingsScreen` modal dismissal on lock, bounded `GuideWindowSliceCache`, and `SideEffect` desktop back handler.
- **Desktop & DVR Agent (`DSK-01..05`, `DVR-01..12`):** Fixed Windows native `wid` HDR black screen across `HWND` recreations, per-recording `dialbird-win32-hdr-worker` thread leak, macOS Keychain Deny bypass in `ProxyTrustStore`, leaked `decoderOverride`/`currentSpeed`, macOS `CFRunLoopStop` race, orphaned `ACTIVE` DVR rows on unhandled errors, lazy SMB NAS creation with 0-byte cleanup, macOS `launchd` self-bootout before plist deletion, `CompanionScheduleHandler` delete races, consolidated single-vault companion stream fallbacks (preventing OS Keychain/Secret Service entry leaks), Bearer pre-check, periodic mDNS interface refresh, past-window/overflow guards, descendant process cleanup, scoped `\Dialbird\` `schtasks` queries, and loopback/strict-HTTPS hardening.
- **Apple (`H1..H5`, `M1..M5`):** Guarded `DialbirdAsyncImage` against SSRF/LAN pivots, pinned byte-0 range probes onto active pinned hops & tracked in-flight route streams, detached `NotificationCenter`/KVO/render/PiP refs before main-queue teardown, added `AVPlayerItem.presentationSize` KVO, synchronized `@unchecked Sendable ApplePlaybackEngine` settings, hardened `TopShelfImageUrlValidator` with POSIX `inet_pton`, fixed Multi-View HDR & SDR reset, routed `>100%` Audio Boost to `libmpv` with live VOD-preserving handoff, deduplicated/deactivated `AVAudioSession`, and fixed `SmbLoopbackStreamProxy` cancel/short-read handling.

## [3.5.4] - 2026-12-12 (`versionCode 354`)

Cross-platform feature parity, Multi-View PiP, Dispatcharr DVR scheduling, Room `v12` schema, and Apple (`iOS`, `iPadOS`, `tvOS`) hardening release across Android, Android TV, Windows Desktop (MSIX `3.5.4.0`), Linux/macOS Desktop (`3.5.4`), and Apple (`3.5.4` / `354`).

### Added
- **Multi-View PiP, Layout Budgeting & Software Decoder Preference:** Added Picture-in-Picture layout mode across Android, Desktop, and Apple (`MultiViewView`), keeping primary picture and audio synchronized without implicit zoom on audio selection. Honored the explicit software video decoder preference across Multi-View tiles while preserving hardware decoding as default, assigned the primary quality budget to the larger picture after layout changes, and retained pending tile retries across compatible layout transitions.
- **3.5.x Cross-Platform Feature Parity (Room `v12` + Apple SwiftUI):** Brought Apple (`iOS`, `iPadOS`, `tvOS`) to full 3.5.4 feature parity with Android and Desktop, including Plex Watch History, Plex Collections, Plex Seek Previews / Trickplay with cached sprite sheets and Plex Intro/Credits Auto-Skip, Channel Grouping, Saved Guide Searches, Embedded Demo Mode, Provider Health UI, full Settings & Source Editor controls (AFR mode, Live Buffer/Timeshift, Audio Sync, Broadcast Loudness, Timezone, DVR padding, Offline storage cap, Theme schedule, and Dispatcharr/source export fields), and Dispatcharr DVR auto-refresh scheduling near scheduled start/end boundaries and on return from playback.
- **Dispatcharr Shared Policy & Recordings Auto-Refresh:** Unified Dispatcharr connection policy across Android, Desktop, and Apple so automatic sources defer availability checks to the server while explicit quotas and shared-account limits still apply; Recordings automatically polls Dispatcharr near scheduled boundaries for a bounded window while visible and refreshes on return from playback.

### Fixed & Hardened
- **Android & Desktop Playback Resilience:** Rechecked Android video output after surface recovery with a local stalled-tile rebind before erroring, prevented local renderer stalls from penalizing provider failover health, stopped counting successful/partial audio writes as blocked writes, and preserved lower frame-rate preference across focus changes when frames are dropping.
- **Apple Security, Transport & KMP Hardening:**
  - Enforced strict 32-byte key / 12-byte IV validation in `AppleCryptoBridge.seal`/`open` and parameter/empty-buffer validation in `pbkdf2HmacSha256`.
  - Added origin-scoped redirect validation (`OriginScopedRedirectDelegate`) to prevent HTTPS-to-HTTP credential downgrades and cross-origin `X-Plex-Token` leakage, made `CompanionPinnedSessionDelegate` reject HTTP redirects and enforce full 64-hex constant-time SHA-256 certificate pins, and hardened `AppleOriginBoundAuthProxy` / `AppleStreamSecurity` / `LanDvrCompanionClient` against IPv4-mapped IPv6, IPv6 `%zone`, decimal/hex IPv4, `file://`/`data:` schemes, case-insensitive/unquoted HLS `URI=` rewriter bypasses (plus orphaned `#EXTINF` removal and DASH `.mpd` rewriting), and multi-hop redirect zone pivots.
  - Fixed `AppleStringsBridge` runtime in-app language switching and plural resolution against compiled `Localizable.xcstrings`, eliminated stale `openGeneration` playback races and teardown Main-Thread deadlocks in `ApplePlaybackEngine`, fixed `setVideoDecoderOverride(nil)` honoring software defaults, preserved active iOS/iPadOS PiP on backgrounding, fixed tvOS AFR HDR10+/HDR mapping and `AVAudioSession` interruption/route observers, fixed tvOS focus visuals and Multi-View zoom dual-surface contention, fixed `AppleDvrBridge` Companion deletion error propagation and multi-part playback, and prevented mid-stream `502` injection in `SmbLoopbackStreamProxy`.
  - Hardened Apple KMP (`IptvHttpClient.apple.kt` fail-closed DoH and JSON credential checks, synchronized multi-member `AppleGzipSource`, `PureXzSource` bounds/reset fixes, `DialbirdDatabase.apple.kt` WAL `busy_timeout`, `SmbRecordingStorage.apple.kt` path validation, and `ApplePlaybackEngineSupport.kt` monotonic `prepGen` / `X-Plex-Platform`).
- **Build, CI & Version Sync:** Synchronized `3.5.4` / `354` across `android/gradle.properties`, `apple/project.yml`, `windows/packaging/AppxManifest.xml`, Swift fallbacks, and documentation; added `apple/scripts/verify_native_release.py static` to `.github/workflows/apple-ci.yml` with `xcrun` tool fallback; and cleaned stale Python `__pycache__` artifacts.

## [3.4.4] - 2026-12-12 (`versionCode 344`)

Maintenance release across Android, Android TV, Windows Desktop (MSIX `3.4.4.0`), Linux/macOS Desktop (`3.4.4`), and Apple (`iOS`, `iPadOS`, `tvOS`).

### Fixed
- **False-positive strict HTTPS sync warning:** M3U sync no longer displays the `"Playback requires HTTPS for N credentialed channel addresses"` error banner when **Settings → Require HTTPS for credentialed requests** is turned off (the default for HTTP IPTV compatibility). Channels synced from HTTP playlists with tokenized/referer entries play normally when strict HTTPS is disabled, and the warning now appears only when strict HTTPS is enabled.

## [3.4.3] - 2026-12-10 (`versionCode 343`)

Windows Desktop end-to-end audit remediation release across Android, Android TV, Windows Desktop (MSIX `3.4.3.0`), Linux/macOS Desktop (`3.4.3`), and Apple (`iOS`, `iPadOS`, `tvOS`).

### Fixed
- **Upside-down video on the desktop OpenGL path:** multi-view tiles, channel previews and any desktop playback that renders through the offscreen OpenGL readback (Windows MSIX, Linux EGL, macOS CGL) asked libmpv for a flipped frame (`MPV_RENDER_PARAM_FLIP_Y = 1`) and then read it back with `glReadPixels`, which returned the picture upside down. The readback path now renders unflipped (`LibMpvPlaybackEngine.FBO_READBACK_FLIP_Y = 0`). The software fallback and the native Windows video window were already upright and are unchanged. A libmpv-backed test checks both paths with a real frame.
- **Single version source (D-33):** `android/gradle.properties` (`dialbirdVersionName` / `dialbirdVersionCode`) now feeds Android `defaultConfig`, the desktop `packageVersion`, a generated `DialbirdBuildConstants` in `core-model` (desktop diagnostics and Send Feedback, the desktop UI bridge, the DVR agent `--version`/`--probe`, Plex `X-Plex-Version`, Jellyfin `Version=`, and the default `Dialbird/<version>` User-Agent) and `build-msix.ps1` (default MSIX version `<version>.0`). Builds no longer report a stale `3.4.1`, and `ci_guards.py static` now fails on version drift in `apple/project.yml`, `AppxManifest.xml`, Swift fallbacks, hard-coded Kotlin version constants, or a missing changelog entry.
- **Desktop logging and crash capture (D-59):** the desktop app and DVR agent now write size-rotating logs to `<dataDir>/Logs` (`desktop-0.log`, `dvr-agent-daemon-0.log`, newest first; 5 x 2 MiB; short-lived `--record` / `--recover` workers write their own `dvr-agent-worker-<mode>-0.log`, 3 x 1 MiB, so they never contend with the daemon's files), capture `System.err` diagnostics that the GUI-subsystem launchers previously discarded, and record uncaught exceptions with stack traces. Configured credentials (the DVR agent now registers the same vault secrets as the GUI), URL user-info, token and username/password query values, Xtream path credentials (including the root `/<user>/<pass>/<id>` form) and `Cookie` / `Set-Cookie` / `Authorization` header values are redacted before they are written. SLF4J (SMBJ and other libraries) is routed to `java.util.logging` through `slf4j-jdk14` on desktop only; Android keeps `slf4j-nop`.
- **Desktop bundled assets (D-01 packaging, D-09):** the desktop jar now carries `dialbird/default_sports_config.json` (cities/regions, leagues, teams, DMA directory) and `dialbird/lan_editor.html`, copied at build time from `android/app/src/main/assets` (single source of truth). `verifyDesktopBundledAssets` (Gradle `check` and packaging) and `build-msix.ps1` refuse to package a jar without them. A missing editor page now answers `/editor` with 404 and hides the "Open editor" link instead of serving a blank page.
- **Windows certificate store trust (D-10):** the desktop runtime now includes `jdk.crypto.mscapi`, and playlist/EPG sync, artwork, recordings and the playback proxy trust the JDK roots plus the Windows `ROOT` store (enterprise and antivirus TLS-inspection roots), so HTTPS sources no longer fail with PKIX errors where the browser works. The libmpv CA bundle includes the Windows roots, and trust-store or CA-export failures are logged instead of silently ignored.
- **Screen readers on Windows desktop (D-28):** the runtime now includes `jdk.accessibility` (Java Access Bridge) and enables it (`conf/accessibility.properties` in the MSIX runtime, JVM option for Gradle-built distributions), so NVDA, JAWS and Narrator can read the Compose UI without `jabswitch -enable`. The Gradle and MSIX jlink module lists are kept identical by a regression test.
- **Cities, leagues and teams on Desktop (D-01, D-31, D-49, D-50, D-51):** Windows/Linux/macOS desktop now loads the packaged sports/markets config (49 regions, 13 scoreboards, 166 teams, DMA directory) through `WindowsStorePlatformHost.createSportsConfigLoader`, so onboarding Markets/Leagues/Teams, Settings > Cities/markets, My Teams, the Sports hub, local-affiliate matching and local-channel classification match Android. Team metadata is reseeded on every app version (desktop and Apple now pass the version code as `seedVersion` instead of `1`). The unused eager `loadSportsConfigBundle` hook was removed (`createSportsConfigLoader` is the single platform seam), and new tests cover the desktop classpath bundle, team seeding and Android/Apple JSON parity.
- **Hidden local affiliates after restoring a backup (D-02):** market classification only treats selections that resolve to a known metro as "configured", so stale or unknown metro keys fall back to the default "US Local TV" grouping instead of hiding every affiliate in "Hidden US Affiliates". Config restore drops region/metro/league selections this install does not know (keeping them while no bundle is loaded).
- **Leagues disabled by an empty league list (D-32):** league Select all / Clear / toggles are ignored while no leagues are available, restoring a backup with an empty league list removes `enabled_leagues` (default: all leagues) instead of persisting `{}`, and on Desktop and Apple (whose earlier builds could lack the sports bundle) a one-time repair removes an existing empty `enabled_leagues` once leagues are available. Android and Android TV keep an empty league list as a deliberate Clear.
- **Silent sports config failures (D-48):** `SportsConfigLoader` never throws and reports a missing provider, a provider exception, a blank or undecodable payload, or an empty bundle once through `onDecodeFailure` (logged on Android, desktop and Apple). Onboarding Markets/Leagues/Teams show a localized "could not be loaded" state instead of blank grids, and "Auto-Record My Teams" explains that at least one team must be followed instead of doing nothing.
- **Desktop playlist/EPG refresh while running (D-04):** Desktop no longer refreshes only at launch. An in-process scheduler follows Settings > Background Auto-Refresh (toggle, interval and scope are now shown on desktop) and re-checks every 15 minutes, on window restore and after resume from sleep. A due refresh is deferred while something is playing or recording (instead of being skipped) and runs anyway after 2 hours of deferral.
- **Desktop guide reminders (D-11):** while the window is hidden to the tray or minimized, due reminders appear as a tray notification (click to open Dialbird and watch the channel) and never auto-tune a channel into the hidden window. A banner countdown that was running when the window was hidden is handed off to a notification.
- **Desktop no longer restores Android process-death state on every launch (D-12):** the last search text, group/bucket, section and the "last playing channel" deep link are kept in memory only, so a relaunch no longer re-applies a stale search filter or auto-plays the last channel when auto-resume is off. Values written by 3.4.2 and earlier are removed on first start.
- **Background Live Audio on desktop (D-16):** hiding the window to the tray now follows the Background Live Audio setting and the parental lock. Live audio continues only when the setting is on, a live channel is playing and its content is allowed while locked. Otherwise live playback stops (on-demand playback pauses) and resumes when the window is shown again. Parental controls and Kids settings are re-locked, so a restricted channel never keeps playing in the tray. Reminders, LAN onboarding and periodic sync keep running while hidden, and the setting's description on desktop now refers to the system tray.
- **Parental re-lock on desktop minimize and session lock (D-20):** minimizing the desktop window or locking the Windows session (Win+L, idle lock, user switch, dropped remote session) now re-locks an unlocked Parental Controls session and the Kids-settings unlock, as leaving the app does on Android. Playback that the locked rules still allow keeps playing; restricted channels, guide previews and Multi-View tiles stop. Hide-to-tray re-locks both as well. A new Settings > Parental Controls option, **Auto re-lock when idle** (Off, 5, 10 (default), 30 or 60 minutes), also re-locks after that long without keyboard or mouse input in any Dialbird window; video playback counts as activity.
- **Protected parental controls store on desktop (D-43):** `parental-prefs.json` is now encrypted with Windows DPAPI (current user, Dialbird-specific entropy), and a 3.4.2 plaintext store is migrated on first read. A PIN-protected store that is deleted, replaced with plaintext, edited or stripped of its PIN now fails closed (Parental Controls stay on and locked, adult content blocked) instead of silently turning Parental Controls off. In that state the Parental Controls PIN prompt explains why no PIN works and how to reset (delete `parental-prefs.json` and the `parental_store_sealed` entry in `prefs.json`) instead of reporting "Incorrect PIN" (all 7 locales); Linux/macOS keep plaintext with the same fail-closed marker. The PIN verifier can no longer be copied out for offline guessing on Windows.
- **Block adult content and Maximum rating (D-44):** Parental Controls > Restricted content now has a "Block adult content" toggle and a "Maximum rating" choice (No limit, G / TV-G, PG / TV-PG, PG-13 / TV-14, R / TV-MA) on Android, Android TV, desktop and Apple (all 7 app locales, all Apple locales). These limits, which the engine already enforced for Plex, Jellyfin, IPTV VOD, recordings and channels, are included in backups from PIN-protected devices and restored only when Parental Controls are off or unlocked.
- **PIN-protected profiles at cold start (D-17):** when the last active household profile has a PIN, Dialbird no longer re-activates it at launch (including after Android process death). A locked placeholder is shown with a profile picker that cannot be dismissed until a profile is chosen and its PIN entered. Startup auto-resume, deep links, reminder auto-tune and restored Multi-View tiles wait for that choice, so nothing plays behind the picker and no history is written for the placeholder. A restored Kids profile stays active, because leaving it is gated instead.
- **Profile PIN and Kids Mode changes need a PIN (D-18):** changing or clearing a protected profile's PIN and deleting a protected profile now need that profile's current PIN or the admin (Default profile or Parental Controls) PIN, and turning Kids Mode off for a profile needs the admin/parent PIN. Renaming and other non-sensitive edits stay free.
- **Leaving a Kids profile for a protected profile (D-19):** switching from a Kids profile to another PIN-protected profile now asks for two PINs: first the admin/parent PIN to leave Kids Mode, then the target profile's own PIN. The second step is skipped when the target is the Default profile or has no PIN. Each PIN is checked only against its own gate, and a correct first PIN no longer resets the lockout counter while the second is being guessed. The first PIN is checked on its own before the second is asked for, so a wrong target PIN keeps the second step and its error on screen (Back returns to the first step); PIN focus follows each step and failure for TV remotes, PIN prompts show the lockout countdown inline, and the locked start-up placeholder can no longer unlock Kids settings.
- **Last channel per profile (D-42):** the last watched channel (used by auto-resume and channel recall) is now stored per household profile, so one profile no longer resumes or overwrites another profile's last channel. The single last-channel value from 3.4.2 and earlier is moved to the profile that was active.
- **Localized desktop sync errors and extra-EPG caching (D-36):** desktop sync status and error messages now use the app language (all 7 locales), and the extra-EPG cache scope is persisted (`extra-epg-scope.json`), so extra XMLTV sources reuse their ETag after a restart instead of downloading again in full.
- **Time zone changes on desktop (D-37):** the desktop app re-reads the operating-system time zone on window focus/restore and after sleep. Guide times, the clock, program details and the Settings time-zone label follow a Windows/macOS/Linux time-zone change without a restart.
- **In-app language on desktop (D-07):** choosing a language in Settings now translates the whole desktop UI immediately (navigation, Settings, dialogs, player OSD), not only messages and the tray menu. The Compose resource environment of every desktop window follows the selected language, and the JVM default locale follows it too, so dates and numbers match. "System default" restores the operating-system language.
- **Desktop file dialogs and settings (D-39):** cancelling Settings > Backup > Save to file no longer reports "could not be written" (Android too), the desktop Save/Open file dialog titles are localized, and the Android-TV-only "Tunneled Video Playback" toggle is hidden on desktop.
- **Desktop feedback diagnostics (D-40):** Send Feedback diagnostics on desktop now include app-open and sync completed/failed events, and the OS line names the actual operating system and version (for example `Windows 11 10.0 (JVM 21)`) instead of only "Desktop JVM".
- **Desktop diagnostics redaction (D-41):** Copy Playback Details and diagnostic text on desktop now also strip every configured credential value (including URL- and percent-encoded variants), matching Android and Apple.
- **TV Guide local time grid (D-58):** guide time slots align to local :00/:30 in the active time zone (zones with a 45-minute offset, such as Nepal, no longer show :15/:45 headers), Yesterday/Tomorrow/-2 days jump by local calendar days (23 h / 25 h on DST change days), and a window paged to another time stays put as the clock advances instead of sliding forward.
- **Open in external player on desktop (D-13):** the player and channel-menu "Open in External Player" actions now open the original stream address (not Dialbird's local playback proxy) in mpv or VLC, found from a configured path (`desktop_external_player_path` pref, `-Ddialbird.externalPlayer` or `DIALBIRD_EXTERNAL_PLAYER`), `PATH`, the Windows registry `App Paths` or the usual install folders. The stream's User-Agent, Referer and headers are passed with the player's own options, only after the same credential notice Android shows and the same parental and destination checks. When no player is found, Dialbird says so and offers to copy the stream address instead of doing nothing.
- **Per-title audio and subtitle choices on desktop (D-14):** desktop now saves and restores the chosen VOD/series/catch-up audio and subtitle tracks (the Android store moved to shared code; no URLs or credentials are stored).
- **AFR "Seamless Only" on Windows (D-15):** the default AFR mode now works on Windows instead of never switching (it depended on a hidden setting nothing could turn on). It changes only the refresh rate at the current resolution, bit depth and scan type, and only when the current rate would judder; "Always Match" always switches to the closest rate. The desktop Settings description explains this.
- **Verified stream badges on desktop (D-34):** the resolution, frame rate and HDR that libmpv actually decodes are recorded per channel, so "1080p60 verified" badges and quality-based duplicate-feed ranking work on desktop as on Android.
- **Fast startup channel cache on desktop (D-35):** desktop now saves and loads the secret-free startup catalog snapshot, so large channel lists and guide rows appear immediately on cold start. Settings shows the toggle and Clear button on desktop, and the cache is still bypassed and deleted while Parental Controls or a restricted profile are active.
- **Media keys and the Windows media flyout (D-38):** hardware Play/Pause, Stop, Next and Previous keys now work while another app has focus or Dialbird is in the tray (claimed only while a player is open), and Windows' media flyout and lock screen show the current channel and program with working Play, Pause, Stop and channel up/down buttons.
- **Anamorphic channels in desktop previews and Multi-View (D-29):** the offscreen libmpv render target is now sized from the display aspect (`dwidth`/`dheight`, or the storage size stretched to `video-params/aspect`) instead of the storage size, so 720x576 16:9 DVB SD and 1440x1080 HDV fill the channel-list preview, the default (non-native) player and Multi-View tiles at their real shape instead of a 5:4 box with bars inside it; Fit/Fill/16:9/4:3 are applied once.
- **Desktop playback proxy under load (D-53):** the libmpv origin-bound proxy now hands every connection straight to a worker (up to 64) instead of queueing behind 16 busy ones, and closing or switching a stream cancels its in-flight upstream requests, so stalled progressive channels no longer hold workers for up to 30 s and delay new opens, previews and HLS segments. When every worker is busy, the extra connection gets `503 Service Unavailable` with `Retry-After: 1` instead of a silent reset.
- **Proxy errors no longer reported as provider errors (D-54):** failures the desktop proxy makes itself are no longer shown as "provider refused (403)" or "server error". A connection/DNS failure is treated as a network error (normal retry/failover), an origin/zone policy block stops with a new localized "blocked because it tried to reach a private-network or unsafe address" message (all 7 locales and Apple), and an HTTPS-to-HTTP credential downgrade keeps the "ask for an HTTPS stream URL" message. A provider `Retry-After` (sanitised) is now passed to libmpv and to the failover circuit breaker.
- **HLS from extension-less URLs on desktop (D-56):** the proxy recognises HLS playlists by their `#EXTM3U` content (BOM and leading whitespace allowed) even when served as `text/plain`/`application/octet-stream` from URLs like `/play/<id>` or `stream.php?id=`, rewrites their segments through the proxy (keeping Referer/headers and origin checks) and serves every rewritten playlist as exactly `application/vnd.apple.mpegurl` (non-standard upstream types such as `application/mpegurl` are normalized), so FFmpeg's HLS probe accepts it. When an unsafe or blocked entry is removed, its `#EXTINF`, `#EXT-X-BYTERANGE` or `#EXT-X-STREAM-INF` tag is removed with it, and a leading BOM is no longer taken for a segment address.
- **Multicast and credentialed RTSP/RTMP on desktop (D-08):** desktop now plays `udp://` and `rtp://` multicast groups (including VLC-style `udp://@239.x.x.x:port`) and `rtsp://`/`rtmp://` URLs that carry credentials, with the same host and DNS-zone checks Android uses, instead of rejecting them before libmpv opens. Routed multicast groups (including ISP IPTV groups in `239.0`-`239.251`) are allowed. Local-network groups (`224.0.0.x`, `239.252`-`239.255` such as SSDP, and IPv6 link- to site-local scopes such as mDNS) count as private LAN and need the source's private-LAN permission. Node-local groups are always refused.
- **Desktop playback network hardening (D-08, D-53, D-54, D-56):** libmpv gets a per-stream FFmpeg `protocol_whitelist` (proxied HTTP, a native stream's own transports, or local file access only for verified recordings), so a manifest or redirect can no longer make FFmpeg open `file:`, `concat:` or `subfile:` targets. The proxy resolves and zone-checks every redirect hop and playlist entry before connecting, refuses HTTPS-to-HTTP downgrades that carry credentials, sends only `User-Agent`, `Accept`, `Accept-Language`, `Range` and `If-Range` to other origins, and drops HLS tags whose `URI` it cannot rewrite safely. A segment failure no longer hides a failed playlist. Desktop external players now apply the in-app checks to native stream URLs (`rtsp`, `rtmp`, `udp`, `rtp` and similar), and header names that are not valid HTTP tokens are dropped.
- **libmpv load failures on desktop (D-25):** a missing, quarantined or failing libmpv now shows the localized "The video player could not start" message (with a reinstall/antivirus hint) instead of hanging on a spinner, and a persistent banner says the player engine is unavailable until playback works again.
- **DRM channels on desktop (D-26):** static ClearKey (`kid:key`) channels are decrypted through libmpv/FFmpeg, and Widevine or license-server DRM shows a localized "DRM protection that is not supported on this device" error without a retry/failover loop, instead of a generic playback failure.
- **Mid-stream buffering on desktop (D-27):** a mid-stream rebuffer now shows the buffering spinner and arms the stall watchdog and recovery (reconnect/failover), matching Android, instead of leaving a frozen frame with no feedback.
- **Desktop recordings follow the DVR agent (D-05):** captures run in the separate DVR agent process, whose status changes Room could not see in the app. The desktop app now polls the database's `data_version` and, when the recordings table really changed, refreshes its own Room observers. The Recordings list, Stop button, chase play, tray recording count and taskbar progress now move from Scheduled to Recording to Saved without restarting the app.
- **Provider connection limits between live viewing and DVR on desktop (D-06):** desktop live and Multi-View slots now hold provider connection leases as on Android, and recordings started by the DVR agent are mirrored into the same budget (a few seconds before start through the end of the capture). On a 1-connection provider, a starting recording now pauses the live viewer with "Watching paused for recording" instead of opening a second connection that the provider rejects. Opening another stream while a capture uses the last connection shows the localized connection-limit message, and the "Stop & record / Keep watching" prompt appears again. Multi-View channel swaps count the tile's own lease correctly.
- **DVR agent daemon on portable/unpackaged desktop (D-21):** the desktop app now starts `dialbird-dvr-agent --daemon` itself when DVR is enabled and no daemon is running, so the LAN DVR Companion server, mDNS advertisement and the closed-app recording loop also work in the portable build. MSIX installs start the packaged agent through its app alias, because the StartupTask only runs at logon. The daemon records its PID and start time after taking its single-instance lock, so the app never probes (or races) that lock and a reused PID is not mistaken for a running daemon. The tray only offers the companion pairing secret while the DVR module is on and a DVR agent is available.
- **Auto-DVR rules while the app is closed (D-22):** the DVR agent daemon now evaluates Auto-DVR rules 2 minutes after it starts and every 6 hours, through the same scheduler as the app (conflicts, provider limits, padding trims, OS tasks) and the active profile's parental and channel filters. Before each pass it refreshes guides older than the Settings refresh interval (background sync on, Auto-DVR rules present, app closed, no recording running; retried after 30 minutes while a recording runs), so rules keep finding airings after the downloaded guide runs out. On portable/unpackaged Windows installs and on Linux/macOS the logon task now starts the daemon (MSIX keeps its StartupTask), so Auto-DVR and the LAN companion survive a reboot without opening the app. The open app also re-evaluates every 6 hours, so new airings keep getting scheduled beyond the first 5 per rule.
- **Re-enabling DVR mid-session (D-23):** turning the DVR module back on now immediately re-creates the Task Scheduler tasks that disabling it removed, re-registers the logon recovery task and restarts the agent daemon, instead of silently missing scheduled recordings until the next restart.
- **Interrupted desktop recordings resume (D-24):** after a crash, a killed agent or a reboot, a recording whose window is still open is resumed into a new `session-N` part (earlier parts and the first run's NAS file are never overwritten) and ends as Partial ("Part of the recording was interrupted before capture resumed"), as on Android. Only recordings whose window has ended are finalized. Recovery changes a row only while holding its capture lock, and parts now play in chronological order. When the first run recorded to the NAS, the NAS part plays first and the resumed local parts follow (in the app and through the LAN companion), and the NAS part stays published to the household NAS index. A resumed run that cannot reach its channel, or is interrupted again, keeps its earlier parts as Partial with the resumed-after-interruption status.
- **Localized desktop DVR errors (D-45):** scheduling conflicts (same channel, provider connection limit, device limit, ended window, disabled source) and OS scheduler failures are reported as typed errors and shown in the app language, and the DVR agent and scheduler no longer write English status details (recording, stopping, channel not found, cancelled, saved, partial, no media, interrupted, missed); the Recordings screen shows its localized text. Only provider capture diagnostics are kept.
- **"Record now" when Task Scheduler refuses to run (D-46):** a failed `schtasks /Run` now falls back to starting the DVR agent directly. If nothing can start the capture, the recording is marked failed and an error is shown instead of a "Recording started" toast; a capture that the task's own trigger starts within a few seconds is accepted instead of reported as failed, and its task is kept.
- **Recordings no longer skipped by a lock check (D-47):** a starting capture retries its lock for about a second, so a momentary lock check from the app or recovery no longer makes it exit as "already active" and miss the recording.
- **Long recordings no longer killed at 12 hours (D-52):** each recording task's Task Scheduler run-time limit is now sized to its padded window (window plus at least 60 minutes) instead of a fixed `PT12H`, and the logon recovery task (which can resume or run captures) has no limit, so 720-minute recordings with padding and long guide events finish and finalize normally.
- **Linux RPM dependencies:** `.rpm` packages now get the same treatment as `.deb`: jpackage's build-host package names are replaced with portable soname capabilities (for example `libc.so.6()(64bit)`) covering the same host libraries plus `ca-certificates` and `xdg-utils`, so the RPM installs on Fedora, RHEL and openSUSE alike.

## [3.4.2] - 2026-12-09 (`versionCode 342`)

Hardening & reliability release following the 45-file Gemini 4 Neon XHigh line-by-line audit across Android, Android TV, Windows Desktop (MSIX `3.4.2.0`), Linux Desktop (`3.4.2`), and Apple (`iOS`, `iPadOS`, `tvOS`):
- Fixed TV/desktop live preview lifecycle, focus restoration, `JvmKeyRepeatTracker` `KeyUp` handling, and user-agent upgrade normalization.
- Hardened `PlexClient` URL/origin checks, Windows `libmpv` `wid` surface handoff, Linux `.deb` folded `Depends:` normalization, and Windows LGPL release verification.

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
