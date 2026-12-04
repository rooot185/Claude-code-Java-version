@echo off
setlocal
if not exist "%~dp0rooot-cli\target\rooot-cli-0.0.1.jar" (
    echo CLI JAR not found. Run: mvn verify
    exit /b 1
)
java -jar "%~dp0rooot-cli\target\rooot-cli-0.0.1.jar" %*
exit /b %ERRORLEVEL%
