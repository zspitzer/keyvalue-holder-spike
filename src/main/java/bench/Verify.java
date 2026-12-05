package bench;

import java.util.Arrays;

/**
 * Correctness gate, run before any benchmark. Single-thread equivalence of the plain and published modes,
 * the positional invariant across a delete, delete-then-re-add tail order, and the conversion boundary.
 *
 * Runs against {@link KeyValueArrHashed}, the shape the shipped holder has: parallel {@code long[]} hashes,
 * 0-based positional reads that answer {@code NOT_FOUND} past the end, and {@code reset()} that clears in place.
 *
 * Run: verify.bat   (writes test-output\verify.txt)
 */
public final class Verify {

	private Verify() {}

	private static int fails = 0;

	public static void main( String[] args ) {
		check( "unbound == published for every op", Verify::equivalence );
		check( "positional stays exact across a delete", Verify::positionalAfterDelete );
		check( "delete then re-add lands at the tail", Verify::reAddTailOrder );
		check( "positional pair reads match a delete", Verify::pairReads );
		check( "iterator walk keeps order and reuses one Entry", Verify::iteratorWalk );
		check( "firstKey/lastKey/keyIterator/valueIterator/clear agree live and converted", Verify::firstLastClearAndKeyWalk );
		check( "conversion keeps order and the map view", Verify::conversion );
		check( "a converted holder reads a present null without probing twice", Verify::convertedNullReads );
		check( "reset clears bound state and keeps the arrays", Verify::resetClearsPublished );
		check( "an unpublished resize swaps in place", Verify::resizeInPlaceWhenUnpublished );
		check( "a published resize publishes a new holder", Verify::resizePublishesWhenBound );
		check( "published mode under contention loses nothing", Verify::concurrentBuild );
		check( "hash collision still resolves the right key", Verify::hashCollision );
		check( "blind append keeps insertion order", Verify::blindKeepsOrder );
		check( "blind flag falls back once published", Verify::blindFallsBackWhenPublished );
		check( "a duplicate blind append corrupts visibly", Verify::blindDuplicateCorrupts );
		check( "cascade: local shadows an argument", Verify::cascadeLocalFirst );
		check( "cascade: a declared-but-unpassed name stops at arguments", Verify::cascadeDeclaredStops );
		check( "cascade: an undeclared name reaches variables", Verify::cascadeUndeclaredFalls );
		check( "cascade: lazy builds on first probe, not before", Verify::cascadeLazyBuilds );
		check( "cascade: all three modes agree on a passed argument", Verify::cascadeModesAgree );
		check( "a key is absent only once, so append-at-n cannot be a benchmark cell", Verify::appendKeyIsAbsent );
		check( "the n-series probe hits at every n it sweeps", Verify::nSeriesProbeHits );
		check( "a full 64-entry holder hits slot 63 and misses past it", Verify::full64Holder );
		check( "a bulk fill agrees with put on key set, order and capacity", Verify::bulkMatchesPut );
		check( "a cursor fill agrees with put, and beginBulk refuses a published holder", Verify::cursorMatchesPut );
		check( "a reset 64-slot holder misses every key, stale data aside", Verify::reset64MissesAll );
		check( "all three unpublished read shapes agree, including past slot 64", Verify::unboundReadShapesAgree );
		check( "keys( dst ) reuses, terminates, and agrees with keys()", Verify::keysDstReusesAndTerminates );
		check( "arm 3: a hash-collision straddle resolves through the index", Verify::sidecarCollisionStraddle );
		check( "arm 3: an unmirrored write drops the index and stays selective", Verify::sidecarSelectivity );
		check( "arm 3: reset() clears the index and every key misses", Verify::sidecarResetClears );
		check( "arm 3: order and positional reads survive an index read storm", Verify::sidecarKeepsOrder );
		check( "arm 3: concurrent writes never hand a reader a stale index", Verify::sidecarUnderContention );
		check( "arm 3: a grow drops the index instead of indexing past its length", Verify::sidecarGrowthDrops );
		check( "arm 3: a retained index re-pointed across a grow still resolves every key", Verify::sidecarRebindSurvivesGrow );
		// the ported shape, gated where Sidecar cannot describe it - see IndexPort's class comment
		check( "port: every entry is indexed and found, so the table is not left zero-filled", Verify::portIndexesEveryEntry );
		check( "port: two keys whose hashes collide on a slot both resolve", Verify::portSlotCollisionStraddle );
		check( "port: an absent key answers NOT_FOUND without sweeping the table", Verify::portMissExitsOnEmpty );
		check( "port: capacityFor matches the shipped table and the ceiling refuses cleanly", Verify::portCeilingAndCapacity );
		check( "port: the index answers nothing once the holder's pairs are cleared", Verify::portStaleTableAnswersNothing );

		if ( fails > 0 ) {
			System.out.println( "FAIL: " + fails );
			System.exit( 1 );
		}
		System.out.println( "PASS" );
	}

	/**
	 * Item 1's order invariant. `arguments` is TYPE_KV_LINKED and `getE(int)` indexes positions directly, so a blind
	 * append that lost order would return the wrong argument with no error. The benchmark does not model order, so
	 * this is the only place the claim is checked.
	 */
	private static void blindKeepsOrder() {
		KeyValueArrHashed a = new KeyValueArrHashed( 13 );
		Key[] keys = new Key[13];
		for ( int i = 0; i < 13; i++ ) {
			keys[ i ] = new Key( "k" + ( i + 1 ) );
			a.putBlind( keys[ i ], i + 1 );
		}
		Key[] got = a.keys();
		for ( int i = 0; i < 13; i++ ) {
			if ( got[ i ] != keys[ i ] ) throw new AssertionError( "position " + i + " is " + got[ i ] + ", want " + keys[ i ] );
			eq( a.getAt( i ), i + 1, "getAt(" + i + ")" );
		}
	}

	/**
	 * The toggle's safety rule: `putBlind` on a published holder must take `putBound`, not corrupt a snapshot a reader
	 * was told was safe. This is the "falls back, never corrupts" claim, and it is the one that has no benchmark.
	 */
	private static void blindFallsBackWhenPublished() {
		KeyValueArrHashed a = new KeyValueArrHashed( 4 );
		a.putBlind( new Key( "k1" ), 1 );
		a.bind();
		a.setPutBlind( true );
		a.setEL( new Key( "k2" ), 2 );
		if ( !a.isSynced() ) throw new AssertionError( "lost published state" );
		eq( a.size(), 2, "size after a blind write to a published holder" );
		eq( a.get( new Key( "k1" ) ), 1, "k1 after the fallback" );
		eq( a.get( new Key( "k2" ) ), 2, "k2 after the fallback" );
	}

	/**
	 * Pins the documented failure so nobody "fixes" it into a silent guard. A mis-set flag on a duplicate key gives
	 * two live slots: `size()` over-counts and `getAt` answers the stale first value. No exception, no log — which is
	 * why the invariant is a call-site proof and not a runtime check.
	 */
	private static void blindDuplicateCorrupts() {
		KeyValueArrHashed a = new KeyValueArrHashed( 4 );
		Key dup = new Key( "dupe" );
		a.putBlind( dup, "first" );
		a.putBlind( new Key( "dupe" ), "second" );
		if ( a.size() != 2 ) throw new AssertionError( "expected the documented over-count, got size " + a.size() );
		eq( a.get( dup ), "first", "get answers the first slot" );
	}


