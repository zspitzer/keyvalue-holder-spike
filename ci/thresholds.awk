# Read a JMH capture and report the phase 6 thresholds as RATIOS, never as absolutes.
#
# Input:  the full JMH stdout/stderr of a SizingBench sweep (-p occupancy=...).
# Output: markdown. A ratio table per pair, and one "crossover" line per pair.
#
# Why ratios: on a shared CI runner the absolute ns/op moves by 10-20% between runs, and that is
# the size of the gaps being resolved at n=4-6. A ratio of two cells measured in the SAME run
# cancels most of the host's systematic error. It does not cancel drift WITHIN the run (the cells
# are measured sequentially), so a ratio still gets an error bar, and a bar that straddles 1.0 is
# reported as "straddles" rather than being turned into a threshold that is not there.
#
# Usage: awk -v label="arm64/JDK27" -f ci/thresholds.awk grid.txt
#
# Portability: runs under awk, gawk AND mawk. Ubuntu runners ship mawk, which has no asort(),
# no gensub() and no gensub-style extensions - so sorting is hand-rolled and the ± is stripped
# with gsub. This script has to work in CI, not just on the dev box.
#
# The pairs are the ones the spec's Thresholds table is written in terms of:
#   putBlind/putScan           item 1   - negative is good
#   templateCopy/putBlind      item 5   - negative is good, expected crossover n~6
#   templateCopy/putScan       item 5   - negative is good, expected crossover n~6
# and the controls that are supposed to be FLAT if the mechanisms are as claimed:
#   presizeExact/putScan       item 2   - same code path, expect ~1.0. The -3% in the spec is the
#                                          harness agreeing with itself, so a move here means the
#                                          cells are not measuring what they claim.
#   presizedDirectFill/putScan NOT a control - it is the LinkedHashMap arm, expected to be SLOWER.
#                                          It is in the table only so a reader does not mistake it
#                                          for the item 2 control, which is exactly what the first
#                                          cut of this script did.

BEGIN {
	npair = 0
	pair[++npair] = "putBlind/putScan";            item[pair[npair]] = "item 1 (blind append)"
	pair[++npair] = "templateCopy/putBlind";       item[pair[npair]] = "item 5 vs item 1"
	pair[++npair] = "templateCopy/putScan";        item[pair[npair]] = "item 5 vs the scan"
	pair[++npair] = "presizeExact/putScan";          item[pair[npair]] = "item 2 (same path, expect ~1.0)"
	diag[1] = "presizedDirectFill/putScan"; dlabel[1] = "map arm (expect SLOWER, not a control)"

	# The canonical sweep. Anything else is flagged rather than silently tabulated.
	nvals = split("0,4,6,8,10,12,13,50", want, ",")

	seen_header = 0
}

# The summary table at the end of a capture. Header line looks like:
#   Benchmark                                (occupancy)  Mode  Cnt    Score    Error  Units
# and rows like:
#   SizingBench.putBlind                      13  avgt   10  106.459 ±  4.613  ns/op
#
# Do NOT parse the per-fork "Result" blocks instead: they carry no parameter value, so the
# occupancy of each block has to be reconstructed from the preceding "# Parameters:" header.
# The tail table has the param in the same row as the score.
# The capture's self-describing banner. jmh-grid.sh prints it precisely so a figure can be
# re-read against a later host or impl, and this reporter is where a reader actually lands -
# so the fork flags have to survive into the report, not just into the file. A width cap or a
# SuperWord A/B changes what the numbers MEAN; a table without that line is a trap.
/^#[ \t]*jvm_flags=/   { jvmflags = substr($0, index($0, "=") + 1); next }
/^#[ \t]*vector_flags=/ { vecflags = substr($0, index($0, "=") + 1); next }
/^#[ \t]*host=/        { hostline = substr($0, index($0, "=") + 1); next }


/^Benchmark[ \t]+\(.*\)/ {
	seen_header = 1
	# Columns are resolved from the header, never guessed by offset. With a second @Param the
	# Score column shifts right, and a fixed offset then reads Cnt as the score - which is how a
	# table of plausible-looking ratios gets built entirely out of the iteration count.
	pocc_col = 0; pscore_col = 0; perror_col = 0; pmode_col = 0
	for (i = 1; i <= NF; i++) {
		if ($i == "(occupancy)") pocc_col = i
		if ($i == "Mode")        pmode_col = i
		if ($i == "Score")       pscore_col = i
		if ($i == "Error")       perror_col = i
	}
	if (!pocc_col || !pscore_col || !pmode_col) {
		print "<!-- thresholds.awk: header has no (occupancy)/Score/Mode column -->"
		seen_header = 0
	}
	next
}

