@echo off
setlocal
if not exist "%~dp0rooot-core\target\rooot-core-0.0.1.jar" (
    echo Core JAR not found. Run: mvn verify
    exit /b 1
)
java -jar "%~dp0rooot-core\target\rooot-core-0.0.1.jar" %*
exit /b %ERRORLEVEL%