	/**
	 * The contract {@code PopulateBench}'s bulk arm relies on: exact capacity, distinct keys, unbound. Order is what
	 * {@code getE(int)} depends on, and capacity is what "no grow" means - a bulk fill that resized is not the
	 * primitive being priced.
	 */
	private static void bulkMatchesPut() {
		for ( int n: new int[] { 1, 5, 13, 30, 50, 100 } ) {
			Key[] keys = new Key[ n ];
			for ( int i = 0; i < n; i++ ) keys[ i ] = new Key( "k" + ( i + 1 ) );

			KeyValueArrHashed filled = new KeyValueArrHashed( n );
			for ( int i = 0; i < n; i++ ) filled.put( keys[ i ], i + 1 );

			KeyValueArrHashed bulk = new KeyValueArrHashed( n );
			bulk.putBlindBulk( keys, n, null );
			for ( int i = 0; i < n; i++ ) bulk.setValueAt( i, i + 1 );

			eq( bulk.size(), n, "bulk size at " + n );
			if ( bulk.capacity() != filled.capacity() )
				throw new AssertionError( "bulk fill resized at " + n + ": " + bulk.capacity() + " vs " + filled.capacity() );
			for ( int i = 0; i < n; i++ ) {
				eq( bulk.getAtKey( i ), filled.getAtKey( i ), "key at " + i + " at " + n );
				eq( bulk.get( keys[ i ] ), i + 1, "get k" + ( i + 1 ) + " at " + n );
			}
		}
	}
	/**
	 * The beginBulk/endBulk window: the arrays arrive to the caller and the count commits once, so the fill must land
	 * on the same key set, order and capacity as put. The two ways it could break silently are a window opened on a
	 * holder the caller does not own, and a resize inside the window leaving the caller writing into abandoned arrays.
	 */
	private static void cursorMatchesPut() {
		for ( int n: new int[] { 1, 5, 13, 30, 50, 100 } ) {
			Key[] keys = new Key[ n ];
			for ( int i = 0; i < n; i++ ) keys[ i ] = new Key( "k" + ( i + 1 ) );

			KeyValueArrHashed filled = new KeyValueArrHashed( n );
			for ( int i = 0; i < n; i++ ) filled.put( keys[ i ], i + 1 );

			KeyValueArrHashed cur = new KeyValueArrHashed( n );
			KeyValueArrHashed.Holder x = cur.beginBulk( n );
			if ( x == null ) throw new AssertionError( "beginBulk refused an unbound holder at " + n );
			for ( int i = 0; i < n; i++ ) {
				x.hashes[ i ] = keys[ i ].h64();
				x.data[ i * 2 ] = keys[ i ];
				x.data[ i * 2 + 1 ] = i + 1;
			}
			cur.endBulk( x, n );

			if ( cur.size() != n ) throw new AssertionError( "cursor size wrong at " + n );
			if ( cur.capacity() != filled.capacity() ) throw new AssertionError( "cursor fill resized at " + n );
			for ( int i = 0; i < n; i++ ) {
				if ( cur.getAtKey( i ) != filled.getAtKey( i ) ) throw new AssertionError( "cursor key order wrong at " + n );
				if ( !cur.get( keys[ i ] ).equals( i + 1 ) ) throw new AssertionError( "cursor value wrong at " + n );
			}

			// A published holder must not be handed out: the caller would write into a snapshot readers are scanning.
			KeyValueArrHashed pub = new KeyValueArrHashed( n );
			for ( int i = 0; i < n; i++ ) pub.put( keys[ i ], i + 1 );
			pub.bind();
			if ( pub.beginBulk( n ) != null ) throw new AssertionError( "beginBulk opened a window on a bound holder" );
		}
	}



	private static void check( String name, Runnable r ) {
		try {
			r.run();
			System.out.println( "ok   " + name );
		}
		catch ( AssertionError e ) {
			fails++;
			System.out.println( "FAIL " + name + ": " + e.getMessage() );
		}
	}

	private static KeyValueArrHashed build( boolean published, int n ) {
		KeyValueArrHashed a = new KeyValueArrHashed( n );
		if ( published ) a.bind();
		for ( int i = 0; i < n; i++ ) a.put( new Key( "k" + ( i + 1 ) ), i + 1 );
		return a;
	}

	private static void equivalence() {
		for ( int n: new int[] { 0, 1, 5, 13, 30, 50 } ) {
			KeyValueArrHashed plain = build( false, n );
			KeyValueArrHashed bound = build( true, n );
			eq( plain.size(), bound.size(), "size at " + n );
			for ( int i = 0; i < n; i++ ) {
				Key key = new Key( "k" + ( i + 1 ) );
				eq( plain.get( key ), bound.get( key ), "get k" + ( i + 1 ) );
				eq( plain.getAt( i ), bound.getAt( i ), "getAt " + i );
				eq( plain.getAtKey( i ), bound.getAtKey( i ), "getAtKey " + i );
			}
			eq( plain.get( new Key( "absent" ) ), bound.get( new Key( "absent" ) ), "absent key" );
			eq( plain.getAt( n ), bound.getAt( n ), "positional past the end at " + n );
			eq( Arrays.toString( plain.keys() ), Arrays.toString( bound.keys() ), "keys at " + n );
		}
	}

	/**
	 * The n-series benchmark cells never assert anything - they time one get/put and report a number. If the probe key
	 * is wrong (wrong slot, an unbound holder where a bound one was meant), `get` returns the NOT_FOUND sentinel, which
	 * is an ordinary Object, so JMH times a MISS and prints a plausible ns/op. Nothing looks broken. This pins the
	 * exact probe those cells use: slot occupancy/2, bound and unbound, at every size the sweep runs.
	 */
	/**
	 * Documents WHY ShapeBench has no {@code putAppend} cell, and pins the fact that makes one unmeasurable.
	 *
	 * <p>A key is absent exactly once. N appends into a holder leave N present keys, so the (N+1)th append of the same
	 * key is an overwrite - which is what the old trial-scoped cell became after {@code size} operations, and what a
	 * wrapped key pool produces no matter how large it is. The assertion below is that decay happening: every key is
	 * absent on its own append, and every one of them is present immediately afterwards. That is the proof the cell
	 * cannot be salvaged by resizing a pool, and the reason append is measured by {@code SizingBench.putBlind} (an
	 * unpublished append, no scan) and {@code growth.txt} instead.</p>
	 */
	private static void appendKeyIsAbsent() {
		int pool = 8192;
		KeyValueArrHashed h = new KeyValueArrHashed( pool );
		Key[] keys = new Key[ pool ];
		for ( int i = 0; i < pool; i++ ) keys[ i ] = new Key( "append-" + i );
		for ( int i = 0; i < pool; i++ ) {
			if ( h.get( keys[ i ] ) != KeyValueArrHashed.NOT_FOUND ) {
				throw new AssertionError( "append key " + i + " was already present before its put" );
			}
			h.put( keys[ i ], 1 );
		}
		if ( h.size() != pool ) throw new AssertionError( "expected " + pool + " pairs, got " + h.size() );
		// every one of those keys is now present - the decay the old trial-scoped cell could not see
		for ( int i = 0; i < pool; i++ ) {
			if ( h.get( keys[ i ] ) == KeyValueArrHashed.NOT_FOUND ) {
				throw new AssertionError( "re-probe missed " + i + " after its put" );
			}
		}
	}

	private static void nSeriesProbeHits() {
		for ( int n: new int[] { 0, 13, 50, 100, 250, 500, 1000 } ) {
			KeyValueArrHashed plain = build( false, n );
			KeyValueArrHashed bound = build( true, n );
			if ( n == 0 ) continue; // nothing to probe; the cell reports the construction floor
			Key probe = new Key( "k" + ( n / 2 + 1 ) );
			for ( KeyValueArrHashed h: new KeyValueArrHashed[] { plain, bound } ) {
				Object v = h.get( probe );
				if ( v == KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "n-series probe misses at n=" + n + " (holder is " + ( h == bound ? "bound" : "unbound" ) + ")" );
				eq( v, n / 2 + 1, "n-series probe value at " + n );
			}
		}
	}

