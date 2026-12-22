[CmdletBinding()]
param(
    [string[]]$Packages = @(),
    [switch]$AllowCustomSeed
)

$ErrorActionPreference = "Stop"

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem

function Test-ReleaseArchiveMedia {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)]
        [string[]]$Packages,
        [switch]$AllowCustomSeed
    )

    $latin1 = [System.Text.Encoding]::GetEncoding(28591)
    $utf8Strict = New-Object System.Text.UTF8Encoding($false, $true)
    $obsoleteNeedles = @(
        "libvlc",
        "l`0i`0b`0v`0l`0c`0",
        "`0l`0i`0b`0v`0l`0c"
    )
    $maxNeedleOverlap = 11

    $forbiddenMarkers = @(
        "--enable-gpl",
        "--enable-nonfree",
        "-Dgpl=true",
        "libx264",
        "x264_encoder_open",
        "libx265",
        "x265_encoder_open",
        "librubberband",
        "rubberband_new",
        "libfdk_aac",
        "aacEncoder_Open",
        "fdk-aac",
        "libdvdcss",
        "dvdcss_open",
        "libvidstab",
        "libxvid",
        "libdavs2",
        "libxavs2",
        "libfrei0r",
        "This build of mpv is licensed under the GPL"
    )
    # Accept a missing body only at the window boundary. The scanner rechecks
    # the label after appending more data, including split whitespace.
    $enabledFeaturesRegex = [regex]::new('List of enabled features:\s*([^\x00\r\n]+|\z)')
    $mpvConfigRegex = [regex]::new('Configuration:\s*([^\x00\r\n]+|\z)')

    $avcodecAllowed = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($s in @(
        "x264_build",
        "x264 - core %d",
        "x264 - core 0000",
        "Assume this x264 version if no x264 version found in any SEI"
    )) { [void]$avcodecAllowed.Add($s) }

    $avformatAllowed = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($s in @("x264", "X264")) { [void]$avformatAllowed.Add($s) }

    $mpvAllowed = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($s in @("x264_build", "vd-lavc-assume-old-x264")) { [void]$mpvAllowed.Add($s) }

    $libmpvDllAllowed = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
    foreach ($s in $avcodecAllowed) { [void]$libmpvDllAllowed.Add($s) }
    foreach ($s in $avformatAllowed) { [void]$libmpvDllAllowed.Add($s) }
    foreach ($s in $mpvAllowed) { [void]$libmpvDllAllowed.Add($s) }

    $reviewed = @{
        "libavcodec.so"  = $avcodecAllowed
        "libavformat.so" = $avformatAllowed
        "libmpv.so"      = $mpvAllowed
        "libmpv-2.dll"   = $libmpvDllAllowed
    }

    $nativeContext = $maxNeedleOverlap + 1
    foreach ($item in $forbiddenMarkers) { $nativeContext = [Math]::Max($nativeContext, $item.Length + 1) }
    foreach ($item in $libmpvDllAllowed) { $nativeContext = [Math]::Max($nativeContext, $item.Length + 1) }

    $requiredLicenses = @(
        "Apache-2.0.txt",
        "LGPL-2.1.txt",
        "LGPL-3.0.txt",
        "LGPL-3.0-GPL-reference.txt",
        "OFL-IBM-Plex-Sans.txt",
        "THIRD-PARTY-NOTICES.txt"
    )
    $androidExtraLicenses = @(
        "ANDROID-NATIVE-INVENTORY.json",
        "ANDROID-NATIVE-SOURCE-OFFER.txt"
    )
    $licenseDirs = @{
        ".apk"  = "assets/licenses"
        ".aab"  = "base/assets/licenses"
        ".msix" = "licenses"
        ".zip"  = "DialbirdDesktop/licenses"
    }
    $expectedLocales = @(
        "values",
        "values-ar",
        "values-es",
        "values-fr",
        "values-hi",
        "values-pt-rBR",
        "values-zh-rCN"
    )
    $codecRegex = [regex]::new('x26[45]', [System.Text.RegularExpressions.RegexOptions]::IgnoreCase)

    function Assert-NoObsoleteText {
        param([string]$Text, [string]$Location)
        if ([string]::IsNullOrEmpty($Text)) { return }
        foreach ($needle in $obsoleteNeedles) {
            if ($Text.IndexOf($needle, [System.StringComparison]::OrdinalIgnoreCase) -ge 0) {
                throw "${Location}: obsolete media engine reference"
            }
        }
    }

    function Read-AllEntryBytes {
        param([byte[]]$Prefix, [int]$PrefixCount, [System.IO.Stream]$Stream)
        $ms = New-Object System.IO.MemoryStream
        try {
            if ($PrefixCount -gt 0) {
                $ms.Write($Prefix, 0, $PrefixCount)
            }
            $Stream.CopyTo($ms)
            return ,$ms.ToArray()
        } finally {
            $ms.Dispose()
        }
    }

    function Test-StreamText {
        param([byte[]]$Prefix, [int]$PrefixCount, [System.IO.Stream]$Stream, [string]$Location)
        $chunkSize = 32768
        $buf = [byte[]]::new($maxNeedleOverlap + $chunkSize)
        $tailLen = 0
        if ($PrefixCount -gt 0) {
            [Array]::Copy($Prefix, 0, $buf, 0, $PrefixCount)
            $tailLen = $PrefixCount
            Assert-NoObsoleteText -Text ($latin1.GetString($buf, 0, $tailLen)) -Location $Location
            if ($tailLen -gt $maxNeedleOverlap) {
                $keepFrom = $tailLen - $maxNeedleOverlap
                [Array]::Copy($buf, $keepFrom, $buf, 0, $maxNeedleOverlap)
                $tailLen = $maxNeedleOverlap
            }
        }
        while (($read = $Stream.Read($buf, $tailLen, $chunkSize)) -gt 0) {
            $total = $tailLen + $read
            Assert-NoObsoleteText -Text ($latin1.GetString($buf, 0, $total)) -Location $Location
            $nextTail = [Math]::Min($maxNeedleOverlap, $total)
            if ($nextTail -gt 0) {
                [Array]::Copy($buf, $total - $nextTail, $buf, 0, $nextTail)
            }
            $tailLen = $nextTail
        }
    }

    function Test-CvrPayload {
        param([byte[]]$Data, [string]$Location)
        $latinText = $latin1.GetString($Data)
        Assert-NoObsoleteText -Text $latinText -Location $Location
        $utf8Text = $utf8Strict.GetString($Data)
        $lines = $utf8Text -split "`r?`n"
        if ($lines.Count -eq 0 -or $lines[0] -ne "version:0") {
            throw "${Location}: unsupported Compose resource version"
        }
        for ($i = 1; $i -lt $lines.Count; $i++) {
            $line = $lines[$i]
            if ([string]::IsNullOrWhiteSpace($line)) { continue }
            $parts = $line.Split([char[]]@('|'), 3)
            if ($parts.Count -ne 3) {
                throw "${Location}: malformed Compose resource line"
            }
            $kind = $parts[0]
            $key = $parts[1]
            $val = $parts[2]
            $fields = @()
            if ($kind -eq "plurals") {
                foreach ($item in $val.Split(',')) {
                    $kv = $item.Split([char[]]@(':'), 2)
                    if ($kv.Count -ne 2) {
                        throw "${Location} ${key}: malformed plural entry"
                    }
                    $fields += $kv[1]
                }
            } elseif ($kind -eq "string") {
                $fields = @($val)
            } elseif ($kind -eq "string-array") {
                $fields = $val.Split(',')
            } else {
                throw "${Location}: unsupported Compose value type '$kind'"
            }
            foreach ($field in $fields) {
                try {
                    $decoded = [Convert]::FromBase64String($field)
                } catch {
                    throw "${Location} ${key}: invalid base64 payload"
                }
                Assert-NoObsoleteText -Text ($latin1.GetString($decoded)) -Location "${Location} ${key}"
            }
        }
    }

    function Test-NativePayload {
        param(
            [byte[]]$Prefix,
            [int]$PrefixCount,
            [System.IO.Stream]$Stream,
            [string]$FileName,
            [string]$Location,
            [System.Collections.Generic.HashSet[string]]$Metadata
        )

        # Scan fixed windows. Leave enough context on both sides of each codec hit
        # to distinguish a complete reviewed literal from a substring of a longer one.
        # The window also covers every forbidden marker and UTF-16 obsolete needle.
        $allowed = $reviewed[$FileName]
        $buf = [byte[]]::new(32768)
        [Array]::Copy($Prefix, $buf, $PrefixCount)
        $used = $PrefixCount
        $firstCodec = 0
        $needConfig = $FileName.StartsWith("libmpv", [StringComparison]::OrdinalIgnoreCase)
        $needFeatures = $true
        $eof = $false
        while (-not $eof) {
            # A compressed stream may return short reads even before EOF.
            while ($used -lt $buf.Length) {
                $n = $Stream.Read($buf, $used, $buf.Length - $used)
                if ($n -eq 0) { $eof = $true; break }
                $used += $n
            }
            $text = $latin1.GetString($buf, 0, $used)
            Assert-NoObsoleteText -Text $text -Location $Location
            foreach ($marker in $forbiddenMarkers) {
                if ($text.IndexOf($marker, [StringComparison]::OrdinalIgnoreCase) -ge 0) {
                    throw "${Location}: prohibited media build marker $marker"
                }
            }

            $codecLimit = if ($eof) { $used } else { $used - $nativeContext }
            $advance = $codecLimit - $nativeContext
            foreach ($m in $codecRegex.Matches($text)) {
                if ($m.Index -lt $firstCodec -or $m.Index -ge $codecLimit) { continue }
                $start = $m.Index
                $end = $m.Index + $m.Length
                while ($start -gt 0 -and $buf[$start - 1] -ge 32 -and $buf[$start - 1] -le 126 -and
                       $end - $start -lt $nativeContext) { $start-- }
                while ($end -lt $used -and $buf[$end] -ge 32 -and $buf[$end] -le 126 -and
                       $end - $start -lt $nativeContext) { $end++ }
                $literal = $text.Substring($start, $end - $start)
                if ($null -eq $allowed -or -not $allowed.Contains($literal)) {
                    throw "${Location}: unreviewed codec string '$literal'"
                }
                [void]$Metadata.Add("${FileName}: $literal")
            }

            # Never approve a partial configuration or feature line. Carry the
            # entire unfinished line, including the label, into the next read.
            if ($needFeatures) {
                $feat = $enabledFeaturesRegex.Match($text)
                if ($feat.Success) {
                    if (-not $eof -and $feat.Index + $feat.Length -eq $used) {
                        $advance = [Math]::Min($advance, $feat.Index)
                    } elseif ($feat.Groups[1].Length -gt 0) {
                        $needFeatures = $false
                        if (($feat.Groups[1].Value -split '\s+') -contains "gpl") {
                            throw "${Location}: prohibited mpv 'gpl' feature token in 'List of enabled features:'"
                        }
                    }
                }
            }
            if ($needConfig) {
                $cfg = $mpvConfigRegex.Match($text)
                if ($cfg.Success) {
                    if (-not $eof -and $cfg.Index + $cfg.Length -eq $used) {
                        $advance = [Math]::Min($advance, $cfg.Index)
                    } elseif ($cfg.Groups[1].Length -gt 0) {
                        if ($cfg.Groups[1].Value.IndexOf("-Dgpl=false", [StringComparison]::Ordinal) -lt 0) {
                            throw "${Location}: missing positive LGPL evidence ('Configuration: ... -Dgpl=false')"
                        }
                        $needConfig = $false
                    }
                }
            }
            if ($eof) { break }
            if ($advance -le 0) {
                throw "${Location}: native media build metadata exceeds the scan window"
            }
            $used -= $advance
            $firstCodec = $codecLimit - $advance
            [Array]::Copy($buf, $advance, $buf, 0, $used)
        }
        if ($needConfig) {
            throw "${Location}: missing positive LGPL evidence ('Configuration: ... -Dgpl=false')"
        }
    }

    function Test-IsNativePrefix {
        param([byte[]]$Prefix, [int]$Count)
        if ($Count -ge 2 -and $Prefix[0] -eq 0x4D -and $Prefix[1] -eq 0x5A) { return $true }
        if ($Count -ge 4 -and $Prefix[0] -eq 0x7F -and $Prefix[1] -eq 0x45 -and $Prefix[2] -eq 0x4C -and $Prefix[3] -eq 0x46) { return $true }
        if ($Count -ge 4) {
            $b0 = $Prefix[0]; $b1 = $Prefix[1]; $b2 = $Prefix[2]; $b3 = $Prefix[3]
            if (($b0 -eq 0xFE -and $b1 -eq 0xED -and $b2 -eq 0xFA -and ($b3 -eq 0xCE -or $b3 -eq 0xCF)) -or
                (($b0 -eq 0xCE -or $b0 -eq 0xCF) -and $b1 -eq 0xFA -and $b2 -eq 0xED -and $b3 -eq 0xFE)) {
                return $true
            }
            if ($Count -ge 8 -and $b0 -eq 0xCA -and $b1 -eq 0xFE -and $b2 -eq 0xBA -and $b3 -eq 0xBE) {
                $nfat = ([uint32]$Prefix[4] -shl 24) -bor ([uint32]$Prefix[5] -shl 16) -bor ([uint32]$Prefix[6] -shl 8) -bor [uint32]$Prefix[7]
                if ($nfat -gt 0 -and $nfat -lt 32) {
                    return $true
                }
            }
        }
        return $false
    }

    function Invoke-ScanZipArchive {
        param(
            [System.IO.Compression.ZipArchive]$Archive,
            [string]$Label,
            $State
        )
        foreach ($entry in $Archive.Entries) {
            $normName = $entry.FullName.Replace('\', '/')
            Assert-NoObsoleteText -Text $normName -Location $Label
            if ($normName.EndsWith("/") -and $entry.Length -eq 0) {
                continue
            }
            $segments = $normName.Split('/')
            $fileName = $segments[$segments.Count - 1]
            if ([string]::IsNullOrEmpty($fileName)) { continue }
            $location = "${Label}!/${normName}"

            if ($fileName.Equals("gpl-3.0.txt", [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "${location}: forbidden license filename"
            }
            if (-not $AllowCustomSeed -and $fileName.Equals("dialbird_custom_seed.json", [System.StringComparison]::OrdinalIgnoreCase)) {
                throw "${location}: forbidden custom seed payload in standard release artifact"
            }
            $lowerName = $fileName.ToLowerInvariant()
            if ($lowerName.Contains("libvlc") -or $lowerName.Contains("x264") -or $lowerName.Contains("x265") -or $lowerName.Contains("rubberband") -or $lowerName.Contains("fdk-aac") -or $lowerName.Contains("fdk_aac") -or $lowerName.Contains("dvdcss")) {
                throw "${location}: forbidden library name"
            }

            $ext = [System.IO.Path]::GetExtension($fileName).ToLowerInvariant()
            $stream = $entry.Open()
            try {
                $prefix = [byte[]]::new(8)
                $prefixCount = 0
                while ($prefixCount -lt 8) {
                    $n = $stream.Read($prefix, $prefixCount, 8 - $prefixCount)
                    if ($n -le 0) { break }
                    $prefixCount += $n
                }

                if ($ext -in @(".jar", ".zip", ".aar")) {
                    # ZipArchive requires seeking. Spool nested archives to disk without
                    # enumerating bytes into the PowerShell object pipeline.
                    $nestedPath = Join-Path ([IO.Path]::GetTempPath()) ([IO.Path]::GetRandomFileName())
                    $nestedMs = [IO.FileStream]::new($nestedPath, [IO.FileMode]::CreateNew, [IO.FileAccess]::ReadWrite,
                        [IO.FileShare]::None, 65536, [IO.FileOptions]::DeleteOnClose)
                    try {
                        $nestedMs.Write($prefix, 0, $prefixCount)
                        $stream.CopyTo($nestedMs)
                        $nestedMs.Position = 0
                        $nestedZip = New-Object System.IO.Compression.ZipArchive($nestedMs, [System.IO.Compression.ZipArchiveMode]::Read, $false)
                        try {
                            Invoke-ScanZipArchive -Archive $nestedZip -Label $location -State $State
                        } finally {
                            $nestedZip.Dispose()
                        }
                    } finally {
                        $nestedMs.Dispose()
                    }
                } elseif ((Test-IsNativePrefix -Prefix $prefix -Count $prefixCount) -or ($ext -in @(".jnilib", ".dylib", ".dll", ".exe", ".so"))) {
                    Test-NativePayload -Prefix $prefix -PrefixCount $prefixCount -Stream $stream -FileName $fileName -Location $location -Metadata $State.Metadata
                    $State.NativeCount++
                } elseif ($ext -eq ".cvr") {
                    $cvrBytes = Read-AllEntryBytes -Prefix $prefix -PrefixCount $prefixCount -Stream $stream
                    Test-CvrPayload -Data $cvrBytes -Location $location
                    $State.ComposeCount++
                    if ($segments.Count -ge 3 -and
                        $segments[$segments.Count - 3] -eq "com.dialbird.shared.ui.generated.resources" -and
                        $fileName -eq "strings.commonMain.cvr") {
                        [void]$State.Locales.Add($segments[$segments.Count - 2])
                    }
                } elseif ($fileName -in @("resources.arsc", "resources.pb", "resources.pri", "AppxManifest.xml")) {
                    Test-StreamText -Prefix $prefix -PrefixCount $prefixCount -Stream $stream -Location $location
                    $State.OtherResCount++
                } else {
                    Test-StreamText -Prefix $prefix -PrefixCount $prefixCount -Stream $stream -Location $location
                }
            } finally {
                $stream.Dispose()
            }
        }
    }

    foreach ($pkgPath in $Packages) {
        if (-not (Test-Path -LiteralPath $pkgPath -PathType Leaf)) {
            throw "Release package not found: $pkgPath"
        }
        $pkgName = [System.IO.Path]::GetFileName($pkgPath)
        $pkgExt = [System.IO.Path]::GetExtension($pkgPath).ToLowerInvariant()
        $licDir = if ($licenseDirs.ContainsKey($pkgExt)) { $licenseDirs[$pkgExt] } else { $null }
        $state = [PSCustomObject]@{
            NativeCount   = 0
            ComposeCount  = 0
            OtherResCount = 0
            Locales       = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
            Metadata      = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
        }

        $zip = [System.IO.Compression.ZipFile]::OpenRead($pkgPath)
        try {
            if ($licDir) {
                $nonEmptyEntries = [System.Collections.Generic.HashSet[string]]::new([System.StringComparer]::Ordinal)
                foreach ($e in $zip.Entries) {
                    if ($e.Length -gt 0) {
                        [void]$nonEmptyEntries.Add($e.FullName.Replace('\', '/'))
                    }
                }
                $missingLics = @()
                $effectiveLicenses = if ($pkgExt -in @(".apk", ".aab")) { $requiredLicenses + $androidExtraLicenses } else { $requiredLicenses }
                foreach ($lic in $effectiveLicenses) {
                    if (-not $nonEmptyEntries.Contains("${licDir}/${lic}")) {
                        $missingLics += $lic
                    }
                }
                if ($missingLics.Count -gt 0) {
                    throw "${pkgPath}: missing license files $($missingLics -join ', ')"
                }
            }
            Invoke-ScanZipArchive -Archive $zip -Label $pkgName -State $state
        } finally {
            $zip.Dispose()
        }

        if ($state.NativeCount -le 0) {
            throw "${pkgPath}: no native entries scanned"
        }
        if ($licDir) {
            if ($state.ComposeCount -le 0 -or ($pkgExt -ne ".zip" -and $state.OtherResCount -le 0)) {
                throw "${pkgPath}: release resources missing (compose=$($state.ComposeCount), other=$($state.OtherResCount))"
            }
            $actualLocales = @($state.Locales | Sort-Object)
            if (($actualLocales -join ',') -ne ($expectedLocales -join ',')) {
                throw "${pkgPath}: unexpected set of packaged Compose locales: $($actualLocales -join ', ')"
            }
        }
        Write-Host ("{0}: {1} Compose tables, {2} native, {3} other resource tables/manifests" -f $pkgName, $state.ComposeCount, $state.NativeCount, $state.OtherResCount)
        foreach ($m in ($state.Metadata | Sort-Object)) {
            Write-Host "  $m"
        }
    }
}

if ($Packages.Count -gt 0) {
    Test-ReleaseArchiveMedia -Packages $Packages -AllowCustomSeed:$AllowCustomSeed
}
