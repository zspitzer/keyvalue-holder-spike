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
 * The bind cost in isolation: flipping {@code published} vs migrating the pairs into a {@code LinkedHashMap} and
 * wrapping it. This is the whole claimed win, so measure it before anything else.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class BindBench {

	@Param( { "1", "5", "13", "30", "50" } )
	int size;

	KeyValueArrHashed holder;
	MapArr mapArr;

	@Setup( org.openjdk.jmh.annotations.Level.Invocation )
	public void refill() {
		holder = new KeyValueArrHashed( size < 16 ? 16 : size * 2 );
		mapArr = new MapArr( size < 16 ? 16 : size * 2, true );
		for ( int i = 1; i <= size; i++ ) {
			Key k = new Key( "k" + i );
			holder.put( k, i );
			mapArr.put( k, i );
		}
	}

	/** setBind( true ) as designed: a flag flip. */
	@Benchmark
	public Object bindFlag() {
		holder.bind();
		return holder;
	}

	/** setBind( true ) today: convertToHashMap() + makeSynchronized(). */
	@Benchmark
	public Object bindConvertAndWrap() {
		mapArr.bind();
		return mapArr;
	}
}