	/**
	 * Tier 2 reads a fixed 64 slots, so a holder that is exactly full is where a `1L << 64` shift would wipe the mask:
	 * slot 63 is the last legal bit, and slot 64 does not exist. Checked bound and unbound, with a miss past the end.
	 */
	private static void full64Holder() {
		for ( boolean published: new boolean[] { false, true } ) {
			KeyValueArrHashed a = build( published, 64 );
			if ( a.size() != 64 ) throw new AssertionError( "expected 64 pairs, got " + a.size() );
			for ( int i = 0; i < 64; i++ ) {
				eq( a.get( new Key( "k" + ( i + 1 ) ) ), i + 1, "slot " + i + ( published ? " (bound)" : " (unbound)" ) );
			}
			if ( a.get( new Key( "k65" ) ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "k65 hit a slot past a full 64-entry holder" );
		}
	}

	/**
	 * The three read shapes `ReadShapeBench` A/Bs must answer the same way, or the winner is just the shape that reads
	 * fewer bytes. `readMask` duplicates `get`'s past-64 tail loop rather than calling it, so this is the only place
	 * that copy is checked; 70 puts a live slot where the mask cannot see it.
	 */
	private static void unboundReadShapesAgree() {
		for ( int n: new int[] { 5, 8, 13, 30, 50, 70 } ) {
			KeyValueArrHashed a = build( false, n );
			if ( a.size() != n ) throw new AssertionError( "expected " + n + " pairs, got " + a.size() );
			for ( int i = 0; i < n; i++ ) {
				Key k = new Key( "k" + ( i + 1 ) );
				Object got = a.get( k );
				if ( got == KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "get missed slot " + i + " at n=" + n );
				eq( a.readScan( k ), got, "readScan vs get at n=" + n + " slot " + i );
				eq( a.readMask( k ), got, "readMask vs get at n=" + n + " slot " + i );
			}
			Key miss = new Key( "absent-" + n );
			if ( a.get( miss ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "get hit an absent key at n=" + n );
			if ( a.readScan( miss ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "readScan hit an absent key at n=" + n );
			if ( a.readMask( miss ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "readMask hit an absent key at n=" + n );
		}
	}

	/**
	 * `reset()` drops the count but keeps the arrays, so a 64-slot holder still holds the old hashes and data. A read
	 * must miss every one of them - the tier-2 loop reads all 64 slots whether or not `n` says they are live.
	 */
	private static void reset64MissesAll() {
		KeyValueArrHashed a = build( true, 64 );
		Key[] probes = new Key[ 64 ];
		for ( int i = 0; i < 64; i++ ) probes[ i ] = new Key( "k" + ( i + 1 ) );
		a.reset();
		if ( a.size() != 0 ) throw new AssertionError( "size after reset is " + a.size() );
		for ( int i = 0; i < 64; i++ ) {
			if ( a.get( probes[ i ] ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "k" + ( i + 1 ) + " still hits after reset" );
		}
	}

	private static void positionalAfterDelete() {
		for ( boolean published: new boolean[] { false, true } ) {
			KeyValueArrHashed a = build( published, 13 );
			if ( !a.remove( new Key( "k2" ) ) ) throw new AssertionError( "delete of k2 reported a miss" );
			eq( a.size(), 12, "size after delete" );
			eq( a.getAt( 0 ), 1, "position 0 is still k1" );
			eq( a.getAt( 1 ), 3, "position 1 shifted to k3" );
			eq( a.getAt( 11 ), 13, "last position is k13" );
			eq( Arrays.toString( a.keys() ), Arrays.toString( keys( 1, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13 ) ), "order after delete" );
			// ArgumentImpl.getE(int) turns this into an ExpressionException at the struct level; the holder answers absent
			eq( a.getAt( 12 ), KeyValueArrHashed.NOT_FOUND, "positional past the end is absent" );
			if ( a.getAtKey( 12 ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "positional key past the end is not absent" );
		}
	}

	private static void reAddTailOrder() {
		for ( boolean published: new boolean[] { false, true } ) {
			KeyValueArrHashed a = build( published, 5 );
			a.remove( new Key( "k2" ) );
			a.put( new Key( "k2" ), 22 );
			// Compaction moved the tail left, so the re-add lands at the end, like LinkedHashMap re-insertion
			eq( Arrays.toString( a.keys() ), Arrays.toString( keys( 1, 3, 4, 5, 2 ) ), "re-add lands at the tail" );
			eq( a.getAt( 4 ), 22, "position 4 is the re-added key" );
		}
	}

	private static void pairReads() {
		for ( boolean published: new boolean[] { false, true } ) {
			KeyValueArrHashed a = build( published, 13 );
			a.remove( new Key( "k2" ) );
			Object[] out = new Object[ 2 ];
			if ( !a.getAtPair( 1, out ) ) throw new AssertionError( "pair read past the shift returned nothing" );
			eq( out[ 0 ], new Key( "k3" ), "pair key at position 1" );
			eq( out[ 1 ], 3, "pair value at position 1" );
			if ( a.getAtPair( 12, out ) ) throw new AssertionError( "pair read past the end returned a pair" );
		}
	}

	/**
	 * Item 3: a converted holder answers absent-vs-present with ONE map probe. A present null must read back as
	 * null, {@code NOT_FOUND} must stay private, and the null marker must never reach a positional or pair read.
	 */
	private static void convertedNullReads() {
		for ( boolean published: new boolean[] { false, true } ) {
			for ( boolean ordered: new boolean[] { false, true } ) {
				KeyValueArrHashed a = build( published, 3 );
				a.put( new Key( "k2" ), null );
				a.convert( ordered );
				String shape = "ordered=" + ordered + " published=" + published;
				if ( a.get( new Key( "k2" ) ) != null ) throw new AssertionError( "present null read back as " + a.get( new Key( "k2" ) ) + " " + shape );
				if ( a.get( new Key( "k99" ) ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "absent key did not return NOT_FOUND " + shape );
				if ( a.getAt( 1 ) != null ) throw new AssertionError( "positional read leaked the null marker " + shape );
				Object[] out = new Object[ 2 ];
				if ( !a.getAtPair( 1, out ) || out[ 1 ] != null ) throw new AssertionError( "pair read leaked the null marker " + shape );
				// A null written AFTER conversion takes the same path as one copied in by convert()
				a.put( new Key( "k4" ), null );
				if ( a.get( new Key( "k4" ) ) != null ) throw new AssertionError( "null written after conversion read back as " + a.get( new Key( "k4" ) ) + " " + shape );
				if ( a.getAt( 3 ) != null ) throw new AssertionError( "positional read of a post-conversion null leaked the marker " + shape );
				// A real value still resolves, and delete of a present-null reports a removal
				eq( a.get( new Key( "k1" ) ), 1, "k1 after conversion " + shape );
				if ( !a.remove( new Key( "k2" ) ) ) throw new AssertionError( "deleting a present-null reported nothing " + shape );
				if ( a.get( new Key( "k2" ) ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "deleted present-null still resolves " + shape );
			}
		}
	}

	private static void conversion() {
		for ( boolean published: new boolean[] { false, true } ) {
			KeyValueArrHashed a = build( published, 13 );
			a.convert( true );
			if ( !a.isConverted() ) throw new AssertionError( "not converted" );
			eq( a.size(), 13, "size after conversion" );
			eq( a.getAt( 0 ), 1, "positional 0 after conversion" );
			eq( a.getAt( 12 ), 13, "positional 12 after conversion" );
			eq( Arrays.toString( a.keys() ), Arrays.toString( keys( 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13 ) ), "declaration order after conversion" );
			a.put( new Key( "k14" ), 14 );
			eq( a.size(), 14, "write after conversion" );
			a.remove( new Key( "k2" ) );
			eq( Arrays.toString( a.keys() ), Arrays.toString( keys( 1, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14 ) ), "delete after conversion" );
			// The arrays behind the converted holder stay frozen and empty, so nothing reads a dead slot
			eq( a.capacity(), 0, "converted holder has no pair capacity" );
		}
	}

	private static void resetClearsPublished() {
		KeyValueArrHashed a = build( true, 13 );
		int capacity = a.capacity();
		a.reset();
		if ( a.isSynced() ) throw new AssertionError( "published still set after reset" );
		if ( a.isConverted() ) throw new AssertionError( "converted holder survived reset" );
		eq( a.size(), 0, "size after reset" );
		// reset clears in place: the pool hands back the arrays it already owns
		eq( a.capacity(), capacity, "reset kept the arrays" );
		a.put( new Key( "k1" ), 1 );
		eq( a.get( new Key( "k1" ) ), 1, "reusable after reset" );
	}

	private static void resizeInPlaceWhenUnpublished() {
		KeyValueArrHashed a = new KeyValueArrHashed( 2 );
		a.put( new Key( "k1" ), 1 );
		a.put( new Key( "k2" ), 2 );
		KeyValueArrHashed copy = a.copyTo( 2 );
		int capacityBefore = a.capacity();
		a.put( new Key( "k3" ), 3 );
		if ( a.capacity() <= capacityBefore ) throw new AssertionError( "growth did not raise capacity" );
		// Same Holder object, swapped arrays: a copy taken before the growth still answers from the old arrays
		eq( copy.size(), 2, "the pre-growth copy is untouched" );
		eq( copy.get( new Key( "k3" ) ), KeyValueArrHashed.NOT_FOUND, "the pre-growth copy never sees the new pair" );
		eq( a.get( new Key( "k3" ) ), 3, "the grown holder answers the new pair" );
	}

	private static void resizePublishesWhenBound() {
		KeyValueArrHashed a = build( true, 2 );
		KeyValueArrHashed copy = a.copyTo( 2 );
		a.put( new Key( "k3" ), 3 );
		eq( a.getAt( 2 ), 3, "the bound holder answers the appended pair" );
		eq( copy.size(), 2, "a reader holding the old snapshot stays on a frozen array" );
		eq( copy.get( new Key( "k3" ) ), KeyValueArrHashed.NOT_FOUND, "the frozen snapshot never sees the new pair" );
		eq( Arrays.toString( copy.keys() ), Arrays.toString( keys( 1, 2 ) ), "the frozen snapshot keeps its own order" );
	}

	private static void concurrentBuild() {
		KeyValueArrHashed a = new KeyValueArrHashed( 0 );
		a.bind();
		int threads = 16;
		int each = 200;
		Thread[] ts = new Thread[threads];
		for ( int t = 0; t < threads; t++ ) {
			final int base = t * each;
			ts[t] = new Thread( () -> {
				for ( int i = 0; i < each; i++ ) {
					Key key = new Key( "t" + base + "_" + i );
					a.put( key, i );
					a.get( key );
					a.getAt( 0 );
					Object[] out = new Object[ 2 ];
					a.getAtPair( 0, out );
				}
			} );
		}
		for ( Thread t: ts ) t.start();
		for ( Thread t: ts ) {
			try {
				t.join();
			}
			catch ( InterruptedException e ) {
				throw new AssertionError( e );
			}
		}
		if ( a.size() != threads * each ) throw new AssertionError( "expected " + threads * each + " keys, got " + a.size() );
		Key[] keys = a.keys();
		if ( keys.length != threads * each ) throw new AssertionError( "keys count mismatch: " + keys.length );
		for ( Key k: keys ) if ( !k.key().startsWith( "t" ) ) throw new AssertionError( "corrupt key " + k );
	}

	private static void hashCollision() {
		KeyValueArrHashed a = new KeyValueArrHashed( 14 );
		a.bind();
		Key[] keys = new Key[ 14 ];
		for ( int i = 1; i <= 13; i++ ) {
			keys[ i ] = new Key( "k" + i );
			a.put( keys[ i ], i );
		}
		// Slot 0 is forced to carry slot 5's hash, so a k6 lookup masks slots 0 and 5 and slot 0 fails equals.
		a.collideHashes( 5, 0 );
		eq( a.get( keys[ 6 ] ), 6, "k6 resolves past the colliding slot 0" );
		if ( a.get( keys[ 1 ] ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "k1 resolved after its hash was replaced" );
		a.remove( keys[ 6 ] );
		if ( a.get( keys[ 6 ] ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "k6 still present after delete" );
		eq( a.size(), 12, "size after deleting the colliding pair member" );
		eq( Arrays.toString( a.keys() ), Arrays.toString( keys( 1, 2, 3, 4, 5, 7, 8, 9, 10, 11, 12, 13 ) ), "order after the delete" );
		eq( a.getAt( 4 ), 5, "positional 4 is k5 after the shift" );
		if ( a.get( keys[ 1 ] ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "k1 resolves after its hash was replaced by k6's" );
	}

	private static void iteratorWalk() {
		KeyValueArrHashed a = build( true, 13 );
		a.remove( new Key( "k2" ) );
		java.util.Iterator<java.util.Map.Entry<Key, Object>> it = a.entryIterator();
		java.util.Map.Entry<Key, Object> reused = null;
		int seen = 0;
		StringBuilder order = new StringBuilder();
		while ( it.hasNext() ) {
			java.util.Map.Entry<Key, Object> e = it.next();
			if ( reused != null && e != reused ) throw new AssertionError( "iterator allocated a new Entry at step " + seen );
			reused = e;
			order.append( e.getKey().key() ).append( "=" ).append( e.getValue() ).append( " " );
			seen++;
		}
		if ( seen != 12 ) throw new AssertionError( "walked " + seen + " pairs, expected 12" );
		StringBuilder want = new StringBuilder();
		for ( int i = 1; i <= 13; i++ ) {
			if ( i == 2 ) continue;
			want.append( "k" ).append( i ).append( "=" ).append( i ).append( " " );
		}
		if ( !order.toString().equals( want.toString() ) ) throw new AssertionError( "walk order: " + order + " != " + want );
		if ( it.hasNext() ) throw new AssertionError( "iterator still has a step after the walk" );
	}

	/**
	 * The accessors the shipped backend exposes but the spike never measured: {@code firstKey}, {@code lastKey},
	 * {@code keyIterator}, {@code valueIterator}, {@code clear} and {@code sync}. Each has a live arm and a
	 * converted arm, and both must agree - the converted arm walks the map, the live arm walks the pairs.
	 */
	private static void firstLastClearAndKeyWalk() {
		KeyValueArrHashed live = build( true, 13 );
		live.remove( new Key( "k2" ) );
		eq( live.firstKey().key(), "k1", "firstKey on a live holder" );
		eq( live.lastKey().key(), "k13", "lastKey on a live holder" );
		StringBuilder order = new StringBuilder();
		int seen = 0;
		for ( java.util.Iterator<Key> it = live.keyIterator(); it.hasNext(); ) {
			order.append( it.next().key() ).append( " " );
			seen++;
		}
		if ( seen != 12 ) throw new AssertionError( "keyIterator walked " + seen + " keys, expected 12" );
		if ( !order.toString().equals( "k1 k3 k4 k5 k6 k7 k8 k9 k10 k11 k12 k13 " ) ) throw new AssertionError( "key order: " + order );
		order.setLength( 0 );
		seen = 0;
		for ( java.util.Iterator<Object> it = live.valueIterator(); it.hasNext(); ) {
			order.append( it.next() ).append( " " );
			seen++;
		}
		if ( seen != 12 ) throw new AssertionError( "valueIterator walked " + seen + " values, expected 12" );
		if ( !order.toString().equals( "1 3 4 5 6 7 8 9 10 11 12 13 " ) ) throw new AssertionError( "value order: " + order );

		KeyValueArrHashed conv = build( false, 5 );
		conv.convert( true );
		if ( !conv.isConverted() ) throw new AssertionError( "convert did not publish a map" );
		eq( conv.firstKey().key(), "k1", "firstKey on a converted holder" );
		eq( conv.lastKey().key(), "k5", "lastKey on a converted holder" );
		order.setLength( 0 );
		seen = 0;
		for ( java.util.Iterator<Key> it = conv.keyIterator(); it.hasNext(); ) {
			order.append( it.next().key() ).append( " " );
			seen++;
		}
		if ( seen != 5 ) throw new AssertionError( "converted keyIterator walked " + seen + " keys, expected 5" );
		if ( !order.toString().equals( "k1 k2 k3 k4 k5 " ) ) throw new AssertionError( "converted key order: " + order );
		if ( conv.syncType() != 0 || conv.ordered() ) throw new AssertionError( "placeholder accessors answered non-trivially" );

		if ( conv.sync() ) throw new AssertionError( "sync() bound a converted holder" );
		KeyValueArrHashed unbound = new KeyValueArrHashed( 4 );
		if ( !unbound.sync() ) throw new AssertionError( "sync() refused an unbound holder" );
		if ( !unbound.isSynced() ) throw new AssertionError( "sync() did not bind" );

		live.clear();
		if ( live.size() != 0 ) throw new AssertionError( "clear left " + live.size() + " pairs" );
		if ( live.firstKey() != null || live.lastKey() != null ) throw new AssertionError( "clear did not empty the position reads" );
		if ( live.keyIterator().hasNext() || live.valueIterator().hasNext() ) throw new AssertionError( "clear left something to walk" );
		conv.clear();
		if ( !conv.isConverted() ) throw new AssertionError( "clear dropped the converted holder" );
		if ( conv.size() != 0 ) throw new AssertionError( "clear left " + conv.size() + " map entries" );
		if ( conv.firstKey() != null ) throw new AssertionError( "clear did not empty the converted walk" );
	}

	/**
	 * c7's contract. Reusing a caller array is the whole point of {@code keys( Key[] )}, so the identity of the
	 * returned array is load-bearing: it must BE {@code dst} when {@code dst} was big enough, and a fresh array of
	 * exactly {@code count} when it was not. The null terminator is what makes a reused long buffer a correct
	 * result, and the stale tail past {@code count} is the bug it prevents - a buffer filled by a larger scope,
	 * then handed to a smaller one, would otherwise read keys the scope no longer holds.
	 */
	private static void keysDstReusesAndTerminates() {
		KeyValueArrHashed a = build( false, 13 );
		Key[] want = a.keys();
		Key[] big = new Key[ 20 ];
		Key[] got = a.keys( big );
		if ( got != big ) throw new AssertionError( "a big-enough dst was not reused - returned " + System.identityHashCode( got ) );
		if ( got[ 13 ] != null ) throw new AssertionError( "dst[ 13 ] not null-terminated: " + got[ 13 ] );
		if ( got[ 14 ] != null ) throw new AssertionError( "null terminator at the wrong slot: dst[ 14 ] is " + got[ 14 ] );
		eqKeys( got, 13, want, "keys( dst )" );

		// exact length: no terminator is written, because the array IS the result
		Key[] exact = new Key[ 13 ];
		if ( a.keys( exact ) != exact ) throw new AssertionError( "exact-length dst was not reused" );
		if ( exact[ 12 ] == null ) throw new AssertionError( "exact-length dst did not fill the last slot" );

		// too small: allocation is the only correct answer, and it must be exact-sized, not dst.length
		Key[] small = new Key[ 4 ];
		Key[] grown = a.keys( small );
		if ( grown == small ) throw new AssertionError( "a too-small dst was reused - that cannot hold 13 keys" );
		if ( grown.length != 13 ) throw new AssertionError( "grown to " + grown.length + ", expected 13" );

		// the stale tail: fill the buffer from a 20-key scope, then read a 3-key scope through the same buffer
		KeyValueArrHashed wide = build( false, 20 );
		Key[] buf = new Key[ 20 ];
		wide.keys( buf );
		KeyValueArrHashed tiny = build( false, 3 );
		tiny.keys( buf );
		if ( buf[ 3 ] != null ) throw new AssertionError( "stale key past count: buf[ 3 ] is " + buf[ 3 ] );
		eqKeys( buf, 3, tiny.keys(), "reused buffer after a shrink" );

		// published holder and the converted map view must answer identically
		KeyValueArrHashed bound = build( true, 13 );
		Key[] buf2 = new Key[ 20 ];
		if ( bound.keys( buf2 ) != buf2 ) throw new AssertionError( "published keys( dst ) did not reuse dst" );
		eqKeys( buf2, 13, bound.keys(), "published keys( dst )" );
		if ( buf2[ 13 ] != null ) throw new AssertionError( "published keys( dst ) not terminated" );

		KeyValueArrHashed conv = build( true, 13 );
		conv.convert( true );
		Key[] buf3 = new Key[ 20 ];
		conv.keys( buf3 );
		eqKeys( buf3, 13, conv.keys(), "converted keys( dst )" );
		if ( buf3[ 13 ] != null ) throw new AssertionError( "converted keys( dst ) not terminated" );

		// the degenerate caller: a buffer of 1 against a 13-key scope allocates, and still answers correctly
		Key[] one = bound.keys( new Key[ 1 ] );
		eqKeys( one, 13, bound.keys(), "too-small published keys( dst )" );
	}


	// ---- the cascade: three probes, three modes ----
	//
	// These pin what the bench is allowed to conclude. If the modes ever agree on everything, CascadeBench measures
	// nothing and every delta it reports is noise.

	private static Cascade cascade( Cascade.ArgMode mode ) {
		Key[] declared = { new Key( "a1" ), new Key( "a2" ) };
		KeyValueArrHashed arg = KeyValueArrHashed.fill( declared, Cascade.NULL );
		KeyValueArrHashed local = new KeyValueArrHashed( 8 );
		local.putBlind( new Key( "shadowed" ), "fromLocal" );
		local.putBlind( declared[ 0 ], "localWins" );
		KeyValueArrHashed vars = new KeyValueArrHashed( 8 );
		vars.putBlind( new Key( "componentVar" ), "fromVariables" );
		return new Cascade( local, arg, vars, declared, mode );
	}

	/** local runs before arguments in UndefinedImpl, so a local of the same name wins. */
	private static void cascadeLocalFirst() {
		Object v = cascade( Cascade.ArgMode.EAGER ).get( new Key( "shadowed" ) );
		// "shadowed" is not a parameter, so this is local vs nothing - it must come from local
		eq( v, "fromLocal", "local answer" );

		Object a1 = cascade( Cascade.ArgMode.EAGER ).get( new Key( "a1" ) );
		eq( a1, "localWins", "a local set over a parameter must shadow it" );
	}

	/**
	 * A declared-but-unpassed parameter is Argument.NULL in the eager scope, and must answer the same in both lazy
	 * modes - it stops the walk and does NOT fall through to variables. That is the semantics variant B has to keep,
	 * and the reason it is not a free optimisation.
	 */
	private static void cascadeDeclaredStops() {
		Key a2 = new Key( "a2" );
		for ( Cascade.ArgMode m: Cascade.ArgMode.values() ) {
			Object v = cascade( m ).get( a2 );
			if ( v != Cascade.NULL ) throw new AssertionError( m + " answered " + v + " for an unpassed declared parameter, expected NULL" );
		}
	}

	/** An undeclared name misses local and arguments and is answered by variables. */
	private static void cascadeUndeclaredFalls() {
		for ( Cascade.ArgMode m: Cascade.ArgMode.values() ) {
			Object v = cascade( m ).get( new Key( "componentVar" ) );
			eq( v, "fromVariables", m + " did not fall through to variables" );
		}
	}

	/** LAZY_CREATE builds nothing until a probe local cannot answer. A local hit must never construct it. */
	private static void cascadeLazyBuilds() {
		Cascade lazy = cascade( Cascade.ArgMode.LAZY_CREATE );
		lazy.get( new Key( "shadowed" ) );
		if ( lazy.hasArgumentScope() ) throw new AssertionError( "a local hit built the argument scope" );
		// a2 is declared and not shadowed by local, so this probe has to reach the argument scope
		lazy.get( new Key( "a2" ) );
		if ( !lazy.hasArgumentScope() ) throw new AssertionError( "a probe past local did not build the argument scope" );
	}

	/** All three modes must agree on a value that was actually passed - otherwise the delta is a different lookup. */
	private static void cascadeModesAgree() {
		Key a1 = new Key( "a1" );
		Object eager = cascade( Cascade.ArgMode.EAGER ).get( a1 );
		Object skip = cascade( Cascade.ArgMode.SKIP_NULL ).get( a1 );
		Object lazy = cascade( Cascade.ArgMode.LAZY_CREATE ).get( a1 );
		// a1 is shadowed by local in this fixture, so all three answer from local
		eq( skip, eager, "SKIP_NULL vs EAGER" );
		eq( lazy, eager, "LAZY_CREATE vs EAGER" );
	}

	// ---- arm 3 gates ----
	//
	// The index answers from the snapshot it was built over, so every gate here is about the same thing from a
	// different side: an index that outlives a write is a wrong answer, not a slow one.

	/** Gate 1: the same collision round 41's validator compares keys for, resolved through the sidecar. */
	private static void sidecarCollisionStraddle() {
		KeyValueArrHashed a = build( true, 14 );
		Key[] keys = new Key[ 14 ];
		for ( int i = 1; i <= 13; i++ ) keys[ i ] = new Key( "k" + i );
		// Slot 0 carries slot 5's hash, so one lookup matches two slots and only one of them passes equals.
		a.collideHashes( 5, 0 );
		a.attachSidecar( Sidecar.capacityFor( 13, 0 ) );
		if ( !a.hasIndex() ) throw new AssertionError( "the index was not published" );
		eq( a.getArm( keys[ 6 ] ), 6, "k6 resolves past the colliding slot" );
		if ( a.getArm( keys[ 1 ] ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "k1 resolved through the index" );
	}

	/** Gate 2: any write that adds an entry the index never saw must drop it, and the read must stay correct. */
	private static void sidecarSelectivity() {
		KeyValueArrHashed a = build( true, 13 );
		Key k14 = new Key( "k14" );
		for ( int append: new int[] { 0, 1, 2 } ) {
			if ( append == 1 ) a.put( k14, 14 );
			if ( append == 2 ) a.remove( new Key( "k7" ) );
			if ( append > 0 && a.hasIndex() ) throw new AssertionError( "the index survived a write (append " + append + ")" );
			a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
			for ( int i = 1; i <= 13; i++ ) {
				if ( i == 7 && append >= 2 ) continue;
				// `build` stores the key's own number, so a delete shifts the positional index but never the values.
				// k3 was overwritten to 999 by the previous pass, so 999 is what it must answer from here on.
				int want = ( i == 3 && append > 0 ) ? 999 : i;
				eq( a.getArm( new Key( "k" + i ) ), want, "k" + i + " through the index (append " + append + ")" );
			}
			if ( append >= 1 ) eq( a.getArm( k14 ), 14, "k14 through a rebuilt index" );
			// An overwrite is an unmirrored write too, so it must drop the index rather than answer from it.
			a.put( new Key( "k3" ), 999 );
			if ( a.hasIndex() ) throw new AssertionError( "an overwrite kept the index" );
			eq( a.getArm( new Key( "k3" ) ), 999, "the overwritten value reads back" );
			// Re-attach at the arm's own capacity rule; the table is rebuilt every pass, so the next pass reads a
			// fresh index rather than one built over arrays a write already shifted.
			a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
		}
	}

	/** Gate 4: a pooled release must not leave a recycled holder carrying an index into somebody else's arrays. */
	private static void sidecarResetClears() {
		KeyValueArrHashed a = build( true, 13 );
		a.attachSidecar( Sidecar.capacityFor( 13, 0 ) );
		if ( !Integer.valueOf( 13 ).equals( a.getArm( new Key( "k13" ) ) ) ) throw new AssertionError( "k13 absent before the reset" );
		a.reset();
		if ( a.hasIndex() ) throw new AssertionError( "reset() left an index on the holder" );
		for ( int i = 1; i <= 13; i++ ) {
			if ( a.getArm( new Key( "k" + i ) ) != KeyValueArrHashed.NOT_FOUND ) {
				throw new AssertionError( "k" + i + " still resolves on a reset holder" );
			}
		}
	}

	/** Gate 5: an index must not perturb declaration order or positional reads, because `arguments` depends on both. */
	private static void sidecarKeepsOrder() {
		KeyValueArrHashed a = build( true, 13 );
		a.attachSidecar( Sidecar.capacityFor( 13, 0 ) );
		Key[] want = keys( 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13 );
		for ( int i = 0; i < 200; i++ ) a.getArm( new Key( "k" + ( ( i % 13 ) + 1 ) ) );
		eqKeys( a.keys(), 13, want, "order after 200 index reads" );
		for ( int i = 0; i < 13; i++ ) eq( a.getAt( i ), i + 1, "getAt " + i + " after the read storm" );
	}

	/**
	 * Gate 3: the seqlock invariant against a published index. Readers hold {@code Sidecar} references across writes
	 * that shift every index they describe, so a validated read is the only thing that keeps them honest - without
	 * one this gate returns another key's value rather than throwing.
	 */
	private static void sidecarUnderContention() {
		KeyValueArrHashed a = build( true, 64 );
		int readers = 8;
		boolean[] stop = new boolean[ 1 ];
		int[] wrong = new int[ 1 ];
		Thread[] ts = new Thread[ readers + 1 ];
		for ( int t = 0; t < readers; t++ ) {
			final int base = t * 8;
			ts[ t ] = new Thread( () -> {
				for ( int spin = 0; !stop[ 0 ]; spin++ ) {
					for ( int i = 0; i < 8; i++ ) {
						int idx = ( base + i ) % 64;
						// A concurrent delete legitimately answers NOT_FOUND; a value that belongs to another key is a
						// stale index, which is the failure this gate exists to catch.
						Object v = a.getArm( new Key( "k" + ( idx + 1 ) ) );
						if ( v != KeyValueArrHashed.NOT_FOUND && !Integer.valueOf( idx + 1 ).equals( v ) ) wrong[ 0 ]++;
					}
					if ( ( spin & 127 ) == 0 ) a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
				}
			} );
		}
		ts[ readers ] = new Thread( () -> {
			for ( int i = 0; i < 400; i++ ) {
				Key key = new Key( "c" + i );
				a.put( key, i );
				if ( ( i & 3 ) == 0 ) a.remove( key );
				if ( ( i & 7 ) == 0 ) a.remove( new Key( "k" + ( ( i % 64 ) + 1 ) ) );
				if ( ( i & 7 ) == 0 ) a.put( new Key( "k" + ( ( i % 64 ) + 1 ) ), ( i % 64 ) + 1 );
			}
			stop[ 0 ] = true;
		} );
		for ( Thread t: ts ) t.start();
		try {
			for ( Thread t: ts ) t.join( 10000 );
			stop[ 0 ] = true;
			for ( Thread t: ts ) t.join( 10000 );
		} catch ( InterruptedException e ) {
			throw new RuntimeException( e );
		}
		if ( wrong[ 0 ] > 0 ) throw new AssertionError( wrong[ 0 ] + " stale-index reads out of the seqlock arm" );
	}

	/**
	 * Gate 6: growth swaps the arrays inside the same holder, so an index built over the old capacity has to go.
	 * Fill to capacity-1, index it, then take exactly one append - that append both drops the index (every write
	 * does) and schedules the grow, so the gate is that the resize itself leaves nothing behind. A gate that
	 * indexed a half-full holder and then appended n times would pass without ever reaching {@code resize}.
	 */
	private static void sidecarGrowthDrops() {
		// unbound on purpose: only the unbound branch of resize swaps arrays in place. A bound holder publishes a
		// NEW Holder, whose sidecar is null by construction, so a bound gate passes whatever resize does.
		KeyValueArrHashed a = build( false, 3 );
		int capacity = a.capacity();
		for ( int i = 4; i <= capacity; i++ ) a.put( new Key( "k" + i ), i );
		if ( a.size() != capacity ) throw new AssertionError( "expected " + capacity + " entries, got " + a.size() );
		a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
		if ( !a.hasIndex() ) throw new AssertionError( "the index was not published" );
		// the one append that overflows: `put` drops the index, then `putHolder` calls grow -> resize
		a.put( new Key( "overflow" ), 999 );
		if ( a.capacity() <= capacity ) throw new AssertionError( "the append did not grow the holder" );
		if ( a.hasIndex() ) throw new AssertionError( "the index survived the grow" );
		// and the rebuilt index answers every key, old and new, across the swapped arrays
		a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
		for ( int i = 4; i <= capacity; i++ ) eq( a.getArm( new Key( "k" + i ) ), i, "k" + i + " after the grow" );
		eq( a.getArm( new Key( "overflow" ) ), 999, "the appended key after the grow" );
		if ( a.getArm( new Key( "absent" ) ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "absent key resolved" );
	}

	/**
	 * Gate 7: gate 6 proves {@code resize} drops the index. It does not prove anything about an index the caller
	 * <em>retains</em> across that grow, which is the shape every pooled refill takes: {@code PopulateBench}'s
	 * cursor cells re-point {@code data}/{@code hashes} by hand before clearing, because the arrays they index were
	 * swapped underneath them. A port that rebuilds or refills a retained table without calling
	 * {@link Sidecar#rebind} answers from arrays nobody writes and can index past the new length - and gate 6
	 * passes regardless, because it rebuilds through {@code attachSidecar} after the fill.
	 *
	 * <p>The gate therefore takes the retained reference through a real grow and reads through it. Two things it
	 * asserts that a rebuild would hide: the index is the same object (nothing silently rebuilt it) and it answers
	 * every key including the one that caused the grow.</p>
	 */
	private static void sidecarRebindSurvivesGrow() {
		// unbound for the same reason as gate 6: only that branch swaps arrays inside the same Holder
		KeyValueArrHashed a = build( false, 3 );
		if ( a.isSynced() ) throw new AssertionError( "the holder is synced, so resize publishes a new Holder and this gate proves nothing" );
		int capacity = a.capacity();
		for ( int i = 4; i <= capacity; i++ ) a.put( new Key( "k" + i ), i );
		a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
		Sidecar retained = a.sidecar();
		if ( retained == null ) throw new AssertionError( "the index was not published" );
		// the one append that overflows: put() drops the index, then putHolder -> grow -> resize swaps the arrays
		a.put( new Key( "overflow" ), 999 );
		if ( a.capacity() <= capacity ) throw new AssertionError( "the append did not grow the holder" );
		// the stale snapshot is the bug being fixed: the retained index still points at the pre-grow arrays. Read
		// the holder's own arrays, not a saved Holder, so this assertion cannot be satisfied by the Holder identity.
		KeyValueArrHashed.Holder after = a.holder();
		if ( retained.data == after.data ) throw new AssertionError( "the sidecar already points at the current arrays, so rebind proves nothing" );
		if ( retained.data.length == after.data.length ) throw new AssertionError( "the array length did not change, so this is not the same grow gate 6 covers" );
		retained.rebind( after.data, after.hashes );
		retained.clear();
		retained.insertAll( a.size() );
		for ( int i = 4; i <= capacity; i++ ) eq( retained.get( new Key( "k" + i ), new Key( "k" + i ).h64() ), i, "k" + i + " through the retained index" );
		eq( retained.get( new Key( "overflow" ), new Key( "overflow" ).h64() ), 999, "the appended key through the retained index" );
		if ( retained.get( new Key( "absent" ), new Key( "absent" ).h64() ) != KeyValueArrHashed.NOT_FOUND ) {
			throw new AssertionError( "absent key resolved through the retained index" );
		}
		// and the same table now answers the holder's own read, so the re-point and the shipped path agree
		a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
		for ( int i = 4; i <= capacity; i++ ) eq( a.getArm( new Key( "k" + i ) ), i, "k" + i + " through a rebuilt index" );
	}

	private static Key[] keys( int... vs ) {
		Key[] out = new Key[ vs.length ];
		for ( int i = 0; i < vs.length; i++ ) out[ i ] = new Key( "k" + ( vs[ i ] ) );
		return out;
	}

	/**
	 * Compare only the first {@code n} slots. A reused buffer is deliberately longer than the result it carries,
	 * so {@code Arrays.toString} on the whole array compares trailing slots the holder never wrote.
	 */
	private static void eqKeys( Key[] filled, int n, Key[] want, String what ) {
		if ( !Arrays.toString( Arrays.copyOf( filled, n ) ).equals( Arrays.toString( want ) ) ) {
			throw new AssertionError( what + ": " + Arrays.toString( Arrays.copyOf( filled, n ) ) + " != " + Arrays.toString( want ) );
		}
	}

	private static void eq( Object a, Object b, String what ) {
		if ( !a.equals( b ) ) throw new AssertionError( what + ": " + a + " != " + b );
	}

	// ---------------------------------------------------------------- ported Index gates
	// These run against IndexPort, the byte-equivalent copy of KeyValueHolder.Index. They exist because the port
	// shipped green and broken: at INDEX_THRESHOLD = 32 no CFML test builds an index, so nothing in Lucee's suite
	// can catch a zero-filled table or a dropped colliding slot. Each gate below fails on the exact bug it names.

	/**
	 * The bug that shipped: {@code new short[]} is zero-filled and 0 is a valid entry index, so omitting
	 * {@code Arrays.fill( slot, EMPTY )} makes every slot read as "entry 0 present". {@code insertSlot} then takes the
	 * occupied branch on its first probe and writes nothing - measured at 1 of 40 entries indexed. Every key is then
	 * reported absent while sitting in {@code data[]}.
	 */
	private static void portIndexesEveryEntry() {
		int n = 40;
		long[] hashes = new long[ n ];
		Object[] data = new Object[ n * 2 ];
		Key[] keys = new Key[ n ];
		for ( int i = 0; i < n; i++ ) {
			keys[ i ] = new Key( "a" + ( i + 1 ) );
			hashes[ i ] = keys[ i ].h64();
			data[ i * 2 ] = keys[ i ];
			data[ i * 2 + 1 ] = i + 1;
		}
		short[] slot = IndexPort.build( hashes, n );
		if ( slot == null ) throw new AssertionError( "build refused n=40, which is under the ceiling" );
		for ( int i = 0; i < n; i++ ) {
			Object v = IndexPort.probe( slot, hashes, data, n, keys[ i ], hashes[ i ] );
			if ( v == KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "key a" + ( i + 1 ) + " indexed but not found" );
			eq( v, i + 1, "a" + ( i + 1 ) + " resolves to its own value" );
		}
	}

	/**
	 * Gate 1's shape, against the ported insert. Two distinct keys whose hashes land on the same slot must occupy two
	 * slots: the port's {@code insertSlot} steps forward on an occupied slot. An early return there (which the port had)
	 * leaves the second key unindexed and the probe walks past it to EMPTY and answers NOT_FOUND.
	 * <p>
	 * The two keys share a <em>slot</em>, not a hash. {@code bench.Key.equals} compares {@code h64} only, mirroring
	 * {@code KeyImpl}'s fast path, so two distinct strings given one hash are indistinguishable in this model and could
	 * not test anything - the straddle has to come from a slot collision, exactly as {@code sidecarCollisionStraddle}
	 * gets it.
	 */
	private static void portSlotCollisionStraddle() {
		// hashes that differ but collide on the low bits, so a 16-slot table puts both at the same home slot
		long h1 = 0x1234L;
		long h2 = 0x1234L + 16L;
		Key a = new Key( "alpha", h1 );
		Key b = new Key( "beta", h2 );
		long[] hashes = { h1, h2 };
		Object[] data = { a, "A", b, "B" };
		short[] slot = IndexPort.build( hashes, 2 );
		int occupied = 0;
		for ( short s: slot ) if ( s >= 0 ) occupied++;
		eq( occupied, 2, "both straddling keys occupy a slot" );
		eq( IndexPort.probe( slot, hashes, data, 2, a, h1 ), "A", "alpha resolves from the first slot" );
		eq( IndexPort.probe( slot, hashes, data, 2, b, h2 ), "B", "beta resolves past alpha's slot" );
	}

	/**
	 * A miss must exit on the first EMPTY slot, not sweep {@code n}. That is where the arm's win over the scan lives,
	 * and it is also the behaviour that proves the table has empty slots rather than being zero-filled.
	 */
	private static void portMissExitsOnEmpty() {
		int n = 20;
		long[] hashes = new long[ n ];
		Object[] data = new Object[ n * 2 ];
		for ( int i = 0; i < n; i++ ) {
			Key k = new Key( "m" + i );
			hashes[ i ] = k.h64();
			data[ i * 2 ] = k;
			data[ i * 2 + 1 ] = i;
		}
		short[] slot = IndexPort.build( hashes, n );
		int empty = 0;
		for ( short s: slot ) if ( s == IndexPort.EMPTY ) empty++;
		if ( empty == 0 ) throw new AssertionError( "no EMPTY slot in a table at load factor <= 0.5" );
		Key absent = new Key( "zzz-absent" );
		eq( IndexPort.probe( slot, hashes, data, n, absent, absent.h64() ), KeyValueArrHashed.NOT_FOUND, "an absent key misses" );
		// the point of the name: the probe must stop on the first EMPTY, not sweep the table. A miss that walked
		// every slot would still answer NOT_FOUND, so the step count is the only thing that pins the behaviour - and
		// "less than n" is not that assertion, because a table is twice n and a probe that walked n-1 slots passes it.
		// Compute where the first EMPTY actually sits and require the probe to have stopped exactly there.
		int mask = slot.length - 1;
		int pos = ( int ) ( absent.h64() & mask );
		int firstEmpty = 0;
		while ( true ) {
			firstEmpty++;
			if ( slot[ pos ] == IndexPort.EMPTY ) break;
			pos = ( pos + 1 ) & mask;
		}
		int steps = IndexPort.probeSteps( slot, hashes, data, n, absent, absent.h64() );
		if ( steps != firstEmpty ) throw new AssertionError( "a miss walked " + steps + " slots but the first EMPTY sits at " + firstEmpty + " of " + slot.length + "; the probe swept or probeSteps drifted from probe" );
		if ( steps >= slot.length ) throw new AssertionError( "a miss walked the whole " + slot.length + "-slot table" );
	}

	/**
	 * The capacity rule and the ceiling, pinned to the shipped numbers: {@code 32 -> 64} is the last size that matches a
	 * presized holder, {@code 33 -> 128} is where the table diverges, and {@code MAX_INDEX_SLOTS} is 32_768 because a
	 * {@code short} slot stores an entry index and must stay non-negative at 16_383. Past the ceiling {@code build}
	 * returns null so the scan answers instead.
	 */
	private static void portCeilingAndCapacity() {
		int[][] want = { { 3, 16 }, { 5, 16 }, { 13, 32 }, { 30, 64 }, { 32, 64 }, { 33, 128 }, { 50, 128 }, { 100, 256 }, { 256, 512 }, { 512, 1024 } };
		for ( int[] w: want )
			eq( IndexPort.capacityFor( w[ 0 ] ), w[ 1 ], "capacityFor(" + w[ 0 ] + ")" );
		eq( IndexPort.capacityFor( 16_384 ), IndexPort.MAX_INDEX_SLOTS, "the largest table is addressable" );
		// the rejection is on CAPACITY, not count: capacityFor still answers a number past the ceiling, and build is
		// what refuses it. Asserting a count guard here would pin a shape the spec rejects (next step 6).
		if ( IndexPort.capacityFor( 16_385 ) <= IndexPort.MAX_INDEX_SLOTS ) throw new AssertionError( "16_385 would fit a short[] table" );
		if ( IndexPort.build( new long[ 16_385 ], 16_385 ) != null ) throw new AssertionError( "build published a table past the ceiling" );
		// termination for every int: both n << 1 and cap <<= 1 wrap negative at the top, which would spin forever
		for ( int huge: new int[] { Integer.MAX_VALUE / 2, Integer.MAX_VALUE / 2 + 1, Integer.MAX_VALUE - 1 } ) {
			int cap = IndexPort.capacityFor( huge );
			if ( cap <= 0 || cap > Integer.MAX_VALUE / 2 ) throw new AssertionError( "capacityFor(" + huge + ") = " + cap + ", which is not a usable table size" );
			if ( IndexPort.build( new long[ 1 ], huge ) != null ) throw new AssertionError( "build accepted " + huge + " entries" );
		}
		eq( IndexPort.capacityFor( 0 ), 16, "an empty holder still lands on the floor" );
	}

	/**
	 * A stale table must answer nothing rather than answering wrongly. This is the invariant the holder relies on when
	 * it drops the field instead of mirroring: a table built over a filled holder, then read against cleared pairs, has
	 * to miss - the {@code cur < count} guard is what keeps it from indexing past the new count.
	 */
	private static void portStaleTableAnswersNothing() {
		int n = 10;
		long[] hashes = new long[ n ];
		Object[] data = new Object[ n * 2 ];
		Key[] keys = new Key[ n ];
		for ( int i = 0; i < n; i++ ) {
			keys[ i ] = new Key( "s" + i );
			hashes[ i ] = keys[ i ].h64();
			data[ i * 2 ] = keys[ i ];
			data[ i * 2 + 1 ] = i;
		}
		short[] slot = IndexPort.build( hashes, n );
		Arrays.fill( hashes, 0L );
		Arrays.fill( data, null );
		for ( int i = 0; i < n; i++ )
			eq( IndexPort.probe( slot, hashes, data, 0, keys[ i ], keys[ i ].h64() ), KeyValueArrHashed.NOT_FOUND, "cleared slot " + i + " answers" );
	}
}
