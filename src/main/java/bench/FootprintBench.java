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

	@Param( { "3", "5", "13", "30", "50" } )
	int size;

	String[] keys;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		keys = new String[ size ];
		for ( int i = 0; i < size; i++ ) keys[ i ] = "k" + ( i + 1 );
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

	/** Unbound array shape, the 99% case: one {@code Object[]} and no map until it escapes. */
	@Benchmark
	public void plain( Blackhole bh ) {
		KeyValueArr a = new KeyValueArr( size < 16 ? 16 : size * 2 );
		for ( int i = 0; i < size; i++ ) a.put( keys[ i ], 1 );
		bh.consume( a );
	}
}
