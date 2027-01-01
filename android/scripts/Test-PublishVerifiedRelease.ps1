$ErrorActionPreference = "Stop"
. (Join-Path $PSScriptRoot "Publish-VerifiedRelease.ps1")
$python = Get-ReleasePython
$testRoot = Join-Path ([IO.Path]::GetTempPath()) ("dialbird-release-test-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $testRoot | Out-Null

function New-StagedArtifact {
    param([string]$Name, [switch]$RejectedComment, [switch]$OmitAndroidOffer)
    $stage = Join-Path $testRoot "staged-$Name.apk"
    $pythonSource = @'
import sys, zipfile

filename, rejected, omit_offer, marker = sys.argv[1:]
lics = [
    "Apache-2.0.txt", "LGPL-2.1.txt", "LGPL-3.0.txt", "LGPL-3.0-GPL-reference.txt",
    "OFL-IBM-Plex-Sans.txt", "THIRD-PARTY-NOTICES.txt", "ANDROID-NATIVE-INVENTORY.json",
]
if omit_offer != "True":
    lics.append("ANDROID-NATIVE-SOURCE-OFFER.txt")
with zipfile.ZipFile(filename, "w") as archive:
    for name in lics:
        archive.writestr("assets/licenses/" + name, "fixture")
    for locale in ("values", "values-ar", "values-es", "values-fr", "values-hi", "values-pt-rBR", "values-zh-rCN"):
        root = "assets/com.dialbird.shared.ui.generated.resources/"
        archive.writestr(root + locale + "/strings.commonMain.cvr", "version:0\nstring|test|d2VsbA==")
    archive.writestr("resources.arsc", marker)
    archive.writestr("lib/arm64-v8a/libfixture.so", b"\x7fELFfixture")
    if rejected == "True":
        archive.comment = b"lib" + b"vlc"
'@
    $pythonSource | & $python - $stage ([string]$RejectedComment.IsPresent) ([string]$OmitAndroidOffer.IsPresent) $Name
    if ($LASTEXITCODE -ne 0) { throw "Failed to generate the ZIP fixture" }
    return @{
        StagePath = $stage
        DestPath = Join-Path $testRoot "public-$Name.apk"
        Sha256 = (Get-FileHash -LiteralPath $stage).Hash
    }
}

function Assert-Text {
    param([string]$Path, [string]$Expected)
    if ([IO.File]::ReadAllText($Path) -ne $Expected) {
        throw "Expected previous public bytes at $Path"
    }
}

try {
    $digest = "ab" * 32
    $legacy = "Signer #1 certificate SHA-256 digest: $($digest.ToUpperInvariant())"
    $modern = "V3.0 Signer: certificate SHA-256 digest: $digest"
    $keyLine = "V3.0 Signer: public key SHA-256 digest: $('cd' * 32)"
    foreach ($line in @($legacy, $modern)) {
        if ((Get-ApkSignerSha256 -Lines @("Number of signers: 1", $keyLine, $line)) -cne $digest) {
            throw "Failed to read apksigner certificate fingerprint"
        }
    }
    foreach ($lines in @(
        @($keyLine),
        @("Signer #1 certificate SHA-256 digest: abc"),
        @("Number of signers: 2", $modern),
        @($modern, "V2 Signer: certificate SHA-256 digest: $('cd' * 32)")
    )) {
        $rejectedSigner = $false
        try { Get-ApkSignerSha256 -Lines $lines | Out-Null } catch { $rejectedSigner = $true }
        if (-not $rejectedSigner) { throw "Accepted invalid APK signer output" }
    }

    if (Test-Path -LiteralPath (Join-Path $PSScriptRoot "Verify-ReleaseMedia.ps1")) {
        throw "Retired Verify-ReleaseMedia.ps1 must stay removed; release_media.py is the single verifier"
    }
    if (Get-Command Test-ReleaseArchiveMedia -ErrorAction SilentlyContinue) {
        throw "Retired Test-ReleaseArchiveMedia should no longer be loaded by Publish-VerifiedRelease.ps1"
    }

    $rejected = New-StagedArtifact -Name "rejected" -RejectedComment
    [IO.File]::WriteAllText($rejected.DestPath, "previous")
    # Archive metadata markers are rejected by the single Python release_media verifier.
    try {
        Publish-VerifiedRelease -Artifacts @($rejected) -PythonExe $python
        throw "Expected a rejected archive"
    } catch {
        if ($_ -notmatch 'verify-release-media\.py rejected') { throw }
    }
    Assert-Text -Path $rejected.DestPath -Expected "previous"

    # H49: APK missing ANDROID-NATIVE-SOURCE-OFFER.txt must be rejected before publishing.
    $missingOffer = New-StagedArtifact -Name "missing-offer" -OmitAndroidOffer
    [IO.File]::WriteAllText($missingOffer.DestPath, "previous missing offer")
    try {
        Publish-VerifiedRelease -Artifacts @($missingOffer) -PythonExe $python
        throw "Expected an APK missing ANDROID-NATIVE-SOURCE-OFFER.txt to be rejected"
    } catch {
        if ($_ -notmatch 'ANDROID-NATIVE-SOURCE-OFFER\.txt') { throw }
    }
    Assert-Text -Path $missingOffer.DestPath -Expected "previous missing offer"

    # Regression for Windows PowerShell 5.1: stderr emitted by probes or verifiers under
    # $ErrorActionPreference = "Stop" with 2>&1 capture must not raise RemoteException.
    $rejectedStderr = New-StagedArtifact -Name "rejected-stderr" -RejectedComment
    [IO.File]::WriteAllText($rejectedStderr.DestPath, "previous stderr")
    $rejectedStderrError = $null
    try {
        $null = & { Publish-VerifiedRelease -Artifacts @($rejectedStderr) -PythonExe $python } 2>&1
        throw "Expected a rejected archive under 2>&1 capture"
    } catch {
        $rejectedStderrError = $_
    }
    if ("$rejectedStderrError" -notmatch 'verify-release-media\.py rejected the staged release \(exit 1\):.*obsolete media engine reference') {
        throw "Expected structured verifier rejection instead of RemoteException, got: $rejectedStderrError"
    }
    Assert-Text -Path $rejectedStderr.DestPath -Expected "previous stderr"

    $noisyVerifier = Join-Path $testRoot "noisy-verifier.py"
    [IO.File]::WriteAllText($noisyVerifier, @"
import runpy, sys
sys.stderr.write("warning: simulated verifier stderr diagnostics\n")
sys.stderr.flush()
runpy.run_path(r'''$($script:ReleaseMediaVerifier)''', run_name="__main__")
"@)
    $savedVerifier = $script:ReleaseMediaVerifier
    $stderrPass = New-StagedArtifact -Name "stderr-pass"
    [IO.File]::WriteAllText($stderrPass.DestPath, "previous stderr pass")
    try {
        $script:ReleaseMediaVerifier = $noisyVerifier
        $null = & { Publish-VerifiedRelease -Artifacts @($stderrPass) -PythonExe $python } 2>&1
    } finally {
        $script:ReleaseMediaVerifier = $savedVerifier
    }
    if ((Get-FileHash -LiteralPath $stderrPass.DestPath).Hash -ne $stderrPass.Sha256) {
        throw "Verifier stderr diagnostics aborted a valid release under 2>&1 capture"
    }

    $shimDir = Join-Path $testRoot "shims"
    New-Item -ItemType Directory -Path $shimDir | Out-Null
    if ($env:OS -eq "Windows_NT") {
        [IO.File]::WriteAllText((Join-Path $shimDir "python3.cmd"), "@echo simulated python3 stderr>&2`r`n@exit /b 1`r`n")
    } else {
        $posixShim = Join-Path $shimDir "python3"
        [IO.File]::WriteAllText($posixShim, "#!/bin/sh`necho 'simulated python3 stderr' >&2`nexit 1`n")
        & chmod +x $posixShim
    }
    $savedPath = $env:PATH
    $savedPythonEnv = $env:DIALBIRD_PYTHON_EXE
    try {
        $env:PATH = $shimDir
        $env:DIALBIRD_PYTHON_EXE = ""
        $missingPy = & { Get-ReleasePython -AllowMissing } 2>&1
        if ($null -ne $missingPy) {
            throw "Expected -AllowMissing to return `$null when all candidates fail, got: $missingPy"
        }
        $env:DIALBIRD_PYTHON_EXE = $python
        $overridePy = & { Get-ReleasePython } 2>&1
        if ($overridePy -ne $python) {
            throw "Expected DIALBIRD_PYTHON_EXE override to resolve $python, got: $overridePy"
        }
    } finally {
        $env:PATH = $savedPath
        $env:DIALBIRD_PYTHON_EXE = $savedPythonEnv
    }

    $changed = New-StagedArtifact -Name "changed"
    [IO.File]::WriteAllText($changed.DestPath, "previous hash")
    $changed.Sha256 = "0" * 64
    try {
        Publish-VerifiedRelease -Artifacts @($changed) -PythonExe $python
        throw "Expected a changed staged archive to be rejected"
    } catch {
        if ($_ -notmatch 'Staged release changed before publishing') { throw }
    }
    Assert-Text -Path $changed.DestPath -Expected "previous hash"

    $first = New-StagedArtifact -Name "first"
    $blocked = New-StagedArtifact -Name "blocked"
    [IO.File]::WriteAllText($first.DestPath, "previous first")
    New-Item -ItemType Directory -Path $blocked.DestPath | Out-Null
    $failed = $false
    try {
        Publish-VerifiedRelease -Artifacts @($first, $blocked) -PythonExe $python
    } catch {
        $failed = $true
    }
    if (-not $failed) { throw "Expected destination collision to fail publishing" }
    Assert-Text -Path $first.DestPath -Expected "previous first"
    if (@(Get-ChildItem -LiteralPath $testRoot -Filter "*.bak.*").Count -ne 0) {
        throw "A successfully rolled-back release left backups behind"
    }

    $cleanup = New-StagedArtifact -Name "cleanup"
    [IO.File]::WriteAllText($cleanup.DestPath, "previous cleanup")
    & {
        function Remove-Item {
            [CmdletBinding()]
            param([string]$LiteralPath, [switch]$Force)
            if ($LiteralPath -like "*.bak.*") { throw "Simulated backup cleanup failure" }
            Microsoft.PowerShell.Management\Remove-Item @PSBoundParameters
        }
        Publish-VerifiedRelease -Artifacts @($cleanup) -PythonExe $python
    }
    if ((Get-FileHash -LiteralPath $cleanup.DestPath).Hash -ne $cleanup.Sha256) {
        throw "Backup cleanup failure invalidated a successfully published release"
    }
    $backups = @(Get-ChildItem -LiteralPath $testRoot -Filter "public-cleanup.apk.bak.*")
    if ($backups.Count -ne 1) { throw "Expected a recoverable backup after cleanup failed" }
    Assert-Text -Path $backups[0].FullName -Expected "previous cleanup"
    $concurrent = New-StagedArtifact -Name "concurrent"
    [IO.File]::WriteAllText($concurrent.DestPath, "previous concurrent")
    $firstPublisher = Enter-ReleasePublishLock -Directory $testRoot
    $attempted = [Threading.ManualResetEventSlim]::new()
    $worker = [PowerShell]::Create()
    try {
        [void]$worker.AddScript({
            param($Publisher, $Artifact, $Python, $Attempted)
            . $Publisher
            $openLock = ${function:Enter-ReleasePublishLock}
            function Enter-ReleasePublishLock {
                param([string]$Directory)
                $Attempted.Set()
                & $openLock -Directory $Directory
            }
            Publish-VerifiedRelease -Artifacts @($Artifact) -PythonExe $Python
        }.ToString()).AddArgument((Join-Path $PSScriptRoot "Publish-VerifiedRelease.ps1")).AddArgument($concurrent).AddArgument($python).AddArgument($attempted)
        $result = $worker.BeginInvoke()
        if (-not $attempted.Wait(10000)) { throw "The second publisher did not reach the release lock" }
        if ($result.AsyncWaitHandle.WaitOne(300)) { throw "The second publisher bypassed a held release lock" }
        Assert-Text -Path $concurrent.DestPath -Expected "previous concurrent"
        $firstPublisher.Dispose()
        $worker.EndInvoke($result)
        if ($worker.HadErrors) { throw ($worker.Streams.Error | Out-String) }
        if ((Get-FileHash -LiteralPath $concurrent.DestPath).Hash -ne $concurrent.Sha256) {
            throw "The second publisher did not install the verified artifact after the lock was released"
        }
    } finally {
        $firstPublisher.Dispose()
        $worker.Dispose()
        $attempted.Dispose()
    }
    Write-Host "Release publication passed verifier rejection, staged hash, rollback, backup cleanup, and concurrent-writer checks."
} finally {
    Remove-Item -LiteralPath $testRoot -Recurse -Force
}
