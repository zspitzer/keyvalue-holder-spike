# Read a JMH gate capture and emit the shape matrix: one CSV row per measurement, plus compact
# markdown tables. Same program, two modes - CI prints the tables into the step summary, and the
# local report generator consumes the CSV.
#
#   awk -v label=arm64 -f ci/matrix.awk r30-shape.txt                 # csv + markdown
#   awk -v label=arm64 -v mode=csv -f ci/matrix.awk r30-shape.txt     # CSV only
#   awk -v label=arm64 -v mode=md -v ratios=1 -f ci/matrix.awk r30-shape.txt
#
# Why ratios are opt-in rather than the default: on a shared 4-core runner an absolute ns/op moves
# 10-20% between runs, which is bigger than most of the gaps this grid exists to resolve. Two cells
# from the SAME capture cancel the host's systematic error, so a ratio is the only CI-quotable
# number (see the sharding note in GATE-MEASUREMENTS.md). A desktop capture needs no ratios - its
# absolutes are the point - so the flag stays off there.
#
# Rounding: ns at one decimal, alloc as integers, ratios at two. The second decimal on an ns score
# is decoration (4.32 vs 4.3 carries no information); the second decimal on a ratio IS the decision
# (0.97x vs 1.03x is the crossover). A cell whose error bar is >= 5% of its score gets a marker
# rather than a silently precise number, so a harness-sized n=5 row cannot be read as a win.
#
# Portability: mawk-safe - no asort(), no gensub(). The sweep order comes from the capture header
# rather than from the parsed rows, so a capture that ran a subset of sizes still prints in the
# canonical order.
#
# Column order is the matrix's, not the capture's: an arm with no row prints '-' instead of
# vanishing, so a missing column is a visible hole rather than a narrower table nobody notices.

BEGIN {
	# Method suffix, in the order the columns print, and the label each one prints as.
	# Phase 12 arm suffixes are appended after the original 17 so every hard-coded arm index in
	# ratioTables/prefillRatios/cursorRatios (1..17) keeps pointing at the same column.
	narm   = split( "HolderBare HolderBound Hm HmSync Lhm LhmSync Chm HolderExact HolderExactBlind HolderExactToggled HolderStripped HolderEnsure HolderBulk ValidatedScan ValidatedTable TemplateCopy HolderCursor Phase2 Sidecar ArmLive ArmMixed ArmNull ArmFloor CursorSidecar CursorSidecarInterleaved FloorSidecarInterleaved ReinsertSidecar ReinsertShuffled Alive Gone HolderCold CursorSidecarInterleavedPublishing Phase2Unbound ArmLiveUnbound ArmFloorUnbound FlatCold FlatInterleaved", suffix, " " )
	split( "bare bound Hm HmSync Lhm LhmSync CHM exact exactBlind toggled stripped ensure bulk validatedScan validatedTable templateCopy cursor phase2 sidecar armLive armMixed armNull armFloor cursorSidecar cursorSidecarIL floorSidecarIL reinsertSidecar reinsertShuffled alive gone holderCold cursorILPub phase2Unbound armLiveUnbound armFloorUnbound flatCold flatIL", lab, " " )
	# `scanHit`/`scanMiss` are ScanBench's phase-12 spellings of `getHit`/`getMiss`: the arm rows added a
	# validated holder hop, so they are a different cell family and must not land in the ShapeBench tables.
	# `removePhase2` is today's delete-and-replace, so it belongs in the `delete` table beside the arms.
	ntab   = split( "getHit getMiss putOverwrite delete populate populateLazy refill scanHit scanMiss scanHalfDead remove", tables, " " )
	leg    = label      # arm64 / x86 / mac / desktop - the caller knows, the capture does not
	mode   = mode       # csv | md, default both
	ratios = ratios     # "1" also prints a ratio block against the shipped shapes
}

