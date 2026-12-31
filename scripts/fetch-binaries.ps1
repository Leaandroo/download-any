# Downloads standalone yt-dlp.exe, QuickJS (qjs.exe), and shared ffmpeg.exe + ffprobe.exe + DLLs
# into vendor\bin\windows-x86_64\ so Cargo's build.rs can compress and embed them.
#
# All downloads enforce HTTPS and fail-closed SHA-256 verification before files are moved
# or extracted into vendor\bin\.
#
# Optional environment variable overrides:
#   GITHUB_TOKEN / GH_TOKEN  Bearer token for GitHub Releases API requests
#   YTDLP_TAG, YTDLP_SHA256  Pin yt-dlp release tag and/or expected 64-hex SHA-256
#   QJS_TAG, QJS_SHA256      Pin quickjs-ng release tag and/or expected 64-hex SHA-256
#   FFMPEG_TAG, FFMPEG_SHA256 Pin BtbN/FFmpeg-Builds tag and/or expected 64-hex archive SHA-256

$ErrorActionPreference = "Stop"

try {
    $tlsProtocols = [Net.SecurityProtocolType]::Tls12
    if ([Enum]::GetNames([Net.SecurityProtocolType]) -contains "Tls13") {
        $tlsProtocols = $tlsProtocols -bor [Net.SecurityProtocolType]::Tls13
    }
    [Net.ServicePointManager]::SecurityProtocol = $tlsProtocols
} catch {
    # Managed by OS on newer PowerShell/.NET runtimes
}

$RootDir = Split-Path -Parent $PSScriptRoot
$Target = "windows-x86_64"
$OutDir = Join-Path $RootDir "vendor\bin\$Target"
$BundleDir = Join-Path $OutDir "ffmpeg-bundle"
$BundleBinDir = Join-Path $BundleDir "bin"
$TmpDir = Join-Path $RootDir "vendor\tmp\$Target"

$GitHubToken = if (-not [string]::IsNullOrWhiteSpace($env:GITHUB_TOKEN)) {
    $env:GITHUB_TOKEN.Trim()
} elseif (-not [string]::IsNullOrWhiteSpace($env:GH_TOKEN)) {
    $env:GH_TOKEN.Trim()
} else {
    $null
}

$DownloadHeaders = @{
    "User-Agent" = "download-any-build"
}

function Get-GitHubApiHeaders {
    $headers = @{
        "User-Agent" = "download-any-build"
        "Accept"     = "application/vnd.github+json"
    }
    if ($GitHubToken) {
        $headers["Authorization"] = "Bearer $GitHubToken"
    }
    return $headers
}

function Assert-HttpsUrl {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Url
    )

    if ([string]::IsNullOrWhiteSpace($Url) -or $Url -ne $Url.Trim()) {
        throw "Invalid or empty URL: '$Url'"
    }

    $uri = $null
    if (-not [System.Uri]::TryCreate($Url, [System.UriKind]::Absolute, [ref]$uri)) {
        throw "Malformed URL: '$Url'"
    }

    if ($uri.Scheme -ne "https" -or [string]::IsNullOrWhiteSpace($uri.Host)) {
        throw "Refused non-HTTPS URL: '$Url'"
    }

    if (-not [string]::IsNullOrEmpty($uri.UserInfo)) {
        throw "Refused URL with embedded credentials: '$Url'"
    }
}

function Assert-ValidSha256 {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Value,
        [Parameter(Mandatory = $true)]
        [string]$Label
    )

    $trimmed = $Value.Trim()
    if ($trimmed -notmatch '^[0-9a-fA-F]{64}$') {
        throw "Invalid SHA-256 value for ${Label}: expected 64 hex characters, got '$trimmed'."
    }
    return $trimmed.ToLowerInvariant()
}

function Assert-ValidReleaseTag {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Tag,
        [Parameter(Mandatory = $true)]
        [string]$EnvName
    )

    $trimmed = $Tag.Trim()
    if ($trimmed -notmatch '^[A-Za-z0-9._+-]+$') {
        throw "Invalid release tag in ${EnvName}: '$trimmed'."
    }
    return $trimmed
}

function Get-FileSha256Hex {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Path
    )

    return (Get-FileHash -Path $Path -Algorithm SHA256).Hash.ToLowerInvariant()
}

