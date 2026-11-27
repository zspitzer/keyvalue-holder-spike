@echo off
setlocal enabledelayedexpansion
REM jcstress.bat TAG [jcstress args...]   e.g.  jcstress.bat stress-x86 -m stress
REM builds the shaded jcstress jar; -Dkv.novalidate=true is the negative control
set "HERE=%~dp0"
set "TAG=%~1"
if "%TAG%"=="" set "TAG=stress"
set "ARGS="
shift
:collect
if "%~1"=="" goto run
set "ARGS=!ARGS! %1"
shift
goto collect
:run
if not exist "%HERE%..\test-output" mkdir "%HERE%..\test-output"
call mvn -q -f "%HERE%pom.xml" -DskipTests package > "%HERE%..\test-output\jcstress-build.txt" 2>&1
if errorlevel 1 ( type "%HERE%..\test-output\jcstress-build.txt" & exit /b 1 )
"%JAVA_HOME%\bin\java" -version > "%HERE%..\test-output\%TAG%.txt" 2>&1
"%JAVA_HOME%\bin\java" -jar "%HERE%target\jcstress.jar" -m stress -res "%HERE%..\test-output\%TAG%" !ARGS! >> "%HERE%..\test-output\%TAG%.txt" 2>&1
set "RC=!errorlevel!"
findstr /m /c:"No matching tests" "%HERE%..\test-output\%TAG%.txt" >nul 2>&1 && ( echo FATAL: jcstress matched no tests. & exit /b 1 )
findstr /m /c:"Overall" "%HERE%..\test-output\%TAG%.txt" >nul 2>&1 || ( echo FATAL: jcstress reported no results. & exit /b 1 )
if not "!RC!"=="0" exit /b !RC!
echo done. RC=!RC!  test-output\%TAG%.txt
