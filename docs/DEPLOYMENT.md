# Dialbird — Build, Verification & Play Store Deployment (`v2.4.0`)

**Dialbird** (`com.dialbird.app`) is built, unit-tested, strictly linted, and signed **100% locally on Windows** for Google Play Store distribution (`.aab`) and local Android TV / Google TV / Mobile sideloading (`.apk`).

---

## 1. Local Windows Toolchain Prerequisites

- **JDK**: Eclipse Temurin JDK 17 (`%LOCALAPPDATA%\Android\Tools\jdk17` or compatible JDK 17)
- **Gradle**: `8.11.1` (`%LOCALAPPDATA%\Android\Tools\gradle-8.11.1`)
- **Android SDK (`%LOCALAPPDATA%\Android\Sdk`)**:
  - `platforms;android-36`
  - `build-tools;35.0.0` (or newer)
  - `platform-tools` (`adb.exe`)
  - `cmdline-tools;latest` (`apkanalyzer.bat`)
- **Play Store Upload Keystore** *(stored strictly outside the Git repository)*:
  - Discovered by `android/app/build.gradle.kts` in priority order:
    1. `DIALBIRD_KEYSTORE_PROPS` environment variable
    2. `release.keystore.props` entry in `android/local.properties`
    3. Default path: `%USERPROFILE%\.dialbird-playstore-keystore\keystore.properties` (RSA-4096 upload key)
  - Never commit `.jks`, `.keystore`, `keystore.properties`, `local.properties`, or `dist/*.apk` / `dist/*.aab` binaries to Git (excluded in `.gitignore`).

---

## 2. Building & Verifying Locally (`build-local.ps1`)

From the repository root:

```powershell
powershell -ExecutionPolicy Bypass -File .\android\build-local.ps1
```

What [`android/build-local.ps1`](../android/build-local.ps1) does automatically:
1. Maps a temporary `subst` drive (`Z:`) if the parent workspace path contains commas (avoiding a KSP option-parsing issue with commas in directory paths), and cleans up the mapping on exit.
2. Configures Java 17, Android SDK 36, and Gradle JVM memory settings.
3. Executes Gradle verification & packaging tasks:
   - `testDebugUnitTest` & `testReleaseUnitTest` (JUnit4 suite covering 7-language string/plural parity, transport/secret security, Auto-DVR rules, SMB LAN validation, sports matchers, streaming parsers, backup v4, and player/Multi-View policies)
   - `lintRelease` (`targetSdk = 36` with strict errors on `MissingTranslation`, `ExtraTranslation`, `StringFormatMatches`, `StringFormatCount`, and `RtlHardcoded`)
   - `assembleRelease` (R8-minified, dual-ABI `arm64-v8a` + `armeabi-v7a` universal APK)
   - `bundleRelease` (signed Google Play App Bundle with `SYMBOL_TABLE` native debug symbols and `enableSplit = false` for all 7 locales)
4. Runs binary, alignment, locale, and cryptographic verification gates:
   - `apksigner verify --verbose --print-certs` (APK Signature Scheme v3, RSA-4096)
   - `zipalign -c -P 16 4` (16 KiB zip alignment)
   - Dual-ABI 16 KiB ELF `PT_LOAD >= 0x4000` & uncompressed `STORED` `.so` verification (`libandroidx.graphics.path.so`, `libffmpegJNI.so`)
   - `aapt2 dump badging` confirming `com.dialbird.app`, `versionCode='240'`, `versionName='2.4.0'`, `targetSdkVersion:'36'`, and strictly the 7 supported locales
   - `jarsigner -verify -verbose -certs` and `BUNDLE-METADATA` inspection on the signed `.aab`
5. Publishes the verified release artifacts to `dist/`:
   - `dist/Dialbird-2.4.0.aab` (or `dist/dialbird-release.aab` via `build-local.ps1`)
   - `dist/Dialbird-2.4.0.apk` (or `dist/dialbird-release.apk` via `build-local.ps1`)

---

## 3. Google Play Console Release Workflow

1. Confirm `privacy_policy_url` (`https://dialbird.app/privacy`) and `feedback_endpoint_url` (`https://dialbird.app/api/feedback`) in `android/app/src/main/res/values/strings.xml` match your live Dialbird endpoints (customization instructions are in [docs/PLAY_STORE_SUBMISSION.md](PLAY_STORE_SUBMISSION.md#5-customizing-privacy_policy_url--feedback_endpoint_url)).
2. Run `.\android\build-local.ps1` and confirm all unit tests, strict Lint, signature, 16 KiB ELF alignment, locale filter, and debug-symbol checks pass with 0 errors.
3. Upload `dist/Dialbird-2.4.0.aab` in **Google Play Console** (`Internal testing` → `Closed testing` → `Production`):
   - Enable **Google Play App Signing** using your local RSA-4096 upload key.
   - Opt into the **Android TV** form factor and paste the store listing, Bring-Your-Own-Playlist disclaimer, Data Safety mapping, IARC responses, and foreground service declarations from [docs/PLAY_STORE_SUBMISSION.md](PLAY_STORE_SUBMISSION.md).

---

## 4. Local Device Testing via ADB (APK)

When an Android TV, Google TV, tablet, or phone is connected via USB or wireless ADB debugging:

```powershell
# Verify device connection
adb devices

# Connect wirelessly if needed (replace with your device's LAN IP)
adb connect <DEVICE_IP>:5555

# Install or upgrade release APK cleanly
adb install -r .\dist\Dialbird-2.4.0.apk

# Launch Dialbird
adb shell monkey -p com.dialbird.app -c android.intent.category.LAUNCHER 1
```

### Post-Install Smoke Checklist
1. **Onboarding & Localization:** Confirm Step 0 renders cleanly on 1080p TV and mobile, test switching among the 7 languages (including Arabic RTL with Western `0–9` numerals), choose local markets/leagues/teams, and connect an **M3U**, **Xtream Codes** (with optional XMLTV override), or **Stalker Portal** source (directly or via encrypted LAN QR pairing).
2. **Playback & HDR Stats:** Verify Live TV zapping, Auto Frame Rate, captions, **Stats for Nerds** HDR badge (`Dolby Vision` / `HDR10+` / `HDR10` / `HLG` / `SDR`), Continue Watching resume + `0.75x–2.0x` playback speed, and Multi-View (when source connections and hardware decoders allow).
3. **DVR, Auto-DVR & NAS:** On Android 12+, allow **Alarms and reminders** when prompted; verify live capture, Chase-Play, a recurring **Auto-Record** rule, external SAF folder or **LAN SMB2/SMB3 NAS** connection probe (`Test Connection`), and playback/seeking from **Recordings**.
4. **Reminders & Parental Controls:** Set a broadcast reminder and verify notification deep-link tuning; configure a PIN (and optional Biometric unlock) in **Settings → Parental controls** to verify restricted channel/replay locking.
