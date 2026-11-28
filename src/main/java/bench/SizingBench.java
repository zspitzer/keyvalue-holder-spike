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
	KeyValueArrHashed pooled;
	// The instance the scope stored, and a different instance carrying the same h64
	Key[] sameKeys;
	Key[] otherKeys;
	String[] names;
	// Phase 6 item 5: the per-site template, built once per trial the way a UDFProperties builds one per function.
	Object[] templateData;
	long[] templateHashes;
	LinkedHashMap<Key, Object> linkedTemplate;

	/**
	 * Per-thread scratch, so a mutated holder is never shared across fork threads.
	 * <p>
	 * One instance per thread also makes cross-thread visibility a non-question: every field is confined to the thread
	 * that writes it, so the cell measures the holder and not a cache line bouncing between cores.
	 */
	@State( org.openjdk.jmh.annotations.Scope.Thread )
	public static class Scratch {

		KeyValueArrHashed pre;
		KeyValueArrHashed pooledNoToggle;
		KeyValueArrHashed pooledToggled;

		int cursor;

		/**
		 * Built once per thread, from the parent's key arrays. {@code pre} is presized to this param so its {@code reset}
		 * never grows it, which is what makes {@code putBlindOnly - resetOnly} a per-op delta rather than a resize.
		 */
		@Setup( org.openjdk.jmh.annotations.Level.Trial )
		public void setup( SizingBench b ) {
			pre = new KeyValueArrHashed( Math.max( b.occupancy, 1 ) );
			pre.putBlind( b.sameKeys[ 0 ], 0 );
			pooledNoToggle = b.newHolder( 16 );
			pooledToggled = b.newHolder( 16 );
		}
	}

	/** The outer trial state: keys, the bound source, and the template. Runs before any {@link Scratch#setup} because JMH builds a dependent state's parent first. */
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
		// Scratch holders are set up in {@link Scratch#setup}, once per thread, so the cells that mutate one never
		// share it across a fork's threads. `pooled` is mutated by neither of the cells that now own a copy of it.
		pooled = newHolder( 16 );
		// A template is keys and hashes only, with a LinkedHashMap twin so the pair says whether the win is the
		// holder's or the template idea's.
		KeyValueArrHashed t = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) t.putBlind( sameKeys[ i ], null );
		templateData = t.templateData();
		templateHashes = t.templateHashes();
		linkedTemplate = new LinkedHashMap<Key, Object>( Math.max( occupancy, 1 ) );
		for ( int i = 0; i < occupancy; i++ ) linkedTemplate.put( sameKeys[ i ], null );
	}

	private KeyValueArrHashed newHolder( int capacity ) {
		KeyValueArrHashed a = new KeyValueArrHashed( capacity );
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		return a;
	}

	// ---- key provenance ----
	//
	// The cursor lives on Scratch, not on this class: a field on a Scope(Benchmark) instance is read through JMH's
	// synchronized wrapper and every increment pays a monitor enter/exit, which is 10x the get it was meant to
	// shuffle. That was the flat ~13 ns floor on both get cells, not the scan.

	/** A compiled page hands the same {@code Key} instance back every access, so {@code KeyImpl.equals} short-circuits on identity. */
	@Benchmark
	public Object getSameInstance( Scratch s ) {
		return bound.get( sameKeys[ ( s.cursor++ & 0x7fffffff ) % sameKeys.length ] );
	}

	/** The floor: a distinct {@code Key} for the same string, which is what a key-cache miss produces. */
	@Benchmark
	public Object getDistinctInstance( Scratch s ) {
		return bound.get( otherKeys[ ( s.cursor++ & 0x7fffffff ) % otherKeys.length ] );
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

	// ---- the toggle: the one place a cell may deliberately touch a holder it did not allocate ----
	//
	// These two used to share one `pooled` field on the Benchmark-scoped instance, so every reset / ensureCapacity /
	// put was a store into memory another fork thread was reading, and the drift between them (~2%) was smaller than
	// that contention. Each now owns its own holder from {@link Scratch#setup}, so the only difference between the
	// pair is the flag and the branch it costs. **The ~0.18 ns/put figure both the spec and the README quote came
	// from the shared-field pair and has to be treated as unmeasured until this pair is re-run.**

	/** The toggle as {@code setPutBlind( true )} would actually be used: re-armed per put so every append is blind. */
	@Benchmark
	public void putBlindOnPooled( Scratch s, Blackhole bh ) {
		KeyValueArrHashed pooled = s.pooledToggled;
		pooled.reset();
		pooled.ensureCapacity( occupancy );
		for ( int i = 0; i < occupancy; i++ ) {
			pooled.setPutBlind( true );
			pooled.setEL( sameKeys[ i ], i + 1 );
		}
		bh.consume( pooled );
	}

	/** The same shape with no flag and no branch: the delta against {@link #putBlindOnPooled} is the toggle's whole cost. */
	@Benchmark
	public void putBlindPooledNoToggle( Scratch s, Blackhole bh ) {
		KeyValueArrHashed pooled = s.pooledNoToggle;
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
	public void resetOnly( Scratch s, Blackhole bh ) {
		KeyValueArrHashed pre = s.pre;
		pre.reset();
		bh.consume( pre );
	}

	/** One {@code put} (scan) on a holder holding one entry, after {@code reset}. */
	@Benchmark
	public void putScanOnly( Scratch s, Blackhole bh ) {
		KeyValueArrHashed pre = s.pre;
		pre.reset();
		pre.put( sameKeys[ 0 ], 1 );
		bh.consume( pre );
	}

	/** One {@code putBlind} on the same holder. Delta against {@link #putScanOnly} is a single scan. */
	@Benchmark
	public void putBlindOnly( Scratch s, Blackhole bh ) {
		KeyValueArrHashed pre = s.pre;
		pre.reset();
		pre.putBlind( sameKeys[ 0 ], 1 );
		bh.consume( pre );
	}

	/** One array store at a known slot — the absolute floor for any fill step. */
	@Benchmark
	public void setValueAtOnly( Scratch s, Blackhole bh ) {
		KeyValueArrHashed pre = s.pre;
		pre.setValueAt( 0, 1 );
		bh.consume( pre );
	}

	// ---- the map arm: two controls, not one ----
	//
	// `templateCopyLinked` alone cannot answer "is a template only cheap on a holder", because it pays the map's key
	// hash and bucket probe as well as the copy, so the gap it shows against `templateCopy` mixes two differences.
	// And nobody builds a LinkedHashMap template to clone it: the production shape is a fresh map, presized, filled
	// once. So the honest control is `presizedDirectFill`, and `templateCopyLinked` drops to a secondary question.

	/**
	 * The map arm's real baseline: a fresh {@code LinkedHashMap} sized so it never rehashes, filled with n puts.
	 * Same keys, same values, same construction — no template, because production has no template to copy.
	 */
	@Benchmark
	public void presizedDirectFill( Blackhole bh ) {
		// HashMap putMapEntries uses the same sizing rule, so this is the capacity a fair comparison needs; the
		// default 16 + 0.75 load factor would rehash twice on the way to 50 and inflate the arm.
		int cap = (int)( occupancy / 0.75f ) + 1;
		LinkedHashMap<Key, Object> m = new LinkedHashMap<Key, Object>( Math.max( cap, 16 ) );
		for ( int i = 0; i < occupancy; i++ ) m.put( sameKeys[ i ], i + 1 );
		bh.consume( m );
	}

	/** Secondary: copy a template map and overwrite the values. Answers "does a template help on a map at all", not "should we template". */
	@Benchmark
	public void templateCopyLinked( Blackhole bh ) {
		LinkedHashMap<Key, Object> copy = new LinkedHashMap<Key, Object>( linkedTemplate );
		for ( int i = 0; i < occupancy; i++ ) copy.put( sameKeys[ i ], i + 1 );
		bh.consume( copy );
	}

	// ---- item 5's unmeasured claims ----

	/**
	 * The same template copy against a key cache that has evicted: {@code otherKeys} are distinct instances carrying
	 * the same {@code h64}. The template holds the instances it was built from, so the fill must not consult the
	 * cache at all — if this cell tracks {@link #templateCopy}, the identity advantage is structural; if it drifts
	 * towards {@link #putScan}, the fill is resolving keys and something is wrong with the model.
	 */
	@Benchmark
	public void templateCopyWithDistinctKeys( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		a.fromTemplate( templateData, templateHashes );
		for ( int i = 0; i < occupancy; i++ ) a.setValueAt( i, otherKeys[ i ] );
		bh.consume( a );
	}

	// ---- item 1 on the ordered shape: NOT MEASURED HERE, and cannot be ----
	//
	// `arguments` is TYPE_KV_LINKED, where `getE(int)` indexes positions directly, so a blind append that lost order
	// would return the wrong argument with no error. This model has one holder shape and no type flag, so it cannot
	// tell the two apart and a `putBlindOrdered` cell here would be a copy of `putBlind` with a name promising more
	// than it delivers. That question belongs in the Lucee suite — `test/general/ScopeOrdering.cfc` plus a
	// `defineArguments` fill — not in a bench that does not model order. Recorded in the README rather than faked.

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
