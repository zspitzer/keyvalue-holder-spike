@echo off
REM verify.bat   equivalence of plain vs published mode, positional invariant, tail order, conversion, reset, contention
set "HERE=%~dp0"
if not exist "%HERE%test-output" mkdir "%HERE%test-output"
call mvn -q -f "%HERE%pom.xml" -DskipTests package > "%HERE%test-output\build.txt" 2>&1
if errorlevel 1 ( type "%HERE%test-output\build.txt" & exit /b 1 )
REM the jcstress module recompiles ../src/main/java against the stress tests, so a model the verify gate accepts can still
REM break it. CI builds this and nothing local did, which is how a stale isBound() sat red behind a green verify.bat
call mvn -q -f "%HERE%jcstress\pom.xml" -DskipTests package > "%HERE%test-output\build-jcstress.txt" 2>&1
if errorlevel 1 ( type "%HERE%test-output\build-jcstress.txt" & exit /b 1 )
"%JAVA_HOME%\bin\java" -cp "%HERE%target\benchmarks.jar" bench.Verify > "%HERE%test-output\verify.txt" 2>&1
set RC=%errorlevel%
type "%HERE%test-output\verify.txt"
echo done. RC=%RC%  test-output\verify.txt
