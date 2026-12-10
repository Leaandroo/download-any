# Downloads standalone yt-dlp.exe and static ffmpeg.exe into vendor\bin\windows-x86_64\
# so that Cargo's build.rs can compress and embed them directly into the Rust executable.

$ErrorActionPreference = "Stop"

# Ensure TLS 1.2 is enabled on Windows PowerShell 5.1
try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
} catch {
    # Ignore on newer PowerShell / .NET runtimes where TLS 1.2+ is already managed by the OS
}

$RootDir = Split-Path -Parent $PSScriptRoot
$Target = "windows-x86_64"
$OutDir = Join-Path $RootDir "vendor\bin\$Target"
$TmpDir = Join-Path $RootDir "vendor\tmp\$Target"

$YtDlpUrl = "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe"
$FfmpegUrl = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

Write-Host "==> Target: $Target"

$PreviousProgress = $ProgressPreference
$ProgressPreference = "SilentlyContinue"

try {
    $YtDlpOut = Join-Path $OutDir "yt-dlp.exe"
    if (-not (Test-Path $YtDlpOut)) {
        Write-Host "==> Downloading standalone yt-dlp.exe from $YtDlpUrl..."
        Invoke-WebRequest -Uri $YtDlpUrl -OutFile $YtDlpOut
    } else {
        Write-Host "==> yt-dlp.exe already present at $YtDlpOut"
    }

    $FfmpegOut = Join-Path $OutDir "ffmpeg.exe"
    $FfprobeOut = Join-Path $OutDir "ffprobe.exe"
    if (-not (Test-Path $FfmpegOut)) {
        if (Test-Path $TmpDir) {
            Remove-Item -Recurse -Force $TmpDir
        }
        New-Item -ItemType Directory -Force -Path $TmpDir | Out-Null

        $Archive = Join-Path $TmpDir "ffmpeg.zip"
        Write-Host "==> Downloading static ffmpeg from $FfmpegUrl..."
        Invoke-WebRequest -Uri $FfmpegUrl -OutFile $Archive

        Write-Host "==> Extracting ffmpeg.exe..."
        Expand-Archive -Path $Archive -DestinationPath $TmpDir -Force

        $FfmpegBin = Get-ChildItem -Path $TmpDir -Recurse -File -Filter "ffmpeg.exe" |
            Where-Object { $_.FullName -match '[\\/]bin[\\/]ffmpeg\.exe$' } |
            Select-Object -First 1

        if (-not $FfmpegBin) {
            throw "Failed to locate ffmpeg.exe in downloaded archive."
        }

        Copy-Item -Path $FfmpegBin.FullName -Destination $FfmpegOut -Force

        $FfprobeBin = Get-ChildItem -Path $TmpDir -Recurse -File -Filter "ffprobe.exe" |
            Where-Object { $_.FullName -match '[\\/]bin[\\/]ffprobe\.exe$' } |
            Select-Object -First 1
        if ($FfprobeBin) {
            Copy-Item -Path $FfprobeBin.FullName -Destination $FfprobeOut -Force
        }

        Remove-Item -Recurse -Force $TmpDir
    } else {
        Write-Host "==> ffmpeg.exe already present at $FfmpegOut"
    }
} finally {
    $ProgressPreference = $PreviousProgress
}

Write-Host "==> Bundled binaries ready:"
Get-ChildItem -Path $OutDir | Format-Table Name, Length, LastWriteTime -AutoSize
