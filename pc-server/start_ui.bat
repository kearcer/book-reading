@echo off
cd /d "%~dp0"
if exist ".venv\Scripts\python.exe" (
    ".venv\Scripts\python.exe" simple_ui.py
) else (
    python simple_ui.py
)
pause
