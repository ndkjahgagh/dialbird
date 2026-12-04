$ErrorActionPreference = 'Stop'
$spikeDir = (Resolve-Path (Split-Path -Parent $PSScriptRoot)).Path
# Resolve physical path in case script was invoked via subst Y:
if ($spikeDir -match '^Y:\\') {
    $spikeDir = "c:\AntigravityWorkspace\Computers, Home Networking, Plex, NAS\dialbird\spikes\windows-mpv-dvr"
}
$appDir = Join-Path $spikeDir "build\app-image\DialbirdDesktop"
$uiExe = Join-Path $appDir "DialbirdDesktop.exe"
$agentExe = Join-Path $appDir "dialbird-dvr-agent.exe"
$mediaFile = Join-Path $spikeDir "test-media\test_1080p60_ch1.ts"
$outDir = Join-Path $spikeDir "test-output\gate2"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

if (-not (Test-Path $uiExe)) { throw "Missing $uiExe" }
if (-not (Test-Path $agentExe)) { throw "Missing $agentExe" }

$dbPath = Join-Path $outDir "dialbird_dvr_wal.db"
$recTsPath = Join-Path $outDir "live_recording.ts"
$agentLog = Join-Path $outDir "agent.log"
$loopbackLog = Join-Path $outDir "loopback.log"
$chaseJson = Join-Path $outDir "chase_report.json"
$chaseLog = Join-Path $outDir "chase_ui.log"
$taskName = "DialbirdSpikeDvrAgentTest"
$jobId = "spike-job-$(Get-Date -Format 'HHmmss')"
$port = 18942

Remove-Item "$dbPath*", $recTsPath, $agentLog, $loopbackLog, $chaseJson, $chaseLog -Force -ErrorAction SilentlyContinue

Write-Host "=== 1. Verifying packaged dual launchers (--probe) ==="
& $agentExe --probe --db $dbPath
if ($LASTEXITCODE -ne 0) { throw "agent --probe failed" }
& $uiExe --probe
if ($LASTEXITCODE -ne 0) { throw "ui --probe failed" }

Write-Host "`n=== 2. Starting local loopback HTTP MPEG-TS server on 127.0.0.1:$port ==="
$loopbackProc = Start-Process -FilePath $agentExe `
    -ArgumentList @("--serve-loopback", "--media", "`"$mediaFile`"", "--port", "$port", "--duration-sec", "32", "--kbps", "8000") `
    -WindowStyle Hidden -PassThru -RedirectStandardOutput $loopbackLog -RedirectStandardError "$loopbackLog.err"

Start-Sleep -Seconds 2

