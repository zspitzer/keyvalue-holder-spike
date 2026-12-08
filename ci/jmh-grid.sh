#!/usr/bin/env bash
# Run the phase 6 threshold sweep on this host and leave a capture the reporter can read.
#
#   ci/jmh-grid.sh quick    # -f 1 -wi 2 -i 3 -w 300ms -r 300ms  (~4 min)
#   ci/jmh-grid.sh full     # -f 1 -wi 3 -i 5 -w 500ms -r 500ms  (~9 min)
#
# The capture goes to stdout; redirect it. Nothing here interprets the numbers - that is
# ci/thresholds.awk's job.
#
# WHY THE CELL LIST IS THIS ONE:
#   putScan / putBlind        item 1, the crossovers
#   templateCopy              item 5, the n≈6 crossover
#   templateCopyWithBuild      the one-time build cost B, for the amortisation table
#   presizeExact              item 2, the control that must come back ~1.0 against putScan
#   presizedDirectFill        the LinkedHashMap arm, expected SLOWER, reported separately
#
# presizeExact is included because it was quoted in the spec (639.3 vs 633.9 at n=50) but is
# in NEITHER local capture - so on every host so far, the item 2 control has been unverifiable
# from the artifacts. It is a cheap cell and it closes that.
#
# NOT included, and why:
#   putBlindOnPooled, putBlindPooledNoToggle   Toggle answer is withdrawn (four runs straddling
#                                              zero). Re-measuring a withdrawn claim on a noisy
#                                              runner would manufacture a number, not settle one.
#   templateGet*Instance                       Model's Key.equals short-circuits on h64, so the
#                                              cells are flat by construction. Flat on ARM would
#                                              prove nothing about the real KeyImpl.
#
# WHY -f 1 unless you say otherwise: a second fork halves the bar but doubles the wall clock,
# and on a shared runner the between-fork spread is dominated by whatever else the host was
# doing, not by the JVM. Two forks of a noisy host is not two independent runs.

set -euo pipefail

MODE="${1:-quick}"
JAR="${JAR:-target/benchmarks.jar}"
SWEEP="${SWEEP:-0,4,6,8,10,12,13,50}"
# The *_Shipped cells size to ArgumentImpl.java:95's rule, not to the pair count, and are the
# baselines the spec should have been quoting all along. emptyArgScope* is the zero-parameter call
# (getZac), which pays the 8-slot floor on a pool miss and nothing on a pool hit.
#
# fnValues* is the commitReverse threshold - the dedupe fix's three arms (scan/blind/reverse).
# Carried so a grid dispatch has the crossover in the artifact. thresholds.awk does not report
# them yet; the raw grid.txt carries the ratios.
CELLS='SizingBench.(putScan|putBlind|templateCopy|templateCopyWithBuild|presizeExact|presizedDirectFill|presizeShipped|putBlindShipped|presizedDirectFillShipped|emptyArgScopeShipped|emptyArgScopeLazy|fnValuesScan|fnValuesBlind|fnValuesReverse)$'
# Extra JVM flags for the measurement fork. The SuperWord A/B uses JVM_FLAGS="-XX:-UseSuperWord".
JVM_FLAGS="${JVM_FLAGS:-}"

if [ ! -f "$JAR" ]; then
	echo "no $JAR - run 'mvn -B -q -DskipTests package' first" >&2
	exit 1
fi

case "$MODE" in
	quick) F=1; WI=2; I=3; W=300ms; R=300ms ;;
	full)  F=1; WI=3; I=5; W=500ms; R=500ms ;;
	*)     echo "unknown mode '$MODE' (quick|full)" >&2; exit 1 ;;
esac

# A short banner so the capture is self-describing when it turns up in an artifact months later
# and the workflow file has moved on.
echo "# ci/jmh-grid.sh mode=$MODE"
echo "# host=$(uname -m) nproc=$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo '?')"
echo "# java=$(java -version 2>&1 | head -1)"
# The vector width and SuperWord state are what the scan actually compiled to. Without this line a
# capture cannot be checked against another host later, and the n=50 arch difference is exactly the
# sort of result that needs it. Printed for the HOST runs - JVM_FLAGS, not the fork's - but
# UseSuperWord/MaxVectorSize are set host-wide by the java command line, so they match.
echo "# vector_flags=$(java $JVM_FLAGS -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E '^( *)intx MaxVectorSize|^( *)bool UseSuperWord|^( *)intx UseAVX|^( *)intx UseSSE' | awk '{print $2 "=" $4}' | tr '\n' ' ')"
echo "# jvm_flags=${JVM_FLAGS:-<none>}"
echo "# sweep=$SWEEP"
# The capacities the sizing cells actually allocate, for every occupancy in this sweep. shippedCapacity
# mirrors ArgumentImpl.java:95 by hand, so if Lucee changes the rule these numbers move without the
# cells changing. Recording them is what lets a capture be re-read against a later impl - the same
# reason the vector line above exists. A figure without its capacity is not re-checkable.
# bench.Capacities prints two lines (holder and arm-3 sidecar tables), and a newline inside a
# `key=value` banner would split it into a second, unparseable row - so they are joined with a
# separator and stay on one line.
echo "# capacities=$(java -cp "$JAR" bench.Capacities $SWEEP 2>/dev/null | tr '\n' ';' | sed 's/;$//' || echo 'unavailable - see SizingBench.shippedCapacity')"
echo "# cells=$CELLS"
echo "# forks=$F warmup=$WI x $W, measure=$I x $R"
echo
java $JVM_FLAGS -jar "$JAR" "$CELLS" \
	-p "occupancy=$SWEEP" \
	-f "$F" -wi "$WI" -i "$I" -w "$W" -r "$R"
