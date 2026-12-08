package bench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Scratch check for {@code KeyValueArrHashed.dedupeLastWins()}. Not part of the gates - run it by hand:
 *
 * <pre>java -cp target/benchmarks.jar bench.DedupeProbe</pre>
 *
 * <p>The spike's fill arms ({@code fnValues*}) only ever bench <b>all-distinct</b> keys, where dedupe is a no-op, so
 * the sweep's duplicate handling has never been exercised by anything. This compares it against a reference
 * (last-wins, declaration order preserved) over empty, distinct, duplicated, all-same and trailing-duplicate key sets.
 * The fill goes through putBlind, not put: put's in-place overwrite would dedupe the input before dedupe ever
 * sees it, and the duplicate lane - the only lane dedupe exists for - would go untested.
 */
public final class DedupeProbe {

	static int failures;

	public static void main( String[] args ) {
		check( "empty", new String[0] );
		check( "one", new String[] { "a" } );
		check( "distinct", new String[] { "a", "b", "c", "d" } );
		check( "adjacent dup", new String[] { "a", "a", "b" } );
		check( "last wins mid", new String[] { "a", "b", "a" } );
		check( "all same", new String[] { "x", "x", "x", "x" } );
		check( "first+last dup", new String[] { "a", "b", "c", "a" } );
		check( "trailing dup pair", new String[] { "a", "b", "c", "c" } );
		check( "interleaved", new String[] { "a", "b", "a", "b", "a" } );
		check( "dup head only", new String[] { "a", "a", "b", "c", "d" } );
		// The tail loop: slot 0's mask window is [1, 65), so a duplicate at index 66 is only
		// reachable by the [limit, n) tail scan. n = 67, past the 64-slot mask by construction.
		String[] tail = new String[ 67 ];
		tail[ 0 ] = "a";
		for (int i = 1; i < 66; i++) tail[ i ] = "k" + i;
		tail[ 66 ] = "a";
		check( "tail dup beyond mask window", tail );
		System.out.println( failures == 0 ? "PASS" : "FAIL (" + failures + ")" );
		if ( failures != 0 ) System.exit( 1 );
	}

	static void check( String label, String[] keys ) {
		KeyValueArrHashed h = new KeyValueArrHashed( Math.max( 16, keys.length * 2 ) );
		for (int i = 0; i < keys.length; i++)
			h.putBlind( new Key( keys[ i ] ), i );

		// the fill is blind: putBlind appends the duplicates, so dedupe sees them. The reference is the
		// struct's overwrite semantics dedupe has to reproduce - earliest position, last value.
		Map<String, Object> ref = new LinkedHashMap<String, Object>();
		for (int i = 0; i < keys.length; i++)
			ref.put( keys[ i ], i );

		int before = h.size();
		int report = h.dedupeLastWins();
		int after = h.size();

		List<String> want = new ArrayList<String>( ref.keySet() );
		List<String> got = new ArrayList<String>();
		for (Object k: h.keys())
			got.add( ( (Key) k ).toString() );

		boolean ok = after == want.size() && got.equals( want ) && report == before - after;
		if ( !ok ) {
			failures++;
			System.out.println( "FAIL " + label + " keys=" + java.util.Arrays.toString( keys ) );
			System.out.println( "   want " + want + "  got " + got + "  size " + before + "->" + after + " report " + report );
		}
		else System.out.println( "ok   " + label + "  " + before + "->" + after + " " + got );
	}
}
