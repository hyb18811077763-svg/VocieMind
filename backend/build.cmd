@echo off
goto :_start
rem ===================================================================
rem  Maven 构建包装器 - Windows cmd 版
rem  与 build.sh 等价：绕过 mvn shell 脚本在 Git-Bash/MSYS 下的
rem  classworlds 路径问题，直接调 java 启动器。
rem
rem  用法：  build.cmd compile
rem          build.cmd -B package -DskipTests
rem          build.cmd test
rem
rem  注释块由 goto 跳过不执行，规避 cmd 对含中文的 rem 行解析缺陷
rem ===================================================================
:_start
setlocal
chcp 65001 >nul
cd /d "%~dp0"

if not defined EAGLE_JAVA_HOME  set "EAGLE_JAVA_HOME=D:\java\jdk-17.0.12"
if not defined EAGLE_MAVEN_HOME set "EAGLE_MAVEN_HOME=F:\develop\apache-maven\apache-maven-3.9.16"
if not defined EAGLE_MAVEN_REPO set "EAGLE_MAVEN_REPO=%EAGLE_MAVEN_HOME%\repository"

set "JAVA_EXE=%EAGLE_JAVA_HOME%\bin\java.exe"
if not exist "%JAVA_EXE%" (
  echo [ERROR] 找不到 JDK: %JAVA_EXE%
  echo         请设置环境变量 EAGLE_JAVA_HOME 后重试。
  exit /b 1
)

set "CW="
for %%i in ("%EAGLE_MAVEN_HOME%\boot\plexus-classworlds-*.jar") do if not defined CW set "CW=%%~fi"
if not defined CW (
  echo [ERROR] 找不到 classworlds jar: %EAGLE_MAVEN_HOME%\boot\
  echo         请设置环境变量 EAGLE_MAVEN_HOME 后重试。
  exit /b 1
)

echo ^>^> JAVA_HOME = %EAGLE_JAVA_HOME%
echo ^>^> MAVEN_HOME = %EAGLE_MAVEN_HOME%
echo ^>^> project    = %CD%

"%JAVA_EXE%" -classpath "%CW%" ^
  "-Dmaven.home=%EAGLE_MAVEN_HOME%" ^
  "-Dclassworlds.conf=%EAGLE_MAVEN_HOME%\bin\m2.conf" ^
  "-Dmaven.multiModuleProjectDirectory=%CD%" ^
  "-Dmaven.repo.local=%EAGLE_MAVEN_REPO%" ^
  org.codehaus.plexus.classworlds.launcher.Launcher %*

exit /b %ERRORLEVEL%
