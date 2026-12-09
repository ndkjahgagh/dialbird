# Phase 0B Feasibility Spike Results — Dialbird Windows Desktop (`libmpv` + Compose Desktop + MSIX + Room KMP WAL)

> [!NOTE]
> **Historical Spike Report:** The Phase 0B prototype directory has graduated into the production `:app-desktop` and `:dvr-agent` modules (`windows/scripts/build-msix.ps1`, `windows/CERTIFICATION_NOTES.md`), and local Windows staging tools/test media now live under `windows/.tools/` (`spikes/` has been retired).
> Production highlights beyond this initial spike: Decision A4 uses purely in-process Win32 thread-local `WH_KEYBOARD` media-key hooks (`Win32MediaKeyHook`) and JNA COM `ITaskbarList3` (zero `powershell.exe` / `csc.exe` runtime compilation), `jlink` bundles `jdk.charsets` and `jdk.localedata`, and both `build-msix.ps1` and `:app-desktop:verifyLgplMpvPreflight` enforce 8-marker zero-GPL/nonfree binary checks across `libmpv-2.dll` and companion libraries alongside `LGPL-2.1.txt`, `LGPL-3.0.txt`, and `LGPL-3.0-GPL-reference.txt`.

**Date:** 2026-12-03  
**Production Tooling Root:** `dialbird/windows/.tools/` (graduated from Phase 0B prototype)  
**Test Hardware & OS:**
- **OS:** Microsoft Windows 11 Pro (`10.0.26300`, 64-bit, Build 26300)
- **CPU:** AMD Ryzen 9 7950X 16-Core Processor (32 logical processors)
- **GPU:** AMD Radeon RX 7800 XT (Driver `32.0.32015.7029`) + AMD Radeon(TM) Graphics
- **RAM:** 63.16 GB
- **Privilege Context:** Standard user (`IsAdmin: False`, Developer Mode not enabled)

---

## 1. Exact Toolchain & Provenance Verified

| Component | Exact Version / Artifact | Provenance & License Verification |
| :--- | :--- | :--- |
| **JDK** | Eclipse Temurin `17.0.21.1+2` (`%LOCALAPPDATA%\Android\Tools\jdk17`) | Official Adoptium JDK 17 (`java.exe`, `jpackage.exe`) |
| **Gradle / KMP** | Gradle `8.11.1` / Kotlin `2.1.21` / KSP `2.1.21-2.0.2` | Standalone project targeting `jvm("desktop")` (`JVM_17`) |
| **Compose Desktop** | JetBrains Compose Multiplatform `1.8.2` (`skiko-awt-0.9.4.2`) | Tested under both default `DIRECT3D` (D3D12) and `-Dskiko.renderApi=OPENGL` |
| **Room KMP & SQLite** | `androidx.room:room-runtime:2.8.5` + `androidx.sqlite:sqlite-bundled:2.6.2` | Pure KMP `commonMain` schema (`BundledSQLiteDriver`, WAL mode) |
| **Native Interop** | `net.java.dev.jna:jna:5.17.0` + `jna-platform:5.17.0` | Direct JNA bindings to `libmpv-2.dll`, `opengl32.dll`, `user32.dll`, `gdi32.dll` |
| **`libmpv-2.dll`** | `zhongfly/mpv-winbuild` `2026-12-03-6a98198312` (`mpv-dev-lgpl-x86_64-20261203-git-6a98198312.7z`, 97.76 MB DLL) | **LGPL-verified:** upstream `compile-lgpl-libmpv.patch` + embedded Meson flags `-Dgpl=false`, `libx264=false`, `libx265=false`, `enable-gpl=false` |
| **FFmpeg (test media)** | `BtbN/FFmpeg-Builds` `ffmpeg-n8.1.4-win64-lgpl-shared-8.1.zip` (`--enable-version3`, no `--enable-gpl`) | Used via `h264_amf` to synthesize local 4K/60 and 1080p/60 MPEG-TS streams |
| **Windows SDK Tools** | NuGet `Microsoft.Windows.SDK.BuildTools` `10.0.28000.3231` | `MakeAppx.exe` (`10.0.28000.3231`), `SignTool.exe` (`x64`) |

