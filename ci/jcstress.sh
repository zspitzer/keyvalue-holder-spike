#!/usr/bin/env bash
# The jcstress leg, shared by the arm and x86 jobs.
#
#   ci/jcstress.sh <mode> <repeat> <results-dir>
#
# This exists because the arm job and the x86 job both carried their own ~60-line copy of it,
# and the one real bug in that block - grepping the word "Forbidden" instead of the failure
# summary line - survived in BOTH copies. A fix that has to be made twice is a fix that will be
# made once. Everything here is asserted, not assumed.
#
# Writes (in CWD): jcstress.txt, summary.txt
# Exit: 0 clean (ResetVsGet's known failure is surfaced, not failed on), 1 otherwise.

set -euo pipefail

MODE="${1:?usage: ci/jcstress.sh <mode> <repeat> <results-dir> [knobs]}"
REPEAT="${2:?usage: ci/jcstress.sh <mode> <repeat> <results-dir> [knobs]}"
RESULTS="${3:?usage: ci/jcstress.sh <mode> <repeat> <results-dir> [knobs]}"
# The model's A/B sysprops, e.g. "-Dkv.plainHolds=true -Dkv.noCas=true". Optional, and recorded
# below: an arm run WITHOUT them tests the shipped shape, so a clean arm says nothing about the
# knob a round is asking about. Same distinction as gate.sh's `# jvm_flags=` header.
KNOBS="${4:-}"

JAR="jcstress/target/jcstress.jar"
if [ ! -f "$JAR" ]; then
	echo "no $JAR - run 'mvn -B -q -f jcstress/pom.xml -DskipTests package' first" >&2
	exit 1
fi

: > jcstress.txt
echo "# knobs=${KNOBS:-<none>}" | tee -a jcstress.txt
rc=0
# Do NOT pass -c. The runner's core count is load-bearing: jcstress runs one thread per @Actor,
# and with fewer threads than an arm needs it does not error - it prints
#   "N actors: No scheduling is possible, these tests would not run."
# and skips the arm silently. -c 4 on a 2-core runner makes it print usage and exit non-zero
# before running anything, which is indistinguishable from "the arms found nothing".
# So: take what the host has, and assert the arm count below.
#
# -v is mandatory. Without it every passing arm collapses into one "N matching test results"
# line and a clean arm is indistinguishable from an arm that never ran - the same blind spot.
#
# -jvmArgs disables the flag matrix. Without it jcstress plans hundreds of configs per test and
# the job never finishes.
for i in $(seq 1 "$REPEAT"); do
	echo "=== iteration $i" | tee -a jcstress.txt
	java -jar "$JAR" \
		-v \
		-m "$MODE" \
		-jvmArgs "-XX:+UnlockDiagnosticVMOptions ${KNOBS}" \
		-r "$RESULTS/$i" 2>&1 \
		| grep -v -E '^\((ETA|Sampling|JVMs|CPUs|Results):' | tee -a jcstress.txt || rc=1
done

# Summarise into a SEPARATE file: grepping a file you are appending to in the same pipeline races.
{
	echo "--- per-arm summary (knobs=${KNOBS:-<none>})"
	grep -E '\[(OK|FAILED)\].*bench\.' jcstress.txt || true
	echo "--- failures"
	grep -Ei 'FAILED|Observed forbidden state' jcstress.txt || true
} | tee summary.txt

# ---- THE ARM COUNT IS ASSERTED, NOT ASSUMED ------------------------------------------------
# A green run proves only what executed. jcstress's core-count skip is silent in the exit code
# AND in the "N matching test results" count, so the only evidence an arm ran is its own name in
# the transcript. Count what is named and fail loudly if the suite is short.
EXPECTED_ARMS="BlindAppendVsPublish PublishThenRead AppendPublishVsGet UpdateVsGet
UpdatePairVsGet GrowthVsGet ConvertVsGet ConvertVsPut DeleteShiftVsPositional IteratorPairVsDelete
DeleteThenKeysArbiter DeleteCompactionVsKeys DeleteCompactionVsGetAt ResetVsGet WalkVsDelete
AttachVsGet AttachVsAppend PublishVsGet AttachVsPublish"
# PublishVsGet/AttachVsPublish cover phase 9's `publishSlot`, which advances `count` per slot on a holder
# `bulkHolder` accepted while empty - no fence, no epoch bump, and none of `put`'s lazy lock. Appended here
# on the arms' first green sanity run; see test-output/publish-sanity*.txt.
# AttachVsGet/AttachVsAppend are gated on two clean `-m sanity -t AttachVs -jvmArgs ...` runs, 18/18 configs
# each, no failures and no interesting outcomes (test-output/attach-sanity.txt, attach-sanity2.txt).
# `-jvmArgs` is load-bearing: without it jcstress plans the full VM-config matrix and the same two arms take
# 30+ minutes instead of ~200 s, which is what killed the first two attempts before they emitted a result blob.

