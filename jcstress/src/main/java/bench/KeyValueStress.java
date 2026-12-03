package bench;

import static org.openjdk.jcstress.annotations.Expect.ACCEPTABLE;
import static org.openjdk.jcstress.annotations.Expect.ACCEPTABLE_INTERESTING;
import static org.openjdk.jcstress.annotations.Expect.FORBIDDEN;

import org.openjdk.jcstress.annotations.Actor;
import org.openjdk.jcstress.annotations.Arbiter;
import org.openjdk.jcstress.annotations.Description;
import org.openjdk.jcstress.annotations.JCStressTest;
import org.openjdk.jcstress.annotations.Outcome;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

import org.openjdk.jcstress.annotations.State;
import org.openjdk.jcstress.infra.results.LL_Result;
import org.openjdk.jcstress.infra.results.LLL_Result;
import org.openjdk.jcstress.infra.results.L_Result;

/**
 * jcstress for {@link KeyValueArrHashed}: pair publication, in-place update, delete compaction against a
 * positional read, growth (in place when unpublished, a new holder when published), the conversion boundary
 * against a reader holding the old holder, an iterator step against a delete, and reset against a read.
 *
 * Outcomes are encoded as Objects: the value read, "absent" for NOT_FOUND (which is also what an out-of-range
 * positional read answers), "null" for a leaked null slot, "err" for anything else. A half-written pair shows
 * up as null or as a value that no writer ever stored, so both are FORBIDDEN.
 *
 * Negative control: -Dkv.novalidate=true drops the epoch re-validation on reads.
 */
public final class KeyValueStress {

	private KeyValueStress() {}

	//
	// Keys are hoisted to statics. `new Key( ... )` runs the Wang-Stewart hash loop over the string, and an
	// @Actor executes millions of times per fork — constructing a key inside one both slows the run down and
	// pads the window between iterations, which is the opposite of what a race test wants.
	//
	static final Key K1 = new Key( "k1" );
	static final Key K2 = new Key( "k2" );
	static final Key K3 = new Key( "k3" );
	static final Key K4 = new Key( "k4" );
	static final Key K5 = new Key( "k5" );
	static final Key K6 = new Key( "k6" );
	static final Key K13 = new Key( "k13" );

	static KeyValueArrHashed of( int n ) {
		KeyValueArrHashed a = new KeyValueArrHashed( n );
		for ( int i = 0; i < n; i++ ) {
			a.put( new Key( "k" + ( i + 1 ) ), i + 1 );
		}
		a.bind();
		return a;
	}

	static Object code( Object v ) {
		if ( v == KeyValueArrHashed.NOT_FOUND ) return "absent";
		if ( v == null ) return "null";
		return v;
	}

	static Object codeAt( KeyValueArrHashed a, int index ) {
		try {
			return code( a.getAt( index ) );
		}
		catch ( RuntimeException e ) {
			return "err";
		}
	}

	static String join( Key[] keys ) {
		StringBuilder sb = new StringBuilder();
		for ( Key k: keys ) {
			if ( sb.length() > 0 ) sb.append( "," );
			sb.append( k.key() );
		}
		return sb.toString();
	}

	// ---- append publishes a whole pair ----

	@JCStressTest
	@Description( "append publishes [key, value] before count; a reader must never see the key with a stale value" )
	@Outcome( id = "absent, absent, null", expect = ACCEPTABLE, desc = "both reads ran before the append" )
	@Outcome( id = "absent, 13, null", expect = ACCEPTABLE, desc = "append landed between the two reads" )
	@Outcome( id = "13, 13, null", expect = ACCEPTABLE_INTERESTING, desc = "append landed before both reads" )
	@Outcome( id = "13, absent, null", expect = FORBIDDEN, desc = "positional read missed a key the first read already saw" )
	@Outcome( id = "null, null, null", expect = FORBIDDEN, desc = "a null pair leaked out" )
	@Outcome( expect = FORBIDDEN, desc = "anything else means a half-written pair" )
	@State
	public static class AppendPublishVsGet {

		final KeyValueArrHashed a = of( 12 );

		@Actor
		public void writer() {
			a.put( K13, 13 );
		}

