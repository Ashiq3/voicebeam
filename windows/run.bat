@echo off
setlocal
cd /d "%~dp0"
if exist ".venv\Scripts\pythonw.exe" (
  start "" ".venv\Scripts\pythonw.exe" voicebeam.py
) else (
  start "" pyw -3 voicebeam.py
)
exit /b 0
