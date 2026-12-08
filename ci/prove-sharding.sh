#!/usr/bin/env bash
# Does a sharded gate.sh run measure the same cells as an unsharded one?
#
# gate.sh rebuilds a benchmark regex per shard. That extraction worked for a filter with one paren
# group and silently produced invalid regexes for `refill`, which has two:
# `PopulateBench\.(refill(HolderBare|Lhm|Hm|Chm)|populateHolderCursor)$`. CI runs with SHARDS=4, so
# three of four shards died on PatternSyntaxException and the round looked like a broken runner
# rather than a broken parser. Nothing local ever caught it because SHARDS defaults to 1.
#
# No measurement here: `java` is stubbed to record the regex and exit, so the whole proof costs a
# single `benchmarks.jar -l`. It reads gate.sh's own case block, so the gate table cannot drift out
# of sync with the thing being tested.
#
#   ci/prove-sharding.sh
set -uo pipefail
cd "$(dirname "$0")/.."

WORK=test-output/prove-sharding
CELLS_LIST="$WORK/cells.txt"
STUB="$WORK/bin"
OUT="$WORK/shards"

[ -f target/benchmarks.jar ] || { echo "no target/benchmarks.jar - build first" >&2; exit 1; }
rm -rf "$WORK"
mkdir -p "$STUB" "$OUT"

# A stub java, found ahead of the real one on PATH. Patterns are the only argument containing a
# capital `Bench` - the regex text carries a literal backslash (`PopulateBench\.(`), so a glob
# written as `*Bench\.*` matches nothing. Jar path, flags and size=... never contain it.
cat > "$STUB/java" <<'EOF'
#!/usr/bin/env bash
for a in "$@"; do case "$a" in *Bench*) echo "PATTERN:$a" ;; esac; done
EOF
chmod +x "$STUB/java"

java -jar target/benchmarks.jar -l 2>/dev/null | grep -oE 'bench\.[A-Za-z0-9_]+\.[A-Za-z0-9_]+' | sort -u > "$CELLS_LIST"
echo "cells on the jar: $(wc -l < "$CELLS_LIST")"

GATES='stride2 mask miss overwrite shape bound100 converted delete empty keys populate populateLazy populatePresize populateThesis refill indexBranch indexFloor indexBuild indexRead indexDelete'
fail=0

for GATE in $GATES; do
	# re-enter gate.sh's own cell table so CELLS comes from the source, not a copy
	eval "$(awk '/^case "\$GATE" in$/,/^esac$/' ci/gate.sh)"
	[ -n "${CELLS:-}" ] || { echo "  !! '$GATE' is not a gate in gate.sh"; fail=1; continue; }

	dir="$OUT/$GATE"; mkdir -p "$dir"
	for SHARDS in 1 2 4 6; do
		# BENCH_LIST is handed over because `java` on PATH is the stub, and gate.sh's pre-flight would
		# otherwise call `-l` through it, get nothing, and report every gate as matching no benchmarks.
		ARM=smoke SHARDS="$SHARDS" JAR=target/benchmarks.jar OUT="$dir" TAG=t BENCH_LIST="$CELLS_LIST" \
			PATH="$STUB:$PATH" bash ci/gate.sh smoke "$GATE" >/dev/null 2>&1
		pats=()
		while IFS= read -r line; do pats+=( "${line#PATTERN:}" ); done < <(grep -h '^PATTERN:' "$dir"/t-shard*.txt 2>/dev/null)

		# No fallback for a sharded run: zero patterns means the parser never launched java, and
		# falling back to the unsharded regex would report PASS for a gate.sh that cannot parse.
		if [ "$SHARDS" -gt 1 ] && [ ${#pats[@]} -eq 0 ]; then
			echo "  FAIL $GATE shards=$SHARDS produced no shard patterns (gate.sh died before java?)"
			fail=1; continue
		fi
		[ "$SHARDS" -eq 1 ] && [ ${#pats[@]} -eq 0 ] && pats=( "$CELLS" )

		# ERE is close enough to Java regex for these patterns: dots, groups, alternation, anchors
		grep -E "$CELLS" "$CELLS_LIST" | sort -u > "$dir/full.txt"
		: > "$dir/union.txt"
		for p in "${pats[@]}"; do grep -E "$p" "$CELLS_LIST" >> "$dir/union.txt" 2>/dev/null || true; done
		sort -u "$dir/union.txt" -o "$dir/union.txt"

		if cmp -s "$dir/full.txt" "$dir/union.txt"; then
			echo "  ok   $GATE shards=$SHARDS  $(wc -l < "$dir/full.txt") cells"
		else
			echo "  FAIL $GATE shards=$SHARDS"
			echo "       missing: $(comm -23 "$dir/full.txt" "$dir/union.txt" | tr '\n' ' ')"
			echo "       extra:   $(comm -13 "$dir/full.txt" "$dir/union.txt" | tr '\n' ' ')"
			fail=1
		fi
	done
done

echo
[ "$fail" -eq 0 ] && echo "PASS - every gate shards to the same cell set" || echo "FAIL - see above"
exit "$fail"
