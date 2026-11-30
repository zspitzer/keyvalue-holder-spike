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

	// 500 and 1000 belong to `ci/shapes.sh`, which passes them with -p. Kept out of the default so a bare
	// `run.bat scan ScanBench` stays the size it was.
	@Param( { "13", "30", "50", "64", "128", "256" } )
	int size;

	KeyValueArrHashed phase2;
	MapArr linked;
	MapArr regular;
	MapArr chm;
	Key[] hitKeys;
	Key[] missKeys;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		int cap = size < 16 ? 16 : size * 2;
		phase2 = new KeyValueArrHashed( size * 2 );
		linked = new MapArr( cap, false, MapArr.Shape.LINKED );
		regular = new MapArr( cap, false, MapArr.Shape.REGULAR );
		chm = new MapArr( cap, false, MapArr.Shape.CHM );
		for ( int i = 1; i <= size; i++ ) {
			Key k = new Key( "k" + i );
			phase2.put( k, i );
			linked.put( k, i );
			regular.put( k, i );
			chm.put( k, i );
		}
		phase2.bind();
		linked.bind();
		regular.bind();
		chm.bind();
		hitKeys = new Key[ size ];
		missKeys = new Key[ size ];
		for ( int i = 0; i < size; i++ ) {
			hitKeys[ i ] = new Key( "k" + ( i + 1 ) );
			missKeys[ i ] = new Key( "absent-" + i );
		}
		// c7's reuse buffer, sized to the capacity so keys( dst ) always reuses it. Allocated here rather than in a
		// second @Setup because JMH does not order multiple setup methods, and the capacity is already derived above.
		dstBound = new Key[ cap ];
	}

	private int cursor;

	private Key hit() {
		return hitKeys[ ( cursor++ & 0x7fffffff ) % size ];
	}

	private Key miss() {
		return missKeys[ ( cursor++ & 0x7fffffff ) % size ];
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
