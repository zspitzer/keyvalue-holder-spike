#!/usr/bin/env bash
# The n-series: one ordinary put and one ordinary get against a holder that ALREADY holds n entries.
#
# Why these cells exist. Every fill cell builds the holder inside the op, so it prices construction and averages
# the scan over the n puts that populated it. That shape cannot show where the scan stops being flat, because at
# n it spends most of its time on the n/2 fill steps. These cells do the opposite: the holder is prefilled once
# per trial, and the op is ONE put or ONE get.
#
# What each pair answers:
#   getHitAtN / getHitAtNBound       what a lookup costs at n, and what publication adds to it
#   putHitAtN / putHitAtNBound       the duplicate scan at n (the put HITS, so no growth and no append)
#
# Expected curve: flat to n=64 (one block, one vector register - matchMask builds an n-long mask that SuperWord
# vectorises), then breaking, because the tail walk at i >= 64 is scalar and touches lines a hot table never
# needs. If it is NOT flat to 64 and does not break after it, the block story in the spec is wrong.
#
# NOT a blind-append measurement. putBlind has no hit variant: a blind append at n entries always appends, so it
# grows the holder and the cell would measure resize. Blind-vs-scan at large n is not a question anyone has.
#
#   ci/n-series.sh quick    # -f 1 -wi 2 -i 3 -w 300ms -r 300ms
#   ci/n-series.sh full     # -f 2 -wi 3 -i 5 -w 500ms -r 500ms
#
# Sweep is the scope range plus the beyond-a-block range. 0 has no probe (nothing to look up), so the hit cells
# report the construction floor there and nothing else - read n=0 as a control, not as a data point.

set -euo pipefail

MODE="${1:-quick}"
JAR="${JAR:-target/benchmarks.jar}"
SWEEP="${SWEEP:-0,13,50,100,250,500,1000}"
JVM_FLAGS="${JVM_FLAGS:-}"
CELLS='SizingBench.(getHitAtN|putHitAtN|getHitAtNBound|putHitAtNBound)$'

if [ ! -f "$JAR" ]; then
	echo "no $JAR - run 'mvn -B -q -DskipTests package' first" >&2
	exit 1
fi

case "$MODE" in
	quick) F=1; WI=2; I=3; W=300ms; R=300ms ;;
	full)  F=2; WI=3; I=5; W=500ms; R=500ms ;;
	*)     echo "unknown mode '$MODE' (quick|full)" >&2; exit 1 ;;
esac

echo "# ci/n-series.sh mode=$MODE"
echo "# host=$(uname -m) nproc=$(nproc 2>/dev/null || echo '?')"
echo "# java=$(java -version 2>&1 | head -1)"
echo "# vector_flags=$(java $JVM_FLAGS -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E '^( *)intx MaxVectorSize|^( *)bool UseSuperWord|^( *)intx UseAVX' | awk '{print $2 "=" $4}' | tr '\n' ' ')"
echo "# jvm_flags=${JVM_FLAGS:-<none>}"
echo "# sweep=$SWEEP"
echo "# cells=$CELLS"
echo "# forks=$F warmup=$WI x $W, measure=$I x $R"
echo

java $JVM_FLAGS -jar "$JAR" "$CELLS" \
	-p "occupancy=$SWEEP" \
	-f "$F" -wi "$WI" -i "$I" -w "$W" -r "$R"
