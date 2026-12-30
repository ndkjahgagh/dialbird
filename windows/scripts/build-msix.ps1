[CmdletBinding()]
param(
    [string]$Publisher = "CN=DialbirdDev",
    # Empty = derive "<dialbirdVersionName>.0" from android/gradle.properties (single source of truth).
    [string]$Version = "",
    [string]$OutputMsixPath = "",
    [string]$OutputPortableZipPath = "",
    [switch]$SkipMsixPack,
    [string]$CertPfxPath = "",
    [SecureString]$CertPassword,
    [string]$CertThumbprint = "",
    [ValidateSet("CurrentUser", "LocalMachine")]
    [string]$CertStoreScope = "CurrentUser",
    [string]$AzureSigningDlibPath = "",
    [string]$AzureSigningMetadataPath = "",
    [string]$TimestampUrl = "",
    [switch]$SkipTimestamp,
    [switch]$CreateTempSelfSignedCert,
    [switch]$KeepTempCert,
    [switch]$SkipGradleStage,
    [switch]$SkipStaticGuards,
    [switch]$RunWack,
    [string]$ReleaseSourceMaterialsZip = "",
    [string]$ReleaseSourceMaterialsSha256 = "",
    [string]$ReleaseSourceUrl = "",
    [switch]$RequireReleaseSourceMaterials,
    [switch]$LocalDev
)

$ErrorActionPreference = "Stop"

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Compress-DirectoryPosixZip {
    param(
        [Parameter(Mandatory = $true)][string]$SourceDirectory,
        [Parameter(Mandatory = $true)][string]$DestinationZip
    )
    $sourceFull = [System.IO.Path]::GetFullPath($SourceDirectory).TrimEnd('\', '/')
    $prefix = $sourceFull + [System.IO.Path]::DirectorySeparatorChar
    if (Test-Path -LiteralPath $DestinationZip) {
        Remove-Item -LiteralPath $DestinationZip -Force
    }
    $files = Get-ChildItem -LiteralPath $sourceFull -Recurse -File | Sort-Object FullName
    if (-not $files -or $files.Count -eq 0) {
        throw "Compress-DirectoryPosixZip found no files under $sourceFull"
    }
    $archive = [System.IO.Compression.ZipFile]::Open($DestinationZip, [System.IO.Compression.ZipArchiveMode]::Create)
    try {
        foreach ($file in $files) {
            $full = [System.IO.Path]::GetFullPath($file.FullName)
            if (-not $full.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "File $full is outside source root $sourceFull"
            }
            $entryName = $full.Substring($prefix.Length).Replace('\', '/')
            [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile(
                $archive,
                $full,
                $entryName,
                [System.IO.Compression.CompressionLevel]::Optimal
            )
        }
    } finally {
        $archive.Dispose()
    }
}

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$windowsDir = Split-Path -Parent $scriptDir
$repoRoot = Split-Path -Parent $windowsDir
$androidDir = Join-Path $repoRoot "android"
if ([string]::IsNullOrWhiteSpace($Version)) {
    $gradlePropsPath = Join-Path $androidDir "gradle.properties"
    $versionLine = Get-Content -LiteralPath $gradlePropsPath -Encoding UTF8 |
        Where-Object { $_ -match '^\s*dialbirdVersionName\s*=' } |
        Select-Object -First 1
    if (-not $versionLine) {
        throw "dialbirdVersionName missing from $gradlePropsPath; pass -Version A.B.C.D explicitly."
    }
    $Version = (($versionLine -split '=', 2)[1]).Trim() + ".0"
}
$buildDir = Join-Path $windowsDir "build"
$distDir = Join-Path $windowsDir "dist"
New-Item -ItemType Directory -Path $buildDir -Force | Out-Null
New-Item -ItemType Directory -Path $distDir -Force | Out-Null

. (Join-Path $androidDir "scripts\Publish-VerifiedRelease.ps1")

$hasAnyReleaseSourceParam = (-not [string]::IsNullOrWhiteSpace($ReleaseSourceMaterialsZip)) -or
    (-not [string]::IsNullOrWhiteSpace($ReleaseSourceMaterialsSha256)) -or
    (-not [string]::IsNullOrWhiteSpace($ReleaseSourceUrl))
$hasAllReleaseSourceParams = (-not [string]::IsNullOrWhiteSpace($ReleaseSourceMaterialsZip)) -and
    (-not [string]::IsNullOrWhiteSpace($ReleaseSourceMaterialsSha256)) -and
    (-not [string]::IsNullOrWhiteSpace($ReleaseSourceUrl))
# M13: require verified LGPL source materials by default for public/release packaging;
# local unpromoted development builds must opt out explicitly via -LocalDev.
$requireMaterials = $RequireReleaseSourceMaterials -or (-not $LocalDev)
if ($requireMaterials -and -not $hasAllReleaseSourceParams) {
    throw "REFUSING TO PACKAGE: Public/release packaging requires -ReleaseSourceMaterialsZip, -ReleaseSourceMaterialsSha256, and -ReleaseSourceUrl (pass -LocalDev for non-promotable local development builds)."
}
if ($hasAnyReleaseSourceParam -and -not $hasAllReleaseSourceParams) {
    throw "REFUSING TO PACKAGE: -ReleaseSourceMaterialsZip, -ReleaseSourceMaterialsSha256, and -ReleaseSourceUrl must all be provided together."
}
$materialsFullPath = ""
if ($hasAllReleaseSourceParams) {
    if (-not (Test-Path -LiteralPath $ReleaseSourceMaterialsZip -PathType Leaf)) {
        throw "REFUSING TO PACKAGE: Companion Windows LGPL source materials archive not found: $ReleaseSourceMaterialsZip"
    }
    $materialsFullPath = (Get-Item -LiteralPath $ReleaseSourceMaterialsZip -Force).FullName
}

$hasAzureDlib = -not [string]::IsNullOrWhiteSpace($AzureSigningDlibPath)
$hasAzureMeta = -not [string]::IsNullOrWhiteSpace($AzureSigningMetadataPath)
if ($hasAzureDlib -xor $hasAzureMeta) {
    throw "REFUSING TO PACKAGE: -AzureSigningDlibPath and -AzureSigningMetadataPath must both be provided together."
}
$signingModeCount = 0
if ($hasAzureDlib) { $signingModeCount++ }
if (-not [string]::IsNullOrWhiteSpace($CertThumbprint)) { $signingModeCount++ }
if (-not [string]::IsNullOrWhiteSpace($CertPfxPath)) { $signingModeCount++ }
if ($CreateTempSelfSignedCert) { $signingModeCount++ }
if ($signingModeCount -gt 1) {
    throw "REFUSING TO PACKAGE: Specify at most one signing source (-AzureSigningDlibPath/-AzureSigningMetadataPath, -CertThumbprint, -CertPfxPath, or -CreateTempSelfSignedCert)."
}
if ($hasAzureDlib) {
    if (-not (Test-Path -LiteralPath $AzureSigningDlibPath -PathType Leaf)) {
        throw "REFUSING TO PACKAGE: Azure Artifact Signing dlib not found: $AzureSigningDlibPath"
    }
    if (-not (Test-Path -LiteralPath $AzureSigningMetadataPath -PathType Leaf)) {
        throw "REFUSING TO PACKAGE: Azure Artifact Signing metadata JSON not found: $AzureSigningMetadataPath"
    }
    if (-not $SkipMsixPack -and (-not $PSBoundParameters.ContainsKey("Publisher") -or $Publisher -eq "CN=DialbirdDev")) {
        throw "REFUSING TO PACKAGE: Azure Artifact Signing cannot auto-sync <Identity Publisher>; pass an explicit non-dev -Publisher matching your Azure Artifact Signing certificate Subject DN."
    }
}
if ($SkipMsixPack -and [string]::IsNullOrWhiteSpace($OutputPortableZipPath)) {
    throw "REFUSING TO PACKAGE: -SkipMsixPack requires -OutputPortableZipPath."
}
if ($SkipMsixPack -and $RunWack) {
    throw "REFUSING TO PACKAGE: -RunWack cannot be combined with -SkipMsixPack."
}

$effectiveTimestampUrl = ""
if (-not $SkipTimestamp -and $signingModeCount -eq 1 -and -not $CreateTempSelfSignedCert) {
    if (-not [string]::IsNullOrWhiteSpace($TimestampUrl)) {
        $effectiveTimestampUrl = $TimestampUrl.Trim()
    } elseif ($hasAzureDlib) {
        $effectiveTimestampUrl = "http://timestamp.acs.microsoft.com"
    } else {
        $effectiveTimestampUrl = "http://timestamp.digicert.com"
    }
}

if ([string]::IsNullOrWhiteSpace($OutputMsixPath)) {
    $OutputMsixPath = Join-Path $distDir "DialbirdDesktop.msix"
}

# Resolve from the caller's PowerShell location before changing directories,
# signing, or staging any bytes. Recheck file identities at promotion time.
$outputFullPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputMsixPath)
$pythonExe = Get-ReleasePython
$pathArguments = @("-B", (Join-Path $scriptDir "verify_windows_lgpl_release.py"))
$jpackageInputDir = Join-Path $androidDir "app-desktop\build\jpackage-input"
$appImageParent = Join-Path $buildDir "app-image-out"
$agentPropsFile = Join-Path $buildDir "dialbird-dvr-agent.properties"
$customRuntime = Join-Path $buildDir "jlink-runtime"
$msixLayout = Join-Path $buildDir "msix-layout"
$wackOut = Join-Path $buildDir "wack-report.xml"
# Protect inputs and previously published outputs from the staging cleanup itself.
foreach ($stagingPath in @($jpackageInputDir, $appImageParent, $agentPropsFile, $customRuntime, $msixLayout)) {
    $pathArguments += @("--package-staging", $stagingPath)
}
if ($RunWack) { $pathArguments += @("--package-staging", $wackOut) }
if (-not $SkipMsixPack) { $pathArguments += @("--package-output", $outputFullPath) }
if (-not [string]::IsNullOrWhiteSpace($OutputPortableZipPath)) {
    $portableFullPath = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($OutputPortableZipPath)
    $pathArguments += @("--package-output", $portableFullPath)
}
foreach ($inputPath in @($materialsFullPath, $CertPfxPath, $AzureSigningDlibPath, $AzureSigningMetadataPath)) {
    if (-not [string]::IsNullOrWhiteSpace($inputPath)) {
        $pathArguments += @("--package-input", $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($inputPath))
    }
}
function Assert-DialbirdPackagePaths {
    $check = Invoke-ReleaseNativeCommand -FilePath $pythonExe -ArgumentList $pathArguments
    if ($check.ExitCode -ne 0) { throw "REFUSING TO PACKAGE: $($check.Output)" }
}
Assert-DialbirdPackagePaths

$jdkHome = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\jpackage.exe"))) {
    $env:JAVA_HOME
} else {
    Join-Path $env:LOCALAPPDATA "Android\Tools\jdk17"
}
$jpackageExe = Join-Path $jdkHome "bin\jpackage.exe"
$jlinkExe = Join-Path $jdkHome "bin\jlink.exe"
if (!(Test-Path $jpackageExe)) {
    throw "jpackage.exe not found at $jpackageExe"
}

function Find-WinSdkTool([string]$toolName, [string]$localPath) {
    if (Test-Path $localPath) { return $localPath }
    return Get-ChildItem "C:\Program Files (x86)\Windows Kits\10\bin" -Recurse -Filter $toolName -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -like "*\x64\$toolName" } |
        Select-Object -First 1 -ExpandProperty FullName
}