### Important Binary & Build Findings
1. **Available `libmpv` render APIs in LGPL `libmpv-2.dll`:** Header inspection (`include/mpv/render.h`, `render_gl.h`) and binary string verification show `render_d3d11` (`MPV_RENDER_API_TYPE_D3D11`) is **not** compiled into `libmpv-2.dll`. Supported render APIs are `opengl` (`MPV_RENDER_API_TYPE_OPENGL`) and `sw` (`MPV_RENDER_API_TYPE_SW`), while hardware decoding supports `d3d11va`, `d3d11va-copy`, and `vulkan`.
2. **Windows Comma-Path Constraint (`subst`):** Matches `dialbird/docs/DEPLOYMENT.md`. Because the workspace root contains commas (`Computers, Home Networking, Plex, NAS`), Kotlin Multiplatform's `-Xfragment-sources` compiler flag fails if invoked directly on the raw path. Building via a temporary `subst` drive (`Z:`..`T:`, `subst <drive>: /D` on exit) resolves Gradle/KSP compilation cleanly (used by both `android/build-local.ps1` and `windows/scripts/build-msix.ps1`).

---

## 2. Gate 1 — `libmpv-2.dll` + Compose Desktop Overlay & `2×2` Multi-View Benchmarks

All benchmarks ran in a real `1600×900` Compose Desktop window (2800×1575 physical pixels at 175% Windows scaling) with:
- Synthetic local MPEG-TS H.264/AAC streams (`test_4k60.ts`: 40.69 MB, 3840×2160@60fps; `test_1080p60_ch1..4.ts`: ~15.1 MB each, 1920×1080@60fps).
- Active translucent Side Mini-Guide drawer + cyan focus rings + translucent Hybrid bottom OSD + high-contrast `#00E5FF` sentinel block rendered over the video layer.
- Mid-run dynamic window resize stress test (`1600×900` → `1920×1080` → `1280×720` → `1600×900`).
- Pixel-level z-order overlay verification via DWM `PrintWindow(PW_RENDERFULLCONTENT)` (plus OpenGL backbuffer `glReadPixels` when `-Dskiko.renderApi=OPENGL` is active).

### 2.1 Measured Performance Matrix

