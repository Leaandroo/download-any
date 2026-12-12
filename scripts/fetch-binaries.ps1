# Downloads standalone yt-dlp.exe, QuickJS (qjs.exe), and shared ffmpeg.exe + ffprobe.exe + DLLs
# into vendor\bin\windows-x86_64\ so Cargo's build.rs can compress and embed them.

$ErrorActionPreference = "Stop"

try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
} catch {
    # Managed by OS on newer PowerShell/.NET runtimes
}

$RootDir = Split-Path -Parent $PSScriptRoot
$Target = "windows-x86_64"
$OutDir = Join-Path $RootDir "vendor\bin\$Target"
$BundleDir = Join-Path $OutDir "ffmpeg-bundle"
$BundleBinDir = Join-Path $BundleDir "bin"
$TmpDir = Join-Path $RootDir "vendor\tmp\$Target"

$YtDlpUrl = "https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp.exe"
$QjsUrl = "https://github.com/quickjs-ng/quickjs/releases/latest/download/qjs-windows-x86_64.exe"
$FfmpegUrl = "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl-shared.zip"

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

    $QjsOut = Join-Path $OutDir "qjs.exe"
    if (-not (Test-Path $QjsOut)) {
        Write-Host "==> Downloading QuickJS (qjs.exe) from $QjsUrl..."
        Invoke-WebRequest -Uri $QjsUrl -OutFile $QjsOut
    } else {
        Write-Host "==> qjs.exe already present at $QjsOut"
    }

    $FfmpegOut = Join-Path $BundleBinDir "ffmpeg.exe"
    $FfprobeOut = Join-Path $BundleBinDir "ffprobe.exe"
    if (-not (Test-Path $FfmpegOut) -or -not (Test-Path $FfprobeOut)) {
        if (Test-Path $TmpDir) {
            Remove-Item -Recurse -Force $TmpDir
        }
        if (Test-Path $BundleDir) {
            Remove-Item -Recurse -Force $BundleDir
        }
        New-Item -ItemType Directory -Force -Path $TmpDir | Out-Null
        New-Item -ItemType Directory -Force -Path $BundleBinDir | Out-Null

        $Archive = Join-Path $TmpDir "ffmpeg.zip"
        Write-Host "==> Downloading shared ffmpeg+ffprobe from $FfmpegUrl..."
        Invoke-WebRequest -Uri $FfmpegUrl -OutFile $Archive

        Write-Host "==> Extracting ffmpeg.exe, ffprobe.exe and DLLs..."
        Expand-Archive -Path $Archive -DestinationPath $TmpDir -Force

        $FfmpegBin = Get-ChildItem -Path $TmpDir -Recurse -File -Filter "ffmpeg.exe" |
            Where-Object { $_.FullName -match '[\\/]bin[\\/]ffmpeg\.exe$' } |
            Select-Object -First 1
        if (-not $FfmpegBin) {
            throw "Failed to locate ffmpeg.exe in downloaded archive."
        }

        $SrcBinDir = $FfmpegBin.DirectoryName
        Copy-Item -Path (Join-Path $SrcBinDir "ffmpeg.exe") -Destination $FfmpegOut -Force
        Copy-Item -Path (Join-Path $SrcBinDir "ffprobe.exe") -Destination $FfprobeOut -Force
        Get-ChildItem -Path $SrcBinDir -File -Filter "*.dll" | ForEach-Object {
            Copy-Item -Path $_.FullName -Destination (Join-Path $BundleBinDir $_.Name) -Force
        }

        Remove-Item -Recurse -Force $TmpDir
    } else {
        Write-Host "==> ffmpeg-bundle already present at $BundleDir"
    }
} finally {
    $ProgressPreference = $PreviousProgress
}

Write-Host "==> Bundled binaries ready:"
Get-ChildItem -Path $OutDir | Format-Table Name, Length, LastWriteTime -AutoSize
Get-ChildItem -Path $BundleBinDir | Format-Table Name, Length, LastWriteTime -AutoSize
