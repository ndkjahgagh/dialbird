$ErrorActionPreference = "Stop"

$script:ReleaseMediaVerifier = Join-Path $PSScriptRoot "verify-release-media.py"

function Get-ApkSignerSha256 {
    param([string[]]$Lines)

    # Build Tools 37 labels certificates by signature scheme instead of signer index.
    $digest = $null
    foreach ($line in $Lines) {
        if ($line -match '^Number of signers:' -and $line -notmatch '^Number of signers:\s*1\s*$') {
            throw "Expected a single APK signer"
        }
        if ($line -match '^(?:Signer #\d+|V\d+(?:\.\d+)? Signer:) certificate SHA-256 digest:\s*([0-9a-f]{64})\s*$') {
            $value = $Matches[1].ToLowerInvariant()
            if ($digest -and $value -ne $digest) { throw "Conflicting APK signer certificates" }
            $digest = $value
        }
    }
    if (-not $digest) { throw "Could not extract signer SHA-256 digest" }
    return $digest
}

function Invoke-ReleaseNativeCommand {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [string[]]$ArgumentList = @()
    )

    $previousErrorAction = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    try {
        $global:LASTEXITCODE = -1
        $lines = @(& $FilePath @ArgumentList 2>&1 | ForEach-Object { "$_" })
        return [PSCustomObject]@{
            ExitCode = $LASTEXITCODE
            Lines    = $lines
            Output   = ($lines -join [Environment]::NewLine).Trim()
        }
    } catch {
        return [PSCustomObject]@{
            ExitCode = -1
            Lines    = @("$_")
            Output   = "$_".Trim()
        }
    } finally {
        $ErrorActionPreference = $previousErrorAction
    }
}

function Test-ExistingReleaseFile {
    param([string]$Path)
    if ([string]::IsNullOrWhiteSpace($Path)) { return $false }
    try {
        return [bool](Test-Path -LiteralPath $Path -PathType Leaf -ErrorAction SilentlyContinue)
    } catch {
        return $false
    }
}

function Test-ReleasePythonCandidate {
    param([string]$Candidate)
    if (-not (Test-ExistingReleaseFile -Path $Candidate)) { return $false }
    $probe = Invoke-ReleaseNativeCommand -FilePath $Candidate -ArgumentList @(
        "-c", "import sys; sys.exit(0 if sys.version_info.major == 3 else 1)"
    )
    return ($probe.ExitCode -eq 0)
}

function Get-ReleasePython {
    [CmdletBinding()]
    param([switch]$AllowMissing)

    if (-not [string]::IsNullOrWhiteSpace($env:DIALBIRD_PYTHON_EXE)) {
        $envCandidate = $env:DIALBIRD_PYTHON_EXE.Trim()
        if (Test-ReleasePythonCandidate -Candidate $envCandidate) {
            return $envCandidate
        }
    }

    $pathCandidates = @(Get-Command python3, python -CommandType Application -ErrorAction SilentlyContinue |
        Where-Object { $_.Source -notlike '*\WindowsApps\*' } |
        Select-Object -ExpandProperty Source -Unique)
    foreach ($candidate in $pathCandidates) {
        if (Test-ReleasePythonCandidate -Candidate $candidate) {
            return $candidate
        }
    }

    $pyLauncher = Get-Command py -CommandType Application -ErrorAction SilentlyContinue |
        Where-Object { $_.Source -notlike '*\WindowsApps\*' } |
        Select-Object -First 1
    if ($pyLauncher) {
        $pyResolve = Invoke-ReleaseNativeCommand -FilePath $pyLauncher.Source -ArgumentList @(
            "-3", "-c", "import sys; print(sys.executable)"
        )
        if ($pyResolve.ExitCode -eq 0) {
            $resolvedPy = @($pyResolve.Lines |
                ForEach-Object { $_.Trim() } |
                Where-Object { Test-ExistingReleaseFile -Path $_ }) | Select-Object -Last 1
            if ($resolvedPy -and (Test-ReleasePythonCandidate -Candidate $resolvedPy)) {
                return $resolvedPy
            }
        }
    }

    $uv = Get-Command uv -CommandType Application -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($uv) {
        $uvResolve = Invoke-ReleaseNativeCommand -FilePath $uv.Source -ArgumentList @("python", "find")
        if ($uvResolve.ExitCode -eq 0) {
            $resolvedUv = @($uvResolve.Lines |
                ForEach-Object { $_.Trim() } |
                Where-Object { Test-ExistingReleaseFile -Path $_ }) | Select-Object -Last 1
            if ($resolvedUv -and (Test-ReleasePythonCandidate -Candidate $resolvedUv)) {
                return $resolvedUv
            }
        }
    }

    if ($AllowMissing) {
        return $null
    }
    throw "Python 3 is required to verify the Android release before publishing. Install Python 3, add it to PATH, or set DIALBIRD_PYTHON_EXE."
}

function Enter-ReleasePublishLock {
    param([Parameter(Mandatory = $true)][string]$Directory)

    # Keep the lock file in place so all publishers open the same file, including after a crash.
    $lockPath = Join-Path $Directory ".dialbird-release.lock"
    $wait = [Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        try {
            return [IO.File]::Open($lockPath, [IO.FileMode]::OpenOrCreate, [IO.FileAccess]::ReadWrite, [IO.FileShare]::None)
        } catch {
            $failure = $_.Exception.GetBaseException()
            if ($failure -isnot [IO.IOException] -or ($failure.HResult -band 0xFFFF) -notin @(11, 32, 33)) {
                throw
            }
            if ($wait.Elapsed.TotalSeconds -ge 30) {
                throw "Another process is publishing Android release artifacts in $Directory."
            }
            Start-Sleep -Milliseconds 100
        }
    }
}

