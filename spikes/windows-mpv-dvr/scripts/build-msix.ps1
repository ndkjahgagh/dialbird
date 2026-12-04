$ErrorActionPreference = 'Stop'
$spikeDir = Split-Path -Parent $PSScriptRoot
$appImageSrc = Join-Path $spikeDir "build\app-image\DialbirdDesktop"
$pkgDir = Join-Path $spikeDir "packaging"
$stageDir = Join-Path $spikeDir "build\msix-stage"
$msixOutDir = Join-Path $spikeDir "build\msix"
$msixPath = Join-Path $msixOutDir "DialbirdDesktopSpike.msix"
$makeAppx = Join-Path $spikeDir ".tools\winsdk\bin\10.0.28000.0\x64\makeappx.exe"
$signTool = Join-Path $spikeDir ".tools\winsdk\bin\10.0.28000.0\x64\signtool.exe"

if (-not (Test-Path $appImageSrc)) { throw "Missing app-image at $appImageSrc" }
if (-not (Test-Path $makeAppx)) { throw "Missing MakeAppx.exe at $makeAppx" }
if (-not (Test-Path $signTool)) { throw "Missing SignTool.exe at $signTool" }

if (Test-Path $stageDir) { Remove-Item $stageDir -Recurse -Force }
New-Item -ItemType Directory -Force -Path $stageDir, $msixOutDir | Out-Null

Copy-Item $appImageSrc (Join-Path $stageDir "DialbirdDesktop") -Recurse -Force
Copy-Item (Join-Path $pkgDir "AppxManifest.xml") (Join-Path $stageDir "AppxManifest.xml") -Force
Copy-Item (Join-Path $pkgDir "Assets") (Join-Path $stageDir "Assets") -Recurse -Force

Write-Host "=== Running MakeAppx.exe pack ==="
& $makeAppx pack /o /v /d $stageDir /p $msixPath
if ($LASTEXITCODE -ne 0) { throw "MakeAppx pack failed with exit code $LASTEXITCODE" }
Write-Host ("Built MSIX: {0} ({1:N2} MB)" -f $msixPath, ((Get-Item $msixPath).Length / 1MB))

$cert = $null
$pfxPath = Join-Path $msixOutDir "DialbirdSpikeTemp.pfx"
$cerPath = Join-Path $msixOutDir "DialbirdSpikeTemp.cer"
$pwdPlain = "DialbirdSpikeTemp!2026"
$pwdSec = ConvertTo-SecureString -String $pwdPlain -Force -AsPlainText

try {
    Write-Host "`n=== Creating temporary self-signed code-signing cert (CurrentUser\My) ==="
    $cert = New-SelfSignedCertificate -Type Custom -Subject "CN=DialbirdSpikeTest" `
        -KeyUsage DigitalSignature -FriendlyName "DialbirdSpikeTempCert" `
        -CertStoreLocation "Cert:\CurrentUser\My" `
        -TextExtension @("2.5.29.37={text}1.3.6.1.5.5.7.3.3", "2.5.29.19={text}")
    Export-PfxCertificate -Cert $cert -FilePath $pfxPath -Password $pwdSec | Out-Null
    Export-Certificate -Cert $cert -FilePath $cerPath | Out-Null

    Write-Host "`n=== Signing MSIX with SignTool.exe ==="
    & $signTool sign /fd SHA256 /f $pfxPath /p $pwdPlain $msixPath
    if ($LASTEXITCODE -ne 0) { throw "SignTool sign failed with exit code $LASTEXITCODE" }

    Write-Host "`n=== Verifying Authenticode signature ==="
    $sig = Get-AuthenticodeSignature $msixPath
    Write-Host "Signature status: $($sig.Status) | StatusMessage: $($sig.StatusMessage)"
    Write-Host "Signer Subject: $($sig.SignerCertificate.Subject) | Thumbprint: $($sig.SignerCertificate.Thumbprint)"

    Write-Host "`n=== Testing Add-AppxPackage sideload behavior (non-elevated) ==="
    $existing = Get-AppxPackage -Name "Dialbird.WindowsMpvDvrSpike" -ErrorAction SilentlyContinue
    if ($existing) { Remove-AppxPackage -Package $existing.PackageFullName }

    try {
        Add-AppxPackage -Path $msixPath -ErrorAction Stop
        Write-Host "SIDELOAD SUCCEEDED!"
        $installed = Get-AppxPackage -Name "Dialbird.WindowsMpvDvrSpike"
        Write-Host "Installed PackageFullName: $($installed.PackageFullName)"
        $aliasExe = Join-Path $env:LOCALAPPDATA "Microsoft\WindowsApps\dialbird-dvr-agent.exe"
        Write-Host "AppExecutionAlias exists: $(Test-Path $aliasExe) -> $aliasExe"
        if (Test-Path $aliasExe) {
            & $aliasExe --probe
        }
        Remove-AppxPackage -Package $installed.PackageFullName
        Write-Host "Cleaned up sideloaded test package."
    } catch {
        Write-Host "Add-AppxPackage failed cleanly (expected if cert not in TrustedPeople / DevMode disabled without Admin UAC):"
        Write-Host "  Error: $($_.Exception.Message)"
        # Check AppxPackaging EventLog / Deployment error details cleanly
        $lastErr = Get-WinEvent -LogName "Microsoft-Windows-AppXDeploymentServer/Operational" -MaxEvents 5 -ErrorAction SilentlyContinue |
            Select-Object TimeCreated, Id, Message
        foreach ($e in $lastErr) {
            Write-Host ("  AppXLog [{0}] {1}" -f $e.Id, ($e.Message -replace "\s+", " "))
        }
    }
} finally {
    if ($cert) {
        Remove-Item "Cert:\CurrentUser\My\$($cert.Thumbprint)" -Force -ErrorAction SilentlyContinue
    }
    Remove-Item $pfxPath, $cerPath -Force -ErrorAction SilentlyContinue
    Write-Host "Cleaned up temporary test certificate artifacts."
}
