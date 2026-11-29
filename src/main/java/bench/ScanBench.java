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
