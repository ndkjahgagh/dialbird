# Dialbird Release Verification Matrix (`G04`)

This document defines the release verification contract for Dialbird across all four media sources (IPTV Live/Catch-up/DVR, Plex, Jellyfin, and User-Owned Local Media), all seven target device and server environments, and the five end-to-end release demonstrations.

A green automated build or emulator pass is **necessary but never sufficient** to declare hardware playback, audio passthrough, refresh-rate switching, wakeup alarms, or NAS failure recovery verified. Every release MUST record a machine-checkable scorecard conforming to [release-verification-schema.json](verification/release-verification-schema.json) and passing `python android/scripts/verify_release_scorecard.py --scorecard <path>`.

---

## 1. Five Verification Evidence Levels

Evidence levels MUST be reported separately and MUST NEVER be conflated in release notes, scorecards, or readiness reviews:

| Evidence Level | Machine Enum | What It Proves | What It Does **Not** Prove |
|---|---|---|---|
| **Build** | `build` | Sources compile cleanly; static checks (`ci_guards.py credentials`, `ci_guards.py static`, `verify_native_release.py static`), Android lint, R8 minification, LGPL native ELF/AAR/APK scans, 7-locale Android/Compose parity, 18-locale Apple `xcstrings` parity, and MSIX/APK/IPA packaging succeed. | Runtime playback behavior, decoder capability, UI focus, or failure recovery. |
| **Simulated** | `simulated` | Deterministic JVM unit/integration suites (`core-model`, `core-player-api`, `core-data`, `core-vm`, `shared-ui`, `dvr-agent`, `app-desktop`, `app`), Android phone-profile emulator (`Pixel 6 / API 35 x86_64`), and Apple iPhone/iPad/tvOS Simulator XCTests pass with zero failures. | Physical hardware video/audio decode, HDMI/DisplayPort HDR/AFR mode switches, TV D-pad remote latency, OS Doze/reboot exact-alarm delivery, physical USB mount swaps, or production media server quirks. |
| **Physical Playback** | `physical_playback` | Verified on real target hardware with documented device model, OS version, player backend (`Media3`, `libmpv`, `AVPlayer`, `MPVKit`), display chain (TV/monitor/HDMI/HDR), and audio receiver chain (AVR/eARC/soundbar/speakers) using the versioned synthetic media pack. | Behavior under adverse network drops, NAS outages, slow tuner releases, or OS permission revocation unless explicitly exercised. |
| **Failure Recovery** | `failure_recovery` | Controlled fault injection on target hardware/servers: network disconnect/reconnect, slow 1-tuner release, XMLTV `100 → 1 → 304 → 100` guide hold, NAS SMB unreachable / companion HTTP `503`, mid-play USB removal & same-letter drive swap, app upgrade, OS reboot with scheduled DVR jobs, and exact-alarm permission revoke/restore. | Unexercised environments or disabled optional integrations. |
| **Unavailable Environment** | `unavailable_env` | Explicitly documents that a target device, display/audio chain, or live provider server (e.g., live Dispatcharr instance) was unavailable during this release cycle, together with the exact residual risk and disabled integration flags. | Must never be reported as passed or simulated-equivalent. |

---

## 2. Target Environments Matrix (7 Environments)

Every release scorecard MUST include one entry per `environmentId` below, recording exact `deviceModel`, `osVersion`, `playerBackend`, `displayChain`, `audioReceiverChain`, achieved `status` (evidence level), `disabledIntegrations[]`, individual `checks[]`, and `limitations`.

