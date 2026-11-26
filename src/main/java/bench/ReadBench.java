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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Access cost on a scope. {@code plain} must stay at parity with today, since 99% of bound scopes are still
 * touched by one thread — the seqlock validation tax shows up in {@code bound}, and the wrapped map is the
 * current behaviour it should beat.
 */
@BenchmarkMode( org.openjdk.jmh.annotations.Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( org.openjdk.jmh.annotations.Scope.Benchmark )
@Warmup( iterations = 3 )
@Measurement( iterations = 3 )
@Fork( 3 )
public class ReadBench {

	@Param( { "1", "5", "13", "30", "50" } )
	int size;

	KeyValueArr plain;
	KeyValueArr bound;
	MapArr wrapped;

	String[] lookupKeys;
	// plain field, racy increment: it only picks a lookup key, and any race lands on a valid index
	int cursor;

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		plain = new KeyValueArr( size < 16 ? 16 : size * 2 );
		bound = new KeyValueArr( size < 16 ? 16 : size * 2 );
		wrapped = new MapArr( size < 16 ? 16 : size * 2, true );
		for ( int i = 1; i <= size; i++ ) {
			plain.put( "k" + i, i );
			bound.put( "k" + i, i );
			wrapped.put( "k" + i, i );
		}
		bound.bind();
		wrapped.bind();
		lookupKeys = new String[ size ];
		for ( int i = 0; i < size; i++ ) lookupKeys[ i ] = "k" + ( i + 1 );
	}

	private String key() {
		return lookupKeys[ ( cursor++ & 0x7fffffff ) % size ];
	}

	@Benchmark
	public Object getPlain() {
		return plain.get( key() );
	}

	@Benchmark
	public Object getBound() {
		return bound.get( key() );
	}

	@Benchmark
	public Object getWrapped() {
		return wrapped.get( key() );
	}

	@Benchmark
	public Object getAtPlain() {
		return plain.getAt( 1 );
	}

	@Benchmark
	public Object getAtBound() {
		return bound.getAt( 1 );
	}

	@Benchmark
	public Object getAtWrapped() {
		return wrapped.getAt( 1 );
	}

	/** structKeyArray() / for-in over the scope. */
	@Benchmark
	public Object keysPlain() {
		return plain.keys();
	}

	@Benchmark
	public Object keysBound() {
		return bound.keys();
	}

	@Benchmark
	public Object keysWrapped() {
		return wrapped.keys();
	}

	/** The write path a bound scope pays per key. */
	@Benchmark
	public void putBound() {
		bound.put( key(), 1 );
	}

	@Benchmark
	public void putWrapped() {
		wrapped.put( key(), 1 );
	}

	@Threads( 16 )
	@Benchmark
	public Object getBoundContended() {
		return bound.get( key() );
	}

	@Threads( 16 )
	@Benchmark
	public void putBoundContended() {
		bound.put( key(), 1 );
	}

	@Threads( 16 )
	@Benchmark
	public void putWrappedContended() {
		wrapped.put( key(), 1 );
	}

	@Threads( 16 )
	@Benchmark
	public Object getWrappedContended() {
		return wrapped.get( key() );
	}
}
