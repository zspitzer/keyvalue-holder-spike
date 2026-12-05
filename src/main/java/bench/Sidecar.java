package bench;

/**
 * Arm 3 of phase 12 - an open-addressed {@code short[]} index over the holder's insertion-ordered pair array.
 * Spike only; nothing here is shaped for porting.
 *
 * The sidecar holds entry *indices*, never offsets: a slot stores {@code i}, and the pair lives at
 * {@code data[i * 2]} / {@code data[i * 2 + 1]}. Two negative values are reserved as sentinels ({@code EMPTY},
 * {@code DEAD}) so the index space stays non-negative, which is what caps the arm at 16384 entries on a signed
 * 16-bit array.
 *
 * The read is deliberately the minimum shape the arm can have: one {@code short} load, one long compare, and
 * {@code equals} only on the rare same-hash collision. A miss that hits an empty slot exits after the load.
 */
public final class Sidecar {

	static final short EMPTY = -1;
	static final short DEAD = -2;

	/**
	 * The arm's capacity rule: the next power of two at or above {@code 2n}, never below {@code minSlots}. One
	 * definition for both benches - leg B's floor-capacity question is exactly this parameter, and two copies of it
	 * would mean the leg-A capture and the leg-B capture sized different tables under the same name.
	 *
	 * @param n the entry count
	 * @param minSlots the capacity floor, 0 for no floor
	 * @return the table capacity
	 */
	static int capacityFor( int n, int minSlots ) {
		int cap = 16;
		while ( cap < n * 2 ) cap <<= 1;
		return cap < minSlots ? minSlots : cap;
	}
	/**
	 * The shared probe: one {@code short} load, one long compare, {@code equals} only on a same-hash collision. Both
	 * shapes - the {@code Sidecar} object and the index flattened onto the {@code Holder} - call this with the same
	 * arguments, so a flat-vs-sidecar delta is the pointer chase and nothing else. {@code slot}, {@code hashes} and
	 * {@code data} are read as three independent array references for exactly that reason.
	 */
	static Object probe( short[] slot, long[] hashes, Object[] data, Key key, long targetHash ) {
		int mask = slot.length - 1;
		int pos = ( int ) targetHash & mask;
		while ( true ) {
			short idx = slot[ pos ];
			if ( idx == EMPTY ) return KeyValueArrHashed.NOT_FOUND;
			if ( idx != DEAD && hashes[ idx ] == targetHash && key.equals( data[ idx * 2 ] ) ) return data[ idx * 2 + 1 ];
			pos = ( pos + 1 ) & mask;
		}
	}

	/** Insert entry {@code i} into {@code slot}, probing from {@code hash}. Assumes no duplicate key. */
	static void insertSlot( short[] slot, long[] hashes, int i, int mask ) {
		int pos = ( int ) hashes[ i ] & mask;
		// Tombstones are reused: without this, a remove/insert cycle leaves every slot occupied and the probe never
		// terminates. The first DEAD slot seen is the fallback target, EMPTY is preferred.
		int dead = -1;
		for ( int steps = 0; steps <= mask; steps++ ) {
			short idx = slot[ pos ];
			if ( idx == EMPTY ) {
				// The first tombstone on this probe path beats an empty slot further along: reusing it keeps the chain
				// short, and without it a remove/insert cycle accumulates DEAD slots that every later probe walks past.
				slot[ dead >= 0 ? dead : pos ] = ( short ) i;
				return;
			}
			if ( idx == DEAD && dead < 0 ) dead = pos;
			pos = ( pos + 1 ) & mask;
		}
		// No empty slot anywhere: reuse the first tombstone rather than spinning forever.
		slot[ dead ] = ( short ) i;
	}


	/** Entry indices in insertion order, kept parallel to the holder's arrays; {@code EMPTY} means "no entry here". */
	short[] slot;

	/** Snapshot references, loaded once per build so a read never touches the holder. */
	Object[] data;
	long[] hashes;

	/**
	 * Build the sidecar over a bound holder's snapshot. Capacity is the next power of two at or above
	 * {@code 2n}, which keeps the load factor at or below 0.5 for every n, and is the arm's whole allocation:
	 * one {@code short[]} array, no objects per entry.
	 *
	 * @return the built sidecar
	 */
	static Sidecar build( Object[] data, long[] hashes, int count, int capacity ) {
		Sidecar s = new Sidecar();
		s.data = data;
		s.hashes = hashes;
		s.slot = new short[ capacity ];
		java.util.Arrays.fill( s.slot, EMPTY );
		for ( int i = 0; i < count; i++ ) insert( s, i );
		return s;
	}

	/** Insert entry {@code i} into the table, probing from its hash. Assumes no duplicate key. */
	static void insert( Sidecar s, int i ) {
		insertSlot( s.slot, s.hashes, i, s.slot.length - 1 );
	}

	/**
	 * Remove entry {@code i} by tombstone. The holder's {@code remove} compacts {@code data[]}, which shifts every
	 * index the sidecar holds, so a port has to decide between tombstone-plus-compaction-with-index-fixup and
	 * tombstone-plus-no-compaction. This models the read degradation either way produces: a chain of {@code DEAD}
	 * slots that a lookup must walk past.
	 */
	void remove( int i ) {
		int mask = slot.length - 1;
		int pos = ( int ) hashes[ i ] & mask;
		// Bounded like `insertSlot`: with a load factor below 1.0 an EMPTY slot is always reachable, so the bound only
		// fires on a table that is all DEAD - where the unbounded probe would spin forever instead of failing.
		for ( int steps = 0; steps <= mask; steps++ ) {
			short idx = slot[ pos ];
			if ( idx == EMPTY ) return;
			if ( idx == i ) {
				slot[ pos ] = DEAD;
				return;
			}
			pos = ( pos + 1 ) & mask;
		}
	}

	/** Package-private so the build cells in `ScanBench` can drive a refill without going through `build`. */
	void insertAll( int count ) {
		for ( int i = 0; i < count; i++ ) insert( this, i );
	}

	/** @return the value for the key, or {@code NOT_FOUND} */
	Object get( Key key, long targetHash ) {
		return probe( slot, hashes, data, key, targetHash );
	}
	/**
	 * Re-point a retained index at the holder's current arrays. {@code resize} swaps both arrays inside the same
	 * unbound {@code Holder}, so an index built before a grow is pointing at arrays nobody writes any more and its
	 * {@code short[]} can index past the new length. It also indexes entries {@code clear()} alone never touches.
	 * The pooled cells do this by hand because their {@code beginBulk} can hand back a different array pair; a port
	 * that rebuilds or refills a retained index has to call this first, which is what
	 * {@code Verify.sidecarRebindSurvivesGrow} gates.
	 */
	void rebind( Object[] data, long[] hashes ) {
		this.data = data;
		this.hashes = hashes;
	}

	/**
	 * The pooled-cycle cost: the arm's clear. A pooled {@code reset()} reuses this array, so every request must
	 * wipe it before refilling - which is the cost the draft's breakeven formula forgot, and which round 36 already
	 * proved is the thing that dominates a short-window pooled arm.
	 */
	void clear() {
		java.util.Arrays.fill( slot, EMPTY );
	}
}
