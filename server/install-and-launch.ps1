# Installs the Phase 0.5 APK on one device, mints a token for it, and launches
# the app with the URL + token already filled in (so no JWT typing on a phone).
#
# Usage (run once per device, with a different -Identity each time):
#   .\install-and-launch.ps1 -Serial <adb-serial> -Identity alice
#   .\install-and-launch.ps1 -Serial <adb-serial> -Identity bob
#
# Get serials with:  adb devices -l

param(
    [Parameter(Mandatory = $true)][string]$Serial,
    [Parameter(Mandatory = $true)][string]$Identity,
    [string]$Room = "phase05",
    [string]$ServerIp = ""
)

$ErrorActionPreference = "Continue"

$repo = Split-Path $PSScriptRoot -Parent
$adb = "C:\Users\BAPS\AppData\Local\Android\Sdk\platform-tools\adb.exe"
$apk = Join-Path $repo "android\app\build\outputs\apk\debug\app-debug.apk"

if (-not (Test-Path $apk)) { throw "APK not found. Build it first: see build.ps1" }

# Detect the LAN IP the phones must reach, unless one was passed in.
if (-not $ServerIp) {
    $ServerIp = (Get-NetIPAddress -AddressFamily IPv4 |
        Where-Object {
            $_.IPAddress -notlike "127.*" -and
            $_.IPAddress -notlike "169.254.*" -and
            $_.PrefixOrigin -ne "WellKnown"
        } |
        Sort-Object -Property @{Expression = { $_.InterfaceMetric }} |
        Select-Object -First 1).IPAddress
}

$url = "ws://${ServerIp}:7880"
Write-Host "Device   : $Serial"
Write-Host "Identity : $Identity"
Write-Host "Room     : $Room"
Write-Host "URL      : $url"

Write-Host "`n[1/4] Installing APK..." -ForegroundColor Cyan
& $adb -s $Serial install -r $apk 2>&1 | Out-String | Write-Host
if ($LASTEXITCODE -ne 0) { throw "adb install failed (exit $LASTEXITCODE)" }

# Best-effort only. OPPO/OnePlus/Realme (ColorOS) devices block `pm grant` from
# the adb shell user with a SecurityException unless "Disable permission
# monitoring" is turned on in Developer options. Not a problem: the app asks for
# RECORD_AUDIO at runtime, so this just saves a tap where it happens to work.
Write-Host "`n[2/4] Trying to pre-grant RECORD_AUDIO (optional)..." -ForegroundColor Cyan
& $adb -s $Serial shell pm grant com.onlyme.call android.permission.RECORD_AUDIO 2>&1 | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Host "      Blocked by this OEM - just tap Allow on the phone instead." -ForegroundColor Yellow
} else {
    Write-Host "      Granted." -ForegroundColor Green
}

Write-Host "`n[3/4] Minting token..." -ForegroundColor Cyan
$token = (& node (Join-Path $PSScriptRoot "gen-token.mjs") $Room $Identity).Trim()
Write-Host "Token length: $($token.Length)"

Write-Host "`n[4/4] Launching app with URL + token prefilled..." -ForegroundColor Cyan
& $adb -s $Serial shell am start -n com.onlyme.call/.MainActivity --es url "$url" --es token "$token"

Write-Host "`nDone. Tap Connect on the device." -ForegroundColor Green