function Find-ForbiddenMarkersInFile([string]$filePath, [string[]]$markers) {
    if (-not $markers.Count) { return }
    $encoding = [Text.Encoding]::GetEncoding(28591) # One character per byte, including bytes above 0x7f.
    $overlap = ($markers | ForEach-Object { $_.Length } | Measure-Object -Maximum).Maximum - 1
    $found = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    $buffer = New-Object byte[] (256 * 1024)
    $tail = ""
    $stream = [IO.File]::OpenRead($filePath)
    try {
        while (($count = $stream.Read($buffer, 0, $buffer.Length)) -gt 0) {
            $window = $tail + $encoding.GetString($buffer, 0, $count)
            foreach ($marker in $markers) {
                if ($window.IndexOf($marker, [StringComparison]::OrdinalIgnoreCase) -ge 0) {
                    [void]$found.Add($marker)
                }
            }
            if ($found.Count -eq $markers.Count) { break }
            $tail = $window.Substring([Math]::Max(0, $window.Length - $overlap))
        }
    } finally {
        $stream.Dispose()
    }
    return @($found)
}

$mpvToolsDir = Join-Path $windowsDir ".tools\mpv-lgpl"
$libmpvDll = Join-Path $mpvToolsDir "libmpv-2.dll"
if (-not (Test-Path $libmpvDll)) {
    throw "LGPL libmpv-2.dll not found at $libmpvDll"
}

$makeAppxExe = Find-WinSdkTool "makeappx.exe" (Join-Path $windowsDir ".tools\winsdk\bin\10.0.28000.0\x64\makeappx.exe")
if (-not $SkipMsixPack -and -not $makeAppxExe) {
    throw "makeappx.exe not found"
}

$signToolExe = Find-WinSdkTool "signtool.exe" (Join-Path $windowsDir ".tools\winsdk\bin\10.0.28000.0\x64\signtool.exe")
if ($signingModeCount -gt 0 -and -not $signToolExe) {
    throw "SignTool.exe not found but signing was requested."
}

function Get-DialbirdSigningStore {
    param([string]$StoreThumbprint, [string]$RequestedScope)
    # Both temporary and imported certificates are created under CurrentUser.
    if ([string]::IsNullOrWhiteSpace($StoreThumbprint)) { return "CurrentUser" }
    return $RequestedScope
}
$signingStore = Get-DialbirdSigningStore -StoreThumbprint $CertThumbprint -RequestedScope $CertStoreScope

