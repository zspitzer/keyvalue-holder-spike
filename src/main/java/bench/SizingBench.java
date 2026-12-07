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

	// The default sweep is the SCOPE range. The n series wants 100..1000, and those belong to `ci/n-series.sh`,
	// which passes them with -p. Putting them here made a bare `run.bat scan SizingBench` 8x longer for cells that
	// never needed those sizes - JMH accepts -p values outside this list, so the default stays short.
	// fnValues* (the commitReverse threshold) wants 13..500 and passes its own -p.
	@Param( { "0", "1", "3", "8", "13", "15", "50" } )
	int occupancy;

	KeyValueArrHashed bound;
	// The instance the scope stored, and a different instance carrying the same h64
	Key[] sameKeys;
	Key[] otherKeys;
	String[] names;
	// Phase 6 item 5: the per-site template, built once per trial the way a UDFProperties builds one per function.
	Object[] templateData;
	long[] templateHashes;
	/** Built once per trial: the two get cells measure lookups only, never construction. */
	/** Built once per trial: the two get cells measure lookups only, never construction. */
	KeyValueArrHashed tpl;
	LinkedHashMap<Key, Object> linkedTemplate;
	/** The fnValues* cells: the FunctionValueImpl name+value pair the fill writes, one per key. */
	Object[] fnValues;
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
		KeyValueArrHashed pooled;
		/** Never filled: the borrow-and-return floor. */
		KeyValueArrHashed poolLifo;
		/** Filled and released each op, so the clear loop always has work. */
		KeyValueArrHashed poolCycle;
		/**
		 * Prefilled to {@code occupancy} at trial and never reset. The n-series probes read one op against a holder that
		 * already holds n entries, which the fill cells cannot do because they build the holder inside the op.
		 * {@code reset()} is deliberately NOT called per op: it keeps capacity but zeroes count, so the op would measure
		 * a put into an empty n-capacity holder, which is what {@code putScanOnly} already does.
		 */
		KeyValueArrHashed filled;
		/**
		 * The same prefilled holder, published. Per-thread, not the trial-scoped {@code bound}: a hit on the bound path
		 * writes an odd epoch, the slot and an even epoch (putLocked), so sharing one across fork threads would contend
		 * the epoch cache line and the cell would measure the bounce rather than the seqlock.
		 */
		KeyValueArrHashed filledBound;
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
			pooled = b.newHolder( 16 );
			poolLifo = b.newHolder( 16 );
			poolLifo.reset();
			poolCycle = b.newHolder( 16 );
			// filled via put(), not put (blind): the n-series asks about ordinary usage, and the scan is the cost under
			// test. Built at exact capacity so no grow() lands in the measurement.
			filled = b.newHolder( b.occupancy );
			filledBound = b.newHolder( b.occupancy );
			filledBound.bind();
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
		// every mutated holder now lives on {@link Scratch}: {@code pooled}, the two toggle holders and {@code pre}
		// A template is keys and hashes only, with a LinkedHashMap twin so the pair says whether the win is the
		// holder's or the template idea's.
		KeyValueArrHashed t = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) t.putBlind( sameKeys[ i ], null );
		templateData = t.templateData();
		templateHashes = t.templateHashes();
		KeyValueArrHashed fromTpl = KeyValueArrHashed.fromTemplate( templateData, templateHashes );
		for ( int i = 0; i < occupancy; i++ ) fromTpl.setValueAt( i, i + 1 );
		tpl = fromTpl;
		linkedTemplate = new LinkedHashMap<Key, Object>( Math.max( occupancy, 1 ) );
		for ( int i = 0; i < occupancy; i++ ) linkedTemplate.put( sameKeys[ i ], null );
		// the fnValues* cells write a name+value pair per slot; a boxed Integer is the cheapest stand-in for a
		// FunctionValueImpl and costs both arms identically
		fnValues = new Object[ lookups ];
		for ( int i = 0; i < lookups; i++ ) fnValues[ i ] = i + 1;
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

	/**
	 * The capacity {@code arguments} actually ships with, mirrored from {@code ArgumentImpl.java:95}:
	 * {@code Math.max( 8, Integer.highestOneBit( hint + 7 ) << 1 )}. A 13-argument UDF gets 32 slots, 50 gets 64.
	 * <p>
	 * This is a mirror, not a guess: if {@code ArgumentImpl.java:95} changes, this must change with it. Every
	 * {@code *Exact} and pooled cell in this class sizes to the pair count instead, which no shipped site does —
	 * those cells measure a shape production never produces.
	 */
	static int shippedCapacity( int hint ) {
		if ( hint < 0 ) return 16;
		return Math.max( 8, Integer.highestOneBit( hint + 7 ) << 1 );
	}

	/** The fill at the capacity {@code arguments} really allocates, so the delta against {@link #presizeExact} is the
	 *  slack, not a different algorithm. This is the baseline the phase 6 items should be read against. */
	@Benchmark
	public void presizeShipped( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( shippedCapacity( occupancy ) );
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

	/** {@link #putBlind} at the shipped capacity. The blind win was measured against exact sizing, which never
	 *  grows; at 32 slots for 13 entries the scan still scans 13, so this is the number a landing decision wants. */
	@Benchmark
	public void putBlindShipped( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( shippedCapacity( occupancy ) );
		for ( int i = 0; i < occupancy; i++ ) a.putBlind( sameKeys[ i ], i + 1 );
		bh.consume( a );
	}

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

	// ---- an argument scope for a function declared with no parameters ----
	//
	// `function getZac() {}` passes hint 0 to getArgumentInstance, and ArgumentImpl's floor turns that into
	// Math.max( 8, highestOneBit( 7 ) << 1 ) = 8 slots: Object[16] + long[8], about 80 bytes of arrays, for a
	// scope that defineArguments never writes to (its loop is over funcArgs, which is empty). On a pool miss
	// that allocation IS the whole cost of the call. On a pool hit ensureCapacity( 0 ) returns immediately and
	// it is free, so read these two against the pool cells, not against each other alone.

	/** What {@code getZac()} pays on a pool miss today: the ARGUMENT_MIN_CAPACITY floor of 8, never filled. */
	@Benchmark
	public void emptyArgScopeShipped( Blackhole bh ) {
		bh.consume( new KeyValueArrHashed( shippedCapacity( 0 ) ) );
	}

	/** The same call with the floor removed: two empty arrays, growing to LAZY_FLOOR only if something is put. */
	@Benchmark
	public void emptyArgScopeLazy( Blackhole bh ) {
		bh.consume( new KeyValueArrHashed( 0 ) );
	}

	// ---- pool reuse versus a fresh scope ----

	/** {@code reset()} on a warm holder, then refill. It clears in place, so no arrays are reallocated. The refill is inside the op, so both cells pay it. */
	@Benchmark
	public void resetThenFill( Scratch s, Blackhole bh ) {
		KeyValueArrHashed pooled = s.pooled;
		pooled.reset();
		for ( int i = 0; i < occupancy; i++ ) pooled.put( sameKeys[ i ], i + 1 );
		bh.consume( pooled );
	}

	/**
	 * The return side, measured on its own: an already-empty scope goes back to the pool. This is the
	 * {@code getZac()} cycle — {@code defineArguments} loops zero times, so the scope still holds nothing when
	 * {@code release()} runs and its clear loop iterates zero times. What is left is the {@code ScopeFactory}
	 * array index and the {@code release()} field writes, which is the floor for "the pool is free".
	 */
	@Benchmark
	public void poolBorrowReturnEmpty( Scratch s, Blackhole bh ) {
		KeyValueArrHashed a = s.poolLifo;
		// release() is reset() in the holder; count is 0 here, so the clear loop does not iterate
		a.reset();
		bh.consume( a );
	}

	/**
	 * The same cycle for a scope that actually held something: reset (borrow), fill n, release (return). The delta
	 * against {@link #poolBorrowReturnEmpty} is what {@code release()}'s clear loop costs, and it is the term that
	 * makes a populated scope's return O(n) while an empty one's is O(1).
	 */
	@Benchmark
	public void poolCycle( Scratch s, Blackhole bh ) {
		KeyValueArrHashed a = s.poolCycle;
		a.reset();
		for ( int i = 0; i < occupancy; i++ ) a.put( sameKeys[ i ], i + 1 );
		a.reset();
		bh.consume( a );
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
		KeyValueArrHashed a = KeyValueArrHashed.fromTemplate( templateData, templateHashes );
		for ( int i = 0; i < occupancy; i++ ) a.setValueAt( i, i + 1 );
		bh.consume( a );
	}

	/**
	 * Item 5's amortisation question: what a template costs to build, measured honestly. {@link #templateCopy} builds its
	 * template in {@code @Setup}, so it shows the steady state and never the payback point — this cell derives the
	 * template from the keys inside the op, then copies once.
	 * <p>
	 * Subtract {@code templateCopy} from this to get the one-time build cost <b>B</b>; {@code B / ( putScan - templateCopy )}
	 * is the call count <b>K</b> at which a template pays for itself. Below K calls, build on demand and do not cache;
	 * above it, cache on the {@code UDFProperties} and reuse. That decision is per UDF and this is the cell that answers it.
	 */
	@Benchmark
	public void templateCopyWithBuild( Blackhole bh ) {
		// the declaration order a compiled page's static Key[] already gives, so only the hash pass is new work
		KeyValueArrHashed t = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) t.putBlind( sameKeys[ i ], null );
		KeyValueArrHashed a = KeyValueArrHashed.fromTemplate( t.templateData(), t.templateHashes() );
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

	/**
	 * The holder's shipped capacity already carries load-factor slack (13 pairs into 32 slots), so the fair map
	 * twin is a {@code LinkedHashMap} presized to the same slot count, not to the pair count. Without this the
	 * pair compares 13-pairs-in-32-slots against 13-pairs-in-24-buckets and reads the slack as an algorithm.
	 */
	@Benchmark
	public void presizedDirectFillShipped( Blackhole bh ) {
		LinkedHashMap<Key, Object> m = new LinkedHashMap<Key, Object>( shippedCapacity( occupancy ) );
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
	 * The identity claim, measured as a read rather than pretended as a write. The old version of this cell stored
	 * {@code otherKeys[ i ]} into the *value* slot, which tested nothing about key resolution.
	 *
	 * Both cells build the holder with {@code fromTemplate}, so both hold the template's own {@code Key} instances. The
	 * only difference is the instance handed to {@code get}: {@code sameKeys[ i ]} is the one the holder stores, so
	 * {@code Key.equals} short-circuits on identity (tier 1); {@code otherKeys[ i ]} is a different instance carrying
	 * the same {@code h64}, so the scan hits on the hash and then does a real {@code equals} (tier 2). If a template
	 * restores tier-1 matching under cache pressure, the distinct-instance arm is the one that pays, and it should not
	 * pay more than it would without a template.
	 */
	@Benchmark
	public Object templateGetSameInstance( Blackhole bh ) {
		KeyValueArrHashed a = tpl;
		Object v = null;
		for ( int i = 0; i < occupancy; i++ ) {
			v = a.get( sameKeys[ i ] );
			// consume inside the loop: without it C2 drops all but the last read and the cell measures nothing
			bh.consume( v );
		}
		return v;
	}

	/**
	 * The same reads against a distinct instance with the same {@code h64} — a key cache that has evicted.
	 *
	 * **This measures no difference, and that is a property of the model, not a finding.** Model {@code Key.equals}
	 * short-circuits on {@code h64 == h64}, so tier 2 costs one {@code long} compare against tier 1's one pointer
	 * compare. Real {@code KeyImpl} compares {@code ucKey} for that case — a String walk, ~3-5 ns — so the gap it
	 * exposes is genuinely larger in Lucee. It still does not matter at these sizes: 5 ns of a 740 ns 50-key scan is
	 * under 1%, and the measured delta is inside the bars with the wrong sign at n=50.
	 *
	 * Do not read the flat result as "identity matching is free under cache pressure". It means this model cannot
	 * price it. The claim that a template restores tier-1 matching is structural (the template holds its own
	 * instances), and stays structural until it is measured against the real {@code KeyImpl}.
	 */
	@Benchmark
	public Object templateGetDistinctInstance( Blackhole bh ) {
		KeyValueArrHashed a = tpl;
		Object v = null;
		for ( int i = 0; i < occupancy; i++ ) {
			v = a.get( otherKeys[ i ] );
			bh.consume( v );
		}
		return v;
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

	/**
	 * Borrow from the pool and raise capacity through {@code ensureCapacity}, the path a recycled scope takes on a bigger
	 * hint.
	 *
	 * The capacity-1 holder is constructed inside the method, so the resize happens on every invocation. There is no
	 * `@Setup( Level.Invocation )` rebuilding it: that was tried and JMH rejected it as a `@State` dependency cycle
	 * (`Scratch.setup( SizingBench )` plus a setup taking `Scratch`). The trade is that the `new` is inside the
	 * measurement — {@code constructEmpty} prices it, so the resize is what the delta against that shows.
	 *
	 * It used to share the 16-slot {@code pooled} holder, whose arrays were already ≥ occupancy after the first
	 * invocation. {@code reset()} does not shrink and {@code ensureCapacity} returns early when the capacity already
	 * fits, so the cell measured {@code reset + fill} and called it growth for every op after the first.
	 */
	@Benchmark
	public void ensureCapacityOnPooled( Blackhole bh ) {
		// built inside the op because it is the only way to guarantee the holder is small when ensureCapacity runs;
		// a `reset()` cannot shrink, so a cached holder grows once and the cell becomes a no-op. `constructEmpty`
		// prices the `new` this pays, so the resize is what the delta against it shows.
		KeyValueArrHashed pooled = new KeyValueArrHashed( 1 );
		pooled.ensureCapacity( occupancy );
		for ( int i = 0; i < occupancy; i++ ) pooled.put( sameKeys[ i ], i + 1 );
		bh.consume( pooled );
	}

	// ---- the n series: one ordinary op against a holder that already holds n ----
	//
	// Every fill cell builds the holder inside the op, so it prices construction AND averages the scan over the fill.
	// These two do the opposite: the holder is prefilled to `occupancy` once per trial, and the op is ONE put or ONE
	// get. That is the only shape that shows where the scan stops being flat - the fill cells cannot, because at n
	// they spend most of their time on the n/2 puts and gets that built the holder.
	//
	// The middle slot (n/2) is probed, not slot 0: `matchMask` builds a mask over the whole array and then walks the
	// set bits, so slot 0 short-circuits on the first candidate and understates the scan. n/2 is the average case.
	//
	// Unpublished on purpose. A published holder pays the seqlock and its speculating fence per attempt, which is the
	// ---- the commitReverse() threshold: where does a blind fill + dedupe pass beat the per-slot scan? ----
	//
	// The toFunctionValues question. A fresh struct per op (never pooled - toFunctionValues builds one per call),
	// presized to n so no cell grows. Three arms:
	//   fnValuesScan    - what ships today: per-slot put(), O(n^2) compares, duplicates merged at insert
	//   fnValuesBlind   - blind append only: O(n), no dedupe; correct only when keys are distinct
	//   fnValuesReverse - blind append + one O(n) dedupeLastWins pass: the commitReverse() candidate
	// The break-even n is where fnValuesReverse crosses fnValuesScan - below it the scan wins, because the
	// dedupe pass never early-exits and pays for duplicates nobody has. fnValuesBlind is the floor the
	// reverse arm is chasing: the gap between blind and reverse is the dedupe pass's price.
	// All-distinct keys throughout; a duplicate population would move the reverse arm's compaction but not
	// the shape of the crossing.

	/** The shape toFunctionValues() builds today: fresh presized holder, per-slot put with the duplicate scan. */
	@Benchmark
	public void fnValuesScan( Blackhole bh ) {
		Key[] keys = sameKeys;
		Object[] fv = fnValues;
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) a.put( keys[ i ], fv[ i ] );
		bh.consume( a );
	}

	/** Blind append only: the floor. No dedupe, so duplicates would survive - the distinctness-proof arm. */
	@Benchmark
	public void fnValuesBlind( Blackhole bh ) {
		Key[] keys = sameKeys;
		Object[] fv = fnValues;
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) a.putBlind( keys[ i ], fv[ i ] );
		bh.consume( a );
	}

	/** Blind append + reverse dedupe: the commitReverse() shape. Same fill as blind, one extra pass. */
	@Benchmark
	public void fnValuesReverse( Blackhole bh ) {
		Key[] keys = sameKeys;
		Object[] fv = fnValues;
		KeyValueArrHashed a = new KeyValueArrHashed( occupancy );
		for ( int i = 0; i < occupancy; i++ ) a.putBlind( keys[ i ], fv[ i ] );
		a.dedupeLastWins();
		bh.consume( a );
	}

	// The fnValues array stands in for the FunctionValueImpl name+value pair the caller's args[] already holds.
	// The shipped fill routes through setEL on a TYPE_KV_LINKED struct, which lands on the same putHolder scan -
	// one compare per slot, no hashing (KeyImpl caches h64). All three arms pay the same construction and the
	// same presize; the only difference is the fill's duplicate handling, so the crossing is the dedupe pass's
	// cost against the scan's.

}
