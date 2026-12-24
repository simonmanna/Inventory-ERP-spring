@echo off
rem Starts the QuickBooks proof reader. It only reads; nothing in QuickBooks is changed.
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0qbd-proof.ps1" %*
echo.
pause
