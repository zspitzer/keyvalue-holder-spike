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
 * The columns the rest of the testbed cannot produce: one operation against a POPULATED target, across every storage
 * shape, with the bare maps in the grid.
 *
 * <p>Why a separate class rather than more cells on {@link ScanBench}: {@code ScanBench} calls {@code bind()} on all
 * three of its map arms, so every populated map cell it has is the {@code synchronized} wrapper. The unwrapped map only
 * exists in {@code MapArr} before {@code bind()}, which is the array-backed state, and no cell ever reads a populated
 * one. Without the bare columns the difference between "the monitor costs N" and "a hash probe costs M" cannot be
 * separated from any capture in {@code test-output/}.</p>
 *
 * <p>Deliberate differences from {@link MapArr}, so nothing existing moves:</p>
 * <ul>
 *   <li><b>Single-probe lookups.</b> {@code MapArr.get} is {@code containsKey(key) ? get(key) : NOT_FOUND}, two probes
 *       per lookup, because {@code null} means "present with a null value". A real {@code Map.get} is one probe. Here a
 *       {@code SHARED_NULL} sentinel stands for a present-null value so the lookup is one probe, matching what
 *       production pays. No {@code null} is ever stored, so the sentinel never collides.</li>
 *   <li><b>The holder is read through its public path</b>, one op, both bound and unbound.</li>
 *   <li><b>Nothing grows.</b> Every target is built at the occupancy it is measured at, so a {@code grow()} never lands
 *       inside a measurement. Growth is priced separately by {@code growth.txt}; including it here would conflate two
 *       things.</li>
 * </ul>
 *
 * <p>Read it as four tables: {@code getHit}, {@code getMiss}, {@code putOverwrite}, {@code delete}. Every number is ns
 * per operation, one operation per invocation.</p>
 *
 * <p><b>There is no {@code putAppend} table, deliberately.</b> A steady-state append at a fixed {@code n} cannot be
 * measured from a {@code Level.Trial} key pool: the pool wraps after {@code size} operations and the cell becomes a
 * second {@code putOverwrite}. Making the pool big enough to survive a trial is the same bug with a longer fuse. Every
 * mechanism an append would exercise is isolated elsewhere - the absent-key scan by {@code getMiss*}, the unpublished
 * append by {@code SizingBench.putBlind}, growth by {@code growth.txt}, and the published write cost by
 * {@code putOverwriteHolderBound}. See "Why the append table is gone" in RESULTS.md.</p>
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 5 )
@Fork( 2 )
public class ShapeBench {

	/** Stands in for a value that is present but {@code null}. Nothing stores a real {@code null}, so it cannot collide. */
	static final Object SHARED_NULL = new Object();

	@Param( { "5", "8", "13", "30", "50" } )
	int size;

	// ---- the holder, bound and unbound ----
	KeyValueArrHashed holderBound;
	KeyValueArrHashed holderBare;
	// Item 3: the converted arm. Once a scope converts, reads answer through its map, so this is the shape
	// `structValues()` / `hashCode()` / `containsValue()` leave a scope in.
	KeyValueArrHashed holderConverted;

	// ---- map arms: bare and wrapped, single-probe ----
	Map<Key, Object> hm;
	Map<Key, Object> hmSync;
	Map<Key, Object> lhm;
	Map<Key, Object> lhmSync;
	/**
	 * The concurrent arm, which is {@code MapArr}'s {@code Shape.CHM} ({@code MapFactory.getConcurrentMap()} in
	 * production). It rides here unwrapped, exactly as {@code MapArr.bind} leaves it - a concurrent map needs no
	 * {@code synchronizedMap} wrapper, so this is the only column never measured behind a monitor.
	 */
	Map<Key, Object> chm;

