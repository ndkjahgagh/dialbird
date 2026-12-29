# Reproducible LGPL build script for androidx.media3:decoder_ffmpeg (Apache-2.0 JNI)
# dynamically linked against Dialbird's bundled LGPL-3.0 FFmpeg 9.0.1 shared libraries
# inside android/app/libs/libmpv-lgpl-0.41.0-3.aar (zero GPL components).
param(
    [string]$NdkVersion = "30.0.16248370",
    [string]$Media3Version = "1.11.1",
    [string]$FfmpegTag = "n9.0.1",
    [string]$ExpectedAarSha256 = "",
    [string]$ExpectedFfmpegTarSha256 = "195d54bebe1a27f84d77f4b989d193466f305b355da92292766a69f16880b18a",
    [string]$ExpectedJniCcSha256 = "68e6919f91cf810a86ee44ca8d045e60df2e45b31a75ed2985b8100043e4ad4b",
    [string]$ExpectedPatchedJniCcSha256 = "344ef8d34915039a806275989902e09315ff20fd8432bc41cb0d9a0cf464f898",
    [switch]$AllowUnpinnedUpstream
)

$ErrorActionPreference = 'Stop'
if ($AllowUnpinnedUpstream) {
    # Apply the opt-out only to upstream inputs. Explicit hashes and the AAR remain mandatory.
    if (-not $PSBoundParameters.ContainsKey("ExpectedFfmpegTarSha256")) { $ExpectedFfmpegTarSha256 = "" }
    if (-not $PSBoundParameters.ContainsKey("ExpectedJniCcSha256")) { $ExpectedJniCcSha256 = "" }
    if (-not $PSBoundParameters.ContainsKey("ExpectedPatchedJniCcSha256")) { $ExpectedPatchedJniCcSha256 = "" }
}

function Assert-NoForbiddenGplMarkers {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$Label,
        [Parameter(Mandatory = $true)][string[]]$Markers
    )
    $latin1 = [System.Text.Encoding]::GetEncoding(28591)
    $bytes = [System.IO.File]::ReadAllBytes($Path)
    $text = $latin1.GetString($bytes)
    $found = New-Object System.Collections.Generic.List[string]
    foreach ($m in $Markers) {
        if ($text.IndexOf($m, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
            [void]$found.Add($m)
        }
    }
    if ($found.Count -gt 0) {
        throw "LGPL compliance violation: forbidden GPL/nonfree marker(s) '$($found -join ', ')' found in $Label ($Path)"
    }
    foreach ($featMatch in [regex]::Matches($text, 'List of enabled features:\s*([^\x00\r\n]+)')) {
        if (($featMatch.Groups[1].Value -split '\s+') -contains "gpl") {
            throw "LGPL compliance violation: prohibited mpv 'gpl' feature token found in $Label ($Path)"
        }
    }
    $leaf = [System.IO.Path]::GetFileName($Path)
    if ($leaf.StartsWith("libmpv", [System.StringComparison]::OrdinalIgnoreCase)) {
        $hasLgplCfg = $false
        foreach ($cfgMatch in [regex]::Matches($text, 'Configuration:\s*([^\x00\r\n]+)')) {
            if ($cfgMatch.Groups[1].Value.IndexOf("-Dgpl=false", [System.StringComparison]::Ordinal) -ge 0) {
                $hasLgplCfg = $true
                break
            }
        }
        if (-not $hasLgplCfg) {
            throw "LGPL compliance violation: missing positive '-Dgpl=false' evidence in $Label ($Path)"
        }
    }
}

