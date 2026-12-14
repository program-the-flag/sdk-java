@echo off
setlocal
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
for %%C in (play practice match tournament) do if "%~1"=="%%C" goto play
"%JAVA%" -classpath "%~dp0gradle\wrapper\gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain %*
exit /b %errorlevel%
:play
"%JAVA%" "%~dp0scripts\Play.java" "%~dp0." %*
exit /b %errorlevel%