# The capture's self-describing banner. A figure without these is a trap: a MaxVectorSize cap or a
# SuperWord A/B changes what the numbers MEAN.
/^[ \t]*# round=/        { round = substr( $0, index( $0, "=" ) + 1 ); next }
/^[ \t]*# java=/         { jdk = substr( $0, index( $0, "=" ) + 1 )
                           # 'openjdk version "25.0.5.1"' -> '25'
                           sub( /^.*version[ \t]*"/, "", jdk ); sub( /".*/, "", jdk )
                           split( jdk, j, "." ); jdk = j[ 1 ]; next }
/^[ \t]*# host=/         { host = substr( $0, index( $0, "=" ) + 1 ); next }
/^[ \t]*# vector_flags=/ { vector = substr( $0, index( $0, "=" ) + 1 ); gsub( /[ \t]+$/, "", vector ); next }
/^[ \t]*# sweep=/        { nsweep = split( substr( $0, index( $0, "=" ) + 1 ), sizes, "," ); next }
/^[ \t]*# shards=/       { shards = substr( $0, index( $0, "=" ) + 1 ); next }
/^[ \t]*# forks=/        { forkline = substr( $0, index( $0, "=" ) + 1 ); next }

# ---- the tail summary table ----
#   ShapeBench.getHitHolderBound  13  avgt  24   8.85 ±  0.03  ns/op
# Only the final table is parsed: the per-fork Result blocks carry no parameter value, so a cell's
# size would have to be reconstructed from the preceding "# Parameters:" header. The tail table
# keeps the param on the same line as the score.
#
# Column POSITIONS are read from the `Benchmark  (seed)  (size)  Mode  Cnt  Score  Error  Units`
# header rather than hard-coded at $2/$5/$7. A one-param bench puts `size` at $2; a two-param bench
# (`ScanBench` takes `(seed, size)`) puts it at $3 and shifts Score to $6. Hard-coding made every
# phase-12 ScanBench capture parse as an empty grid, and the `arm3*` cells are the two-param shape.
# java on Windows writes CRLF; the tee'd banner is LF. Normalise before any field comparison, or every
# tail row silently fails `$NF == "ns/op"` and the whole capture parses as empty.
{ sub( /\r$/, "", $0 ) }

# The header names the params in order, so the ordinal of `(size)` gives its field offset. Params are
# fields 2..n, so `size` sits at 1 + its index among them.
/^Benchmark[ \t]+\(/ {
	ncol = 0
	for ( f = 2; f <= NF; f++ ) {
		if ( $( f ) ~ /^\([^)]*\)$/ ) { ncol++; if ( $( f ) == "(size)" ) sizefield = f }
		else { colcnt = f - 1; break }
	}
	next
}

/^[A-Za-z]+\.[A-Za-z]+/ && $NF == "ns/op" {
	split( $1, nm, "." )
	arm = armOf( nm[ 2 ] )
	if ( arm == 0 ) next
	# `size` is the only param the tables key on; a bench that does not sweep it is not a grid row.
	if ( sizefield == "" ) next
	# `Score` is the field before `±`; the bar is the one after it. Deriving both from the header keeps
	# a `-prof gc` row (`Score Error Units` shifts by one for the secondary GB/sec column) aligned.
	scorefield = 0
	for ( f = 2; f <= NF; f++ ) if ( $( f ) == "±" ) { scorefield = f - 1; barfield = f + 1; break }
	if ( scorefield == 0 ) next
	if ( $( scorefield ) + 0 <= 0 ) next
	__t = tableOf( nm[ 2 ] )
	k = __t SUBSEP arm SUBSEP ( $( sizefield ) + 0 )
	s[ k ] = $( scorefield ) + 0
	b[ k ] = ( barfield <= NF ? $( barfield ) + 0 : 0 )
	# Recorded once per (table, arm) and per table, so the markdown block can print only the columns and
	# tables this capture actually measured without re-sweeping `s`.
	tableUsed[ __t ] = 1
	colIn[ __t SUBSEP arm ] = 1
}

