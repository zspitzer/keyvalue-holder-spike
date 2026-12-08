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
 * The half {@link DeleteBench} cannot see: a delete costs the shift, but it also costs every subsequent read its
 * index. {@code remove( Key )} calls {@code dropIndex( h )} before the scan, so a delete that hit nothing still
 * destroys the sidecar and the next read falls back to {@code scanSmall}.
 *
 * <p>Both holder arms re-attach the index at the START of the invocation and then either do a bare read
 * ({@code readOnlyArm}) or a delete followed by that same read ({@code deleteThenReadArm}). The delta is exactly
 * what the delete costs the read that follows it, and nothing else: the refill is identical, the read is
 * identical, the only difference is the remove in front of it.
 *
 * <p><b>Why not a delete-re-add arm.</b> {@code put} drops the index too (it is a write that shifts nothing but
 * adds a key the index never saw), so a delete-then-re-add arm would lose the index via the re-add and price the
 * same thing as {@code deleteThenReadArm}. There is no way to keep the index across a remove today - that is the
 * very thing the hit-path {@code dropIndex} change would enable, and this cell is what will show it.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class DeleteReadBench {

	@Param( { "5", "13", "30", "50" } )
	int size;

	KeyValueArrHashed bound;
	MapArr wrapped;
	Key[] keys;
	int targetIdx;
	// a key that is never inserted, so remove() takes the miss path - the one the fix changed
	Key absent;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void keys() {
		keys = new Key[ size ];
		for ( int i = 1; i <= size; i++ )
			keys[ i - 1 ] = new Key( "k" + i );
		// Read the LAST key, not an early one. A fallback scan for a key at slot 1 terminates after two
		// comparisons, so a sidecar probe and a scan are indistinguishable there - which is why an earlier
		// version of this bench measured no difference at all. Only a near-tail key makes scanSmall walk the array.
		targetIdx = size - 1;
		absent = new Key( "never-inserted" );
	}

	/**
	 * The sidecar is attached per invocation rather than in {@link #keys()}, because the first write drops it. This
	 * rebuild is inside the measured region and dominates the absolute - read the deltas, never the ns/op.
	 */
	@Setup( org.openjdk.jmh.annotations.Level.Invocation )
	public void refill() {
		bound = new KeyValueArrHashed( size < 16 ? 16 : size * 2 );
		for ( int i = 1; i <= size; i++ ) {
			bound.put( keys[ i - 1 ], i );
		}
		bound.bind();
		bound.attachSidecar( Sidecar.capacityFor( size, 0 ) );

		wrapped = new MapArr( size < 16 ? 16 : size * 2, true );
		for ( int i = 1; i <= size; i++ ) {
			wrapped.put( keys[ i - 1 ], i );
		}
		wrapped.bind();
	}

	/** The baseline: the same read with no delete in front of it, so the index is still there. */
	@Benchmark
	public Object readOnlyArm() {
		return bound.getArm( keys[ targetIdx ] );
	}

	/** The read after a delete: the delete dropped the index, so this scans instead of probing. */
	@Benchmark
	public Object deleteThenReadArm() {
		bound.remove( keys[ 0 ] );
		return bound.getArm( keys[ targetIdx ] );
	}

	/** The control: a wrapped map, same read, no index to lose. */
	@Benchmark
	public Object readOnlyWrapped() {
		return wrapped.get( keys[ targetIdx ] );
	}

	/** The control with the delete in front, so the map's delete cost sits beside the holder's. */
	@Benchmark
	public Object deleteThenReadWrapped() {
		wrapped.remove( keys[ 0 ] );
		return wrapped.get( keys[ targetIdx ] );
	}

	/**
	 * A delete that MISSES, then a read. This is the cell the hit-path {@code dropIndex} change is about: a miss
	 * shifts nothing, so the index is genuinely worthless to throw away, and before the fix it was thrown away anyway.
	 * The absent key is {@code keys[ size - 1 ]} renamed into a key that was never inserted.
	 */
	@Benchmark
	public Object missThenReadArm() {
		bound.remove( absent );
		return bound.getArm( keys[ targetIdx ] );
	}

	/**
	 * The rest tail's terminating miss: a scan that finds nothing, then a read. The drain pays this once per call,
	 * which is what made the unconditional drop compound.
	 */
	@Benchmark
	public Object missThenReadWrapped() {
		wrapped.remove( absent );
		return wrapped.get( keys[ targetIdx ] );
	}
}