try {
    Write-Host "`n=== 3. Registering Windows Task Scheduler job ($taskName, Run only when user is logged on) ==="
    $prevPref = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    cmd /c "schtasks.exe /Delete /TN `"$taskName`" /F >nul 2>&1"
    $ErrorActionPreference = $prevPref

    $taskArgs = "--record --source http://127.0.0.1:$port/stream.ts --out `"$recTsPath`" --db `"$dbPath`" --job-id $jobId --duration-sec 22 --tick-ms 250 --log `"$agentLog`""
    $startIso = (Get-Date).AddMinutes(10).ToString("yyyy-MM-ddTHH:mm:ss")
    $taskXmlPath = Join-Path $outDir "task.xml"
    $escExe = [System.Security.SecurityElement]::Escape($agentExe)
    $escArgs = [System.Security.SecurityElement]::Escape($taskArgs)
    $escDir = [System.Security.SecurityElement]::Escape($appDir)
    $userId = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    $escUser = [System.Security.SecurityElement]::Escape($userId)
    $xml = @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <Triggers>
    <TimeTrigger>
      <StartBoundary>$startIso</StartBoundary>
      <Enabled>true</Enabled>
    </TimeTrigger>
  </Triggers>
  <Principals>
    <Principal id="Author">
      <UserId>$escUser</UserId>
      <LogonType>InteractiveToken</LogonType>
      <RunLevel>LeastPrivilege</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <ExecutionTimeLimit>PT5M</ExecutionTimeLimit>
    <Enabled>true</Enabled>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>$escExe</Command>
      <Arguments>$escArgs</Arguments>
      <WorkingDirectory>$escDir</WorkingDirectory>
    </Exec>
  </Actions>
</Task>
"@
    Set-Content -Path $taskXmlPath -Value $xml -Encoding Unicode
    & schtasks.exe /Create /TN $taskName /XML $taskXmlPath /F
    if ($LASTEXITCODE -ne 0) { throw "schtasks /Create /XML failed with $LASTEXITCODE" }

    Write-Host "Task Scheduler XML/Query check:"
    & schtasks.exe /Query /TN $taskName /V /FO LIST | Select-String "TaskName|Status|Logon Mode|Task To Run|Run As User" | ForEach-Object { Write-Host "  $($_.Line)" }

    Write-Host "`n=== 4. Triggering scheduled headless DVR recording while UI is CLOSED ==="
    & schtasks.exe /Run /TN $taskName
    if ($LASTEXITCODE -ne 0) { throw "schtasks /Run failed" }

    # Wait for growing .ts file + WAL db files while Compose UI is still closed
    $ready = $false
    for ($i = 0; $i -lt 30; $i++) {
        Start-Sleep -Milliseconds 300
        if ((Test-Path $recTsPath) -and ((Get-Item $recTsPath).Length -gt 500000) -and (Test-Path "$dbPath-wal")) {
            $ready = $true
            break
        }
    }
    if (-not $ready) {
        Write-Host "Agent log so far:"
        Get-Content $agentLog -ErrorAction SilentlyContinue
        throw "Agent did not produce growing TS + WAL file in time"
    }
    $preLen = (Get-Item $recTsPath).Length
    $walLen = (Get-Item "$dbPath-wal").Length
    Write-Host "Confirmed headless agent recording with UI closed: tsSize=$preLen bytes, walSize=$walLen bytes"

    Write-Host "`n=== 5. Launching Compose UI mid-recording for Chase-Play + Room WAL contention test ==="
    $uiProc = Start-Process -FilePath $uiExe `
        -ArgumentList @("--chase-db", "`"$dbPath`"", "--chase-job", $jobId, "--chase-seconds", "10", "--chase-out", "`"$chaseJson`"") `
        -PassThru -RedirectStandardOutput $chaseLog -RedirectStandardError "$chaseLog.err"

    $uiExited = $uiProc.WaitForExit(25000)
    if (-not $uiExited) {
        $uiProc.Kill()
        throw "Chase UI timed out"
    }
    Write-Host "Chase UI exit code: $($uiProc.ExitCode)"

    # Wait up to 15s for agent to finish cleanly
    for ($i = 0; $i -lt 30; $i++) {
        $st = (& schtasks.exe /Query /TN $taskName /FO LIST | Select-String "Status:").Line
        if ($st -notmatch "Running") { break }
        Start-Sleep -Milliseconds 500
    }

    Write-Host "`n=== 6. Gate 2 Results ==="
    if (Test-Path $chaseJson) {
        Get-Content $chaseJson -Raw
    } else {
        Write-Host "Chase report missing. UI Log:"
        Get-Content $chaseLog -ErrorAction SilentlyContinue
        Get-Content "$chaseLog.err" -ErrorAction SilentlyContinue
    }
    Write-Host "`n=== Agent Log ==="
    Get-Content $agentLog -ErrorAction SilentlyContinue
} finally {
    Write-Host "`n=== Cleaning up Task Scheduler job & loopback server ==="
    $ErrorActionPreference = 'Continue'
    cmd /c "schtasks.exe /End /TN `"$taskName`" >nul 2>&1"
    cmd /c "schtasks.exe /Delete /TN `"$taskName`" /F >nul 2>&1"
    if ($loopbackProc -and -not $loopbackProc.HasExited) {
        $loopbackProc.Kill()
    }
}