function Get-LowerSha256 {
    param([Parameter(Mandatory = $true)][string]$Path)
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "Cannot hash missing file: $Path"
    }
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Assert-OptionalSha256 {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][string]$Label,
        [string]$Expected = "",
        [switch]$RequirePinned
    )
    $item = Get-Item -LiteralPath $Path
    if ($item.Length -le 0) {
        throw "$Label is empty: $Path"
    }
    $actual = Get-LowerSha256 -Path $Path
    Write-Host "  SHA256 ($Label): $actual"
    if ([string]::IsNullOrWhiteSpace($Expected)) {
        if ($RequirePinned) {
            throw "Missing pinned SHA-256 for $Label (computed SHA-256: $actual). Supply the expected SHA-256 parameter or pass -AllowUnpinnedUpstream."
        }
    } else {
        $normExpected = $Expected.Trim().ToLowerInvariant()
        if ($actual -ne $normExpected) {
            throw "$Label SHA-256 mismatch! expected=$normExpected actual=$actual ($Path)"
        }
    }
    return $actual
}

$repoAndroid = Resolve-Path (Join-Path $PSScriptRoot "..")
$inventoryPath = Join-Path $repoAndroid "app\src\main\assets\licenses\ANDROID-NATIVE-INVENTORY.json"
if (-not (Test-Path -LiteralPath $inventoryPath -PathType Leaf)) {
    throw "Missing Android native inventory: $inventoryPath"
}
$androidInventory = Get-Content -LiteralPath $inventoryPath -Raw -Encoding UTF8 | ConvertFrom-Json
$aarFileName = [string]$androidInventory.aar_artifact.filename
if ([string]::IsNullOrWhiteSpace($aarFileName) -or $aarFileName -ne [System.IO.Path]::GetFileName($aarFileName) -or $aarFileName -notlike "libmpv-lgpl-*.aar") {
    throw "Invalid aar_artifact.filename '$aarFileName' in $inventoryPath"
}
if ([string]::IsNullOrWhiteSpace($ExpectedAarSha256)) {
    $ExpectedAarSha256 = [string]$androidInventory.aar_artifact.sha256
}
$aarPath = Join-Path $repoAndroid ("app\libs\" + $aarFileName)
if (-not (Test-Path -LiteralPath $aarPath -PathType Leaf)) {
    throw "Missing LGPL libmpv AAR at $aarPath (run ensureLgplLibmpvAar first)."
}
[void](Assert-OptionalSha256 -Path $aarPath -Label "libmpv-lgpl AAR" -Expected $ExpectedAarSha256 -RequirePinned)

$sdkRoot = if ($env:ANDROID_HOME -and (Test-Path -LiteralPath $env:ANDROID_HOME -PathType Container)) {
    $env:ANDROID_HOME
} elseif ($env:ANDROID_SDK_ROOT -and (Test-Path -LiteralPath $env:ANDROID_SDK_ROOT -PathType Container)) {
    $env:ANDROID_SDK_ROOT
} else {
    "$env:LOCALAPPDATA\Android\Sdk"
}
$ndkBin = "$sdkRoot\ndk\$NdkVersion\toolchains\llvm\prebuilt\windows-x86_64\bin"
if (-not (Test-Path -LiteralPath $ndkBin -PathType Container)) {
    throw "Missing Android NDK $NdkVersion at $ndkBin"
}

$work = Join-Path ([System.IO.Path]::GetTempPath()) ("dialbird_ffmpeg_lgpl_" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $work | Out-Null

try {
    # Fetch FFmpeg n9.0.1 public headers & upstream Apache-2.0 ffmpeg_jni.cc
    $ffUrl = "https://github.com/FFmpeg/FFmpeg/archive/refs/tags/$FfmpegTag.tar.gz"
    $jniUrl = "https://raw.githubusercontent.com/androidx/media/$Media3Version/libraries/decoder_ffmpeg/src/main/jni/ffmpeg_jni.cc"
    $ffTar = Join-Path $work "ffmpeg.tar.gz"
    $jniCc = Join-Path $work "ffmpeg_jni.cc"
    curl.exe --proto '=https' --proto-redir '=https' -fsSL $ffUrl -o $ffTar
    if ($LASTEXITCODE -ne 0) { throw "Failed to download FFmpeg archive from $ffUrl" }
    curl.exe --proto '=https' --proto-redir '=https' -fsSL $jniUrl -o $jniCc
    if ($LASTEXITCODE -ne 0) { throw "Failed to download ffmpeg_jni.cc from $jniUrl" }

    [void](Assert-OptionalSha256 -Path $ffTar -Label "FFmpeg-$FfmpegTag.tar.gz" -Expected $ExpectedFfmpegTarSha256 -RequirePinned:(-not $AllowUnpinnedUpstream))
    [void](Assert-OptionalSha256 -Path $jniCc -Label "Media3-$Media3Version ffmpeg_jni.cc" -Expected $ExpectedJniCcSha256 -RequirePinned:(-not $AllowUnpinnedUpstream))

    # Apply Dialbird's H22 SwrContext per-frame format/layout re-init & growBuffer offset patch
    $patchScript = Join-Path $PSScriptRoot "patches\apply_ffmpeg_jni_swr_reinit.py"
    if (-not (Test-Path -LiteralPath $patchScript -PathType Leaf)) {
        throw "Missing ffmpeg_jni.cc patch script at $patchScript"
    }
    $pyExe = $null
    if (Get-Command uv -ErrorAction SilentlyContinue) {
        $uvPy = (& uv python find 2>$null)
        if ($LASTEXITCODE -eq 0 -and -not [string]::IsNullOrWhiteSpace($uvPy)) {
            $pyExe = $uvPy.Trim()
        }
    }
    if (-not $pyExe) {
        foreach ($cand in @("python3", "python")) {
            $cmd = Get-Command $cand -ErrorAction SilentlyContinue
            if ($cmd) { $pyExe = $cmd.Source; break }
        }
    }
    if (-not $pyExe) {
        throw "Python 3 is required to apply $patchScript"
    }
    $patchArgs = @($patchScript, $jniCc)
if ($AllowUnpinnedUpstream) { $patchArgs += "--allow-unpinned" }
& $pyExe @patchArgs
    if ($LASTEXITCODE -ne 0) { throw "Failed to apply $patchScript to $jniCc" }
    [void](Assert-OptionalSha256 -Path $jniCc -Label "Media3-$Media3Version ffmpeg_jni.cc (patched)" -Expected $ExpectedPatchedJniCcSha256 -RequirePinned:(-not $AllowUnpinnedUpstream))

    $ffExtract = Join-Path $work "ff"
    New-Item -ItemType Directory -Force -Path $ffExtract | Out-Null
    tar -xzf $ffTar -C $ffExtract "FFmpeg-$FfmpegTag/libavcodec" "FFmpeg-$FfmpegTag/libavutil" "FFmpeg-$FfmpegTag/libswresample"
    if ($LASTEXITCODE -ne 0) { throw "tar extraction failed for $ffTar" }
    $ffRoot = Join-Path $ffExtract "FFmpeg-$FfmpegTag"
    Set-Content -Path (Join-Path $ffRoot "libavutil\avconfig.h") -Value "#ifndef AVUTIL_AVCONFIG_H`n#define AVUTIL_AVCONFIG_H`n#define AV_HAVE_BIGENDIAN 0`n#define AV_HAVE_FAST_UNALIGNED 1`n#endif" -NoNewline
    Set-Content -Path (Join-Path $ffRoot "libavutil\ffversion.h") -Value "#ifndef AVUTIL_FFVERSION_H`n#define AVUTIL_FFVERSION_H`n#define FFMPEG_VERSION `"$FfmpegTag`"`n#endif" -NoNewline

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $aarZip = [System.IO.Compression.ZipFile]::OpenRead($aarPath)
    $targets = @(
        @{ Abi = "arm64-v8a";   Triple = "aarch64-linux-android24"; ExtraLd = @("-Wl,-Bsymbolic", "-Wl,-z,max-page-size=16384") },
        @{ Abi = "armeabi-v7a"; Triple = "armv7a-linux-androideabi24"; ExtraLd = @("-Wl,-z,max-page-size=16384") },
        @{ Abi = "x86_64";      Triple = "x86_64-linux-android24";   ExtraLd = @("-Wl,-z,max-page-size=16384") }
    )
    $stageRoot = Join-Path $work "stage-jniLibs"
    $jniDestRoot = Join-Path $repoAndroid "app\src\main\jniLibs"
    $strip = Join-Path $ndkBin "llvm-strip.exe"
    $stagedArtifacts = @()
    $gplMarkersPath = Join-Path $PSScriptRoot "gpl-prohibited-markers.json"
    if (-not (Test-Path -LiteralPath $gplMarkersPath -PathType Leaf)) {
        throw "Missing canonical GPL marker configuration: $gplMarkersPath"
    }
    $gplMarkersConfig = Get-Content -LiteralPath $gplMarkersPath -Raw -Encoding UTF8 | ConvertFrom-Json
    $forbiddenGplMarkers = @($gplMarkersConfig.forbidden_gpl_markers)
    if ($forbiddenGplMarkers.Count -eq 0) {
        throw "Empty forbidden_gpl_markers in $gplMarkersPath"
    }

    try {
        foreach ($t in $targets) {
            $abi = $t.Abi
            $libDir = Join-Path $work "libs\$abi"
            $stageOutDir = Join-Path $stageRoot $abi
            New-Item -ItemType Directory -Force -Path $libDir, $stageOutDir | Out-Null
            foreach ($so in @("libavcodec.so", "libswresample.so", "libavutil.so")) {
                $entry = $aarZip.GetEntry("jni/$abi/$so")
                if (-not $entry) { throw "Missing jni/$abi/$so in AAR" }
                $extractedPath = Join-Path $libDir $so
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($entry, $extractedPath, $true)
                Assert-NoForbiddenGplMarkers -Path $extractedPath -Label "AAR jni/$abi/$so" -Markers $forbiddenGplMarkers
            }
            $mpvEntry = $aarZip.GetEntry("jni/$abi/libmpv.so")
            if ($mpvEntry) {
                $mpvExtractedPath = Join-Path $libDir "libmpv.so"
                [System.IO.Compression.ZipFileExtensions]::ExtractToFile($mpvEntry, $mpvExtractedPath, $true)
                Assert-NoForbiddenGplMarkers -Path $mpvExtractedPath -Label "AAR jni/$abi/libmpv.so" -Markers $forbiddenGplMarkers
            }
            $stagedSo = Join-Path $stageOutDir "libffmpegJNI.so"
            $cc = Join-Path $ndkBin "$($t.Triple)-clang++.cmd"
            $args = @(
                "-std=c++11", "-O2", "-fPIC", "-shared",
                "-fvisibility=hidden", "-fvisibility-inlines-hidden",
                "-I$ffRoot", "-L$libDir", $jniCc,
                "-lavcodec", "-lswresample", "-lavutil", "-landroid", "-llog",
                "-Wl,--no-undefined", "-Wl,-soname,libffmpegJNI.so"
            ) + $t.ExtraLd + @("-o", $stagedSo)
            & $cc @args
            if ($LASTEXITCODE -ne 0) { throw "NDK clang++ failed for $abi" }
            & $strip --strip-unneeded $stagedSo
            if ($LASTEXITCODE -ne 0) { throw "llvm-strip failed for $abi" }

            Assert-NoForbiddenGplMarkers -Path $stagedSo -Label "staged $abi/libffmpegJNI.so" -Markers $forbiddenGplMarkers
            $sha = Assert-OptionalSha256 -Path $stagedSo -Label "staged $abi/libffmpegJNI.so"
            $stagedArtifacts += [PSCustomObject]@{
                Abi = $abi
                StagedPath = $stagedSo
                Sha256 = $sha
            }
        }
    } finally {
        $aarZip.Dispose()
    }

    if ($stagedArtifacts.Count -ne $targets.Count) {
        throw "Expected $($targets.Count) staged ABIs, got $($stagedArtifacts.Count)"
    }

    # Atomically promote all active ABIs together only after all ABIs built & verified cleanly.
    $txId = [System.Guid]::NewGuid().ToString("N")
    $prepared = @()
    $backedUp = @()
    $promotedNew = @()
    $createdDirs = @()
    try {
        foreach ($art in $stagedArtifacts) {
            $destDir = Join-Path $jniDestRoot $art.Abi
            $hadDirBefore = Test-Path -LiteralPath $destDir -PathType Container
            if (-not $hadDirBefore) {
                New-Item -ItemType Directory -Force -Path $destDir | Out-Null
                $createdDirs += $destDir
            }
            $destSo = Join-Path $destDir "libffmpegJNI.so"
            $newSo = Join-Path $destDir "libffmpegJNI.so.new.$txId"
            $bakSo = Join-Path $destDir "libffmpegJNI.so.bak.$txId"
            Copy-Item -LiteralPath $art.StagedPath -Destination $newSo -Force
            $copiedSha = Get-LowerSha256 -Path $newSo
            if ($copiedSha -ne $art.Sha256) {
                throw "Staging copy SHA-256 mismatch for $($art.Abi): expected=$($art.Sha256) actual=$copiedSha"
            }
            $prepared += [PSCustomObject]@{
                Abi = $art.Abi
                Sha256 = $art.Sha256
                DestPath = $destSo
                NewPath = $newSo
                BakPath = $bakSo
                HadExisting = (Test-Path -LiteralPath $destSo -PathType Leaf)
            }
        }

        foreach ($p in $prepared) {
            if ($p.HadExisting) {
                Move-Item -LiteralPath $p.DestPath -Destination $p.BakPath -Force
                $backedUp += $p
            } else {
                $promotedNew += $p
            }
            Move-Item -LiteralPath $p.NewPath -Destination $p.DestPath -Force
            $finalSha = Get-LowerSha256 -Path $p.DestPath
            if ($finalSha -ne $p.Sha256) {
                throw "Promoted SHA-256 mismatch for $($p.Abi): expected=$($p.Sha256) actual=$finalSha"
            }
        }

    } catch {
        foreach ($p in $prepared) {
            if (Test-Path -LiteralPath $p.NewPath -PathType Leaf) {
                Remove-Item -LiteralPath $p.NewPath -Force -ErrorAction SilentlyContinue
            }
        }
        foreach ($p in $promotedNew) {
            if (Test-Path -LiteralPath $p.DestPath -PathType Leaf) {
                Remove-Item -LiteralPath $p.DestPath -Force -ErrorAction SilentlyContinue
            }
        }
        foreach ($p in $backedUp) {
            if (Test-Path -LiteralPath $p.BakPath -PathType Leaf) {
                Move-Item -LiteralPath $p.BakPath -Destination $p.DestPath -Force -ErrorAction SilentlyContinue
            }
        }
        foreach ($dir in ($createdDirs | Sort-Object Length -Descending)) {
            if ((Test-Path -LiteralPath $dir -PathType Container) -and @(Get-ChildItem -LiteralPath $dir -Force).Count -eq 0) {
                Remove-Item -LiteralPath $dir -Force -ErrorAction SilentlyContinue
            }
        }
        throw
    }

    # All final hashes passed. Cleanup failures cannot safely roll back after
    # any one backup has already been removed.
    foreach ($p in $backedUp) {
        try {
            Remove-Item -LiteralPath $p.BakPath -Force -ErrorAction Stop
        } catch {
            Write-Warning "JNI libraries promoted. Previous copy retained at $($p.BakPath): $_"
        }
    }

    Write-Host "Successfully rebuilt, verified, and atomically promoted LGPL libffmpegJNI.so for all $($stagedArtifacts.Count) ABIs."
} finally {
    if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
}
