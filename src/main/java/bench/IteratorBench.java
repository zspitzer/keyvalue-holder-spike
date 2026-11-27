package bench;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * The iterator question: what a walk over a bound scope costs and allocates.
 *
 * <ul>
 * <li>{@code entryHolder} — the reused {@code Entry} plus one validated {@code getAtPair} per step, mirroring
 * {@code HolderBackend.LiveEntryIterator}. Must read 0 {@code obj/op} and one epoch validation per step.</li>
 * <li>{@code entryLinked} — the parity bar: {@code LinkedHashMap.entrySet()} hands back the live {@code Node}
 * and allocates nothing. "fewer allocations than the holder had" is not enough; this is the number to match.</li>
 * <li>{@code keysArray} — {@code structKeyArray()}, which is an array copy of the keys.</li>
 * </ul>
 *
 * Run with {@code -prof gc} and read {@code obj/op} beside {@code ns/op}.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Benchmark )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class IteratorBench {

	@Param( { "1", "8", "13", "50" } )
	int size;

	KeyValueArrHashed bound;
	LinkedHashMap<Key, Object> linked;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		bound = new KeyValueArrHashed( size );
		linked = new LinkedHashMap<Key, Object>( Math.max( size, 16 ) );
		for ( int i = 0; i < size; i++ ) {
			Key k = new Key( "k" + ( i + 1 ) );
			bound.put( k, i + 1 );
			linked.put( k, i + 1 );
		}
		bound.bind();
	}

	/** The holder walk: one reused Entry, one validated pair read per step. */
	@Benchmark
	public void entryHolder( Blackhole bh ) {
		Iterator<Map.Entry<Key, Object>> it = bound.entryIterator();
		while ( it.hasNext() ) {
			Map.Entry<Key, Object> e = it.next();
			bh.consume( e.getKey() );
			bh.consume( e.getValue() );
		}
	}

	/** The parity bar: the map hands back its live node, allocating nothing but the iterator itself. */
	@Benchmark
	public void entryLinked( Blackhole bh ) {
		for ( Map.Entry<Key, Object> e: linked.entrySet() ) {
			bh.consume( e.getKey() );
			bh.consume( e.getValue() );
		}
	}

	/** {@code structKeyArray()} — an array copy of the keys, no entry objects at all. */
	@Benchmark
	public void keysArray( Blackhole bh ) {
		bh.consume( bound.keys() );
	}
}