	// ---- keys ----
	// present/absent are FRESH instances carrying the same h64 as the stored key: the honest floor, because a
	// cache eviction hands you a distinct instance and `equals` only runs on a hash hit either way.
	// samePresent holds the exact instances that were STORED, which is what a compiled page's static Key[] gives
	// you. Item 5's identity-first layout needs both: a fresh instance can never hit `k == key`, so a cell built
	// only on `present` would report identity-first as a loss without ever testing it.
	Key[] present;
	Key[] samePresent;
	Key[] absent;

	// ---- same-instance arm ----
	KeyValueArrHashed sameHolder;
	Map<Key, Object> sameHm;

	// There is deliberately NO putAppend cell here. See "Why the append table is gone" in RESULTS.md: a steady-state
	// append at a fixed n cannot be measured from one Level.Trial pool, and once the key pool is made to wrap it is a
	// second putOverwrite table. Every mechanism an append would exercise is isolated elsewhere - the absent-key scan by
	// getMiss*, the unpublished append by SizingBench.putBlind, growth by growth.txt, and the published write cost by
	// putOverwriteHolderBound.

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		// presize past size so no cell can trigger a resize, for the holder or any map
		int cap = capacityFor( size );
		int headroom = size + 16;

		holderBare = new KeyValueArrHashed( headroom );
		for ( int i = 0; i < size; i++ ) holderBare.put( new Key( "k" + i ), i );
		holderBound = new KeyValueArrHashed( headroom );
		for ( int i = 0; i < size; i++ ) holderBound.put( new Key( "k" + i ), i );
		holderBound.bind();


		holderConverted = new KeyValueArrHashed( headroom );
		for ( int i = 0; i < size; i++ ) holderConverted.put( new Key( "k" + i ), i );
		holderConverted.bind();
		holderConverted.convert( true );
		hm = new HashMap<Key, Object>( cap );
		lhm = new LinkedHashMap<Key, Object>( cap );
		for ( int i = 0; i < size; i++ ) {
			Key k = new Key( "k" + i );
			hm.put( k, i );
			lhm.put( k, i );
		}
		// ConcurrentHashMap rejects null keys and values, so nothing here ever stores a null - the sentinel never
		// collides, and a `get` on it is a single probe with no wrapper.
		chm = new ConcurrentHashMap<Key, Object>( cap );
		for ( int i = 0; i < size; i++ ) chm.put( new Key( "k" + i ), i );
		hmSync = Collections.synchronizedMap( hm );
		lhmSync = Collections.synchronizedMap( lhm );

		present = new Key[ size ];
		absent = new Key[ size + 16 ];
		for ( int i = 0; i < size; i++ ) present[ i ] = new Key( "k" + i );
		for ( int i = 0; i < absent.length; i++ ) absent[ i ] = new Key( "absent-" + i );

		// the same-instance arm: store one set of Key instances and keep them, so `k == key` can actually hit
		samePresent = new Key[ size ];
		sameHolder = new KeyValueArrHashed( headroom );
		sameHm = new HashMap<Key, Object>( cap );
		for ( int i = 0; i < size; i++ ) {
			Key k = new Key( "k" + i );
			sameHolder.put( k, i );
			sameHm.put( k, i );
			samePresent[ i ] = k;
		}