| `environmentId` | Target Environment | Critical Verification Scenarios | Covered Findings | Required Evidence Artifacts |
|---|---|---|---|---|
| `android_tv` | **Android TV** (physical remote + constrained hardware decoder, e.g., Google TV Streamer / Shield / budget Amlogic box) | Cold tune; 50 Hz / 59.94 Hz / 23.976 Hz HDR-aware AFR switching (`AfrDisplayController`); expired playlist handling; live rewind immediately after startup (`T04`); video decoder failure → software/transcode fallback (`P02`); Multi-View grid shrinking to zero then repopulating (`U01`); D-pad focus navigation & redacted diagnostics copy (`G03`). | `P02`, `P06`, `T01`, `T02`, `T03`, `T04`, `U01`, `G03` | Remote key event log, command-to-first-frame timings, reported HDMI display mode before/during/after playback, active stream lease count at idle, visible D-pad focus & audible tile confirmation, redacted playback details export. |
| `android_mobile` | **Android Phone & Tablet** (ARM64 physical device) | Cast sender reconnect & remote seek keys bound to active receiver session/media (`U03`); phone PiP transitions (`U02` / live PiP); read-only SAF tree & single-file grants (`G01`) separate from writable DVR SAF; in-place app upgrade retention; full device reboot with pending scheduled DVR recordings & sports reminders (`D05`, `D06`); revoke & restore `SCHEDULE_EXACT_ALARM` permission. | `P04`, `P06`, `D05`, `D06`, `U03`, `G01`, `G02`, `G03` | Cast receiver command trace, persisted Room job/reminder list across reboot & upgrade, exact-alarm recovery log (`RecordingReconcileWorker`), SAF persisted URI permission dump, screenshot of Copy Chooser & Local Library states. |
| `apple_ios_ipados` | **iPhone & iPad** (physical iOS / iPadOS devices) | Saved-recording PiP entry/exit without spontaneous pause (`U02`); audio-gain (>100%) AVPlayer→MPVKit handoff preserving audio/subtitle track roles & explicit-off (`U04`); Plex detail Play/Resume/Start Over with untouched stream defaults leaving saved preferences intact (`P05`); Plex offline alternate-version confirmation prompt (`P01`); concurrent 1-connection IPTV VOD download handoff without provider overcommit (`T05`); signed-out security-scoped local media folder/file open, disconnect, and reconnect (`G01`). | `P01`, `P04`, `P05`, `P06`, `T04`, `T05`, `U02`, `U04`, `G01`, `G02`, `G03` | Active slot owner & playWhenReady trace across PiP, AVPlayer→MPVKit track selection log, captured Plex server `PUT /library/parts/...` trace (confirming zero unintended writes), provider connection counter log, security-scoped bookmark lifecycle log. |
| `apple_tvos` | **Apple TV** (physical tvOS + Siri Remote) | Siri Remote focus traversal while saved-recording controls remain visible without premature OSD auto-hide (`U05`); final-segment Replay & post-EOF rewind reopening cleanly instead of unpausing an unloaded engine (`U06`); live HLS rolling-window rewind clamping (`T04`); account/profile switch clearing stale searches, caches, and diagnostics (`S06`, `G02`, `G03`); app-container / paired-host local media boundary (zero dead folder-picker buttons on tvOS, `G01`). | `P01`, `P05`, `P06`, `T04`, `T05`, `U04`, `U05`, `U06`, `G01`, `G02`, `G03` | Siri Remote focus path capture, fresh slot open generation log on post-EOF Replay, first decoded frame & track selection confirmation, redacted support export, account-switch state capture. |
| `windows_dvr_nas` | **Windows Desktop + DVR Agent + LAN SMB NAS** | Scheduled capture surviving sleep/wake and agent restart (`D02`, `D07`); mixed NAS + local 3-part recording continuation (`part0_nas.ts` + `part1_local.ts` + `part2_local.ts`) with intentional NAS outage returning HTTP `503` on `seg_nas_0` / `part=0` while `part=1`/`part=2` keep serving `part1_local.ts`/`part2_local.ts` without index renumbering (`D04`); two-client 501st shared NAS index rollover (`complete=false`) + mixed-case UUID preservation of both profiles' bookmarks (`D03`); Windows Display AFR cadence switch & clean restore on exit. | `D01`, `D02`, `D03`, `D04`, `D07`, `P06`, `G01`, `G03` | DVR Agent schedule & booking revision log, companion manifest JSON (`seg_nas_0`, `seg_local_part1.ts`, `seg_local_part2.ts`, `manifestRevision`), HTTP `206`/`503` byte-range trace, per-profile bookmark DB dump before/after 501st rollover, Windows display mode log before/after playback. |
| `macos_linux_desktop` | **macOS & Linux Desktop** (JVM Compose + native `libmpv`) | `libmpv` rejected/clamped seek preserving confirmed position without corrupting persisted resume (`P06`); signed-out local MKV + external SRT/VTT/TTML resume, rename reconciliation, removable mount loss, same-letter/same-mount-point unrelated USB swap (no silent wrong-file substitution), and original drive reconnect (`G01`); external monitor hot-plug / DPI change; multi-hour playback session & clean native exit with zero zombie handles/threads. | `P06`, `T04`, `G01`, `G02`, `G03` | Confirmed vs pending seek log, volume/mount identity & asset reconciliation trace, process file-descriptor/handle count at startup vs exit, zero-crash clean exit code `0`. |
| `controlled_plex_jellyfin` | **Controlled Plex & Jellyfin Servers** (LAN + reverse-proxy routes, optional live Dispatcharr) | Jellyfin reordered media sources & missing source refusal (`P02`); forced video transcode rejecting `TranscodingUrl` containing `VideoCodec=copy` (`P02`); LAN ↔ reverse-proxy endpoint rotation draining pending Jellyfin progress outbox with `MediaSourceId` while refusing an unrelated host at the old URL (`P03`); HTTP `404` / `410` on progress write retaining retryable/blocked outbox state vs metadata `404` retiring cleanly (`S03`); undated/equal-second conflict detection for deliberate rewatch (`S04`); 1-tuner Jellyfin Live TV slow close (`30s` close delay) showing `"Waiting for previous tuner"` and retrying without triggering decoder fallback (`T03`); optional live Dispatcharr booking timeout/reconciliation (`D01`). | `S03`, `S04`, `P01`, `P02`, `P03`, `P04`, `T03`, `D01`, `G03` | Redacted negotiated playback plan vs actual decoded codec, captured server HTTP request/response log (stripped of tokens), observed server watch-history state before/after recovery, ordered tuner open/close timestamps, Dispatcharr booking count (`== 1`). |