		@Actor
		public void reader( LLL_Result r ) {
			r.r1 = code( a.get( K13 ) );
			r.r2 = codeAt( a, 12 );
			r.r3 = null;
		}
	}

	// ---- in-place update ----

	@JCStressTest
	@Description( "set on a live key bumps the epoch by 2; a reader gets either the old or the new value, never null" )
	@Outcome( id = "3", expect = ACCEPTABLE, desc = "before the update (of(5) seeds k3 = 3)" )
	@Outcome( id = "9", expect = ACCEPTABLE, desc = "after the update" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "value slot visible while being written" )
	@State
	public static class UpdateVsGet {

		final KeyValueArrHashed a = of( 5 );

		@Actor
		public void writer() {
			a.put( K3, 9 );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = code( a.get( K3 ) );
		}
	}

	// ---- delete compaction against a positional read ----

	@JCStressTest
	@Description( "remove shifts the live pairs left inside an odd epoch; position 1 is either k2 or k3, never null" )
	@Outcome( id = "2", expect = ACCEPTABLE, desc = "before the shift" )
	@Outcome( id = "3", expect = ACCEPTABLE, desc = "shift landed, position 1 is now k3" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "count shrank before the read" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "shifted slot visible mid-shift" )
	@State
	public static class DeleteShiftVsPositional {

		final KeyValueArrHashed a = of( 3 );

		@Actor
		public void writer() {
			a.remove( K2 );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = codeAt( a, 1 );
		}
	}

	// ---- an iterator step must not pair a shifted key with an unshifted value ----

	@JCStressTest
	@Description( "getAtPair reads both slots inside one epoch window; a delete mid-step must not pair k2's key with k3's value" )
	@Outcome( id = "k2, 2", expect = ACCEPTABLE, desc = "read before the shift" )
	@Outcome( id = "k3, 3", expect = ACCEPTABLE, desc = "read after the shift" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "count shrank before the read" )
	@Outcome( id = "k2, 3", expect = FORBIDDEN, desc = "shifted key paired with an unshifted value" )
	@Outcome( id = "k3, 2", expect = FORBIDDEN, desc = "unshifted key paired with a shifted value" )
	@Outcome( expect = FORBIDDEN, desc = "anything else means a torn pair" )
	@State
	public static class IteratorPairVsDelete {

		final KeyValueArrHashed a = of( 3 );

		@Actor
		public void writer() {
			a.remove( K2 );
		}

		@Actor
		public void reader( LL_Result r ) {
			Object[] out = new Object[ 2 ];
			if ( !a.getAtPair( 1, out ) ) {
				r.r1 = "absent";
				r.r2 = "absent";
				return;
			}
			// The result is serialized by jcstress, so record the key name, not the Key instance.
			r.r1 = ( (Key) out[ 0 ] ).key();
			r.r2 = code( out[ 1 ] );
		}
	}

	// ---- a full walk against a delete: the race IteratorPairVsDelete cannot see ----

	/**
	 * `IteratorPairVsDelete` reads ONE slot. A `for-in` walk steps slot to slot, so it can straddle a compaction
	 * shift mid-walk and emit a key from the pre-shift layout next to a key from the post-shift one. The two
	 * failures that matter are a key paired with the wrong value, and the same key emitted twice as it slides
	 * left. Neither is visible to a single-slot read, which is why this arm exists.
	 */
	@JCStressTest
	@Description( "a for-in walk racing a delete must pair every key with its own value and emit each key once" )
	@Outcome( id = "ok", expect = ACCEPTABLE, desc = "every step paired a key with its own value, no key twice" )
	@Outcome( id = "torn", expect = FORBIDDEN, desc = "a key paired with a value another slot owns" )
	@Outcome( id = "dup", expect = FORBIDDEN, desc = "the same key emitted twice in one walk" )
	@Outcome( id = "nullpair", expect = FORBIDDEN, desc = "a slot the count advertises but nothing filled" )
	@Outcome( expect = FORBIDDEN, desc = "anything else" )
	@State
	public static class WalkVsDelete {

		// capacity 4 pairs: k1..k4, so removing k2 compacts k3 and k4 down one slot under the walker
		final KeyValueArrHashed a = of( 4 );

		volatile String verdict;

