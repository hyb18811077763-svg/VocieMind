@echo off
setlocal EnableExtensions
chcp 65001 >nul
cd /d "%~dp0"
title 小米电商鹰眼监控系统 - 启动器

echo ============================================================
echo    小米电商鹰眼监控系统 - 一键启动 [Windows]
echo ============================================================
echo.

if not exist "logs" mkdir "logs"

rem ---------- 1. 清理端口 8080 / 5173 ----------
echo [1/4] 检查端口 8080 / 5173 ...
rem 清理残留/僵死的鹰眼 JVM，防止占着日志或 jar 导致下次启动失败...
powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | Where-Object {$_.CommandLine -like '*eagle-mvp.jar*'} | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; Write-Output ('killed hung eagle JVM PID ' + $_.ProcessId) }"
call :free_port 8080
if errorlevel 1 goto :fail_port
call :free_port 5173
if errorlevel 1 goto :fail_port

rem ---------- 2. 后端 jar ----------
if not exist "backend\target\eagle-mvp-1.0.0.jar" (
  echo [2/4] 未找到 jar，正在构建后端 - 首次约 1-2 分钟...
  call "backend\build.cmd" -B package -DskipTests
  if errorlevel 1 (
    echo.
    echo [ERROR] 后端构建失败，请查看上方输出。
    pause
    exit /b 1
  )
) else (
  echo [2/4] 后端 jar 已就绪
)

rem 用 PowerShell Start-Process 完全脱离本窗口...
rem 避免关掉/按 Ctrl+C 本窗口时连带杀掉后端...
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "Start-Process -FilePath 'cmd.exe' -ArgumentList '/c','%~dp0run-backend.cmd' -WindowStyle Minimized" >NUL 2>&1

rem ---------- 3. 等待后端就绪 ----------
echo [3/4] 等待后端就绪 - 首次启动需初始化演示数据，约 15 秒...
set /a WAITED=0
:wait_backend
curl -s -m 3 -o NUL -w "%%{http_code} %%{content_type}" http://localhost:8080/api/dashboard/overview 2>NUL | findstr /C:"200 application/json" >NUL
if not errorlevel 1 goto :backend_ready
set /a WAITED+=1
if %WAITED% geq 60 goto :backend_fail
ping -n 3 127.0.0.1 >NUL
goto :wait_backend

:backend_fail
echo        [ERROR] 后端 180 秒内未就绪，或 8080 身份校验失败...
echo                校验口径: HTTP 200 且 Content-Type 为 application/json
echo                请查看 logs\backend.log，并确认 8080 没被其他项目占用...
call :who_holds 8080
pause
goto :fail

:backend_ready
echo        后端已就绪 http://localhost:8080 - 身份校验通过...

rem ---------- 4. 前端 ----------
echo [4/4] 启动前端 - Vite dev server...
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "Start-Process -FilePath 'cmd.exe' -ArgumentList '/c','%~dp0run-frontend.cmd' -WindowStyle Minimized" >NUL 2>&1

echo        等待前端就绪 - 校验页面包含 /src/main.js ...
set /a WAITED=0
:wait_frontend
curl -s -m 3 http://localhost:5173/ 2>NUL | findstr /C:"/src/main.js" >NUL
if not errorlevel 1 goto :frontend_ready
set /a WAITED+=1
if %WAITED% geq 45 goto :frontend_warn
ping -n 3 127.0.0.1 >NUL
goto :wait_frontend

:frontend_warn
echo        [WARN] 前端 90 秒内未就绪，或 5173 页面不是本项目 - 查看 logs\frontend.log
call :who_holds 5173

:frontend_ready
echo.
echo ============================================================
echo    启动完成...
echo.
echo      平台入口   http://localhost:8080   jar 一体托管（推荐）...
echo      前端调试   http://localhost:5173
echo      接口文档   http://localhost:8080/swagger-ui.html
echo      H2 控制台  http://localhost:8080/h2-console
echo.
echo      后端日志   logs\backend.log
echo      前端日志   logs\frontend.log
echo      停止服务   双击 stop-dev.cmd
echo ============================================================
echo.
start "" http://localhost:8080
ping -n 4 127.0.0.1 >NUL
exit /b 0

:fail_port
echo.
echo [ERROR] 端口 8080 / 5173 无法释放 - 请处理上方提示的进程或容器后重试...
pause
exit /b 1

:fail
exit /b 1

rem ==================== 子程序 ====================

:free_port
set "PORT=%~1"
set "HOLDER="
for /f "tokens=5" %%i in ('netstat -ano ^| findstr ":%PORT% " ^| findstr "LISTENING"') do (
  if not defined HOLDER set "HOLDER=%%i"
)
if not defined HOLDER exit /b 0
echo        端口 %PORT% 被 PID %HOLDER% 占用 - 正在释放...

rem 先停掉发布该端口的 Docker 容器，避免强杀 Docker 进程...
for /f "tokens=1" %%c in ('docker ps --format "{{.Names}} {{.Ports}}" 2^>NUL ^| findstr ":%PORT%->"') do (
  echo            [Docker] 容器 %%c 正在停止...
  docker stop %%c >NUL 2>&1
  echo            恢复命令: docker start %%c
)
ping -n 3 127.0.0.1 >NUL

rem 再结束普通进程，跳过 Docker/系统进程...
for /f "tokens=5" %%i in ('netstat -ano ^| findstr ":%PORT% " ^| findstr "LISTENING"') do call :kill_one %%i %PORT%
ping -n 2 127.0.0.1 >NUL

rem 复查端口是否已释放...
set "STILL="
for /f "tokens=5" %%i in ('netstat -ano ^| findstr ":%PORT% " ^| findstr "LISTENING"') do (
  if not defined STILL set "STILL=%%i"
)
if defined STILL (
  echo        [ERROR] 端口 %PORT% 仍被 PID %STILL% 占用，无法释放。
  call :who_holds %PORT%
  exit /b 1
)
echo        端口 %PORT% 已释放...
exit /b 0

:kill_one
set "KPID=%~1"
set "KPORT=%~2"
tasklist /FI "PID eq %KPID%" /NH 2>NUL | findstr /R "[0-9]" >NUL
if errorlevel 1 exit /b 0
set "PNAME="
for /f "tokens=1" %%n in ('tasklist /FI "PID eq %KPID%" /NH 2^>NUL') do (
  if not defined PNAME set "PNAME=%%n"
)
if not defined PNAME exit /b 0
echo %PNAME% | findstr /I /C:"docker" /C:"wsl" /C:"vmmem" /C:"vmwp" /C:"svchost" /C:"System" >NUL
if not errorlevel 1 (
  echo            [跳过] 端口 %KPORT% 的 PID %KPID% 是 %PNAME% - Docker/系统进程不强杀
  exit /b 0
)
echo            停止端口 %KPORT%: PID %KPID% - %PNAME%
taskkill /F /PID %KPID% >NUL 2>&1
exit /b 0

:who_holds
set "WHOLD="
for /f "tokens=5" %%i in ('netstat -ano ^| findstr ":%~1 " ^| findstr "LISTENING"') do (
  if not defined WHOLD set "WHOLD=%%i"
)
if not defined WHOLD (
  echo                端口 %~1 当前空闲
  exit /b 0
)
echo                端口 %~1 当前被 PID %WHOLD% 占用:
for /f "tokens=1" %%n in ('tasklist /FI "PID eq %WHOLD%" /NH 2^>NUL') do echo                   进程: %%n
docker ps --format "{{.Names}} {{.Ports}}" 2>NUL | findstr ":%~1->" >NUL && echo                   Docker 容器正在发布端口 %~1
exit /b 0
