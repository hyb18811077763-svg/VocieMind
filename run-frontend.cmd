@echo off
rem 前端启动子进程，由 start-dev.cmd 调用
chcp 65001 >nul
cd /d "%~dp0frontend"
if not exist "%~dp0logs" mkdir "%~dp0logs"
if not exist "node_modules" (
  echo 首次运行，正在安装前端依赖，详见 logs\frontend.log...
  call npm install --no-audit --no-fund > "%~dp0logs\frontend.log" 2>&1
  if errorlevel 1 (
    echo [ERROR] npm install 失败，详见 logs\frontend.log
    exit /b 1
  )
)
echo 前端启动中，日志写入 logs\frontend.log
call npm run dev > "%~dp0logs\frontend.log" 2>&1