function Invoke-AtomicArtifactPublish {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)][object[]]$Artifacts,
        [scriptblock]$PrePublishCheck,
        [switch]$AllowMultipleDirectories
    )

    $releaseDirectories = @($Artifacts | ForEach-Object {
        [IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($_.DestPath))
    } | Sort-Object -Unique)
    if (-not $AllowMultipleDirectories -and $releaseDirectories.Count -ne 1) {
        throw "All staged Android artifacts must be published to the same release directory."
    }

    $tx = [Guid]::NewGuid().ToString("N")
    $published = [System.Collections.Generic.List[object]]::new()
    $locks = [System.Collections.Generic.List[object]]::new()
    try {
        foreach ($directory in $releaseDirectories) {
            $locks.Add((Enter-ReleasePublishLock -Directory $directory))
        }
        if ($PrePublishCheck) {
            & $PrePublishCheck
        }
        foreach ($item in $Artifacts) {
            $hash = (Get-FileHash -LiteralPath $item.StagePath -Algorithm SHA256 -ErrorAction Stop).Hash
            if ($hash -ne $item.Sha256) {
                throw "Staged release changed before publishing: $($item.StagePath)"
            }
        }
        foreach ($item in $Artifacts) {
            $backup = $null
            if ([IO.File]::Exists($item.DestPath)) {
                $backup = "$($item.DestPath).bak.$tx"
                # Register before Replace so a backup created by a failed replace can still be restored.
                $published.Add(@{ Destination = $item.DestPath; Backup = $backup })
                [IO.File]::Replace($item.StagePath, $item.DestPath, $backup)
            } else {
                [IO.File]::Move($item.StagePath, $item.DestPath)
                $published.Add(@{ Destination = $item.DestPath; Backup = $null })
            }
            $hash = (Get-FileHash -LiteralPath $item.DestPath -Algorithm SHA256 -ErrorAction Stop).Hash
            if ($hash -ne $item.Sha256) {
                throw "Published hash mismatch: $($item.DestPath)"
            }
        }
    } catch {
        $publishError = $_
        $rollbackErrors = @()
        for ($i = $published.Count - 1; $i -ge 0; $i--) {
            $entry = $published[$i]
            try {
                if (-not $entry.Backup) {
                    [IO.File]::Delete($entry.Destination)
                } elseif ([IO.File]::Exists($entry.Backup)) {
                    if ([IO.File]::Exists($entry.Destination)) {
                        [IO.File]::Replace($entry.Backup, $entry.Destination, [NullString]::Value)
                    } else {
                        [IO.File]::Move($entry.Backup, $entry.Destination)
                    }
                }
            } catch {
                $rollbackErrors += "Destination $($entry.Destination), backup $($entry.Backup): $_"
            }
        }
        if ($rollbackErrors.Count -gt 0) {
            throw "Release publish failed: $publishError. Some originals need manual recovery: $($rollbackErrors -join ' | ')"
        }
        throw $publishError
    } finally {
        for ($i = $locks.Count - 1; $i -ge 0; $i--) {
            $locks[$i].Dispose()
        }
    }
    foreach ($entry in $published) {
        if ($entry.Backup) {
            try {
                Remove-Item -LiteralPath $entry.Backup -Force -ErrorAction Stop
            } catch {
                Write-Warning "Release published successfully, but backup cleanup failed for $($entry.Backup): $_"
            }
        }
    }
}

function Publish-VerifiedRelease {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory = $true)][object[]]$Artifacts,
        [Parameter(Mandatory = $true)][string]$PythonExe
    )

    $releaseDirectories = @($Artifacts | ForEach-Object {
        [IO.Path]::GetDirectoryName([IO.Path]::GetFullPath($_.DestPath))
    } | Sort-Object -Unique)
    if ($releaseDirectories.Count -ne 1) {
        throw "All staged Android artifacts must be published to the same release directory."
    }

    $paths = @($Artifacts | Group-Object -Property { $_.Sha256 + [IO.Path]::GetExtension($_.StagePath) } |
        ForEach-Object { $_.Group[0].StagePath })
    $sourceZips = @($paths | Where-Object { $_ -like "*-android-lgpl-sources.zip" })
    if ($sourceZips.Count) {
        if ($sourceZips.Count -ne 1) { throw "Expected one Android LGPL source archive" }
        $paths = @($paths | Where-Object { $_ -notin $sourceZips })
        $sourceVerifier = Join-Path $PSScriptRoot "android_lgpl_sources.py"
        $sourceResult = Invoke-ReleaseNativeCommand -FilePath $PythonExe -ArgumentList (@("-B", $sourceVerifier) + $sourceZips + $paths)
        if ($sourceResult.ExitCode -ne 0) { throw "Release source verification failed. $($sourceResult.Output)" }
    }
    $verifierResult = Invoke-ReleaseNativeCommand -FilePath $PythonExe -ArgumentList (@("-B", $script:ReleaseMediaVerifier) + $paths)
    if ($verifierResult.ExitCode -ne 0) {
        $detail = if ($verifierResult.Output) { ": $($verifierResult.Output)" } else { "." }
        throw "verify-release-media.py rejected the staged release (exit $($verifierResult.ExitCode))$detail"
    }
    if ($verifierResult.Output) {
        Write-Host $verifierResult.Output
    }
    Invoke-AtomicArtifactPublish -Artifacts $Artifacts
}
