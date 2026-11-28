package bench;

import java.util.LinkedHashMap;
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
	KeyValueArrHashed pre;
	KeyValueArrHashed pooled;
	// The instance the scope stored, and a different instance carrying the same h64
	Key[] sameKeys;
	Key[] otherKeys;
	String[] names;
	// Phase 6 item 5: the per-site template, built once per trial the way a UDFProperties builds one per function.
	Object[] templateData;
	long[] templateHashes;
	LinkedHashMap<Key, Object> linkedTemplate;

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
		// One holder reused by the *Only cells, presized to this param so reset() never grows it.
		pre = new KeyValueArrHashed( Math.max( occupancy, 1 ) );
		pre.putBlind( sameKeys[ 0 ], 0 );
		pooled = new KeyValueArrHashed( 16 );
		for ( int i = 0; i < occupancy; i++ ) pooled.put( sameKeys[ i ], i + 1 );

		// A template is keys and hashes only, with a LinkedHashMap twin so the pair says whether the win is the
		// holder's or the template idea's.
		KeyValueArrHashed t = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) t.putBlind( sameKeys[ i ], null );
		templateData = t.templateData();
		templateHashes = t.templateHashes();
		linkedTemplate = new LinkedHashMap<Key, Object>( Math.max( occupancy, 1 ) );
		for ( int i = 0; i < occupancy; i++ ) linkedTemplate.put( sameKeys[ i ], null );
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

	// ---- phase 6 gate: does the blind append pay, and what does the toggle cost? ----
	//
	// `putScan` vs `putBlind` sizes the duplicate scan, and `putBlindToggled` adds the flag test a public
	// setPutBlind( boolean ) would put on every setEL. Run them in one invocation so the numbers share the JIT
	// and the host: `java -jar target/benchmarks.jar "SizingBench.(putScan|putBlind|putBlindToggled|putBlindOnPooled|"
	// "templateCopy|templateCopyLinked|putScanOnly|putBlindOnly|resetOnly|setValueAtOnly)" -p occupancy=0,1,4,13,50`
	//
	// All blind cells fill a target that is empty by construction and whose keys are distinct by construction,
	// which is the only state where a blind append is legal. Nothing here proves the invariant holds at a real
	// call site; that argument is the spec's, not the bench's.
	//
	// SEE ALSO the *Only cells further down. The first run of this grid put the fill loop at ~8-13 ns/put at
	// n=50, which is far more than a blind append should cost. Those cells price a single put on a prebuilt
	// holder so the fill deltas can be read net of construction and of the loop itself. Trust the *Only numbers
	// for the per-op cost; treat the fill cells as end-to-end only.

	/** The scan variant: {@code put} as shipped, on a correctly presized holder. This is the baseline the pair is read against, not {@code presizeExact}'s siblings. */
	@Benchmark
	public void putScan( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	/** The same fill with the duplicate scan removed. The delta against {@link #putScan} is the whole of item 1's win, before any toggle exists. */
	@Benchmark
	public void putBlind( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) a.putBlind( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	/**
	 * The toggle as {@code setPutBlind( true )} would actually be used: a flag on the holder, read and cleared by every
	 * {@code setEL}. One volatile-free boolean field check and a branch per put, against the scan saved. If this does not
	 * beat {@link #putScan}, the toggle is dead and {@code putBlind} stays a direct call.
	 */
	@Benchmark
	public void putBlindToggled( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) {
			// re-armed per put: the first cut set it once, so it measured 1 blind + (n-1) scanning puts, which is
			// the one-shot shape the spec already argues against, not the cost of the branch
			a.setPutBlind( true );
			a.setEL( sameKeys[ i ], i + 1 );
		}
		bh.consume( a );
	}

	/** A pooled holder that still has the flag set after its pop, which is the state {@code ScopeFactory} has to manufacture. Re-armed per put for the same reason as above. */
	@Benchmark
	public void putBlindOnPooled( Blackhole bh ) {
		pooled.reset();
		pooled.ensureCapacity( occupancy );
		for ( int i = 0; i < occupancy; i++ ) {
			pooled.setPutBlind( true );
			pooled.setEL( sameKeys[ i ], i + 1 );
		}
		bh.consume( pooled );
	}

	/** The fill with no toggle and no construction: {@code reset} then n blind appends onto the pooled holder. */
	@Benchmark
	public void putBlindPooledNoToggle( Blackhole bh ) {
		pooled.reset();
		pooled.ensureCapacity( occupancy );
		for ( int i = 0; i < occupancy; i++ ) pooled.putBlind( sameKeys[ i ], i + 1 );
		bh.consume( pooled );
	}
	/**
	 * Phase 6 item 5: copy a per-site template and fill values by slot index, so no key is hashed, compared or looked up
	 * per call. {@code templateData} / {@code templateHashes} are built once per trial, which is what a
	 * {@code UDFProperties} would do once per function.
	 */
	@Benchmark
	public void templateCopy( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		a.fromTemplate( templateData, templateHashes );
		for ( int i = 0; i < occupancy; i++ ) a.setValueAt( i, i + 1 );
		bh.consume( a );
	}

	// ---- per-put isolation: is the fill loop's ~8 ns/put the put, or the harness? ----
	//
	// The first cut of these cells kept ONE holder in a Benchmark-scoped field, mutated it per op and returned it.
	// putBlindOnly came out at a flat 13.1 ns across all 15 iterations, which is ~30x what a three-store blind
	// append should cost, and stable enough to rule out noise: it measured the shared-field store and the return,
	// not the put. These are now State(Thread) with a Blackhole, and each op allocates nothing it does not have to.
	//
	// Read them as: resetOnly = the floor (reset + state access), putBlindOnly - resetOnly = the append,
	// putScanOnly - putBlindOnly = one scan, setValueAtOnly = one array store.

	/** The floor: {@code reset} on a one-entry holder plus the state access, with nothing else. */
	@Benchmark
	@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
	public void resetOnly( Blackhole bh ) {
		pre.reset();
		bh.consume( pre );
	}

	/** One {@code put} (scan) on a holder holding one entry, after {@code reset}. */
	@Benchmark
	public void putScanOnly( Blackhole bh ) {
		pre.reset();
		pre.put( sameKeys[ 0 ], 1 );
		bh.consume( pre );
	}

	/** One {@code putBlind} on the same holder. Delta against {@link #putScanOnly} is a single scan. */
	@Benchmark
	public void putBlindOnly( Blackhole bh ) {
		pre.reset();
		pre.putBlind( sameKeys[ 0 ], 1 );
		bh.consume( pre );
	}

	/** One array store at a known slot — the absolute floor for any fill step. */
	@Benchmark
	public void setValueAtOnly( Blackhole bh ) {
		pre.setValueAt( 0, 1 );
		bh.consume( pre );
	}

	/** The same shape on the map arm: build a LinkedHashMap from a template map and overwrite the values. This is the cell that says whether a template is only cheap on a holder. */
	@Benchmark
	public void templateCopyLinked( Blackhole bh ) {
		LinkedHashMap<Key, Object> copy = new LinkedHashMap<Key, Object>( linkedTemplate );
		for ( int i = 0; i < occupancy; i++ ) copy.put( sameKeys[ i ], i + 1 );
		bh.consume( copy );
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
