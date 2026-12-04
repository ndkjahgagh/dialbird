$ErrorActionPreference = 'Stop'
$spikeDir = Split-Path -Parent $PSScriptRoot
$ffmpeg = Join-Path $spikeDir ".tools\ffmpeg\ffmpeg-n8.1.4-win64-lgpl-shared-8.1\bin\ffmpeg.exe"
$ffprobe = Join-Path $spikeDir ".tools\ffmpeg\ffmpeg-n8.1.4-win64-lgpl-shared-8.1\bin\ffprobe.exe"
$mediaDir = Join-Path $spikeDir "test-media"
New-Item -ItemType Directory -Force -Path $mediaDir | Out-Null

if (-not (Test-Path $ffmpeg)) { throw "ffmpeg not found at $ffmpeg" }

$dur = 15

# 1. 4K60 synthetic H.264 MPEG-TS (~22 Mbps)
$out4k = Join-Path $mediaDir "test_4k60.ts"
if (-not (Test-Path $out4k)) {
    Write-Host "Generating 4K/60 synthetic stream ($out4k)..."
    & $ffmpeg -y -hide_banner -loglevel error `
        -f lavfi -i "testsrc2=size=3840x2160:rate=60:duration=$dur" `
        -f lavfi -i "sine=frequency=440:sample_rate=48000:duration=$dur" `
        -c:v h264_amf -quality speed -rc cbr -b:v 22M -g 60 -pix_fmt yuv420p `
        -c:a aac -b:a 128k -f mpegts $out4k
    if ($LASTEXITCODE -ne 0) { throw "ffmpeg 4K60 generation failed" }
}

# 2. 4x 1080p60 distinct full-motion synthetic streams (~8 Mbps each)
$sources = @(
    @{ name = "test_1080p60_ch1.ts"; src = "testsrc2=size=1920x1080:rate=60:duration=$dur"; vf = "null"; freq = 440 },
    @{ name = "test_1080p60_ch2.ts"; src = "testsrc2=size=1920x1080:rate=60:duration=$dur"; vf = "hue=h=90"; freq = 523 },
    @{ name = "test_1080p60_ch3.ts"; src = "testsrc2=size=1920x1080:rate=60:duration=$dur"; vf = "hue=h=180"; freq = 659 },
    @{ name = "test_1080p60_ch4.ts"; src = "testsrc2=size=1920x1080:rate=60:duration=$dur"; vf = "hue=h=270,hflip"; freq = 784 }
)

foreach ($item in $sources) {
    $outFile = Join-Path $mediaDir $item.name
    if (-not (Test-Path $outFile)) {
        Write-Host "Generating 1080p/60 stream ($($item.name))..."
        & $ffmpeg -y -hide_banner -loglevel error `
            -f lavfi -i $item.src `
            -f lavfi -i "sine=frequency=$($item.freq):sample_rate=48000:duration=$dur" `
            -vf $item.vf `
            -t $dur `
            -c:v h264_amf -quality speed -rc cbr -b:v 8M -g 60 -pix_fmt yuv420p `
            -c:a aac -b:a 128k -f mpegts $outFile
        if ($LASTEXITCODE -ne 0) { throw "ffmpeg $($item.name) generation failed" }
    }
}

Write-Host "`nGenerated Media Summary:"
Get-ChildItem $mediaDir -Filter "*.ts" | Sort-Object Name | ForEach-Object {
    $info = & $ffprobe -v error -select_streams v:0 -show_entries stream=codec_name,width,height,r_frame_rate -of csv=p=0 $_.FullName
    Write-Host ("  {0} : {1:N2} MB | {2}" -f $_.Name, ($_.Length / 1MB), $info)
}
