@echo off
setlocal
if not exist "%~dp0rooot-tui\target\rooot-tui-0.0.1.jar" (
    echo TUI JAR not found. Run: mvn verify
    exit /b 1
)
rem Temporarily use UTF-8 and restore the previous console code page.
for /f "tokens=2 delims=:" %%a in ('chcp') do set "ROOOT_OLD_CODEPAGE=%%a"
chcp 65001 >nul
java -Dfile.encoding=UTF-8 -jar "%~dp0rooot-tui\target\rooot-tui-0.0.1.jar" %*
set "ROOOT_TUI_RESULT=%ERRORLEVEL%"
if defined ROOOT_OLD_CODEPAGE chcp %ROOOT_OLD_CODEPAGE% >nul
exit /b %ROOOT_TUI_RESULT%
