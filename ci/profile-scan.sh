#!/usr/bin/env bash
# Profile putScan vs putBlind at one occupancy, to explain WHY the scan degrades with n.
#
#   ci/profile-scan.sh [occupancy] [cell]
#   ci/profile-scan.sh 50
#   ci/profile-scan.sh 50 putScan
#
# The open question this exists for: `putScan`'s per-put cost grows 11.94 -> 16.64 ns (+39%)
# from n=13 to n=50 on arm64, and only 9.76 -> 11.74 (+20%) on x86, while `putBlind` is flat on
# both. Disabling SuperWord changes nothing, so it is NOT the vectorised scan. Something in the
# scalar compare loop in `put` scales worse on the narrow-vector, Neoverse-class core.
#
# Two profilers, in order, because they answer different halves:
#
#   perfasm  which instructions retire, and how many cycles each costs. Needs `perf` and
#            CAP_PERFMON. On a GitHub runner this usually works; if it does not, we say so
#            instead of silently producing a number with no explanation.
#   gc       allocation per op. The scan is allocation-free so this is the control: if alloc/op
#            moves between putScan and putBlind, the difference is not instruction count.
#
# Both are set up so the job does not go red on a profile failure - a missing perf is a gap in
# evidence, not a broken build.

set -uo pipefail

OCC="${1:-50}"
CELL="${2:-putScan}"
JAR="${JAR:-target/benchmarks.jar}"
SWEEP_DIR="${SWEEP_DIR:-profile}"

mkdir -p "$SWEEP_DIR"

JVM_FLAGS="${JVM_FLAGS:-}"

# Probe perf availability before asking JMH for perfasm, so the reason for a missing profile is
# printed rather than buried in a JMH warning.
have_perf=0
if command -v perf >/dev/null 2>&1; then
	if perf stat -e cycles true >/dev/null 2>&1; then
		have_perf=1
	else
		echo "::warning::perf exists but cannot count cycles (no CAP_PERFMON) - perfasm will be skipped"
	fi
else
	echo "::warning::perf is not installed - perfasm will be skipped. Install 'linux-tools-common linux-tools-generic'."
fi

echo "=== machine, so this profile can be compared later"
uname -m
nproc 2>/dev/null || true
java -version 2>&1 | head -2
java $JVM_FLAGS -XX:+PrintFlagsFinal -version 2>/dev/null \
	| grep -E '^( *)intx MaxVectorSize|^( *)bool UseSuperWord|^( *)intx UseAVX' || true
echo

# Short warmup: we want the compiled code, not a long average. The assembly is what carries the
# signal, and one measurement iteration at n=50 is thousands of scan iterations - plenty of
# samples for the hot loop to be the top frame.
COMMON=(-p "occupancy=$OCC" -f 1 -wi 2 -i 2 -w 300ms -r 300ms)

echo "=== gc profile (allocation per op - the control)"
echo "If alloc/op is the same for putScan and putBlind, the difference is instruction count and"
echo "the assembly below is where to look. If it differs, the scan is allocating and that is the story."
for c in putScan putBlind; do
	echo "--- $c"
	java $JVM_FLAGS -jar "$JAR" "SizingBench\.$c\$" "${COMMON[@]}" -prof gc 2>&1 \
		| grep -E 'SizingBench\.(putScan|putBlind)|gc\.alloc\.rate(\.norm)?' \
		| grep -v '^#' \
		| tee -a "$SWEEP_DIR/gc-$OCC.txt"
done
echo

if [ "$have_perf" -eq 1 ]; then
	echo "=== perfasm: $CELL at occupancy=$OCC"
	echo "The hot loop in SizingBench.${CELL} -> KeyValueArrHashed.put/putBlind is the target."
	echo "Reading it: look for the scan loop's compare and branch, and count the uops/iter. A"
	echo "Neoverse core issues fewer SIMD longs/cycle than AVX-512, so if the loop IS vectorised"
	echo "here that is the width effect. If it is scalar on both, width is not the explanation and"
	echo "the next suspect is branch behaviour or cache-line count in the hashes[] walk."
	java $JVM_FLAGS -jar "$JAR" "SizingBench\.$CELL\$" "${COMMON[@]}" \
		-prof perfasm:tooManyEvents=5000 2>&1 \
		| tee "$SWEEP_DIR/perfasm-$CELL-$OCC.txt"
else
	echo "=== perfasm SKIPPED (no usable perf) - see the warning above"
	echo "=== tree profile instead: where the time goes at frame granularity"
	for c in putScan putBlind; do
		echo "--- $c"
		java $JVM_FLAGS -jar "$JAR" "SizingBench\.$c\$" "${COMMON[@]}" \
			-prof stack 2>&1 | grep -A25 'Stack profiler' | head -30 \
			| tee -a "$SWEEP_DIR/stack-$OCC.txt"
	done
fi