function Assert-FinalResponseHttps {
    param(
        [Parameter(Mandatory = $true)]
        $Response
    )

    $finalUri = $null
    if ($Response.BaseResponse) {
        if ($Response.BaseResponse.PSObject.Properties['ResponseUri'] -and $Response.BaseResponse.ResponseUri) {
            $finalUri = $Response.BaseResponse.ResponseUri
        } elseif (
            $Response.BaseResponse.PSObject.Properties['RequestMessage'] -and
            $Response.BaseResponse.RequestMessage -and
            $Response.BaseResponse.RequestMessage.RequestUri
        ) {
            $finalUri = $Response.BaseResponse.RequestMessage.RequestUri
        }
    }

    if ($finalUri -and $finalUri.Scheme -ne "https") {
        throw "Refused redirect to non-HTTPS URL: '$($finalUri.AbsoluteUri)'"
    }
}

function Invoke-HttpsGetText {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Url,
        [Parameter(Mandatory = $true)]
        [hashtable]$Headers
    )

    Assert-HttpsUrl -Url $Url
    $resp = Invoke-WebRequest -Uri $Url -Headers $Headers -UseBasicParsing
    Assert-FinalResponseHttps -Response $resp

    if ($resp.Content -is [byte[]]) {
        return [System.Text.Encoding]::UTF8.GetString($resp.Content)
    }
    return [string]$resp.Content
}

function Get-NormalizedAssetDigest {
    param(
        [Parameter(Mandatory = $true)]
        $Asset
    )

    if (-not $Asset.PSObject.Properties['digest']) {
        return $null
    }
    $raw = [string]$Asset.digest
    if ([string]::IsNullOrWhiteSpace($raw)) {
        return $null
    }
    if ($raw.Trim() -match '^(?i)sha256:([0-9a-fA-F]{64})$') {
        return $Matches[1].ToLowerInvariant()
    }
    return $null
}

function Get-Sha256FromSums {
    param(
        [AllowNull()]
        [string]$SumsText,
        [Parameter(Mandatory = $true)]
        [string]$AssetName
    )

    if ([string]::IsNullOrWhiteSpace($SumsText)) {
        return $null
    }

    $found = $null
    foreach ($rawLine in ($SumsText -split "`r?`n")) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrEmpty($line) -or $line.StartsWith("#")) {
            continue
        }

        if ($line -match '^([0-9a-fA-F]{64})\s+(.+)$') {
            $hash = $Matches[1].ToLowerInvariant()
            $rest = $Matches[2].Trim().TrimStart('*')
            if ($rest.StartsWith("./")) {
                $rest = $rest.Substring(2)
            }
            $leaf = [System.IO.Path]::GetFileName($rest)
            if ($rest -eq $AssetName -or $leaf -eq $AssetName) {
                if ($found -and $found -ne $hash) {
                    throw "Conflicting SHA-256 entries for '$AssetName' in checksums file."
                }
                $found = $hash
            }
        }
    }

    return $found
}

function Get-Sha256FromReleaseBody {
    param(
        [AllowNull()]
        [string]$Body,
        [Parameter(Mandatory = $true)]
        [string]$AssetName
    )

    if ([string]::IsNullOrWhiteSpace($Body)) {
        return $null
    }

    $found = $null
    foreach ($rawLine in ($Body -split "`r?`n")) {
        $line = $rawLine.Trim()
        if ([string]::IsNullOrEmpty($line)) {
            continue
        }

        $assetTokens = ($line -replace '[`|,;()\[\]:]', ' ') -split '\s+'
        $mentionsAsset = $false
        foreach ($tok in $assetTokens) {
            if ([string]::IsNullOrEmpty($tok)) { continue }
            $candidate = $tok.TrimStart('*')
            if ($candidate.StartsWith("./")) {
                $candidate = $candidate.Substring(2)
            }
            $leaf = [System.IO.Path]::GetFileName($candidate)
            if ($candidate -eq $AssetName -or $leaf -eq $AssetName) {
                $mentionsAsset = $true
                break
            }
        }

        if (-not $mentionsAsset) {
            continue
        }

        $lineHash = $null
        $hashTokens = ($line -replace '[`|,;()\[\]]', ' ') -split '\s+'
        foreach ($rawTok in $hashTokens) {
            if ([string]::IsNullOrEmpty($rawTok)) { continue }
            $tok = $rawTok.TrimEnd(':')
            $hashCandidate = $null
            if ($tok -match '(?i)(?:^|:)sha256:([0-9a-fA-F]{64})$') {
                $hashCandidate = $Matches[1].ToLowerInvariant()
            } elseif ($tok -match '^([0-9a-fA-F]{64})$') {
                $hashCandidate = $Matches[1].ToLowerInvariant()
            }

            if ($hashCandidate) {
                if ($lineHash -and $lineHash -ne $hashCandidate) {
                    throw "Ambiguous SHA-256 hashes for '$AssetName' in release body."
                }
                $lineHash = $hashCandidate
            }
        }

        if ($lineHash) {
            if ($found -and $found -ne $lineHash) {
                throw "Conflicting SHA-256 hashes for '$AssetName' in release body."
            }
            $found = $lineHash
        }
    }

    return $found
}

