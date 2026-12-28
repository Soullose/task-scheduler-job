@echo off
rem ============================================================
rem  hlht-ebuy dev startup script (Windows, .cmd)
rem
rem  Self-contained: it does NOT call dev.bat. dev.bat is the same
rem  logic written with multi-line if-blocks (CRLF); this .cmd uses
rem  one-line if statements so it also works with LF line endings.
rem  Keep the two in sync when you change JVM options / credentials / DB.
rem
rem  KEEP THIS FILE ASCII-ONLY. cmd.exe mis-parses a .bat/.cmd file that
rem  contains non-ASCII text while the console code page is 65001 (chcp
rem  below): it loses its read offset, executes random text fragments as
rem  commands and skips lines. The full (Chinese) rationale for the
rem  options below lives in dev.sh.
rem ============================================================
rem Switch console to UTF-8 so Chinese log output is not garbled
chcp 65001 >nul
setlocal

set "BASE_DIR=%~dp0"
set "JAVA_EXE=%BASE_DIR%jdk\bin\java.exe"
set "JAR_PATH=%BASE_DIR%server\task-scheduler.jar"


rem ===== business DB (spring.datasource, PostgreSQL test db IGIX_8Y) =====
rem A literal percent sign must be doubled inside a .bat/.cmd file, hence -c%%20TimeZone.
set "DB_URL=jdbc:postgresql://118.178.89.112:54132/IGIX_8Y?options=-c%%20TimeZone=Asia/Shanghai"
set "DB_USER_NAME=admin"
set "DB_PASSWORD=Jzs0ft724@"
set "DB_DRIVER=org.postgresql.Driver"




if not exist "%JAVA_EXE%" (
    echo [ERROR] Java runtime not found: %JAVA_EXE%
    echo Please put a JDK/JRE into the "jdk" folder next to this script.
    exit /b 1
)

if not exist "%JAR_PATH%" (
    echo [ERROR] Application jar not found: %JAR_PATH%
    echo Please run "mvn package" first to generate the scheduler folder.
    exit /b 1
)

echo Using Java: "%JAVA_EXE%"
"%JAVA_EXE%" %JAVA_OPTS% -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -jar "%JAR_PATH%" --scheduler.task-config-location=file:%BASE_DIR%conf\scheduler\tasks.yaml %*
