# Dialbird Build, Verification & Play Store Deployment (`v3.1.0`)

**Dialbird** (`com.dialbird.app`, `versionCode = 310`, `versionName = "3.1.0"`) is built, unit-tested, linted, and signed **locally on Windows** for Google Play Store distribution (`.aab`) and for sideloading onto Android TV, Google TV, and phones (`.apk`). GitHub Actions CI runs the non-release checks on every push.

---

## 1. Local Windows Toolchain Prerequisites

- **JDK**: Eclipse Temurin JDK 17 (`%LOCALAPPDATA%\Android\Tools\jdk17` or any JDK 17 via `JAVA_HOME`).
- **Gradle**: use the checked-in **Gradle wrapper** (`android/gradlew`, `android/gradlew.bat`). It is pinned to Gradle `8.11.1` with a verified `distributionSha256Sum`, so no separate Gradle install is needed.
  - `build-local.ps1` falls back to `%LOCALAPPDATA%\Android\Tools\gradle-8.11.1` or a `gradle` on `PATH` only if the wrapper is missing.
- **Android SDK (`%LOCALAPPDATA%\Android\Sdk`)**:
  - `platforms;android-36`
  - `build-tools;35.0.0` (or newer)
  - `platform-tools` (`adb.exe`)
  - `cmdline-tools;latest` (`apkanalyzer.bat`)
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
cd /w/android && JAVA_HOME="$LOCALAPPDATA/Android/Tools/jdk17" ./gradlew --no-daemon testDebugUnitTest lintDebug assembleDebug
```

```powershell
# PowerShell / cmd
W:
cd \android
.\gradlew.bat --no-daemon testDebugUnitTest lintDebug assembleDebug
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
1. **[1/4] Toolchain check.** Resolves JDK 17, Android SDK 36, the build-tools and the Gradle wrapper.
2. **[2/4] Gradle.** Runs from the comma-free `subst` drive:
   - `testReleaseUnitTest` (skipped with `-SkipTests`), the JUnit4 suite;
   - `lintRelease`, with strict errors on `MissingTranslation`, `ExtraTranslation`, `StringFormatMatches`, `StringFormatCount` and `RtlHardcoded`;
   - `assembleRelease`, which builds an R8-minified universal APK for `arm64-v8a` + `armeabi-v7a`;
   - `bundleRelease`, which builds the signed App Bundle with `SYMBOL_TABLE` native debug symbols and `enableSplit = false` for all 7 locales.
3. **[3/4] Binary and signing gates:**
   - `apksigner verify --print-certs`, with a check of the signer SHA-256;
   - `zipalign -c -P 16 4` (16 KiB alignment);
   - `apkanalyzer manifest print`, which checks:
     - the package is `com.dialbird.app` and `targetSdkVersion` is at least `36`, and it reports the `versionCode` and `versionName` (`310` / `3.1.0`);
     - the required permissions (`SCHEDULE_EXACT_ALARM`, `FOREGROUND_SERVICE_SPECIAL_USE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `RECEIVE_BOOT_COMPLETED`) are present;
     - forbidden permissions such as `USE_EXACT_ALARM`, `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE_DATA_SYNC` and `AD_ID` are absent;
     - no `<uses-feature>` is marked as required (one would block TV installs);
   - `jarsigner` and `keytool` verification that the AAB signer matches the APK signer;
   - 16 KiB ELF `PT_LOAD` alignment and uncompressed (`STORED`) `.so` checks for both ABIs.
4. **[3b/4] Per-ABI APKs.** Builds `assembleRelease -PdialbirdAbiSplits=true` and verifies each per-ABI APK's signer and alignment.
5. **[4/4] Publish to `dist/`:**
   - `dist/dialbird-release.aab` and `dist/Dialbird-3.1.0.aab`
   - `dist/dialbird-release.apk` and `dist/Dialbird-3.1.0.apk` (universal)
   - `dist/dialbird-release-arm64-v8a.apk` and `dist/dialbird-release-armeabi-v7a.apk`

### Continuous Integration

[`.github/workflows/android.yml`](../.github/workflows/android.yml) runs on every push, pull request, and manual dispatch.
- It uses Ubuntu, Temurin JDK 17 and SDK 36, and `gradle/actions/setup-gradle` (which also validates `gradle-wrapper.jar`).
- It runs: `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:compileDebugAndroidTestKotlin`.
- No signing secrets are required.
- Test and lint reports are uploaded as an artifact when the job fails.

### Optional live Dispatcharr smoke test

`DispatcharrLiveSmokeTest` is skipped unless you point it at a real server:

```bash
DIALBIRD_DISPATCHARR_URL=http://192.168.1.50:9191 ./gradlew --no-daemon testDebugUnitTest --tests '*DispatcharrLiveSmokeTest*'
```

Optional settings: `DIALBIRD_DISPATCHARR_PROFILE`, `DIALBIRD_DISPATCHARR_USER` and `DIALBIRD_DISPATCHARR_PASS`. The test reads each from a system property or an environment variable; use environment variables with Gradle, because `gradlew -D...` does not forward system properties to the unit-test JVM.

---

## 3. Google Play Console Release Workflow

1. **Check the two service URLs.** In `android/app/src/main/res/values/strings.xml`, confirm that `privacy_policy_url` (`https://dialbird.app/privacy`) and `feedback_endpoint_url` (`https://dialbird.app/api/feedback`) match your live Dialbird endpoints. To change them, see [PLAY_STORE_SUBMISSION.md](PLAY_STORE_SUBMISSION.md#5-customizing-privacy_policy_url--feedback_endpoint_url).
2. **Build.** Run `.\android\build-local.ps1` and confirm that the unit tests, lint, signature, 16 KiB ELF alignment, locale filter and debug-symbol checks all pass.
3. **Upload.** In **Google Play Console**, upload `dist/Dialbird-3.1.0.aab` and move it through `Internal testing` → `Closed testing` → `Production`.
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
adb install -r .\dist\Dialbird-3.1.0.apk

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
