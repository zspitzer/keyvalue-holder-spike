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
		check( "conversion keeps order and the map view", Verify::conversion );
		check( "reset clears bound state and keeps the arrays", Verify::resetClearsPublished );
		check( "an unpublished resize swaps in place", Verify::resizeInPlaceWhenUnpublished );
		check( "a published resize publishes a new holder", Verify::resizePublishesWhenBound );
		check( "published mode under contention loses nothing", Verify::concurrentBuild );
		check( "hash collision still resolves the right key", Verify::hashCollision );
		check( "blind append keeps insertion order", Verify::blindKeepsOrder );
		check( "blind flag falls back once published", Verify::blindFallsBackWhenPublished );
		check( "a duplicate blind append corrupts visibly", Verify::blindDuplicateCorrupts );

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
		if ( !a.isBound() ) throw new AssertionError( "lost published state" );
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
		if ( a.isBound() ) throw new AssertionError( "published still set after reset" );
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


	private static Key[] keys( int... vs ) {
		Key[] out = new Key[ vs.length ];
		for ( int i = 0; i < vs.length; i++ ) out[ i ] = new Key( "k" + ( vs[ i ] ) );
		return out;
	}

	private static void eq( Object a, Object b, String what ) {
		if ( !a.equals( b ) ) throw new AssertionError( what + ": " + a + " != " + b );
	}
}
