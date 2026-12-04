#!/usr/bin/env bash
# The shape comparison: the holder against every map a scope can bind into, at the same n, with the SAME cell shape.
#
# Why this exists. The n-series (ci/n-series.sh) gives the holder's own curve. A curve with no baseline says nothing
# about whether the holder is good - it only says what it costs. This runs the identical shape (holder prefilled to n,
# one op on a hit) against the three shapes a scope actually migrates into, so the columns are comparable.
#
#   phase2   the KV holder, bound, per-thread seqlock scan
#   linked   Collections.synchronizedMap( LinkedHashMap ) - the ArgumentImpl shape (StructImpl:111 + makeSynchronized)
#   regular  Collections.synchronizedMap( HashMap )        - the LocalImpl shape (TYPE_REGULAR)
#   chm      ConcurrentHashMapNullSupport                  - the alternative, no wrapper
#
# The hits use a FRESH Key instance per op (ScanBench.hit() builds one from a stored array), so the map arms pay
# hashCode() + bucket probe + equals, while the holder pays one cached h64 compare per slot. That is the real
# difference between the designs, not an artefact - a compiled page hands back the same instance, but a scope read
# from a cache miss does not, so the fresh-instance arm is the honest floor.
#
# Read as: the wall is where the holder stops winning. Below it the holder's O(n) scan beats a map's O(1) probe
# because n is small and the probe costs a hash; above it the map wins and the scan never will.
#
# MISS IS THE OTHER HALF, and `get` selects it. `scanMiss*`, `missBare*` and `missEmpty*` existed in the jar from the
# start and none of them was ever in this filter, so a miss against a populated holder, and a lookup against an EMPTY
# target, both had no capture. Empty is the shape a scope's first read happens in, and miss is the shape of
# `structKeyExists`/`IsDefined` and of `UndefinedImpl.get`'s cascade, which probes arguments on every unscoped name.
# `empty` is the ordinary path and it needs no `-p size` - the target is empty at every n.
#
#   ci/shapes.sh quick    # -f 1 -wi 2 -i 3 -w 300ms -r 300ms  (~4 min for the hit sweep)
#   ci/shapes.sh full     # -f 2 -wi 3 -i 5 -w 500ms -r 500ms
#   ci/shapes.sh ceiling  # -f 3 -wi 3 -i 5, hits and misses only, up to n=1000 - the phase-12 read-ceiling leg
#   ci/shapes.sh put      # quick, put cells only
#   ci/shapes.sh get      # quick, hit AND miss at every n
#   ci/shapes.sh miss     # quick, miss cells only
#   ci/shapes.sh empty    # quick, the empty-target cells, no size sweep

set -euo pipefail

MODE="${1:-quick}"
JAR="${JAR:-target/benchmarks.jar}"
# Two sweeps. BASE is the shape comparison as it has always run; CEILING is the phase-12 read-ceiling leg, which
# needs 512 and wants no write cells. SWEEP is honoured as an explicit override in both, so an env-supplied sweep
# still wins over either default.
BASE_SWEEP="${BASE_SWEEP:-13,30,50,64,128,256,500,1000}"
CEILING_SWEEP="${CEILING_SWEEP:-13,30,50,64,128,256,512,1000}"
SWEEP="${SWEEP:-}"
JVM_FLAGS="${JVM_FLAGS:-}"

GET='scan(Hit|Miss)(Phase2|Linked|Regular|Chm|Hm|Converted)$'
MISS='scanMiss(Phase2|Linked|Regular|Chm|Hm|Converted)$'
EMPTY='(miss(Bare|Empty(Phase2|Linked|Regular|Chm))|put(Bare|Empty(Phase2|Linked|Regular|Chm)))$'
PUT='put(Phase2|Linked|Regular|Chm)$'

case "$MODE" in
	quick) F=1; WI=2; I=3; W=300ms; R=300ms; CELLS="ScanBench.($GET|$PUT)" ;;
	full)  F=2; WI=3; I=5; W=500ms; R=500ms; CELLS="ScanBench.($GET|$PUT)" ;;
	# Reads only, at -f 3. Phase 12's cost question is whether a large-n read shape beats the scan, so this leg drops
	# the write cells and adds 512; both JDKs and hit AND miss are required, because a miss walks all n slots.
	ceiling) F=3; WI=3; I=5; W=500ms; R=500ms; CELLS="ScanBench.$GET" ;;
	put)   F=1; WI=2; I=3; W=300ms; R=300ms; CELLS="ScanBench.$PUT" ;;
	get)   F=1; WI=2; I=3; W=300ms; R=300ms; CELLS="ScanBench.$GET" ;;
	miss)  F=1; WI=2; I=3; W=300ms; R=300ms; CELLS="ScanBench.$MISS" ;;
	empty) F=1; WI=2; I=3; W=300ms; R=300ms; CELLS="ScanBench.$EMPTY"; NO_SIZE=1 ;;
	*)     echo "unknown mode '$MODE' (quick|full|ceiling|put|get|miss|empty)" >&2; exit 1 ;;
esac
SWEEP="${SWEEP:-$BASE_SWEEP}"

if [ ! -f "$JAR" ]; then
	echo "no $JAR - run 'mvn -B -q -DskipTests package' first" >&2
	exit 1
fi

echo "# ci/shapes.sh mode=$MODE"
echo "# host=$(uname -m) nproc=$(nproc 2>/dev/null || echo '?')"
echo "# java=$(java -version 2>&1 | head -1)"
echo "# vector_flags=$(java $JVM_FLAGS -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E '^( *)intx MaxVectorSize|^( *)bool UseSuperWord|^( *)intx UseAVX' | awk '{print $2 "=" $4}' | tr '\n' ' ')"
echo "# jvm_flags=${JVM_FLAGS:-<none>}"
echo "# sweep=${NO_SIZE:+<none: empty target>}${NO_SIZE:-$SWEEP}"
echo "# cells=$CELLS"
echo "# forks=$F warmup=$WI x $W, measure=$I x $R"
echo

if [ -n "${NO_SIZE:-}" ]; then
	java $JVM_FLAGS -jar "$JAR" "$CELLS" \
		-f "$F" -wi "$WI" -i "$I" -w "$W" -r "$R"
else
	java $JVM_FLAGS -jar "$JAR" "$CELLS" \
		-p "size=$SWEEP" \
		-f "$F" -wi "$WI" -i "$I" -w "$W" -r "$R"
fi