# Allocation is deliberately not reported here. `-prof gc` stays off the grid leg, so every grid
# ratio is a time-only verdict; allocation is captured per-gate (`gate keys`, `gate delete`) and read
# by hand, because switching the profiler on changes the measured shape. Adding an alloc_B column
# would mean adding the profiler first, and then every old capture stops being comparable.

END {
	if ( length( s ) == 0 ) {
		print "ERROR: no matrix rows parsed - the filter matched nothing, which produces an empty capture."
		exit 1
	}

	# Older captures carry no `# round=` line; say so rather than printing an empty field.
	if ( round == "" ) round = "<unset>"

	# ---- CSV: raw precision, one row per measurement ----
	if ( mode != "md" ) {
		print "round,leg,jdk,host,vector,n,table,arm,score,bar,ops_per_inv"
		for ( t = 1; t <= ntab; t++ )
			for ( a = 1; a <= narm; a++ )
				for ( i = 1; i <= nsweep; i++ ) {
					k = tables[ t ] SUBSEP a SUBSEP sizes[ i ]
					if ( !( k in s ) ) continue
					printf "%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%d\n",
						round, leg, jdk, host, vector, sizes[ i ], tables[ t ], lab[ a ], s[ k ], b[ k ], 1
				}
	}
	# ---- markdown ----
	if ( mode != "csv" ) {
		printf "### shape matrix - %s (JDK %s, %s, `%s`)\n\n", leg, jdk, host, vector
		printf "round `%s` · sweep %s · %s · shards %s · 1 op per invocation\n\n",
			round, sweepList(), forkline, shards
		print "ns/op at 1 decimal · `*` = error bar >= 5% of the score, so that row is directional · `-` = no cell"
		print ""
		# Print only the tables this capture actually measured. A leg runs one cell family; printing the
		# other eight as all-dash grids buries the one table that has data. The `>` note below still
		# names partial holes inside a table that does print.
		for ( t = 1; t <= ntab; t++ ) {
			if ( !tableHasRows( tables[ t ] ) ) continue
			shown++
			printf "\n### %s\n\n", tables[ t ]
			print headFor( tables[ t ] )
			for ( i = 1; i <= nsweep; i++ ) {
				line = sizes[ i ]
				for ( a = 1; a <= narm; a++ ) if ( colIn[ tables[ t ] SUBSEP a ] ) line = line " | " fmt( tables[ t ], a, sizes[ i ] )
				print "|" line " |"
			}

			# A column is only missing in *this* table, so the note names the table it belongs to.
			gone = ""
			for ( a = 1; a <= narm; a++ ) if ( colIn[ tables[ t ] SUBSEP a ] && ( ( tables[ t ] SUBSEP a ) in holes ) )
				gone = gone ( gone ? ", " : "" ) holes[ tables[ t ] SUBSEP a ]
			if ( gone != "" ) printf "\n> no rows in this capture for: %s\n", gone
		}
		if ( shown == 0 ) print "_no grid rows in this capture_"
		# Prefill ratios, printed only for tables that carry a presized `Hm` row. Every phase 9 claim
		# is stated against presized Hm, not against the synced shapes `ratioTables` uses, so without
		# this a CI capture of `populatePresize` quotes ns that cannot be read as a verdict.
		if ( ratios == "1" ) {
			ratioTables()
			prefillRatios()
			cursorRatios()
		}
	}
}

# ---- helpers ----

