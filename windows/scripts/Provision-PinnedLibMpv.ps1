$ErrorActionPreference = "Stop"

$scriptDir = $PSScriptRoot
if ([string]::IsNullOrWhiteSpace($scriptDir)) {
    $scriptDir = Split-Path -Parent $MyInvocation.MyCommand.Path
}
$windowsDir = Split-Path -Parent $scriptDir
$repoRoot = Split-Path -Parent $windowsDir

$inventoryPath = Join-Path $repoRoot "android\app-desktop\src\main\resources\licenses\WINDOWS-NATIVE-INVENTORY.json"
if (-not (Test-Path -LiteralPath $inventoryPath -PathType Leaf)) {
    throw "Missing Windows native inventory: $inventoryPath"
}

$inv = Get-Content -LiteralPath $inventoryPath -Raw -Encoding UTF8 | ConvertFrom-Json
$bin = $inv.binary_artifact
$expectedSha = $bin.sha256.Trim().ToLowerInvariant()

$dstDir = Join-Path $windowsDir ".tools\mpv-lgpl"
$dstDll = Join-Path $dstDir "libmpv-2.dll"
if (Test-Path -LiteralPath $dstDll -PathType Leaf) {
    $existingSha = (Get-FileHash -LiteralPath $dstDll -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($existingSha -eq $expectedSha) {
        Write-Host "Pinned libmpv-2.dll already cached and verified (SHA-256 $existingSha)"
        return
    }
    Write-Host "Cached libmpv-2.dll SHA-256 mismatch ($existingSha != $expectedSha); re-downloading..."
}

$tempBase = if (-not [string]::IsNullOrWhiteSpace($env:RUNNER_TEMP)) {
    $env:RUNNER_TEMP
} elseif (-not [string]::IsNullOrWhiteSpace($env:TEMP)) {
    $env:TEMP
} else {
    [System.IO.Path]::GetTempPath()
}

$sevenZipExe = $null
$sevenZipCmd = Get-Command "7z.exe" -ErrorAction SilentlyContinue | Select-Object -First 1
if ($null -eq $sevenZipCmd) {
    $sevenZipCmd = Get-Command "7z" -ErrorAction SilentlyContinue | Select-Object -First 1
}
if ($null -ne $sevenZipCmd) {
    $sevenZipExe = $sevenZipCmd.Source
}
if ([string]::IsNullOrWhiteSpace($sevenZipExe)) {
    $sevenZipCandidates = @(
        (Join-Path $env:ProgramFiles "7-Zip\7z.exe"),
        (Join-Path ${env:ProgramFiles(x86)} "7-Zip\7z.exe"),
        "C:\Program Files\7-Zip\7z.exe",
        "C:\Program Files (x86)\7-Zip\7z.exe"
    ) | Where-Object { -not [string]::IsNullOrWhiteSpace($_) } | Select-Object -Unique
    foreach ($candidate in $sevenZipCandidates) {
        if (Test-Path -LiteralPath $candidate -PathType Leaf) {
            $sevenZipExe = $candidate
            break
        }
    }
}
if ([string]::IsNullOrWhiteSpace($sevenZipExe)) {
    throw "7-Zip (7z.exe) is required to extract $($bin.upstream_archive). Install 7-Zip or add 7z.exe to PATH."
}

$url = "https://github.com/$($bin.build_origin)/releases/download/$($bin.build_tag)/$($bin.upstream_archive)"
$tmpDir = Join-Path $tempBase ("mpv-lgpl-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir -Force | Out-Null
try {
    $archivePath = Join-Path $tmpDir $bin.upstream_archive
    Write-Host "Downloading pinned LGPL libmpv archive: $url"
    curl.exe --proto '=https' --proto-redir '=https' -fsSL --retry 3 --retry-delay 5 -o $archivePath $url
    if ($LASTEXITCODE -ne 0) { throw "Failed to download $url" }

    $extractDir = Join-Path $tmpDir "extracted"
    New-Item -ItemType Directory -Path $extractDir -Force | Out-Null
    & $sevenZipExe e -y "-o$extractDir" $archivePath "libmpv-2.dll" -r | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "7z failed to extract libmpv-2.dll from $archivePath" }

    $dllSrc = Join-Path $extractDir "libmpv-2.dll"
    if (-not (Test-Path -LiteralPath $dllSrc -PathType Leaf)) {
        throw "libmpv-2.dll not found in extracted archive $archivePath"
    }
    $actualSha = (Get-FileHash -LiteralPath $dllSrc -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($actualSha -ne $expectedSha) {
        throw "Pinned libmpv-2.dll SHA-256 mismatch! expected=$expectedSha actual=$actualSha"
    }

    New-Item -ItemType Directory -Path $dstDir -Force | Out-Null
    Copy-Item -LiteralPath $dllSrc -Destination $dstDll -Force
    Write-Host "Verified pinned libmpv-2.dll (SHA-256 $actualSha) -> $dstDll"
} finally {
    if (Test-Path -LiteralPath $tmpDir) {
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
