@echo off
goto :_start
rem ===================================================================
rem  后端启动子进程 - 由 start-dev.cmd 调用
rem
rem  【为什么把 jar 和数据库拷到本地盘】
rem  本项目所在的 G: 是网络盘（实测 读 7.4MB/s / 写 2.9MB/s），
rem  而 Spring Boot 的 fat jar 需要对嵌套 jar 做大量随机读，
rem  直接从 G: 启动会卡住几分钟。本地盘 C: 实测 1.5GB/s。
rem  所以：jar 与 H2 数据库都放到 %LOCALAPPDATA%，源码仍留在 G:。
rem
rem  注释块由 goto 跳过不执行，规避 cmd 对含中文的 rem 行解析缺陷
rem ===================================================================
:_start
chcp 65001 >nul
setlocal

if not defined EAGLE_JAVA_HOME set "EAGLE_JAVA_HOME=D:\java\jdk-17.0.12"
set "RUN_DIR=%LOCALAPPDATA%\eagle-mvp"
set "SRC_JAR=%~dp0backend\target\eagle-mvp-1.0.0.jar"
set "RUN_JAR=%RUN_DIR%\eagle-mvp.jar"

if not exist "%~dp0logs" mkdir "%~dp0logs"

if not exist "%RUN_DIR%" mkdir "%RUN_DIR%"

if not exist "%SRC_JAR%" (
  echo [ERROR] 找不到 jar: %SRC_JAR% >> "%~dp0logs\backend.log"
  echo         请先执行 backend\build.cmd -B package -DskipTests
  exit /b 1
)

rem 源与本地一致时跳过拷贝，避免每次启动重写大文件...
rem 触发杀毒扫描或网络盘慢读，减少启动失败概率...
set "DOCOPY=1"
if not exist "%RUN_JAR%" goto :do_copy
for %%A in ("%SRC_JAR%") do set "S_SZ=%%~zA"
for %%A in ("%SRC_JAR%") do set "S_TS=%%~tA"
for %%A in ("%RUN_JAR%") do set "R_SZ=%%~zA"
for %%A in ("%RUN_JAR%") do set "R_TS=%%~tA"
if "%S_SZ%"=="%R_SZ%" if "%S_TS%"=="%R_TS%" set "DOCOPY=0"
:do_copy
if "%DOCOPY%"=="0" (
  echo jar 与本地一致，跳过拷贝...
) else (
  copy /Y "%SRC_JAR%" "%RUN_JAR%" >NUL
  if errorlevel 1 (
    echo [ERROR] 复制 jar 到本地运行目录失败: %RUN_DIR% >> "%~dp0logs\backend.log"
    exit /b 1
  )
)

rem 评论数据集也放到本地运行目录（seeder 按相对路径 data/xxx.csv 查找）...
if not exist "%RUN_DIR%\data" mkdir "%RUN_DIR%\data"
if not exist "%RUN_DIR%\data\online_shopping_10_cats.csv" (
  copy /Y "%~dp0data\online_shopping_10_cats.csv" "%RUN_DIR%\data\" >NUL 2>&1
)

rem 工作目录设为本地运行目录，H2 数据库随之落在本地盘...
cd /d "%RUN_DIR%"
"%EAGLE_JAVA_HOME%\bin\java.exe" -Dfile.encoding=UTF-8 -jar "%RUN_JAR%" > "%~dp0logs\backend.log" 2>&1