# getHitHolderBare -> 1, putOverwriteLhmSync -> 4, deleteChm -> 7. Anything else (the converted
# arm, the stride-2 cells, the same-instance cells) maps to 0 and is skipped, so adding a cell to
# ShapeBench or PopulateBench never silently lands in these tables.
function armOf( name,   i, tail ) {
	tail = name
	sub( /^(getHit|getMiss|putOverwrite|delete|populateLazy|populate|refill|scanHit|scanMiss|scanHalfDead|remove)/, "", tail )
	for ( i = 1; i <= narm; i++ ) if ( suffix[ i ] == tail ) return i
	return 0
}
# `scanHalfDead*` is the tombstone-degradation pair from `gate arm3delete`: it has no Hit/Miss
# prefix of its own, so it needs an explicit alternative or every row silently maps to 0.
#
# The table a method belongs to, taken off the same prefix armOf() strips: getHit, getMiss,
# putOverwrite, delete. Keying by table rather than by method is what lets one capture holding two
# tables print as two tables.
function tableOf( name ) {
	if ( match( name, /^(getHit|getMiss|putOverwrite|delete|populateLazy|populate|refill|scanHit|scanMiss|scanHalfDead|remove)/ ) ) return substr( name, RSTART, RLENGTH )
	return ""
}

# One decimal, plus the bar-vs-score marker: a delta smaller than its own bar is not a result, so
# the row says as much instead of printing a precise-looking number beside it.
function fmt( t, a, n,   k, v ) {
	k = t SUBSEP a SUBSEP n
	if ( !( k in s ) ) {
		holes[ t SUBSEP a ] = lab[ a ]
		return "-"
	}
	v = s[ k ]
	if ( b[ k ] > 0 && b[ k ] / v >= 0.05 ) return sprintf( "%.1f*", v )
	return sprintf( "%.1f", v )
}

# Only the columns that have a row in this table. The full 30-arm axis is kept for the CSV, but a
# markdown table that is 30 columns wide and 3 columns full is unreadable - and a CI leg only ever
# populates one cell family, so the rest is guaranteed empty.
function headFor( t,   i, h, sp ) {
	h = "| n"; sp = "| --:"
	for ( i = 1; i <= narm; i++ ) if ( colIn[ t SUBSEP i ] ) { h = h " | " lab[ i ]; sp = sp " | --:" }
	return h " |\n" sp " |"
}

function tableHasRows( t ) { return ( t in tableUsed ) }

# `tableUsed` / `colIn` are filled from the parsed rows in the record rule above, so the markdown
# block can answer "does this table have anything" and "which columns" without a second sweep of `s`.
function sweepList(   i, out ) {
	out = ""
	for ( i = 1; i <= nsweep; i++ ) out = out ( i > 1 ? "," : "" ) sizes[ i ]
	return out
}

# Ratios against the two shapes a scope actually has to use today: synchronizedMap(HashMap) is what
# `local` binds into, synchronizedMap(LinkedHashMap) is what `arguments` binds into. Both holder
# columns are shown because the whole claim is publication cost, which is the gap between them.
function ratioTables(   t, i, k, den, line, d, any ) {
	# Same guard prefillRatios() applies. A leg runs one cell family, and the synced `Hm`/`Lhm` shapes live in
	# a different family, so on a phase-12 capture every table here had a denominator and numerator missing.
	# The loop printed eleven all-dash grids beside the two tables `r58` actually measured, which reads like a
	# measured grid full of holes rather than a leg that never ran those cells. A table prints only when some
	# size carries BOTH a denominator and a numerator row; the block prints only when no table would.
	any = 0
	for ( t = 1; t <= ntab; t++ ) {
		for ( i = 1; i <= nsweep; i++ ) {
			if ( ratioTableHasPair( tables[ t ] ) ) { any = 1; break }
		}
		if ( any ) break
	}
	if ( !any ) return

	print ""
	print "### ratio vs the shipped shapes (same capture, so the host cancels out)"
	print ""
	print "lower than 1.00x means the holder is faster. Two decimals on purpose: that digit is the decision."
	print ""
	for ( t = 1; t <= ntab; t++ ) {
		if ( !ratioTableHasPair( tables[ t ] ) ) continue
		printf "\n| %s | bare/HmSync | bound/HmSync | bound/LhmSync |\n", tables[ t ]
		printf "| --: | --: | --: | --: |\n"
		for ( i = 1; i <= nsweep; i++ ) {
			line = sizes[ i ]
			for ( d = 1; d <= 3; d++ ) {
				# Column 3 is `bound/LhmSync` and columns 1-2 are `*/HmSync`; the denominators are fixed per
				# column, exactly as before. The guard above only decides whether the TABLE prints, not which
				# denominator a column uses - that is what makes a partial-denominator leg show its real gap
				# in one column and dashes in the other instead of inventing a ratio.
				line = line " | " ratioCell( tables[ t ], sizes[ i ], d )
			}
			print "|" line " |"
		}
	}
}

