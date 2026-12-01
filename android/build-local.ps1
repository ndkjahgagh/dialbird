param(
    [switch]$SkipTests,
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
# Prefer the checked-in Gradle wrapper (pinned to 8.11.1 with a verified distribution checksum);
# fall back to the locally installed Gradle 8.11.1, then to any gradle on PATH.
$UseWrapper = Test-Path (Join-Path $AndroidDir "gradlew.bat")
$GradleBat = Join-Path $ToolsRoot "gradle-8.11.1\bin\gradle.bat"
if ($UseWrapper) {
    $GradleBat = Join-Path $AndroidDir "gradlew.bat"
} elseif (-not (Test-Path $GradleBat)) {
    $GradleCmd = Get-Command gradle -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($GradleCmd) { $GradleBat = $GradleCmd.Source } else { throw "Neither gradlew.bat nor Gradle 8.11.1 found (looked for $GradleBat)" }
}
if (-not (Test-Path "$JdkHome\bin\java.exe")) { throw "JDK 17 not found at $JdkHome" }
if (-not (Test-Path "$SdkRoot\platforms\android-36")) { throw "Android SDK 36 not found at $SdkRoot" }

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

$BuildToolsRoot = Join-Path $SdkRoot "build-tools"
$BuildToolsVersionDir = Get-ChildItem -Path $BuildToolsRoot -Directory -ErrorAction SilentlyContinue |
    Sort-Object {
        $v = $null
        if ([Version]::TryParse($_.Name, [ref]$v)) { $v } else { [Version]::new(0, 0) }
    } -Descending |
    Select-Object -First 1
$BuildToolsDir = if ($BuildToolsVersionDir) { $BuildToolsVersionDir.FullName } else { Join-Path $BuildToolsRoot "35.0.0" }
if (-not (Test-Path $BuildToolsDir)) { throw "Android SDK build-tools not found under $BuildToolsRoot" }

$env:JAVA_HOME = $JdkHome
$env:ANDROID_HOME = $SdkRoot
$env:ANDROID_SDK_ROOT = $SdkRoot
$env:DIALBIRD_KEYSTORE_PROPS = $KeystoreProps
$env:PATH = "$JdkHome\bin;$BuildToolsDir;$SdkRoot\cmdline-tools\latest\bin;$SdkRoot\platform-tools;$env:PATH"

Write-Host "[1/4] Checking local toolchain..."
$javaVerOut = Invoke-NativeChecked { & "$JdkHome\bin\java.exe" -version } "java -version failed"
$javaVerOut | Select-Object -First 2 | Write-Host
Write-Host "      JAVA_HOME=$JdkHome"
Write-Host "      ANDROID_HOME=$SdkRoot (build-tools=$(Split-Path -Leaf $BuildToolsDir))"
Write-Host "      KEYSTORE_PROPS=$KeystoreProps"

$GradleTasks = @()
if ($Clean) { $GradleTasks += "clean" }
if (-not $SkipTests) { $GradleTasks += "testReleaseUnitTest" }
$GradleTasks += @("lintRelease", "assembleRelease", "bundleRelease")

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
            if ($freeLetter) {
                $substDrive = "${freeLetter}:"
                [void](Invoke-NativeChecked { & cmd.exe /c "subst $substDrive ""$RepoDir""" } "subst $substDrive failed")
                $workDir = "$substDrive\android"
                Write-Host "      Mapped comma-free build root $substDrive -> $RepoDir"
            }
        }
        Push-Location $workDir
        try {
            # Run the wrapper from the (possibly subst-mapped) comma-free directory: cmd.exe treats
            # commas as argument separators, which breaks gradlew.bat's %~dp0-derived APP_HOME.
            $gradleExe = if ($UseWrapper) { Join-Path $workDir "gradlew.bat" } else { $GradleBat }
            $prevPref = $ErrorActionPreference
            $ErrorActionPreference = "Continue"
            try {
                & $gradleExe --no-daemon @Tasks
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

Write-Host "[2/4] Running Gradle ($($GradleTasks -join ' '))..."
Invoke-GradleInSubst -Tasks $GradleTasks -FailureLabel "Gradle build failed"

$ApkOut = Join-Path $AndroidDir "app\build\outputs\apk\release\app-release.apk"
$AabOut = Join-Path $AndroidDir "app\build\outputs\bundle\release\app-release.aab"
if (-not (Test-Path $ApkOut)) { throw "Release APK not found at $ApkOut" }
if (-not (Test-Path $AabOut)) { throw "Release AAB not found at $AabOut" }

Write-Host "[3/4] Running APK + AAB binary, signer, 16KB ELF, and manifest verification gates..."
$Apksigner = Join-Path $BuildToolsDir "apksigner.bat"
$Zipalign = Join-Path $BuildToolsDir "zipalign.exe"
$Apkanalyzer = Join-Path $SdkRoot "cmdline-tools\latest\bin\apkanalyzer.bat"
$Jarsigner = Join-Path $JdkHome "bin\jarsigner.exe"

Write-Host "--- apksigner verify ---"
$signOut = Invoke-NativeChecked { & $Apksigner verify --print-certs --verbose $ApkOut } "apksigner verify failed"
$signOut | Write-Host
$shaLine = $signOut | Select-String -Pattern "Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]+)" | Select-Object -First 1
if (-not $shaLine) { throw "Could not extract signer SHA-256 digest" }
$actualSha = $shaLine.Matches[0].Groups[1].Value.ToLowerInvariant()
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
foreach ($required in @("SCHEDULE_EXACT_ALARM", "FOREGROUND_SERVICE_SPECIAL_USE", "FOREGROUND_SERVICE_MEDIA_PLAYBACK", "RECEIVE_BOOT_COMPLETED")) {
    if ("android.permission.$required" -notin $usesPermissions) { throw "Missing recording/playback permission: $required" }
}
foreach ($forbiddenPerm in @("USE_EXACT_ALARM", "SYSTEM_ALERT_WINDOW", "REQUEST_INSTALL_PACKAGES", "FOREGROUND_SERVICE_DATA_SYNC", "ACCESS_FINE_LOCATION", "NEARBY_WIFI_DEVICES")) {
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

Write-Host "--- jarsigner verify AAB ---"
$jarVerify = Invoke-NativeChecked { & $Jarsigner -verify -verbose -certs $AabOut } "jarsigner AAB verification failed"
$jarVerify | Select-String -Pattern "jar verified|CN=" | Select-Object -First 6 | Write-Host

$keyTool = Join-Path $JdkHome "bin\keytool.exe"
$bundleCert = Invoke-NativeChecked { & $keyTool "-J-Duser.language=en" -printcert -jarfile $AabOut } "Could not read signed AAB certificate"
$bundleSha = $bundleCert | Select-String -Pattern "SHA256:\s*([A-Fa-f0-9:]+)" | Select-Object -First 1
if (-not $bundleSha -or $bundleSha.Matches[0].Groups[1].Value.Replace(":", "").ToLowerInvariant() -ne $actualSha) {
    throw "Release AAB signer does not match the verified APK signer"
}

Write-Host "--- Dual-ABI 16KB ELF PT_LOAD + ZIP STORED + DEX R8 size check ---"
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [System.IO.Compression.ZipFile]::OpenRead($ApkOut)
try {
    $requiredLibs = @("libandroidx.graphics.path.so", "libffmpegJNI.so")
    $foundV7a = [System.Collections.Generic.HashSet[string]]::new()
    $foundV8a = [System.Collections.Generic.HashSet[string]]::new()
    $totalDexBytes = [long]0
    $dexCount = 0

    foreach ($entry in $zip.Entries) {
        $name = $entry.FullName
        if ($name -match '^classes\d*\.dex$') {
            $dexCount++
            $totalDexBytes += $entry.Length
            Write-Host ("  DEX {0}: {1:N0} B uncomp ({2:N0} B comp)" -f $name, $entry.Length, $entry.CompressedLength)
        }
        if ($name.StartsWith("lib/armeabi-v7a/") -and $name.EndsWith(".so")) {
            $lib = [IO.Path]::GetFileName($name)
            [void]$foundV7a.Add($lib)
            if ($entry.CompressedLength -ne $entry.Length) {
                throw "FATAL: $name is compressed ($($entry.CompressedLength) != $($entry.Length)); expected STORED"
            }
            $ms = New-Object System.IO.MemoryStream
            $s = $entry.Open()
            $s.CopyTo($ms)
            $s.Dispose()
            $bytes = $ms.ToArray()
            $ms.Dispose()
            if ($bytes.Length -lt 52 -or $bytes[0] -ne 0x7F -or $bytes[1] -ne 0x45 -or $bytes[2] -ne 0x4C -or $bytes[3] -ne 0x46 -or $bytes[4] -ne 1) {
                throw "FATAL: $name is not a 32-bit ELF"
            }
            $machine = [BitConverter]::ToUInt16($bytes, 18)
            if ($machine -ne 40) { throw "FATAL: $name e_machine=$machine (expected EM_ARM=40)" }
            $phoff = [BitConverter]::ToUInt32($bytes, 28)
            $phentsize = [BitConverter]::ToUInt16($bytes, 42)
            $phnum = [BitConverter]::ToUInt16($bytes, 44)
            $aligns = @()
            for ($i = 0; $i -lt $phnum; $i++) {
                $off = $phoff + ($i * $phentsize)
                $ptype = [BitConverter]::ToUInt32($bytes, $off)
                if ($ptype -eq 1) {
                    $palign = [BitConverter]::ToUInt32($bytes, $off + 28)
                    $aligns += $palign
                    if ($palign -lt 0x4000) { throw "FATAL: $name PT_LOAD alignment $palign < 0x4000" }
                }
            }
            if ($aligns.Count -eq 0) { throw "FATAL: $name has no PT_LOAD segments" }
            Write-Host ("  OK 16KB 32-bit ARM ELF: {0} PT_LOAD=({1})" -f $name, (($aligns | ForEach-Object { "0x{0:x}" -f $_ }) -join ', '))
        } elseif ($name.StartsWith("lib/arm64-v8a/") -and $name.EndsWith(".so")) {
            $lib = [IO.Path]::GetFileName($name)
            [void]$foundV8a.Add($lib)
            if ($entry.CompressedLength -ne $entry.Length) {
                throw "FATAL: $name is compressed ($($entry.CompressedLength) != $($entry.Length)); expected STORED"
            }
            $ms = New-Object System.IO.MemoryStream
            $s = $entry.Open()
            $s.CopyTo($ms)
            $s.Dispose()
            $bytes = $ms.ToArray()
            $ms.Dispose()
            if ($bytes.Length -lt 64 -or $bytes[0] -ne 0x7F -or $bytes[1] -ne 0x45 -or $bytes[2] -ne 0x4C -or $bytes[3] -ne 0x46 -or $bytes[4] -ne 2) {
                throw "FATAL: $name is not a 64-bit ELF"
            }
            $machine = [BitConverter]::ToUInt16($bytes, 18)
            if ($machine -ne 183) { throw "FATAL: $name e_machine=$machine (expected EM_AARCH64=183)" }
            $phoff = [BitConverter]::ToUInt64($bytes, 32)
            $phentsize = [BitConverter]::ToUInt16($bytes, 54)
            $phnum = [BitConverter]::ToUInt16($bytes, 56)
            $aligns = @()
            for ($i = 0; $i -lt $phnum; $i++) {
                $off = [int]$phoff + ($i * $phentsize)
                $ptype = [BitConverter]::ToUInt32($bytes, $off)
                if ($ptype -eq 1) {
                    $palign = [BitConverter]::ToUInt64($bytes, $off + 48)
                    $aligns += $palign
                    if ($palign -lt 0x4000) { throw "FATAL: $name PT_LOAD alignment $palign < 0x4000" }
                }
            }
            if ($aligns.Count -eq 0) { throw "FATAL: $name has no PT_LOAD segments" }
            Write-Host ("  OK 16KB arm64 ELF: {0} PT_LOAD=({1})" -f $name, (($aligns | ForEach-Object { "0x{0:x}" -f $_ }) -join ', '))
        }
    }

    foreach ($req in $requiredLibs) {
        if (-not $foundV7a.Contains($req)) { throw "Missing $req in armeabi-v7a" }
        if (-not $foundV8a.Contains($req)) { throw "Missing $req in arm64-v8a" }
    }
    Write-Host ("Total DEX: {0} files, {1:N0} bytes ({2:N2} MB)" -f $dexCount, $totalDexBytes, ($totalDexBytes / 1MB))
} finally {
    $zip.Dispose()
}

$DestApk = Join-Path $DistDir "dialbird-release.apk"
Copy-Item -LiteralPath $ApkOut -Destination $DestApk -Force
if ($manifestVersionName) {
    Copy-Item -LiteralPath $ApkOut -Destination (Join-Path $DistDir "Dialbird-$manifestVersionName.apk") -Force
}

Write-Host "[3b/4] Building and verifying per-ABI sideload APKs (arm64-v8a / armeabi-v7a)..."
$SplitApksToPublish = @()
Invoke-GradleInSubst -Tasks @("assembleRelease", "-PdialbirdAbiSplits=true") -FailureLabel "Per-ABI split assembleRelease failed"

foreach ($abi in @("arm64-v8a", "armeabi-v7a")) {
    $splitApk = Get-ChildItem (Join-Path $AndroidDir "app\build\outputs\apk\release") -Filter "*$abi*-release.apk" -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if (-not $splitApk) { throw "Expected per-ABI release APK for $abi not found" }
    $splitSignOut = Invoke-NativeChecked { & $Apksigner verify --print-certs --verbose $splitApk.FullName } "apksigner verify failed for $($splitApk.Name)"
    $splitShaLine = $splitSignOut | Select-String -Pattern "Signer #1 certificate SHA-256 digest:\s*([0-9a-fA-F]+)" | Select-Object -First 1
    if (-not $splitShaLine -or ($ExpectedSignerSha256 -and $splitShaLine.Matches[0].Groups[1].Value.ToLowerInvariant() -ne $actualSha)) {
        throw "Per-ABI APK signer SHA-256 mismatch on $($splitApk.Name)"
    }
    [void](Invoke-NativeChecked { & $Zipalign -c -P 16 4 $splitApk.FullName } "zipalign -c -P 16 4 failed for $($splitApk.Name)")
    $SplitApksToPublish += [PSCustomObject]@{ Abi = $abi; Source = $splitApk.FullName }
}

Write-Host "[4/4] Publishing artifacts to $DistDir..."
$DestAab = Join-Path $DistDir "dialbird-release.aab"
Copy-Item -LiteralPath $AabOut -Destination $DestAab -Force
if ($manifestVersionName) {
    Copy-Item -LiteralPath $AabOut -Destination (Join-Path $DistDir "Dialbird-$manifestVersionName.aab") -Force
}
foreach ($sp in $SplitApksToPublish) {
    $destSplit = Join-Path $DistDir "dialbird-release-$($sp.Abi).apk"
    Copy-Item -LiteralPath $sp.Source -Destination $destSplit -Force
    $spInfo = Get-Item $destSplit
    $spHash = (Get-FileHash -Algorithm SHA256 $destSplit).Hash.ToLowerInvariant()
    Write-Host ("APK ($($sp.Abi)): {0} | {1:N0} bytes ({2:N2} MB) | SHA256: {3}" -f $spInfo.FullName, $spInfo.Length, ($spInfo.Length / 1MB), $spHash)
}

$apkHash = (Get-FileHash -Algorithm SHA256 $DestApk).Hash.ToLowerInvariant()
$aabHash = (Get-FileHash -Algorithm SHA256 $DestAab).Hash.ToLowerInvariant()
$apkInfo = Get-Item $DestApk
$aabInfo = Get-Item $DestAab
Write-Host ("APK: {0} | {1:N0} bytes ({2:N2} MB) | SHA256: {3}" -f $apkInfo.FullName, $apkInfo.Length, ($apkInfo.Length / 1MB), $apkHash)
Write-Host ("AAB: {0} | {1:N0} bytes ({2:N2} MB) | SHA256: {3}" -f $aabInfo.FullName, $aabInfo.Length, ($aabInfo.Length / 1MB), $aabHash)
Write-Host "LOCAL PLAY STORE BUILD & VERIFICATION COMPLETE!"
