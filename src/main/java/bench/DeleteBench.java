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
 * The cost the design adds that today does not have: compaction on delete. Today's bound scope deletes from a
 * wrapped {@code LinkedHashMap}, which does not shift anything. This is the one operation that could make the
 * design worse than the wrapper, so it is measured separately.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class DeleteBench {

	@Param( { "5", "13", "30", "50" } )
	int size;

	@Param( { "1", "13", "50" } )
	int index;

	KeyValueArrHashed bound;
	MapArr wrapped;
	// Keys are built once per invocation so the measured op pays the scan and compaction, not a fresh hash
	Key[] keys;

	@Setup( org.openjdk.jmh.annotations.Level.Invocation )
	public void refill() {
		bound = new KeyValueArrHashed( size < 16 ? 16 : size * 2 );
		wrapped = new MapArr( size < 16 ? 16 : size * 2, true );
		keys = new Key[ size ];
		for ( int i = 1; i <= size; i++ ) {
			Key k = new Key( "k" + i );
			keys[ i - 1 ] = k;
			bound.put( k, i );
			wrapped.put( k, i );
		}
		bound.bind();
		wrapped.bind();
	}

	@Benchmark
	public boolean removeBound() {
		boolean removed = bound.remove( keys[ index - 1 ] );
		bound.put( keys[ index - 1 ], index );   // delete-then-re-add, back at the tail
		return removed;
	}

	@Benchmark
	public boolean removeWrapped() {
		boolean removed = wrapped.remove( keys[ index - 1 ] );
		wrapped.put( keys[ index - 1 ], index );
		return removed;
	}
}
