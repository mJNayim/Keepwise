param(
    [Parameter(Mandatory = $false)]
    [string]$ReleaseDir = "app\build\outputs\apk\release",

    [Parameter(Mandatory = $false)]
    [string]$OutDir = "release_dist",

    [Parameter(Mandatory = $false)]
    [string]$ExpectedPackage = "com.keepwise.app",

    [Parameter(Mandatory = $false)]
    [string]$ExpectedVersionName = "1.5.7",

    [Parameter(Mandatory = $false)]
    [int]$ExpectedVersionCode = 24,

    [Parameter(Mandatory = $false)]
    [string]$ExpectedAppSigningCertSha256 = "",

    [Parameter(Mandatory = $false)]
    [string]$ForbiddenUploadCertSha256 = "",

    [Parameter(Mandatory = $false)]
    [string]$SigningMetaDir = "$env:USERPROFILE\.keepwise-signing"
)

$ErrorActionPreference = "Stop"

# Known legacy debug keystore fingerprint - NEVER allowed for production releases.
$ForbiddenDebugCertSha256 = "91bb21abc4d27504082bffe7c5ec5ca5b92c4714f8562c00efdb83dc3bad5501"

function Normalize-Sha256([string]$value) {
    if ([string]::IsNullOrWhiteSpace($value)) { return "" }
    return ($value -replace '[:\s]', '').ToLowerInvariant()
}

if ([string]::IsNullOrWhiteSpace($ExpectedAppSigningCertSha256)) {
    $expectedFile = Join-Path $SigningMetaDir "app_signing_cert_sha256.txt"
    if (Test-Path $expectedFile) {
        $ExpectedAppSigningCertSha256 = (Get-Content -Raw $expectedFile).Trim()
    }
}
if ([string]::IsNullOrWhiteSpace($ForbiddenUploadCertSha256)) {
    $uploadFile = Join-Path $SigningMetaDir "upload_cert_sha256.txt"
    if (Test-Path $uploadFile) {
        $ForbiddenUploadCertSha256 = (Get-Content -Raw $uploadFile).Trim()
    } elseif (-not [string]::IsNullOrWhiteSpace($env:UPLOAD_CERT_SHA256)) {
        $ForbiddenUploadCertSha256 = $env:UPLOAD_CERT_SHA256
    }
}

$ExpectedAppSigningCertSha256 = Normalize-Sha256 $ExpectedAppSigningCertSha256
$ForbiddenUploadCertSha256 = Normalize-Sha256 $ForbiddenUploadCertSha256

$bt = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools" -Directory |
    Sort-Object Name -Descending |
    Select-Object -First 1
if (-not $bt) { throw "Android SDK build-tools not found under $env:LOCALAPPDATA\Android\Sdk\build-tools" }
$aapt2 = Join-Path $bt.FullName "aapt2.exe"
$apksigner = Join-Path $bt.FullName "apksigner.bat"

$variants = @(
    @{ Source = "app-arm64-v8a-release.apk";   Asset = "Keepwise-$ExpectedVersionName-arm64-v8a.apk";   Abi = "'arm64-v8a'" },
    @{ Source = "app-armeabi-v7a-release.apk"; Asset = "Keepwise-$ExpectedVersionName-armeabi-v7a.apk"; Abi = "'armeabi-v7a'" },
    @{ Source = "app-universal-release.apk";   Asset = "Keepwise-$ExpectedVersionName-universal.apk";   Abi = "'arm64-v8a'" }
)

if (Test-Path $OutDir) { Remove-Item -Recurse -Force $OutDir }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

$sharedSignerSha256 = $null
$checksumLines = New-Object System.Collections.Generic.List[string]

foreach ($v in $variants) {
    $srcPath = Join-Path $ReleaseDir $v.Source
    if (-not (Test-Path $srcPath)) {
        throw "BLOCKED: Expected signed release APK missing: $srcPath (unsigned or debug APKs cannot be released)."
    }

    $sigOutput = (& $apksigner verify --print-certs $srcPath 2>&1) -join "`n"
    if ($LASTEXITCODE -ne 0) {
        throw "BLOCKED: APK failed signature verification: $srcPath`n$sigOutput"
    }
    if ($sigOutput -match "CN=Android Debug") {
        throw "BLOCKED: APK is signed with a debug certificate (CN=Android Debug): $srcPath"
    }
    $sha256Match = [regex]::Match($sigOutput, "SHA-256 digest:\s*([0-9a-fA-F]{64})")
    if (-not $sha256Match.Success) {
        throw "BLOCKED: Could not extract signer SHA-256 from $srcPath"
    }
    $certSha256 = $sha256Match.Groups[1].Value.ToLowerInvariant()
    if ($certSha256 -eq $ForbiddenDebugCertSha256) {
        throw "BLOCKED: APK uses the legacy debug certificate fingerprint ($ForbiddenDebugCertSha256)."
    }
    if ($ForbiddenUploadCertSha256 -ne "" -and $certSha256 -eq $ForbiddenUploadCertSha256) {
        throw "BLOCKED: GitHub APK is signed with the Google Play UPLOAD key ($ForbiddenUploadCertSha256)! Must use the APP-SIGNING key."
    }
    if ($ExpectedAppSigningCertSha256 -ne "" -and $certSha256 -ne $ExpectedAppSigningCertSha256) {
        throw "BLOCKED: APK signer ($certSha256) does not match expected APP-SIGNING certificate ($ExpectedAppSigningCertSha256)."
    }
    if ($null -eq $sharedSignerSha256) {
        $sharedSignerSha256 = $certSha256
    } elseif ($certSha256 -ne $sharedSignerSha256) {
        throw "BLOCKED: Signer mismatch across variants! $srcPath has $certSha256, expected $sharedSignerSha256"
    }

    $badging = (& $aapt2 dump badging $srcPath) -join "`n"
    if ($badging -notmatch "package:\s+name='$([regex]::Escape($ExpectedPackage))'\s+versionCode='$ExpectedVersionCode'\s+versionName='$([regex]::Escape($ExpectedVersionName))'") {
        throw "BLOCKED: Badging metadata mismatch on $srcPath"
    }
    if ($badging -notmatch "minSdkVersion:'29'" -or $badging -notmatch "targetSdkVersion:'36'") {
        throw "BLOCKED: SDK version mismatch on $srcPath"
    }
    if ($badging -notmatch "native-code:.*$([regex]::Escape($v.Abi))") {
        throw "BLOCKED: Expected ABI $($v.Abi) missing from $srcPath"
    }

    $destPath = Join-Path $OutDir $v.Asset
    Copy-Item -Path $srcPath -Destination $destPath -Force
    $apkHash = (Get-FileHash $destPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $apkSize = (Get-Item $destPath).Length
    $checksumLines.Add("$apkHash  $($v.Asset)")
    Write-Host "VERIFIED: $($v.Asset) | $apkSize B | SHA-256=$apkHash"
}

$sumsPath = Join-Path $OutDir "SHA256SUMS.txt"
[System.IO.File]::WriteAllLines($sumsPath, $checksumLines.ToArray(), [System.Text.UTF8Encoding]::new($false))
Write-Host "APP_SIGNING_CERT_SHA256=$sharedSignerSha256"
Write-Host "Wrote $sumsPath"
