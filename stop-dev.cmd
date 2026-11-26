@echo off
setlocal EnableExtensions
chcp 65001 >nul
echo 正在停止占用 8080 / 5173 的进程...
rem 清理残留/僵死的鹰眼 JVM（不占端口也会占日志/jar 文件）...
powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | Where-Object {$_.CommandLine -like '*eagle-mvp.jar*'} | ForEach-Object { Stop-Process -Id $_.ProcessId -Force; Write-Output ('killed hung eagle JVM PID ' + $_.ProcessId) }"

for %%p in (8080 5173) do (
  rem 先停掉发布该端口的 Docker 容器...
  for /f "tokens=1" %%c in ('docker ps --format "{{.Names}} {{.Ports}}" 2^>NUL ^| findstr ":%%p->"') do (
    echo    [Docker] 停止容器 %%c - 端口 %%p
    docker stop %%c >NUL 2>&1
    echo            恢复命令: docker start %%c
  )
  ping -n 2 127.0.0.1 >NUL
  rem 再结束普通进程，跳过 Docker/系统进程...
  for /f "tokens=5" %%i in ('netstat -ano ^| findstr ":%%p " ^| findstr "LISTENING"') do call :kill_one %%i %%p
)

rem 清理可能残留的 H2 锁文件，避免下次启动卡住...
if exist "%~dp0backend\data\eagle.lock.db" del /f /q "%~dp0backend\data\eagle.lock.db" >NUL 2>&1
if exist "%LOCALAPPDATA%\eagle-mvp\data\eagle.lock.db" del /f /q "%LOCALAPPDATA%\eagle-mvp\data\eagle.lock.db" >NUL 2>&1

rem 复查...
set "LEFT="
for %%p in (8080 5173) do (
  for /f "tokens=5" %%i in ('netstat -ano ^| findstr ":%%p " ^| findstr "LISTENING"') do (
    echo    [WARN] 端口 %%p 仍被 PID %%i 占用
    set "LEFT=1"
  )
)
if defined LEFT (
  echo 完成，但有端口未释放，见上方提示。
) else (
  echo 完成，8080 / 5173 已释放。
)
ping -n 2 127.0.0.1 >NUL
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
  echo    [跳过] 端口 %KPORT% 的 PID %KPID% 是 %PNAME% - Docker/系统进程不强杀
  exit /b 0
)
echo    停止端口 %KPORT%: PID %KPID% - %PNAME%
taskkill /F /PID %KPID% >NUL 2>&1
exit /b 0
