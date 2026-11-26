@echo off
setlocal enabledelayedexpansion
REM run.bat TAG [jmh args...]   e.g.  run.bat bind BindBench
REM builds the shaded jar, runs with -prof gc, output in test-output\TAG.txt (+ TAG.json)
set "HERE=%~dp0"
set "TAG=%~1"
if "%TAG%"=="" set "TAG=run"
set "ARGS="
shift
:collect
if "%~1"=="" goto run
set "ARGS=!ARGS! %1"
shift
goto collect
:run
if not exist "%HERE%test-output" mkdir "%HERE%test-output"
call mvn -q -f "%HERE%pom.xml" -DskipTests package > "%HERE%test-output\build.txt" 2>&1
if errorlevel 1 ( type "%HERE%test-output\build.txt" & exit /b 1 )
"%JAVA_HOME%\bin\java" -version > "%HERE%test-output\%TAG%.txt" 2>&1
"%JAVA_HOME%\bin\java" -jar "%HERE%target\benchmarks.jar" -prof gc -rf json -rff "%HERE%test-output\%TAG%.json" !ARGS! >> "%HERE%test-output\%TAG%.txt" 2>&1
set "RC=!errorlevel!"
echo done. RC=!RC!  test-output\%TAG%.txt
if not "!RC!"=="0" exit /b !RC!