| Approach & Render Path | Scenario | Skiko API | UI FPS | Avg Tile FPS | Min Tile FPS | Frame p50 / p95 (ms) | Dropped Frames | Proc CPU % (Avg / Max) | Sys CPU % | Max Heap (MB) | Resize OK | Overlay Visible Over Video? |
| :--- | :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :---: | :---: |
| **A1 (`SW` viewport 1600×900)** | 1× 4K/60 | `DIRECT3D` | 86.5 | 52.1 | 52.1 | 16.7 / 36.6 | 108 | 5.2% / 7.4% | 47.3% | 45 | Yes | **Yes (`#00E5FF`)** |
| **A1 (`SW` native 3840×2160)** | 1× 4K/60 | `DIRECT3D` | 91.2 | 54.1 | 54.1 | 16.5 / 38.2 | 92 | 6.6% / 11.0% | 22.0% | 74 | Yes | **Yes (`#00E5FF`)** |
| **A1 (`SW` 2×2 tiles)** | 4× 1080p/60 | `DIRECT3D` | 89.1 | 57.6 | 57.3 | 16.6 / 33.4 | 26–36 / tile | 7.2% / 9.2% | 11.2% | 352 | Yes | **Yes (`#00E5FF`)** |
| **A2 (`GL_PBO` viewport)** | 1× 4K/60 | `DIRECT3D` | 96.9 | **59.9** | **59.9** | **16.6 / 17.1** | 7 | **2.5% / 3.1%** | 20.9% | 46 | Yes | **Yes (`#00E5FF`)** |
| **A2 (`GL_PBO` native 4K)** | 1× 4K/60 | `DIRECT3D` | 87.2 | **60.0** | **60.0** | **16.6 / 18.0** | 30 | **3.8% / 4.3%** | 16.5% | 78 | Yes | **Yes (`#00E5FF`)** |
| **A2 (`GL_PBO` 2×2 tiles)** | 4× 1080p/60 | `DIRECT3D` | 88.6 | **59.5** | **59.5** | **16.6 / 17.4** | 2–15 / tile | **4.9% / 5.8%** | 21.0% | 360 | Yes | **Yes (`#00E5FF`)** |
| **A3 (`GL_SHARED` zero-copy)** | 1× 4K/60 | `OPENGL` | 92.7 | **59.5** | **59.5** | **16.7 / 17.1** | 43 | **1.8% / 2.5%** | 4.6% | **35** | Yes | **Yes (`#00E5FF`)*** |
| **A3 (`GL_SHARED` 2×2 tiles)** | 4× 1080p/60 | `OPENGL` | 104.3 | **59.2** | 56.8 | 16.7 / 17.5 (t0–2), 33.0 (t3) | 12–95 / tile | **3.2% / 4.4%** | 9.7% | **35** | Yes | **Yes** |
| **B (`WID_SWING`, `blending=false`)** | 1× 4K/60 | `DIRECT3D` | 89.3 | 60.0 (vf) | 60.0 | — | 0 | 0.8% / 0.9% | 6.0% | 28 | Yes | **NO (`#FF1700` video occludes UI)** |
| **B (`WID_SWING`, `blending=true`)** | 1× 4K/60 | `DIRECT3D` | 87.8 | 60.0 (vf) | 60.0 | — | 0 | 1.0% / 1.6% | 11.2% | 28 | Yes | **BROKEN (UI `#00E5FF` hides video behind `#EEEEEE`)** |
| **B (`WID_SWING`, `blending=true`)** | 4× 1080p/60 | `DIRECT3D` | 93.3 | 60.0 (vf) | 60.0 | — | 0 | 2.6% / 4.2% | 35.5% | 37 | Yes | **BROKEN (UI hides all 4 video tiles behind `#EEEEEE`)** |

\* *In `A3` (`-Dskiko.renderApi=OPENGL`), Windows DWM `PrintWindow(PW_RENDERFULLCONTENT)` returns `#FFFFFF` for WGL OpenGL swapchains; direct OpenGL backbuffer `glReadPixels` confirmed `CyanMarker=#00E5FF` and live video `#FF27FF` composited together cleanly.*

Note on `hwdec` & CPU reporting:
- All Approach A modes (`SW`, `GL_PBO`, `GL_SHARED`) negotiated `hwdec-current = d3d11va-copy` on the RX 7800 XT (`AMD Radeon RX 7800 XT` GL renderer for `GL_PBO` and `GL_SHARED`). Approach B (`vo=gpu` + `wid`) used zero-copy `d3d11va`.
- Process CPU % is normalized across all 32 logical threads (`100%` = all 32 logical cores saturated; `4.9%` ≈ 1.6 logical threads total for 4× 1080p/60 decode + scaling + UI).

### 2.2 Gate 1 Analysis: Why Approach A (`GL_PBO` / `GL_SHARED`) Beats Approach A1 (`SW`) and Approach B (`SwingPanel`)