# The column `d` of ratioTables(): 1=bare/HmSync, 2=bound/HmSync, 3=bound/LhmSync. Denominators are fixed
# per column (arm 4 = HmSync, arm 6 = LhmSync) so a table's three columns stay comparable with every other
# capture in the corpus; the caller has already ruled out the table having no pair at all.
function ratioCell( t, n, d,   num, den ) {
	num = d == 1 ? 1 : 2
	den = d == 3 ? 6 : 4
	if ( !( ( t SUBSEP num SUBSEP n ) in s ) ) return "-"
	if ( s[ t SUBSEP den SUBSEP n ] <= 0 ) return "-"
	return sprintf( "%.2f", s[ t SUBSEP num SUBSEP n ] / s[ t SUBSEP den SUBSEP n ] )
}

# True if the table has at least one size with BOTH a denominator row (4=HmSync, 6=LhmSync) and a
# numerator row (1=bare, 2=bound). Split into booleans because awk's tokenizer ends a statement at a
# newline once an `if`'s condition paren closes, so a `&&` continued onto the next line is a parse error.
function ratioTableHasPair( t,   i, den, num ) {
	for ( i = 1; i <= nsweep; i++ ) {
		den = s[ t SUBSEP 4 SUBSEP sizes[ i ] ] > 0 || s[ t SUBSEP 6 SUBSEP sizes[ i ] ] > 0
		num = s[ t SUBSEP 1 SUBSEP sizes[ i ] ] > 0 || s[ t SUBSEP 2 SUBSEP sizes[ i ] ] > 0
		if ( den && num ) return 1
	}
	return 0
}

