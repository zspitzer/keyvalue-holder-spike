#!/usr/bin/env bash
# The gate runner: one cell set, fixed flags, a host header, and a baseline to diff against.
#
# Why this exists rather than typing `java -jar target/benchmarks.jar ...` each time. A phase like 6 re-runs the same
# cells over and over - before a change, after a change, again on another host. Every hand-typed run drifts: fork
# count, iteration count, the size sweep, and the cell filter all change between runs, and then two captures are not
# the same measurement. The doc's rule is "same cells, same host, same session"; this makes that mechanical instead
# of remembered.
#
# Two arms, deliberately different costs:
#
#   ci/gate.sh smoke     -f 1 -wi 2 -i 3   (~40s)  direction only. Tells you which way a change moved, not how far.
#   ci/gate.sh gate      -f 3 -wi 3 -i 8   (~7 min) a decision. Run this when a conclusion hangs on the numbers.
#
# Run `smoke` repeatedly while iterating. Run `gate` once per decision. Never make a decision from `smoke`.
#
# The header is not decoration. `Machine.java` says a capture with no vector line cannot be checked against another
# host later, and the laptop captures in test-output/analysis/ have none - which is why the desktop re-run of the
# stride-2 gate cannot be compared against them as they stand. The header pins the vector width, SuperWord, and
# ArrayOperationPartialInlineSize, because the latter is a JVM flag this phase tests rather than a code change.
#
# Baselines live beside the capture. `gate` writes analysis/<name>.txt and keeps analysis/<name>-baseline.txt as the
# copy of the last accepted numbers, so "before/after" is a diff of two files rather than re-reading a 36KB capture.
#
#   ci/gate.sh smoke                 # smoke on the default cell set
#   ci/gate.sh gate                  # gate on the default cell set
#   ci/gate.sh gate stride2          # the item 5 layout gate
#   ci/gate.sh baseline stride2      # copy the current capture into the baseline
#   JMH_FLAGS=-XX:ArrayOperationPartialInlineSize=64 ci/gate.sh gate stride2
#   KNOBS='-Dkv.plainHolds=true -Dkv.noCas=true' ci/gate.sh gate overwrite   # measure a knob shape, not the shipped one
#   ci/gate.sh gate delete           # the delete baseline, and the A/B c3 gets priced against
#   ci/gate.sh gate empty            # the empty-scope read: c5's miss and keys() cells
#   ci/gate.sh gate keys             # c7: keys() vs keys( dst ) - the alloc.rate.norm row is the answer
#   TAG=desktop-stride2 ci/gate.sh gate stride2

set -euo pipefail

ARM="${1:-gate}"
GATE="${2:-stride2}"
JAR="${JAR:-target/benchmarks.jar}"
TAG_SRC="${TAG:-}"
OUT="${OUT:-test-output/analysis}"
# KNOBS is the model's sysprop axis (-Dkv.plainHolds / -Dkv.noCas), kept separate from JMH_FLAGS
# so a JVM-flag probe and a code-shape A/B stay distinguishable in the capture header.
JVM_FLAGS="${JMH_FLAGS:-} ${KNOBS:-}"

case "$ARM" in
	smoke)   F=1; WI=2; I=3; W=300ms; R=300ms ;;
	gate)    F="${F:-3}"; WI="${WI:-3}"; I="${I:-8}"; W="${W:-500ms}"; R="${R:-500ms}" ;;
	# the baseline arm copies an accepted capture into the baseline file and runs no JMH
	baseline) OUT_COPY=1 ;;
	*) echo "unknown arm '$ARM' (smoke|gate|baseline)" >&2; exit 1 ;;
esac

