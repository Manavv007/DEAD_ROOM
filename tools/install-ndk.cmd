@echo off
REM Installs the NDK + CMake needed to compile RNNoise for Android.
REM Run detached; progress goes to ndk-install.log, and ndk-install.done is
REM created at the end containing the exit code.

set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
set "SDK=C:\Users\BAPS\AppData\Local\Android\Sdk"
set "LOG=%~dp0ndk-install.log"
set "DONE=%~dp0ndk-install.done"

del "%DONE%" 2>nul

REM `echo y` accepts the SDK licence prompt non-interactively.
echo y| "%SDK%\cmdline-tools\latest\bin\sdkmanager.bat" "ndk;27.3.13750724" "cmake;3.22.1" > "%LOG%" 2>&1

echo %ERRORLEVEL% > "%DONE%"