---

## 3. Five Release Demonstrations (Section 10 Acceptance Gates)

Before tagging a production release, execute and record all five Section 10 release demonstrations in the release scorecard (`releaseDemonstrations[]`):

### Demo 1 — Household Recovery (`household_recovery`)
- **Findings covered**: `S01`, `S02`, `S03`, `S04`, `S05`, `S06`, `P03`
- **Steps**:
  1. On Device A, edit favorites and watchlist while offline; queue an offline progress update whose write endpoint temporarily returns HTTP `404`, and queue an explicit rewatch restart against an undated remote position.
  2. Corrupt one byte in the local watchlist edit journal while keeping the base valid; confirm UI shows recoverable base items with a warning and blocks silent empty replacement (`S01`).
  3. On Device B, delete a separate non-default profile; merge two valid 250+251 followed-programme lists to trigger the 501 household limit error and confirm zero partial Room writes or remote upload (`S02`).
  4. Resolve to `<= 500` rules, interrupt sync between Room commit and preference commit, restart cold, reconnect, let checkpoint recovery finish, and restore a backup to a clean installation.
- **Pass criteria**:
  - Zero unrelated watchlist loss; damaged journal stays visibly recoverable and never converts into a confirmed empty list.
  - Deleted profile leaves zero active orphaned children after compaction and clean restore (`S06`); 91-day unacknowledged local favorite deletions survive until confirmed publication (`S05`).
  - Failed HTTP `404` progress write stays pending/blocked and drains once the endpoint returns `200` (`S03`); ambiguous rewatch surfaces a conflict instead of silently discarding local progress (`S04`).
