package bench;

import java.util.HashMap;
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
 * The shipped scan: parallel {@code long[] hashes} + branch-free {@code matchMask} on a bound scope, plus the
 * write cost it pays to buy that scan. Against all three map shapes a bound scope migrates into today:
 * {@code LINKED} (synchronized {@code LinkedHashMap}, what {@code arguments} does), {@code REGULAR}
 * (synchronized {@code HashMap}, what {@code local} does) and {@code CHM} (the concurrent map, the alternative
 * worth comparing). Where the holder stops beating each one is the conversion threshold.
 * The linear {@code equals} scan the hash array replaced is recorded in the spec; its cells are gone.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class ScanBench {

	// The sweep is the read-shape sweep. 500 is left out on purpose - it sits between 256 and 1000 and adds a size
	// no phase-12 arm needs to answer for. `ci/shapes.sh` can still pass anything with -p.
	/**
	 * Single-value param on purpose: it exists so the capture header records the order the read keys were walked
	 * in. Sequential keys in insertion order let C2 and the predictor fold a cursor walk away, so the seed is part
	 * of what the capture is claiming.
	 */
	@Param( { "20260706" } )
	int seed;

	// 5 and 1000 bracket the two questions this bench has to answer: the n=5 hot-path tax every read-shape arm pays,
	// and the ceiling the scan is measured against. The default stopped at 256, so the leg that decides whether a
	// large-n shape exists at all had no capture at all.
	@Param( { "5", "13", "30", "50", "64", "128", "256", "512", "1000" } )
	int size;

	KeyValueArrHashed phase2;
	MapArr linked;
	MapArr regular;
	MapArr chm;

	/**
	 * The converted holder - the shape production pays after `convert()`, because a converted scope answers through
	 * the holder's own map branch rather than through a bare map.
	 */
	KeyValueArrHashed converted;
	/** Arm 3: an open-addressed `short[]` index over `phase2`'s published snapshot. Spike only, not a port candidate shape. */
	Sidecar sidecar;
	/**
	 * Arm 3 with the index published on the holder, read through {@code getArm} - the shape a port would ship, branch
	 * included. {@code armNull} is the same class with the field never set, so its branch is monomorphic-false and
	 * the delta against {@code scanHitPhase2} is the tax a scope that never gets an index pays. {@code armMixed}
	 * alternates the two shapes in one fork, which is the leg the deopt question actually needs.
	 */
	KeyValueArrHashed armLive, armNull;
	KeyValueArrHashed[] armMixed;
	/** Leg B: an always-on index at a floor capacity, so every scope pays construction and none pays the branch. */
	KeyValueArrHashed armFloor;
	/**
	 * The same three shapes with {@code bind()} never called. Every other arm cell in this class runs through
	 * {@code getArmBound()}, so it prices the seqlock pair too - two barriers on arm64, zero on x86 TSO - and the
	 * Phase 9 census says the hot scopes are unbound. These holders take {@code getArm}'s unbound branch, and
	 * {@code phase2Unbound} is the baseline the delta has to be drawn against.
	 */
	KeyValueArrHashed phase2Unbound, armLiveUnbound, armFloorUnbound;

	/** Leg C follow-on: shuffled entry indices, so the delete cell cannot be predicted by C2. */
	int[] deleteOrder;
	Key[] hitKeys;
	Key[] missKeys;
	/**
	 * The bare, presized, single-probe {@code HashMap} - the read floor every column above sits behind a wrapper or
	 * a monitor. Values are always non-{@code null} {@code Integer}s, so {@code get} answers presence in one probe;
	 * {@code MapArr.get} cannot, because {@code null} means "present with a null value" in the holder's contract.
	 */
	HashMap<Key, Object> bareMap;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		int cap = size < 16 ? 16 : size * 2;
		phase2 = new KeyValueArrHashed( size * 2 );
		linked = new MapArr( cap, false, MapArr.Shape.LINKED );
		regular = new MapArr( cap, false, MapArr.Shape.REGULAR );
		chm = new MapArr( cap, false, MapArr.Shape.CHM );
		// Same presize rule as ShapeBench and PopulateBench, so every HashMap in this testbed carries the same load
		// factor as every other one - `size * 2` here would have put a different table under this arm than under the
		// map arms, which is exactly the confounder the capture has to not carry.
		bareMap = new HashMap<Key, Object>( capacityFor( size ) );
		converted = new KeyValueArrHashed( size * 2 );
		for ( int i = 1; i <= size; i++ ) {
			Key k = new Key( "k" + i );
			phase2.put( k, i );
			linked.put( k, i );
			regular.put( k, i );
			chm.put( k, i );
			bareMap.put( k, i );
			converted.put( k, i );
		}
		phase2.bind();
		linked.bind();
		regular.bind();
		chm.bind();
		// convert() publishes a NEW holder with the pairs copied into a concurrent map. The read that follows is the
		// holder's `map != null` branch - the delegation path, not the map by itself.
		converted.convert( false );
		// Built over the *published* snapshot, so the read cells probe the same arrays the scan walks.
		sidecar = Sidecar.build( phase2.snapshot().data, phase2.snapshot().hashes, size, sidecarCapacity( size ) );
		// Leg C: a second sidecar over the same snapshot, with every even entry tombstoned. The holder's own
		// `remove` compacts data[], which would shift every index the sidecar holds, so the pairs are left live and
		// only the slots are marked DEAD - that isolates the probe-chain cost from the delete's storage cost.
		halfDead = Sidecar.build( phase2.snapshot().data, phase2.snapshot().hashes, size, sidecarCapacity( size ) );
		aliveKeys = new Key[ size / 2 ];
		goneKeys = new Key[ size / 2 ];
		// Paired, not swept: each tombstone is read back against the entry after it, so an odd `size` has to drop the
		// last iteration rather than read one past both arrays. A `for ( i = 0; i < size; i += 2 )` walk threw at
		// n=5 and n=13 and killed every ScanBench cell at those sizes, which is why the branch leg had no small-n
		// rows in r51 - the two sweep points the port decision rests on.
		for ( int i = 0; i + 2 <= size; i += 2 ) {
			halfDead.remove( i );
			goneKeys[ i / 2 ] = new Key( "k" + ( i + 1 ) );
			aliveKeys[ i / 2 ] = new Key( "k" + ( i + 2 ) );
		}
		// The branch legs. Both are filled and bound exactly as `phase2` is; the only difference is whether an index
		// is ever published, so the delta between them is the branch and nothing else. `armNull` is read through
		// `get()` rather than `getArm()` on purpose - see `scanHitArmNull` - which makes it the reference class plus
		// the field, so `armNull` minus `phase2` is the field's cost and `armLive` minus `armNull` is the probe.
		armLive = new KeyValueArrHashed( size * 2 );
		armNull = new KeyValueArrHashed( size * 2 );
		armFloor = new KeyValueArrHashed( size * 2 );
		for ( int i = 1; i <= size; i++ ) {
			Key k = new Key( "k" + i );
			armLive.put( k, i );
			armNull.put( k, i );
			armFloor.put( k, i );
		}
		armLive.bind();
		armNull.bind();
		armFloor.bind();
		armLive.attachSidecar( sidecarCapacity( size ) );
		armFloor.attachSidecar( Sidecar.capacityFor( size, FLOOR_SLOTS ) );
		// The unbound trio: filled from the same keys, never bound, so the arm holders take getArm()'s unbound branch.
		phase2Unbound = new KeyValueArrHashed( size * 2 );
		armLiveUnbound = new KeyValueArrHashed( size * 2 );
		armFloorUnbound = new KeyValueArrHashed( size * 2 );
		for ( int i = 1; i <= size; i++ ) {
			Key k = new Key( "k" + i );
			phase2Unbound.put( k, i );
			armLiveUnbound.put( k, i );
			armFloorUnbound.put( k, i );
		}
		// Never bound. attachSidecar only writes a field, so this is a construction-time index, which is exactly what
		// an arguments scope carries before anything captures it.
		armLiveUnbound.attachSidecar( sidecarCapacity( size ) );
		armFloorUnbound.attachSidecar( Sidecar.capacityFor( size, FLOOR_SLOTS ) );
		// Alternating null and live holders in a two-slot array, so both shapes stay live in the same fork.
		armMixed = new KeyValueArrHashed[ 2 ];
		armMixed[ 0 ] = armLive;
		armMixed[ 1 ] = armNull;
		deleteOrder = new int[ size ];
		for ( int i = 0; i < size; i++ ) deleteOrder[ i ] = i;
		shuffle( deleteOrder, seed + 4 );
		shuffle( aliveKeys, seed + 2 );
		shuffle( goneKeys, seed + 3 );
		hitKeys = new Key[ size ];
		missKeys = new Key[ size ];
		for ( int i = 0; i < size; i++ ) {
			hitKeys[ i ] = new Key( "k" + ( i + 1 ) );
			missKeys[ i ] = new Key( "absent-" + i );
		}
		// c7's reuse buffer, sized to the capacity so keys( dst ) always reuses it. Allocated here rather than in a
		// second @Setup because JMH does not order multiple setup methods, and the capacity is already derived above.
		dstBound = new Key[ cap ];
		// Separate seeds: one Random seeded identically would apply the identical permutation to both arrays, leaving
		// a hit index and a miss index correlated for the whole trial.
		shuffle( hitKeys, seed );
		shuffle( missKeys, seed + 1 );
	}

	/**
	 * Fisher-Yates over the read pool with {@code seed}. Without it {@code hit()} walks {@code hitKeys} in insertion
	 * order, which on a sorted or bucket-indexed arm hands the predictor a perfectly predictable slot choice that no
	 * real request produces. The seed is a {@code @Param} so the capture header records it.
	 */
	private void shuffle( Key[] keys, long s ) {
		java.util.Random r = new java.util.Random( s );
		for ( int i = keys.length - 1; i > 0; i-- ) {
			int j = r.nextInt( i + 1 );
			Key t = keys[ i ];
			keys[ i ] = keys[ j ];
			keys[ j ] = t;
		}
	}

	/**
	 * Leg C's tombstone-heavy variant of {@code sidecar}: every other entry marked {@code DEAD} against the same live
	 * {@code data[]}. Reads against this answer the delete question — survivors still resolve, deleted keys must walk
	 * past the {@code DEAD} chain they left behind.
	 */
	Sidecar halfDead;
	/** Entries that survived the half-delete, shuffled. */
	Key[] aliveKeys;
	/** Entries that were tombstoned, shuffled. A read of one of these is the probe-chain cost, not a storage cost. */
	Key[] goneKeys;
	/** Arm 3's table: next power of two at or above 2n, so the load factor stays at or below 0.5 at every size. */
	/** Arm 3's table: next power of two at or above 2n, so the load factor stays at or below 0.5 at every size. */
	private static int sidecarCapacity( int n ) {
		return Sidecar.capacityFor( n, 0 );
	}

	/** Leg B's floor: 32 slots, the smallest table that stops n=5 and n=8 from being a boundary case. */
	private static final int FLOOR_SLOTS = 32;

	/**
	 * Fisher-Yates over entry indices. The delete cell needs this more than the read cells do: walking
	 * {@code cursor++ % size} hands the predictor the same slot every iteration, which is the artefact that made the
	 * first leg-C capture look like it scaled with {@code n}.
	 */
	private void shuffle( int[] order, long s ) {
		java.util.Random r = new java.util.Random( s );
		for ( int i = order.length - 1; i > 0; i-- ) {
			int j = r.nextInt( i + 1 );
			int t = order[ i ];
			order[ i ] = order[ j ];
			order[ j ] = t;
		}
	}

	/** The spike's shared presize rule - identical to `ShapeBench.capacityFor`, so map arms stay comparable across classes. */
	private static int capacityFor( int n ) {
		return (int) ( n / 0.75f ) + 8;
	}

	private int cursor;

	private Key hit() {
		return hitKeys[ ( cursor++ & 0x7fffffff ) % size ];
	}

	private Key miss() {
		return missKeys[ ( cursor++ & 0x7fffffff ) % size ];
	}

	/**
	 * Arm 3. The probe is the minimum shape the arm can have - one `short` load, one long compare, `equals` only on a
	 * same-hash collision - so a miss that lands on an empty slot exits after the load. Compare against
	 * `scanHitConverted`, not `scanHitChm`: production pays the holder's delegation, and arm 3 has to beat that.
	 */
	@Benchmark
	public Object scanHitSidecar() {
		Key k = hit();
		return sidecar.get( k, k.h64() );
	}

	@Benchmark
	public Object scanMissSidecar() {
		Key k = miss();
		return sidecar.get( k, k.h64() );
	}

	/**
	 * Leg C, survivor read: a key whose entry is still live, against a table with half its slots {@code DEAD}. This is
	 * the shape a delete-heavy scope reads in — the chain is real, so a hit that used to exit after one probe may walk
	 * several slots before reaching the survivor.
	 */
	@Benchmark
	public Object scanHalfDeadAlive() {
		int i = cursor++ % aliveKeys.length;
		Key k = aliveKeys[ i ];
		return halfDead.get( k, k.h64() );
	}

	/**
	 * Leg C's write side: tombstone one entry's slot and re-insert it, against the *live* table so the remove always
	 * finds its slot and the insert always has a tombstone to reuse. The delta against {@code removePhase2} /
	 * {@code putPhase2} is the tombstone work plus the index lookup — not the O(n) scan and compaction the holder
	 * pays today.
	 */
	@Benchmark
	public Object deleteReinsertSidecar() {
		int i = cursor++ % size;
		sidecar.remove( i );
		Sidecar.insert( sidecar, i );
		return sidecar;
	}

	/**
	 * Leg C, deleted-key read: a key whose slot is {@code DEAD}. The probe must walk past every tombstone until it
	 * hits an {@code EMPTY} slot, which is the worst case the arm's delete path produces and the one
	 * {@link #scanMissSidecar} never sees.
	 */
	@Benchmark
	public Object scanHalfDeadGone() {
		int i = cursor++ % goneKeys.length;
		Key k = goneKeys[ i ];
		return halfDead.get( k, k.h64() );
	}

	// ---- the branch legs ----
	//
	// The three shapes a ported `get()` can take, measured in separate forks so each compiles against its own shape.
	// `scanHitPhase2` is the baseline: the same holder with no field at all. So `armNull` minus `phase2` is the tax a
	// scope that never gets an index pays, and `armLive` minus `armNull` is the probe the arm buys with it. `armMixed`
	// alternates the two shapes inside one fork, which is the leg that prices the deopted branch - the one neither
	// monomorphic leg can show.

	@Benchmark
	public Object scanHitArmLive() {
		return armLive.getArm( hit() );
	}

	@Benchmark
	public Object scanMissArmLive() {
		return armLive.getArm( miss() );
	}

	@Benchmark
	public Object scanHitArmNull() {
		// Deliberately `get()`, not `getArm()`. `armNull` is the *reference* class without the index field, and the
		// question the cell answers is what the field alone costs - so it must not also carry `getArm()`'s extra
		// branch and its second `h` load. r51 ran `getArm()` here with no index ever published, and the only thing
		// that made it differ from `phase2` was the duplicate method body: 72.7 against 69.4 ns at n=1000 is one
		// implementation against another, not a field against a class. `get()` is the same method `phase2` reads
		// through, so `armNull` minus `phase2` is the pointer field and nothing else.
		return armNull.get( hit() );
	}

	@Benchmark
	public Object scanMissArmNull() {
		// See `scanHitArmNull`. Leg B's read is the one that keeps the branch: `armFloor` always has an index.
		return armNull.get( miss() );
	}

	@Benchmark
	public Object scanHitArmMixed() {
		return armMixed[ cursor++ & 1 ].getArm( hit() );
	}

	@Benchmark
	public Object scanMissArmMixed() {
		return armMixed[ cursor++ & 1 ].getArm( miss() );
	}

	/** Leg B's read: an index present at every size, at the floor capacity. No branch, so nothing folds away. */
	@Benchmark
	public Object scanHitArmFloor() {
		return armFloor.getArm( hit() );
	}

	@Benchmark
	public Object scanMissArmFloor() {
		return armFloor.getArm( miss() );
	}

	// ---- the same shapes, never bound ----
	//
	// Every cell above binds its holder, so every arm number in this testbed carries the seqlock pair on top of the
	// probe: `EPOCH.getAcquire` plus `VarHandle.acquireFence()`, which are `ldar` and `dmb ishld` on arm64 and nothing
	// at all on x86 TSO. That is the leading candidate for why arm64 pays roughly three times what x86 pays for the
	// same hop, and the Phase 9 census says the hot scopes are never bound. These cells read the same holder class
	// with `synced` false, so `getArm()` takes its unbound branch: a null check and a probe, no barriers.
	// `scanHitPhase2Unbound` is the baseline the delta must be drawn against, not `scanHitPhase2`.

	/** The unbound scan, with the index field present but never set - the shape an `arguments` scope pays today. */
	@Benchmark
	public Object scanHitPhase2Unbound() {
		return phase2Unbound.get( hit() );
	}

	@Benchmark
	public Object scanMissPhase2Unbound() {
		return phase2Unbound.get( miss() );
	}

	@Benchmark
	public Object scanHitArmLiveUnbound() {
		return armLiveUnbound.getArm( hit() );
	}

	@Benchmark
	public Object scanMissArmLiveUnbound() {
		return armLiveUnbound.getArm( miss() );
	}

	/** Leg B's shape, unbound: always-on index, floor capacity, no branch and no seqlock. */
	@Benchmark
	public Object scanHitArmFloorUnbound() {
		return armFloorUnbound.getArm( hit() );
	}

	@Benchmark
	public Object scanMissArmFloorUnbound() {
		return armFloorUnbound.getArm( miss() );
	}


	/**
	 * Leg C's write side on a shuffled index pool, beside {@code deleteReinsertSidecar}. The sequential cursor lets C2
	 * and the predictor fold the probe, so the shuffled cell is the one the delete claim should rest on.
	 */
	@Benchmark
	public Object deleteReinsertShuffled() {
		int i = deleteOrder[ cursor++ % size ];
		sidecar.remove( i );
		Sidecar.insert( sidecar, i );
		return sidecar;
	}
	@Benchmark
	public Object scanHitPhase2() {
		return phase2.get( hit() );
	}

	@Benchmark
	public Object scanMissPhase2() {
		return phase2.get( miss() );
	}

	@Benchmark
	public Object scanHitLinked() {
		return linked.get( hit() );
	}

	@Benchmark
	public Object scanMissLinked() {
		return linked.get( miss() );
	}

	/** The {@code LocalImpl} shape today: synchronized {@code HashMap}, no order guarantee. */
	@Benchmark
	public Object scanHitRegular() {
		return regular.get( hit() );
	}

	@Benchmark
	public Object scanMissRegular() {
		return regular.get( miss() );
	}

	/** The alternative: {@code ConcurrentHashMapNullSupport}, which needs no {@code synchronizedMap} wrapper. */
	@Benchmark
	public Object scanHitChm() {
		return chm.get( hit() );
	}

	@Benchmark
	public Object scanMissChm() {
		return chm.get( miss() );
	}

	/**
	 * The floor, and the only arm in this bench whose read shape is not a holder's. Hit and miss are separate cells
	 * because a scan exits near slot {@code n/2} on a hit and always walks all {@code n} on a miss, so the weighted
	 * delta - not either column alone - is what decides whether a large-n arm pays for itself.
	 */
	@Benchmark
	public Object scanHitHm() {
		return bareMap.get( hit() );
	}

	@Benchmark
	public Object scanMissHm() {
		return bareMap.get( miss() );
	}

	/**
	 * The converted holder. This is the arm every phase-12 candidate has to beat: production pays the holder's
	 * delegation to a map, not a bare map, so `scanHitConverted` is a different cost from `scanHitChm` even though
	 * both end in a concurrent-map probe.
	 */
	@Benchmark
	public Object scanHitConverted() {
		return converted.get( hit() );
	}

	@Benchmark
	public Object scanMissConverted() {
		return converted.get( miss() );
	}

	// ---- the ordinary path: one op on an EMPTY target ----
	//
	// Every cell above runs against a PRE-FILLED holder, so it prices the scan. A scope's first read happens on an
	// empty one, and a `structKeyExists` on a fresh scope is the shape with no baseline anywhere in this testbed.
	// The trees are lazy for exactly this reason: an empty `KeyValueArrHashed(16)` allocates no arrays until the
	// first put, so the miss tree measures the same thing the map arms do - the lookup, not the construction.
	//
	// `bare*` are the SAME holder class with no `bind()`. They are the only place in the testbed that is neither a
	// scan (empty, but only the first probe) nor a migration. Read the pair: `missBare` is what `exists()` costs on
	// an unbound `arguments`, and `putBare` is what an undeclared assignment into `local` costs before publication.
	//
	// **The WRITE targets are rebuilt per iteration, the READ targets are not.** `hit()` hands out one of `size`
	// keys, so a trial-scoped write target is empty for the first `size` invocations and holds `size` pairs for the
	// remaining ~100 million - at which point `putBare` is an overwrite of a populated target and every `putEmpty*`
	// cell is misnamed. `refreshEmpty()` recreates the write targets at Level.Iteration so the label is true for the
	// whole measurement. The `miss*` reads cannot insert, so their targets stay empty either way and are created
	// once per trial.
	KeyValueArrHashed bareHolder, emptyHolder;
	MapArr bareLinked, bareRegular, bareChm;
	MapArr emptyLinked, emptyRegular, emptyChm;
	KeyValueArrHashed readHolder;
	KeyValueArrHashed bareReadHolder;
	MapArr readLinked, readRegular, readChm;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void empty() {
		// read-side targets: nothing ever inserts, so these stay empty for the whole trial
		readHolder = new KeyValueArrHashed( 16 );
		readHolder.bind();
		bareReadHolder = new KeyValueArrHashed( 16 );   // never bound: the construction-time read path
		readLinked = new MapArr( 16, false, MapArr.Shape.LINKED );
		readLinked.bind();
		readRegular = new MapArr( 16, false, MapArr.Shape.REGULAR );
		readRegular.bind();
		readChm = new MapArr( 16, false, MapArr.Shape.CHM );
		readChm.bind();
	}

	/** Write-side targets, recreated per iteration so "empty" is true for the whole measurement, not just first n. */
	@Setup( org.openjdk.jmh.annotations.Level.Iteration )
	public void refreshEmpty() {
		bareHolder = new KeyValueArrHashed( 16 );
		bareLinked = new MapArr( 16, false, MapArr.Shape.LINKED );
		bareRegular = new MapArr( 16, false, MapArr.Shape.REGULAR );
		bareChm = new MapArr( 16, false, MapArr.Shape.CHM );
		emptyHolder = new KeyValueArrHashed( 16 );
		emptyHolder.bind();
		emptyLinked = new MapArr( 16, false, MapArr.Shape.LINKED );
		emptyLinked.bind();
		emptyRegular = new MapArr( 16, false, MapArr.Shape.REGULAR );
		emptyRegular.bind();
		emptyChm = new MapArr( 16, false, MapArr.Shape.CHM );
		emptyChm.bind();
	}

	/**
	 * The unbound read: `bareReadHolder` is never bound, so this is the path a scope under construction uses. It is
	 * separate from `readHolder` (bound) so the pair cannot be confused - an earlier edit had `missBare` reading the
	 * bound holder while `missReadHolder` read the unbound one, which measured each cell under the other's name.
	 */
	@Benchmark
	public Object missBare() {
		return bareReadHolder.get( miss() );
	}

	/** The same miss on a PUBLISHED holder: the seqlock validate-and-retry path, which `missBare` does not pay. */
	@Benchmark
	public Object missReadHolder() {
		return readHolder.get( miss() );
	}

	@Benchmark
	public Object missEmptyPhase2() {
		return readHolder.get( miss() );
	}

	@Benchmark
	public Object missEmptyLinked() {
		return readLinked.get( miss() );
	}

	@Benchmark
	public Object missEmptyRegular() {
		return readRegular.get( miss() );
	}

	@Benchmark
	public Object missEmptyChm() {
		return readChm.get( miss() );
	}

	/**
	 * c5's allocation question: does an empty scope's {@code keys()} return the shared empty array, or build one?
	 * With {@code -prof gc} the {@code alloc.rate.norm} row is the answer - it should read 0 bytes.
	 */
	@Benchmark
	public Key[] keysEmptyBound() {
		return readHolder.keys();
	}

	@Benchmark
	public Key[] keysEmptyBare() {
		return bareReadHolder.keys();
	}

	/**
	 * c7's allocation question, priced with {@code -prof gc}. {@code dstBound} is a per-thread buffer sized to the
	 * capacity, so {@code keys( dst )} reuses it and allocates nothing; {@code keysBound} is the single allocation the
	 * overload removes, and is the baseline the ratio is read against. The {@code alloc.rate.norm} row is the answer -
	 * the ns column only says whether the fill loop itself is cheaper than the allocation, which it is not necessarily.
	 */
	Key[] dstBound;

	@Benchmark
	public Key[] keysBound() {
		return phase2.keys();
	}

	@Benchmark
	public Key[] keysDstBound() {
		return phase2.keys( dstBound );
	}

	/**
	 * Fallback-branch sanity check, not an allocation baseline: a buffer too small to reuse makes {@code keys( dst )}
	 * build a fresh {@code new Key[ n ]} and discard the caller's array. {@code -prof gc} reports the same
	 * {@code alloc.rate.norm} as {@code keysBound} at every size, because the discarded {@code new Key[ 1 ]} the
	 * caller passes in never escapes - {@code keys( dst )} only reads {@code dst.length} - so C2 scalar-replaces
	 * it and the per-op allocation is exactly one array. It exists to prove the branch cannot blow up when reuse
	 * fails, not to price reuse against it.
	 */
	@Benchmark
	public Key[] keysDstTooSmall() {
		return phase2.keys( new Key[ 1 ] );
	}

	@Benchmark
	public void putBare() {
		bareHolder.put( hit(), 1 );
	}

	@Benchmark
	public void putEmptyPhase2() {
		emptyHolder.put( hit(), 1 );
	}

	/** The same write on an empty map. A no-op re-put of an existing key, so both arms rewrite a present key. */
	@Benchmark
	public void putEmptyLinked() {
		emptyLinked.put( hit(), 1 );
	}

	@Benchmark
	public void putEmptyRegular() {
		emptyRegular.put( hit(), 1 );
	}

	@Benchmark
	public void putEmptyChm() {
		emptyChm.put( hit(), 1 );
	}

	/** The cost the hash array pays per append: one extra hash store, and a hash array copy on growth. */
	@Benchmark
	public void putPhase2() {
		phase2.put( hit(), 1 );
	}

	@Benchmark
	public void putLinked() {
		linked.put( hit(), 1 );
	}

	/** The {@code LocalImpl} shape: {@code Collections.synchronizedMap(HashMap)}. Was missing, so the put row had no
	 * regular-map control while the get row did. */
	@Benchmark
	public void putRegular() {
		regular.put( hit(), 1 );
	}

	@Benchmark
	public void putChm() {
		chm.put( hit(), 1 );
	}

	/** Compaction has to shift the hash slots too. */
	@Benchmark
	public boolean removePhase2() {
		boolean removed = phase2.remove( hit() );
		phase2.put( hit(), 1 );
		return removed;
	}

	@Benchmark
	public boolean removeLinked() {
		boolean removed = linked.remove( hit() );
		linked.put( hit(), 1 );
		return removed;
	}

	@Benchmark
	public boolean removeChm() {
		boolean removed = chm.remove( hit() );
		chm.put( hit(), 1 );
		return removed;
	}
}
