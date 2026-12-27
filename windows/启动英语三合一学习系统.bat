@echo off
chcp 65001 >nul
cd /d "%~dp0"
where py >nul 2>&1
if not errorlevel 1 (
  py -3.11 -V >nul 2>&1
  if not errorlevel 1 (
    start "英语三合一学习系统服务" cmd /k py -3.11 server.py
  ) else (
    start "英语三合一学习系统服务" cmd /k python server.py
  )
) else (
  start "英语三合一学习系统服务" cmd /k python server.py
)
timeout /t 2 /nobreak >nul
start "" "http://127.0.0.1:8790"
