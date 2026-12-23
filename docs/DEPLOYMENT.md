# Dialbird Build, Verification & Release Deployment (`v3.6.5`)

**Dialbird** (`com.dialbird.app`, `versionCode = 365`, `versionName = "3.6.5"`, Windows MSIX `3.6.5.0`, Apple `3.6.5` / `365`, Room schema `v17`) is built, tested, and published via **GitHub Actions & GitHub Releases** (`https://github.com/ndkjahgagh/dialbird/releases`), with local signed builds on Windows for Google Play (`.aab`/`.apk`) and Windows Desktop (`DialbirdDesktop-*.zip` / `DialbirdDesktop.msix`).

- **Android Dual Engine (Zero GPL):** `Media3 ExoPlayer` (`1.11.1`) primary engine + Apache-2.0 Media3 FFmpeg audio decoder JNI (`libffmpegJNI.so`, dynamically linked against LGPL-3.0 FFmpeg `9.0.1`) + LGPL-2.1+ `libmpv` (`0.41.0`) compatibility engine + `#KODIPROP` Widevine/ClearKey DRM + `LoudnessEnhancer` `100%–200%` audio gain.
- **Cross-Platform Parity (Unified 7 Languages: `en`, `es`, `fr`, `pt-BR`, `zh-CN`, `hi`, `ar`):** Includes EPG-less manual catch-up + diagnostics, Household Profiles & Kids Mode, Plex & Jellyfin libraries with `MediaSegments` Intro/Outro skip, Offline VOD Downloads, opt-in user-key TMDB metadata, and 100% user-owned encrypted sync over **SMB NAS or WebDAV**.

---

## 1. Local Windows Toolchain Prerequisites

- **JDK**: Eclipse Temurin JDK 17 (`%LOCALAPPDATA%\Android\Tools\jdk17` or any JDK 17 via `JAVA_HOME`).
- **Gradle**: use the checked-in **Gradle wrapper** (`android/gradlew`, `android/gradlew.bat`). It is pinned to Gradle `9.9.4` with a verified `distributionSha256Sum`, so no separate Gradle install is needed.
  - `build-local.ps1` falls back to `%LOCALAPPDATA%\Android\Tools\gradle-9.9.4` or a `gradle` on `PATH` only if the wrapper is missing.
- **Android SDK (`%LOCALAPPDATA%\Android\Sdk`)**:
  - `platforms;android-37.2`
  - `build-tools;37.0.0` for both the Gradle build and local artifact verification
  - `platform-tools` (`adb.exe`)
  - `cmdline-tools;latest` (`apkanalyzer.bat`)
  - `ndk;30.0.16248370` (side-by-side NDK used by `build-local.ps1` for `llvm-strip`/`llvm-objcopy`/`llvm-readelf` verification of ARMv7 symbol tables and GNU build IDs)
- **Play Store Upload Keystore** *(stored outside the Git repository; needed only for release packaging and signing)*:
  - `android/app/build.gradle.kts` looks for it in this order:
    1. the `DIALBIRD_KEYSTORE_PROPS` environment variable;
    2. a `release.keystore.props` entry in `android/local.properties`;
    3. the default path, `%USERPROFILE%\.dialbird-playstore-keystore\keystore.properties` (RSA-4096 upload key).
  - **What the keystore gate covers:** only the tasks that package or sign a shippable artifact, meaning `assembleRelease`, `bundleRelease`, `packageRelease`, `packageReleaseBundle`, `packageReleaseUniversalApk`, `signReleaseBundle`, `validateSigningRelease` and other `sign*Release*` tasks. `lintRelease`, `testReleaseUnitTest` and R8 run without it.
  - Never commit `.jks`, `.keystore`, `keystore.properties`, `local.properties`, or the `dist/*.apk` / `dist/*.aab` binaries. All of them are excluded in `.gitignore`.

### Comma paths and `subst`

