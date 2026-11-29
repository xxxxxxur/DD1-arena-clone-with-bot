@echo off
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0match.ps1" %*
exit /b %ERRORLEVEL%
