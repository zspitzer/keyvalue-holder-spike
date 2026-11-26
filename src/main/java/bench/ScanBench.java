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
 * The shipped scan: parallel {@code long[] hashes} + branch-free {@code matchMask} on a bound scope,
 * plus the write cost it pays to buy that scan. The linear {@code equals} scan it replaced is recorded
 * in the spec as the comparison that justified the hash array; its cells are gone so this matrix only
 * runs the design we landed on.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Thread )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class ScanBench {

	@Param( { "13", "30", "50" } )
	int size;

	KeyValueArrHashed phase2;
	String[] hitKeys;
	String[] missKeys;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		phase2 = new KeyValueArrHashed( size * 2 );
		for ( int i = 1; i <= size; i++ ) {
			phase2.put( "k" + i, i );
		}
		phase2.bind();
		hitKeys = new String[ size ];
		missKeys = new String[ size ];
		for ( int i = 0; i < size; i++ ) {
			hitKeys[ i ] = "k" + ( i + 1 );
			missKeys[ i ] = "absent-" + i;
		}
	}

	private int cursor;

	private String hit() {
		return hitKeys[ ( cursor++ & 0x7fffffff ) % size ];
	}

	private String miss() {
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

	/** The cost the hash array pays per append: one extra hash store, and a hash array copy on growth. */
	@Benchmark
	public void putPhase2() {
		phase2.put( hit(), 1 );
	}

	/** Compaction has to shift the hash slots too. */
	@Benchmark
	public boolean removePhase2() {
		boolean removed = phase2.remove( hit() );
		phase2.put( hit(), 1 );
		return removed;
	}
}