		@Actor
		public void walker() {
			Set<String> seen = new HashSet<>();
			Iterator<Map.Entry<Key, Object>> it = a.entryIterator();
			while ( it.hasNext() ) {
				Map.Entry<Key, Object> e = it.next();
				// The Entry is reused across the walk, so both halves are read before the next step.
				String name = e.getKey().key();
				Object value = e.getValue();
				if ( !seen.add( name ) ) {
					verdict = "dup";
					return;
				}
				if ( value == null || value == KeyValueArrHashed.NOT_FOUND ) {
					verdict = "nullpair";
					return;
				}
				// of(4) stores k<N> -> N, so a value that is not its own key's number is a straddled pair
				if ( !Integer.valueOf( Integer.parseInt( name.substring( 1 ) ) ).equals( value ) ) {
					verdict = "torn";
					return;
				}
			}
			verdict = "ok";
		}

		@Actor
		public void deleter() {
			a.remove( K2 );
		}

		@Arbiter
		public void arbiter( L_Result r ) {
			r.r1 = verdict == null ? "err" : verdict;
		}
	}

	// ---- growth ----

	@JCStressTest
	@Description( "a published holder publishes a NEW snapshot on growth; a reader must see a complete array, not a half-copied one" )
	@Outcome( id = "4", expect = ACCEPTABLE, desc = "old snapshot still readable" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "new snapshot, key not yet appended" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "half-copied array published" )
	@State
	public static class GrowthVsGet {

		// capacity 4 pairs, so the 5th append grows
		final KeyValueArrHashed a = of( 4 );

		@Actor
		public void writer() {
			a.put( K5, 5 );
			a.put( K6, 6 );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = code( a.get( K4 ) );
		}
	}

	// ---- conversion boundary ----

	@JCStressTest
	@Description( "conversion publishes a new holder with a map and never clears the old arrays, so a reader sees either side" )
	@Outcome( id = "1", expect = ACCEPTABLE, desc = "either side answers" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "old arrays cleared" )
	@Outcome( id = "absent", expect = FORBIDDEN, desc = "new holder lost the pairs" )
	@Outcome( id = "err", expect = FORBIDDEN, desc = "map view threw" )
	@State
	public static class ConvertVsGet {

		final KeyValueArrHashed a = of( 13 );

		@Actor
		public void writer() {
			a.convert( true );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = code( a.get( K1 ) );
		}
	}

	/**
	 * The write side of the same boundary, and the arm that specifies what {@code KeyValueHolder.putLocked} must do.
	 * <p>
	 * A bound holder that converts under a racing writer has one required answer: the write is not lost. Ship's
	 * {@code putLocked} returns true when it finds {@code x.map != null} and writes nothing, so a put that raced a
	 * conversion is silently dropped - no exception, no log, the value simply is not there. This model writes to the
	 * map instead, so the arm pins the correct behaviour.
	 * <p>
	 * It cannot FAIL against this model by construction, which is the point: it is a specification, not a
	 * bug-catcher. Run it against a model that mirrors ship and it fails on "lost".
	 */
	@JCStressTest
	@Description( "a put racing a conversion must land in the map, never be dropped: ship's putLocked returns without writing" )
	@Outcome( id = "1", expect = ACCEPTABLE, desc = "the write landed" )
	@Outcome( id = "lost", expect = FORBIDDEN, desc = "converted holder discarded the write" )
	@Outcome( id = "err", expect = FORBIDDEN, desc = "map view threw" )
	@State
	public static class ConvertVsPut {

		final KeyValueArrHashed a = of( 13 );

		@Actor
		public void converter() {
			a.convert( true );
		}

		@Actor
		public void writer() {
			a.put( K2, 99 );
		}

		// An arbiter, not an actor: it runs after both actors finish, so seeing the pre-write value 2 is not
		// an interleaving, it is a dropped write. A concurrent reader would report 2 on every legitimate
		// read-before-write and turn this arm into a test of scheduling.
		@Arbiter
		public void reader( L_Result r ) {
			// whichever side survived the conversion must answer the written value, not the 2 it started with
			Object v = code( a.get( K2 ) );
			if ( Integer.valueOf( 99 ).equals( v ) ) r.r1 = "1";
			else if ( Integer.valueOf( 2 ).equals( v ) ) r.r1 = "lost";
			else r.r1 = v;
		}
	}