# The cell sets. Each is one question, and the filter is positional: JMH takes the regex as an argument, not as
# `-re`/`-regex`, and neither exists. A filter typed through cmd.exe also splits on the `|`, so this runs java from
# bash directly.
case "$GATE" in
	stride2) CELLS='ShapeBench\.(getHitHolderBare|getHitHolderSameInstance|getHitStride2Distinct|getHitStride2Same|getMissStride2)$'; SWEEP=5,8,13,30,50 ;;
	mask)    CELLS='ShapeBench\.(getHitHolderBare)$'; SWEEP=5,8,13,30,50 ;;
	# Full seven-column grid, one operation per cell. `Chm` is MapArr's Shape.CHM - the only column with no wrapper.
	overwrite) CELLS='ShapeBench\.putOverwrite(HolderBound|HolderBare|Hm|HmSync|Lhm|LhmSync|Chm)$'; SWEEP=5,8,13,30,50 ;;
	miss)    CELLS='ShapeBench\.getMiss(HolderBound|HolderBare|Hm|HmSync|Lhm|LhmSync|Chm)$'; SWEEP=5,8,13,30,50 ;;
	# n=100 is the first size past matchMask's 64-slot window, so it is the only sweep point that prices the
	# mask's tail loop. r26-r28 (5..50) never measured that cost.
	shape)   CELLS='ShapeBench\.getHit(HolderBound|HolderBare|Hm|HmSync|Lhm|LhmSync|Chm)$'; SWEEP=5,8,13,30,50,100 ;;
	# Population: build a target from nothing, then fill it with n entries. One build per invocation, so the ns
	# is the whole construction. The lazy and refill legs are separate legs because they answer different
	# questions: the lazy pair asks what presizing is worth, the refill pair asks whether pooling a scope pays.
	populate)     CELLS='PopulateBench\.populate(HolderBare|HolderBound|Hm|HmSync|Lhm|LhmSync|Chm)$'; SWEEP=5,8,13,30,50,100 ;;
	populateLazy) CELLS='PopulateBench\.populateLazy(HolderBare|Hm)$'; SWEEP=5,8,13,30,50,100 ;;
	# Phase 9: fill a target the caller has sized to fit. Every column here is presized by the quantity the fill
	# knows, not by the read bench's `size + 16`, so `exact` is finally comparable with `Hm` in the same capture.
	# `bulk` only earns a port if it beats `exactBlind`, and `templateCopy` is the only place the 20% / 38% / 2.2x
	# claim gets stated against a presized map.
	populatePresize) CELLS='PopulateBench\.populate(HolderExact|HolderExactBlind|HolderStripped|HolderExactToggled|HolderEnsure|HolderBulk|ValidatedScan|ValidatedTable|TemplateCopy)$'; SWEEP=5,8,13,30,50,100 ;;
	# The thesis leg: the two holder fills that could ship, beside the two presized maps phase 10 would replace.
	# Same capture, so the holder-vs-map ratio survives a move between hosts - `populatePresize` cannot answer it,
	# because it has no map columns.
	# `TemplateCopy` is here because it is the arm the thesis is stated against, and it exists nowhere else
	# beside a map column: `populatePresize` has `templateCopy` and no map, this gate has the maps. Without
	# it in the same capture, `bulk` vs `templateCopy` against a presized map cannot be computed at all.
	populateThesis) CELLS='PopulateBench\.populate(HolderExact|HolderExactBlind|HolderBulk|ValidatedScan|ValidatedTable|TemplateCopy|Hm|Lhm)$'; SWEEP=5,8,13,30,50,100 ;;
	# `refill` is a pooling question, not a prefill one. `refillHm` / `refillChm` are cost controls, not pooling
	# claims: built at trial, emptied inside the op, so the delta against `populate` is the allocation.
	refill)       CELLS='PopulateBench\.(refill(HolderBare|Lhm|Hm|Chm)|populateHolderCursor)$'; SWEEP=5,8,13,30,50,100 ;;
	# Bound-path mask-vs-scan A/B: hits and misses at n=100, where matchMask's 64-slot window runs out.
	# LhmSync rides along as the control, and misses matter because a word-wise hash compare is exactly
	# what makes a miss cheap at large n.
	bound100) CELLS='ShapeBench\.get(Hit|Miss)(HolderBound|LhmSync)$'; SWEEP=13,30,50,100 ;;
	converted) CELLS='ShapeBench\.(getHitHolderConverted|getHitHmSync|getHitLhmSync|getMissHolderConverted|getMissHmSync|getMissLhmSync)$'; SWEEP=5,8,13,30,50 ;;
	# The delete baseline c3 is proposed against. Every arm deletes a present key and re-adds it, so the occupancy
	# stays fixed and the shift cost is what moves between two captures of the same cell.
	delete)  CELLS='ShapeBench\.delete(HolderBound|HolderBare|Hm|HmSync|Lhm|LhmSync|Chm)$'; SWEEP=5,8,13,18,22,26,30,50,100 ;;

	# c5's target: the read on a scope with nothing in it. `size` is irrelevant here - the read targets are
	# trial-scoped and never written - so one sweep point is enough and keeps the leg short.
	empty)   CELLS='ScanBench\.(missBare|missReadHolder|keysEmptyBound|keysEmptyBare)$'; SWEEP=13 ;;
	# c7's target: keys() against keys( dst ). The alloc.rate.norm row is the verdict, not the ns column - keys()
	# builds a Key[n] per call and keys( dst ) must build nothing when the caller's buffer is big enough.
	# keysDstTooSmall is the control for that claim: the same method on a buffer it cannot reuse, which must pay
	# the allocation again. Keys are trial-scoped and the holder is never written, so `size` sweeps the occupancy
	# the walk actually sees.
	keys)    CELLS='ScanBench\.(keysBound|keysDstBound|keysDstTooSmall|keysEmptyBound|keysEmptyBare)$'; SWEEP=13,30,50 ;;
	# Phase 12 arm 3, branch leg. `armNull` and `phase2` are the same holder with and without the field, so the
	# Phase 12 arm 3, branch leg. `armNull` is the reference class plus the pointer field, read through `get()` so
	# the delta against `phase2` is the field and not a second method body; `armMixed` alternates the two shapes in
	# one fork, which is the only cell that prices the deopted branch. Hits and misses both, and the sweep carries
	# every size the port decision reads: 5 and 13 are the hot path, 50 is where the arm's margin opens up.
	# Sharding walks the alternation at paren depth 0, so these are flat lists: a nested group makes every shard
	# carry the rest of the set, which costs wall time without changing the cell set the proof checks.
	indexBranch) CELLS='ScanBench\.(scanHitArmLive|scanMissArmLive|scanHitArmNull|scanMissArmNull|scanHitArmMixed|scanMissArmMixed|scanHitPhase2|scanMissPhase2)$'; SWEEP=5,13,50,64,256,1000 ;;
	# Leg B's read, beside both baselines in one capture: the always-on floor index against the scan and against
	# the bare sidecar, so the branch cost and the probe cost are read off the same run.
	indexFloor)  CELLS='ScanBench\.(scanHitArmFloor|scanMissArmFloor|scanHitPhase2|scanMissPhase2|scanHitSidecar|scanMissSidecar)$'; SWEEP=5,13,50 ;;
	# Construction. The crossover the phase-12 spec needs is here rather than in the read gate: `refillHolderBare`
	# (recycled target, ordinary puts) against `populateHolderCursor` (recycled target, cursor fill) is the point
	# where batch prefill stops paying, and the floor columns price what leg B trades the branch for.
	indexBuild) CELLS='PopulateBench\.(populate(HolderCursor|HolderCold|CursorSidecar|CursorSidecarInterleaved|FloorSidecarInterleaved)|refill(HolderBare|CursorSidecar|CursorSidecarInterleaved|CursorSidecarInterleavedPublishing|FloorSidecarInterleaved))$'; SWEEP=5,8,13,30,50,100 ;;
	# Deletes. `deleteReinsertShuffled` is the honest one - the sequential cursor lets the predictor fold the
	# probe. `removePhase2` rides along as today's cost, and the half-dead reads are the degradation a delete-heavy
	# scope lives with.
	indexDelete) CELLS='ScanBench\.(deleteReinsertSidecar|deleteReinsertShuffled|scanHalfDeadAlive|scanHalfDeadGone|scanMissSidecar|removePhase2)$'; SWEEP=50,128,512,1000 ;;
	# The arm shapes with bind() never called, so getArm() takes its unbound branch - no EPOCH load, no acquireFence.
	# Every arm number this phase has produced is a seqlock number; Phase 9's census says the hot scopes are unbound,
	# so the INDEX_THRESHOLD decision has to come from here. scanHit/scanMissPhase2Unbound is the baseline the delta is
	# drawn against, not scanHitPhase2. Flat alternation on purpose - the shard splitter cuts at the first
	# paren group and shards only what is inside it, so a two-group filter slices to 2 cells and shards 2..N
	# never launch (r64). Listing every cell keeps the width at 6 and lets SHARDS=4 use all four files.
	# 16 and 20 are in the sweep because INDEX_THRESHOLD has to choose between them and neither was
	# covered: the hit path is a wash at 13 (+0.03 through the holder) and they are the two candidate
	# cut-offs. 8 is the capacityFor band edge (16 -> 32 slots). This gate is now INDEX_THRESHOLD's read
	# half as well as legs A/B, so its sweep is the union of both questions rather than the old 5/13/50/100.
	indexRead) CELLS='ScanBench\.(scanHitPhase2Unbound|scanMissPhase2Unbound|scanHitArmLiveUnbound|scanMissArmLiveUnbound|scanHitArmFloorUnbound|scanMissArmFloorUnbound)$'; SWEEP=5,8,13,16,20,50,100 ;;
	# INDEX_THRESHOLD's allocation half. `holder` and `sidecar` are the two columns, so `sidecar - holder`
	# at each n IS the bytes the threshold trades against. The sweep carries the band boundaries
	# capacityFor actually steps on (8/16/32 -> 16/32/64 slots), not the ones a hand table guessed:
	# 3,5 price the 16-slot band, 13 the 32-slot, 30 the 64-slot. The ns columns are noise here - read
	# `gc.alloc.rate.norm` off the -prof gc blocks, which is the answer, not the timing.
	footprint) CELLS='FootprintBench\.(holder|sidecar)$'; SWEEP=3,5,8,13,16,20,30,50 ;;


	*) echo "unknown gate '$GATE' (stride2|mask|miss|overwrite|shape|bound100|converted|delete|empty|keys|populate|populateLazy|populatePresize|populateThesis|refill|indexBranch|indexFloor|indexBuild|indexRead|indexDelete|footprint)" >&2; exit 1 ;;