- **Required evidence**: Sync checkpoint/recovery log, Room row counts across profiles post-restore, outbox state transition trace.

### Demo 2 — Movie with Three Copies (`movie_with_three_copies`)
- **Findings covered**: `P01`, `P02`, `P04`, `P05`, `G01`, `G02`, `G03`
- **Steps**:
  1. Start with a title available across three copies: Jellyfin Extended (with external French forced SRT + SDH VTT), Plex Theatrical (offline download of Version 1 while Version 2 is selected), and a USB/local MKV theatrical copy.
  2. Open Copy Chooser (`G02`), pick Jellyfin Extended with French audio/subtitles, trigger a decoder error while the server reorders sources and first offers `VideoCodec=copy`; verify pinned `MediaSourceId` + actual video transcode confirmation (`P02`).
  3. Download the Jellyfin copy with external sidecar subtitles, go fully offline, reopen and verify captions appear (`P04`).
  4. On Plex, select Version 2 while only Version 1 is downloaded, disconnect network, press Play with untouched controls (`P05`) — confirm explicit prompt `"Version 2 is offline. Play downloaded version 1?"` (`P01`) and zero unintended server stream mutations.
  5. Attach USB drive with local MKV copy, play signed-out, confirm independent timeline and zero Plex/Jellyfin outbox writes (`G01`).
- **Pass criteria**:
  - Zero silent edition substitution across disconnect or source reorder.
  - Chosen copy, track selection, conversion reason (`G03`), and per-copy resume position remain distinct and owner-scoped.
  - Exported playback diagnostics contain zero tokens, IPs, private hostnames, local paths, titles, or household IDs.
- **Required evidence**: Copy Chooser screenshot, captured Jellyfin `PlaybackInfo` & Plex part logs, redacted diagnostics export.

### Demo 3 — Busy Evening on Live TV (`busy_evening_live_tv`)
- **Findings covered**: `T01`, `T02`, `T03`, `T04`, `T05`, `G03`
- **Steps**:
  1. Start live playback on a 1-connection IPTV account; attempt an in-player IPTV VOD download and verify explicit handoff / zero overcommit (`T05`).
  2. On a 1-tuner Jellyfin Live TV server with a slow previous-tuner close, zap from Channel A to Channel B and verify `"Waiting for previous tuner"` status followed by clean open without triggering decoder fallback (`T03`).
  3. On a freshly tuned rolling 10-second HLS live stream (`live_rotating/playlist_v1.m3u8` → `playlist_v2.m3u8`), press Rewind `-30s` and verify target clamps to the actual seekable range (`T04`).
  4. Verify an archive-disabled channel (`catchup-days="0"`) never shows catch-up availability even when a sibling channel on the same source has a 7-day archive (`T02`).
  5. Feed a valid 1-station partial XMLTV update followed by HTTP `304` (`100 → 1 → 304 → 100`) and verify the 100-station guide is held intact with a visible stale/held banner (`T01`).
- **Pass criteria**:
  - Zero provider connection overcommit (`activeLeases <= quota`).
  - Stale tuner releases never reclaim slot 0 or trigger decoder/transcode fallback.
  - Existing valid listings remain browsable through `100 → 1 → 304` and update cleanly on `200` recovery or explicit user acceptance.
- **Required evidence**: Lease counter trace, tuner open/close log, XMLTV guide health status snapshot, redacted diagnostics export.