1. **Approach B (`SwingPanel` + `wid`) is definitively NO-GO for Dialbird:**
   - **Without `-Dcompose.interop.blending=true`:** `mpv` creates a native child `HWND` (`class=mpv`) inside `SunAwtCanvas`. Win32 child `HWND` airspace completely paints over Skiko's `HardwareLayer`, obliterating the Side Mini-Guide drawer, focus rings, and Hybrid OSD (`#FF1700` video pixel sampled at the cyan sentinel marker).
   - **With `-Dcompose.interop.blending=true`:** Compose Desktop's `InteropContainer` places Skiko's layer on top and renders an opaque `#EEEEEE` Swing fallback surface over the `SwingPanel` region because `compose.interop.blending` only composites lightweight Swing `JComponent` `paint(Graphics2D)` buffers — not native Win32 child `HWND` DXGI/Vulkan swapchains (`mpv --wid`). All video tiles appear blank `#EEEEEE` in DWM composition.
2. **Approach A1 (`MPV_RENDER_API_TYPE_SW`) works reliably as a universal software fallback, but hits single-thread CPU scaling bottlenecks:**
   - Even with `d3d11va-copy` + `sw-fast=yes`, CPU color conversion and scaling pushed `p95` frame intervals to `33.4–38.2 ms` (missing the `16.67 ms` 60 Hz budget, dropping 92–108 frames in 7.6s at 4K/60) and inflated heap usage (`352 MB` on 2×2).
3. **Approach A2 (`MPV_RENDER_API_TYPE_OPENGL` offscreen WGL FBO + Async Double-Buffered PBO) is the best all-around default:**
   - Works on **default Skiko `DIRECT3D` (D3D12)** without altering Skiko's rendering pipeline or breaking Windows screen capture/DWM composition.
   - Offloads YUV→RGB color conversion, tone mapping, and downscaling/upscaling to the GPU (`AMD Radeon RX 7800 XT`), locking **59.9–60.0 FPS** (`p95 = 17.1–18.0 ms`) at 4K/60 and **59.5 FPS** (`p95 = 17.2–17.4 ms`) across all four 1080p/60 tiles simultaneously at just **2.5–4.9% Process CPU**.
   - **Optimization note for Phase 1:** In `2×2` `GL_PBO`, `maxJvmHeapUsedMb` peaked at `360 MB` due to Skia `Image.makeRaster(byteArray)` staging copies across 4 concurrent 60fps streams; using `Surface.makeRasterDirect` / pooled `Data` buffers or `GL_SHARED` eliminates that heap churn.
4. **Approach A3 (`GL_SHARED` via `-Dskiko.renderApi=OPENGL` + `wglShareLists` + Skia `BackendRenderTarget.makeGL`) proves zero-copy GPU interop is viable:**
   - Cuts Process CPU to **1.8%** (`1× 4K/60`) and **3.2%** (`2×2 1080p/60`) with **35 MB** max heap (`~10×` lower heap than `GL_PBO`/`SW` on 2×2), at the cost of requiring `-Dskiko.renderApi=OPENGL` (and careful per-driver validation across AMD/NVIDIA/Intel OpenGL ICDs).

---

## 3. Gate 2 — `jpackage` Dual Launchers, `.msix` Manifest/Signing, Task Scheduler & Room KMP WAL Chase-Play

### 3.1 `jpackage --type app-image` Dual Launchers & LGPL Bundling
`createSpikeAppImage` invoked JDK 17 `jpackage.exe --type app-image --add-launcher dialbird-dvr-agent=...` to produce `build/app-image/DialbirdDesktop/`:
- `DialbirdDesktop.exe` (449,536 bytes) — Compose Desktop UI entrypoint (`com.dialbird.windows.spike.MainKt`)
- `dialbird-dvr-agent.exe` (445,952 bytes) — Headless DVR CLI/background entrypoint (`com.dialbird.windows.spike.agent.DvrAgentMainKt`)
- `app/libmpv-2.dll` (102,512,640 bytes) — LGPL `libmpv-2.dll`, automatically resolved by `LibMpvLoader`
- Bundled Temurin 17.0.21.1 runtime + Room/SQLite/Skiko/JNA JARs.

Both executables passed `--probe` smoke checks inside the bundled runtime.

