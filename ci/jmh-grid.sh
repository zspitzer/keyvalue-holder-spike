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
CELLS='SizingBench.(putScan|putBlind|templateCopy|templateCopyWithBuild|presizeExact|presizedDirectFill)$'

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
echo "# host=$(uname -m) nproc=$(nproc 2>/dev/null || echo '?')"
echo "# java=$(java -version 2>&1 | head -1)"
echo "# sweep=$SWEEP"
echo "# cells=$CELLS"
echo "# forks=$F warmup=$WI x $W, measure=$I x $R"
echo

java -jar "$JAR" "$CELLS" \
	-p "occupancy=$SWEEP" \
	-f "$F" -wi "$WI" -i "$I" -w "$W" -r "$R"