### Demo 4 — Unattended Sport Recording (`unattended_sport_recording`)
- **Findings covered**: `D01`, `D02`, `D03`, `D04`, `D05`, `D06`, `D07`, `T01`
- **Steps**:
  1. Schedule a 3-hour sports game via Auto-DVR; separately dismiss an unrelated 2-minute news bulletin overlapping by 120 seconds on the same channel and confirm the game is NOT suppressed (`D02`).
  2. Shift the game start time by `+15 min` in an authoritative guide update and confirm the scheduled recording retimes cleanly to a single updated job (`D07`); confirm a T01-held partial guide does NOT cancel or retime it.
  3. Trigger a Dispatcharr POST timeout where the server accepted and clamped start time; restart the app and confirm reconciliation adopts the single server recording with cumulative `POST == 1` (`D01`).
  4. Reschedule a postponed game's reminder, tap the old delivered notification, and verify the postponed reminder is NOT canceled (`D06`).
  5. Reboot the Android device / wake the Windows DVR Agent and verify future alarms/captures remain armed (`D05`).
  6. Move the NAS share offline during a 3-part mixed NAS/local recording (`companion_3part/`) and verify `part=0` returns HTTP `503` while `part=1`/`part=2` keep serving `part1_local.ts`/`part2_local.ts` (`D04`), and verify 501st index rollover preserves both profiles' bookmarks (`D03`).
- **Pass criteria**:
  - Exactly one valid recording job exists at the corrected window and captures where expected.
  - Segment numbering (`seg_nas_0`, `seg_local_part1.ts`, `seg_local_part2.ts`) and every profile's bookmark survive NAS outage and rollover.
- **Required evidence**: Auto-DVR reconcile log, Dispatcharr request counter, companion HTTP status trace (`503` + `206`), post-reboot alarm dump.

### Demo 5 — TV and Mobile Controls (`tv_and_mobile_controls`)
- **Findings covered**: `P06`, `U01`, `U02`, `U03`, `U04`, `U05`, `U06`
- **Steps**:
  1. On iPhone/iPad, play a saved recording, enter Picture-in-Picture, verify playback continues without an immediate pause, exit PiP, and confirm progress persists (`U02`).
  2. On Apple TV, navigate saved-recording transport controls with the Siri Remote while OSD stays visible (`U05`); let the final segment reach EOF, press Replay, and confirm a fresh open from part 0 (`U06`).
  3. Raise audio gain above 100% on Apple to trigger AVPlayer→MPVKit handoff and verify chosen audio language/role and subtitle state carry over (`U04`).
  4. On Android phone/tablet connected to a Cast receiver, press remote seek keys and verify relative receiver-bound seeks without stale local clock jumps (`U03`); simulate a rejected seek on desktop/mobile and confirm persisted resume stays at the confirmed position (`P06`).
  5. On Android TV, populate a 2-tile Multi-View grid, zoom tile 1, shrink the grid to zero tiles, then open a brand-new 2-tile grid and verify zoom is cleared and focus/audio align on tile 0 (`U01`).
- **Pass criteria**:
  - Actual rendered picture and audible output match UI state on every transition (state fields alone are insufficient).
  - Zero spontaneous pause on PiP entry, zero stuck Replay after EOF, zero stale Cast seek jump, zero inherited Multi-View zoom/audio mismatch.
- **Required evidence**: Device video/screen capture or timestamped playback state + frame-rendered log, AV sync and audio output confirmation.

---

## 4. Versioned Synthetic Verification Media Set

All synthetic test fixtures are 100% original and generated deterministically with zero copyrighted content by:

```bash
python android/scripts/generate_verification_media.py --output-dir <out_dir>
python android/scripts/generate_verification_media.py --output-dir <out_dir> --verify-only --format json
```

Record the resulting `manifestDigestSha256` from `<out_dir>/manifest.json` into `release.mediaFixtureManifestSha256` in the per-release scorecard.

