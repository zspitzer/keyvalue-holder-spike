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
	// Keys are immutable, so {@link #keys()} builds them once per trial; only the holder is rebuilt per invocation.
	Key[] keys;
	// Delete target, clamped to this combination's size. `@Param` runs the full Cartesian product, so `size=5` with
	// `index=50` is a legitimate combination that used to index past the end of `keys` and throw. Deriving it here
	// rather than in the benchmark keeps the lookup out of the measured op.
	int targetIdx;
	/**
	 * The keys are immutable and identical for every invocation, so they are built once per trial. They used to be
	 * built inside the per-invocation refill, which put `size` fresh `Key` constructions (each hashing a String) inside
	 * the measured region and polluted both the timing and the GC profile.
	 */
	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void keys() {
		keys = new Key[ size ];
		for ( int i = 1; i <= size; i++ )
			keys[ i - 1 ] = new Key( "k" + i );
		targetIdx = Math.min( index, size ) - 1;
	}

	/** The holder has to be rebuilt per invocation — the benchmark deletes from it — but only the holder, not the keys. */
	@Setup( org.openjdk.jmh.annotations.Level.Invocation )
	public void refill() {
		bound = new KeyValueArrHashed( size < 16 ? 16 : size * 2 );
		wrapped = new MapArr( size < 16 ? 16 : size * 2, true );
		for ( int i = 1; i <= size; i++ ) {
			bound.put( keys[ i - 1 ], i );
			wrapped.put( keys[ i - 1 ], i );
		}
		bound.bind();
		wrapped.bind();
	}

	@Benchmark
	public boolean removeBound() {
		boolean removed = bound.remove( keys[ targetIdx ] );
		bound.put( keys[ targetIdx ], index );   // delete-then-re-add, back at the tail
		return removed;
	}

	@Benchmark
	public boolean removeWrapped() {
		boolean removed = wrapped.remove( keys[ targetIdx ] );
		wrapped.put( keys[ targetIdx ], index );
		return removed;
	}
}
