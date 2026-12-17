# Dialbird Windows Desktop — Microsoft Store & MSIX Certification Notes (`v3.5.5` / `3.5.5.0`)

## 1. Restricted Capability Justification (`runFullTrust`)
`DialbirdDesktop.msix` declares `<rescap:Capability Name="runFullTrust" />` because Dialbird is a Kotlin/JVM + Compose Desktop Win32 media client requiring:
- Native D3D11VA hardware-accelerated MPEG-TS/HLS/DASH video rendering via `libmpv-2.dll` (offscreen WGL FBO + async PBO -> Skia/D3D12 Compose Canvas).
- Per-user background DVR recording execution (`dialbird-dvr-agent.exe`) via `windows.appExecutionAlias`, `windows.startupTask`, and per-user Windows Task Scheduler (`\Dialbird\DVR_*` with `LogonType=InteractiveToken`, `RunLevel=LeastPrivilege`, zero UAC prompts).
- Windows Data Protection API (`CryptProtectData` / `CryptUnprotectData`) encryption for user-supplied playlist/NAS credentials and EC P-256 TLS keys inside the shared unvirtualized `%LOCALAPPDATA%\Packages\<PackageFamilyName>\LocalState\Dialbird\` folder.
- Direct LAN SMB2/SMB3 NAS recording and TLS/mTLS LAN Companion synchronization (`privateNetworkClientServer`).

## 2. Background Execution Architecture (Why `packagedServices` Is Excluded)
- The Microsoft Store MSIX intentionally excludes `windows.service` / `packagedServices` extensions so Store automated ingestion does not fail restricted Win32 service review.
- Closed-app background DVR captures are executed per-user without elevation via:
  1. `windows.appExecutionAlias` (`dialbird-dvr-agent.exe`) invoked by per-user `\Dialbird\DVR_<id>` tasks in Task Scheduler (`StartWhenAvailable=true`, optional `WakeToRun=true`, `LeastPrivilege`).
  2. `\Dialbird\DVR_LogonRecovery` (`LogonTrigger`) running `dialbird-dvr-agent.exe --recover` after reboot/logon.
  3. `windows.startupTask` (`DialbirdDvrCompanionStartup`) running `dialbird-dvr-agent.exe --daemon` for TLS/mTLS LAN DVR Companion API access and automatic schedule catch-up.
- Pre-logon Windows Service (`DialbirdDvrService`) is reserved strictly for optional unpackaged enterprise/custom deployments outside the Microsoft Store MSIX package.

## 3. LGPL `libmpv-2.dll` Licensing Compliance
- Dialbird ships strictly LGPL builds (`zhongfly/mpv-winbuild` with `-Dgpl=false`, staged under `windows/.tools/mpv-lgpl/libmpv-2.dll`) dynamically linked next to the packaged launcher.
- `windows/scripts/build-msix.ps1` and `:app-desktop:verifyLgplMpvPreflight` perform a streaming scan on `libmpv-2.dll` (and any companion `.dll`/`.so`/`.dylib` files) to confirm zero GPL or nonfree markers (`libx264`, `x264_encoder_open`, `libx265`, `x265_encoder_open`, `--enable-gpl`, `--enable-nonfree`, `-Dgpl=true`, `This build of mpv is licensed under the GPL`) prior to packing `DialbirdDesktop.msix`.
- Full licence texts and third-party notices (`LGPL-2.1.txt`, `LGPL-3.0.txt`, `LGPL-3.0-GPL-reference.txt` per LGPL v3.0 Section 4(b) for `--enable-version3` FFmpeg components, `Apache-2.0.txt`, `OFL-IBM-Plex-Sans.txt`, `THIRD-PARTY-NOTICES.txt` covering `libmpv`/`libplacebo` LGPL-2.1+, FFmpeg LGPL-3.0+, `libass` ISC, Skia BSD-3-Clause, Unicode/ICU, and OpenJDK 17 `GPL-2.0-with-classpath-exception`) are shipped both inside the application's Settings -> Open-Source Licenses viewer and on disk in the package `licenses\` directory with zero GPL-3.0 runtime components.

## 4. Media Keys & Shell Integration Scope (Decision A4)
- Focused playback responds directly to keyboard shortcuts (`Space`, `F11`, `G`, `M`, Arrows, `Ch+/-`) via AWT/Compose dispatch, and handles hardware media virtual keys (`VK_MEDIA_PLAY_PAUSE`, `VK_MEDIA_STOP`, `VK_MEDIA_NEXT_TRACK`, `VK_MEDIA_PREV_TRACK`) via an in-process, thread-local Win32 `WH_KEYBOARD` hook (`Win32MediaKeyHook`) scoped exclusively to Dialbird's AWT thread while a Dialbird window has focus (never a global `WH_KEYBOARD_LL` hook).
- Dialbird never spawns `powershell.exe` or `csc.exe` for runtime SMTC/C# compilation. Taskbar playback/download/DVR progress (`ITaskbarList3`) runs strictly in-process via JNA COM on a dedicated STA thread.

## 5. Signing & Store Partner Center Submission Checklist
1. **Direct Distribution (MSIX + Portable ZIP):** Pass either `-AzureSigningDlibPath` + `-AzureSigningMetadataPath` (Azure Artifact Signing, RFC 3161 timestamped via `http://timestamp.acs.microsoft.com`) or `-CertThumbprint` (USB HSM token / Windows Cert Store, RFC 3161 timestamped via `http://timestamp.digicert.com`) to `windows\scripts\build-msix.ps1`. The script automatically syncs `<Identity Publisher>` from the certificate `Subject`, pre-signs `DialbirdDesktop.exe` and `dialbird-dvr-agent.exe` before packing both `-OutputPortableZipPath` and the `.msix`, and timestamps every signature.
2. **Microsoft Store:** Replace `Publisher="CN=DialbirdDev"` in `windows/packaging/AppxManifest.xml` (or pass `-Publisher` to `build-msix.ps1`) with your assigned Partner Center `CN=...` identity before uploading. Upload the unsigned or Partner-signed `.msix` / `.msixupload` (do not submit with an untrusted test self-signed cert; Partner Center re-signs Store packages).
3. Run the Windows App Certification Kit (`appcert.exe`) locally on a developer machine where WACK is installed prior to final Partner Center submission.
