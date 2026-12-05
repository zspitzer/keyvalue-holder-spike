#!/usr/bin/env bash
# mirror-drift.sh - prove IndexPort still describes the shipped Index.
#
# The five port:* gates in bench.Verify only mean something while IndexPort is the same algorithm as
# lucee.runtime.type.KeyValueHolder.Index. A gate that drifts silently is worse than no gate, because it still reads as
# coverage - so this compares the method bodies of the two files and fails loudly on any difference.
#
# What is compared: capacityFor, build, insertSlot, probe. Deliberately excluded: the enclosing class shape (core is a
# nested static class over a final short[] field; the mirror is a static helper returning bare short[]), and
# probeSteps, which exists only here so a gate can count how far a miss walked.
#
# Usage: mirror-drift.sh <path-to-KeyValueHolder.java>
#   Resolution order: $1, then KV_HOLDER, then the gitignored ci/local.env - which is where a personal
#   checkout path belongs, because a committed script must not name one and this output goes into CI logs.
#   If nothing resolves, this exits 0 with a SKIP: a missing checkout must not fail the spike's own gate,
#   but it must be visible, and it must not print a path that only exists on someone's laptop.
set -u

HERE="$( cd "$( dirname "${BASH_SOURCE[0]}" )" && pwd )"
MIRROR="$HERE/../src/main/java/bench/IndexPort.java"
# ci/local.env is gitignored and holds machine-local paths (KV_HOLDER=...); nothing committed names a
# checkout, so CI skips instead of printing a path that only exists on a dev box.
[ -f "$HERE/local.env" ] && . "$HERE/local.env"
CORE="${1:-${KV_HOLDER:-}}"

METHODS="capacityFor build insertSlot probe"

if [ -z "$CORE" ]; then
	echo "mirror-drift: SKIP, no core holder configured"
	echo "mirror-drift: set KV_HOLDER, write ci/local.env, or pass the holder path as \$1"
	exit 0
fi
if [ ! -f "$CORE" ]; then
	echo "mirror-drift: SKIP, the configured core holder does not exist"
	echo "mirror-drift: set KV_HOLDER, write ci/local.env, or pass the holder path as \$1"
	exit 0
fi
if [ ! -f "$MIRROR" ]; then
	echo "mirror-drift: FAIL, mirror missing at $MIRROR"
	exit 1
fi

# Extract a method body: from the declaration to its matching closing brace.
# A DECLARATION starts the span, not any mention - `idx.insertSlot( ... )` inside build must not match insertSlot.
body() {
	local file="$1" name="$2"
	awk -v name="$name" '
		BEGIN { inbody = 0; depth = 0 }
		!inbody && $0 ~ ("^[ \\t]*(static|private|public|final)*[ \\t]*(short\\[\\]|Object|void|int|Index)[ \\t]+" name "\\s*\\(") { inbody = 1 }
		inbody {
			for ( i = 1; i <= length( $0 ); i++ ) {
				c = substr( $0, i, 1 )
				if ( c == "{" ) depth++
				else if ( c == "}" ) depth--
			}
			print
			if ( depth == 0 && inbody ) exit
		}
	' "$file" \
	| sed -E 's,//.*$,,' \
	| tr -s ' \t' ' ' \
	| sed -E 's/^ //; s/ $//' \
	| grep -v '^$'
}

# The two files differ by adapter, not by algorithm: core's methods take the Index object and a Collection.Key and
# return NOT_FOUND from the holder, the mirror takes a bare short[] and a bench Key. Normalise those spellings away so
# only a real algorithm change is reported.
norm() {
	sed -E \
		-e 's/\bKeyValueArrHashed\.NOT_FOUND\b/NOT_FOUND/g' \
		-e 's/\bCollection\.Key\b/Key/g' \
		-e 's/\bIndex\s+idx, //g' \
		-e 's/\bshort\[\]\s+slot, //g' \
		-e 's/\bshort\[\]\s+slot\b/slot/g' \
		-e 's/\bIndex\s+idx\b/index/g' \
		-e 's/\bidx\.slot\b/slot/g' \
		-e 's/\bidx\./index./g' \
		-e 's/\bIdx\s+idx\b/Index idx/g' \
		-e 's/\( *int *\)/(int)/g' \
		-e 's/\( *short *\)/(short)/g' \
		-e 's/\b(private|public|protected) /static /g' \
		-e 's/^static static /static /' \
		-e 's/\bslot = slot;\s*//g' \
	| grep -v '^[[:space:]]*$'
}

# build differs by shape, not algorithm: core wraps the table in an Index object because the holder publishes a
# reference, the mirror returns the bare short[] a single-threaded gate can probe. Normalise the wrapper away so a
# change to the build LOOP is reported and the object dance is not.
normBuild() {
	sed -E \
		-e 's/^static Index build/static TABLE build/' \
		-e 's/^static short\[\] build/static TABLE build/' \
		-e 's/^index = new Index\( slot \);//' \
		-e 's/^index\.insertSlot\(/insertSlot(/' \
		-e 's/^return idx;/return TABLE;/' \
		-e 's/^return slot;/return TABLE;/' \
	| grep -v '^[[:space:]]*$'
}

fails=0
for m in $METHODS; do
	a="$( body "$CORE" "$m" | norm )"
	b="$( body "$MIRROR" "$m" | norm )"
	if [ "$m" = "build" ]; then
		a="$( echo "$a" | normBuild )"
		b="$( echo "$b" | normBuild )"
	fi
	if [ -z "$a" ]; then
		echo "mirror-drift: FAIL, $m not found in core"
		fails=$(( fails + 1 ))
		continue
	fi
	if [ -z "$b" ]; then
		echo "mirror-drift: FAIL, $m not found in the mirror"
		fails=$(( fails + 1 ))
		continue
	fi
	if [ "$a" != "$b" ]; then
		echo "mirror-drift: FAIL, $m differs"
		diff <( echo "$a" ) <( echo "$b" ) | sed 's/^/    /'
		fails=$(( fails + 1 ))
	fi
done

if [ "$fails" -gt 0 ]; then
	echo "mirror-drift: $fails method(s) drifted - update IndexPort in the same commit as the port"
	exit 1
fi
echo "mirror-drift: OK, capacityFor/build/insertSlot/probe match $( basename "$CORE" )"