function Invoke-DialbirdSignTool {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [string]$Thumbprint = "",
        [string]$StoreScope = "CurrentUser",
        [string]$AzureDlibPath = "",
        [string]$AzureMetadataPath = "",
        [string]$Rfc3161TimestampUrl = ""
    )
    $signArgs = @("sign", "/v", "/fd", "SHA256")
    if (-not [string]::IsNullOrWhiteSpace($Rfc3161TimestampUrl)) {
        $signArgs += @("/tr", $Rfc3161TimestampUrl, "/td", "SHA256")
    }
    if (-not [string]::IsNullOrWhiteSpace($AzureDlibPath)) {
        $signArgs += @("/dlib", $AzureDlibPath, "/dmdf", $AzureMetadataPath)
    } else {
        $signArgs += @("/s", "My", "/sha1", $Thumbprint)
        if ($StoreScope -eq "LocalMachine") {
            $signArgs += "/sm"
        }
    }
    # jpackage emits launcher .exe stubs with the ReadOnly attribute set; clear ReadOnly so SignTool can write the Authenticode signature.
    $targetItem = Get-Item -LiteralPath $FilePath -ErrorAction Stop
    if ($targetItem.IsReadOnly) {
        $targetItem.IsReadOnly = $false
    }
    $signArgs += $FilePath
    $maxAttempts = 3
    for ($attempt = 1; $attempt -le $maxAttempts; $attempt++) {
        & $signToolExe @signArgs
        if ($LASTEXITCODE -eq 0) {
            return
        }
        if ($attempt -lt $maxAttempts) {
            Write-Warning "SignTool exited with $LASTEXITCODE on $FilePath (attempt $attempt/$maxAttempts); retrying briefly in case of transient AV/timestamp lock..."
            Start-Sleep -Seconds 2
        }
    }
    throw "SignTool failed ($LASTEXITCODE) while signing $FilePath"
}

# 1. Assert strict LGPL libmpv-2.dll & companion DLLs (no GPL or nonfree build markers).
Write-Host "Verifying LGPL-only libmpv-2.dll: $libmpvDll"
$gplMarkersConfigPath = Join-Path $androidDir "scripts\gpl-prohibited-markers.json"
if (-not (Test-Path -LiteralPath $gplMarkersConfigPath -PathType Leaf)) {
    throw "REFUSING TO PACKAGE: Canonical GPL marker table missing: $gplMarkersConfigPath"
}
$gplMarkersConfig = Get-Content -LiteralPath $gplMarkersConfigPath -Raw -Encoding UTF8 | ConvertFrom-Json
$gplMarkers = @($gplMarkersConfig.forbidden_gpl_markers)
if ($gplMarkers.Count -eq 0) {
    throw "REFUSING TO PACKAGE: Canonical GPL marker table is empty: $gplMarkersConfigPath"
}
$foreignWindowsOfferFiles = @($gplMarkersConfig.foreign_windows_offer_files | ForEach-Object { $_.ToLowerInvariant() })
$nativeInventory = Get-Content -LiteralPath (Join-Path $androidDir "app-desktop\src\main\resources\licenses\WINDOWS-NATIVE-INVENTORY.json") -Raw -Encoding UTF8 | ConvertFrom-Json
$dllsToScan = @(Get-Item -LiteralPath $libmpvDll)
if ($nativeInventory.PSObject.Properties["companion_dlls"]) {
    foreach ($pin in $nativeInventory.companion_dlls.PSObject.Properties) {
        if ($pin.Name -notmatch '^[a-zA-Z0-9_.+-]+\.dll$' -or $pin.Name -eq "libmpv-2.dll" -or $pin.Value -notmatch '^[a-fA-F0-9]{64}$') {
            throw "Invalid companion DLL inventory entry"
        }
        $companion = Get-Item -LiteralPath (Join-Path $mpvToolsDir $pin.Name)
        if ((Get-FileHash -LiteralPath $companion.FullName -Algorithm SHA256).Hash -ne $pin.Value) {
            throw "Companion DLL hash mismatch for $($pin.Name)"
        }
        $dllsToScan += $companion
    }
}
foreach ($dllFile in $dllsToScan) {
    $hits = Find-ForbiddenMarkersInFile -filePath $dllFile.FullName -markers $gplMarkers
    if ($hits.Count -gt 0) {
        throw "REFUSING TO PACKAGE: Found forbidden GPL/nonfree marker(s) '$($hits -join ', ')' in $($dllFile.FullName)"
    }
    if ($dllFile.Name.ToLowerInvariant().StartsWith("libmpv")) {
        $dllText = [System.Text.Encoding]::GetEncoding(28591).GetString([System.IO.File]::ReadAllBytes($dllFile.FullName))
        $featM = [regex]::Match($dllText, 'List of enabled features:\s*([^\x00\r\n]+)')
        if ($featM.Success -and (($featM.Groups[1].Value -split '\s+') -contains 'gpl')) {
            throw "REFUSING TO PACKAGE: Found forbidden mpv 'gpl' feature token in $($dllFile.FullName)"
        }
        $cfgM = [regex]::Match($dllText, 'Configuration:\s*([^\x00\r\n]+)')
        if (-not $cfgM.Success -or $cfgM.Groups[1].Value.IndexOf('-Dgpl=false', [System.StringComparison]::Ordinal) -lt 0) {
            throw "REFUSING TO PACKAGE: Missing positive LGPL evidence ('Configuration: ... -Dgpl=false') in $($dllFile.FullName)"
        }
    }
}
Write-Host "LGPL assertion passed across $($dllsToScan.Count) DLL(s) (no prohibited encoder or build markers detected)."

# 2. Stage Gradle JARs via a free temporary subst drive (avoids KMP/KSP comma-in-path bug).
if (-not $SkipGradleStage) {
    $substDrive = @("Z:", "Y:", "X:", "W:", "V:", "U:", "T:") | Where-Object { -not (Test-Path "$_\\") } | Select-Object -First 1
    if (-not $substDrive) {
        throw "No free drive letter (Z:-T:) available for temporary subst mount"
    }
    Write-Host "Staging desktop runtime JARs via Gradle (subst $substDrive)..."
    $env:JAVA_HOME = $jdkHome
    subst $substDrive $repoRoot
    if ($LASTEXITCODE -ne 0) {
        throw "Failed to mount subst $substDrive -> $repoRoot"
    }
    try {
        Push-Location "$substDrive\android"
        & .\gradlew.bat :app-desktop:stageDesktopJpackageInput --no-daemon --max-workers=2
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle :app-desktop:stageDesktopJpackageInput failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location -ErrorAction SilentlyContinue
        subst $substDrive /D 2>$null
    }
}
if (!(Test-Path $jpackageInputDir)) {
    throw "Staged jpackage input directory missing: $jpackageInputDir"
}

$mainJar = Get-ChildItem $jpackageInputDir -Filter "app-desktop*.jar" | Select-Object -First 1 -ExpandProperty Name
if (-not $mainJar) {
    throw "Could not find app-desktop*.jar in $jpackageInputDir"
}
# Packaging gate: the desktop jar must carry the shared assets copied from android/app/src/main/assets
# (sports/markets config for Cities & Leagues, and the LAN playlist editor page).
Add-Type -AssemblyName System.IO.Compression.FileSystem
$mainJarPath = Join-Path $jpackageInputDir $mainJar
$jarZip = [System.IO.Compression.ZipFile]::OpenRead($mainJarPath)
try {
    foreach ($requiredAsset in @("dialbird/default_sports_config.json", "dialbird/lan_editor.html")) {
        $assetEntry = $jarZip.GetEntry($requiredAsset)
        if ($null -eq $assetEntry -or $assetEntry.Length -le 0) {
            throw "REFUSING TO PACKAGE: $mainJar is missing bundled asset $requiredAsset"
        }
    }
} finally {
    $jarZip.Dispose()
}
Write-Host "Bundled desktop assets verified in $mainJar."

