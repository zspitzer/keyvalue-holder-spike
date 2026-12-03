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
	}

	private static int capacityFor( int n ) {
		return (int) ( n / 0.75f ) + 8;
	}
}