KSP cannot parse a project path that contains commas, and `cmd.exe` also treats commas as argument separators.
- **Scripted builds:** `build-local.ps1` handles this for you. It maps a free drive letter with `subst`, runs the wrapper from that drive, and removes the mapping on exit.
- **Manual Gradle runs** (for example while developing), map a drive yourself:

```powershell
subst W: "C:\path\with, commas\dialbird"
```

```bash
# Git Bash
cd /w/android && JAVA_HOME="$LOCALAPPDATA/Android/Tools/jdk17" ./gradlew --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

```powershell
# PowerShell / cmd
W:
cd \android
.\gradlew.bat --no-daemon :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Remove the mapping with `subst W: /D` when finished.

---

## 2. Building & Verifying a Release Locally (`build-local.ps1`)

From the repository root:

```powershell
powershell -ExecutionPolicy Bypass -File .\android\build-local.ps1          # full run
powershell -ExecutionPolicy Bypass -File .\android\build-local.ps1 -Clean   # clean first
powershell -ExecutionPolicy Bypass -File .\android\build-local.ps1 -SkipTests
```

What [`android/build-local.ps1`](../android/build-local.ps1) does:
1. **[1/4] Toolchain check.** Resolves JDK 17, Android SDK 37.2, the build-tools and the Gradle wrapper.
2. **[2/4] Gradle.** Runs from the comma-free `subst` drive (`--no-daemon --max-workers=2`):
   - all 8 module unit test suites (`:core-model:jvmTest`, `:core-player-api:jvmTest`, `:core-data:jvmTest`, `:core-vm:jvmTest`, `:shared-ui:jvmTest`, `:dvr-agent:test`, `:app-desktop:test`, `:app:testReleaseUnitTest`) — skipped with `-SkipTests`;
   - all 4 module lint suites (`:core-data:lint`, `:core-vm:lint`, `:shared-ui:lint`, `:app:lintRelease`), with strict errors on `MissingTranslation`, `ExtraTranslation`, `StringFormatMatches`, `StringFormatCount` and `RtlHardcoded`;
   - `assembleRelease`, which builds an R8-minified universal APK for `arm64-v8a` + `armeabi-v7a`;
   - `bundleRelease`, which builds the signed App Bundle with `SYMBOL_TABLE` native debug symbols and `enableSplit = false` for all 7 unified locales (`en`, `es`, `fr`, `pt-BR`, `zh-CN`, `hi`, `ar`).