# Packaging gate for -SkipGradleStage too: only this target's native libraries may be staged.
$nativeJarRules = @(
    @{ Filter = "skiko-awt-runtime-all-*.jar"; Required = @("skiko-windows-x64.dll", "skiko-windows-x64.dll.sha256", "icudtl.dat") }
    @{ Filter = "sqlite-bundled-jvm-*.jar"; Required = @("natives/windows_x64/sqliteJni.dll") }
    @{ Filter = "jna-[0-9]*.jar"; Required = @("com/sun/jna/win32-x86-64/jnidispatch.dll") }
)
foreach ($rule in $nativeJarRules) {
    $nativeJars = @(Get-ChildItem -LiteralPath $jpackageInputDir -File | Where-Object { $_.Name -like $rule.Filter })
    if ($nativeJars.Count -ne 1) {
        throw "REFUSING TO PACKAGE: expected one $($rule.Filter) in $jpackageInputDir, found $($nativeJars.Count)"
    }
    $nativeZip = [System.IO.Compression.ZipFile]::OpenRead($nativeJars[0].FullName)
    try {
        foreach ($requiredEntry in $rule.Required) {
            $nativeEntry = $nativeZip.GetEntry($requiredEntry)
            if ($null -eq $nativeEntry -or $nativeEntry.Length -le 0) {
                throw "REFUSING TO PACKAGE: $($nativeJars[0].Name) is missing $requiredEntry"
            }
        }
        $foreignEntries = @($nativeZip.Entries | Where-Object {
                $_.FullName -match '\.(a|dll|dylib|jnilib|so)(\.sha256)?$' -and $rule.Required -notcontains $_.FullName
            })
        if ($foreignEntries.Count -gt 0) {
            throw "REFUSING TO PACKAGE: $($nativeJars[0].Name) contains $($foreignEntries[0].FullName) for another target"
        }
    } finally {
        $nativeZip.Dispose()
    }
}
Write-Host "Native libraries in staged jars match Windows x64."

# 3. Build dual-launcher app-image (`DialbirdDesktop.exe` + `dialbird-dvr-agent.exe`) via jpackage.
if (Test-Path $appImageParent) {
    Remove-Item $appImageParent -Recurse -Force
}
New-Item -ItemType Directory -Path $appImageParent -Force | Out-Null

# Zero-arg MSIX StartupTask launch defaults cleanly to `--daemon` in DvrAgentMainKt while preserving
# explicit `--probe` / `--record` / `--recover` / `--daemon` invocations via AppExecutionAlias.
@(
    "main-class=com.dialbird.app.windows.agent.DvrAgentMainKt"
    "java-options=-Dfile.encoding=UTF-8 -Xmx384m"
) | Set-Content -Path $agentPropsFile -Encoding ASCII

if (Test-Path $customRuntime) {
    Remove-Item $customRuntime -Recurse -Force
}
# The ZIP and MSIX compress an uncompressed runtime image better than one that jlink has already compressed.
Write-Host "Building trimmed JVM runtime with jlink..."
& $jlinkExe `
    --add-modules "java.base,java.desktop,java.logging,java.management,java.naming,java.security.jgss,java.xml,jdk.accessibility,jdk.charsets,jdk.crypto.ec,jdk.crypto.mscapi,jdk.localedata,jdk.unsupported" `
    --strip-debug `
    --no-header-files `
    --no-man-pages `
    --strip-native-commands `
    "--include-locales=en,es,fr,pt,hi,ar,zh" `
    "--exclude-files=**/jvm.lib" `
    --compress=0 `
    --output $customRuntime
if ($LASTEXITCODE -ne 0) {
    throw "jlink failed ($LASTEXITCODE)"
}

# Verify OpenJDK Classpath Exception legal notices are present inside the trimmed jlink runtime.
$legalBaseDir = Join-Path $customRuntime "legal\java.base"
$assemblyExceptionFile = Join-Path $legalBaseDir "ASSEMBLY_EXCEPTION"
$javaBaseLicenseFile = Join-Path $legalBaseDir "LICENSE"
if (-not (Test-Path -LiteralPath $assemblyExceptionFile -PathType Leaf)) {
    throw "REFUSING TO PACKAGE: OpenJDK Classpath Exception file missing after jlink: $assemblyExceptionFile"
}
if ((Get-Item -LiteralPath $assemblyExceptionFile).Length -le 0) {
    throw "REFUSING TO PACKAGE: OpenJDK Classpath Exception file is empty: $assemblyExceptionFile"
}
$assemblyExceptionText = Get-Content -LiteralPath $assemblyExceptionFile -Raw -Encoding UTF8
if ($assemblyExceptionText -notmatch 'Classpath') {
    throw "REFUSING TO PACKAGE: Expected Classpath Exception notice missing from $assemblyExceptionFile"
}
if (-not (Test-Path -LiteralPath $javaBaseLicenseFile -PathType Leaf) -or (Get-Item -LiteralPath $javaBaseLicenseFile).Length -le 0) {
    throw "REFUSING TO PACKAGE: OpenJDK legal LICENSE missing after jlink: $javaBaseLicenseFile"
}

# Windows trust store (SunMSCAPI "Windows-ROOT") and Java Access Bridge must be present in the runtime.
$runtimeReleaseFile = Join-Path $customRuntime "release"
$runtimeModulesLine = (Get-Content -LiteralPath $runtimeReleaseFile -Encoding UTF8 | Where-Object { $_ -like "MODULES=*" } | Select-Object -First 1)
foreach ($requiredModule in @("jdk.crypto.mscapi", "jdk.accessibility")) {
    if (-not $runtimeModulesLine -or ($runtimeModulesLine -notmatch "(^|[`" ])$([regex]::Escape($requiredModule))([`" ]|$)")) {
        throw "REFUSING TO PACKAGE: jlink runtime is missing module $requiredModule ($runtimeReleaseFile)"
    }
}
$accessBridgeDll = Join-Path $customRuntime "bin\windowsaccessbridge-64.dll"
if (-not (Test-Path -LiteralPath $accessBridgeDll -PathType Leaf)) {
    throw "REFUSING TO PACKAGE: Java Access Bridge DLL missing from jlink runtime: $accessBridgeDll"
}
# Enable the Access Bridge for the bundled runtime so screen readers work without `jabswitch -enable`.
$runtimeConfDir = Join-Path $customRuntime "conf"
New-Item -ItemType Directory -Path $runtimeConfDir -Force | Out-Null
@(
    "assistive_technologies=com.sun.java.accessibility.AccessBridge"
    "screen_magnifier_present=true"
) | Set-Content -Path (Join-Path $runtimeConfDir "accessibility.properties") -Encoding ASCII

$desktopArtwork = Join-Path $androidDir "app-desktop\build\generated\desktop-artwork"
$iconFile = Join-Path $desktopArtwork "DialbirdDesktop.ico"
if (-not (Test-Path -LiteralPath $iconFile -PathType Leaf)) {
    throw "Desktop artwork missing. Run :app-desktop:stageDesktopJpackageInput before packaging."
}
$jpkgArgs = @(
    "--type", "app-image",
    "--name", "DialbirdDesktop",
    "--app-version", ($Version -replace '^(\d+\.\d+\.\d+)\.\d+$', '$1'),
    "--vendor", "Dialbird",
    "--input", $jpackageInputDir,
    "--main-jar", $mainJar,
    "--main-class", "com.dialbird.app.windows.desktop.DesktopMainKt",
    "--java-options", "-Dfile.encoding=UTF-8 -Xmx1536m",
    "--add-launcher", "dialbird-dvr-agent=$agentPropsFile",
    "--runtime-image", $customRuntime,
    "--dest", $appImageParent
)
if (Test-Path $iconFile) {
    $jpkgArgs += @("--icon", $iconFile)
}

Write-Host "Running jpackage --type app-image..."
& $jpackageExe @jpkgArgs
if ($LASTEXITCODE -ne 0) {
    throw "jpackage failed ($LASTEXITCODE)"
}

