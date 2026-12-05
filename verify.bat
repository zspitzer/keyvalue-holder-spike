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
REM sharded gates rebuild one regex per shard, and only CI sets SHARDS>1 - so the sharded path is the
REM part of ci/gate.sh that nothing local has ever run. Prove the cell set before measuring anything.
REM stubs java, so this costs one benchmarks.jar -l and never starts a fork.
call bash ci/prove-sharding.sh > "%HERE%test-output\prove-sharding.txt" 2>&1
if errorlevel 1 ( type "%HERE%test-output\prove-sharding.txt" & exit /b 1 )
REM the five port:* gates are only coverage while IndexPort is the same algorithm as the shipped Index. A mirror that
REM drifts silently still reads as coverage, so this diffs the method bodies against a real checkout. SKIPs (exit 0)
REM when there is no core checkout, and says so.
call bash ci/mirror-drift.sh > "%HERE%test-output\mirror-drift.txt" 2>&1
if errorlevel 1 ( type "%HERE%test-output\mirror-drift.txt" & exit /b 1 )
"%JAVA_HOME%\bin\java" -cp "%HERE%target\benchmarks.jar" bench.Verify > "%HERE%test-output\verify.txt" 2>&1
set RC=%errorlevel%
type "%HERE%test-output\verify.txt"
echo done. RC=%RC%  test-output\verify.txt
