package bench;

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
import org.openjdk.jmh.infra.Blackhole;

/**
 * The sizing question: what a scope costs before it holds anything, and where the parallel {@code long[]} earns
 * its keep. Two axes decide it.
 *
 * <ul>
 * <li><b>Provenance</b> — a compiled page hands the same {@code Key} instance back on every access (the static
 * {@code keys[]} array in the generated class), so {@code KeyImpl.equals} short-circuits on identity. A cache
 * miss past {@code lucee.cache.variableKeys} hands back a different instance with the same {@code h64}, which is
 * the floor the identity path cannot help.</li>
 * <li><b>Initial capacity</b> — exact pair count, a flat 16-pair floor, or a lazy start (capacity 0) that
 * grows through {@code KeyValueHolder.resize} and pays the copies.</li>
 * </ul>
 *
 * The lazy growth floor under test is {@link KeyValueArrHashed#LAZY_FLOOR}, set with {@code -J-Dkv.growfloor=16}.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Benchmark )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class SizingBench {

	@Param( { "0", "1", "3", "8", "13", "15", "50" } )
	int occupancy;

	KeyValueArrHashed bound;
	KeyValueArrHashed pooled;
	// The instance the scope stored, and a different instance carrying the same h64
	Key[] sameKeys;
	Key[] otherKeys;
	String[] names;

	int cursor;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		int lookups = Math.max( occupancy, 1 );
		names = new String[ lookups ];
		sameKeys = new Key[ lookups ];
		otherKeys = new Key[ lookups ];
		for ( int i = 0; i < lookups; i++ ) {
			names[ i ] = "k" + ( i + 1 );
			sameKeys[ i ] = new Key( names[ i ] );
			otherKeys[ i ] = new Key( names[ i ] );
		}
		bound = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) bound.put( sameKeys[ i ], i + 1 );
		bound.bind();
		// A pooled scope comes back at whatever its peak call sized it to, which is the ratchet reset does not undo.
		pooled = new KeyValueArrHashed( 16 );
		for ( int i = 0; i < occupancy; i++ ) pooled.put( sameKeys[ i ], i + 1 );
	}

	@Benchmark
	public Object getSameInstance() {
		return bound.get( sameKeys[ ( cursor++ & 0x7fffffff ) % sameKeys.length ] );
	}

	/** The floor: a distinct {@code Key} for the same string, which is what a key-cache miss produces. */
	@Benchmark
	public Object getDistinctInstance() {
		return bound.get( otherKeys[ ( cursor++ & 0x7fffffff ) % otherKeys.length ] );
	}

	// ---- initial capacity ----

	/** Presized to the pair count the page declares: no growth, no slack. */
	@Benchmark
	public void presizeExact( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	/** Today's blind floor: {@code Math.max( n * 2, 16 ) } on the first put. */
	@Benchmark
	public void presizeFloor16( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( 16 );
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	/** A lazy start (capacity 0) that grows through {@code resize} from the floor, so this cell is the growth-copy cost. */
	@Benchmark
	public void lazyStart( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( 0 );
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	/** Construction alone at occupancy 0 — is presizing cheaper than allocating nothing? */
	@Benchmark
	public void constructEmpty( Blackhole bh ) {
		bh.consume( new KeyValueArrHashed( occupancy ) );
	}

	// ---- pool reuse versus a fresh scope ----

	/** {@code reset()} on a warm holder, then refill. It clears in place, so no arrays are reallocated. The refill is inside the op, so both cells pay it. */
	@Benchmark
	public void resetThenFill( Blackhole bh ) {
		pooled.reset();
		for ( int i = 0; i < occupancy; i++ ) pooled.put( sameKeys[ i ], i + 1 );
		bh.consume( pooled );
	}

	@Benchmark
	public void freshThenFill( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( 16 );
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	// ---- growth: allocation per resize ----

	/** Fill past capacity on an UNpublished holder. The arrays swap inside the same {@code Holder}, so a growth is two arrays, not a {@code Holder} plus two. */
	@Benchmark
	public void growUnpublished( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( 4 );
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	/** The same fill on a published holder, which must keep publishing a NEW snapshot per growth. */
	@Benchmark
	public void growBound( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( 4 );
		a.bind();
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	/** Borrow from the pool and raise capacity through {@code ensureCapacity}, the path a recycled scope takes on a bigger hint. */
	@Benchmark
	public void ensureCapacityOnPooled( Blackhole bh ) {
		pooled.reset();
		pooled.ensureCapacity( occupancy );
		for ( int i = 0; i < occupancy; i++ ) pooled.put( sameKeys[ i ], i + 1 );
		bh.consume( pooled );
	}
}
