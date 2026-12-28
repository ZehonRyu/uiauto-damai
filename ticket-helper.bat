@echo off
chcp 65001 >nul
title Damai Ticket Helper
cd /d "%~dp0"
".venv-phone\Scripts\python.exe" "scripts\easy_run.py"
echo.
pause
