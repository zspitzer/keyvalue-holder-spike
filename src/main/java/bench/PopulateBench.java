package bench;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The cost of POPULATING a target: allocate it, then fill it with {@code size} entries. One build per invocation,
 * so the reported ns is the whole construction, not a per-op slice.
 *
 * <p>Why this is a separate class rather than cells on {@link ShapeBench}: {@code ShapeBench} states are built once
 * at {@code Level.Trial} and every cell reads them, so a build never appears inside a measurement there. Population
 * is the other half of the scope question - a scope is created per call, and the read matrix only ever prices a
 * target that already exists.</p>
 *
 * <p>Same seven columns as {@code ShapeBench}, same sweep, same presize rules, so a population number and a read
 * number for the same {@code n} can be added to get the cost of a scope's whole life. The {@code *Sync} columns pay
 * for {@code Collections.synchronizedMap} too, because {@code MapArr.bind} wraps at publication and a scope cannot
 * be published without it.</p>
 *
 * <p><b>Two deliberate exclusions.</b> Keys come from a {@code Level.Trial} pool reused by every invocation -
 * allocating them inside the op would fold argument-name construction into a storage number, and {@code ShapeBench}
 * uses the same convention, so the two tables stay comparable. Values are one shared {@link #SHARED_VALUE}, never
 * {@code i + 1}: an {@code Integer} outside the cache box would be a per-entry allocation sitting inside every
 * column and would make the holder look cheaper than it is. Both exclusions are the point of the table, not a
 * shortcut - this prices the storage, not the data.</p>
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 5 )
@Fork( 2 )
public class PopulateBench {

	/** One value instance for every entry, so the fill allocates the target and nothing else. */
	static final Object SHARED_VALUE = new Object();

	@Param( { "5", "8", "13", "30", "50", "100" } )
	int size;

	/** Trial-scoped and shared across threads: {@code Key} is immutable, and every op inserts without mutation. */
	Key[] keys;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void buildKeys() {
		keys = new Key[ size ];
		for ( int i = 0; i < size; i++ ) keys[ i ] = new Key( "k" + i );
	}


	// ---- the holder ----