	// ---- reset against a read ----

	@JCStressTest
	@Description( "reset clears slots and count; ScopeFactory.recycle refuses bound scopes, so a reader sees either the live pair or nothing, never a half-cleared one" )
	@Outcome( id = "3", expect = ACCEPTABLE, desc = "read ran before the reset" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "read ran after the reset" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "value slot nulled while the count still advertised it" )
	@Outcome( expect = FORBIDDEN, desc = "anything else means reset mutated without a window" )
	@State
	public static class ResetVsGet {

		final KeyValueArrHashed a = of( 5 );

		@Actor
		public void writer() {
			a.reset();
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = code( a.get( K3 ) );
		}
	}

	// ---- arbiter: nothing leaked after both actors ----

	@JCStressTest
	@Description( "after a delete and a concurrent positional read, the scope still holds exactly 2 keys in order" )
	@Outcome( id = "k1,k3", expect = ACCEPTABLE, desc = "compacted order after both actors" )
	@Outcome( expect = FORBIDDEN, desc = "anything else means a pair leaked or duplicated" )
	@State
	public static class DeleteThenKeysArbiter {

		final KeyValueArrHashed a = of( 3 );

		@Actor
		public void writer() {
			a.remove( K2 );
		}

		@Actor
		public void reader() {
			a.getAt( 1 );
		}

		@Arbiter
		public void arbiter( L_Result r ) {
			r.r1 = join( a.keys() );
		}
	}

	// ---- compaction against an iterator: the arms the negative control must fail on ----

	@JCStressTest
	@Description( "keys() must not straddle a compaction shift: either the pre-shift or the post-shift array" )
	@Outcome( id = "k1,k2,k3", expect = ACCEPTABLE, desc = "scan ran before the shift" )
	@Outcome( id = "k2,k3", expect = ACCEPTABLE, desc = "scan ran after the shift" )
	@Outcome( expect = FORBIDDEN, desc = "duplicated, dropped or null key - scan read a half-shifted array" )
	@State
	public static class DeleteCompactionVsKeys {

		final KeyValueArrHashed a = of( 3 );

		@Actor
		public void writer() {
			a.remove( K1 );
		}

		@Actor
		public void reader( L_Result r ) {
			r.r1 = join( a.keys() );
		}
	}

	@JCStressTest
	@Description( "two positional reads must not straddle a shift: later reads can only see fewer keys" )
	@Outcome( id = "2, 3", expect = ACCEPTABLE, desc = "all reads ran before the shift" )
	@Outcome( id = "3, absent", expect = ACCEPTABLE, desc = "all reads ran after the shift" )
	@Outcome( id = "2, absent", expect = ACCEPTABLE, desc = "shift landed between the two loads of one iteration" )
	@Outcome( id = "3, 3", expect = FORBIDDEN, desc = "second load saw a slot the first already shifted past" )
	@Outcome( id = "violation.*", expect = FORBIDDEN, desc = "a duplicated or null positional read inside the loop" )
	@Outcome( expect = FORBIDDEN, desc = "anything else means a mid-shift slot leaked" )
	@State
	public static class DeleteCompactionVsGetAt {

		final KeyValueArrHashed a = of( 3 );

		@Actor
		public void writer() {
			a.remove( K1 );
		}

		@Actor
		public void reader( L_Result r ) {
			int bad = 0;
			String last = "absent, absent";
			for ( int i = 0; i < 32; i++ ) {
				String p1 = String.valueOf( codeAt( a, 1 ) );
				String p2 = String.valueOf( codeAt( a, 2 ) );
				if ( p1.equals( "3" ) && p2.equals( "3" ) ) bad++;
				if ( p1.equals( "null" ) || p2.equals( "null" ) ) bad++;
				last = p1 + ", " + p2;
			}
			r.r1 = bad == 0 ? last : "violation " + bad;
		}
	}