$packagedAppRoot = Join-Path $appImageParent "DialbirdDesktop"
if (!(Test-Path (Join-Path $packagedAppRoot "DialbirdDesktop.exe"))) {
    throw "DialbirdDesktop.exe missing in jpackage output"
}
if (!(Test-Path (Join-Path $packagedAppRoot "dialbird-dvr-agent.exe"))) {
    throw "dialbird-dvr-agent.exe missing in jpackage output"
}

# 4. Assemble MSIX layout with LGPL libmpv-2.dll, licenses, AppxManifest.xml, and Assets.
if (Test-Path $msixLayout) {
    Remove-Item $msixLayout -Recurse -Force
}
New-Item -ItemType Directory -Path $msixLayout -Force | Out-Null

Copy-Item "$packagedAppRoot\*" -Destination $msixLayout -Recurse -Force
# Avoid duplicating licenses under app\licenses (root licenses\ next to DialbirdDesktop.exe is authoritative).
$duplicateAppLicenses = Join-Path $msixLayout "app\licenses"
if (Test-Path -LiteralPath $duplicateAppLicenses) {
    Remove-Item -LiteralPath $duplicateAppLicenses -Recurse -Force
}
$msixAssemblyException = Join-Path $msixLayout "runtime\legal\java.base\ASSEMBLY_EXCEPTION"
if (-not (Test-Path -LiteralPath $msixAssemblyException -PathType Leaf) -or (Get-Item -LiteralPath $msixAssemblyException).Length -le 0) {
    throw "REFUSING TO PACKAGE: runtime\legal\java.base\ASSEMBLY_EXCEPTION missing in staged MSIX layout: $msixAssemblyException"
}
# Stage LGPL libmpv-2.dll and any companion DLLs alongside DialbirdDesktop.exe & dialbird-dvr-agent.exe
# (LibMpvNative searches the executable directory first, avoiding duplicates in app\).
Copy-Item $libmpvDll -Destination (Join-Path $msixLayout "libmpv-2.dll") -Force
foreach ($dllFile in $dllsToScan) {
    if ($dllFile.Name -ne "libmpv-2.dll") {
        Copy-Item $dllFile.FullName -Destination (Join-Path $msixLayout $dllFile.Name) -Force
    }
}

$srcLicenses = Join-Path $androidDir "app-desktop\src\main\resources\licenses"
if (-not (Test-Path -LiteralPath $srcLicenses -PathType Container)) {
    throw "REFUSING TO PACKAGE: Required desktop licenses directory missing: $srcLicenses"
}
if (Test-Path -LiteralPath (Join-Path $srcLicenses "GPL-3.0.txt")) {
    throw "REFUSING TO PACKAGE: Forbidden GPL-3.0.txt found in $srcLicenses"
}
$requiredLicenses = @(
    "THIRD-PARTY-NOTICES.txt",
    "WINDOWS-NATIVE-INVENTORY.json",
    "Apache-2.0.txt",
    "LGPL-2.1.txt",
    "LGPL-3.0.txt",
    "LGPL-3.0-GPL-reference.txt",
    "OFL-IBM-Plex-Sans.txt"
)
$dstLicenses = Join-Path $msixLayout "licenses"
if (Test-Path -LiteralPath $dstLicenses) {
    Remove-Item -LiteralPath $dstLicenses -Recurse -Force
}
New-Item -ItemType Directory -Path $dstLicenses -Force | Out-Null
$dstOfferPath = Join-Path $dstLicenses "WINDOWS-NATIVE-SOURCE-OFFER.txt"
foreach ($licName in $requiredLicenses) {
    $srcLic = Join-Path $srcLicenses $licName
    if (-not (Test-Path -LiteralPath $srcLic -PathType Leaf) -or (Get-Item -LiteralPath $srcLic).Length -le 0) {
        throw "REFUSING TO PACKAGE: Missing or empty required source license file: $srcLic"
    }
    $dstLic = Join-Path $dstLicenses $licName
    Copy-Item -LiteralPath $srcLic -Destination $dstLic -Force
    if (-not (Test-Path -LiteralPath $dstLic -PathType Leaf) -or (Get-Item -LiteralPath $dstLic).Length -le 0) {
        throw "REFUSING TO PACKAGE: Missing or empty required license file in MSIX layout: $dstLic"
    }
}
$stagedForeignOffers = @(Get-ChildItem -LiteralPath $msixLayout -Recurse -File | Where-Object {
    $foreignWindowsOfferFiles -contains $_.Name.ToLowerInvariant()
})
if ($stagedForeignOffers.Count -gt 0) {
    throw "REFUSING TO PACKAGE: Foreign-OS source offer/inventory found in Windows layout: $($stagedForeignOffers[0].FullName)"
}

# 4b. Resolve signing identity BEFORE staging AppxManifest.xml and packing binaries so:
#   - <Identity Publisher="..."> matches the chosen certificate's exact Subject DN when not overridden;
#   - DialbirdDesktop.exe & dialbird-dvr-agent.exe are signed before packing BOTH Portable ZIP and MSIX.
$tempCertCreated = $null
$transientImportedThumbprints = @()
$signThumbprint = ""
$resolvedCertSubject = ""
$publisherExplicit = $PSBoundParameters.ContainsKey("Publisher")

$txId = [System.Guid]::NewGuid().ToString("N")
$stagedMsixPath = Join-Path $buildDir "DialbirdDesktop.staged.$txId.msix"
$outputParent = Split-Path -Parent $outputFullPath
function Publish-VerifiedOutputs {
    param([object[]]$Outputs, [string]$Transaction)
    $locks = @()
    $changes = @()
    try {
        $directories = $Outputs | ForEach-Object { Split-Path -Parent $_.Destination } | Sort-Object -Unique
        foreach ($directory in $directories) {
            $locks += Enter-ReleasePublishLock -Directory $directory
        }
        Assert-DialbirdPackagePaths
        foreach ($product in $Outputs) {
            $dest = $product.Destination
            $source = $product.Source
            if ((Get-FileHash -LiteralPath $source -Algorithm SHA256 -ErrorAction Stop).Hash -ne $product.Hash) {
                throw "Staged product changed before promotion: $source"
            }
            $backup = "$dest.bak.$Transaction"
            $change = [pscustomobject]@{ Destination = $dest; Backup = $backup; New = $false }
            if ([IO.File]::Exists($dest)) {
                $changes += $change
                [IO.File]::Replace($source, $dest, $backup)
            } else {
                [IO.File]::Move($source, $dest)
                $change.New = $true
                $changes += $change
            }
            if ((Get-FileHash -LiteralPath $dest -Algorithm SHA256 -ErrorAction Stop).Hash -ne $product.Hash) {
                throw "Promoted product hash mismatch: $dest"
            }
        }
    } catch {
        $failure = $_
        foreach ($change in $changes) {
            try {
                if ($change.New) {
                    [IO.File]::Delete($change.Destination)
                } elseif ([IO.File]::Exists($change.Backup)) {
                    if ([IO.File]::Exists($change.Destination)) {
                        [IO.File]::Replace($change.Backup, $change.Destination, [NullString]::Value)
                    } else {
                        [IO.File]::Move($change.Backup, $change.Destination)
                    }
                }
            } catch {
                Write-Warning "Rollback requires manual recovery for $($change.Destination) from $($change.Backup): $_"
            }
        }
        throw $failure
    } finally {
        foreach ($heldLock in $locks) { $heldLock.Dispose() }
    }
    foreach ($change in $changes) {
        try { [IO.File]::Delete($change.Backup) } catch {
            Write-Warning "Verified outputs published. Could not remove $($change.Backup): $_"
        }
        Write-Host "SUCCESS: Built $($change.Destination)"
    }
}
$pendingOutputs = @()
$promoteTempPath = Join-Path $outputParent ".DialbirdDesktop.$txId.tmp.msix"
$stagedPortablePath = Join-Path $buildDir "DialbirdDesktop.staged.$txId.portable.zip"
$portableLayoutDir = Join-Path $buildDir "portable-stage.$txId"

