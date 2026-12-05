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

	/**
	 * An UNBOUND holder holding {@code n} entries, so a read takes {@code !synced -> scanSmall}. The discard arms need
	 * this: core's {@code discardBulk} runs during a fill, before {@code bind()}, and a bound holder's seqlock would
	 * validate away the very tear the arm exists to catch.
	 */
	static KeyValueArrHashed unbound( int n ) {
		KeyValueArrHashed a = new KeyValueArrHashed( n * 2 );
		for ( int i = 0; i < n; i++ ) a.put( new Key( "k" + ( i + 1 ) ), i + 1 );
		return a;
	}

	/**
	 * The deserialized shape: {@code n} entries whose keys all carry {@code h64 == 0}, exactly as a struct that
	 * crossed session or cluster serialization arrives - {@code KeyImpl.h64} is {@code transient}. Reads take
	 * {@code scanSmall}, because this holder is deliberately left unbound.
	 */
	static KeyValueArrHashed unboundZeroHash( int n ) {
		KeyValueArrHashed a = new KeyValueArrHashed( n * 2 );
		for ( int i = 0; i < n; i++ ) a.put( new Key( "k" + ( i + 1 ), 0L ), i + 1 );
		return a;
	}

	/** The probe the zero-hash arm scans with: a deserialized key, so {@code h64 == 0} and it compares equal to any
	 *  other deserialized key. */
	static final Key ZERO_HASH_PROBE = new Key( "absent", 0L );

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

	// ---- arm 3: an index published onto an unbound holder alongside a writer ----

	//
	// The hazard is NOT a torn `short[]`: the array is written before the field store that publishes it, and a
	// reader that sees the field sees the array. The hazard is `attachSidecar` not bumping the epoch, so a reader
	// can load the index reference AFTER a write has shifted the pairs, then validate against a FRESH odd-then-even
	// epoch and answer from a snapshot the write already invalidated. That is the failure the spike's own javadoc on
	// `attachSidecar` names, and `Verify.sidecarUnderContention` cannot catch it because Verify cannot force that
	// interleaving.
	//
	// An arbiter would be the tempting shape - read after both actors - but a stale-but-whole value is a legitimate
	// read whenever the write simply landed first, which is most interleavings. So this is an @Actor reader and the
	// forbidden outcomes are the ones no scheduling explains: a value that belongs to a DIFFERENT key, or a key the
	// holder already had and the index lost.
	@JCStressTest
	@Description( "an index attached and then invalidated by a write: a reader must never answer another key's value, and never lose a key the holder still holds" )
	@Outcome( id = "1", expect = ACCEPTABLE, desc = "read the pre-write value, or after the write landed" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "the drop beat the read, so the reader scanned and k2 is gone" )
	@Outcome( id = "other", expect = FORBIDDEN, desc = "a stale index answered a different key's value" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "a half-built index was published" )
	@State
	public static class AttachVsGet {

		final KeyValueArrHashed a = of( 13 );

		@Actor
		public void writer() {
			a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
			// every write drops the index; the reader below may have already loaded it
			a.remove( K2 );
		}

		@Actor
		public void reader( L_Result r ) {
			Object v = code( a.getArm( K2 ) );
			if ( "null".equals( v ) ) {
				r.r1 = "null";
				return;
			}
			// k2 is 2 by construction; anything else is a slot the index resolved to the wrong pair
			if ( v instanceof Integer && ( ( Integer ) v ).intValue() == 2 ) r.r1 = "1";
			else if ( "absent".equals( v ) ) r.r1 = "absent";
			else r.r1 = "other";
		}
	}

	//
	// The read side of the same window, without the drop in the way: the index is attached once and never
	// invalidated, and a second actor only appends. `put` drops the index at entry, so the append is visible to
	// the scan but not to an index a reader already loaded - which is why the outcome set allows the pre-append
	// answer and forbids only another key's value.
	@JCStressTest
	@Description( "an index read racing an append that drops it: the reader sees either key's own value or NOT_FOUND, never a neighbour's" )
	@Outcome( id = "ok", expect = ACCEPTABLE, desc = "k1 answered with its own value, or absent" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "a half-built index was published" )
	@Outcome( expect = FORBIDDEN, desc = "the index resolved k1 to a pair that is not k1's" )
	@State
	public static class AttachVsAppend {

		final KeyValueArrHashed a = of( 4 );

		@Actor
		public void writer() {
			a.put( K5, 5 );
			a.put( K6, 6 );
		}

		@Actor
		public void reader( L_Result r ) {
			a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
			Object v = code( a.getArm( K1 ) );
			if ( "null".equals( v ) ) r.r1 = "null";
			else if ( "absent".equals( v ) || Integer.valueOf( 1 ).equals( v ) ) r.r1 = "ok";
			else r.r1 = v;
		}
	}

	// ---- discardBulk against a scan: the duplicate arm of commitValidated ----

	//
	// `commitValidated` discards through `KeyValueHolder.discardBulk` (:748-757), which zeroes `hashes[i]`, nulls
	// both pair slots, and only after the loop publishes `count = 0` - no fence, no epoch bump. A reader on another
	// thread takes `!synced` -> `scanSmall`, which reads `hashes[i] == targetHash` and `key.equals( data[i*2] )` as
	// two independent loads while `count` is still above `i`. Two windows result:
	//
	//   1. torn pair - `hashes[i] = 0L` lands before `data[i*2] = null`, so a reader can match on hash and load a
	//      pair that is mid-teardown;
	//   2. zero-hash - KeyImpl's h64 is `transient`, so a deserialized key comes back with h64 == 0, and
	//      `KeyImpl.equals` short-circuits on `h64 == h64`. A cleared slot (`hashes[i] == 0`) therefore matches
	//      such a key, and `data[i*2]` is either the pre-discard key or null.
	//
	// Pre-existing, not caused by phase 9: `commitValidated` does this today. It is simply over `[0,0)` most of the
	// time because commit()-only publish leaves `count` at 0 until the fill lands. Phase 9's per-slot `count`
	// advance widens the window over `[0,n)` - it does not open it.
	//
	// Outcome set follows ConvertVsPut's reasoning: a write landing first is a legitimate ordering, so ACCEPT
	// NOT_FOUND and ACCEPT the correct value. FORBID anything no interleaving explains.
	//
	// NOTE - this arm does NOT catch "stale but whole". A reader that completes before the discard starts returns
	// the pre-discard pair, which is arguably wrong at the contract level (the fill was rejected) but is
	// indistinguishable from reading a millisecond earlier. That needs an @Arbiter over the post-state, which is a
	// different arm: see DiscardThenGetArbiter below.
	@JCStressTest
	@Description( "PRIMITIVE-LEVEL, not a CFML-reachable interleaving: discardBulk on an UNSYNCED holder handed to a second thread with no setBind(true). Proves the holder is not thread-safe; bulkHolder refuses synced holders, so no fill path reaches this" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "the discard won, the scan found nothing" )
	@Outcome( id = "1", expect = ACCEPTABLE, desc = "the scan completed before the discard reached that slot" )
	@Outcome( id = "other", expect = FORBIDDEN, desc = "a key resolved to a value another slot owns, or to a null pair" )
	@Outcome( id = "err", expect = FORBIDDEN, desc = "the scan threw" )
	@State
	public static class DiscardVsGet {

		// UNBOUND on purpose: core's discardBulk runs during a fill, before bind(), and the read that can tear is
		// `!synced -> scanSmall`. A bound holder would take getBound's seqlock, which validates and masks the tear -
		// the same mistake gate 6 and gate 7 each made once before.
		final KeyValueArrHashed a = unbound( 13 );

		@Actor
		public void discarding() {
			a.discardBulk( a.holder(), 13 );
		}

		@Actor
		public void reader( L_Result r ) {
			try {
				Object v = code( a.get( K3 ) );
				// k3 is 3 by construction. Any other Integer is a pair from a slot the scan should not have matched.
				if ( "absent".equals( v ) ) r.r1 = "absent";
				else if ( Integer.valueOf( 3 ).equals( v ) ) r.r1 = "1";
				else r.r1 = v;
			}
			catch ( RuntimeException e ) {
				r.r1 = "err";
			}
		}
	}

	//
	// The zero-hash variant, forced rather than hoped for: the reader holds a key whose h64 is 0 (what a
	// deserialized KeyImpl looks like), so `hashes[i] == 0L` on a slot the discard has already cleared is a hash
	// match, and `KeyImpl.equals` compares `h64 == h64` -> `0 == 0` -> true against ANY pair still holding a Key
	// with h64 0. The pair's value is therefore returned for a key that never owned it.
	//
	// The arm asserts the consequence, not the mechanism: the deserialized key must never be answered with a value
	// that belongs to one of the holder's live entries.
	@JCStressTest
	@Description( "PRIMITIVE-LEVEL, not a CFML-reachable interleaving: a zero-h64 key (deserialized KeyImpl) scanning a slot an unsynchronised discard just cleared must not inherit that slot's value" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "not found, the only correct answer for a key that was never stored" )
	@Outcome( id = "1", expect = FORBIDDEN, desc = "a cleared slot answered with a value - the slot's own, or a neighbour's" )
	@Outcome( expect = FORBIDDEN, desc = "any other value: the probe inherited a slot it never owned" )
	@State
	public static class DiscardVsZeroHashKey {

		// UNBOUND, and seeded with DESERIALIZED keys - all h64 == 0. Both halves are load-bearing:
		//
		//   - unbound, so the read is `!synced -> scanSmall` rather than getBound's validating seqlock;
		//   - every live key has h64 == 0, so once discardBulk zeroes `hashes[i]` the slot still satisfies
		//     `hashes[i] == 0 && probe.equals( data[i*2] )`, because KeyImpl.equals short-circuits on
		//     `h64 == h64` -> 0 == 0.
		//
		// With constructed keys this arm is VACUOUS: createHash64 never returns 0, so `0 == realHash` is false and
		// the equals guard blocks the match no matter what the discard does. That was measured - the arm passed
		// 18/18 against a getZeroHash that had been injected to match on hash alone. Seeding deserialized keys is
		// what gives the equals guard something to agree with.
		final KeyValueArrHashed a = unboundZeroHash( 13 );
		final Key probe = ZERO_HASH_PROBE;

		@Actor
		public void discarding() {
			a.discardBulk( a.holder(), 13 );
		}

		@Actor
		public void reader( L_Result r ) {
			try {
				Object v = a.getZeroHash( probe );
				if ( v == KeyValueArrHashed.NOT_FOUND ) r.r1 = "absent";
				else if ( v == null ) r.r1 = "err";
				else r.r1 = code( v );
			}
			catch ( RuntimeException e ) {
				r.r1 = "err";
			}
		}
	}

	// ---- publishSlot: count advancing per slot, on a holder that was never unpublished ----
	//
	// Phase 9's fix in core publishes a slow-lane fill from slot 1: `StructImpl.Batch.publishSlot()` writes
	// `x.count = i + 1` per slot with NO fence and NO epoch bump, on a holder `bulkHolder` accepted while it was
	// empty. Before the fix, `count` stayed 0 until `commit()`, so a concurrent reader scanned `[0,0)` and saw an
	// empty scope. Now it scans `[0, count)` over a range the writer is actively filling - and unlike `put`'s
	// append path, nothing fences the pair against the `count` that advertises it.
	//
	// `AppendPublishVsGet` is not this arm. There the writer goes through `put`, which is one writer under a
	// lazy lock. Here there is no lock and no ordering store - just `data[2i]`, `data[2i+1]`, `hashes[i]`, then
	// `count = i + 1`. On x86 the stores retire in order and this looks benign; on ARM the `count` store can be
	// observed before the pair it advertises, which is a reader matching a hash and loading a null value.
	//
	// The reader is `!synced -> scanSmall` on purpose. Any `bind()` in the reader hands it `getBound`'s
	// validating seqlock and masks the tear - the trap `of(n)` set for `DiscardVsGet` and gate 7 set for the
	// retained index. `unbound()` is the only constructor here.
	//
	// The published key is the LAST slot, so the window is the whole fill rather than one store. The writer starts
	// from whatever `count` it finds, so repeated iterations extend the fill instead of racing over the same slot.
	@JCStressTest
	@Description( "publishSlot advances count per slot with no fence: a mid-fill scan must never see a slot the count advertises with a null pair" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "the count had not reached the published slot, so the scan never looked at it" )
	@Outcome( id = "filled", expect = ACCEPTABLE, desc = "the pair and the count that advertises it were both visible" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "the count advertised a slot whose pair was not written yet" )
	@Outcome( id = "err", expect = FORBIDDEN, desc = "the scan threw" )
	@State
	public static class PublishVsGet {

		// UNBOUND, and sized so the fill never grows: a `resize` publishes a new snapshot by construction and would
		// mask the window with a legitimate ordering.
		final KeyValueArrHashed a = unbound( 4 );

		// The fill wraps rather than growing. `beginBulk` ensures capacity once, so an unclamped writer walks off
		// `hashes` after `capacity` iterations - an ArrayIndexOutOfBounds in the WRITER, which jcstress reports as a
		// crash and which says nothing about the tear. Growing instead would call `ensureCapacity` on an unbound
		// holder, and that swaps the arrays, which is precisely the `resize` drop this arm must not measure.
		//
		// The wrap does not clear the pairs, so a slot the fill has written once stays `filled` for the life of the
		// `@State`: after the first pass through [4,8) the writer only ever rewrites slots that already hold K13, and
		// the `null` outcome needs a pair that was never written. The window is therefore first-pass-per-state, which
		// is plenty across millions of states but means a green run is not evidence the window is rare - it is
		// evidence the state was warm. Same trap the discard arms hit twice.
		static final int SLOTS = 8;

		@Actor
		public void publishing() {
			KeyValueArrHashed.Holder x = a.beginBulk( 16 );
			int c = x.count;
			if ( c == SLOTS ) {
				// Restart at an empty count. Slots [0, SLOTS) are writable and no reader can be looking past that.
				x.count = 0;
				return;
			}
			// The pair stores, then the count store - the order publishSlot uses, and the one that leaves the pair
			// unreachable-by-fence. `++c` redder than the pair is the whole point of the arm.
			x.hashes[ c ] = K13.h64();
			x.data[ c * 2 ] = K13;
			x.data[ c * 2 + 1 ] = 13;
			x.count = ++c;
		}

		@Actor
		public void reader( L_Result r ) {
			try {
				Object v = code( a.get( K13 ) );
				if ( "absent".equals( v ) ) r.r1 = "absent";
				else if ( Integer.valueOf( 13 ).equals( v ) ) r.r1 = "filled";
				else r.r1 = v;
			}
			catch ( RuntimeException e ) {
				r.r1 = "err";
			}
		}
	}

	//
	// The same window with the index in it - the shape the port creates, and the arm it gains once `sidecar`
	// exists in core. It is written now, against a spike sidecar, because the hazard is not the index: it is that
	// `attachSidecar` builds over `count` and does not bump the epoch, so a reader can load an index built during a
	// fill that has since advanced. The holder is unbound and `getArm` takes its own `sidecar != null` branch, so
	// no seqlock validation sits in front of the tear.
	//
	// FORBID the two answers no interleaving explains: another key's value, and a null out of a slot the index
	// claims. ACCEPT "absent" and the pre-attach value - an index built a moment earlier is a legitimate read, and
	// a stricter set would make this a scheduling test rather than a memory-model one.
	@JCStressTest
	@Description( "an index attached over a holder a publishSlot fill is advancing: the probe must never answer another key's value, nor a null" )
	@Outcome( id = "1", expect = ACCEPTABLE, desc = "k1 answered with its own value" )
	@Outcome( id = "absent", expect = ACCEPTABLE, desc = "the drop or the fill beat the read" )
	@Outcome( id = "other", expect = FORBIDDEN, desc = "the index resolved k1 to a pair that is not k1's" )
	@Outcome( id = "null", expect = FORBIDDEN, desc = "a half-built index, or a torn pair behind a good slot, was published" )
	@State
	public static class AttachVsPublish {

		final KeyValueArrHashed a = unbound( 4 );

		@Actor
		public void publishing() {
			KeyValueArrHashed.Holder x = a.beginBulk( 16 );
			int c = x.count;
			if ( c == PublishVsGet.SLOTS ) {
				x.count = 0;
				return;
			}
			x.hashes[ c ] = K13.h64();
			x.data[ c * 2 ] = K13;
			x.data[ c * 2 + 1 ] = 13;
			x.count = ++c;
		}

		@Actor
		public void attachingReader( L_Result r ) {
			a.attachSidecar( Sidecar.capacityFor( a.size(), 0 ) );
			Object v = code( a.getArm( K1 ) );
			if ( "null".equals( v ) ) r.r1 = "null";
			else if ( "absent".equals( v ) ) r.r1 = "absent";
			else if ( Integer.valueOf( 1 ).equals( v ) ) r.r1 = "1";
			else r.r1 = "other";
		}
	}
}