# The presized-`Hm` denominator is the only map comparison phase 10 has to beat, and the two
# crossovers the round exists to settle (bulk vs templateCopy, validatedTable vs validatedScan) are
# ratios against it. Columns are the arms that could ship, in the order the reader checks them.
# `cursor` is a refill of a holder that already exists, so `cursor/Hm` says "cheaper than building
# the map fresh", not "cheaper than the pooled map" - it is read that way, and the row says so.
function prefillRatios(   t, i, k, den, line, a, arms, labs, any, na ) {
	# exact, bulk, validatedScan, validatedTable, templateCopy, cursor - indexes into suffix[]/lab[].
	na = split( "8 13 14 15 16 17", arms, " " )
	for ( a = 1; a <= na; a++ ) labs[ a ] = lab[ arms[ a ] ]
	# Same condition the per-table loop below applies: the block is only worth printing if some table
	# has BOTH a presized-Hm denominator and a numerator arm. A `populate` capture has `Hm` rows and no
	# fill arms, and the guard checking `Hm` alone printed this section's header and prose with no table
	# under it - a heading promising a verdict the leg cannot give.
	any = 0
	for ( t = 1; t <= ntab; t++ ) {
		if ( tables[ t ] != "populate" && tables[ t ] != "populateLazy" && tables[ t ] != "refill" ) continue
		for ( i = 1; i <= nsweep; i++ ) {
			if ( !( ( tables[ t ] SUBSEP 3 SUBSEP sizes[ i ] ) in s ) ) continue
			for ( a = 1; a <= na; a++ )
				if ( ( tables[ t ] SUBSEP arms[ a ] SUBSEP sizes[ i ] ) in s ) { any = 1; break }
			if ( any ) break
		}
		if ( any ) break
	}
	if ( !any ) return

	print ""
	print "### ratio vs presized Hm (same capture, so the host cancels out)"
	print ""
	print "lower than 1.00x means the holder fill wins. `cursor` refills a holder that already exists,"
	print "so cursor/Hm is 'cheaper than building a fresh map', not 'cheaper than the pooled map'."
	print ""
	for ( t = 1; t <= ntab; t++ ) {
		if ( tables[ t ] != "populate" && tables[ t ] != "populateLazy" && tables[ t ] != "refill" ) continue
		# Skip a table with no rows of its own, so a leg that did not run populateLazy prints nothing
		# rather than an empty header the reader has to notice by hand.
		# Print a table only when it has BOTH a presized-Hm denominator and at least one numerator arm:
		# a `refill` capture has an `Hm` row but no fill arms, and an all-dash header reads like a
		# result nobody can interpret.
		any = 0
		for ( i = 1; i <= nsweep; i++ ) {
			if ( !( ( tables[ t ] SUBSEP 3 SUBSEP sizes[ i ] ) in s ) ) continue
			for ( a = 1; a <= na; a++ )
				if ( ( tables[ t ] SUBSEP arms[ a ] SUBSEP sizes[ i ] ) in s ) { any = 1; break }
			if ( any ) break
		}
		if ( !any ) continue
		printf "\n| %s |", tables[ t ]
		for ( a = 1; a <= na; a++ ) printf " %s/Hm |", labs[ a ]
		printf "\n| --: |"
		for ( a = 1; a <= na; a++ ) printf " --: |"
		printf "\n"
		for ( i = 1; i <= nsweep; i++ ) {
			den = s[ tables[ t ] SUBSEP 3 SUBSEP sizes[ i ] ]
			line = sizes[ i ]
			for ( a = 1; a <= na; a++ ) {
				k = tables[ t ] SUBSEP arms[ a ] SUBSEP sizes[ i ]
				line = line " | " ( ( den > 0 && k in s ) ? sprintf( "%.2f", s[ k ] / den ) : "-" )
			}
			print "|" line " |"
		}
	}
}

# `populateHolderCursor` is a method on PopulateBench, so tableOf() files it in `populate`, while the
# pooled baseline `refillHolderBare` sits in `refill`. The pooling ratio phase 9 quotes (0.48x down to
# 0.20x) spans the two tables, so it cannot be read off one table's rows - hence its own block. Only
# prints when a capture ran both cells, which is `gate refill`, not `gate populate`.
function cursorRatios(   i, den, key, line, any ) {
	any = 0
	for ( i = 1; i <= nsweep; i++ )
		if ( ( "refill" SUBSEP 1 SUBSEP sizes[ i ] ) in s && ( "populate" SUBSEP 17 SUBSEP sizes[ i ] ) in s ) { any = 1; break }
	if ( !any ) return

	print ""
	print "### cursor vs the pooled fill (the beginBulk/endBulk window against refillHolderBare)"
	print ""
	print "both cells on the SAME recycled holder, so this is the pooling verdict: the window is what"
	print "phase 10 has to ship to beat the holder's own put loop. 1 op per invocation, zero allocation."
	print ""
	print "| n | cursor / refillHolderBare |"
	print "| --: | --: |"
	for ( i = 1; i <= nsweep; i++ ) {
		den = s[ "refill" SUBSEP 1 SUBSEP sizes[ i ] ]
		# The key, not the score - `k in s` after assigning the score would test the score as a key and
		# miss every row, which is what a run of dashes looks like from the outside.
		den = s[ "refill" SUBSEP 1 SUBSEP sizes[ i ] ]
		key = "populate" SUBSEP 17 SUBSEP sizes[ i ]
		line = sizes[ i ]
		line = line " | " ( ( den > 0 && ( key in s ) ) ? sprintf( "%.2f", s[ key ] / den ) : "-" )
		print "|" line " |"
	}
}