| Artifact Path | Container / Format | Synthetic Properties | Target Findings | Expected Playback & Recovery Assertions |
|---|---|---|---|---|
| `audio_only.ts` | MPEG-TS (188-byte packets) | Valid PAT/PMT with **AAC-ADTS audio PID only** (`0x0101`, `stream_type=0x0F`), zero video PID (pure-Python silent ADTS frames or optional `--use-ffmpeg` 440 Hz tone). | `G04`, `G03`, `U04` | Player recognizes audio-only stream without triggering false video-frame stall / decoder fallback; audio plays cleanly and diagnostics report `Resolution: unknown` + audio codec. |
| `silent_video.ts` | MPEG-TS (188-byte packets) | Valid PAT/PMT with **H.264 video PID only** (`0x0100`, `stream_type=0x1B`, Annex-B SPS/PPS/IDR NAL units), zero audio PID. | `G04`, `G03`, `P02` | Player renders video without flagging audio underrun errors or forcing audio transcode. |
| `vfr_cadence.mp4` | ISO BMFF MP4 (`ftyp` + `moov` + `mdat`) | Variable frame-duration `stts` table alternating 23.976 fps (`3753/90000`), 29.97 fps (`3003/90000`), and 59.94 fps (`1501/90000`) cadences. | `G04`, `P06` | AFR controller selects stable cadence without rapid mode-switch oscillation; confirmed seek timestamps track presentation time accurately. |
| `edition_theatrical.mkv` & `edition_extended.mkv` | Matroska EBML v4 | Two distinct editions sharing a base title with different durations, `TrackUID`s, and subtitle-only track differences (forced/embedded metadata). | `P01`, `P05`, `G01`, `G02`, `G04` | Copy Chooser & Local Library keep Theatrical and Extended editions separate; disconnecting never silently substitutes Theatrical for Extended. |
| `edition_theatrical.en.srt`, `edition_theatrical.fr.forced.srt`, `edition_theatrical.en.sdh.vtt`, `edition_theatrical.es.ttml` | External SubRip (`.srt`), WebVTT (`.vtt`), W3C TTML (`.ttml`) | Distinct language tags (`en`, `fr`, `es`), `forced` flag, and `SDH` hearing-impaired cues. | `P04`, `U04`, `G01`, `G04` | Bounded local directory scanner & Jellyfin/Plex offline sidecar loader discover all four tracks with exact role/language badges, survive offline reopen, and map `ttml` to `application/ttml+xml`. |
| `pts_discontinuity.ts` | MPEG-TS (188-byte packets) | Video + Audio PES packets with an explicit TS `discontinuity_indicator=1` packet and a deliberate `+10 min` (`+54,000,000` 90 kHz ticks) PTS jump. | `P06`, `T04`, `G04` | Player handles PTS jump without corrupting timeline duration, triggering false EOF, or persisting jumped unconfirmed seek timestamps. |
| `live_rotating/playlist_v1.m3u8`, `playlist_v2.m3u8`, `seg_001.ts`..`seg_004.ts` | HLS v3 live sliding window | 3-segment rolling ~12 s live window advancing `#EXT-X-MEDIA-SEQUENCE` from `101` (`seg_001..003`) to `102` (`seg_002..004`), no `#EXT-X-ENDLIST`. | `T04`, `G04` | Live rewind `-30s` clamps strictly to the intersection of configured back-buffer and live `seekableRangeMs()`, updating cleanly as `seg_001.ts` rolls off the tail. |
| `companion_3part/part0_nas.ts`, `part1_local.ts`, `part2_local.ts`, `companion_manifest.json` | MPEG-TS + JSON manifest | 3-part mixed NAS + local continuation with distinct synthetic markers (`PART0_NAS_SYNTHETIC`, `PART1_LOCAL_SYNTHETIC`, `PART2_LOCAL_SYNTHETIC`), immutable IDs (`seg_nas_0`, `seg_local_part1.ts`, `seg_local_part2.ts`), `manifestRevision`, and intentional HTTP `503` outage spec for `seg_nas_0`. | `D04`, `U06`, `G04` | When NAS is unreachable, `part=0` / `seg_nas_0` returns retryable HTTP `503` while `part=1` and `part=2` serve `PART1_LOCAL_SYNTHETIC` and `PART2_LOCAL_SYNTHETIC` with zero part-number reindexing. |
| `manifest.json` | JSON | Schema version, fixture version, exact file byte sizes, per-file SHA-256 checksums, and aggregate `manifestDigestSha256`. | `G04` | `--verify-only` returns exit code `0` before every hardware test pass. |