# A row in that table. The benchmark column is dotted: SizingBench.<cell>.
seen_header && $1 ~ /^[A-Za-z_][A-Za-z0-9_]*\.[A-Za-z0-9_]+$/ {
	# Perf-counter rows (gc.alloc.rate etc) share the same layout but are not cells - they only
	# appear with -prof gc, and their score can be '≈ 10⁻³'.
	if ($0 ~ /:gc\./ || $0 ~ /≈/) next

	split($1, dotted, ".")
	cell = dotted[length(dotted)]

	occ   = $pocc_col
	mode  = $pmode_col
	score = $pscore_col
	error = (perror_col ? $perror_col : "")
	# The Error cell holds the error value, with ± in its own column in the tail table. Older JMH
	# and -prof gc glue them ("1.234±0.056"). Either way the score column never contains the ±.
	if (error == "±") error = $(perror_col + 1)
	if (score ~ /±/) {
		split(score, sp, "±"); score = sp[1]; error = sp[2]
	}
	gsub(/±/, "", error)
	if (mode != "avgt") next
	if (score !~ /^[0-9]+(\.[0-9]+)?$/) next
	if (occ !~ /^[0-9]+$/) next

	if (!(cell in known_cell)) { known_cell[cell] = 1; cells[++ncells] = cell }
	val[cell, occ] = score + 0
	# A missing error means a single fork and no useful bar: report it as zero-width. The run
	# shape is printed in the summary so that assumption is visible rather than implied.
	err[cell, occ] = (error == "" ? 0 : error + 0)
	if (!(occ in known_occ)) { known_occ[occ] = 1; occs[++noccs] = occ }
	next
}

