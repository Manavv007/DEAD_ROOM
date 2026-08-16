# Builds the debug APK. Needed because neither JAVA_HOME, ANDROID_HOME, nor
# gradle are on this machine's PATH, and the system `java` is JDK 11 (too old
# for AGP 8.x, which needs 17+). Android Studio's bundled JBR is JDK 21.
#
# Usage:  .\build.ps1            (assembleDebug)
#         .\build.ps1 clean      (any gradle task)

param([string]$Task = "assembleDebug")

$ErrorActionPreference = "Stop"

$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME = "C:\Users\BAPS\AppData\Local\Android\Sdk"

$gradle = Join-Path $PSScriptRoot "tools\gradle-8.13\bin\gradle.bat"
$projectDir = Join-Path $PSScriptRoot "android"

Write-Host "JAVA_HOME    = $env:JAVA_HOME"
Write-Host "ANDROID_HOME = $env:ANDROID_HOME"
Write-Host "gradle       = $gradle"
Write-Host "task         = $Task`n"

Push-Location $projectDir
try {
    # --no-daemon is REQUIRED here, not optional. The Gradle daemon is a
    # background process that inherits this shell's stdout/stderr and never
    # releases them, which makes automated/tool-driven invocations hang
    # indefinitely even after the build has already succeeded.
    & $gradle $Task --console=plain --no-daemon
} finally {
    Pop-Location
}
