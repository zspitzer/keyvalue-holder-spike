package bench;

import static org.openjdk.jcstress.annotations.Expect.ACCEPTABLE;
import static org.openjdk.jcstress.annotations.Expect.ACCEPTABLE_INTERESTING;
import static org.openjdk.jcstress.annotations.Expect.FORBIDDEN;

import org.openjdk.jcstress.annotations.Actor;
import org.openjdk.jcstress.annotations.Arbiter;
import org.openjdk.jcstress.annotations.Description;
import org.openjdk.jcstress.annotations.JCStressTest;
import org.openjdk.jcstress.annotations.Outcome;
import org.openjdk.jcstress.annotations.State;
import org.openjdk.jcstress.infra.results.LLL_Result;
import org.openjdk.jcstress.infra.results.L_Result;

/**
 * jcstress for KeyValueArr: pair publication, in-place update, delete compaction against a positional read,
 * growth publishing a new holder, and the conversion boundary against a reader holding the old holder.
 *
 * Outcomes are encoded as Objects: the value read, "absent" for NOT_FOUND, "null" for a leaked null slot,
 * "iae" for an out-of-range positional read, "err" for anything else. A half-written pair shows up as
 * null or as a value that no writer ever stored, so both are FORBIDDEN.
 *
 * Negative control: -Dkv.novalidate=true drops the epoch re-validation on reads.
 */
public final class KeyValueStress {

	private KeyValueStress() {}

	static KeyValueArr of( int n ) {
		KeyValueArr a = new KeyValueArr( n < 16 ? 16 : n * 2 );
		for ( int i = 1; i <= n; i++ ) {
			a.put( "k" + i, i );
		}
		a.bind();
		return a;
	}

	static Object code( Object v ) {
		if ( v == KeyValueArr.NOT_FOUND ) return "absent";
		if ( v == null ) return "null";
		return v;
	}

	static Object codeAt( KeyValueArr a, int index ) {
		try {
			return code( a.getAt( index ) );
		}
		catch ( IllegalArgumentException e ) {
			return "iae";
		}
		catch ( RuntimeException e ) {
			return "err";
		}
	}

	// ---- append publishes a whole pair ----

	@JCStressTest
	@Description( "append publishes [key, value] before count; a reader must never see the key with a stale value" )
	@Outcome( id = "12, absent, null", expect = ACCEPTABLE, desc = "reader ran before the append" )
	@Outcome( id = "13, 13, null", expect = ACCEPTABLE_INTERESTING, desc = "append landed between the reads" )
	@Outcome( id = "13, absent, null", expect = FORBIDDEN, desc = "key visible before its value - half-written pair" )
	@Outcome( id = "null, null, null", expect = FORBIDDEN, desc = "a null pair leaked out" )
	@State
	public static class AppendPublishVsGet {

		final KeyValueArr a = of( 12 );

		@Actor
		public void writer() {
			a.put( "k13", 13 );
		}

		@Actor
		public void reader( LLL_Result r ) {
			r.r1 = code( a.get( "k13" ) );
			r.r2 = codeAt( a, 13 );
		}
	}

	// ---- in-place update ----

	@JCStressTest
	@Description( "set on a live key bumps the epoch by 2; a reader gets either the old or the new value, never null" )
	@Outcome( id = "1", expect = ACCEPTABLE, desc = "before the update" )
	@Outcome( id = "9", expect = ACCEPTABLE, desc = "after the update" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "value slot visible while being written" )
	@State
	public static class UpdateVsGet {

		final KeyValueArr a = of( 5 );

		@Actor
		public void writer() {
			a.put( "k3", 9 );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = code( a.get( "k3" ) );
		}
	}

	// ---- delete compaction against a positional read ----

	@JCStressTest
	@Description( "remove shifts the live pairs left inside an odd epoch; position 2 is either k2 or k3, never null" )
	@Outcome( id = "2", expect = ACCEPTABLE, desc = "before the shift" )
	@Outcome( id = "3", expect = ACCEPTABLE, desc = "shift landed, position 2 is now k3" )
	@Outcome( id = "iae", expect = ACCEPTABLE, desc = "count shrank before the read" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "shifted slot visible mid-shift" )
	@State
	public static class DeleteShiftVsPositional {

		final KeyValueArr a = of( 3 );

		@Actor
		public void writer() {
			a.remove( "k2" );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = codeAt( a, 2 );
		}
	}

	// ---- growth publishes a new holder ----

	@JCStressTest
	@Description( "growth publishes a NEW holder; a reader must see a complete array, not a half-copied one" )
	@Outcome( id = "4", expect = ACCEPTABLE, desc = "old holder still readable" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "new holder, key not yet appended" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "half-copied array published" )
	@State
	public static class GrowthVsGet {

		// capacity 4 pairs, so the 5th append grows
		final KeyValueArr a = of( 4 );

		@Actor
		public void writer() {
			a.put( "k5", 5 );
			a.put( "k6", 6 );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = code( a.get( "k4" ) );
		}
	}

	// ---- conversion boundary ----

	@JCStressTest
	@Description( "conversion publishes a new holder with a map and never clears the old array, so a reader sees either side" )
	@Outcome( id = "1", expect = ACCEPTABLE, desc = "either side answers" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "old array cleared" )
	@Outcome( id = "absent", expect = FORBIDDEN, desc = "new holder lost the pairs" )
	@Outcome( id = "err", expect = FORBIDDEN, desc = "map view threw" )
	@State
	public static class ConvertVsGet {

		final KeyValueArr a = of( 13 );

		@Actor
		public void writer() {
			a.convert( true );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = code( a.get( "k1" ) );
		}
	}

	// ---- arbiter: nothing leaked after both actors ----

	@JCStressTest
	@Description( "after a delete and a concurrent positional read, the scope still holds exactly 2 keys in order" )
	@Outcome( id = "1,3", expect = ACCEPTABLE, desc = "compacted order after both actors" )
	@Outcome( expect = FORBIDDEN, desc = "anything else means a pair leaked or duplicated" )
	@State
	public static class DeleteThenKeysArbiter {

		final KeyValueArr a = of( 3 );

		@Actor
		public void writer() {
			a.remove( "k2" );
		}

		@Actor
		public void reader() {
			a.getAt( 2 );
		}

		@Arbiter
		public void arbiter( L_Result r ) {
			r.r1 = String.join( ",", a.keys() );
		}
	}
}
