# Run .\gradlew.bat testDebugUnitTest assembleRelease lintRelease before signing.
[CmdletBinding()]
param(
    [switch]$CreateKey,
    [string]$SigningDirectory = "$env:LOCALAPPDATA\XP2NMEA\Signing",
    [string]$BuildTools = "$env:LOCALAPPDATA\Android\Sdk\build-tools\36.0.0"
)

$ErrorActionPreference = 'Stop'
$source = Join-Path $PSScriptRoot 'app\build\outputs\apk\release'
$metadata = Get-Content -LiteralPath "$source\output-metadata.json" -Raw | ConvertFrom-Json
if ($metadata.applicationId -ne 'com.nmea' -or $metadata.variantName -ne 'release' -or
    $metadata.elements.Count -ne 1) { throw 'Expected one XP2NMEA release APK.' }
$apk = Join-Path $source $metadata.elements[0].outputFile
$version = $metadata.elements[0].versionName
$destination = Join-Path $PSScriptRoot "dist\android-$version"
$filename = "XP2NMEA-$version.apk"
$store = Join-Path $SigningDirectory 'XP2NMEA.p12'
$secret = Join-Path $SigningDirectory 'password.dpapi'
$signer = Join-Path $BuildTools 'apksigner.bat'
& "$BuildTools\zipalign.exe" -c 4 $apk
if ($LASTEXITCODE -ne 0) { throw 'APK alignment check failed.' }

try {
    if ($CreateKey) {
        if ((Test-Path -LiteralPath $store) -or (Test-Path -LiteralPath $secret)) {
            throw 'Signing files already exist. Reuse the key by omitting -CreateKey.'
        }
        New-Item -ItemType Directory -Force -Path $SigningDirectory | Out-Null
        $bytes = New-Object byte[] 32
        $random = [Security.Cryptography.RandomNumberGenerator]::Create()
        try { $random.GetBytes($bytes) } finally { $random.Dispose() }
        $env:XP2NMEA_STORE_PASS = [Convert]::ToBase64String($bytes)
        [Array]::Clear($bytes, 0, $bytes.Length)
        ConvertTo-SecureString $env:XP2NMEA_STORE_PASS -AsPlainText -Force |
            ConvertFrom-SecureString | Set-Content -LiteralPath $secret -Encoding ASCII
        & keytool -genkeypair -storetype PKCS12 -keystore $store -alias xp2nmea -keyalg RSA -keysize 3072 -validity 12000 -dname 'CN=XP2NMEA' -storepass:env XP2NMEA_STORE_PASS
        if ($LASTEXITCODE -ne 0) { throw 'Signing key creation failed.' }
    } else {
        $password = Get-Content -LiteralPath $secret | ConvertTo-SecureString
        $env:XP2NMEA_STORE_PASS = [Net.NetworkCredential]::new('', $password).Password
    }

    $candidate = Join-Path $source 'verified-release.apk'
    & $signer sign --ks $store --ks-key-alias xp2nmea --ks-pass env:XP2NMEA_STORE_PASS --v4-signing-enabled false --out $candidate $apk
    if ($LASTEXITCODE -ne 0) { throw 'APK signing failed.' }
} finally {
    $env:XP2NMEA_STORE_PASS = $null
}

& $signer verify --verbose --print-certs $candidate
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
New-Item -ItemType Directory -Force -Path $destination | Out-Null
Copy-Item -LiteralPath $candidate -Destination "$destination\$filename"
$hash = (Get-FileHash -LiteralPath "$destination\$filename" -Algorithm SHA256).Hash.ToLowerInvariant()
"$hash  $filename" | Set-Content -LiteralPath "$destination\$filename.sha256" -Encoding ASCII
Copy-Item -LiteralPath "$PSScriptRoot\SETUP.ru.md" -Destination $destination
Write-Output "Verified $destination\$filename"
