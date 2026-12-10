@echo off
rem 一键打包 tunlink（Windows）：自动定位 JDK21 + 执行 mvn package
rem 用法: 双击运行，或命令行 build.bat [-Dskip.frontend=true]
setlocal enabledelayedexpansion
cd /d "%~dp0"

rem JAVA_HOME 未配置时，自动查找常见 JDK 21 安装位置
if not defined JAVA_HOME (
    for /d %%d in ("C:\Program Files\Eclipse Adoptium\jdk-21*") do set "JAVA_HOME=%%d"
    for /d %%d in ("C:\Program Files\Java\jdk-21*") do if not defined JAVA_HOME set "JAVA_HOME=%%d"
    for /d %%d in ("C:\Program Files\Microsoft\jdk-21*") do if not defined JAVA_HOME set "JAVA_HOME=%%d"
)
if not defined JAVA_HOME (
    echo ERROR: 未找到 JDK 21，请安装：winget install EclipseAdoptium.Temurin.21.JDK
    goto :fail
)
set "PATH=%JAVA_HOME%\bin;%PATH%"

java -version >nul 2>&1 || (
    echo ERROR: Java 不可用，请确认安装的是 JDK 而非 JRE
    goto :fail
)
where mvn >nul 2>&1 || (
    echo ERROR: 未安装 Maven，执行：winget install Apache.Maven
    goto :fail
)

call mvn package -DskipTests %*
if errorlevel 1 goto :fail

echo ==========================================
echo  打包成功，发布包位置：
echo    distribution\tunlink-server-0.2.0.zip
echo    distribution\tunlink-agent-0.2.0.zip
echo  部署方法见 docs\部署操作文档.md
echo ==========================================
endlocal
exit /b 0

:fail
endlocal
exit /b 1
