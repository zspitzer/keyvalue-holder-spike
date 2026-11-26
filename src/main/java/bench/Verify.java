package bench;

import java.util.ArrayList;
import java.util.List;

/**
 * Correctness gate, run before any benchmark. Single-thread equivalence of the plain and published modes,
 * the positional invariant across a delete, delete-then-re-add tail order, and the conversion boundary.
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
		check( "conversion keeps order and the map view", Verify::conversion );
		check( "reset clears bound state", Verify::resetClearsPublished );
		check( "published mode under contention loses nothing", Verify::concurrentBuild );
		check( "hash collision still resolves the right key", Verify::hashCollision );

		if ( fails > 0 ) {
			System.out.println( "FAIL: " + fails );
			System.exit( 1 );
		}
		System.out.println( "PASS" );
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

	private static KeyValueArr build( boolean published, int n ) {
		KeyValueArr a = new KeyValueArr( n < 16 ? 16 : n * 2 );
		if ( published ) a.bind();
		for ( int i = 1; i <= n; i++ ) a.put( "k" + i, i );
		return a;
	}

	private static void equivalence() {
		for ( int n: new int[] { 0, 1, 5, 13, 30, 50 } ) {
			KeyValueArr plain = build( false, n );
			KeyValueArr bound = build( true, n );
			eq( plain.size(), bound.size(), "size at " + n );
			for ( int i = 1; i <= n; i++ ) {
				eq( plain.get( "k" + i ), bound.get( "k" + i ), "get k" + i );
				eq( plain.getAt( i ), bound.getAt( i ), "getAt " + i );
			}
			eq( plain.get( "absent" ), bound.get( "absent" ), "absent key" );
			eq( plain.keys(), bound.keys(), "keys at " + n );
		}
	}

	private static void positionalAfterDelete() {
		for ( boolean published: new boolean[] { false, true } ) {
			KeyValueArr a = build( published, 13 );
			a.remove( "k2" );
			eq( a.size(), 12, "size after delete" );
			eq( a.getAt( 1 ), 1, "position 1 is still k1" );
			eq( a.getAt( 2 ), 3, "position 2 shifted to k3" );
			eq( a.getAt( 12 ), 13, "last position is k13" );
			eq( a.keys(), list( 1, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13 ), "order after delete" );
			try {
				a.getAt( 13 );
				throw new AssertionError( "getAt past the end did not throw" );
			}
			catch ( IllegalArgumentException expected ) {
				// ArgumentImpl.getE(int) throws ExpressionException here (ArgumentImpl.java:427)
			}
		}
	}

	private static void reAddTailOrder() {
		for ( boolean published: new boolean[] { false, true } ) {
			KeyValueArr a = build( published, 5 );
			a.remove( "k2" );
			a.put( "k2", 22 );
			// LinkedHashMap semantics: a re-inserted key goes to the end
			eq( a.keys(), list( 1, 3, 4, 5, 2 ), "re-add lands at the tail" );
			eq( a.getAt( 5 ), 22, "position 5 is the re-added key" );
		}
	}

	private static void conversion() {
		for ( boolean published: new boolean[] { false, true } ) {
			KeyValueArr a = build( published, 13 );
			a.convert( true );
			if ( !a.isConverted() ) throw new AssertionError( "not converted" );
			eq( a.size(), 13, "size after conversion" );
			eq( a.getAt( 1 ), 1, "positional 1 after conversion" );
			eq( a.getAt( 13 ), 13, "positional 13 after conversion" );
			eq( a.keys(), list( 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13 ), "declaration order after conversion" );
			a.put( "k14", 14 );
			eq( a.size(), 14, "write after conversion" );
			a.remove( "k2" );
			eq( a.keys(), list( 1, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14 ), "delete after conversion" );
		}
	}

	private static void resetClearsPublished() {
		KeyValueArr a = build( true, 13 );
		a.reset( 16 );
		if ( a.isBound() ) throw new AssertionError( "published still set after reset" );
		if ( a.isConverted() ) throw new AssertionError( "converted holder survived reset" );
		eq( a.size(), 0, "size after reset" );
		a.put( "k1", 1 );
		eq( a.get( "k1" ), 1, "reusable after reset" );
	}

	private static void concurrentBuild() {
		KeyValueArr a = new KeyValueArr( 128 );
		a.bind();
		int threads = 16;
		int each = 200;
		Thread[] ts = new Thread[threads];
		for ( int t = 0; t < threads; t++ ) {
			final int base = t * each;
			ts[t] = new Thread( () -> {
				for ( int i = 0; i < each; i++ ) {
					a.put( "t" + base + "_" + i, i );
					a.get( "t" + base + "_" + i );
					a.getAt( 1 );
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
		List<String> keys = a.keys();
		if ( keys.size() != threads * each ) throw new AssertionError( "keys count mismatch: " + keys.size() );
		for ( String k: keys ) if ( !k.startsWith( "t" ) ) throw new AssertionError( "corrupt key " + k );
	}

	private static void hashCollision() {
		KeyValueArrHashed a = new KeyValueArrHashed( 32 );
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
		eq( a.keys(), list( 1, 2, 3, 4, 5, 7, 8, 9, 10, 11, 12, 13 ), "order after the delete" );
		eq( a.getAt( 5 ), 5, "positional 5 is k5 after the shift" );
		if ( a.get( keys[ 1 ] ) != KeyValueArrHashed.NOT_FOUND ) throw new AssertionError( "k1 resolves after its hash was replaced by k6's" );
	}

	private static List<String> list( int... vs ) {
		List<String> out = new ArrayList<String>( vs.length );
		for ( int v: vs ) out.add( "k" + v );
		return out;
	}

	private static void eq( Object a, Object b, String what ) {
		if ( !a.equals( b ) ) throw new AssertionError( what + ": " + a + " != " + b );
	}
}