esac

if [ ! -f "$JAR" ]; then
	echo "no $JAR - run 'mvn -B -q -DskipTests package' first" >&2
	exit 1
fi

mkdir -p "$OUT"

if [ "${OUT_COPY:-}" = 1 ]; then
	# the baseline is a copy of the last accepted gate capture, not of an arm named `baseline`
	src="$OUT/${TAG_SRC:-$GATE-gate}.txt"
	[ -f "$src" ] || { echo "no capture at $src" >&2; exit 1; }
	cp "$src" "$OUT/$GATE-baseline.txt"
	echo "baseline: $OUT/$GATE-baseline.txt"
	exit 0
fi

# Pre-flight. Every check here is cheaper than the run it protects: `-l` starts one JVM for 0.2s and lists every
# benchmark without executing any, so a cell name that matches nothing is caught before a single fork. Without
# this the first symptom is a capture with no rows (r51) or a grid that short-counts after seven minutes of JMH
# (r68) - and neither names the typo. Fail early, and say which cell is wrong.
#
# BENCH_LIST lets a caller supply the listing instead of having gate.sh shell out for it. `ci/prove-sharding.sh`
# stubs `java` to capture the filter each shard builds and never really runs JMH, so a gate.sh that insisted on
# `java -l` would die under the stub and every shard would look unparseable - which is exactly what r69's verify
# legs reported. The stub's caller already holds the real listing, so it passes it in.
[ -r "$JAR" ] || { echo "::error::no benchmarks jar at $JAR - build it first (mvn package)" >&2; exit 1; }

