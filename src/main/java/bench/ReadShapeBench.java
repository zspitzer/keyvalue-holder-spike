package bench;

import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Item 1's A/B: the three read shapes of an UNPUBLISHED holder, measured against the same pre-filled holder and the
 * same key pool, so the only thing that differs between cells is the loop.
 *
 * <p>The reason this class exists at all: {@code ShapeBench} compares the bound read against the unbound one, which
 * confounds two variables - the loop shape and the memory-ordering regime ({@code getBound} validates a volatile
 * epoch and retries; the unbound path does neither). That comparison cannot tell you whether the mask pays. These
 * three cells share a holder that is never bound, never written during measurement, and never converted, so a
 * difference here is the loop and nothing else.</p>
 *
 * <p>Round 25's answer: the scan wins on hits at every {@code n} from 5 to 50 and ties on misses, so {@code get()}
 * now routes an unpublished holder straight to {@code scanSmall}. {@code getHitShipped} keeps measuring that path and
 * {@code getHitMask} keeps measuring the one it replaced, so the crossover stays re-measurable without a sysprop.</p>
 * <p>The A/B cells price each shape on its own, so the crossover can be re-measured without a sysprop and without
 * editing the shipped path. A shape that wins on hits and loses on misses is not a win, which is why both halves
 * are here.</p>
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 5 )
@Fork( 2 )
public class ReadShapeBench {

	@Param( { "5", "8", "13", "30", "50" } )
	int size;

	/** Filled once per trial and never written again - every cell reads the same bytes. */
	KeyValueArrHashed holder;
	Key[] present;
	Key[] absent;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		int headroom = size + 16;   // never resize: a growth would publish a new holder mid-measurement
		holder = new KeyValueArrHashed( headroom );
		for ( int i = 0; i < size; i++ ) holder.put( new Key( "k" + i ), i );

		// fresh instances carrying the stored h64: a real call site rarely hands back the stored Key, and
		// `equals` only runs after a hash hit either way
		present = new Key[ size ];
		absent = new Key[ size + 16 ];
		for ( int i = 0; i < size; i++ ) present[ i ] = new Key( "k" + i );
		for ( int i = 0; i < absent.length; i++ ) absent[ i ] = new Key( "absent-" + i );
	}

	private int cursor;

	private Key presentKey() {
		return present[ ( cursor++ & 0x7fffffff ) % size ];
	}

	private Key absentKey() {
		return absent[ ( cursor++ & 0x7fffffff ) % absent.length ];
	}

	// ---- hits ----

	/** The scalar scan over all {@code n}: the shape the unbound path had before the mask. */
	@Benchmark
	public Object getHitScan() {
		return holder.readScan( presentKey() );
	}

	/** The vectorised mask with the {@code n <= 8} tier removed, so the mask is priced at every {@code n}. */
	@Benchmark
	public Object getHitMask() {
		return holder.readMask( presentKey() );
	}

	/** The shipped shape: {@code scanSmall} on an unpublished holder, at every {@code n}. */
	@Benchmark
	public Object getHitShipped() {
		return holder.get( presentKey() );
	}

	// ---- misses ----
	// A miss is the other half of the question: the mask costs the same sweep on a miss as on a hit, while the
	// scalar scan also walks everything. A shape that wins on hits and loses on misses is not a win.

	@Benchmark
	public Object getMissScan() {
		return holder.readScan( absentKey() );
	}

	@Benchmark
	public Object getMissMask() {
		return holder.readMask( absentKey() );
	}

	@Benchmark
	public Object getMissShipped() {
		return holder.get( absentKey() );
	}
}
