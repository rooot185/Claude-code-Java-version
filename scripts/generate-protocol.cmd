@echo off
setlocal
pushd "%~dp0.."
call mvn -B -ntp -pl rooot-common -DskipTests test-compile org.codehaus.mojo:exec-maven-plugin:3.6.2:java -Dexec.mainClass=com.rooot.common.protocol.ProtocolDocGenerator -Dexec.classpathScope=test -Dexec.args=--write
set "ROOOT_RESULT=%ERRORLEVEL%"
popd
exit /b %ROOOT_RESULT%