	/** Construct and fill, never published. The shape during the call. */
	@Benchmark
	public Object populateHolderBare() {
		KeyValueArrHashed a = new KeyValueArrHashed( size + 16 );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], SHARED_VALUE );
		return a;
	}

	/** Construct, fill, then publish. Delta against {@link #populateHolderBare} is {@code bind()} on a populated holder. */
	@Benchmark
	public Object populateHolderBound() {
		KeyValueArrHashed a = new KeyValueArrHashed( size + 16 );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], SHARED_VALUE );
		a.bind();
		return a;
	}

	/** The shipped lazy start: {@code KeyValueArrHashed( 0 )} allocates nothing, every array comes from a grow. */
	@Benchmark
	public Object populateLazyHolderBare() {
		KeyValueArrHashed a = new KeyValueArrHashed();
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], SHARED_VALUE );
		return a;
	}

	// ---- the presized holder, sized by the fill rather than by the read bench ----

	/**
	 * Exact presize, ordinary {@code put}: the same fill as {@link #populateHolderBare} minus the read-bench
	 * headroom. This is the holder-vs-{@code HashMap} row the thesis needs, because {@code Hm} is presized by the
	 * JDK's own rule and this column is finally presized by the same quantity the caller knows.
	 */
	@Benchmark
	public Object populateHolderExact() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], SHARED_VALUE );
		return a;
	}

	/** Exact presize, blind fill. The floor the bulk primitive has to beat. */
	@Benchmark
	public Object populateHolderExactBlind() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		for ( int i = 0; i < size; i++ ) a.putBlind( keys[ i ], SHARED_VALUE );
		return a;
	}

	/**
	 * The same exact-presize fill through {@code putBlindStripped}: the guards off. This is the only leg that
	 * separates "blind" from "guarded" - {@link #populateHolderExactBlind} is the guarded floor, and the delta
	 * between the two is the map probe, the synced probe, the revalidate and the bounds check.
	 */
	@Benchmark
	public Object populateHolderStripped() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		for ( int i = 0; i < size; i++ ) a.putBlindStripped( keys[ i ], SHARED_VALUE );
		return a;
	}

	/**
	 * The cursor window plus the exact validator the caller can't prove it needs. The fill is Approach B -
	 * {@code beginBulk} hands over the arrays, the loop never touches volatile {@code h} or {@code count},
	 * {@code endBulk} publishes once - then the fill is checked in one pass instead of per entry:
	 * a triangular hash scan for duplicates and a {@code 0L} scan for a short fill. {@code KeyImpl.createHash64}
	 * clamps {@code 0L -> 1L}, so {@code 0L} is never a valid hash and the short-fill check cannot false-positive.
	 */
	@Benchmark
	public Object populateValidatedScan() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			hs[ i ] = k.h64();
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
		}
		int dup = 0;
		for ( int i = 1; i < size; i++ ) {
			long h = hs[ i ];
			if ( h == 0L ) dup |= 1;
			for ( int j = 0; j < i; j++ ) if ( hs[ j ] == h ) dup |= 1;
		}
		a.endBulk( x, size );
		// Keep the check from being eliminated: the keys are distinct, so this is always 0. What is being measured
		// is the cost of the pass, not the cost of finding something.
		sink = dup;
		return a;
	}

	/**
	 * The O(n) discriminator instead of the triangular scan: a slot-indexed first-seen table sized to
	 * {@code highestOneBit(n) << 2}, one compare and one store per entry. Beside {@link #populateValidatedScan},
	 * which is quadratic. This arm allocates an extra {@code long[]}, so its allocation row is the half that
	 * decides whether it ships - the holder's own pair arrays are 904 B at n=50 and 1,704 B at n=100, and the
	 * table is 128 B and 2,048 B respectively.
	 */
	@Benchmark
	public Object populateValidatedTable() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			hs[ i ] = k.h64();
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
		}
		int mask = ( Integer.highestOneBit( size ) << 2 ) - 1;
		long[] seen = new long[ mask + 1 ];
		int dup = 0;
		for ( int i = 0; i < size; i++ ) {
			long h = hs[ i ];
			int slot = (int) ( h & mask );
			if ( seen[ slot ] == h ) dup |= 1;
			seen[ slot ] = h;
		}
		a.endBulk( x, size );
		// Storing the hash means a genuine 64-bit collision reads as a duplicate; a shipped version compares the
		// key at that slot instead. What is measured here is the pass's cost, and the keys are distinct, so dup is 0.
		sink = dup;
		return a;
	}


	/**
	 * The cursor on a {@code reset()}ed pooled holder - the shape {@code ArgumentImpl} takes on a pool hit. Beside
	 * {@link #refillHolderBare}, which refills the same recycled target through ordinary {@code put}, so the delta
	 * is the hoisting and nothing else. Should report 0 B/op.
	 */
	@Benchmark
	public Object populateHolderCursor() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			hs[ i ] = k.h64();
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
		}
		a.endBulk( x, size );
		return a;
	}
	/**
	 * Leg A of phase 12: the cursor with the sidecar built in the same op. {@link #populateHolderCursor} is the
	 * incumbent, so the delta is the insert pass and nothing else. Batched after the array fill, not interleaved
	 * per entry — the point of the cell is whether a sidecar costs anything on the construction path at n=5, and
	 * batching is the shape {@code commit()} would take.
	 */
	@Benchmark
	public Object populateCursorSidecar() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		Sidecar s = new Sidecar();
		s.data = d;
		s.hashes = hs;
		s.slot = new short[ sidecarCapacity( size ) ];
		java.util.Arrays.fill( s.slot, Sidecar.EMPTY );
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			hs[ i ] = k.h64();
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
		}
		s.insertAll( size );
		a.endBulk( x, size );
		return a;
	}

	/**
	 * Leg A's variant: the insert fused into the fill loop instead of run as a second pass over {@code hashes[]}.
	 * {@link #populateCursorSidecar} reads the hashes twice; this reads them once. If the fused shape is not faster,
	 * the second pass is not the cost and leg A's delta is genuinely the probe.
	 */
	@Benchmark
	public Object populateCursorSidecarInterleaved() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		Sidecar s = new Sidecar();
		s.data = d;
		s.hashes = hs;
		s.slot = new short[ sidecarCapacity( size ) ];
		java.util.Arrays.fill( s.slot, Sidecar.EMPTY );
		int mask = s.slot.length - 1;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			long h = k.h64();
			hs[ i ] = h;
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
			int pos = ( int ) h & mask;
			while ( s.slot[ pos ] != Sidecar.EMPTY ) pos = ( pos + 1 ) & mask;
			s.slot[ pos ] = ( short ) i;
		}
		a.endBulk( x, size );
		return a;
	}

	private int sink;


	/**
	 * The toggle as it ships: {@code setPutBlind( true )} once, then {@code setEL} per entry. The window is one-shot,
	 * so only the first entry is blind and the rest take the scan. The point of the cell is to price that, not to
	 * assume the toggle covers a fill.
	 */
	@Benchmark
	public Object populateHolderExactToggled() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		for ( int i = 0; i < size; i++ ) a.setEL( keys[ i ], SHARED_VALUE );
		return a;
	}

	/**
	 * Presize through {@code ensureCapacity} instead of the constructor. Same array pair in steady state, but reached
	 * through a public method the caller can call after a borrow. The flag it clears is why the blind column is not
	 * repeated here: there is nothing to blind after the resize.
	 */
	@Benchmark
	public Object populateHolderEnsure() {
		KeyValueArrHashed a = new KeyValueArrHashed();
		a.ensureCapacity( size );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], SHARED_VALUE );
		return a;
	}

	/**
	 * One pass over the pair arrays, one {@code count} publish. Requires what {@code Verify} now asserts: distinct
	 * keys, exact capacity, unbound. If this does not beat {@link #populateHolderExactBlind} the primitive stays in
	 * the spike and never reaches the core.
	 */
	@Benchmark
	public Object populateHolderBulk() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		a.putBlindBulk( keys, size, SHARED_VALUE );
		return a;
	}


	/**
	 * Copy the per-site template and fill values by slot index. Beside {@link #populateHm} and
	 * {@link #populateHolderExactBlind}, so the 20% / 38% / 2.2x template claim is finally stated against a
	 * presized map rather than against a blind fill.
	 */
	@Benchmark
	public Object populateTemplateCopy() {
		KeyValueArrHashed a = KeyValueArrHashed.fromTemplate( templateData, templateHashes );
		for ( int i = 0; i < size; i++ ) a.setValueAt( i, SHARED_VALUE );
		return a;
	}

	Object[] templateData;
	long[] templateHashes;


	// ---- the maps ----

	@Benchmark
	public Object populateHm() {
		Map<Key, Object> m = new HashMap<Key, Object>( capacityFor( size ) );
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return m;
	}

	@Benchmark
	public Object populateHmSync() {
		Map<Key, Object> m = new HashMap<Key, Object>( capacityFor( size ) );
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return Collections.synchronizedMap( m );
	}

	/** The lazy {@code HashMap}: default constructor, then whatever growth the JDK decides. The holder has the same cell. */
	@Benchmark
	public Object populateLazyHm() {
		Map<Key, Object> m = new HashMap<Key, Object>();
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return m;
	}

	@Benchmark
	public Object populateLhm() {
		Map<Key, Object> m = new LinkedHashMap<Key, Object>( capacityFor( size ) );
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return m;
	}

	@Benchmark
	public Object populateLhmSync() {
		Map<Key, Object> m = new LinkedHashMap<Key, Object>( capacityFor( size ) );
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return Collections.synchronizedMap( m );
	}

	/** {@code MapArr}'s {@code Shape.CHM}: no wrapper, so the only column that never pays for a monitor. */
	@Benchmark
	public Object populateChm() {
		Map<Key, Object> m = new ConcurrentHashMap<Key, Object>( capacityFor( size ) );
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return m;
	}

	/**
	 * A populated holder released to the pool and refilled. Steady state, not a fresh target per invocation: {@code
	 * reset()} clears in place, so the capacity the holder grew to is what a borrowed scope starts with, and the
	 * refill sees the same shape the pool actually hands back. The result is unbound - only unbound scopes reach
	 * the pool - so this column is the bare one.
	 */
	@Benchmark
	public Object refillHolderBare() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], SHARED_VALUE );
		return a;
	}

	/** The same cycle on a {@code LinkedHashMap}: {@code clear()} plus a refill, against {@link #populateLhm}'s build. */
	@Benchmark
	public Object refillLhm() {
		Map<Key, Object> m = borrowedLhm;
		m.clear();
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return m;
	}

	/**
	 * Cost control, not a pooling claim: the target is built at trial and emptied inside the op, so the delta
	 * against {@link #populateHm} is the allocation and this cell alone is the insert loop.
	 */
	@Benchmark
	public Object refillHm() {
		Map<Key, Object> m = borrowedHm;
		m.clear();
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return m;
	}

	/** Same control for {@code MapArr}'s concurrent shape - the other shape that cannot recycle a node. */
	@Benchmark
	public Object refillChm() {
		Map<Key, Object> m = borrowedChm;
		m.clear();
		for ( int i = 0; i < size; i++ ) m.put( keys[ i ], SHARED_VALUE );
		return m;
	}

	/**
	 * Arm 3's build, cold: one {@code short[]} at ~2n plus one pass that probes and stores. Beside
	 * {@link #populateHm} and {@link #populateChm}, which are what {@code convert()} costs per entry - {@code Node}
	 * objects and a table - so the allocation rows here are the whole build bar, not a footnote to it.
	 */
	@Benchmark
	public Object buildSidecar() {
		return Sidecar.build( templateData, templateHashes, size, sidecarCapacity( size ) );
	}

	/**
	 * Arm 3 on a pooled cycle: the clear is the cost the draft's breakeven forgot, and it is the arm's allocation
	 * question answered in one row - it should read 0 B/op, because {@code reset()} and this array are both reused.
	 */
	@Benchmark
	public Object refillSidecar() {
		pooledSidecar.clear();
		pooledSidecar.insertAll( size );
		return pooledSidecar;
	}

	/**
	 * Leg A's pooled shape: the cursor refill with the sidecar cleared and rebuilt in the same op, against
	 * {@link #populateHolderCursor} and {@link #refillSidecar} as the two flanks. The two field stores are the
	 * re-publish a retained buffer needs if {@code beginBulk} hands back a different array pair — the invariant the
	 * spec names, priced here rather than hidden.
	 */
	@Benchmark
	public Object refillCursorSidecar() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		Sidecar s = pooledCursorSidecar;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			hs[ i ] = k.h64();
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
		}
		s.data = d;
		s.hashes = hs;
		s.clear();
		s.insertAll( size );
		a.endBulk( x, size );
		return a;
	}

	/**
	 * The pooled cycle with the insert fused into the fill, beside {@link #refillCursorSidecar}. Same question as
	 * {@link #populateCursorSidecarInterleaved}, on the recycled target where the clear walk dominates.
	 */
	@Benchmark
	public Object refillCursorSidecarInterleaved() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		Sidecar s = pooledCursorSidecar;
		// Re-point the retained sidecar before clearing it, exactly as the non-interleaved cell does: `beginBulk` can
		// hand back a different array pair, and a retained buffer that goes stale is a correctness bug, not a cost.
		s.data = d;
		s.hashes = hs;
		s.clear();
		int mask = s.slot.length - 1;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			long h = k.h64();
			hs[ i ] = h;
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
			int pos = ( int ) h & mask;
			while ( s.slot[ pos ] != Sidecar.EMPTY ) pos = ( pos + 1 ) & mask;
			s.slot[ pos ] = ( short ) i;
		}
		a.endBulk( x, size );
		return a;
	}

	/**
	 * {@link #refillCursorSidecarInterleaved} plus the one store {@code refillFloorSidecarInterleaved} has and it does
	 * not, so the pair differs by nothing else. r61's floor-vs-cursor refill gap was the only code difference between
	 * the two methods; if this cell reproduces it on arm64, every floor-vs-cursor build number in the spec is a
	 * publish-vs-no-publish number and has to be re-measured with both sides publishing.
	 */
	@Benchmark
	public Object refillCursorSidecarInterleavedPublishing() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		Sidecar s = pooledCursorSidecar;
		s.data = d;
		s.hashes = hs;
		s.clear();
		int mask = s.slot.length - 1;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			long h = k.h64();
			hs[ i ] = h;
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
			int pos = ( int ) h & mask;
			while ( s.slot[ pos ] != Sidecar.EMPTY ) pos = ( pos + 1 ) & mask;
			s.slot[ pos ] = ( short ) i;
		}
		a.endBulk( x, size );
		x.sidecar = s;
		return a;
	}

	/**
	 * The cold holder baseline: a fresh `KeyValueArrHashed` filled by the cursor, no sidecar.
	 * {@link #populateHolderCursor} and every other build cell in this leg reuse `borrowed`, so the floor cell's
	 * fresh-holder allocation had no same-pooling comparator - floor vs cursor cold was allocating-vs-probing.
	 * floor - this is the always-on index's real cold cost.
	 */
	@Benchmark
	public Object populateHolderCold() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			hs[ i ] = k.h64();
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
		}
		a.endBulk( x, size );
		return a;
	}

	/**
	 * Open question 4's cold construction: {@link #populateHolderCold} plus a {@code short[]} index published on the
	 * Holder rather than on a {@code Sidecar} object, fused into the same fill loop. The delta against
	 * {@code populateHolderCold} is the flat index's cold cost; the delta against
	 * {@link #populateCursorSidecarInterleaved} is the object and the two snapshot stores the flat shape does not pay.
	 */
	@Benchmark
	public Object populateFlatCold() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		short[] slot = Sidecar.newSlots( sidecarCapacity( size ) );
		int mask = slot.length - 1;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			long h = k.h64();
			hs[ i ] = h;
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
			int pos = ( int ) h & mask;
			while ( slot[ pos ] != Sidecar.EMPTY ) pos = ( pos + 1 ) & mask;
			slot[ pos ] = ( short ) i;
		}
		a.endBulk( x, size );
		// Published after the count, exactly as `refillCursorSidecarInterleavedPublishing` does it: an index that
		// describes entries the reader has not yet been told about is a correctness bug, not a speed question.
		x.flatSlot = slot;
		return a;
	}

	/**
	 * The flat shape's pooled cycle: {@link #refillCursorSidecarInterleaved} with the slots living on the Holder, so
	 * there is no object to allocate and no snapshot pair to re-point - the flat shape has no stale-reference hazard
	 * to guard against, because the arrays it indexes are the holder's own.
	 */
	@Benchmark
	public Object refillFlatInterleaved() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		// reset() drops the index today, but this cell must not depend on that: it reuses a pooled slot array over
		// the holder's own arrays, so a stale `flatSlot` left by the previous cycle would answer from a snapshot
		// this one never built. Clear it here rather than inheriting the guarantee from a different method.
		a.snapshot().flatSlot = null;
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		short[] slot = pooledFlatSlots;
		java.util.Arrays.fill( slot, Sidecar.EMPTY );
		int mask = slot.length - 1;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			long h = k.h64();
			hs[ i ] = h;
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
			int pos = ( int ) h & mask;
			while ( slot[ pos ] != Sidecar.EMPTY ) pos = ( pos + 1 ) & mask;
			slot[ pos ] = ( short ) i;
		}
		a.endBulk( x, size );
		x.flatSlot = slot;
		return a;
	}

	/**
	 * Leg B's construction, cold: the same interleaved fill as {@link #populateCursorSidecarInterleaved}, against a
	 * floor-capacity table ({@code FLOOR_SLOTS}) instead of one sized to {@code 2n}. The question is whether an
	 * always-on index costs more to allocate than it saves on the read - the {@code alloc.rate.norm} row is the
	 * answer, since a floor table at n=5 is the arm's whole per-scope garbage. Compare against
	 * {@link #populateHolderCold}, not against the pooled cursor cells.
	 */
	@Benchmark
	public Object populateFloorSidecarInterleaved() {
		KeyValueArrHashed a = new KeyValueArrHashed( size );
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		Sidecar s = new Sidecar();
		s.data = d;
		s.hashes = hs;
		s.slot = new short[ Sidecar.capacityFor( size, FLOOR_SLOTS ) ];
		java.util.Arrays.fill( s.slot, Sidecar.EMPTY );
		int mask = s.slot.length - 1;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			long h = k.h64();
			hs[ i ] = h;
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
			int pos = ( int ) h & mask;
			while ( s.slot[ pos ] != Sidecar.EMPTY ) pos = ( pos + 1 ) & mask;
			s.slot[ pos ] = ( short ) i;
		}
		a.endBulk( x, size );
		// Publish the index the way a port would, so the cold cell measures the whole shape, not a detached table.
		x.sidecar = s;
		return a;
	}

	/**
	 * Leg B's construction, pooled: the floor-capacity table cleared and refilled inside the op, beside
	 * {@link #refillCursorSidecarInterleaved}. The clear walk is O(capacity), so the floor is exactly what this
	 * cell prices - a 32-slot wipe on a 5-entry scope is the cost leg B trades the branch for.
	 */
	@Benchmark
	public Object refillFloorSidecarInterleaved() {
		KeyValueArrHashed a = borrowed;
		a.reset();
		KeyValueArrHashed.Holder x = a.beginBulk( size );
		long[] hs = x.hashes;
		Object[] d = x.data;
		Sidecar s = pooledFloorSidecar;
		s.data = d;
		s.hashes = hs;
		s.clear();
		int mask = s.slot.length - 1;
		for ( int i = 0; i < size; i++ ) {
			Key k = keys[ i ];
			long h = k.h64();
			hs[ i ] = h;
			d[ i * 2 ] = k;
			d[ i * 2 + 1 ] = SHARED_VALUE;
			int pos = ( int ) h & mask;
			while ( s.slot[ pos ] != Sidecar.EMPTY ) pos = ( pos + 1 ) & mask;
			s.slot[ pos ] = ( short ) i;
		}
		// The arm's whole point is that the index is reachable from the scope, so publish it the way a port would.
		a.endBulk( x, size );
		x.sidecar = s;
		return a;
	}

	/** Arm 3's table: next power of two at or above 2n, so the load factor stays at or below 0.5 at every size. */
	private static int sidecarCapacity( int n ) {
		return Sidecar.capacityFor( n, 0 );
	}

	/** Leg B's floor capacity, matching `ScanBench.FLOOR_SLOTS` - see {@code Sidecar.capacityFor}. */
	private static final int FLOOR_SLOTS = 32;

	private Sidecar pooledSidecar;
	/** The pooled arm's sidecar over the pooled *holder's* arrays, so leg A measures the insert against the same recycled target as {@link #populateHolderCursor}. */
	private Sidecar pooledCursorSidecar;
	/** Leg B's pooled target at the floor capacity, beside {@link #pooledCursorSidecar} at the exact one. */
	private Sidecar pooledFloorSidecar;
	/** Open question 4: the flat shape's pooled slot array, beside {@link #pooledCursorSidecar} - same capacity, no object. */
	private short[] pooledFlatSlots;

	private KeyValueArrHashed borrowed;
	private Map<Key, Object> borrowedLhm;
	private Map<Key, Object> borrowedHm;
	private Map<Key, Object> borrowedChm;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void buildPoolTargets() {
		// Both targets end the trial full, so the first refill is the same shape as the hundredth. The holder is
		// bound and then reset, because reset clears synced: that is the state a pool can actually hand back.
		borrowed = new KeyValueArrHashed( size + 16 );
		for ( int i = 0; i < size; i++ ) borrowed.put( keys[ i ], SHARED_VALUE );
		borrowed.bind();
		borrowed.reset();

		borrowedLhm = new LinkedHashMap<Key, Object>( capacityFor( size ) );
		for ( int i = 0; i < size; i++ ) borrowedLhm.put( keys[ i ], SHARED_VALUE );

		borrowedHm = new HashMap<Key, Object>( capacityFor( size ) );
		for ( int i = 0; i < size; i++ ) borrowedHm.put( keys[ i ], SHARED_VALUE );

		borrowedChm = new ConcurrentHashMap<Key, Object>( capacityFor( size ) );
		for ( int i = 0; i < size; i++ ) borrowedChm.put( keys[ i ], SHARED_VALUE );

		// The template the copy column reads: keys and hashes only, values null, built once per trial the way
		// UDFProperties would build one per function. Derived from a blind-filled exact holder so the copy sees
		// the same key instances a compiled page's static Key[] would give it.
		KeyValueArrHashed src = new KeyValueArrHashed( size );
		for ( int i = 0; i < size; i++ ) src.putBlind( keys[ i ], SHARED_VALUE );
		templateData = src.templateData();
		templateHashes = src.templateHashes();
		// Arm 3's pooled target: built once from the template, then cleared and refilled inside the op, which is
		// exactly what a scope that keeps its sidecar across reset() does.
		pooledSidecar = Sidecar.build( templateData, templateHashes, size, sidecarCapacity( size ) );
		// Leg A's pooled target: built over the holder's own arrays, before reset() zeroes them, so the retained
		// references are the ones the op will re-point. Building after reset would seed every slot from a zero hash.
		pooledCursorSidecar = Sidecar.build( borrowed.snapshot().data, borrowed.snapshot().hashes, size, sidecarCapacity( size ) );
		pooledFloorSidecar = Sidecar.build( borrowed.snapshot().data, borrowed.snapshot().hashes, size, Sidecar.capacityFor( size, FLOOR_SLOTS ) );
		// The flat shape's pooled target: one array, sized by the arm's own capacity rule, retained across reset().
		pooledFlatSlots = Sidecar.newSlots( sidecarCapacity( size ) );

	}

	private static int capacityFor( int n ) {
		return (int) ( n / 0.75f ) + 8;
	}
}
