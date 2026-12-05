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
 * Bytes per struct, not time. The scan numbers say the holder is faster; this says whether it is also
 * smaller, which is what gates defaulting small structs to {@code TYPE_KV}. Each op builds one struct of
 * exactly {@code size} keys at exact capacity and hands it to the blackhole, so the gc profiler reports the
 * allocation that struct costs. Growth copies are excluded by sizing exactly; the values themselves are
 * shared {@code Integer} instances, so they are not counted.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class FootprintBench {

	@Param( { "3", "5", "13", "30", "50", "100", "256", "512" } )
	int size;

	Key[] keys;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		keys = new Key[ size ];
		for ( int i = 0; i < size; i++ ) keys[ i ] = new Key( "k" + ( i + 1 ) );
	}

	/** Two arrays sized to the pair count: {@code Object[size*2]} + {@code long[size]}. */
	@Benchmark
	public void holder( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( size * 2 );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], 1 );
		a.bind();
		bh.consume( a );
	}

	/** Today's bound {@code arguments} shape: {@code LinkedHashMap} plus one node per entry plus the wrapper. */
	@Benchmark
	public void wrapped( Blackhole bh ) {
		MapArr a = new MapArr( size < 16 ? 16 : size * 2, false );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], 1 );
		a.bind();
		bh.consume( a );
	}

	/** Today's bound {@code local} shape: {@code HashMap} plus nodes plus the wrapper. */
	@Benchmark
	public void regular( Blackhole bh ) {
		MapArr a = new MapArr( size < 16 ? 16 : size * 2, false, MapArr.Shape.REGULAR );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], 1 );
		a.bind();
		bh.consume( a );
	}

	/** The concurrent map alternative: no wrapper, one node per entry. */
	@Benchmark
	public void chm( Blackhole bh ) {
		MapArr a = new MapArr( size < 16 ? 16 : size * 2, false, MapArr.Shape.CHM );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], 1 );
		a.bind();
		bh.consume( a );
	}

	/**
	 * The holder plus arm 3's index: the arm's whole allocation beyond the pair arrays is one {@code short[]} of
	 * {@link Sidecar#capacityFor( int, int )} slots, no object per entry. Sized from the same rule the read cells
	 * allocate with, so {@code sidecar - holder} here is exactly the bytes {@code INDEX_THRESHOLD} is trading against
	 * the scan it removes.
	 * <p>
	 * Built inside the op, not in setup, because the gc profiler only sees what the op allocates. The holder is
	 * presized to {@code size * 2} so neither cell pays a growth copy, which is what makes the difference the index
	 * alone.
	 */
	@Benchmark
	public void sidecar( Blackhole bh ) {
		KeyValueArrHashed a = new KeyValueArrHashed( size * 2 );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], 1 );
		a.bind();
		KeyValueArrHashed.Holder x = a.holder();
		bh.consume( Sidecar.build( x.data, x.hashes, a.size(), Sidecar.capacityFor( a.size(), 0 ) ) );
		bh.consume( a );
	}

}