---

## 5. Hardware Performance Budgets & Recording Template

Record median (`p50`), 95th percentile (`p95`), and sample count (`N >= 10` for interactive tuning; `N >= 5` for cold starts) separately for **cold start**, **warm retune**, **transcoding**, and **recovery** on both a constrained low-memory TV device and a reference desktop.

### 5.1 Playback & Resource Budgets

| Metric | Measurement Boundary | Constrained TV Target | Reference Desktop Target | Automated / Hardware Check |
|---|---|---|---|---|
| **Command-to-first-frame (cold start)** | User action (`KEYCODE_DPAD_CENTER` / click) → `onFirstVideoFrame` | `p50 <= 1,800 ms` / `p95 <= 3,200 ms` | `p50 <= 900 ms` / `p95 <= 1,800 ms` | Hardware log (`physical_playback`) |
| **Command-to-first-frame (warm retune)** | Channel zap A → B (decoder reuse) | `p50 <= 900 ms` / `p95 <= 1,800 ms` | `p50 <= 500 ms` / `p95 <= 1,100 ms` | Hardware log + `ZapDecoderReuseDeviceTest` |
| **Command-to-first-frame (transcode / recovery)** | Decoder failure → confirmed transcode first frame | `p50 <= 3,500 ms` / `p95 <= 6,000 ms` | `p50 <= 2,200 ms` / `p95 <= 4,000 ms` | Controlled Jellyfin/Plex (`failure_recovery`) |
| **First-audible-sample latency** | Command → first non-silent PCM/passthrough frame | `<= first_frame + 250 ms` | `<= first_frame + 150 ms` | Hardware AVR/HDMI capture (`physical_playback`) |
| **Audio/Video sync error** | Steady-state A/V offset over 10 min playback | `|offset| <= 45 ms` | `|offset| <= 30 ms` | Hardware capture (`physical_playback`) |
| **Stalls per viewing hour** | Unplanned rebuffers/frame stalls on healthy LAN/WAN | `<= 1.0 / hr` (target `0`) | `<= 0.5 / hr` (target `0`) | 2-hour soak test (`physical_playback`) |
| **Release-to-next-open latency** | Previous stream teardown → next slot open complete | `p50 <= 250 ms` / `p95 <= 750 ms` (1-tuner slow close bounded by `RELEASE_WAIT_MS = 2,000 ms` + grace) | `p50 <= 150 ms` / `p95 <= 400 ms` | Hardware + `T03JellyfinLiveTunerRegressionTest` |
| **Idle lease / slot / handle leak check** | After 10× `1-tile ↔ 4-tile` cycles + 2 h soak + close | `activeLeases == 0`, `activeDecoderSlots == 0`, flat RSS trend | `activeLeases == 0`, `activeDecoderSlots == 0`, clean exit `0` | Hardware + `EpgAndNasScaleBenchmarkTest` |

### 5.2 Automated Scale & Query-Count Regression Budgets (Section 9)

Verified automatically in `android/core-vm/src/jvmTest/kotlin/com/dialbird/app/EpgAndNasScaleBenchmarkTest.kt`:

| Benchmark | Workload | Regression Invariant |
|---|---|---|
| **EPG Single-Airing Correction** | 5,000 channels × 2 sources × 100 pinned follows | Zero transient blanking (`summaryCacheSnapshotForTest()` retains all 5,000 warm entries immediately on `epgRevision` bump; UI never emits a blank/shrunk map); single corrected airing updates accurately while 4,999 unaffected channels remain differentially identical; profile switch & parental rule change still clear cache immediately. |
| **Shared NAS Deleted-Recording Progress Cleanup** | 1,000–1,100 cross-profile `playback_progress` rows across 2 profiles; `M ∈ {1, 50, 500}` confirmed-deleted shared recording IDs | **Zero** `getAllAcrossProfiles()` full-table scans; total `playback_progress` SQL queries scale as `O(ceil(M / 450))` (`<= 4` for `M = 1`, `<= 4` for `M = 50`, `<= 6` for `M = 500`); all `2 × M` deleted progress rows removed while surviving rows remain intact. |