END {
	# mawk has no asort(). Insertion sort is plenty for a 56-cell grid.
	noccs  = sort_num(occs, noccs)
	ncells = sort_str(cells, ncells)

	if (ncells == 0) {
		print "<!-- thresholds.awk: no JMH summary table found in the capture -->"
		print ""
		print "**No parsable JMH summary table.** Either the grid did not run, or it did not finish."
		print "Check the capture in the artifact - a truncated run has no tail table."
		exit 0
	}

	printf "grid: %d cells", ncells
	if (label != "") printf " on %s", label
	printf ", occupancy = "
	for (i = 1; i <= noccs; i++) printf "%s%s", (i > 1 ? "," : ""), occs[i]
	print ""
	# What the fork actually ran with. A ratio from a width-capped run is not the same claim as
	# one from a host-default run, so it cannot be a footnote in the transcript.
	if (hostline != "" || jvmflags != "" || vecflags != "") {
		if (hostline != "") printf "host: `%s`", hostline
		if (vecflags != "") printf "%svector: `%s`", (hostline != "" ? " - " : ""), vecflags
		print ""
		printf "fork flags: `%s`\n", (jvmflags != "" ? jvmflags : "<none>")
		print ""
	}

	# Which cells actually arrived. A grid missing a cell (bad selector, compile error) would
	# otherwise produce a short table that looks complete.
	printf "cells captured: "
	for (i = 1; i <= ncells; i++) printf "`%s`%s", cells[i], (i < ncells ? ", " : "")
	print ""
	print ""

	for (i = 1; i <= nvals; i++) if (!(want[i] in known_occ)) {
		printf "> **missing n=%s** from the sweep. Ratios below skip that column.\n", want[i]
	}
	for (i = 1; i <= noccs; i++) {
		found = 0
		for (j = 1; j <= nvals; j++) if (occs[i] == want[j]) found = 1
		if (!found) printf "> **unexpected n=%s** in the sweep (not in the canonical set).\n", occs[i]
	}
	print ""

	# ---- per-pair ratio table + crossover -----------------------------------------------
	for (p = 1; p <= npair; p++) {
		split(pair[p], pd, "/")
		num = pd[1]; den = pd[2]

		printf "### %s  <sub>%s</sub>\n\n", pair[p], item[pair[p]]

		if (!(num in known_cell) || !(den in known_cell)) {
			printf "not reported: "
			if (!(num in known_cell)) printf "`%s` was not captured. ", num
			if (!(den in known_cell)) printf "`%s` was not captured. ", den
			print ""
			print ""
			continue
		}

		print "| n | ratio | read as | bar | verdict |"
		print "| ---: | ---: | ---: | --- | --- |"

		# Crossover = the highest n where the ratio is decisively below 1.0. A straddling bar
		# never counts: that is the whole point of reporting the bar.
		cross = ""
		straddled = ""
		for (i = 1; i <= noccs; i++) {
			n = occs[i]
			if (!((num, n) in val) || !((den, n) in val)) continue
			if (val[den, n] <= 0) continue

			r = val[num, n] / val[den, n]
			# Relative errors add in quadrature for a ratio of two independent-ish measurements.
			rn = (val[num, n] > 0 ? err[num, n] / val[num, n] : 0)
			rd = (val[den, n] > 0 ? err[den, n] / val[den, n] : 0)
			rerr = r * sqrt(rn * rn + rd * rd)

			lo = r - rerr; hi = r + rerr
			if (lo < 1.0 && hi > 1.0) {
				verdict = "**straddles** - not resolved at this n"
				straddled = ((straddled == "") ? n : straddled ", " n)
			} else if (hi < 1.0) {
				verdict = "numerator faster"
				cross = n
			} else {
				verdict = "numerator slower"
			}

			printf "| %d | %.3f | %+.1f%% | ±%.1f%% | %s |\n", n, r, (r - 1.0) * 100.0, rerr * 100.0, verdict
		}
		print ""

		if (cross != "") {
			printf "**crossover: highest n where `%s` is decisively faster = n=%s.**", num, cross
			if (straddled != "") printf " *(straddled at n=%s, not counted.)*", straddled
			print ""
		} else {
			printf "**crossover: none** - `%s` is not decisively faster at any n in the sweep.", num
			print ""
		}
		print ""
	}

	# ---- the amortisation figure, if both cells are present ------------------------------
	if (("templateCopyWithBuild" in known_cell) && ("templateCopy" in known_cell)) {
		print "### template build cost B  <sub>templateCopyWithBuild - templateCopy, one call</sub>"
		print ""
		print "| n | B (ns) | saving per call vs `putScan` | K = B / saving |"
		print "| ---: | ---: | ---: | ---: |"
		for (i = 1; i <= noccs; i++) {
			n = occs[i]
			if (!(("templateCopyWithBuild", n) in val) || !(("templateCopy", n) in val)) continue
			b = val["templateCopyWithBuild", n] - val["templateCopy", n]
			if (!(("putScan", n) in val)) {
				printf "| %d | %.1f | (no putScan at this n) | |\n", n, b
				continue
			}
			saving = val["putScan", n] - val["templateCopy", n]
			if (saving <= 0) {
				printf "| %d | %.1f | %+.1f (template loses) | - |\n", n, b, saving
				continue
			}
			printf "| %d | %.1f | %.1f | **%.1f** |\n", n, b, saving, b / saving
		}
		print ""
		print "K is how many calls a template needs before it pays back. Spec claim: within 3 at every"
		print "size, within 1-2 from n=13. A K that moves on ARM is the thing this job exists to find."
		print ""
	}

	# The map arm. Kept out of the pair table above so nobody reads it as the item 2 control.
	if (("presizedDirectFill" in known_cell) && ("putScan" in known_cell)) {
		print "### presizedDirectFill/putScan  <sub>map arm - expect SLOWER, not an item 2 control</sub>"
		print ""
		print "| n | ratio |"
		print "| ---: | ---: |"
		for (i = 1; i <= noccs; i++) {
			n = occs[i]
			if (!(("presizedDirectFill", n) in val) || !(("putScan", n) in val)) continue
			printf "| %d | %.3f |\n", n, val["presizedDirectFill", n] / val["putScan", n]
		}
		print ""
		print "A `LinkedHashMap` against the holder. Slower is the expected direction at most n; the"
		print "exception is n=0, where the map allocates nothing until the first insert."
		print ""
	}

	print "---"
	print ""
	print "Ratios only. **No absolute ns/op is reportable from a shared runner** - two cells from the"
	print "same run share a host but not a moment, so the bar covers drift as well as noise. A row"
	print "marked `straddles` is not a threshold; do not quote it as one."
}

# Insertion sort of a[1..n] in place. Returns n.
function sort_num(a, n,    i, j, v) {
	for (i = 2; i <= n; i++) {
		v = a[i] + 0
		for (j = i - 1; j >= 1 && (a[j] + 0) > v; j--) a[j + 1] = a[j]
		a[j + 1] = v
	}
	return n
}

function sort_str(a, n,    i, j, v) {
	for (i = 2; i <= n; i++) {
		v = a[i]
		for (j = i - 1; j >= 1 && a[j] > v; j--) a[j + 1] = a[j]
		a[j + 1] = v
	}
	return n
}