3. **[3/4] Binary and signing gates:**
   - `apksigner verify --print-certs`, with a check of the signer SHA-256;
   - `zipalign -c -P 16 4` (16 KiB alignment);
   - `aapt2 dump configurations`, verifying `localeFilters` stripped all dropped locales and retained only the unified 7 locales;
   - `apkanalyzer manifest print`, which checks:
     - the package is `com.dialbird.app` and `targetSdkVersion` is at least `36`, and it reports the `versionCode` and `versionName` (`365` / `3.6.5`);
     - the required permissions (`SCHEDULE_EXACT_ALARM`, `FOREGROUND_SERVICE_SPECIAL_USE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `FOREGROUND_SERVICE_DATA_SYNC` (offline downloads via `VodDownloadService`), `RECEIVE_BOOT_COMPLETED`) are present;
     - forbidden permissions such as `USE_EXACT_ALARM`, `SYSTEM_ALERT_WINDOW` and `AD_ID` are absent;
     - no `<uses-feature>` is marked as required (one would block TV installs);
   - `jarsigner` and `keytool` verification that the AAB signer matches the APK signer, plus AAB verification of `BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` and `SYMBOL_TABLE` native `.sym` debug symbols for `arm64-v8a` and `armeabi-v7a`;
   - ELF `PT_LOAD` alignment of at least 16 KiB with congruent file offsets and virtual addresses on ARM64 and ARMv7, uncompressed (`STORED`) `.so`, absence of unused `x86`/`x86_64` ABIs in release, required LGPL-2.1/LGPL-3.0/`LGPL-3.0-GPL-reference.txt` license assets (zero `GPL-3.0.txt`), and 8-marker zero-GPL/nonfree binary checks for both ABIs. The AAB and per-ABI APK native files must match the universal APK byte for byte. Rebuild the five project ARMv7 libraries on Linux with `android/scripts/rebuild-armv7-runtime.sh`, the pinned source commits, Cargo lockfile and NDK 30.0.16248370. Each JNI input retains its linker symbol table. The gate checks each stripped runtime and its AAB symbol table against the corresponding NDK output and verifies their GNU build IDs.
   - Run the ARMv7 rebuild on a filesystem that supports atomic directory exchange. Under WSL, use a checkout or output directory on its native Linux filesystem. The rebuild checks its destination before compiling.
4. **[3b/4] Per-ABI APKs.** Builds `assembleRelease -PdialbirdAbiSplits=true` and verifies each per-ABI APK's signer and alignment.
5. **[4/4] Publish to `dist/`:**
   - `dist/dialbird-release.aab` and `dist/Dialbird-3.6.5.aab`
   - `dist/dialbird-release.apk` and `dist/Dialbird-3.6.5.apk` (universal)
   - `dist/dialbird-release-arm64-v8a.apk` and `dist/dialbird-release-armeabi-v7a.apk`

### Inspecting the signed media payloads

Both [`android/build-local.ps1`](../android/build-local.ps1) and [`windows/scripts/build-msix.ps1`](../windows/scripts/build-msix.ps1) verify staged archives, nested JARs, Compose `.cvr`, licenses, and seed exclusion before publishing. The Android build requires Python 3 and runs both verifiers. The MSIX build runs the PowerShell verifier and also runs the Python verifier when available. You can run the Python verifier independently from the repository root after either package build:

```text
python android/scripts/verify-release-media.py dist/dialbird-release.apk dist/dialbird-release-arm64-v8a.apk dist/dialbird-release-armeabi-v7a.apk dist/dialbird-release.aab windows/dist/DialbirdDesktop.msix
```

The verifier opens nested runtime JARs, inspects native libraries for prohibited encoder and build markers, verifies standard builds contain no `dialbird_custom_seed.json`, and decodes localized Compose values before checking for obsolete engine branding. It reports individual H.264 decoder metadata strings and container format tags. A new codec string or a known string in an unexpected library fails the check. License notices and CI checks retain the component names they document. The bundled OpenJDK runtime carries its own GPLv2 Classpath Exception notice.

### Windows LGPL companion source archive & MSIX release gate

Every public Windows release publishes a companion LGPL corresponding-source archive (`DialbirdDesktop-<version>-windows-x86_64-lgpl-sources.zip`) alongside `DialbirdDesktop-<version>-windows-x86_64-portable.zip` / `DialbirdDesktop.msix` on `https://github.com/ndkjahgagh/dialbird/releases`.

- [`WINDOWS-NATIVE-INVENTORY.json`](../android/app-desktop/src/main/resources/licenses/WINDOWS-NATIVE-INVENTORY.json) pins the exact `libmpv-2.dll` size and SHA-256 digest, the `zhongfly/mpv-winbuild` LGPL build tag (`-Dgpl=false`), the embedded LGPL component versions/revisions (`libmpv`, `ffmpeg`, `libplacebo`, `libbluray`, `libudfread`, `fribidi`, `lame`, `libssh`, `libsoxr`, `libiconv`), and all 15 required companion `MANIFEST.json` source archives.
- When building a public Windows MSIX or Portable ZIP release, pass `-RequireReleaseSourceMaterials` together with `-ReleaseSourceMaterialsZip`, `-ReleaseSourceMaterialsSha256`, and `-ReleaseSourceUrl` to [`windows/scripts/build-msix.ps1`](../windows/scripts/build-msix.ps1). Before `makeappx.exe` packs the layout, `build-msix.ps1` runs [`windows/scripts/verify_windows_lgpl_release.py`](../windows/scripts/verify_windows_lgpl_release.py) (`--verify-local` and `--verify-materials`) to verify `libmpv-2.dll`, `THIRD-PARTY-NOTICES.txt`, and every source tarball in `MANIFEST.json`, writes `licenses/WINDOWS-NATIVE-SOURCE-OFFER.txt` into the layout, and re-verifies the signed MSIX (`--msix` + `--require-msix-offer`) before atomic promotion:

```powershell
powershell -ExecutionPolicy Bypass -File .\windows\scripts\build-msix.ps1 `
  -Version 3.6.5.0 `
  -CertPfxPath C:\path\to\release-signing.pfx `
  -RequireReleaseSourceMaterials `
  -ReleaseSourceMaterialsZip .\windows\dist\DialbirdDesktop-3.6.5-windows-x86_64-lgpl-sources.zip `
  -ReleaseSourceMaterialsSha256 <64-hex-sha256> `
  -ReleaseSourceUrl https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.5/DialbirdDesktop-3.6.5-windows-x86_64-lgpl-sources.zip
```

- You can also run the Windows LGPL verifier standalone (locally with `windows/.tools/mpv-lgpl/libmpv-2.dll`, or in source-only CI with `--allow-missing-dll`):

```text
python windows/scripts/verify_windows_lgpl_release.py --verify-local
python windows/scripts/verify_windows_lgpl_release.py --verify-materials windows/dist/DialbirdDesktop-3.6.5-windows-x86_64-lgpl-sources.zip --expected-sha256 <64-hex-sha256> --source-url https://github.com/ndkjahgagh/dialbird/releases/download/v3.6.5/DialbirdDesktop-3.6.5-windows-x86_64-lgpl-sources.zip --app-version 3.6.5 --msix windows/dist/DialbirdDesktop.msix --require-msix-offer
```

### Continuous Integration

[`.github/workflows/android.yml`](../.github/workflows/android.yml) runs on every push, pull request, and manual dispatch.
- The `build` job uses Ubuntu, Temurin JDK 17, SDK 37.2 and `gradle/actions/setup-gradle` (pinned by commit SHA, which also validates `gradle-wrapper.jar`).
- It runs the fail-closed credential leak guard and LGPL compliance & 7-locale parity guard (`GPL-3.0.txt` absence, LGPL-2.1/LGPL-3.0/`LGPL-3.0-GPL-reference.txt` license assets, AAR/JNI `.so` 8-marker zero-GPL/nonfree scan, zero `jniLibs/x86`), followed by all 8 module unit test suites (`:core-model:jvmTest`, `:core-player-api:jvmTest`, `:core-data:jvmTest`, `:core-vm:jvmTest`, `:shared-ui:jvmTest`, `:dvr-agent:test`, `:app-desktop:test`, `:app:testReleaseUnitTest`), 4 module lints (`:core-data:lint`, `:core-vm:lint`, `:shared-ui:lint`, `:app:lintRelease`), `:app:assembleDebug`, `:app:compileDebugAndroidTestKotlin`, and `:app:minifyReleaseWithR8`.
- The `windows-desktop-test` job runs `:core-data:jvmTest`, `:core-vm:jvmTest`, `:dvr-agent:test`, and `:app-desktop:test` on `windows-latest`.
- No signing secrets are required.
- Test and lint reports are uploaded as an artifact when a job fails.

### Optional live Dispatcharr smoke test

`DispatcharrLiveSmokeTest` is skipped unless you point it at a real server:

```bash
DIALBIRD_DISPATCHARR_URL=http://192.168.1.50:9191 ./gradlew --no-daemon :app:testDebugUnitTest --tests '*DispatcharrLiveSmokeTest*'
```

Optional settings: `DIALBIRD_DISPATCHARR_PROFILE`, `DIALBIRD_DISPATCHARR_USER` and `DIALBIRD_DISPATCHARR_PASS`. The test reads each from a system property or an environment variable; use environment variables with Gradle, because `gradlew -D...` does not forward system properties to the unit-test JVM.

---

## 3. Google Play Console Release Workflow

1. **Check the two service URLs.** In `android/shared-ui/src/commonMain/composeResources/values/strings.xml`, confirm that `privacy_policy_url` (`https://dialbird.app/privacy`) and `feedback_endpoint_url` (`https://dialbird.app/api/feedback`) match your live Dialbird endpoints. To change them, see [PLAY_STORE_SUBMISSION.md](PLAY_STORE_SUBMISSION.md#5-customizing-privacy_policy_url--feedback_endpoint_url).
2. **Build.** Run `.\android\build-local.ps1` and confirm that the unit tests, lint, signature, 16 KiB ELF alignment, locale filter and debug-symbol checks all pass.
3. **Upload.** In **Google Play Console**, upload `dist/Dialbird-3.6.5.aab` and move it through `Internal testing` → `Closed testing` → `Production`.
4. **Configure the listing:**
   - Enable **Google Play App Signing** with your RSA-4096 upload key.
   - Opt into the **Android TV** form factor.
   - Paste the store listing, the Bring-Your-Own-Playlist disclaimer, the Data Safety mapping, the IARC responses, and the foreground service declarations from [PLAY_STORE_SUBMISSION.md](PLAY_STORE_SUBMISSION.md).

---

## 4. Local Device Testing via ADB (APK)

When an Android TV, Google TV, tablet, or phone is connected through USB or wireless ADB debugging:

```powershell
# Verify device connection
adb devices

# Connect wirelessly if needed (replace with your device's LAN IP)
adb connect <DEVICE_IP>:5555

# Install or upgrade the release APK
adb install -r .\dist\Dialbird-3.6.5.apk

# Launch Dialbird
adb shell monkey -p com.dialbird.app -c android.intent.category.LAUNCHER 1
```

### Post-Install Smoke Checklist
1. **Onboarding & Localization:**
   - On both a 1080p TV and a phone, confirm Step 0 renders cleanly.
   - Switch among the 7 languages, including Arabic RTL with Western `0–9` numerals.
   - Choose local markets, leagues and teams.
   - Connect a source, either directly or through encrypted LAN QR pairing: **M3U**, **Xtream Codes** (with optional XMLTV override), **Stalker Portal**, **HDHomeRun**, or **Dispatcharr**.
2. **Dispatcharr (if available):**
   - Run **Test connection** and confirm the version, tuner and channel counts.
   - After syncing, confirm that numbers, names, groups and logos match Dispatcharr.
   - Rename a channel in Dispatcharr and confirm Dialbird picks up the change within about 5 minutes while in the foreground.
   - Details: [DISPATCHARR.md](DISPATCHARR.md).
3. **Playback & HDR Stats:**
   - Live TV zapping and Auto Frame Rate.
   - Captions.
   - The **Stats for Nerds** HDR badge.
   - Continue Watching resume and `0.75x–2.0x` playback speed.
   - Multi-View, where source connections and hardware decoders allow it.
   - On a phone, background live audio with system media controls.
4. **On-Demand:** Enable **IPTV Movies & Series (VOD)** in Settings and browse provider VOD. Optionally, sign in to a Jellyfin server.
5. **DVR, Auto-DVR & NAS:**
   - On Android 12+, allow **Alarms and reminders** when prompted.
   - Verify a live capture and Chase-Play.
   - Create a recurring **Auto-Record** rule.
   - Run the connection probe (`Test Connection`) for an external SAF folder or a **LAN SMB2/SMB3 NAS**.
   - Play and seek a recording from **Recordings**.
6. **Reminders & Parental Controls:**
   - Set a broadcast reminder and verify that its notification deep-link tunes the channel.
   - In **Settings → Parental controls**, configure a PIN (and optionally biometric unlock), then verify that restricted channels and replays are locked.
