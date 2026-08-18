# Fetches the RNNoise trained weights (rnnoise_data.c / .h) into the vendored
# native source tree.
#
# These are ~76 MB of generated C weight tables, far too big to keep in git, so
# they are gitignored and fetched on demand instead - the same approach upstream
# takes with download_model.sh. The hash below is pinned from the rnnoise repo's
# `model_version` file and is verified after download, so the build stays
# reproducible.
#
# Usage:  .\fetch-rnnoise-model.ps1

$ErrorActionPreference = "Stop"

$hash = "0a8755f8e2d834eff6a54714ecc7d75f9932e845df35f8b59bc52a7cfe6e8b37"
$repo = Split-Path $PSScriptRoot -Parent
$dest = Join-Path $repo "android\app\src\main\cpp\rnnoise\src"
$tgz = Join-Path $PSScriptRoot "rnnoise_data-$hash.tar.gz"

if ((Test-Path (Join-Path $dest "rnnoise_data.c")) -and
    (Test-Path (Join-Path $dest "rnnoise_data.h"))) {
    Write-Host "Weights already present - nothing to do." -ForegroundColor Green
    exit 0
}

if (-not (Test-Path $tgz)) {
    Write-Host "Downloading RNNoise weights (~59 MB)..." -ForegroundColor Cyan
    curl.exe -L --retry 3 -o $tgz "https://media.xiph.org/rnnoise/models/rnnoise_data-$hash.tar.gz"
}

Write-Host "Verifying checksum..." -ForegroundColor Cyan
$actual = (Get-FileHash $tgz -Algorithm SHA256).Hash.ToLower()
if ($actual -ne $hash) {
    Remove-Item $tgz -Force
    throw "Checksum mismatch (got $actual, expected $hash). Deleted the download; run again."
}

$stage = Join-Path $PSScriptRoot "rnnoise-model"
Remove-Item $stage -Recurse -Force -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force -Path $stage | Out-Null

# Use the built-in bsdtar explicitly: an unrelated WinAVR tar.exe can shadow it
# on PATH and fails with a fork error.
& "C:\Windows\System32\tar.exe" -xzf $tgz -C $stage
if ($LASTEXITCODE -ne 0) { throw "tar extraction failed" }

Copy-Item (Join-Path $stage "src\rnnoise_data.c") $dest -Force
Copy-Item (Join-Path $stage "src\rnnoise_data.h") $dest -Force

Write-Host "Weights installed into $dest" -ForegroundColor Green
