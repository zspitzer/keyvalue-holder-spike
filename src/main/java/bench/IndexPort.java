package bench;

import java.util.Arrays;

/**
 * A copy of {@code lucee.runtime.type.KeyValueHolder.Index} as ported in phase 12, so the ported shape's structural
 * invariants can be gated where Lucee's CFML suite cannot see them.
 *
 * <p>This exists because the port shipped green and broken once. {@code INDEX_THRESHOLD = 32} keeps the index dormant on
 * every scope the CFML suite builds, so a missing {@code Arrays.fill} and an early return on a colliding slot both passed
 * the entire suite. The gates in {@code Verify} run against <em>this</em> copy rather than {@link Sidecar}, because
 * {@code Sidecar} is the spike's shape (snapshot fields, {@code rebind}, unbounded probe) and the two have diverged where
 * it matters: the port steps forward on an occupied slot, where {@code Sidecar}'s insert already did and an early return
 * silently drops every key whose hash lands behind another.
 *
 * <h2>What this gate does and does not cover</h2>
 *
 * <p><strong>Not covered: publication.</strong> These methods take a bare {@code short[]}, so nothing here exercises the
 * {@code VarHandle.releaseFence()} and the ordering of {@code sidecar} against {@code count} that {@code commitBulk} uses
 * to publish the index, nor the {@code getBound} seqlock validation. Those are concurrency properties and they belong to
 * the spike's jcstress arms, not to a single-threaded structural gate.
 *
 * <p><strong>{@code DEAD} is unreachable and kept on purpose.</strong> In core an index is only ever built by
 * {@code commitBulk} over a holder {@code bulkHolder} has just proved empty, and every mutation clears the field rather
 * than editing the table, so no slot is ever tombstoned. It stays because the {@code EMPTY}/{@code DEAD} pair is the
 * reserved pair that caps the arm at 16_383 entries, and because the unreachability rests on a caller invariant this
 * class cannot see.
 *
 * <h2>Keeping this honest</h2>
 *
 * <p>Pinned to {@code lucee8 core/src/main/java/lucee/runtime/type/KeyValueHolder.java} on {@code LDEV-7005-bindable-scopes}.
 * {@code ci/mirror-drift.sh} diffs this file's {@code capacityFor}, {@code build}, {@code insertSlot} and {@code probe}
 * bodies against the ported hunk - a mirror that drifts silently is worse than no gate, because it still reads as
 * coverage. It runs from {@code verify.bat}, and as the {@code mirror drift} step of the {@code verify} job in
 * {@code .github/workflows/perf.yml}. It SKIPs on exit 0 when no core checkout is reachable, and
 * says so in the log rather than passing quietly. Change both files in the same commit or the check fails.
 */
final class IndexPort {

	private IndexPort() {}

	static final short EMPTY = -1;
	static final short DEAD = -2;

	/** Mirrors {@code KeyValueHolder.MAX_INDEX_SLOTS}: the largest {@code short[]} that keeps every index non-negative. */
	static final int MAX_INDEX_SLOTS = 32_768;

	/**
	 * Mirrors {@code KeyValueHolder.capacityFor}: next power of two at or above {@code 2n}, floored at 16. The doubling
	 * stops at {@link #MAX_INDEX_SLOTS} because both {@code n << 1} and {@code cap <<= 1} wrap negative past the int
	 * ceiling, which makes the comparison false and the loop spin forever. The refusal is on capacity, never on count.
	 */
	static int capacityFor( int n ) {
		int cap = 16;
		while ( cap - n < n && cap <= MAX_INDEX_SLOTS ) cap <<= 1;
		return cap;
	}

	/** Mirrors {@code Index.build}. Returns {@code null} past the ceiling, where the scan answers instead. */
	static short[] build( long[] hashes, int count ) {
		int cap = capacityFor( count );
		// the rejection is on capacity, which is what keeps this honest if the load factor ever changes
		if ( cap > MAX_INDEX_SLOTS ) return null;
		short[] slot = new short[ cap ];
		// the load-bearing line: a fresh short[] is zeroed, and 0 is a valid entry index, so without this every slot
		// reads as "entry 0 is present" and the build inserts nothing at all
		Arrays.fill( slot, EMPTY );
		for ( int i = 0; i < count; i++ )
			insertSlot( slot, hashes[ i ], i );
		return slot;
	}

	/** Mirrors {@code Index.insertSlot}. Steps forward on any occupied slot - no early return, or collisions are lost. */
	static void insertSlot( short[] slot, long hash, int entryIndex ) {
		int mask = slot.length - 1;
		int pos = ( int ) ( hash & mask );
		int tomb = -1;
		for ( int step = 0; step < slot.length; step++ ) {
			short cur = slot[ pos ];
			if ( cur == EMPTY ) {
				slot[ tomb >= 0 ? tomb : pos ] = ( short ) entryIndex;
				return;
			}
			if ( cur == DEAD ) {
				if ( tomb < 0 ) tomb = pos;
			}
			pos = ( pos + 1 ) & mask;
		}
		if ( tomb >= 0 ) slot[ tomb ] = ( short ) entryIndex;
	}

	/** Mirrors {@code Index.probe}: a miss exits on the first EMPTY slot rather than sweeping {@code n}. */
	static Object probe( short[] slot, long[] hashes, Object[] data, int count, Key key, long targetHash ) {
		int mask = slot.length - 1;
		int pos = ( int ) ( targetHash & mask );
		for ( int step = 0; step < slot.length; step++ ) {
			short cur = slot[ pos ];
			if ( cur == EMPTY ) return KeyValueArrHashed.NOT_FOUND;
			if ( cur >= 0 && cur < count ) {
				if ( hashes[ cur ] == targetHash && key.equals( data[ cur * 2 ] ) ) return data[ cur * 2 + 1 ];
			}
			pos = ( pos + 1 ) & mask;
		}
		return KeyValueArrHashed.NOT_FOUND;
	}

	/**
	 * The same probe, returning how many slots it visited. Exists so a gate can pin "a miss exits on the first EMPTY
	 * slot" - an answer alone cannot distinguish that from a full sweep, because both return NOT_FOUND. This is the
	 * instrument, not the shipped read: {@link #probe} stays byte-equivalent to core and is what the drift check
	 * compares, so the gate pins {@code probeSteps}'s walk and only proves {@code probe} agrees by construction.
	 * {@code probe}'s actual miss cost is measured by the {@code indexRead} miss cells, not by a structural gate.
	 */
	static int probeSteps( short[] slot, long[] hashes, Object[] data, int count, Key key, long targetHash ) {
		int mask = slot.length - 1;
		int pos = ( int ) ( targetHash & mask );
		for ( int step = 1; step <= slot.length; step++ ) {
			short cur = slot[ pos ];
			if ( cur == EMPTY ) return step;
			if ( cur >= 0 && cur < count ) {
				if ( hashes[ cur ] == targetHash && key.equals( data[ cur * 2 ] ) ) return step;
			}
			pos = ( pos + 1 ) & mask;
		}
		return slot.length;
	}
}