@echo off
rem vulti-agent: Vulti for an AI agent on its own server (docs/REMOTE-AGENT.md).
setlocal
set "here=%~dp0.."
if "%JAVA%"=="" set "JAVA=%here%\runtime\bin\java.exe"
"%JAVA%" -Xmx256m %JAVA_OPTS% -cp "%here%\lib\*" com.vulti.desktop.agent.AgentMainKt %*
