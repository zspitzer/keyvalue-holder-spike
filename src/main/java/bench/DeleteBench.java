package bench;

import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * The cost the design adds that today does not have: compaction on delete. Today's bound scope deletes from a
 * wrapped {@code LinkedHashMap}, which does not shift anything. This is the one operation that could make the
 * design worse than the wrapper, so it is measured separately.
 *
 * <p><b>Two lanes, because the design has two.</b> A holder that was never published runs the plain-store shift
 * ({@code compactShifted}); one that was bound runs the synced inline twin with its epoch and {@code setRelease} stores.
 * Up to 2026-12-08 this bench bound every holder, so every cell measured the synced lane - the one the drain does
 * <i>not</i> use. {@code UDFImpl.resolveValues} deletes from a {@code values} struct that is born transient and
 * never published, i.e. the <b>unbound</b> lane, which is 9.9% of the kvonly2 recording and had no benchmark at
 * all. {@link #removeUnbound()} is that lane; {@link #removeBound()} is the twin.
 *
 * <p><b>What the unbound arm is actually asking.</b> Not "is the unbound lane faster than ship today" - it is
 * "while this delete still exists, does the holder pay more for the drain than the delete we currently do". The
 * drain deletes from the source struct <i>today</i>, and the plan is to stop doing that (step 5 walks instead), but
 * the fix lands with the birth site in one cut, so the delete has to stay performant until then. The honest
 * comparison is therefore {@link #removeUnbound()} against {@link #removeWrappedUnbound()} - holder's unbound shift
 * versus the array shape's own shift - because both model a struct that is being drained and neither models a
 * published scope.
 *
 * <p>Note {@code MapArr}'s pre-bind shape also shifts: there is no unlink on the array path. So this pair is
 * shift-against-shift by construction, and the delta is the holder's array layout against the plain pair array, not
 * a shift against an unlink. {@link #removeBound()} / {@link #removeWrapped()} remain the published-scope pair -
 * they answer what a <i>bound</i> scope's delete costs, which is a different question and the one the original grid
 * answered.
 *
 * <p><b>One {@code @Group} per arm, deliberately.</b> A single shared {@code @Setup( Level.Invocation )} that built
 * every structure made every cell report the same {@code gc.alloc.rate.norm} (8280 B/op across all 48), because the
 * measured region allocated all four whatever the arm was. It also made the arms ~4x slower to run than they needed
 * to be and left each arm's timing carrying four constructions instead of one. Grouping keeps one setup per arm, so
 * allocation and the refill constant are both per-arm again.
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

	// Keys are immutable, so {@link #keys()} builds them once per trial; only the storage is rebuilt per invocation.
	Key[] keys;
	// Delete target, clamped to this combination's size. `@Param` runs the full Cartesian product, so `size=5` with
	// `index=50` is a legitimate combination that used to index past the end of `keys` and throw. Deriving it here
	// rather than in the benchmark keeps the lookup out of the measured op.
	int targetIdx;
	// The capacity both sides are built at, so the two shapes start from the same room.
	int capacity;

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
		capacity = size < 16 ? 16 : size * 2;
	}

	// ---- one state per arm; each rebuilds only the structure its arm deletes from ----

	/** A published holder: {@code bind()} ran, so deletes take the synced inline shift. */
	@State( Scope.Thread )
	public static class Bound {
		KeyValueArrHashed s;

		@Setup( org.openjdk.jmh.annotations.Level.Invocation )
		public void refill( DeleteBench b ) {
			s = new KeyValueArrHashed( b.capacity );
			for ( int i = 1; i <= b.size; i++ )
				s.put( b.keys[ i - 1 ], i );
			s.bind();
		}
	}

	/** The drain's lane: an unpublished holder, so deletes take the plain-store {@code compactShifted}. */
	@State( Scope.Thread )
	public static class Unbound {
		KeyValueArrHashed s;

		@Setup( org.openjdk.jmh.annotations.Level.Invocation )
		public void refill( DeleteBench b ) {
			s = new KeyValueArrHashed( b.capacity );
			for ( int i = 1; i <= b.size; i++ )
				s.put( b.keys[ i - 1 ], i );
			// no bind() - that is the whole point of this arm
		}
	}

	/** Today's bound scope: a wrapped {@code LinkedHashMap}, O(1) unlink. */
	@State( Scope.Thread )
	public static class Wrapped {
		MapArr s;

		@Setup( org.openjdk.jmh.annotations.Level.Invocation )
		public void refill( DeleteBench b ) {
			s = new MapArr( b.capacity, true );
			for ( int i = 1; i <= b.size; i++ )
				s.put( b.keys[ i - 1 ], i );
			s.bind();
		}
	}

	/** The unbound arm's comparison: the array shape, which shifts too - no unlink anywhere in the pair. */
	@State( Scope.Thread )
	public static class WrappedUnbound {
		MapArr s;

		@Setup( org.openjdk.jmh.annotations.Level.Invocation )
		public void refill( DeleteBench b ) {
			s = new MapArr( b.capacity, true );
			for ( int i = 1; i <= b.size; i++ )
				s.put( b.keys[ i - 1 ], i );
		}
	}

	// ---- the arms ----

	@Benchmark
	@Group( "bound" )
	public boolean removeBound( Bound st, DeleteBench b ) {
		boolean removed = st.s.remove( b.keys[ b.targetIdx ] );
		st.s.put( b.keys[ b.targetIdx ], b.index );   // delete-then-re-add, back at the tail
		return removed;
	}

	/**
	 * The drain's lane: an unbound holder, deleting a present key, then re-adding at the tail. This is the op
	 * {@code UDFImpl.resolveValues} runs per declared argument and {@code flattenArgumentRest}'s leftover tail runs
	 * per surplus positional - the 9.9% of the kvonly2 recording measured in {@code jdk25-vt-r1-all.txt}.
	 *
	 * <p>Delete-then-re-add as everywhere else, so the re-add's append is in the number. Unbound has no epoch and no
	 * {@code setRelease} stores, so this is the cheapest form of the shift the holder can pay.
	 */
	@Benchmark
	@Group( "unbound" )
	public boolean removeUnbound( Unbound st, DeleteBench b ) {
		boolean removed = st.s.remove( b.keys[ b.targetIdx ] );
		st.s.put( b.keys[ b.targetIdx ], b.index );
		return removed;
	}

	@Benchmark
	@Group( "wrapped" )
	public boolean removeWrapped( Wrapped st, DeleteBench b ) {
		boolean removed = st.s.remove( b.keys[ b.targetIdx ] );
		st.s.put( b.keys[ b.targetIdx ], b.index );
		return removed;
	}

	/**
	 * The unbound arm's comparison. Both this and {@link #removeUnbound} model a drained struct that was never
	 * published, and {@code MapArr}'s array shape shifts on remove too - so the delta is the holder's array layout
	 * against the plain pair array, with no unlink anywhere in the pair and no bind cost on either side.
	 */
	@Benchmark
	@Group( "wrappedUnbound" )
	public boolean removeWrappedUnbound( WrappedUnbound st, DeleteBench b ) {
		boolean removed = st.s.remove( b.keys[ b.targetIdx ] );
		st.s.put( b.keys[ b.targetIdx ], b.index );
		return removed;
	}
}
