param(
    [int]$DurationSec = 9
)
$ErrorActionPreference = 'Stop'
$spikeDir = Split-Path -Parent $PSScriptRoot
$javaExe = Join-Path $env:LOCALAPPDATA "Android\Tools\jdk17\bin\java.exe"
$cpFile = Join-Path $spikeDir "build\runtime-classpath.txt"
$dllPath = Join-Path $spikeDir ".tools\mpv-lgpl\libmpv-2.dll"
$mediaDir = Join-Path $spikeDir "test-media"
$outDir = Join-Path $spikeDir "test-output\gate1"
New-Item -ItemType Directory -Force -Path $outDir | Out-Null

if (-not (Test-Path $cpFile)) { throw "Missing $cpFile; run gradlew printRuntimeClasspath first" }
$cp = Get-Content $cpFile -Raw

$runs = @(
    @{ name = "A1_SW_1x4K60_viewport"; backend = "SW"; scenario = "SINGLE_4K60"; jvmArgs = @(); extra = @() },
    @{ name = "A1_SW_1x4K60_native4k"; backend = "SW"; scenario = "SINGLE_4K60"; jvmArgs = @(); extra = @("--native-4k") },
    @{ name = "A1_SW_2x2_1080p60"; backend = "SW"; scenario = "MULTI_2X2_1080P60"; jvmArgs = @(); extra = @() },

    @{ name = "A2_GL_PBO_1x4K60_viewport"; backend = "GL_PBO"; scenario = "SINGLE_4K60"; jvmArgs = @(); extra = @() },
    @{ name = "A2_GL_PBO_1x4K60_native4k"; backend = "GL_PBO"; scenario = "SINGLE_4K60"; jvmArgs = @(); extra = @("--native-4k") },
    @{ name = "A2_GL_PBO_2x2_1080p60"; backend = "GL_PBO"; scenario = "MULTI_2X2_1080P60"; jvmArgs = @(); extra = @() },

    @{ name = "A3_GL_SHARED_1x4K60"; backend = "GL_SHARED"; scenario = "SINGLE_4K60"; jvmArgs = @("-Dskiko.renderApi=OPENGL"); extra = @() },
    @{ name = "A3_GL_SHARED_2x2_1080p60"; backend = "GL_SHARED"; scenario = "MULTI_2X2_1080P60"; jvmArgs = @("-Dskiko.renderApi=OPENGL"); extra = @() },

    @{ name = "B_WID_SWING_1x4K60"; backend = "WID_SWING"; scenario = "SINGLE_4K60"; jvmArgs = @("-Dcompose.interop.blending=true"); extra = @() },
    @{ name = "B_WID_SWING_2x2_1080p60"; backend = "WID_SWING"; scenario = "MULTI_2X2_1080P60"; jvmArgs = @("-Dcompose.interop.blending=true"); extra = @() }
)

foreach ($r in $runs) {
    $outJson = Join-Path $outDir "$($r.name).json"
    $logTxt = Join-Path $outDir "$($r.name).log"
    Write-Host "`n=== Running $($r.name) ($($r.backend) / $($r.scenario)) ==="
    $argsList = @()
    $argsList += "-Xmx1536m"
    $argsList += "-Ddialbird.libmpv.path=$dllPath"
    $argsList += $r.jvmArgs
    $argsList += @("-cp", $cp, "com.dialbird.windows.spike.MainKt")
    $argsList += @("--bench", $r.backend, "--scenario", $r.scenario, "--duration-sec", "$DurationSec", "--media-dir", $mediaDir, "--bench-out", $outJson)
    $argsList += $r.extra

    $p = Start-Process -FilePath $javaExe -ArgumentList $argsList -NoNewWindow -PassThru -RedirectStandardOutput $logTxt -RedirectStandardError "$logTxt.err"
    $null = $p.Handle
    $finished = $p.WaitForExit(($DurationSec + 20) * 1000)
    if (-not $finished) {
        Write-Host "WARNING: $($r.name) timed out, killing process"
        $p.Kill()
    } else {
        Write-Host "ExitCode: $($p.ExitCode)"
    }
    if (Test-Path $outJson) {
        $j = Get-Content $outJson -Raw | ConvertFrom-Json
        Write-Host ("  Skiko={0} | UI_FPS={1:N1} | AvgTileFPS={2:N1} | MinTileFPS={3:N1} | ProcCPU={4:N1}% | SysCPU={5:N1}% | Heap={6:N0}MB | ResizeOK={7} | OverlayVisible={8}" -f `
            $j.skikoRenderApi, $j.uiFps, $j.avgTileFps, $j.minTileFps, $j.avgCpuProcessPct, $j.avgCpuSystemPct, $j.maxJvmHeapUsedMb, $j.resizeSurvived, $j.overlayVisibleOverVideo)
        Write-Host "  Overlay: $($j.overlayNotes)"
        if ($j.errors.Count -gt 0) { Write-Host "  Errors: $($j.errors -join '; ')" }
    } else {
        Write-Host "  NO REPORT PRODUCED. Tail of log:"
        Get-Content $logTxt -Tail 15 -ErrorAction SilentlyContinue
        Get-Content "$logTxt.err" -Tail 15 -ErrorAction SilentlyContinue
    }
}
