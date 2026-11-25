@echo off
chcp 65001 >nul
set "PY=c:\Users\Lenovo\Desktop\personal agent\trials\cowagent-venv\Scripts\python.exe"
if not exist "%PY%" set "PY=python"
"%PY%" "c:\Users\Lenovo\Desktop\personal agent\apps\cowork\relay_worker.py" login
pause