### 3.2 MSIX Packaging (`MakeAppx.exe`), Signing (`SignTool.exe`), and Sideloading Check
Using `packaging/AppxManifest.xml` (declaring `runFullTrust`, `internetClient`, `privateNetworkClientServer`, `uap5:Extension Category="windows.appExecutionAlias"` for `dialbird-dvr-agent.exe`, and `desktop:Extension Category="windows.startupTask"`):
- **`MakeAppx.exe pack` (`10.0.28000.3231`):** Succeeded with zero schema errors, packing 406 payload files into `build/msix/DialbirdDesktopSpike.msix` (**128.88 MB**).
- **`SignTool.exe sign`:** Succeeded with a temporary SHA-256 self-signed code-signing cert (`CN=DialbirdSpikeTest`).
- **`Add-AppxPackage` (non-elevated user check):** Cleanly returned `HRESULT 0x800B0109` (*"The root certificate of the signature in the app package or bundle must be trusted"*), confirmed in `Microsoft-Windows-AppXDeploymentServer/Operational` Event ID `404`.
  - **Root cause:** Trusting a self-signed cert in `Cert:\LocalMachine\TrustedPeople` / `Root` or enabling `AppModelUnlock` Developer Mode requires Admin UAC elevation (`IsAdmin: False` in this shell). Production distribution via Microsoft Store or a trusted EV/OV Code Signing certificate (or a one-time elevated enterprise cert install) resolves `0x800B0109` without code changes.
  - All temporary test certificates (`CurrentUser\My`) and staging artifacts were cleaned up.

### 3.3 Windows Task Scheduler + Headless Agent + Room KMP WAL Chase-Play Test

Tested end-to-end via the Gate 2 `jpackage` integration harness using the packaged executables (`DialbirdDesktop.exe` and `dialbird-dvr-agent.exe`):

1. **Task Scheduler Registration:** Registered `\DialbirdSpikeDvrAgentTest` via `schtasks /Create /XML` (`LogonType=InteractiveToken` = *"Run only when user is logged on"*, `RunLevel=LeastPrivilege`, current user `Noah`).
   - *Note:* `schtasks /Create /TR` enforces a 261-character limit; using `/XML` (or `Register-ScheduledTask` / PowerShell COM `Schedule.Service`) avoids truncation for long paths and arguments.
2. **Headless Capture While UI Closed:** Triggered `\DialbirdSpikeDvrAgentTest` via `schtasks /Run` while `DialbirdDesktop.exe` was completely closed. `dialbird-dvr-agent.exe` connected to a local loopback HTTP MPEG-TS stream (`127.0.0.1:18942/stream.ts`), wrote `live_recording.ts` continuously, and committed Room KMP WAL progress rows every `250 ms`.
   - Agent completion stats: `status=COMPLETED`, `bytes=21,803,056` (20.79 MB), `elapsedMs=22,107`, **`dbWrites=83`**, **`dbErrors=0`**, `avgWriteMs=0.81 ms`, `maxWriteMs=2.58 ms`.
3. **Concurrent Room KMP WAL + Chase-Play Mid-Recording (`DialbirdDesktop.exe`):** Launched UI at `2.42 MB` file size and stressed WAL contention for `10.09s` with 4 parallel coroutine readers polling every `150 ms` while the agent wrote every `250 ms` and `libmpv` simultaneously played the growing `.ts` file:
   - **SQLite PRAGMAs:** `journal_mode=wal, busy_timeout=10000` (`BundledSQLiteDriver`)
   - **WAL Contention Result:** **`261 / 261` queries succeeded**, **`sqliteBusyOrLockErrors = 0`**
   - **Live Growth Observed:** DB `bytesWritten` `2,228,224` → `12,255,232`; heartbeat ticks `9` → `47`; `.ts` file size `2,424,832` → `12,517,376` bytes
   - **Live Chase-Play Playback (`libmpv`):** **`457` frames rendered**, **`47.1 avg FPS` (60.0 FPS steady-state)**, **`mpvTimePosSec = 9.74s`** (advancing linearly well past the initial ~2.4s file length into newly appended bytes), `hwdec=d3d11va-copy`, **`errors = []`**.
