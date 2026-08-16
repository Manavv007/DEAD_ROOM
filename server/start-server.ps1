# Starts the local LiveKit dev server bound to this machine's LAN IP so that
# two phones on the same WiFi can reach it.
#
# KEYS: --dev mode uses placeholder keys devkey/secret, which is exactly what
# gen-token.mjs signs with, so no --keys flag is needed. (Passing --keys was
# tried and the server logged "no keys provided" anyway.)
#
# PORTS opened by the server in dev mode: TCP 7880 (signaling/HTTP),
# TCP 7881, UDP 7882 (single-port mux). Windows auto-created inbound
# TCP+UDP Allow rules for this exe on first run, so no admin step was needed.
#
# Run this in its OWN terminal window and leave it running.

$ErrorActionPreference = "Stop"

$serverExe = Join-Path $PSScriptRoot "livekit-server.exe"

# Pick the LAN IPv4 address (not loopback, not APIPA, not virtual Docker/WSL nets).
$lanIp = (Get-NetIPAddress -AddressFamily IPv4 |
    Where-Object {
        $_.IPAddress -notlike "127.*" -and
        $_.IPAddress -notlike "169.254.*" -and
        $_.PrefixOrigin -ne "WellKnown"
    } |
    Sort-Object -Property @{Expression = { $_.InterfaceMetric }} |
    Select-Object -First 1).IPAddress

if (-not $lanIp) { throw "Could not determine a LAN IPv4 address." }

Write-Host "=======================================================" -ForegroundColor Cyan
Write-Host " LiveKit dev server" -ForegroundColor Cyan
Write-Host " Phone URL:  ws://${lanIp}:7880" -ForegroundColor Yellow
Write-Host " API key:    devkey / secret" -ForegroundColor Gray
Write-Host "=======================================================" -ForegroundColor Cyan
Write-Host ""

# --node-ip tells LiveKit which IP to advertise to clients in ICE candidates.
# Without it, it may advertise an unreachable/public address.
& $serverExe `
    --dev `
    --node-ip $lanIp `
    --bind "0.0.0.0"
