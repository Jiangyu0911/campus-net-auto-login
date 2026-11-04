@echo off
rem ============================================================
rem  CampusNet - one click install (hidden, no black window flash)
rem  Registers a Scheduled Task that runs a VBS launcher so that
rem  PowerShell never shows a console window.
rem  Right-click -> Run as administrator  (it also self-elevates)
rem ============================================================
setlocal
cd /d "%~dp0"

set "PS1=%~dp0Setup.ps1"

net session >nul 2>&1
if %errorlevel%==0 goto :run

echo.
echo Requesting administrator rights - click "Yes" on the UAC dialog.
echo.
powershell.exe -NoProfile -ExecutionPolicy Bypass -Command "Start-Process -FilePath 'cmd.exe' -ArgumentList '/c','\"%~f0\"' -Verb RunAs"
exit /b

:run
echo.
echo === Cleaning old auto-start entries and installing (hidden) ===
echo.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%PS1%" -IntervalMinutes 5
echo.
echo Done. Press any key to close this window.
pause >nul