if [ -n "${BENCH_LIST:-}" ] && [ -s "$BENCH_LIST" ]; then
	: # caller supplied it and owns its cleanup
else
	BENCH_LIST=$( mktemp )
	trap 'rm -f "$BENCH_LIST"' EXIT
	if ! java -jar "$JAR" -l > "$BENCH_LIST" 2>&1; then
		echo "::error::$JAR -l failed - the jar is built but not loadable" >&2
		sed -n '1,10p' "$BENCH_LIST" >&2
		exit 1
	fi
fi
# `-l` prints `bench.<Class>.<method>` lines, so each alternation member is tested exactly the way JMH's own filter
# would before any fork happens. Report only the members that matched nothing - a whole-class dump buries the one
# name that is wrong, which is the failure this replaces.
check_cells_exist() {
	local missing=0 member
	while IFS= read -r member; do
		[ -n "$member" ] || continue
		if ! grep -qE "^bench\..*${member}" "$BENCH_LIST"; then
			echo "::error::no benchmark matches '$member' in $JAR" >&2
			missing=1
		fi
	done < <( tr '(' '\n' <<<"${CELLS}" | tr '|' '\n' | tr -d ')$' | grep -v '^$' | tail -n +2 )
	if [ "$missing" = 1 ]; then
		echo "::error::cells=$CELLS" >&2
		echo "::error::available $PREFIX_CLASS benchmarks:" >&2
		grep -E "^bench\.${PREFIX_CLASS}\." "$BENCH_LIST" | sed 's/^bench\./::error::  /' >&2 || true
		exit 1
	fi
}
PREFIX_CLASS="${CELLS%%\\.*}"
if ! grep -qE "^bench\.${CELLS}" "$BENCH_LIST"; then
	check_cells_exist
