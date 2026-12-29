param(
    [switch]$SkipTests,
    [switch]$SkipReleaseLaunch,
    [string]$ReleaseDevice = $env:ANDROID_SERIAL,
    [switch]$SkipCiGuards,
    [switch]$Clean
)

$ErrorActionPreference = "Stop"

function Invoke-NativeChecked {
    param([scriptblock]$Block, [string]$FailMessage)
    $prev = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $output = & $Block 2>&1 | ForEach-Object { $_.ToString() }
        $rc = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
    }
    if ($rc -ne 0) {
        throw "$FailMessage (exit code $rc):`n$($output -join "`n")"
    }
    return $output
}

$AndroidDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$RepoDir = Split-Path -Parent $AndroidDir
function Get-CleanReleaseCommit {
    $dirty = Invoke-NativeChecked { git -C $RepoDir status --porcelain --untracked-files=normal } "Cannot verify release tree"
    if ($dirty) { throw "Refusing to publish from a dirty working tree. Commit or set aside outstanding changes first." }
    return (Invoke-NativeChecked { git -C $RepoDir rev-parse --verify HEAD } "Cannot resolve release commit")
}

function Test-StagedApkLaunch([string]$Apk) {
    $adb = Join-Path $SdkRoot "platform-tools\adb.exe"
    # Prefer a test emulator. A physical test device must be explicitly selected.
    $target = @("-e")
    if ($ReleaseDevice) { $target = @("-s", $ReleaseDevice) }
    $null = Invoke-NativeChecked { & $adb @target get-state } "Select a test device with -ReleaseDevice, start an emulator, or explicitly pass -SkipReleaseLaunch"
    $null = Invoke-NativeChecked { & $adb @target logcat -c } "Unable to reset the test device log"
    $installed = Invoke-NativeChecked { & $adb @target install -r $Apk } "Signed release APK install failed"
    if (-not ($installed -match "^Success")) { throw "Signed release APK install was not confirmed" }
    $started = Invoke-NativeChecked { & $adb @target shell am start -S -W -n com.dialbird.app/com.dialbird.app.MainActivity } "Release launch failed"
    if (-not ($started -match "^Status:\s*ok")) { throw "Release activity failed to start" }
    Start-Sleep -Seconds 5
    $running = Invoke-NativeChecked { & $adb @target shell pidof com.dialbird.app } "Release process exited during launch"
    if (-not $running) { throw "Release process exited during launch" }
    $events = Invoke-NativeChecked { & $adb @target logcat -d -v brief } "Unable to verify release launch"
    if ($events -match "FATAL EXCEPTION|java\.lang\.VerifyError|Fatal signal \d+|ANR in com\.dialbird\.app") {
        throw "Crash, hang or verification failure while testing the staged release APK"
    }
}

$releaseCommit = Get-CleanReleaseCommit
$DistDir = Join-Path $RepoDir "dist"
New-Item -ItemType Directory -Force -Path $DistDir | Out-Null

$ToolsRoot = Join-Path $env:LOCALAPPDATA "Android\Tools"
$SdkRoot = if ($env:ANDROID_HOME -and (Test-Path $env:ANDROID_HOME)) {
    $env:ANDROID_HOME
} else {
    Join-Path $env:LOCALAPPDATA "Android\Sdk"
}
$JdkHome = if ($env:JAVA_HOME -and (Test-Path "$($env:JAVA_HOME)\bin\java.exe")) {
    $env:JAVA_HOME
} else {
    Join-Path $ToolsRoot "jdk17"
}
# Prefer the checked-in Gradle wrapper (pinned to 9.9.4 with a verified distribution checksum);
# fall back to the locally installed Gradle 9.9.4, then to any gradle on PATH.
$UseWrapper = Test-Path (Join-Path $AndroidDir "gradlew.bat")
$GradleBat = Join-Path $ToolsRoot "gradle-9.9.4\bin\gradle.bat"
if ($UseWrapper) {
    $GradleBat = Join-Path $AndroidDir "gradlew.bat"
} elseif (-not (Test-Path $GradleBat)) {
    $GradleCmd = Get-Command gradle -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($GradleCmd) { $GradleBat = $GradleCmd.Source } else { throw "Neither gradlew.bat nor Gradle 9.9.4 found (looked for $GradleBat)" }
}
if (-not (Test-Path "$JdkHome\bin\java.exe")) { throw "JDK 17 not found at $JdkHome" }
if (-not (Test-Path "$SdkRoot\platforms\android-37.2")) { throw "Android SDK 37.2 not found at $SdkRoot" }

$LocalPropsPath = Join-Path $AndroidDir "local.properties"
$LocalKeystoreProps = $null
if (Test-Path $LocalPropsPath) {
    $propLine = Get-Content -Path $LocalPropsPath | Where-Object { $_ -match '^\s*release\.keystore\.props\s*=' } | Select-Object -First 1
    if ($propLine) {
        $rawVal = ($propLine -split '=', 2)[1].Trim()
        $LocalKeystoreProps = $rawVal.Replace('\:', ':').Replace('\\', '\')
    }
}
$KeystoreProps = if ($env:DIALBIRD_KEYSTORE_PROPS) {
    $env:DIALBIRD_KEYSTORE_PROPS
} elseif ($LocalKeystoreProps -and (Test-Path $LocalKeystoreProps)) {
    $LocalKeystoreProps
} else {
    Join-Path $env:USERPROFILE ".dialbird-playstore-keystore\keystore.properties"
}
if (-not (Test-Path $KeystoreProps)) {
    throw "Play Store upload keystore.properties missing at $KeystoreProps"
}

$ExpectedSignerSha256 = "bbb92e22c1e0532226ea4c56d18393571fe75d483e302727e054d3f1f6abd6fa"
if ($env:EXPECTED_SIGNER_SHA256) { $ExpectedSignerSha256 = $env:EXPECTED_SIGNER_SHA256.ToLowerInvariant() }

$BuildToolsDir = Join-Path $SdkRoot "build-tools\37.0.0"
if (-not (Test-Path -LiteralPath $BuildToolsDir -PathType Container)) { throw "Android SDK build-tools 37.0.0 missing at $BuildToolsDir" }

$env:JAVA_HOME = $JdkHome
$env:ANDROID_HOME = $SdkRoot
$env:ANDROID_SDK_ROOT = $SdkRoot
$env:DIALBIRD_KEYSTORE_PROPS = $KeystoreProps
$env:PATH = "$JdkHome\bin;$BuildToolsDir;$SdkRoot\cmdline-tools\latest\bin;$SdkRoot\platform-tools;$env:PATH"

$Apksigner = Join-Path $BuildToolsDir "apksigner.bat"
$Zipalign = Join-Path $BuildToolsDir "zipalign.exe"
$Aapt2 = Join-Path $BuildToolsDir "aapt2.exe"
$Apkanalyzer = Join-Path $SdkRoot "cmdline-tools\latest\bin\apkanalyzer.bat"
$Jarsigner = Join-Path $JdkHome "bin\jarsigner.exe"
$keyTool = Join-Path $JdkHome "bin\keytool.exe"
$ndkBin = Join-Path $SdkRoot "ndk\30.0.16248370\toolchains\llvm\prebuilt\windows-x86_64\bin"
foreach ($requiredTool in @($Apksigner, $Zipalign, $Aapt2, $Apkanalyzer, $Jarsigner, $keyTool, (Join-Path $ndkBin "llvm-strip.exe"), (Join-Path $ndkBin "llvm-objcopy.exe"), (Join-Path $ndkBin "llvm-readelf.exe"))) {
    if (-not (Test-Path -LiteralPath $requiredTool -PathType Leaf)) {
        throw "Required build/verification tool missing at $requiredTool (ensure Android SDK build-tools, cmdline-tools, JDK 17, and NDK 30.0.16248370 are installed)"
    }
}
. (Join-Path $AndroidDir "scripts\Publish-VerifiedRelease.ps1")
$PythonExe = Get-ReleasePython

Write-Host "[1/4] Checking local toolchain..."
$javaVerOut = Invoke-NativeChecked { & "$JdkHome\bin\java.exe" -version } "java -version failed"
$javaVerOut | Select-Object -First 2 | Write-Host
Write-Host "      JAVA_HOME=$JdkHome"
Write-Host "      ANDROID_HOME=$SdkRoot (build-tools=$(Split-Path -Leaf $BuildToolsDir))"
Write-Host "      KEYSTORE_PROPS=$KeystoreProps"

if (-not $SkipCiGuards) {
    $CiGuardsPy = Join-Path $AndroidDir "scripts\ci_guards.py"
    Write-Host "[1b/4] Running CI static (LGPL/version/7-locale XML parity) & repo-wide credential guards..."
    Push-Location $RepoDir
    try {
        Invoke-NativeChecked { & $PythonExe -B $CiGuardsPy static } "ci_guards.py static failed" | Write-Host
        Invoke-NativeChecked { & $PythonExe -B $CiGuardsPy credentials } "ci_guards.py credentials failed" | Write-Host
    } finally {
        Pop-Location
    }
}

$GradleTasks = @()
if ($Clean) { $GradleTasks += "clean" }
if (-not $SkipTests) {
    $GradleTasks += @(
        ":core-model:jvmTest",
        ":core-player-api:jvmTest",
        ":core-data:jvmTest",
        ":core-vm:jvmTest",
        ":shared-ui:jvmTest",
        ":dvr-agent:test",
        ":app-desktop:test",
        ":app:testReleaseUnitTest"
    )
}
$GradleTasks += @(
    ":core-data:lint",
    ":core-vm:lint",
    ":shared-ui:lint",
    ":app:lintRelease",
    ":app:assembleRelease",
    ":app:bundleRelease"
)

function Invoke-GradleInSubst {
    param(
        [string[]]$Tasks,
        [string]$FailureLabel
    )
    $substDrive = $null
    $workDir = $AndroidDir
    try {
        if ($AndroidDir.Contains(",")) {
            $usedLetters = [System.IO.DriveInfo]::GetDrives() | ForEach-Object { $_.Name.Substring(0, 1).ToUpperInvariant() }
            $freeLetter = @('Z', 'Y', 'X', 'W', 'V', 'U', 'T', 'S') | Where-Object { $_ -notin $usedLetters } | Select-Object -First 1
            if (-not $freeLetter) {
                throw "Build path '$AndroidDir' contains a comma, and no free drive letter (Z:-S:) is available for temporary subst mount."
            }
            $substDrive = "${freeLetter}:"
            [void](Invoke-NativeChecked { & cmd.exe /c "subst $substDrive ""$RepoDir""" } "subst $substDrive failed")
            $workDir = "$substDrive\android"
            Write-Host "      Mapped comma-free build root $substDrive -> $RepoDir"
        }
        Push-Location $workDir
        try {
            # Run the wrapper from the (possibly subst-mapped) comma-free directory: cmd.exe treats
            # commas as argument separators, which breaks gradlew.bat's %~dp0-derived APP_HOME.
            $gradleExe = if ($UseWrapper) { Join-Path $workDir "gradlew.bat" } else { $GradleBat }
            $prevPref = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            try {
                & $gradleExe --no-daemon --max-workers=2 @Tasks
                $rc = $LASTEXITCODE
            } finally {
                $ErrorActionPreference = $prevPref
            }
            if ($rc -ne 0) { throw "$FailureLabel (exit code $rc)" }
        } finally {
            Pop-Location
        }
    } finally {
        if ($substDrive) {
            & cmd.exe /c "subst $substDrive /D" 2>$null | Out-Null
        }
    }
}

if (-not [string]::IsNullOrWhiteSpace($env:ORG_GRADLE_PROJECT_dialbirdCustomSeedFile)) {
    throw "Refusing standard release build while ORG_GRADLE_PROJECT_dialbirdCustomSeedFile is set in the environment."
}
$customSeedAssetsPath = Join-Path $AndroidDir "app\build\generated\customSeedAssets"
if (Test-Path -LiteralPath $customSeedAssetsPath) {
    Remove-Item -LiteralPath $customSeedAssetsPath -Recurse -Force
}
foreach ($staleDir in @(
    (Join-Path $AndroidDir "app\build\outputs\apk\release"),
    (Join-Path $AndroidDir "app\build\outputs\bundle\release")
)) {
    if (Test-Path -LiteralPath $staleDir) {
        Get-ChildItem -LiteralPath $staleDir -File -ErrorAction SilentlyContinue |
            Where-Object { $_.Extension -in @(".apk", ".aab") -or $_.Name -eq "output-metadata.json" } |
            Remove-Item -Force
    }
}
# Personal Gradle properties must not turn standard releases into Fire previews or seeded builds.
$releaseVersion = (Select-String -LiteralPath (Join-Path $AndroidDir "gradle.properties") -Pattern '^dialbirdVersionName=(\S+)$').Matches.Groups[1].Value
$sourceName = "Dialbird-$releaseVersion-android-lgpl-sources.zip"
$sourceArchive = Join-Path $AndroidDir ".gradle\lgpl\$sourceName"
$offerAssets = Join-Path $AndroidDir ".gradle\lgpl\assets"
$sourceBuilder = Join-Path $AndroidDir "scripts\android_lgpl_sources.py"
Invoke-NativeChecked { & $PythonExe -B $sourceBuilder --build $offerAssets $sourceArchive } "Failed to build Android LGPL corresponding source" | Write-Host
$StandardReleaseFlags = @(
    "-PdialbirdReleaseSourceOffer=true",
    "-PdialbirdApi28Preview=false",
    "-PdialbirdCustomSeedFile=",
    "-PdialbirdAllowCustomSeedApk=false"
)
$GradleTasks += $StandardReleaseFlags + @("-PdialbirdAbiSplits=false")

Write-Host "[2/4] Running Gradle ($($GradleTasks -join ' '))..."
Invoke-GradleInSubst -Tasks $GradleTasks -FailureLabel "Gradle build failed"

$ApkOut = Join-Path $AndroidDir "app\build\outputs\apk\release\app-release.apk"
$AabOut = Join-Path $AndroidDir "app\build\outputs\bundle\release\app-release.aab"
if (-not (Test-Path $ApkOut)) { throw "Release APK not found at $ApkOut" }
if (-not (Test-Path $AabOut)) { throw "Release AAB not found at $AabOut" }

Write-Host "[3/4] Running APK + AAB binary, signer, 16KB ELF, and manifest verification gates..."

Write-Host "--- apksigner verify ---"
$signOut = Invoke-NativeChecked { & $Apksigner verify --print-certs --verbose $ApkOut } "apksigner verify failed"
$signOut | Write-Host
$actualSha = Get-ApkSignerSha256 -Lines $signOut
if ($ExpectedSignerSha256 -and $actualSha -ne $ExpectedSignerSha256) {
    throw "Signer SHA-256 mismatch! actual=$actualSha expected=$ExpectedSignerSha256"
}
Write-Host "Verified upload signer SHA-256 = $actualSha"

Write-Host "--- zipalign -c -P 16 4 ---"
[void](Invoke-NativeChecked { & $Zipalign -c -P 16 4 $ApkOut } "zipalign -c -P 16 4 failed")
Write-Host "zipalign -c -P 16 4 PASSED!"

Write-Host "--- apkanalyzer manifest check ---"
$manifestXml = Invoke-NativeChecked { & $Apkanalyzer manifest print $ApkOut } "apkanalyzer failed"
$manifestText = $manifestXml -join "`n"
$manifestXml | Select-String -Pattern 'package=|versionCode|versionName|LEANBACK_LAUNCHER|networkSecurityConfig|minSdkVersion|targetSdkVersion|supportsPictureInPicture|ACCESS_NETWORK_STATE|ACCESS_WIFI_STATE|usesCleartextTraffic|largeHeap|allowBackup' | Write-Host
[xml]$parsedManifest = $manifestText
$androidNamespace = "http://schemas.android.com/apk/res/android"
$manifestRoot = $parsedManifest.DocumentElement
$targetApi = [int]$manifestRoot.SelectSingleNode("uses-sdk").GetAttribute("targetSdkVersion", $androidNamespace)
if ($manifestRoot.GetAttribute("package") -ne "com.dialbird.app" -or $targetApi -lt 36) {
    throw "Unexpected release package or target SDK in the signed APK"
}
$manifestVersionName = $manifestRoot.GetAttribute("versionName", $androidNamespace)
$usesPermissions = @($manifestRoot.SelectNodes("uses-permission") | ForEach-Object { $_.GetAttribute("name", $androidNamespace) })
foreach ($required in @("SCHEDULE_EXACT_ALARM", "FOREGROUND_SERVICE_SPECIAL_USE", "FOREGROUND_SERVICE_MEDIA_PLAYBACK", "FOREGROUND_SERVICE_DATA_SYNC", "RECEIVE_BOOT_COMPLETED")) {
    if ("android.permission.$required" -notin $usesPermissions) { throw "Missing recording/playback permission: $required" }
}
foreach ($forbiddenPerm in @("USE_EXACT_ALARM", "SYSTEM_ALERT_WINDOW", "REQUEST_INSTALL_PACKAGES", "ACCESS_FINE_LOCATION", "NEARBY_WIFI_DEVICES")) {
    if ("android.permission.$forbiddenPerm" -in $usesPermissions) {
        throw "Forbidden Play Store / TV-blocking permission found in manifest: $forbiddenPerm"
    }
}
if ("com.google.android.gms.permission.AD_ID" -in $usesPermissions) {
    throw "Forbidden AD_ID permission found in merged manifest"
}
$requiredFeatures = @($manifestRoot.SelectNodes("uses-feature") | Where-Object {
    $req = $_.GetAttribute("required", $androidNamespace)
    $req -eq "" -or $req -eq "true"
} | ForEach-Object { $_.GetAttribute("name", $androidNamespace) })
if ($requiredFeatures.Count -gt 0) {
    throw "TV-blocking required <uses-feature> found in merged manifest: $($requiredFeatures -join ', ')"
}
foreach ($queryIntent in $manifestRoot.SelectNodes("queries/intent")) {
    $actions = @($queryIntent.SelectNodes("action"))
    if ($actions.Count -ne 1) {
        throw "Invalid <queries>/<intent> in merged manifest: expected exactly 1 <action>, found $($actions.Count)"
    }
    $dataNodes = @($queryIntent.SelectNodes("data"))
    if ($dataNodes.Count -gt 1) {
        throw "Invalid <queries>/<intent> in merged manifest: Android ParsingPackageUtils allows at most 1 <data> element per <queries>/<intent> (found $($dataNodes.Count))"
    }
    if ($dataNodes.Count -eq 1) {
        foreach ($forbiddenAttr in @("port", "path", "pathPrefix", "pathPattern", "pathSuffix", "pathAdvancedPattern")) {
            if ($dataNodes[0].HasAttribute($forbiddenAttr, $androidNamespace)) {
                throw "Invalid <queries>/<intent>/<data> in merged manifest: forbidden attribute android:$forbiddenAttr"
            }
        }
    }
}

Write-Host "--- jarsigner verify AAB ---"
$jarVerify = Invoke-NativeChecked { & $Jarsigner -verify -verbose -certs $AabOut } "jarsigner AAB verification failed"
$jarVerify | Select-String -Pattern "jar verified|CN=" | Select-Object -First 6 | Write-Host

$bundleCert = Invoke-NativeChecked { & $keyTool "-J-Duser.language=en" -printcert -jarfile $AabOut } "Could not read signed AAB certificate"
$bundleSha = $bundleCert | Select-String -Pattern "SHA256:\s*([A-Fa-f0-9:]+)" | Select-Object -First 1
if (-not $bundleSha -or $bundleSha.Matches[0].Groups[1].Value.Replace(":", "").ToLowerInvariant() -ne $actualSha) {
    throw "Release AAB signer does not match the verified APK signer"
}

Write-Host "--- Dual-ABI 16KB ELF PT_LOAD + ZIP STORED + LGPL native/license audit + 7-locale filter + DEX R8 + AAB symbols/mapping ---"
$aaptConfigs = Invoke-NativeChecked { & $Aapt2 dump configurations $ApkOut } "aapt2 dump configurations failed"
$droppedLocales = @("de", "el", "it", "ja", "ko", "nl", "pl", "ru", "sv", "tr", "uk")
$leakedLocales = @()
foreach ($cfg in $aaptConfigs) {
    $langToken = ($cfg.Trim() -split '-')[0].ToLowerInvariant()
    if ($langToken -in $droppedLocales) {
        $leakedLocales += $cfg.Trim()
    }
}
if ($leakedLocales.Count -gt 0) {
    throw "FATAL: Dropped locale configurations leaked into release APK: $($leakedLocales -join ', ')"
}
$trimmedConfigs = @($aaptConfigs | ForEach-Object { $_.Trim() } | Where-Object { $_ })
$requiredLocaleGroups = @(
    @{ Name = "es";     Pattern = '^(es)\b' },
    @{ Name = "fr";     Pattern = '^(fr)\b' },
    @{ Name = "pt-rBR"; Pattern = '^(pt-rBR|b\+pt\+BR)\b' },
    @{ Name = "zh-rCN"; Pattern = '^(zh-rCN|b\+zh\+Hans(\+CN)?)\b' },
    @{ Name = "hi";     Pattern = '^(hi)\b' },
    @{ Name = "ar";     Pattern = '^(ar)\b' }
)
$missingLocales = @()
foreach ($locGroup in $requiredLocaleGroups) {
    $matchedLoc = @($trimmedConfigs | Where-Object { $_ -match $locGroup.Pattern })
    if ($matchedLoc.Count -eq 0) {
        $missingLocales += $locGroup.Name
    }
}
if ($missingLocales.Count -gt 0) {
    throw "FATAL: Missing required translated locale configuration(s) in release APK: $($missingLocales -join ', ') (found: $($trimmedConfigs -join ', '))"
}
Write-Host "Verified 7-locale resource filter (en default + all 6 translations present; zero dropped locales leaked)."

$nativeHashes = @{}
$armv7Overrides = @("libass.so", "libasskt.so", "libc++_shared.so", "libdovi_android.so", "libplayer.so")
$armv7BuildIds = @{}

function Get-Armv7ReferenceHash {
    param([string]$Soname, [switch]$Symbols)
    $source = Join-Path $AndroidDir "app/src/main/jniLibs/armeabi-v7a/$Soname"
    $tmp = [IO.Path]::GetTempFileName()
    try {
        if ($Symbols) {
            Invoke-NativeChecked { & "$ndkBin\llvm-objcopy.exe" --strip-debug $source $tmp } "Cannot extract symbols for $Soname" | Out-Null
        } else {
            Invoke-NativeChecked { & "$ndkBin\llvm-strip.exe" --strip-unneeded -o $tmp $source } "Cannot strip $Soname" | Out-Null
        }
        $elf = Invoke-NativeChecked { & "$ndkBin\llvm-readelf.exe" -n -SW $tmp } "Cannot inspect $Soname"
        $note = $elf | Select-String -Pattern '^\s*Build ID:\s*([0-9a-fA-F]{40})\s*$' | Select-Object -First 1
        if (-not $note) { throw "Missing GNU build ID for $Soname" }
        $buildId = $note.Matches[0].Groups[1].Value
        if ($Symbols) {
            if ($buildId -ne $armv7BuildIds[$Soname] -or -not ($elf -match '\.symtab\s+SYMTAB\s')) {
                throw "Missing or mismatched symbol table for $Soname"
            }
        } else {
            $armv7BuildIds[$Soname] = $buildId
        }
        return (Get-FileHash -LiteralPath $tmp -Algorithm SHA256).Hash
    } finally {
        Remove-Item -LiteralPath $tmp -Force
    }
}

function Test-ApkNativeEntry {
    param(
        [Parameter(Mandatory = $true)]$Entry,
        [Parameter(Mandatory = $true)][bool]$Is64Bit,
        [Parameter(Mandatory = $true)][string[]]$ForbiddenMarkers
    )
    $name = $Entry.FullName
    if ($Entry.CompressedLength -ne $Entry.Length) {
        throw "FATAL: $name is compressed ($($Entry.CompressedLength) != $($Entry.Length)); expected STORED"
    }
    $ms = $null
    $s = $null
    try {
        $ms = New-Object System.IO.MemoryStream
        $s = $Entry.Open()
        $s.CopyTo($ms)
        $bytes = $ms.ToArray()
        $ms.Position = 0
        $digest = (Get-FileHash -InputStream $ms -Algorithm SHA256).Hash
    } finally {
        if ($null -ne $s) { $s.Dispose() }
        if ($null -ne $ms) { $ms.Dispose() }
    }
    $nativeHashes.Add($name, $digest)
    $soname = [IO.Path]::GetFileName($name)
    if (-not $Is64Bit -and $armv7Overrides -contains $soname) {
        if ($digest -ne (Get-Armv7ReferenceHash $soname)) {
            throw "FATAL: $name differs from the stripped project JNI library"
        }
    }
    $latin1 = [System.Text.Encoding]::GetEncoding(28591)
    $text = $latin1.GetString($bytes)
    foreach ($gplMarker in $ForbiddenMarkers) {
        if ($text.IndexOf($gplMarker, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
            throw "FATAL: LGPL compliance violation — forbidden GPL/nonfree marker '$gplMarker' found in $name"
        }
    }
    foreach ($featMatch in [regex]::Matches($text, 'List of enabled features:\s*([^\x00\r\n]+)')) {
        if (($featMatch.Groups[1].Value -split '\s+') -contains "gpl") {
            throw "FATAL: LGPL compliance violation — prohibited mpv 'gpl' feature token found in $name"
        }
    }
    if ($soname.StartsWith("libmpv", [System.StringComparison]::OrdinalIgnoreCase)) {
        $hasLgplCfg = $false
        foreach ($cfgMatch in [regex]::Matches($text, 'Configuration:\s*([^\x00\r\n]+)')) {
            if ($cfgMatch.Groups[1].Value.IndexOf("-Dgpl=false", [System.StringComparison]::Ordinal) -ge 0) {
                $hasLgplCfg = $true
                break
            }
        }
        if (-not $hasLgplCfg) {
            throw "FATAL: LGPL compliance violation — missing positive '-Dgpl=false' evidence in $name"
        }
    }
    if ($Is64Bit) {
        if ($bytes.Length -lt 64 -or $bytes[0] -ne 0x7F -or $bytes[1] -ne 0x45 -or $bytes[2] -ne 0x4C -or $bytes[3] -ne 0x46 -or $bytes[4] -ne 2) {
            throw "FATAL: $name is not a 64-bit ELF"
        }
        $machine = [BitConverter]::ToUInt16($bytes, 18)
        if ($machine -ne 183) { throw "FATAL: $name e_machine=$machine (expected EM_AARCH64=183)" }
        $phoff = [BitConverter]::ToUInt64($bytes, 32)
        $phentsize = [BitConverter]::ToUInt16($bytes, 54)
        $phnum = [BitConverter]::ToUInt16($bytes, 56)
        $minPhentSize = 56
        $alignFieldOffset = 48
    } else {
        if ($bytes.Length -lt 52 -or $bytes[0] -ne 0x7F -or $bytes[1] -ne 0x45 -or $bytes[2] -ne 0x4C -or $bytes[3] -ne 0x46 -or $bytes[4] -ne 1) {
            throw "FATAL: $name is not a 32-bit ELF"
        }
        $machine = [BitConverter]::ToUInt16($bytes, 18)
        if ($machine -ne 40) { throw "FATAL: $name e_machine=$machine (expected EM_ARM=40)" }
        $phoff = [BitConverter]::ToUInt32($bytes, 28)
        $phentsize = [BitConverter]::ToUInt16($bytes, 42)
        $phnum = [BitConverter]::ToUInt16($bytes, 44)
        $minPhentSize = 32
        $alignFieldOffset = 28
    }
    if ($phentsize -lt $minPhentSize -or $phoff -gt [uint64]$bytes.LongLength -or ([decimal]$phoff + ([decimal]$phnum * [decimal]$phentsize)) -gt [decimal]$bytes.LongLength) {
        throw "FATAL: $name has invalid ELF program header table bounds (phoff=$phoff, phentsize=$phentsize, phnum=$phnum, len=$($bytes.LongLength))"
    }
    $aligns = @()
    for ($i = 0; $i -lt $phnum; $i++) {
        $off = [int]$phoff + ($i * $phentsize)
        $ptype = [BitConverter]::ToUInt32($bytes, $off)
        if ($ptype -eq 1) {
            $palign = if ($Is64Bit) { [BitConverter]::ToUInt64($bytes, $off + $alignFieldOffset) } else { [BitConverter]::ToUInt32($bytes, $off + $alignFieldOffset) }
            $aligns += $palign
            $fileOffset = if ($Is64Bit) { [BitConverter]::ToUInt64($bytes, $off + 8) } else { [BitConverter]::ToUInt32($bytes, $off + 4) }
            $vaddr = if ($Is64Bit) { [BitConverter]::ToUInt64($bytes, $off + 16) } else { [BitConverter]::ToUInt32($bytes, $off + 8) }
            if ($palign -lt 0x4000 -or ($palign -band ($palign - 1)) -ne 0 -or ($vaddr % $palign) -ne ($fileOffset % $palign)) {
                throw "FATAL: $name PT_LOAD has invalid mapping (alignment=$palign, offset=$fileOffset, vaddr=$vaddr)"
            }
        }
    }
    if ($aligns.Count -eq 0) { throw "FATAL: $name has no PT_LOAD segments" }
    $label = if ($Is64Bit) { "16KB arm64 ELF" } else { "16KB armv7 ELF" }
    Write-Host ("  OK {0} (LGPL clean): {1} PT_LOAD=({2})" -f $label, $name, (($aligns | ForEach-Object { "0x{0:x}" -f $_ }) -join ', '))
}

function Test-MatchingNativePayload {
    param($Archive, [string]$Prefix, [string]$Abi = "*")
    $expected = @($nativeHashes.Keys | Where-Object { $_ -like "lib/$Abi/*.so" })
    $seen = [System.Collections.Generic.HashSet[string]]::new()
    foreach ($entry in $Archive.Entries) {
        if (-not $entry.FullName.StartsWith("${Prefix}lib/") -or -not $entry.FullName.EndsWith(".so")) { continue }
        $path = $entry.FullName.Substring($Prefix.Length)
        if ($path -notin $expected -or -not $seen.Add($path)) { throw "FATAL: unexpected native payload $path" }
        $stream = $entry.Open()
        try { $hash = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash } finally { $stream.Dispose() }
        if ($hash -ne $nativeHashes[$path]) { throw "FATAL: native payload $path differs from the universal APK" }
    }
    if ($seen.Count -ne $expected.Count) { throw "FATAL: incomplete $Abi native payload ($($seen.Count)/$($expected.Count))" }
}

Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($ApkOut)
try {
    $requiredLibs = @("libandroidx.graphics.path.so", "libffmpegJNI.so", "libmpv.so", "libdovi_android.so", "libass.so", "libasskt.so", "libplayer.so", "libc++_shared.so")
    $requiredLicenses = @("Apache-2.0.txt", "LGPL-2.1.txt", "LGPL-3.0.txt", "LGPL-3.0-GPL-reference.txt", "OFL-IBM-Plex-Sans.txt", "THIRD-PARTY-NOTICES.txt")
    $gplMarkersPath = Join-Path $AndroidDir "scripts\gpl-prohibited-markers.json"
    if (-not (Test-Path -LiteralPath $gplMarkersPath -PathType Leaf)) {
        throw "FATAL: Missing canonical GPL marker configuration: $gplMarkersPath"
    }
    $gplMarkersConfig = Get-Content -LiteralPath $gplMarkersPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $forbiddenGplMarkers = @($gplMarkersConfig.forbidden_gpl_markers)
    if ($forbiddenGplMarkers.Count -eq 0) {
        throw "FATAL: Empty forbidden_gpl_markers in $gplMarkersPath"
    }
    $foundV7a = [System.Collections.Generic.HashSet[string]]::new()
    $foundV8a = [System.Collections.Generic.HashSet[string]]::new()
    $foundLicenses = [System.Collections.Generic.HashSet[string]]::new()
    $totalDexBytes = [long]0
    $dexCount = 0

    foreach ($entry in $zip.Entries) {
        $name = $entry.FullName
        if ($name -match '^classes\d*\.dex$') {
            $dexCount++
            $totalDexBytes += $entry.Length
            Write-Host ("  DEX {0}: {1:N0} B uncomp ({2:N0} B comp)" -f $name, $entry.Length, $entry.CompressedLength)
        }
        if ($name.StartsWith("assets/licenses/")) {
            $licName = [IO.Path]::GetFileName($name)
            if ($licName -eq "GPL-3.0.txt") {
                throw "FATAL: Forbidden GPL-3.0.txt found in release APK assets: $name"
            }
            if ($entry.Length -le 0) {
                throw "FATAL: Empty license asset found in release APK: $name"
            }
            [void]$foundLicenses.Add($licName)
        }
        if (($name.StartsWith("lib/x86/") -or $name.StartsWith("lib/x86_64/")) -and $name.EndsWith(".so")) {
            throw "FATAL: Unexpected x86/x86_64 native library in release APK: $name"
        }
        if ($name.StartsWith("lib/armeabi-v7a/") -and $name.EndsWith(".so")) {
            [void]$foundV7a.Add([IO.Path]::GetFileName($name))
            Test-ApkNativeEntry -Entry $entry -Is64Bit $false -ForbiddenMarkers $forbiddenGplMarkers
        } elseif ($name.StartsWith("lib/arm64-v8a/") -and $name.EndsWith(".so")) {
            [void]$foundV8a.Add([IO.Path]::GetFileName($name))
            Test-ApkNativeEntry -Entry $entry -Is64Bit $true -ForbiddenMarkers $forbiddenGplMarkers
        }
    }

    foreach ($req in $requiredLibs) {
        if (-not $foundV7a.Contains($req)) { throw "Missing $req in armeabi-v7a" }
        if (-not $foundV8a.Contains($req)) { throw "Missing $req in arm64-v8a" }
    }
    foreach ($lic in $requiredLicenses) {
        if (-not $foundLicenses.Contains($lic)) { throw "Missing required license asset in APK: assets/licenses/$lic" }
    }
    Write-Host ("Total DEX: {0} files, {1:N0} bytes ({2:N2} MB)" -f $dexCount, $totalDexBytes, ($totalDexBytes / 1MB))
} finally {
    $zip.Dispose()
}

$aabZip = [System.IO.Compression.ZipFile]::OpenRead($AabOut)
try {
    Test-MatchingNativePayload -Archive $aabZip -Prefix "base/"
    $proguardMap = $aabZip.GetEntry("BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map")
    if (-not $proguardMap -or $proguardMap.Length -le 0) {
        throw "FATAL: Release AAB is missing R8 obfuscation mapping (BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map)"
    }
    $debugSymV8a = @($aabZip.Entries | Where-Object { $_.FullName -like "BUNDLE-METADATA/com.android.tools.build.debugsymbols/arm64-v8a/*.sym" -and $_.Length -gt 0 })
    $debugSymV7a = @($aabZip.Entries | Where-Object { $_.FullName -like "BUNDLE-METADATA/com.android.tools.build.debugsymbols/armeabi-v7a/*.sym" -and $_.Length -gt 0 })
    if ($debugSymV8a.Count -eq 0 -or $debugSymV7a.Count -eq 0) {
        throw "FATAL: Release AAB is missing SYMBOL_TABLE native debug symbols (arm64-v8a=$($debugSymV8a.Count), armeabi-v7a=$($debugSymV7a.Count))"
    }
    foreach ($soname in $armv7Overrides) {
        $sym = $aabZip.GetEntry("BUNDLE-METADATA/com.android.tools.build.debugsymbols/armeabi-v7a/$soname.sym")
        if (-not $sym) { throw "FATAL: No ARMv7 symbols for $soname" }
        $stream = $sym.Open()
        try { $symbolHash = (Get-FileHash -InputStream $stream -Algorithm SHA256).Hash }
        finally { $stream.Dispose() }
        if ($symbolHash -ne (Get-Armv7ReferenceHash $soname -Symbols)) {
            throw "FATAL: ARMv7 symbols differ from the linked symbol table for $soname"
        }
        Write-Host "Verified matching ARMv7 runtime and symbol table for $soname (build ID $($armv7BuildIds[$soname]))"
    }
    Write-Host ("Verified AAB metadata: proguard.map={0:N0} B | debugsymbols arm64-v8a={1} | armeabi-v7a={2}" -f $proguardMap.Length, $debugSymV8a.Count, $debugSymV7a.Count)
} finally {
    $aabZip.Dispose()
}

Write-Host "[3b/4] Staging verified universal artifacts, then building and verifying per-ABI sideload APKs (arm64-v8a / armeabi-v7a)..."
$txId = [System.Guid]::NewGuid().ToString("N")
$StageDir = Join-Path $DistDir ".staging-$txId"
New-Item -ItemType Directory -Force -Path $StageDir | Out-Null

$stagedFiles = @()
try {
    function Stage-VerifiedArtifact {
        param(
            [Parameter(Mandatory = $true)][string]$SourcePath,
            [Parameter(Mandatory = $true)][string]$TargetFileName
        )
        $srcHash = (Get-FileHash -LiteralPath $SourcePath -Algorithm SHA256).Hash.ToLowerInvariant()
        $stagePath = Join-Path $StageDir $TargetFileName
        Copy-Item -LiteralPath $SourcePath -Destination $stagePath -Force
        $stageHash = (Get-FileHash -LiteralPath $stagePath -Algorithm SHA256).Hash.ToLowerInvariant()
        if ($stageHash -ne $srcHash) {
            throw "Staging hash mismatch for $TargetFileName ($stageHash != $srcHash)"
        }
        return [PSCustomObject]@{
            StagePath = $stagePath
            DestPath  = (Join-Path $DistDir $TargetFileName)
            Sha256    = $srcHash
        }
    }

    # Copy universal APK + AAB into staging BEFORE split assembleRelease touches app\build\outputs\apk\release\.
    $stagedFiles += Stage-VerifiedArtifact -SourcePath $ApkOut -TargetFileName "dialbird-release.apk"
    $stagedFiles += Stage-VerifiedArtifact -SourcePath $AabOut -TargetFileName "dialbird-release.aab"
    if ($manifestVersionName) {
        $stagedFiles += Stage-VerifiedArtifact -SourcePath $ApkOut -TargetFileName "Dialbird-$manifestVersionName.apk"
        $stagedFiles += Stage-VerifiedArtifact -SourcePath $AabOut -TargetFileName "Dialbird-$manifestVersionName.aab"
    }

    $releaseApkDir = Join-Path $AndroidDir "app\build\outputs\apk\release"
    if (Test-Path -LiteralPath $releaseApkDir) {
        Get-ChildItem -LiteralPath $releaseApkDir -Filter "*-release.apk" -File -ErrorAction SilentlyContinue | Remove-Item -Force
    }
    Invoke-GradleInSubst -Tasks (@(":app:assembleRelease", "-PdialbirdAbiSplits=true") + $StandardReleaseFlags) -FailureLabel "Per-ABI split assembleRelease failed"

    foreach ($abi in @("arm64-v8a", "armeabi-v7a")) {
        $splitApk = Get-ChildItem $releaseApkDir -Filter "*$abi*-release.apk" -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
        if (-not $splitApk) { throw "Expected per-ABI release APK for $abi not found" }
        $splitSignOut = Invoke-NativeChecked { & $Apksigner verify --print-certs --verbose $splitApk.FullName } "apksigner verify failed for $($splitApk.Name)"
        if ((Get-ApkSignerSha256 -Lines $splitSignOut) -ne $actualSha) {
            throw "Per-ABI APK signer SHA-256 mismatch on $($splitApk.Name)"
        }
        [void](Invoke-NativeChecked { & $Zipalign -c -P 16 4 $splitApk.FullName } "zipalign -c -P 16 4 failed for $($splitApk.Name)")
        $splitZip = [System.IO.Compression.ZipFile]::OpenRead($splitApk.FullName)
        try { Test-MatchingNativePayload -Archive $splitZip -Prefix "" -Abi $abi } finally { $splitZip.Dispose() }
        $stagedFiles += Stage-VerifiedArtifact -SourcePath $splitApk.FullName -TargetFileName "dialbird-release-$abi.apk"
    }

    Write-Host "[4/4] Verifying staged release archives before publishing to $DistDir..."
    $stagedFiles += Stage-VerifiedArtifact -SourcePath $sourceArchive -TargetFileName $sourceName
    if ($SkipReleaseLaunch) {
        Write-Warning "Skipping signed release APK launch verification by explicit request."
    } else {
        Test-StagedApkLaunch -Apk (Join-Path $StageDir "dialbird-release.apk")
    }
    if ((Get-CleanReleaseCommit) -ne $releaseCommit) { throw "Release commit changed during build" }
    Publish-VerifiedRelease -Artifacts $stagedFiles -PythonExe $PythonExe
} finally {
    if (Test-Path -LiteralPath $StageDir) {
        Remove-Item -LiteralPath $StageDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

$DestApk = Join-Path $DistDir "dialbird-release.apk"
$DestAab = Join-Path $DistDir "dialbird-release.aab"
foreach ($abi in @("arm64-v8a", "armeabi-v7a")) {
    $destSplit = Join-Path $DistDir "dialbird-release-$abi.apk"
    $spInfo = Get-Item -LiteralPath $destSplit
    $spHash = (Get-FileHash -LiteralPath $destSplit -Algorithm SHA256).Hash.ToLowerInvariant()
    Write-Host ("APK ({0}): {1} | {2:N0} bytes ({3:N2} MB) | SHA256: {4}" -f $abi, $spInfo.FullName, $spInfo.Length, ($spInfo.Length / 1MB), $spHash)
}

$apkHash = (Get-FileHash -LiteralPath $DestApk -Algorithm SHA256).Hash.ToLowerInvariant()
$aabHash = (Get-FileHash -LiteralPath $DestAab -Algorithm SHA256).Hash.ToLowerInvariant()
$apkInfo = Get-Item -LiteralPath $DestApk
$aabInfo = Get-Item -LiteralPath $DestAab
Write-Host ("APK: {0} | {1:N0} bytes ({2:N2} MB) | SHA256: {3}" -f $apkInfo.FullName, $apkInfo.Length, ($apkInfo.Length / 1MB), $apkHash)
Write-Host ("AAB: {0} | {1:N0} bytes ({2:N2} MB) | SHA256: {3}" -f $aabInfo.FullName, $aabInfo.Length, ($aabInfo.Length / 1MB), $aabHash)
Write-Host "LOCAL PLAY STORE BUILD & VERIFICATION COMPLETE!"
