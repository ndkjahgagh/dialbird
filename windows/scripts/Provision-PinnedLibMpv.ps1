$ErrorActionPreference = "Stop"
$inv = Get-Content -LiteralPath "android/app-desktop/src/main/resources/licenses/WINDOWS-NATIVE-INVENTORY.json" -Raw -Encoding UTF8 | ConvertFrom-Json
$bin = $inv.binary_artifact
$url = "https://github.com/$($bin.build_origin)/releases/download/$($bin.build_tag)/$($bin.upstream_archive)"
$tmpDir = Join-Path $env:RUNNER_TEMP "mpv-lgpl"
New-Item -ItemType Directory -Path $tmpDir -Force | Out-Null
$archivePath = Join-Path $tmpDir $bin.upstream_archive
Write-Host "Downloading pinned LGPL libmpv archive: $url"
curl.exe -fsSL --retry 3 --retry-delay 5 -o $archivePath $url
if ($LASTEXITCODE -ne 0) { throw "Failed to download $url" }

$extractDir = Join-Path $tmpDir "extracted"
New-Item -ItemType Directory -Path $extractDir -Force | Out-Null
7z e -y "-o$extractDir" $archivePath "libmpv-2.dll" -r | Out-Null
if ($LASTEXITCODE -ne 0) { throw "7z failed to extract libmpv-2.dll from $archivePath" }

$dllSrc = Join-Path $extractDir "libmpv-2.dll"
if (-not (Test-Path -LiteralPath $dllSrc -PathType Leaf)) {
  throw "libmpv-2.dll not found in extracted archive $archivePath"
}
$actualSha = (Get-FileHash -LiteralPath $dllSrc -Algorithm SHA256).Hash.ToLowerInvariant()
$expectedSha = $bin.sha256.Trim().ToLowerInvariant()
if ($actualSha -ne $expectedSha) {
  throw "Pinned libmpv-2.dll SHA-256 mismatch! expected=$expectedSha actual=$actualSha"
}

$dstDir = "windows\.tools\mpv-lgpl"
New-Item -ItemType Directory -Path $dstDir -Force | Out-Null
Copy-Item -LiteralPath $dllSrc -Destination (Join-Path $dstDir "libmpv-2.dll") -Force
Write-Host "Verified pinned libmpv-2.dll (SHA-256 $actualSha)"
