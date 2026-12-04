# Dialbird Windows Desktop — Microsoft Store & MSIX Certification Notes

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
- Dialbird ships strictly LGPL builds (`zhongfly/mpv-winbuild` with `-Dgpl=false`) dynamically linked as `libmpv-2.dll` next to the packaged launcher.
- `windows/scripts/build-msix.ps1` verifies the staged `libmpv-2.dll` contains no GPL-only encoder/library symbols (`x264`, `x265`, `libx264`, `libx265`, `mpv-gpl`) prior to packing `DialbirdDesktop.msix`.
- Full LGPL v2.1 text and third-party notices (`LGPL-2.1.txt`, `THIRD-PARTY-NOTICES.txt`) are shipped both inside the application's Settings -> Open-Source Licenses viewer and on disk in the package `licenses\` directory.

## 4. Media Keys / SMTC Scope
- Focused playback responds directly to keyboard shortcuts (`Space`, `F11`, `G`, `M`, Arrows, `Ch+/-`) and Windows media virtual keys (`VK_MEDIA_PLAY_PAUSE`, `VK_MEDIA_STOP`, `VK_MEDIA_NEXT_TRACK`, `VK_MEDIA_PREV_TRACK`) via AWT/Compose dispatch without fragile native WndProc subclassing or non-Store hooks.

## 5. Store Partner Center Submission Checklist
1. Replace `Publisher="CN=DialbirdDev"` in `AppxManifest.xml` (or pass `-Publisher` to `build-msix.ps1`) with your assigned Partner Center `CN=...` identity before uploading.
2. Upload the unsigned or Partner-signed `.msix` / `.msixupload` built by `windows\scripts\build-msix.ps1` (do not submit with an untrusted test self-signed cert to Partner Center; Partner Center re-signs Store packages).
3. Run the Windows App Certification Kit (`appcert.exe`) locally on a developer machine where WACK is installed prior to final Partner Center submission.
