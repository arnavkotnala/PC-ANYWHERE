@echo off
rem ==========================================================================
rem  RemotePC - one file for everything on the PC side.
rem
rem    RemotePC.bat            first run: installs + asks for your Render URL,
rem                            then starts the agent. Later runs: just starts it.
rem    RemotePC.bat key        show the pairing key to type into the phone
rem    RemotePC.bat stop       stop the agent
rem    RemotePC.bat uninstall  remove autostart task + settings
rem ==========================================================================
setlocal
title RemotePC Agent
set "AGENT=%~dp0agent"
set "PS=powershell -NoProfile -ExecutionPolicy Bypass -File"

if /i "%~1"=="key"       goto key
if /i "%~1"=="stop"      goto stop
if /i "%~1"=="uninstall" goto uninstall

if not exist "%AGENT%\.venv\Scripts\python.exe" (
    echo First run - setting up...
    %PS% "%AGENT%\install.ps1"
    if errorlevel 1 goto failed
)

echo.
echo Starting agent. Keep this window open; close it to stop.
echo.
%PS% "%AGENT%\start.ps1"
goto done

:key
%PS% "%AGENT%\show-key.ps1"
goto done

:stop
powershell -NoProfile -Command "$p = Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -like '*agent.py*' }; if ($p) { $p | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }; 'Agent stopped.' } else { 'Agent was not running.' }"
goto done

:uninstall
%PS% "%AGENT%\uninstall.ps1"
goto done

:failed
echo.
echo Setup failed - see the messages above.

:done
echo.
pause