		initStride2();
	}

	private static int capacityFor( int n ) {
		return (int) ( n / 0.75f ) + 8;
	}

	private int cursor;

	private Key presentKey() {
		return present[ ( cursor++ & 0x7fffffff ) % size ];
	}

	private Key absentKey() {
		return absent[ ( cursor++ & 0x7fffffff ) % size ];
	}

	// ---- get, hit ----

	@Benchmark
	public Object getHitHolderBound() {
		return holderBound.get( presentKey() );
	}

	@Benchmark
	public Object getHitHolderBare() {
		return holderBare.get( presentKey() );
	}

	@Benchmark
	public Object getHitHolderConverted() {
		Object v = holderConverted.get( presentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getHitHm() {
		Object v = hm.get( presentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getHitHmSync() {
		Object v = hmSync.get( presentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getHitLhm() {
		Object v = lhm.get( presentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getHitLhmSync() {
		Object v = lhmSync.get( presentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getHitChm() {
		Object v = chm.get( presentKey() );
		return v == null ? SHARED_NULL : v;
	}

	// ---- get, miss ----

	@Benchmark
	public Object getMissHolderBound() {
		return holderBound.get( absentKey() );
	}

	@Benchmark
	public Object getMissHolderBare() {
		return holderBare.get( absentKey() );
	}

	@Benchmark
	public Object getMissHolderConverted() {
		Object v = holderConverted.get( absentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getMissHm() {
		Object v = hm.get( absentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getMissHmSync() {
		Object v = hmSync.get( absentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getMissLhm() {
		Object v = lhm.get( absentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getMissLhmSync() {
		Object v = lhmSync.get( absentKey() );
		return v == null ? SHARED_NULL : v;
	}

	@Benchmark
	public Object getMissChm() {
		Object v = chm.get( absentKey() );
		return v == null ? SHARED_NULL : v;
	}

	// ---- put, overwrite (key already present: scan + store, never grows) ----

	@Benchmark
	public void putOverwriteHolderBound() {
		holderBound.put( presentKey(), 1 );
	}

	@Benchmark
	public void putOverwriteHolderBare() {
		holderBare.put( presentKey(), 1 );
	}

	@Benchmark
	public void putOverwriteHm() {
		hm.put( presentKey(), 1 );
	}

	@Benchmark
	public void putOverwriteHmSync() {
		hmSync.put( presentKey(), 1 );
	}

	@Benchmark
	public void putOverwriteLhm() {
		lhm.put( presentKey(), 1 );
	}

	@Benchmark
	public void putOverwriteLhmSync() {
		lhmSync.put( presentKey(), 1 );
	}

	@Benchmark
	public void putOverwriteChm() {
		chm.put( presentKey(), 1 );
	}

	// ---- delete ----
	//
	// A delete-only cell cannot be held at a fixed {@code n}: the target shrinks one key per invocation and the
	// last thirds of the trial measure a compaction of length zero. So each arm deletes a present key and puts it
	// straight back, which is the shape {@code ScanBench.removePhase2} already uses and the shape a scope that
	// churns keys actually lives in. The number is therefore remove + one miss scan + one append - read the
	// delete row against its own baseline, not against {@code putOverwrite}.
	@Benchmark
	public boolean deleteHolderBound() {
		Key k = presentKey();
		boolean removed = holderBound.remove( k );
		holderBound.put( k, 1 );
		return removed;
	}

	@Benchmark
	public boolean deleteHolderBare() {
		Key k = presentKey();
		boolean removed = holderBare.remove( k );
		holderBare.put( k, 1 );
		return removed;
	}

	@Benchmark
	public boolean deleteHm() {
		Key k = presentKey();
		boolean removed = hm.remove( k ) != null;
		hm.put( k, 1 );
		return removed;
	}

	@Benchmark
	public boolean deleteHmSync() {
		Key k = presentKey();
		boolean removed = hmSync.remove( k ) != null;
		hmSync.put( k, 1 );
		return removed;
	}

	@Benchmark
	public boolean deleteLhm() {
		Key k = presentKey();
		boolean removed = lhm.remove( k ) != null;
		lhm.put( k, 1 );
		return removed;
	}

	@Benchmark
	public boolean deleteLhmSync() {
		Key k = presentKey();
		boolean removed = lhmSync.remove( k ) != null;
		lhmSync.put( k, 1 );
		return removed;
	}

	@Benchmark
	public boolean deleteChm() {
		Key k = presentKey();
		boolean removed = chm.remove( k ) != null;
		chm.put( k, 1 );
		return removed;
	}

	// ---- item 5: identity-first needs a pointer that can actually match ----
	//
	// `present` is a distinct instance carrying the same h64, so `k == key` can never hit and the cell prices the
	// hash compare. `samePresent` IS the stored instance, which is what a compiled page holds. Run both against a
	// stride-2 identity-first layout: if the pair shows no gap, identity-first buys nothing; if it shows one, the
	// gap is the prize the layout gate is trading against the `long[]` load.

	private Key sameKey() {
		return samePresent[ ( cursor++ & 0x7fffffff ) % size ];
	}

	@Benchmark
	public Object getHitHolderSameInstance() {
		return sameHolder.get( sameKey() );
	}

	@Benchmark
	public Object getHitHmSameInstance() {
		Object v = sameHm.get( sameKey() );
		return v == null ? SHARED_NULL : v;
	}

	// ---- item 5 gate initialisation ----
	private void initStride2() {
		stride2Distinct = buildStride2( present );
		stride2Same = buildStride2( samePresent );
	}
	// ---- item 5 gate: stride-2 Object[] with identity-first, versus the parallel long[] ----
	//
	// This is the layout the gate is actually asking about: one Object[] holding [k0, v0, k1, v1, ...], no `long[]
	// hashes` at all. Two things change and they must be read separately:
	//
	//   identity-first  - the key is loaded before any hash is computed, so `k == key` needs no hash at all. On the
	//                     same-instance cells this can resolve the whole lookup; on the distinct cells it never hits.
	//   no long[]       - the hash becomes `((Key) k).h64()`, a virtual call, paid PER CANDIDATE rather than once per
	//                     slot out of a parallel array. That is the cost this layout buys its locality with.
	//
	// Read against getHitHolderBare / getHitHolderSameInstance: the delta is the whole of item 5.

	static final class Stride2Holder {
		private final Object[] data;
		private int count;

		Stride2Holder( int capacity ) {
			this.data = new Object[ capacity * 2 ];
		}

		int count() {
			return count;
		}

		Object get( Key key ) {
			Object[] d = data;
			int len = count * 2;
			long target = key.h64();
			for ( int i = 0; i < len; i += 2 ) {
				Object k = d[ i ];
				// identity first: no hash, no virtual call, and this is the compiled-page case
				if ( k == key ) return d[ i + 1 ];
				// then the hash. `h64()` is a virtual call on the loaded object - the price of dropping the long[]
				if ( ( (Key) k ).h64() == target && key.equals( k ) ) return d[ i + 1 ];
			}
			return KeyValueArrHashed.NOT_FOUND;
		}

		void put( Key key, Object value ) {
			Object[] d = data;
			int len = count * 2;
			long target = key.h64();
			for ( int i = 0; i < len; i += 2 ) {
				Object k = d[ i ];
				if ( k == key ) {
					d[ i + 1 ] = value;
					return;
				}
				if ( ( (Key) k ).h64() == target && key.equals( k ) ) {
					d[ i + 1 ] = value;
					return;
				}
			}
			d[ len ] = key;
			d[ len + 1 ] = value;
			count++;
		}
	}

	Stride2Holder stride2Distinct;
	Stride2Holder stride2Same;

	private Stride2Holder buildStride2( Key[] source ) {
		Stride2Holder h = new Stride2Holder( size + 16 );
		for ( int i = 0; i < size; i++ ) h.put( source[ i ], i );
		return h;
	}

	// stride2Distinct is filled from `present` (fresh instances), so `k == key` cannot hit: the cell prices the
	// hash fallback. stride2Same is filled from `samePresent`, the very instances the lookup uses, so identity hits.

	@Benchmark
	public Object getHitStride2Distinct() {
		return stride2Distinct.get( presentKey() );
	}

	@Benchmark
	public Object getHitStride2Same() {
		return stride2Same.get( sameKey() );
	}

	@Benchmark
	public Object getMissStride2() {
		return stride2Distinct.get( absentKeyPadded() );
	}

	/** Absent key for the stride-2 miss cell: distinct instances, so identity can never resolve a miss. */
	private Key absentKeyPadded() {
		return absent[ ( cursor++ & 0x7fffffff ) % absent.length ];
	}
}
