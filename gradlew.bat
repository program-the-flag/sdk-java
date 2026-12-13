@echo off
setlocal
set "JAVA=java"
if defined JAVA_HOME set "JAVA=%JAVA_HOME%\bin\java.exe"
if "%~1"=="practice-match" if "%~2"=="" goto practice
if "%~1"=="play" goto play
"%JAVA%" -classpath "%~dp0gradle\wrapper\gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain %*
exit /b %errorlevel%
:play
"%JAVA%" "%~dp0scripts\Play.java" "%~dp0." %*
exit /b %errorlevel%
:practice
"%JAVA%" -classpath "%~dp0gradle\wrapper\gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain -q -p "%~dp0." installDist
if errorlevel 1 exit /b %errorlevel%
call "%~dp0build\install\ptf-practice-match\bin\ptf-practice-match.bat"
exit /b %errorlevel%
