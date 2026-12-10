@echo off
rem tunlink server 停止脚本（Windows）
setlocal enabledelayedexpansion

set "MAINCLASS=org.tunlink.server.ProxyServerContainer"
set "PID="

rem 通过 jps 按主类名定位进程（jps 在 JDK bin 目录，需 PATH 可用）
for /f "tokens=1" %%i in ('jps -l 2^>nul ^| findstr "%MAINCLASS%"') do set "PID=%%i"

if "%PID%"=="" (
    echo ERROR: The tunlink server does not started!
    exit /b 1
)

echo Stopping the tunlink server, PID: %PID%
taskkill /PID %PID% /F >nul 2>&1
if errorlevel 1 (
    echo Stop failed, please close the java process manually.
    exit /b 1
)
echo stopped
endlocal