function Resolve-VerifiedReleaseAsset {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Repo,
        [Parameter(Mandatory = $true)]
        [string]$AssetName,
        [Parameter(Mandatory = $true)]
        [string]$DefaultReleaseEndpoint,
        [AllowNull()]
        [string]$TagOverride,
        [Parameter(Mandatory = $true)]
        [string]$TagEnvName,
        [AllowNull()]
        [string]$Sha256Override,
        [Parameter(Mandatory = $true)]
        [string]$Sha256EnvName,
        [AllowNull()]
        [string]$ChecksumsAssetName = $null,
        [bool]$AllowBodyHash = $false
    )

    $apiUrl = if (-not [string]::IsNullOrWhiteSpace($TagOverride)) {
        $validTag = Assert-ValidReleaseTag -Tag $TagOverride -EnvName $TagEnvName
        "https://api.github.com/repos/$Repo/releases/tags/$validTag"
    } else {
        "https://api.github.com/repos/$Repo/$DefaultReleaseEndpoint"
    }

    Write-Host "==> Resolving $Repo ($AssetName) from $apiUrl..."
    $releaseJson = Invoke-HttpsGetText -Url $apiUrl -Headers (Get-GitHubApiHeaders)
    $release = $releaseJson | ConvertFrom-Json
    $releaseTag = if ($release.tag_name) { [string]$release.tag_name } else { "unknown" }

    $assets = @($release.assets)
    $asset = $assets | Where-Object { $_.name -eq $AssetName } | Select-Object -First 1
    if (-not $asset) {
        throw "Asset '$AssetName' not found in $Repo release '$releaseTag'."
    }

    $downloadUrl = [string]$asset.browser_download_url
    Assert-HttpsUrl -Url $downloadUrl

    if (-not [string]::IsNullOrWhiteSpace($Sha256Override)) {
        $pinnedSha = Assert-ValidSha256 -Value $Sha256Override -Label $Sha256EnvName
        return @{
            Url            = $downloadUrl
            ExpectedSha256 = $pinnedSha
            Tag            = $releaseTag
            Source         = $Sha256EnvName
        }
    }

    $assetDigest = Get-NormalizedAssetDigest -Asset $asset
    $secondaryHash = $null
    $secondarySource = $null

    if (-not [string]::IsNullOrWhiteSpace($ChecksumsAssetName)) {
        $sumsAsset = $assets | Where-Object { $_.name -eq $ChecksumsAssetName } | Select-Object -First 1
        if ($sumsAsset) {
            $sumsUrl = [string]$sumsAsset.browser_download_url
            Assert-HttpsUrl -Url $sumsUrl
            Write-Host "==> Fetching $ChecksumsAssetName for $Repo ($releaseTag)..."
            $sumsText = Invoke-HttpsGetText -Url $sumsUrl -Headers $DownloadHeaders
            $secondaryHash = Get-Sha256FromSums -SumsText $sumsText -AssetName $AssetName
            $secondarySource = $ChecksumsAssetName
        }
    } elseif ($AllowBodyHash) {
        $bodyText = if ($release.PSObject.Properties['body']) { [string]$release.body } else { "" }
        $secondaryHash = Get-Sha256FromReleaseBody -Body $bodyText -AssetName $AssetName
        $secondarySource = "release body"
    }

    if ($assetDigest -and $secondaryHash -and $assetDigest -ne $secondaryHash) {
        throw "SHA-256 mismatch for '$AssetName' in $Repo ($releaseTag): GitHub asset digest ($assetDigest) != $secondarySource ($secondaryHash). Aborting."
    }

    $expectedSha = $null
    $source = $null
    if ($secondaryHash -and $assetDigest) {
        $expectedSha = $secondaryHash
        $source = "$secondarySource + GitHub asset digest"
    } elseif ($secondaryHash) {
        $expectedSha = $secondaryHash
        $source = $secondarySource
    } elseif ($assetDigest) {
        $expectedSha = $assetDigest
        $source = "GitHub asset digest"
    } else {
        throw "No trusted SHA-256 checksum found for '$AssetName' in $Repo ($releaseTag). Set $Sha256EnvName or verify upstream release metadata. Aborting (fail-closed)."
    }

    return @{
        Url            = $downloadUrl
        ExpectedSha256 = $expectedSha
        Tag            = $releaseTag
        Source         = $source
    }
}