fi

TAG="${TAG_SRC:-$GATE-$ARM}"
CAPTURE="$OUT/$TAG.txt"
{
	echo "# ci/gate.sh arm=$ARM gate=$GATE"
	echo "# round=${ROUND:-<unset>}"
	echo "# host=$(uname -m) nproc=$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo '?')"
	echo "# java=$(java -version 2>&1 | head -1)"
	echo "# cpu=$(grep -m1 'model name' /proc/cpuinfo 2>/dev/null | cut -d: -f2 | tr -s ' ' || sysctl -n machdep.cpu.brand_string 2>/dev/null || echo '?')"
	echo "# vector_flags=$(java $JVM_FLAGS -XX:+UnlockDiagnosticVMOptions -XX:+PrintFlagsFinal -version 2>/dev/null | grep -E '^( *)intx MaxVectorSize|^( *)bool UseSuperWord|^( *)int UseAVX|^( *)intx ArrayOperationPartialInlineSize' | awk '{print $2 "=" $4}' | tr '\n' ' ')"
	echo "# jvm_flags=${JVM_FLAGS:-<none>}"
	echo "# knobs=${KNOBS:-<none>}"
	echo "# sweep=$SWEEP"
	echo "# cells=$CELLS"
	echo "# shards=${SHARDS:-1}"
	echo "# forks=$F warmup=$WI x $W, measure=$I x $R"
	echo
} | tee "$CAPTURE"

# Sharding. A gate is bounded by cell count x iterations x fork startup, not by cores - JMH runs cells one after
# another, single-threaded. `SHARDS=N` splits the alternation into N concurrent java invocations, which cuts wall
# time roughly N-fold on a box with cores to spare. These cells are Scope.Thread and single-threaded, so shards do
# not contend with each other; they do share memory bandwidth, so a sharded capture is only comparable to another
# sharded capture. The invariant is matched conditions, not a quiet box: a Lucee server is never quiet, and two
# competing measurement JVMs inflate both arms and can invert a small delta. Shard both arms the same way, or
# neither, and read the delta rather than the absolute.
SHARDS="${SHARDS:-1}"
# Everything before the first '(' - the class prefix, and for a gate like `shape` the shared method
# prefix too. A shard rebuilds its pattern from this plus its slice of the alternation plus whatever
# follows the first group, which for `bound100` is `(HolderBound|LhmSync)$` - that trailing group is
# what pins the arms apart, so dropping it makes every shard measure the whole set.
PREFIX="${CELLS%%\(*}"

# Split an alternation on '|' at paren depth 0 only. Trimming the regex instead (`${CELLS#*\(}` plus
# `%\)*`) assumes exactly one group, and `refill` has two: `PopulateBench\.(refill(a|b)|c)$`. That
# gave the shard list a stray ')' on `Chm)` and an unclosed group on `refill(a`, so shard0 died on
# PatternSyntaxException and shard1 on an unmatched ')'. Nested groups have to be walked, not cut.
split_alt() {
	local s="$1" depth=0 part="" out=()
	for (( i=0; i<${#s}; i++ )); do
		case "${s:i:1}" in
			'(' ) depth=$(( depth+1 )); part="${part}(" ;;
			')' ) depth=$(( depth-1 )); part="${part})" ;;
			'|') if (( depth == 0 )); then out+=( "$part" ); part=""; else part="${part}|"; fi ;;
			*) part="${part}${s:i:1}" ;;
		esac
	done
	[ -n "$part" ] && out+=( "$part" )
	printf '%s\n' "${out[@]+"${out[@]}"}"
}

