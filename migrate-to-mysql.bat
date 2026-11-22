@echo off
setlocal EnableExtensions
cd /d "%~dp0"

echo ============================================
echo  H2 -^> MySQL Data Migration
echo ============================================
echo.

rem 找 java
set "JAVA_EXE="
where java >nul 2>&1 && for /f "delims=" %%i in ('where java') do (
  if not defined JAVA_EXE set "JAVA_EXE=%%i"
)
if not defined JAVA_EXE if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
if not defined JAVA_EXE if exist "D:\Program Files\Microsoft\jdk-21.0.7.6-hotspot\bin\java.exe" set "JAVA_EXE=D:\Program Files\Microsoft\jdk-21.0.7.6-hotspot\bin\java.exe"

if not defined JAVA_EXE (
  echo [ERROR] java.exe not found.
  pause
  exit /b 1
)

set "JAR=target\stock-review-system-1.0.0.jar"
if not exist "%JAR%" (
  echo [ERROR] %JAR% not found. Run build.bat or restart.bat first.
  pause
  exit /b 1
)

rem 迁移前先停掉正在运行的服务：
rem H2 文件锁是独占的，服务占着时虽然 AUTO_SERVER 能读，
rem 但迁移期间若服务还在写，两边数据会不一致。
echo [1/2] Stopping running instance (if any)...
for /f "tokens=5" %%a in ('netstat -ano 2^>nul ^| findstr ":8088" ^| findstr /I "LISTENING"') do (
  echo   stopping PID %%a
  taskkill /F /PID %%a >nul 2>&1
)
timeout /t 2 >nul
echo.

echo [2/2] Running migration...
echo.
"%JAVA_EXE%" -cp "%JAR%" ^
  -Dloader.main=com.yan.stockreview.tool.MigrateToMysql ^
  org.springframework.boot.loader.launch.PropertiesLauncher %*

echo.
if errorlevel 1 (
  echo [FAILED] Migration did not complete. See messages above.
) else (
  echo [DONE] Migration finished.
)
pause
