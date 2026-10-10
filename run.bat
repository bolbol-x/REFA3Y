@echo off
rem ---------------------------------------------------------------------------------
rem  If double-clicked, re-launch inside a console that STAYS OPEN whatever happens,
rem  so any error message can be read instead of the window vanishing.
rem ---------------------------------------------------------------------------------
if /i not "%~1"=="_inner" (
  cmd /k ""%~f0" _inner %*"
  exit /b
)
shift
setlocal EnableExtensions
cd /d "%~dp0"
title CloudStreamPC

rem ---- 1. Java 17+ check -------------------------------------------------------------
where java >nul 2>nul
if errorlevel 1 goto :nojava

set "JMAJ=0"
for /f "tokens=3" %%v in ('java -version 2^>^&1 ^| findstr /i /c:"version"') do if "%JMAJ%"=="0" call :major "%%~v"
echo Detected Java major version: %JMAJ%
if %JMAJ% LSS 17 goto :oldjava
goto :build

:major
for /f "delims=.-+_ tokens=1,2" %%a in ("%~1") do (
  if "%%a"=="1" (set "JMAJ=%%b") else (set "JMAJ=%%a")
)
goto :eof

:nojava
echo.
echo  Java was not found. Please install a JDK 17 or newer, for example Temurin 17:
echo    https://adoptium.net/temurin/releases/?version=17
echo  Then close this window and run run.bat again.
echo.
goto :end

:oldjava
echo.
echo  CloudStreamPC needs Java 17 or newer (found major version %JMAJ%).
echo    https://adoptium.net/temurin/releases/?version=17
echo.
goto :end

rem ---- 2. Build on first run (or when called as: run.bat rebuild) --------------------
:build
set "APP=build\install\CloudStreamPC\bin\CloudStreamPC.bat"
if /i "%~1"=="rebuild" if exist "build\install" rmdir /s /q "build\install"
if exist "%APP%" goto :run
echo Building CloudStreamPC - first run needs internet and takes a few minutes...
call gradlew.bat installDist --console=plain
if errorlevel 1 goto :buildfail
if not exist "%APP%" goto :buildfail
goto :run

:buildfail
echo.
echo  The build failed - see the messages above. Make sure you are online and that
echo  "java -version" says 17 or newer.
echo.
goto :end

rem ---- 3. Run -------------------------------------------------------------------------
:run
echo.
echo Starting CloudStreamPC ... close this window or use the tray icon's Exit to stop it.
echo (Optional: set CSPC_PORT=9000 before running to change the port, default 8787.)
echo.
call "%APP%"
echo.
echo CloudStreamPC has stopped (exit code %errorlevel%). Scroll up to read any error.

:end
echo.
pause