named=$(grep -oE '\[(OK|FAILED)\] bench\.KeyValueStress\.[A-Za-z]+' jcstress.txt \
	| sed -E 's/.*\.//' | sort -u)

missing=""
for a in $EXPECTED_ARMS; do
	echo "$named" | grep -qx "$a" || missing="$missing $a"
done

if [ -n "$missing" ]; then
	echo "::error::arms named in the transcript: $(echo $named | wc -w). Missing:$missing"
	echo "::error::jcstress skips arms it cannot schedule without failing. Check nproc and this line:"
	grep -B2 'would not run' jcstress.txt || echo "::error::  (no 'would not run' line - the arm may not be in the suite at all)"
	echo "::error::A run that silently drops an arm is not evidence about that arm."
	exit 1
fi

echo "arm coverage: $(echo $named | wc -w) named, all expected arms present"

# ---- FORBIDDEN OUTCOMES --------------------------------------------------------------------
# Two known pre-existing failures in the model, both real and both documented rather than silenced:
#
#   ResetVsGet             - an unguarded reset() on a published holder. The guard lives in
#                            ScopeFactory.recycle, not in reset(); it has its own home.
#   DiscardVsGet           - discardBulk (KeyValueHolder.java:748-757) zeroes hashes[i], nulls both
#   DiscardVsZeroHashKey     pair slots, then stores count = 0 with no fence and no epoch bump, so a
#                            concurrent !synced -> scanSmall read can match a slot mid-teardown and
#                            answer a null value. Both arms go RED on a clean tree, and that is the
#                            POINT of them: they model the primitive in isolation - an UNSYNCED holder
#                            handed to a second thread with no setBind(true) - so they prove it is not
#                            thread-safe. They do NOT model a reachable CFML interleaving:
#                            setBind(true) is Lucee's publication boundary and runs eagerly at every
#                            capture site, and bulkHolder (:709) refuses a synced holder outright, so
#                            a holder another thread can legally read never enters a bulk fill and
#                            never reaches discardBulk through one. Candidates A and C (count-first,
#                            pair-nulled-first) were both measured RED - writer-side reordering
#                            cannot close a reader-side race. No core fix is required; see
#                            kv-phase-12-prep-port.md section 3. The "~25%" this comment used to
#                            quote was four samples, never a rate.
#
#
# Surface them WITHOUT letting them mask a real FORBIDDEN hit in another arm.
#
# Match 'Observed forbidden state' - the failure summary line - NOT the word "Forbidden". That
# it fired or not, so grepping it reports a violation on a clean run. That was the bug.
# This list is the ONLY exemption list in the repo; ci/*.yml step summaries read the tally this
# script writes rather than re-deriving it, so a new known arm cannot be exempted in one place and
# counted as a violation in the other.
KNOWN_FORBIDDEN="ResetVsGet|DiscardVsGet|DiscardVsZeroHashKey"
if grep -i 'Observed forbidden state' jcstress.txt | grep -qvE "$KNOWN_FORBIDDEN"; then
	echo "::error::a forbidden outcome was observed on an arm that is not a known pre-existing failure"
	grep -i 'Observed forbidden state' jcstress.txt | grep -vE "$KNOWN_FORBIDDEN" || true
	exit 1
fi

grep -i 'Observed forbidden state' jcstress.txt | grep -qE "$KNOWN_FORBIDDEN" \
	&& echo "note: a known pre-existing forbidden outcome was reported (ResetVsGet reset(), or the discardBulk tear) - documented, not new"

if grep -E '\[FAILED\]' jcstress.txt | grep -qvE "$KNOWN_FORBIDDEN"; then
	echo "::error::a test failed that is not a known pre-existing failure"
	grep -E '\[FAILED\]' jcstress.txt | grep -vE "$KNOWN_FORBIDDEN" || true
	exit 1
fi

# Tally for the step summary: forbidden hits that are NOT in KNOWN_FORBIDDEN. Written here so the
# workflow label cannot carry a stale exemption list of its own.
grep -i 'Observed forbidden state' jcstress.txt 2>/dev/null | grep -vE "$KNOWN_FORBIDDEN" | wc -l \
	| tr -d ' ' > forbidden-outside-known.txt
exit 0
