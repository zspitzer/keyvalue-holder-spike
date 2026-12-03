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
	*) echo "unknown gate '$GATE' (stride2|mask|miss|overwrite|shape|bound100|converted|delete|empty|keys|populate|populateLazy|populatePresize|refill)" >&2; exit 1 ;;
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
echo "done. RC=$RC  $CAPTURE"
if [ -f "$OUT/$GATE-baseline.txt" ]; then
	echo "baseline: $OUT/$GATE-baseline.txt  (diff -u against $CAPTURE)"
fi
exit $RC