try {
    if ($CreateTempSelfSignedCert) {
        $tempCert = New-SelfSignedCertificate -Type Custom -Subject $Publisher `
            -KeyUsage DigitalSignature -FriendlyName "Dialbird Temporary Dev Cert" `
            -CertStoreLocation "Cert:\CurrentUser\My" `
            -TextExtension @("2.5.29.37={text}1.3.6.1.5.5.7.3.3", "2.5.29.19={text}")
        $tempCertCreated = $tempCert
        $signThumbprint = $tempCert.Thumbprint
        $resolvedCertSubject = $tempCert.Subject
    } elseif (-not [string]::IsNullOrWhiteSpace($CertThumbprint)) {
        $cleanThumb = ($CertThumbprint -replace '[^0-9A-Fa-f]', '').ToUpperInvariant()
        if ($cleanThumb.Length -ne 40) {
            throw "REFUSING TO PACKAGE: Invalid -CertThumbprint '$CertThumbprint' (expected 40 hex SHA-1 characters)."
        }
        $storePath = "Cert:\$CertStoreScope\My\$cleanThumb"
        $storeCert = Get-Item -LiteralPath $storePath -ErrorAction SilentlyContinue
        if ($null -eq $storeCert) {
            throw "REFUSING TO PACKAGE: Signing certificate not found at $storePath"
        }
        if (-not $storeCert.HasPrivateKey) {
            throw "REFUSING TO PACKAGE: Signing certificate at $storePath has no accessible private key (ensure USB HSM token/smartcard is inserted)."
        }
        $signThumbprint = $storeCert.Thumbprint
        $resolvedCertSubject = $storeCert.Subject
    } elseif (-not [string]::IsNullOrWhiteSpace($CertPfxPath)) {
        if (-not (Test-Path -LiteralPath $CertPfxPath -PathType Leaf)) {
            throw "Signing PFX certificate not found: $CertPfxPath"
        }
        $existingThumbprints = @(Get-ChildItem "Cert:\CurrentUser\My" -ErrorAction SilentlyContinue | Select-Object -ExpandProperty Thumbprint)
        $importParams = @{
            FilePath          = $CertPfxPath
            CertStoreLocation = "Cert:\CurrentUser\My"
        }
        if ($null -ne $CertPassword) { $importParams["Password"] = $CertPassword }
        $importedCerts = @(Import-PfxCertificate @importParams)
        $transientImportedThumbprints = @($importedCerts | Where-Object {
            $_.HasPrivateKey -and $_.Thumbprint -notin $existingThumbprints
        } | Select-Object -ExpandProperty Thumbprint -Unique)
        $signingCert = $importedCerts | Where-Object { $_.HasPrivateKey } | Select-Object -First 1
        if ($null -eq $signingCert) {
            throw "Imported PFX certificate did not contain a private key: $CertPfxPath"
        }
        $signThumbprint = $signingCert.Thumbprint
        $resolvedCertSubject = $signingCert.Subject
    }

    if (-not [string]::IsNullOrWhiteSpace($resolvedCertSubject)) {
        if (-not $publisherExplicit) {
            $Publisher = $resolvedCertSubject
            Write-Host "Auto-synced MSIX <Identity Publisher> from signing certificate Subject: $Publisher"
        } elseif ($Publisher -ne $resolvedCertSubject) {
            throw "REFUSING TO PACKAGE: Explicit -Publisher '$Publisher' does not exactly match signing certificate Subject '$resolvedCertSubject'."
        }
    }

    if ($Version -notmatch '^\d+\.\d+\.\d+\.\d+$') {
        throw "Invalid MSIX Version '$Version' (expected A.B.C.D)"
    }
    $verifyWindowsLgplPy = Join-Path $scriptDir "verify_windows_lgpl_release.py"
    $stagedInventoryPath = Join-Path $dstLicenses "WINDOWS-NATIVE-INVENTORY.json"
    $stagedNoticesPath = Join-Path $dstLicenses "THIRD-PARTY-NOTICES.txt"
    $appVersionShort = $Version -replace '^(\d+\.\d+\.\d+)\.\d+$', '$1'
    # Fail closed: Python 3 is always required so LGPL & release media verifiers are never skipped (VP0-11).
    if (-not $SkipStaticGuards) {
        Write-Host "Running static LGPL, version-drift & 7-locale parity guard..."
        $ciGuardsPy = Join-Path $androidDir "scripts\ci_guards.py"
        Push-Location $repoRoot
        try {
            $staticGuardResult = Invoke-ReleaseNativeCommand -FilePath $pythonExe -ArgumentList @("-B", $ciGuardsPy, "static")
        } finally {
            Pop-Location
        }
        if ($staticGuardResult.ExitCode -ne 0) {
            $detail = if ($staticGuardResult.Output) { ": $($staticGuardResult.Output)" } else { "" }
            throw "ci_guards.py static failed before packaging (exit $($staticGuardResult.ExitCode))$detail"
        }
        if ($staticGuardResult.Output) {
            Write-Host $staticGuardResult.Output
        }
    }
    Write-Host "Running Windows LGPL preflight verifier on staged layout..."
    $lgplLocalArgs = @(
        "-B", $verifyWindowsLgplPy,
        "--verify-local",
        "--inventory", $stagedInventoryPath,
        "--notices", $stagedNoticesPath,
        "--dll", $libmpvDll
    )
    $lgplLocalResult = Invoke-ReleaseNativeCommand -FilePath $pythonExe -ArgumentList $lgplLocalArgs
    if ($lgplLocalResult.ExitCode -ne 0) {
        $detail = if ($lgplLocalResult.Output) { ": $($lgplLocalResult.Output)" } else { "" }
        throw "verify_windows_lgpl_release.py --verify-local failed on staged layout (exit $($lgplLocalResult.ExitCode))$detail"
    }
    if ($lgplLocalResult.Output) {
        Write-Host $lgplLocalResult.Output
    }
    if ($hasAllReleaseSourceParams) {
        Write-Host "Verifying Windows LGPL companion source materials & staging WINDOWS-NATIVE-SOURCE-OFFER.txt..."
        $lgplMaterialsArgs = @(
            "-B", $verifyWindowsLgplPy,
            "--verify-materials", $materialsFullPath,
            "--inventory", $stagedInventoryPath,
            "--notices", $stagedNoticesPath,
            "--expected-sha256", $ReleaseSourceMaterialsSha256.Trim(),
            "--source-url", $ReleaseSourceUrl.Trim(),
            "--app-version", $appVersionShort,
            "--write-offer", $dstOfferPath
        )
        $lgplMaterialsResult = Invoke-ReleaseNativeCommand -FilePath $pythonExe -ArgumentList $lgplMaterialsArgs
        if ($lgplMaterialsResult.ExitCode -ne 0) {
            $detail = if ($lgplMaterialsResult.Output) { ": $($lgplMaterialsResult.Output)" } else { "" }
            throw "verify_windows_lgpl_release.py --verify-materials failed before packaging (exit $($lgplMaterialsResult.ExitCode))$detail"
        }
        if (-not (Test-Path -LiteralPath $dstOfferPath -PathType Leaf) -or (Get-Item -LiteralPath $dstOfferPath).Length -le 0) {
            throw "REFUSING TO PACKAGE: Expected $dstOfferPath was not created before packaging."
        }
        if ($lgplMaterialsResult.Output) {
            Write-Host $lgplMaterialsResult.Output
        }
    }

    function Invoke-WindowsLgplArchiveVerify {
        param(
            [Parameter(Mandatory = $true)][string]$ArchivePath,
            [Parameter(Mandatory = $true)][string]$ArchiveLabel
        )
        $lgplArchiveArgs = @(
            "-B", $verifyWindowsLgplPy,
            "--verify-local",
            "--inventory", $stagedInventoryPath,
            "--notices", $stagedNoticesPath,
            "--dll", $libmpvDll,
            "--msix", $ArchivePath
        )
        if ($hasAllReleaseSourceParams) {
            $lgplArchiveArgs += @(
                "--verify-materials", $materialsFullPath,
                "--expected-sha256", $ReleaseSourceMaterialsSha256.Trim(),
                "--source-url", $ReleaseSourceUrl.Trim(),
                "--app-version", $appVersionShort,
                "--require-msix-offer"
            )
        }
        $lgplArchiveResult = Invoke-ReleaseNativeCommand -FilePath $pythonExe -ArgumentList $lgplArchiveArgs
        if ($lgplArchiveResult.ExitCode -ne 0) {
            $detail = if ($lgplArchiveResult.Output) { ": $($lgplArchiveResult.Output)" } else { "" }
            throw "verify_windows_lgpl_release.py failed on $ArchiveLabel (exit $($lgplArchiveResult.ExitCode))$detail"
        }
        if ($lgplArchiveResult.Output) {
            Write-Host $lgplArchiveResult.Output
        }
    }

    # Pre-pack signing of launcher executables (`DialbirdDesktop.exe`, `dialbird-dvr-agent.exe`) so both
    # Portable ZIP and MSIX ship Authenticode-signed stubs (mitigating Defender false positives on unsigned jpackage stubs).
    if ($signingModeCount -gt 0) {
        foreach ($exeName in @("DialbirdDesktop.exe", "dialbird-dvr-agent.exe")) {
            $exePath = Join-Path $msixLayout $exeName
            if (Test-Path -LiteralPath $exePath -PathType Leaf) {
                Write-Host "Pre-signing launcher executable $exeName (timestamp=$(if ($effectiveTimestampUrl) { $effectiveTimestampUrl } else { 'none' }))..."
                Invoke-DialbirdSignTool `
                    -FilePath $exePath `
                    -Thumbprint $signThumbprint `
                    -StoreScope $signingStore `
                    -AzureDlibPath $AzureSigningDlibPath `
                    -AzureMetadataPath $AzureSigningMetadataPath `
                    -Rfc3161TimestampUrl $effectiveTimestampUrl
            }
        }
    }

    # Optional Portable ZIP output (built from the same LGPL-verified, pre-signed layout BEFORE adding MSIX-only AppxManifest/Assets).
    if (-not [string]::IsNullOrWhiteSpace($OutputPortableZipPath)) {
        $portableParent = Split-Path -Parent $portableFullPath
        if (-not [string]::IsNullOrWhiteSpace($portableParent)) {
            New-Item -ItemType Directory -Path $portableParent -Force | Out-Null
        }
        # Staging beside the destination keeps each promotion on one volume.
        $stagedPortablePath = Join-Path $portableParent ".DialbirdDesktop.$txId.staged.zip"
        $portableRootDir = Join-Path $portableLayoutDir "DialbirdDesktop"
        New-Item -ItemType Directory -Path $portableRootDir -Force | Out-Null
        Copy-Item "$msixLayout\*" -Destination $portableRootDir -Recurse -Force
        if (Test-Path -LiteralPath $stagedPortablePath) {
            Remove-Item -LiteralPath $stagedPortablePath -Force
        }
        Write-Host "Packing Windows Portable ZIP (POSIX forward-slash entries) -> $stagedPortablePath"
        Compress-DirectoryPosixZip -SourceDirectory $portableLayoutDir -DestinationZip $stagedPortablePath
        if (-not (Test-Path -LiteralPath $stagedPortablePath -PathType Leaf) -or (Get-Item -LiteralPath $stagedPortablePath).Length -le 0) {
            throw "Portable ZIP creation produced missing or empty archive at $stagedPortablePath"
        }
        Write-Host "Running pre-promotion media/license verification on staged Portable ZIP..."
        Test-ReleaseArchiveMedia -Packages @($stagedPortablePath)
        $verifyPy = Join-Path $androidDir "scripts\verify-release-media.py"
        $portableVerifyResult = Invoke-ReleaseNativeCommand -FilePath $pythonExe -ArgumentList @("-B", $verifyPy, $stagedPortablePath)
        if ($portableVerifyResult.ExitCode -ne 0) {
            $detail = if ($portableVerifyResult.Output) { ": $($portableVerifyResult.Output)" } else { "" }
            throw "verify-release-media.py failed on staged Portable ZIP (exit $($portableVerifyResult.ExitCode))$detail"
        }
        if ($portableVerifyResult.Output) {
            Write-Host $portableVerifyResult.Output
        }
        Invoke-WindowsLgplArchiveVerify -ArchivePath $stagedPortablePath -ArchiveLabel "staged Portable ZIP"
        $pendingOutputs += [pscustomobject]@{
            Source = $stagedPortablePath
            Destination = $portableFullPath
            Hash = (Get-FileHash -LiteralPath $stagedPortablePath -Algorithm SHA256).Hash
        }
    }

    if (-not $SkipMsixPack) {
        $manifestSrcPath = Join-Path $windowsDir "packaging\AppxManifest.xml"
        [xml]$manifestXml = Get-Content -LiteralPath $manifestSrcPath -Raw -Encoding UTF8
        $nsMgr = New-Object System.Xml.XmlNamespaceManager($manifestXml.NameTable)
        $nsMgr.AddNamespace("appx", "http://schemas.microsoft.com/appx/manifest/foundation/windows10")
        $identityNode = $manifestXml.SelectSingleNode("/appx:Package/appx:Identity", $nsMgr)
        if ($null -eq $identityNode) {
            throw "REFUSING TO PACKAGE: Missing <Identity> element in $manifestSrcPath"
        }
        $identityNode.SetAttribute("Publisher", $Publisher)
        $identityNode.SetAttribute("Version", $Version)
        if ($identityNode.GetAttribute("Publisher") -ne $Publisher -or $identityNode.GetAttribute("Version") -ne $Version) {
            throw "REFUSING TO PACKAGE: Failed to update <Identity> Publisher/Version in staged AppxManifest.xml"
        }
        $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
        $manifestOutPath = Join-Path $msixLayout "AppxManifest.xml"
        $xmlWriterSettings = New-Object System.Xml.XmlWriterSettings
        $xmlWriterSettings.Encoding = $utf8NoBom
        $xmlWriterSettings.Indent = $true
        $xmlWriterSettings.NewLineChars = "`n"
        $xmlWriter = [System.Xml.XmlWriter]::Create($manifestOutPath, $xmlWriterSettings)
        try {
            $manifestXml.Save($xmlWriter)
        } finally {
            $xmlWriter.Dispose()
        }

        $makePriExe = Find-WinSdkTool "makepri.exe" (Join-Path $windowsDir ".tools\winsdk\bin\10.0.28000.0\x64\makepri.exe")
        if (-not $makePriExe) { throw "makepri.exe not found" }
        $tileRoot = Join-Path $desktopArtwork "msix"
        $assetsSrc = Join-Path $tileRoot "Assets"
        $assetsDst = Join-Path $msixLayout "Assets"
        New-Item -ItemType Directory -Path $assetsDst -Force | Out-Null
        foreach ($logo in "StoreLogo", "Square44x44Logo", "Square150x150Logo", "Wide310x150Logo") {
            foreach ($scale in 100, 125, 150, 200, 400) {
                $asset = Join-Path $assetsSrc "$logo.scale-$scale.png"
                if (-not (Test-Path -LiteralPath $asset -PathType Leaf)) { throw "Missing tile $asset" }
                Copy-Item -LiteralPath $asset -Destination $assetsDst -Force
            }
        }
        # File qualifiers in a loose MakeAppx layout need a resource index for Windows to resolve the manifest URIs.
        $priConfig = Join-Path $windowsDir "packaging\desktop-priconfig.xml"
        $pri = Join-Path $msixLayout "resources.pri"
        & $makePriExe new /pr $tileRoot /cf $priConfig /mn $manifestOutPath /of $pri /o
        if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $pri -PathType Leaf)) {
            throw "Failed to index scaled Windows logos ($LASTEXITCODE)"
        }

        # 5-7. Stage MSIX, sign, validate WACK when requested, and atomically promote $OutputMsixPath only after all gates pass.
        if (-not [string]::IsNullOrWhiteSpace($outputParent)) {
            New-Item -ItemType Directory -Path $outputParent -Force | Out-Null
        }

        Write-Host "Packing staged MSIX with MakeAppx.exe -> $stagedMsixPath"
        & $makeAppxExe pack /d $msixLayout /p $stagedMsixPath /o
        if ($LASTEXITCODE -ne 0) {
            throw "MakeAppx pack failed ($LASTEXITCODE)"
        }
        if (-not (Test-Path -LiteralPath $stagedMsixPath -PathType Leaf) -or (Get-Item -LiteralPath $stagedMsixPath).Length -le 0) {
            throw "MakeAppx produced missing or empty MSIX at $stagedMsixPath"
        }

        if ($signingModeCount -gt 0) {
            Write-Host "Signing staged MSIX with SignTool.exe (timestamp=$(if ($effectiveTimestampUrl) { $effectiveTimestampUrl } else { 'none' }))..."
            Invoke-DialbirdSignTool `
                -FilePath $stagedMsixPath `
                -Thumbprint $signThumbprint `
                -StoreScope $signingStore `
                -AzureDlibPath $AzureSigningDlibPath `
                -AzureMetadataPath $AzureSigningMetadataPath `
                -Rfc3161TimestampUrl $effectiveTimestampUrl
        }

        if ($RunWack) {
            $appcert = "C:\Program Files (x86)\Windows Kits\10\App Certification Kit\appcert.exe"
            if (-not (Test-Path -LiteralPath $appcert -PathType Leaf)) {
                $appcert = Find-WinSdkTool "appcert.exe" $appcert
            }
            if (-not $appcert) {
                $appcert = Get-Command "appcert.exe" -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty Source
            }
            if (-not $appcert -or -not (Test-Path -LiteralPath $appcert -PathType Leaf)) {
                throw "Windows App Certification Kit (appcert.exe) is required when -RunWack is specified, but was not found."
            }
            if (Test-Path -LiteralPath $wackOut) {
                Remove-Item -LiteralPath $wackOut -Force
            }
            Write-Host "Running Windows App Certification Kit..."
            & $appcert test -appxpackagepath $stagedMsixPath -reportoutputpath $wackOut
            if ($LASTEXITCODE -ne 0) {
                throw "Windows App Certification Kit (WACK) failed with exit code $LASTEXITCODE; inspect $wackOut"
            }
            if (-not (Test-Path -LiteralPath $wackOut -PathType Leaf)) {
                throw "Windows App Certification Kit (WACK) did not produce expected report at $wackOut"
            }
            try {
                [xml]$wackXml = Get-Content -LiteralPath $wackOut -Raw -Encoding UTF8
                $overallResult = $wackXml.DocumentElement.GetAttribute("OVERALL_RESULT")
                if ([string]::IsNullOrWhiteSpace($overallResult) -or $overallResult.Trim().ToUpperInvariant() -ne "PASS") {
                    throw "Windows App Certification Kit (WACK) reported OVERALL_RESULT='$overallResult' in $wackOut"
                }
            } catch [System.Xml.XmlException] {
                throw "Windows App Certification Kit (WACK) produced invalid XML report at $wackOut"
            }
        }

        $stagedHash = (Get-FileHash -LiteralPath $stagedMsixPath -Algorithm SHA256).Hash
        Copy-Item -LiteralPath $stagedMsixPath -Destination $promoteTempPath -Force
        $copiedHash = (Get-FileHash -LiteralPath $promoteTempPath -Algorithm SHA256).Hash
        if ($copiedHash -ne $stagedHash) {
            throw "Staged MSIX integrity check failed before promotion ($copiedHash != $stagedHash)"
        }

        Write-Host "Running pre-promotion recursive media, nested-JAR, license & locale verification on staged MSIX..."
        Test-ReleaseArchiveMedia -Packages @($promoteTempPath)

        $verifyPy = Join-Path $androidDir "scripts\verify-release-media.py"
        $verifyResult = Invoke-ReleaseNativeCommand -FilePath $pythonExe -ArgumentList @("-B", $verifyPy, $promoteTempPath)
        if ($verifyResult.ExitCode -ne 0) {
            $detail = if ($verifyResult.Output) { ": $($verifyResult.Output)" } else { "" }
            throw "verify-release-media.py failed on staged MSIX (exit $($verifyResult.ExitCode))$detail"
        }
        if ($verifyResult.Output) {
            Write-Host $verifyResult.Output
        }

        Invoke-WindowsLgplArchiveVerify -ArchivePath $promoteTempPath -ArchiveLabel "signed MSIX"

        $pendingOutputs += [pscustomobject]@{ Source = $promoteTempPath; Destination = $outputFullPath; Hash = $stagedHash }
    }
    Publish-VerifiedOutputs -Outputs $pendingOutputs -Transaction $txId
} finally {
    if ($tempCertCreated -and -not $KeepTempCert) {
        $transientImportedThumbprints += $tempCertCreated.Thumbprint
    }
    foreach ($thumbprint in $transientImportedThumbprints) {
        try {
            Remove-Item -LiteralPath "Cert:\CurrentUser\My\$thumbprint" -DeleteKey -Force -ErrorAction Stop
        } catch {
            Write-Warning "Unable to remove temporary signing certificate and private key ($thumbprint). Check the CurrentUser signing store."
        }
    }
    if (Test-Path -LiteralPath $promoteTempPath) {
        Remove-Item -LiteralPath $promoteTempPath -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path -LiteralPath $stagedMsixPath) {
        Remove-Item -LiteralPath $stagedMsixPath -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path -LiteralPath $stagedPortablePath) {
        Remove-Item -LiteralPath $stagedPortablePath -Force -ErrorAction SilentlyContinue
    }
    if (Test-Path -LiteralPath $portableLayoutDir) {
        Remove-Item -LiteralPath $portableLayoutDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}

Write-Host "Dual-launcher app-image staged at $packagedAppRoot"
