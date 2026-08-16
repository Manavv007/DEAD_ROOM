@echo off
REM Launches the LiveKit dev server with its own output redirection.
REM
REM Why a .cmd file: launching this via PowerShell's Start-Process
REM -RedirectStandardOutput makes tool-driven shells hang forever, because the
REM server is long-lived and never closes the inherited pipes. Here the
REM redirection is owned by this detached batch process instead, so logs still
REM land on disk and nothing holds the caller's pipes.
REM
REM Usage: run-server.cmd <node-ip>

set NODE_IP=%1
if "%NODE_IP%"=="" (
  echo ERROR: pass the LAN IP as the first argument.
  exit /b 1
)

"%~dp0livekit-server.exe" --dev --node-ip %NODE_IP% --bind 0.0.0.0 > "%~dp0server.err.log" 2>&1