if [ "$SHARDS" -gt 1 ]; then
	# Slice the alternation at depth 0 and keep the suffix. Drop the prefix instead of the suffix and
	# every shard asks JMH for methods that do not exist, which JMH reports into the shard file rather
	# than on stdout, so a sharded run fails quietly while an unsharded one runs fine.
	TAIL="${CELLS#*\(}"      # everything after the first '(' of the alternation group
	DEPTH=0
	CUT=0
	for (( i=0; i<${#TAIL}; i++ )); do
		case "${TAIL:i:1}" in
			'(' ) DEPTH=$(( DEPTH+1 )) ;;
			')' ) if (( DEPTH == 0 )); then CUT=$i; break; fi; DEPTH=$(( DEPTH-1 )) ;;
		esac
	done
	INNER="${TAIL:0:CUT}"
	REST="${TAIL:CUT+1}"
	CELL_ARR=()
	while IFS= read -r cell; do CELL_ARR+=( "$cell" ); done < <(split_alt "$INNER")
	GROUP=$(( ( ${#CELL_ARR[@]} + SHARDS - 1 ) / SHARDS ))
	PIDS=()
	for (( i=0; i<SHARDS; i++ )) do
		PART=""
		for (( j=i*GROUP; j<(i+1)*GROUP && j<${#CELL_ARR[@]}; j++ )) do
			PART="${PART:+$PART|}${CELL_ARR[$j]}"
			done
		[ -n "$PART" ] || continue
		# concurrent JMH instances refuse each other's lock file by default
		java $JVM_FLAGS -Djmh.ignoreLock=true -jar "$JAR" "$PREFIX($PART)$REST" \
			-p "size=$SWEEP" -f "$F" -wi "$WI" -i "$I" -w "$W" -r "$R" \
			-prof gc -rf json -rff "$OUT/$TAG-shard$i.json" > "$OUT/$TAG-shard$i.txt" 2>&1 &
		PIDS+=( $! )
	done
	RC=0
	for pid in "${PIDS[@]}"; do
		wait "$pid" || RC=$?
	done
	for (( i=0; i<SHARDS; i++ )) do
		[ -f "$OUT/$TAG-shard$i.txt" ] || continue
		echo "# --- shard $i ---" >> "$CAPTURE"
		grep -v '^# ' "$OUT/$TAG-shard$i.txt" >> "$CAPTURE"
	done
else
	# verify.bat runs JMH too and leaves jmh.lock behind, which the unsharded branch refused
	java $JVM_FLAGS -Djmh.ignoreLock=true -jar "$JAR" "$CELLS" \
		-p "size=$SWEEP" \
		-f "$F" -wi "$WI" -i "$I" -w "$W" -r "$R" \
		-prof gc -rf json -rff "$OUT/$TAG.json" >> "$CAPTURE" 2>&1 || RC=$?
fi
RC=${RC:-0}
# A clean exit code is not evidence that anything was measured: a filter matching nothing leaves an
# empty capture, and JMH's "No matching benchmarks" goes into the shard files, not onto stdout. A
# gate that measured nothing has to say so, the same way ci/jcstress.sh asserts the arm count.
if ! grep -q 'bench\.' "$CAPTURE"; then
	echo "::error::capture $CAPTURE has zero benchmark rows - the filter matched nothing"
	echo "::error::cells=$CELLS  prefix=$PREFIX  shards=$SHARDS"
	exit 1
fi
#
# A count above zero is not enough either. r51's branch leg exited 0 with every n=5 and n=13 cell dead in
# @Setup, and the only visible trace was eight stack traces buried in 105KB of capture - so the two rows the
# port decision rested on did not exist while the leg reported success. JMH survives a failed setup method,
# so `RC` never sees it. Assert the grid: one row per requested cell x sweep point.
#
# The expected count comes from the cell set that was *asked for*, never from the capture. Counting the
# cell names the capture produced makes the check tautological - a cell that dies at every size vanishes
# from both sides of the comparison and the grid still balances (measured, not assumed: a capture with one
# cell stripped of two of its four sizes passed the first cut of this guard). So the expected set is
# `$CELLS` un-parenthesised into names, or, for a shard, that shard's own slice of the alternation - which
# is why this walks the same split the shard launcher walked, not the plain regex.
SWEEP_N=$( tr ',' '\n' <<<"$SWEEP" | grep -c . )

# `split_alt` is defined above for the shard launcher and is reused here: it prints the `|`-separated
# alternatives of a regex's first group at paren depth 0, leaving nested groups intact.


# `count_cells <regex>` prints how many benchmarks a cell set asks for. Walks the top-level alternation, then
# multiplies through every nested group, because a gate's set is a product, not a list:
# `PopulateBench\.(populate(a|b)|refill(c|d))$` asks for four cells even though the top level splits into two.
# Only plain alternation groups occur in this file - no optional, counted or character-class groups - so the
# cross product is the whole grammar. Everything up to the first `(` is class prefix, everything from the
# matching `)` onward is suffix, and neither contributes.
count_cells() {
	# Everything up to the first '(' is the class prefix, from its matching ')' is the suffix; neither counts.
	# Walk that group, splitting at depth-0 '|' and recursing into any alternative that still nests.
	local re="$1" i=0 d=0 inner n=${#1}
	while (( i < n )) && [ "${re:i:1}" != '(' ]; do (( i++ )); done
	if (( i >= n )); then echo 1; return; fi
	(( i++ ))
	local start=$i
	while (( i < n )); do
		case "${re:i:1}" in
			'(' ) (( d++ )) ;;
			')' ) if (( d > 0 )); then (( d-- )); else break; fi ;;
		esac
		(( i++ ))
	done
	inner="${re:start:i-start}"
	local total=0 depth=0 p="" c
	for (( j=0; j<${#inner}; j++ )); do
		c="${inner:j:1}"
		case "$c" in
			'(' ) (( depth++ )); p="$p$c" ;;
			')' ) (( depth-- )); p="$p$c" ;;
			'|' ) if (( depth == 0 )); then total=$(( total + $( count_cells "$p" ) )); p=""; else p="$p$c"; fi ;;
			* ) p="$p$c" ;;
		esac
	done
	[ -n "$p" ] && total=$(( total + $( count_cells "$p" ) ))
	echo "$total"
}

GRID_OK=1
expected_rows() {  # $1 = the regex a given java invocation actually ran
	local want; want=$( count_cells "$1" )
	echo $(( want * SWEEP_N ))
}

# `measured_rows <file>` prints how many distinct (cell, size) result rows a capture holds. The text format does
# not put a row on one line: `size` arrives in the `# Parameters:` block above a cell, the name arrives in
# `Result "bench.<Class>.<method>":`, and the score lands on the line after it. So this is a state machine over
# three lines, not a regex over one. Only primary results count - every primary is followed by its own
# `Secondary result "...:gc.alloc.rate"` family, and those reuse the same name with a `:` suffix.
#
# The class alternation is what decides a row exists. Add a bench class here when a gate points at it:
# `FootprintBench` and `ShapeBench` rows were invisible to it until r66/r68 failed legs on a 0-row grid.
# `measured_pairs <file>` prints one `cell size` line per primary result row, sorted and deduped. This is the
# single parser: `measured_rows` counts it, and the grid failure names the rows it is missing against the cell
# list and sweep. `size` is taken from the `# Parameters:` block that precedes a cell, because the text format
# prints it there - not on the result line, where an earlier version of this function looked in vain and so
# counted zero rows for every gate on every bench class.
measured_pairs() {
	awk '
		/^# Parameters: / {
			if ( match( $0, /size = [0-9]+/ ) ) sz = substr( $0, RSTART+7, RLENGTH-7 )
			next
		}
		/^Result "bench\./ {
			name = $0
			sub( /^Result "bench\./, "", name )
			sub( /":$/, "", name )
			got = 1
			next
		}
		/^Secondary result / { got = 0; next }
		/^[ \t]+[0-9.]+ / {
			if ( got && name ~ /^(ShapeBench|PopulateBench|ScanBench|FootprintBench)\.[a-zA-Z0-9_]+$/ ) {
				print name, sz
				got = 0
			}
			next
		}
	' "$1" | grep -v ' $' | sort -u
}

# `measured_rows <file>` prints how many distinct (cell, size) rows the capture holds.
measured_rows() {
	measured_pairs "$1" | grep -c . || true
}

if [ "$SHARDS" -gt 1 ]; then
	# a shard only ran its slice, so its expected count is that slice's width - recomputed the same way
	# the launcher sliced it, from the same INNER split. A short capture here means a cell died in @Setup.
	for (( i=0; i<SHARDS; i++ )) do
		part="$OUT/$TAG-shard$i.txt"
		# The launcher skips a shard whose slice is empty (`[ -n "$PART" ] || continue`), which happens
		# whenever ceil(cells/SHARDS)*(SHARDS-1) >= cells - 6 cells at SHARDS=4 leaves shard3 nothing. That
		# is a skipped shard, not a dead one, so compute the width first and only demand a file when it ran.
		sliced=$(( ${#CELL_ARR[@]} < (i+1)*GROUP ? ${#CELL_ARR[@]} : (i+1)*GROUP ))
		sliced=$(( sliced - i*GROUP ))
		[ "$sliced" -gt 0 ] || continue
		[ -f "$part" ] || { echo "::error::shard $i produced no file at all (slice of $sliced cells)"; GRID_OK=0; continue; }
		got=$( measured_rows "$part" )
		# GROUP is the slice size, so want is this shard's share of the sweep, recomputed from the same
		# CELL_ARR/GROUP the launcher built rather than guessed.
		want=$(( sliced * SWEEP_N ))
		if [ "$got" -lt "$want" ]; then
			echo "::error::$part measured $got cell/size rows, expected $want ($sliced cells x $SWEEP_N sizes)"
			GRID_OK=0
		fi
	done
else
	want=$( expected_rows "$CELLS" )
	got=$( measured_rows "$CAPTURE" )
	if [ "$got" -lt "$want" ]; then
		echo "::error::$CAPTURE measured $got cell/size rows, expected $want ($(( want / SWEEP_N )) cells x $SWEEP_N sizes)"
		GRID_OK=0
	fi
fi
if [ "$GRID_OK" = 0 ]; then
	# Sharded failures are named per shard above; the whole-capture diagnosis only fits the single-capture path.
	if [ "$SHARDS" -eq 1 ]; then
		# The count says something is missing, not what. Every (cell, size) the sweep asked for should be a row in
		# the capture; name the ones that are not, so a dead @Setup points at its own cell instead of leaving a
		# short grid to decode.
		PRESENT=$( measured_pairs "$CAPTURE" )
		for cell in $( grep -E "^bench\.${CELLS}" "$BENCH_LIST" | sed 's/^bench\.//' ); do
			for size in $( tr ',' ' ' <<<"$SWEEP" ); do
				grep -qx "$cell $size" <<<"$PRESENT" || echo "::error::missing row: $cell size=$size"
			done
		done
	fi
	# Two different failures share "the capture is short": a cell died in @Setup (everything else ran), and the
	# process was killed mid-run (the tail is gone). They have different fixes, so say which one it was.
	#
	# The reliable discriminator is NUL padding, not a progress percentage: this file system writes sparse holes
	# on a crash, so a killed capture carries zero bytes where the log should be - the r68 `delete` capture held
	# 40824 of them, 20% of the file. A progress threshold cannot separate the two, because that same killed run
	# had reached 93.65%, which a healthy 63-row `delete` overshoots only to 98.41%.
	if [ "$( tr -cd '\0' < "$CAPTURE" | wc -c )" -gt 0 ]; then
		echo "::error::$CAPTURE contains NUL padding - the process was killed mid-write"
		echo "::error::the rows it did finish are sound; the missing rows below never ran"
		exit 1
	fi
	# No padding, so the write completed and JMH exited. Anything missing is a cell that failed, not a lost tail.
	# Print how far the sweep got for context - a completed run stops just under 100, since the last marker
	# names the final cell rather than following it.
	PROGRESS=$( grep -a -o 'Run progress: [0-9.]*% complete' "$CAPTURE" 2>/dev/null | tail -1 | grep -o '[0-9.]*' | head -1 || true )
	if [ -n "$PROGRESS" ]; then
		echo "::error::the sweep reached $PROGRESS% - the missing rows are cells that failed, not a lost tail"
	fi
	# Extract the bench class from $CELLS (everything before the first backslash-dot) for diagnostics.
	BENCH_CLASS="${CELLS%%\\.*}"
	# Check if the bench class is recognised by measured_rows' awk pattern.
	if [[ ! "$BENCH_CLASS" =~ ^(ShapeBench|PopulateBench|ScanBench|FootprintBench)$ ]]; then
		echo "::error::BENCH CLASS MISMATCH: gate '$GATE' uses '$BENCH_CLASS' but measured_rows() only matches (ShapeBench|PopulateBench|ScanBench|FootprintBench)"
		echo "::error::the grid check is blind to this bench class - add '$BENCH_CLASS' to the awk alternation in measured_rows()"
	fi
	echo "::error::capture $CAPTURE is incomplete - RC=$RC does not necessarily cover a failed @Setup"
	exit 1
fi
echo "done. RC=$RC  $CAPTURE"
if [ -f "$OUT/$GATE-baseline.txt" ]; then
	echo "baseline: $OUT/$GATE-baseline.txt  (diff -u against $CAPTURE)"
fi
exit $RC
