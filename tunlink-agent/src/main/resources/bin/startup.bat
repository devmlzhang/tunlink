@echo off
rem tunlink client 启动脚本（Windows，前台运行）
setlocal enabledelayedexpansion
set DIR=%~dp0
cd /d %DIR%..
set DEPLOY_DIR=%cd%
set CONF_DIR=%DEPLOY_DIR%\conf
set LIB_DIR=%DEPLOY_DIR%\lib
set APP_MAINCLASS=org.tunlink.client.ProxyClientContainer

set CLASSPATH=%CONF_DIR%;
for %%i in (%LIB_DIR%\*.jar) do set CLASSPATH=!CLASSPATH!%%i;

java -Dapp.home=%DEPLOY_DIR% %JAVA_OPTS% -classpath "%CLASSPATH%" %APP_MAINCLASS%
endlocal