### 5.3 Per-Release Scorecard Recording Template (Illustrative Snippet)

Copy the structure below into `docs/verification/scorecards/<appVersion>-build<versionCode>.json`, populate **all 7 distinct environments**, **all 5 distinct release demonstrations**, and **all 12 required automated modules** (`core-model`, `core-player-api`, `core-data`, `core-vm`, `shared-ui`, `dvr-agent`, `app-desktop`, `app`, `androidTest`, `apple-iphone`, `apple-ipad`, `apple-tvos`) with observed hardware/CI measurements (marking unavailable physical hardware honestly as `unavailable_env` with `passed: false` and explicit non-blank `limitations`/`notes`), replace `<sha256-from-manifest.json>`, and validate against [release-verification-schema.json](verification/release-verification-schema.json) with `jsonschema` installed using `python android/scripts/verify_release_scorecard.py --scorecard <path>` (add `--require-all-passed` for release sign-off). *Note: this single-environment / single-demo snippet is illustrative and will intentionally fail validation until expanded to all 7 environments, 5 demonstrations, and real values.*

```json
{
  "schemaVersion": "1.0.0",
  "release": {
    "appVersion": "3.11.0",
    "versionCode": 396,
    "commitSha": "0000000000000000000000000000000000000000",
    "generatedAtUtc": "2026-12-30T20:00:00Z",
    "mediaFixtureVersion": "2026.12.30-g04-v1",
    "mediaFixtureManifestSha256": "<sha256-from-manifest.json>"
  },
  "environments": [
    {
      "environmentId": "android_tv",
      "deviceModel": "Google TV Streamer 4K",
      "osVersion": "Android TV 14",
      "playerBackend": "Media3 + libmpv-lgpl",
      "displayChain": "HDMI 2.1 -> LG C3 OLED (4K HDR10/DV 23.976/50/59.94Hz)",
      "audioReceiverChain": "eARC -> Denon AVR-X3800H (5.1.2)",
      "status": "unavailable_env",
      "disabledIntegrations": [],
      "checks": [
        {
          "findingIds": ["P02", "T04", "U01", "G03"],
          "scenario": "Cold tune, 50/59.94Hz AFR, startup rewind, decoder fallback, empty Multi-View reset",
          "evidenceLevel": "unavailable_env",
          "passed": false,
          "notes": "Pending physical Android TV hardware pass.",
          "metrics": {
            "sampleCount": 0,
            "idleActiveLeases": 0,
            "idleDecoderSlots": 0
          }
        }
      ],
      "limitations": "Physical Android TV box not attached in automated CI; emulator covers phone profile only."
    }
  ],
  "releaseDemonstrations": [
    {
      "demonstrationId": "household_recovery",
      "passed": false,
      "evidenceLevel": "simulated",
      "recordedBy": "qa-engineer",
      "recordedAtUtc": "2026-12-30T20:00:00Z",
      "artifacts": [],
      "notes": "JVM suites green; physical multi-device sync recovery pending."
    }
  ],
  "automatedSuites": {
    "androidWorkflowRunUrl": "https://github.com/ndkjahgagh/dialbird/actions",
    "appleWorkflowRunUrl": "https://github.com/ndkjahgagh/dialbird/actions",
    "modules": {
      "core-vm": {
        "passed": 0,
        "failed": 0,
        "skipped": 0,
        "evidenceLevel": "simulated"
      }
    }
  }
}
```
