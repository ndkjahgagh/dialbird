[CmdletBinding()]
param(
    [string]$Publisher = "CN=DialbirdDev",
    [string]$Version = "1.0.0.0",
    [string]$OutputMsixPath = "",
    [string]$CertPfxPath = "",
    [string]$CertPassword = "",
    [switch]$CreateTempSelfSignedCert,
    [switch]$KeepTempCert,
    [switch]$SkipGradleStage,
    [switch]$RunWack
)

$ErrorActionPreference = "Stop"

$scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$windowsDir = Split-Path -Parent $scriptDir
$repoRoot = Split-Path -Parent $windowsDir
$androidDir = Join-Path $repoRoot "android"
$buildDir = Join-Path $windowsDir "build"
$distDir = Join-Path $windowsDir "dist"
New-Item -ItemType Directory -Path $buildDir -Force | Out-Null
New-Item -ItemType Directory -Path $distDir -Force | Out-Null

if ([string]::IsNullOrWhiteSpace($OutputMsixPath)) {
    $OutputMsixPath = Join-Path $distDir "DialbirdDesktop.msix"
}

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

function Find-CachedTool([string[]]$candidates) {
    foreach ($c in $candidates) {
        if (Test-Path $c) { return $c }
    }
    return $null
}

$libmpvDll = Find-CachedTool @(
    (Join-Path $windowsDir ".tools\mpv-lgpl\libmpv-2.dll"),
    (Join-Path $repoRoot "spikes\windows-mpv-dvr\.tools\mpv-lgpl\libmpv-2.dll")
)
if (-not $libmpvDll) {
    throw "LGPL libmpv-2.dll not found in windows/.tools/mpv-lgpl or spikes/windows-mpv-dvr/.tools/mpv-lgpl"
}

$makeAppxExe = Find-CachedTool @(
    (Join-Path $windowsDir ".tools\winsdk\bin\10.0.28000.0\x64\makeappx.exe"),
    (Join-Path $repoRoot "spikes\windows-mpv-dvr\.tools\winsdk\bin\10.0.28000.0\x64\makeappx.exe")
)
if (-not $makeAppxExe) {
    $sdkFound = Get-ChildItem "C:\Program Files (x86)\Windows Kits\10\bin" -Recurse -Filter "makeappx.exe" -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -like "*\x64\makeappx.exe" } | Select-Object -First 1 -ExpandProperty FullName
    $makeAppxExe = $sdkFound
}
if (-not $makeAppxExe) {
    throw "makeappx.exe not found"
}

$signToolExe = Find-CachedTool @(
    (Join-Path $windowsDir ".tools\winsdk\bin\10.0.28000.0\x64\signtool.exe"),
    (Join-Path $repoRoot "spikes\windows-mpv-dvr\.tools\winsdk\bin\10.0.28000.0\x64\signtool.exe")
)

# 1. Assert strict LGPL libmpv-2.dll (no GPL encoders or GPL build markers).
Write-Host "Verifying LGPL-only libmpv-2.dll: $libmpvDll"
$bytes = [System.IO.File]::ReadAllBytes($libmpvDll)
$ascii = [System.Text.Encoding]::ASCII.GetString($bytes)
$gplMarkers = @("libx264", "x264_encoder_open", "libx265", "x265_encoder_open", "This build of mpv is licensed under the GPL")
foreach ($marker in $gplMarkers) {
    if ($ascii.Contains($marker)) {
        throw "REFUSING TO PACKAGE: Found forbidden GPL marker '$marker' in $libmpvDll"
    }
}
Write-Host "LGPL assertion passed (no GPL/x264/x265 symbols detected)."

# 2. Stage Gradle JARs via temporary subst Y: (avoids KMP/KSP comma-in-path bug).
$jpackageInputDir = Join-Path $androidDir "app-desktop\build\jpackage-input"
if (-not $SkipGradleStage) {
    Write-Host "Staging desktop runtime JARs via Gradle (subst Y:)..."
    $env:JAVA_HOME = $jdkHome
    subst Y: /D 2>$null
    subst Y: $repoRoot
    try {
        Push-Location "Y:\android"
        & .\gradlew.bat :app-desktop:stageDesktopJpackageInput --no-daemon --max-workers=2
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle :app-desktop:stageDesktopJpackageInput failed with exit code $LASTEXITCODE"
        }
    } finally {
        Pop-Location -ErrorAction SilentlyContinue
        subst Y: /D 2>$null
    }
}
if (!(Test-Path $jpackageInputDir)) {
    throw "Staged jpackage input directory missing: $jpackageInputDir"
}

$mainJar = Get-ChildItem $jpackageInputDir -Filter "app-desktop*.jar" | Select-Object -First 1 -ExpandProperty Name
if (-not $mainJar) {
    throw "Could not find app-desktop*.jar in $jpackageInputDir"
}

# 3. Build dual-launcher app-image (`DialbirdDesktop.exe` + `dialbird-dvr-agent.exe`) via jpackage.
$appImageParent = Join-Path $buildDir "app-image-out"
if (Test-Path $appImageParent) {
    Remove-Item $appImageParent -Recurse -Force
}
New-Item -ItemType Directory -Path $appImageParent -Force | Out-Null

$agentPropsFile = Join-Path $buildDir "dialbird-dvr-agent.properties"
@(
    "main-class=com.dialbird.app.windows.agent.DvrAgentMainKt"
    "java-options=-Dfile.encoding=UTF-8 -Xmx384m"
) | Set-Content -Path $agentPropsFile -Encoding ASCII

