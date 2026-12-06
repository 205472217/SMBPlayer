@echo off
setlocal
cd /d "%~dp0"

if not defined JAVA_HOME set "JAVA_HOME=C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot"
if not defined ANDROID_HOME set "ANDROID_HOME=C:\Android\sdk"
if not defined ANDROID_SDK_ROOT set "ANDROID_SDK_ROOT=%ANDROID_HOME%"
set "PATH=%JAVA_HOME%\bin;%ANDROID_HOME%\platform-tools;%ANDROID_HOME%\cmdline-tools\latest\bin;%PATH%"

echo ============================================
echo   Building SMB TV Player APK (Release)
echo ============================================
echo.

call gradlew.bat assembleRelease
if errorlevel 1 (
    echo.
    echo ============================================
    echo   BUILD FAILED
    echo ============================================
    pause
    exit /b 1
)

echo.
echo ============================================
echo   BUILD SUCCESSFUL
echo ============================================
echo   APK: app\build\outputs\apk\release\app-release.apk
echo.
echo Opening output folder...
start "" "app\build\outputs\apk\release"
echo.
pause
