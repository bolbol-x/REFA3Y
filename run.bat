@echo off
setlocal EnableExtensions
cd /d "%~dp0"
title CloudStreamPC

rem ---- 1. Java 17+ check -------------------------------------------------------------
where java >nul 2>nul
if errorlevel 1 (
  echo.
  echo  Java was not found. Please install a JDK 17 or newer, for example Temurin 17:
  echo    https://adoptium.net/temurin/releases/?version=17
  echo  Then close this window and run run.bat again.
  echo.
  pause
  exit /b 1
)
set "JV="
for /f "tokens=3" %%v in ('java -version 2^>^&1 ^| findstr /i "version"') do if not defined JV set "JV=%%~v"
for /f "delims=. tokens=1" %%m in ("%JV%") do set "JMAJ=%%m"
if %JMAJ% LSS 17 (
  echo.
  echo  Found Java %JV%, but CloudStreamPC needs Java 17 or newer.
  echo    https://adoptium.net/temurin/releases/?version=17
  echo.
  pause
  exit /b 1
)

rem ---- 2. Build on first run (or when called as: run.bat rebuild) --------------------
set "APP=build\install\CloudStreamPC\bin\CloudStreamPC.bat"
if /i "%~1"=="rebuild" if exist "%APP%" rmdir /s /q "build\install"
if not exist "%APP%" (
  echo Building CloudStreamPC ^(first run: needs internet, takes a minute or two^)...
  call gradlew.bat installDist --console=plain
  if errorlevel 1 (
    echo.
    echo  The build failed - see the messages above. Make sure you are online and that
    echo  "java -version" says 17 or newer.
    echo.
    pause
    exit /b 1
  )
)

rem ---- 3. Run -------------------------------------------------------------------------
rem Optional: set CSPC_PORT=9000 before running to change the port (default 8787).
echo.
echo Starting CloudStreamPC ... (close this window or use the tray icon's Exit to stop it)
echo.
call "%APP%"
echo.
echo CloudStreamPC has stopped.
pause