$customRuntime = Join-Path $buildDir "jlink-runtime"
if (Test-Path $customRuntime) {
    Remove-Item $customRuntime -Recurse -Force
}
Write-Host "Building trimmed JVM runtime with jlink..."
& $jlinkExe `
    --add-modules "java.base,java.desktop,java.logging,java.management,java.naming,java.net.http,java.security.jgss,java.sql,java.xml,jdk.crypto.ec,jdk.unsupported" `
    --strip-debug `
    --no-header-files `
    --no-man-pages `
    --compress=2 `
    --output $customRuntime
if ($LASTEXITCODE -ne 0) {
    throw "jlink failed ($LASTEXITCODE)"
}

$iconFile = Join-Path $windowsDir "packaging\Assets\DialbirdDesktop.ico"
$jpkgArgs = @(
    "--type", "app-image",
    "--name", "DialbirdDesktop",
    "--app-version", ($Version -replace "\.0$", ""),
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
$msixLayout = Join-Path $buildDir "msix-layout"
if (Test-Path $msixLayout) {
    Remove-Item $msixLayout -Recurse -Force
}
New-Item -ItemType Directory -Path $msixLayout -Force | Out-Null

Copy-Item "$packagedAppRoot\*" -Destination $msixLayout -Recurse -Force
Copy-Item $libmpvDll -Destination (Join-Path $msixLayout "libmpv-2.dll") -Force
Copy-Item $libmpvDll -Destination (Join-Path $msixLayout "app\libmpv-2.dll") -Force

$srcLicenses = Join-Path $androidDir "app-desktop\src\main\resources\licenses"
if (Test-Path $srcLicenses) {
    $dstLicenses = Join-Path $msixLayout "licenses"
    New-Item -ItemType Directory -Path $dstLicenses -Force | Out-Null
    Copy-Item "$srcLicenses\*" -Destination $dstLicenses -Force
}

$manifestTemplate = Get-Content (Join-Path $windowsDir "packaging\AppxManifest.xml") -Raw -Encoding UTF8
$manifestRendered = $manifestTemplate.Replace('Publisher="CN=DialbirdDev"', "Publisher=`"$Publisher`"").Replace('Version="1.0.0.0"', "Version=`"$Version`"")
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText((Join-Path $msixLayout "AppxManifest.xml"), $manifestRendered, $utf8NoBom)

$assetsSrc = Join-Path $windowsDir "packaging\Assets"
$assetsDst = Join-Path $msixLayout "Assets"
New-Item -ItemType Directory -Path $assetsDst -Force | Out-Null
Copy-Item "$assetsSrc\*.png" -Destination $assetsDst -Force

# 5. Pack DialbirdDesktop.msix with MakeAppx.exe
Write-Host "Packing MSIX with MakeAppx.exe -> $OutputMsixPath"
& $makeAppxExe pack /d $msixLayout /p $OutputMsixPath /o
if ($LASTEXITCODE -ne 0) {
    throw "MakeAppx pack failed ($LASTEXITCODE)"
}

# 6. Optional signing (explicit PFX or temporary self-signed dev cert cleanly deleted unless -KeepTempCert)
$tempCertCreated = $null
try {
    $activePfx = $CertPfxPath
    $activePass = $CertPassword
    if ([string]::IsNullOrWhiteSpace($activePfx) -and $CreateTempSelfSignedCert) {
        $tempCert = New-SelfSignedCertificate -Type Custom -Subject $Publisher `
            -KeyUsage DigitalSignature -FriendlyName "Dialbird Temporary Dev Cert" `
            -CertStoreLocation "Cert:\CurrentUser\My" `
            -TextExtension @("2.5.29.37={text}1.3.6.1.5.5.7.3.3", "2.5.29.19={text}")
        $tempCertCreated = $tempCert
        $activePass = "dialbird-temp-dev"
        $secPwd = ConvertTo-SecureString -String $activePass -Force -AsPlainText
        $activePfx = Join-Path $buildDir "temp-dev-cert.pfx"
        Export-PfxCertificate -Cert $tempCert -FilePath $activePfx -Password $secPwd | Out-Null
    }

    if (-not [string]::IsNullOrWhiteSpace($activePfx)) {
        if (-not $signToolExe) {
            throw "SignTool.exe not found to sign $OutputMsixPath"
        }
        Write-Host "Signing MSIX with SignTool.exe..."
        & $signToolExe sign /fd SHA256 /f $activePfx /p $activePass $OutputMsixPath
        if ($LASTEXITCODE -ne 0) {
            throw "SignTool failed ($LASTEXITCODE)"
        }
    }
} finally {
    if ($tempCertCreated -and -not $KeepTempCert) {
        Remove-Item "Cert:\CurrentUser\My\$($tempCertCreated.Thumbprint)" -Force -ErrorAction SilentlyContinue
        $tmpPfx = Join-Path $buildDir "temp-dev-cert.pfx"
        if (Test-Path $tmpPfx) { Remove-Item $tmpPfx -Force -ErrorAction SilentlyContinue }
    }
}

# 7. Optional WACK validation (only if appcert.exe is installed).
if ($RunWack) {
    $appcert = "C:\Program Files (x86)\Windows Kits\10\App Certification Kit\appcert.exe"
    if (Test-Path $appcert) {
        $wackOut = Join-Path $buildDir "wack-report.xml"
        Write-Host "Running Windows App Certification Kit..."
        & $appcert test -appxpackagepath $OutputMsixPath -reportoutputpath $wackOut
        if ($LASTEXITCODE -ne 0) {
            Write-Warning "WACK exited with $LASTEXITCODE; inspect $wackOut"
        }
    } else {
        Write-Warning "Windows App Certification Kit (appcert.exe) is not installed on this machine; skipping WACK."
    }
}

$msixSize = (Get-Item $OutputMsixPath).Length
Write-Host "SUCCESS: Built $OutputMsixPath ($msixSize bytes)"
Write-Host "Dual-launcher app-image staged at $packagedAppRoot"