	@JCStressTest
	@Description( "delete then re-append reuses slot 0; get(k2) must never answer with k1's stale value" )
	@Outcome( id = "B", expect = ACCEPTABLE_INTERESTING, desc = "append visible to the reader" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "reader ran before the append" )
	@Outcome( id = "stale.*", expect = FORBIDDEN, desc = "k2 paired with k1's value, or a null value slot, inside the loop" )
	@Outcome( id = "A", expect = FORBIDDEN, desc = "k2's key paired with k1's value - the silent wrong answer" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "value slot visible before it was written" )
	@State
	public static class UpdatePairVsGet {

		final KeyValueArrHashed a = new KeyValueArrHashed( 16 );

		{ a.put( K1, "A" ); a.bind(); }

		@Actor
		public void writer() {
			a.remove( K1 );
			a.put( K2, "B" );
		}

		@Actor
		public void reader( L_Result r ) {
			int bad = 0;
			String last = "absent";
			for ( int i = 0; i < 32; i++ ) {
				String seen = String.valueOf( code( a.get( K2 ) ) );
				if ( seen.equals( "A" ) || seen.equals( "null" ) ) bad++;
				last = seen;
			}
			r.r1 = bad == 0 ? last : "stale " + bad;
		}
	}

	// ---- blind append vs publish (phase 6 item 1) ----
	//
	// Needed regardless of phase 6: the shipped `put` takes the same unpublished append path, so the shape already
	// exists. What phase 6 changes is the frequency, and that the writer no longer reads the slot it writes.
	//
	// The risk is the publish window. A writer sees `published == false`, appends to `hashes[n]` / `data[2n]` /
	// `data[2n+1]` / `count = n+1` while another thread runs `publish()` (release fence, then `published = true`).
	// On x86 that looks benign; on ARM those stores can be observed out of order relative to the publisher's release,
	// so a *half-written* pair can land in a holder a reader was already told was safe. x86 will never show it —
	// this arm exists for the `ubuntu-arm` runner.

	@JCStressTest
	@Description( "blind append racing publish: a reader that sees the published flag must never see the appended pair half-written" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "before the append is visible" )
	@Outcome( id = "B", expect = ACCEPTABLE, desc = "after the append" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "key slot visible with a null value" )
	@Outcome( id = "A", expect = FORBIDDEN, desc = "stale value under a key that was rewritten" )
	@Outcome( id = "err", expect = FORBIDDEN, desc = "a read threw" )
	@State
	public static class BlindAppendVsPublish {

		final KeyValueArrHashed a = new KeyValueArrHashed( 16 );

		{ a.put( K1, "A" ); }

		@Actor
		public void appender() {
			a.putBlind( K2, "B" );
		}

		@Actor
		public void publisher() {
			a.bind();
		}

		@Actor
		public void reader( L_Result r ) {
			Object k2 = code( a.get( K2 ) );
			Object k1 = code( a.get( K1 ) );
			r.r1 = k2;
			if ( "null".equals( k1 ) || "null".equals( k2 ) ) r.r1 = "null";
			else if ( "A".equals( k2 ) ) r.r1 = "A";
		}
	}


	// The same window, read the other way round: the reader first observes that the holder is published, then reads.
	// That is the assertion that matters — "if the scope escaped, the pair it contains must be whole". A stale-but-whole
	// value is fine; a visible key with a null or absent value is not.
	//
	// Expected to be invisible on x86 (stores are not reordered) and the reason the ARM job exists.
	@JCStressTest
	@Description( "publish observed, then read: a pair seen after the flag must never be half-written" )
	@Outcome( id = "sealed", expect = ACCEPTABLE, desc = "published and k1 whole" )
	@Outcome( id = "unpublished", expect = ACCEPTABLE, desc = "read before the flag was visible" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "published with a visible key but a null value" )
	@Outcome( id = "absent", expect = FORBIDDEN, desc = "published with a key the writer already stored missing" )
	@State
	public static class PublishThenRead {

		final KeyValueArrHashed a = new KeyValueArrHashed( 8 );

		@Actor
		public void writer() {
			a.putBlind( K1, "v1" );
			a.bind();
		}

		@Actor
		public void reader( L_Result r ) {
			if ( !a.isSynced() ) {
				r.r1 = "unpublished";
				return;
			}
			Object v = code( a.get( K1 ) );
			if ( "null".equals( v ) ) r.r1 = "null";
			else if ( "absent".equals( v ) ) r.r1 = "absent";
			else r.r1 = "sealed";
		}
	}
}