function Invoke-VerifiedDownload {
    param(
        [Parameter(Mandatory = $true)]
        [string]$Url,
        [Parameter(Mandatory = $true)]
        [string]$TempFile,
        [Parameter(Mandatory = $true)]
        [string]$ExpectedSha256,
        [Parameter(Mandatory = $true)]
        [string]$Label
    )

    Assert-HttpsUrl -Url $Url
    Write-Host "==> Downloading $Label from $Url..."
    Invoke-WebRequest -Uri $Url -Headers $DownloadHeaders -OutFile $TempFile -UseBasicParsing

    $actualSha = Get-FileSha256Hex -Path $TempFile
    if ($actualSha -ne $ExpectedSha256) {
        Remove-Item -Force -ErrorAction SilentlyContinue $TempFile
        throw "SHA-256 verification FAILED for ${Label}: expected $ExpectedSha256, got $actualSha."
    }

    Write-Host "==> Verified SHA-256 for ${Label}: $actualSha"
}

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

Write-Host "==> Target: $Target"

$PreviousProgress = $ProgressPreference
$ProgressPreference = "SilentlyContinue"

try {
    if (Test-Path $TmpDir) {
        Remove-Item -Recurse -Force $TmpDir
    }
    New-Item -ItemType Directory -Force -Path $TmpDir | Out-Null

    $YtDlpOut = Join-Path $OutDir "yt-dlp.exe"
    if (-not (Test-Path $YtDlpOut)) {
        $ytDlpInfo = Resolve-VerifiedReleaseAsset `
            -Repo "yt-dlp/yt-dlp" `
            -AssetName "yt-dlp.exe" `
            -DefaultReleaseEndpoint "releases/latest" `
            -TagOverride $env:YTDLP_TAG `
            -TagEnvName "YTDLP_TAG" `
            -Sha256Override $env:YTDLP_SHA256 `
            -Sha256EnvName "YTDLP_SHA256" `
            -ChecksumsAssetName "SHA2-256SUMS"
        Write-Host "==> yt-dlp $($ytDlpInfo.Tag) expected SHA-256 ($($ytDlpInfo.Source)): $($ytDlpInfo.ExpectedSha256)"

        $ytDlpTmp = Join-Path $TmpDir "yt-dlp.exe.download"
        Invoke-VerifiedDownload `
            -Url $ytDlpInfo.Url `
            -TempFile $ytDlpTmp `
            -ExpectedSha256 $ytDlpInfo.ExpectedSha256 `
            -Label "yt-dlp.exe"
        Move-Item -Path $ytDlpTmp -Destination $YtDlpOut -Force
    } else {
        if (-not [string]::IsNullOrWhiteSpace($env:YTDLP_SHA256)) {
            $expected = Assert-ValidSha256 -Value $env:YTDLP_SHA256 -Label "YTDLP_SHA256"
            $actual = Get-FileSha256Hex -Path $YtDlpOut
            if ($actual -ne $expected) {
                throw "Existing yt-dlp.exe SHA-256 mismatch: expected $expected, got $actual."
            }
        }
        Write-Host "==> yt-dlp.exe already present at $YtDlpOut"
    }

    $QjsOut = Join-Path $OutDir "qjs.exe"
    if (-not (Test-Path $QjsOut)) {
        $qjsInfo = Resolve-VerifiedReleaseAsset `
            -Repo "quickjs-ng/quickjs" `
            -AssetName "qjs-windows-x86_64.exe" `
            -DefaultReleaseEndpoint "releases/latest" `
            -TagOverride $env:QJS_TAG `
            -TagEnvName "QJS_TAG" `
            -Sha256Override $env:QJS_SHA256 `
            -Sha256EnvName "QJS_SHA256" `
            -AllowBodyHash $true
        Write-Host "==> quickjs-ng $($qjsInfo.Tag) expected SHA-256 ($($qjsInfo.Source)): $($qjsInfo.ExpectedSha256)"

        $qjsTmp = Join-Path $TmpDir "qjs.exe.download"
        Invoke-VerifiedDownload `
            -Url $qjsInfo.Url `
            -TempFile $qjsTmp `
            -ExpectedSha256 $qjsInfo.ExpectedSha256 `
            -Label "qjs.exe"
        Move-Item -Path $qjsTmp -Destination $QjsOut -Force
    } else {
        if (-not [string]::IsNullOrWhiteSpace($env:QJS_SHA256)) {
            $expected = Assert-ValidSha256 -Value $env:QJS_SHA256 -Label "QJS_SHA256"
            $actual = Get-FileSha256Hex -Path $QjsOut
            if ($actual -ne $expected) {
                throw "Existing qjs.exe SHA-256 mismatch: expected $expected, got $actual."
            }
        }
        Write-Host "==> qjs.exe already present at $QjsOut"
    }

    $FfmpegOut = Join-Path $BundleBinDir "ffmpeg.exe"
    $FfprobeOut = Join-Path $BundleBinDir "ffprobe.exe"
    if (-not (Test-Path $FfmpegOut) -or -not (Test-Path $FfprobeOut)) {
        $ffmpegAssetName = "ffmpeg-master-latest-win64-gpl-shared.zip"
        $ffmpegInfo = Resolve-VerifiedReleaseAsset `
            -Repo "BtbN/FFmpeg-Builds" `
            -AssetName $ffmpegAssetName `
            -DefaultReleaseEndpoint "releases/tags/latest" `
            -TagOverride $env:FFMPEG_TAG `
            -TagEnvName "FFMPEG_TAG" `
            -Sha256Override $env:FFMPEG_SHA256 `
            -Sha256EnvName "FFMPEG_SHA256" `
            -ChecksumsAssetName "checksums.sha256"
        Write-Host "==> FFmpeg-Builds $($ffmpegInfo.Tag) expected SHA-256 ($($ffmpegInfo.Source)): $($ffmpegInfo.ExpectedSha256)"

        $archiveTmp = Join-Path $TmpDir "ffmpeg.zip"
        Invoke-VerifiedDownload `
            -Url $ffmpegInfo.Url `
            -TempFile $archiveTmp `
            -ExpectedSha256 $ffmpegInfo.ExpectedSha256 `
            -Label $ffmpegAssetName

        $extractDir = Join-Path $TmpDir "ffmpeg-extract"
        $stagedBundleDir = Join-Path $TmpDir "ffmpeg-bundle"
        $stagedBinDir = Join-Path $stagedBundleDir "bin"
        New-Item -ItemType Directory -Force -Path $extractDir | Out-Null
        New-Item -ItemType Directory -Force -Path $stagedBinDir | Out-Null

        Write-Host "==> Extracting ffmpeg.exe, ffprobe.exe and DLLs..."
        Expand-Archive -Path $archiveTmp -DestinationPath $extractDir -Force

        $ffmpegBin = Get-ChildItem -Path $extractDir -Recurse -File -Filter "ffmpeg.exe" |
            Where-Object { $_.FullName -match '[\\/]bin[\\/]ffmpeg\.exe$' } |
            Select-Object -First 1
        if (-not $ffmpegBin) {
            throw "Failed to locate ffmpeg.exe in downloaded archive."
        }

        $srcBinDir = $ffmpegBin.DirectoryName
        $ffprobeSrc = Join-Path $srcBinDir "ffprobe.exe"
        if (-not (Test-Path $ffprobeSrc)) {
            throw "Failed to locate ffprobe.exe in downloaded archive."
        }

        Copy-Item -Path (Join-Path $srcBinDir "ffmpeg.exe") -Destination (Join-Path $stagedBinDir "ffmpeg.exe") -Force
        Copy-Item -Path $ffprobeSrc -Destination (Join-Path $stagedBinDir "ffprobe.exe") -Force
        Get-ChildItem -Path $srcBinDir -File -Filter "*.dll" | ForEach-Object {
            Copy-Item -Path $_.FullName -Destination (Join-Path $stagedBinDir $_.Name) -Force
        }

        if (Test-Path $BundleDir) {
            Remove-Item -Recurse -Force $BundleDir
        }
        Move-Item -Path $stagedBundleDir -Destination $BundleDir -Force
    } else {
        Write-Host "==> ffmpeg-bundle already present at $BundleDir"
    }
} finally {
    if (Test-Path $TmpDir) {
        Remove-Item -Recurse -Force -ErrorAction SilentlyContinue $TmpDir
    }
    $ProgressPreference = $PreviousProgress
}

Write-Host "==> Bundled binaries ready:"
Get-ChildItem -Path $OutDir | Format-Table Name, Length, LastWriteTime -AutoSize
Get-ChildItem -Path $BundleBinDir | Format-Table Name, Length, LastWriteTime -AutoSize