4. **Cleanup:** Scheduled task `\DialbirdSpikeDvrAgentTest` ended and deleted (`schtasks /Delete /F`), loopback HTTP server stopped, and `subst Y:` removed.

---

## 4. Go / No-Go Recommendation for Phase 1 & Phase 2

### Verdict: **GO** (with clear architectural choices below)

1. **Phase 1 (Core Windows Player, Multi-View & Hybrid Compose UI) — GO with Approach A2 (`GL_PBO`) as default and Approach A3 (`GL_SHARED`) as opt-in/Phase 1b:**
   - **Reject `SwingPanel` + `wid` (Approach B):** Proven visually incompatible with Dialbird's translucent Hybrid OSD, Side Mini-Guide drawer, and focus rings under both `compose.interop.blending=false` and `true`.
   - **Ship Approach A2 (`MPV_RENDER_API_TYPE_OPENGL` offscreen WGL FBO + Async PBO → Skia `Image` → Compose `Canvas`) on default Skiko `DIRECT3D`:** Locks `60.0 FPS` at 4K/60 and `59.5 FPS` across `2×2` 1080p/60 with `2.5–4.9%` CPU, `17 ms` p95 frame pacing, full DWM compatibility, and flawless alpha-blended Compose overlays. Keep `MPV_RENDER_API_TYPE_SW` (A1) as a zero-GL emergency fallback for broken VM/remote display adapters.
   - **Optimize buffer reuse before Phase 1 ship:** Replace per-frame `Image.makeRaster(byteArray)` copies in `GL_PBO` with a ring of pooled native `Data` / `Surface.makeRasterDirect` buffers (or promote `A3_GL_SHARED` behind an experimental hardware-interop toggle for `-Dskiko.renderApi=OPENGL`) to cut `2×2` heap churn from ~360 MB down toward `A3`'s 35 MB.
   - **Check Windows `libmpv` LGPL compliance in CI:** Pin `mpv-dev-lgpl-x86_64` with SHA-256 verification and assert `-Dgpl=false` / absence of `libx264`/`libx265` symbols.

2. **Phase 2 (Headless Windows DVR Agent, Task Scheduler, Room KMP WAL & MSIX Packaging) — GO:**
   - **Shared Room KMP (`2.8.5`) + `BundledSQLiteDriver` WAL (`journal_mode=WAL; busy_timeout=10000`)** cleanly handles concurrent multi-process DVR recording writes and UI Chase-Play queries with **0 `SQLITE_BUSY` errors** across 344 combined read/write transactions. Dialbird's existing `DialbirdDatabase` pragmas, `LiveCapture` TS flushing, and `DomainController` platform ports (`DvrPlatform`, `TilePlayback`) align directly with this architecture.
   - **Unpackaged / Installer & MSIX Path:**
     - `jpackage --type app-image` + `--add-launcher dialbird-dvr-agent` + Windows Task Scheduler (`/XML` with `LogonType=InteractiveToken`) works immediately for both standard Win32/installer distribution and full-trust MSIX containers (`AppxManifest.xml` validated cleanly by `MakeAppx.exe`).
     - In `DvrAgentMain`, set `win-console=false` (or provide an optional console wrapper) for silent scheduled background captures, and sign `.msix` packages with an Authenticode / Store cert (or document Developer Mode / `TrustedPeople` import for internal sideloading) so `Add-AppxPackage` avoids `0x800B0109`.
     - **Path-with-commas hygiene:** Keep Dialbird's `subst` build guard (`build-local.ps1` pattern) in Windows desktop Gradle workflows because Kotlin Multiplatform + KSP fails on paths containing `,`.
