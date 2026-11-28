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

	KeyValueArrHashed plain;
	KeyValueArrHashed bound;
	MapArr wrapped;
	MapArr regular;
	MapArr chm;

	Key[] lookupKeys;
	// The write key the read-heavy cells punch, built once so construction is never measured
	static final Key K1 = new Key( "k1" );
	/**
	 * The lookup cursor, per thread. It only picks a key, so a race on it would be harmless — but a field on the
	 * benchmark instance is read through JMH's synchronized wrapper, so `cursor++` costs a monitor enter/exit and the
	 * 16-thread cells contend on it. That was ~10 ns of the get itself, and far more under `@Threads( 16 )`, where the
	 * cells measuring contention were measuring the cursor. See kv-phase-6 register 22.
	 */
	@State( org.openjdk.jmh.annotations.Scope.Thread )
	public static class Cursor {

		int i;
	}

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		plain = new KeyValueArrHashed( size );
		bound = new KeyValueArrHashed( size );
		wrapped = new MapArr( size < 16 ? 16 : size * 2, true );
		regular = new MapArr( size < 16 ? 16 : size * 2, true, MapArr.Shape.REGULAR );
		chm = new MapArr( size < 16 ? 16 : size * 2, true, MapArr.Shape.CHM );
		for ( int i = 1; i <= size; i++ ) {
			Key k = new Key( "k" + i );
			plain.put( k, i );
			bound.put( k, i );
			wrapped.put( k, i );
			regular.put( k, i );
			chm.put( k, i );
		}
		bound.bind();
		wrapped.bind();
		regular.bind();
		chm.bind();
		lookupKeys = new Key[ size ];
		for ( int i = 0; i < size; i++ ) lookupKeys[ i ] = new Key( "k" + ( i + 1 ) );
	}

	private Key key( Cursor c ) {
		return lookupKeys[ ( c.i++ & 0x7fffffff ) % size ];
	}

	@Benchmark
	public Object getPlain( Cursor c ) {
		return plain.get( key( c ) );
	}

	@Benchmark
	public Object getBound( Cursor c ) {
		return bound.get( key( c ) );
	}

	@Benchmark
	public Object getWrapped( Cursor c ) {
		return wrapped.get( key( c ) );
	}

	/** The {@code LocalImpl} shape today: synchronized {@code HashMap}. */
	@Benchmark
	public Object getRegular( Cursor c ) {
		return regular.get( key( c ) );
	}

	/** The alternative: {@code ConcurrentHashMapNullSupport}, no wrapper. */
	@Benchmark
	public Object getChm( Cursor c ) {
		return chm.get( key( c ) );
	}

	@Benchmark
	public Object getAtPlain( Cursor c ) {
		return plain.getAt( 0 );
	}

	@Benchmark
	public Object getAtBound( Cursor c ) {
		return bound.getAt( 0 );
	}

	@Benchmark
	public Object getAtWrapped( Cursor c ) {
		return wrapped.getAt( 0 );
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
	public void putBound( Cursor c ) {
		bound.put( key( c ), 1 );
	}

	/** Interleaved read and write on one scope, 1:1 — the pessimistic blend, not real traffic. */
	@Benchmark
	public Object mixedPlain( Cursor c ) {
		Key k = key( c );
		Object v = plain.get( k );
		plain.put( k, 1 );
		return v;
	}

	@Benchmark
	public Object mixedBound( Cursor c ) {
		Key k = key( c );
		Object v = bound.get( k );
		bound.put( k, 1 );
		return v;
	}

	@Benchmark
	public void putWrapped( Cursor c ) {
		wrapped.put( key( c ), 1 );
	}

	@Benchmark
	public Object mixedWrapped( Cursor c ) {
		Key k = key( c );
		Object v = wrapped.get( k );
		wrapped.put( k, 1 );
		return v;
	}

	/**
	 * The shape CFML actually produces: reads fan out over the whole scope, writes land on a narrow set of
	 * hot keys. One op is eight reads plus one write to a fixed key, so the aggregate should sit near the
	 * pure read number rather than between read and write.
	 */
	@Benchmark
	public Object readHeavyPlain( Cursor c ) {
		Object v = null;
		for ( int i = 0; i < 8; i++ ) v = plain.get( key( c ) );
		plain.put( K1, 1 );
		return v;
	}

	@Benchmark
	public Object readHeavyBound( Cursor c ) {
		Object v = null;
		for ( int i = 0; i < 8; i++ ) v = bound.get( key( c ) );
		bound.put( K1, 1 );
		return v;
	}

	@Benchmark
	public Object readHeavyWrapped( Cursor c ) {
		Object v = null;
		for ( int i = 0; i < 8; i++ ) v = wrapped.get( key( c ) );
		wrapped.put( K1, 1 );
		return v;
	}

	@Benchmark
	public Object readHeavyRegular( Cursor c ) {
		Object v = null;
		for ( int i = 0; i < 8; i++ ) v = regular.get( key( c ) );
		regular.put( K1, 1 );
		return v;
	}

	@Benchmark
	public Object readHeavyChm( Cursor c ) {
		Object v = null;
		for ( int i = 0; i < 8; i++ ) v = chm.get( key( c ) );
		chm.put( K1, 1 );
		return v;
	}

	/** Same blend under 16 threads — the write bumps the epoch, so this is where validation costs show up. */
	@Threads( 16 )
	@Benchmark
	public Object readHeavyBoundContended( Cursor c ) {
		Object v = null;
		for ( int i = 0; i < 8; i++ ) v = bound.get( key( c ) );
		bound.put( K1, 1 );
		return v;
	}

	@Threads( 16 )
	@Benchmark
	public Object readHeavyWrappedContended( Cursor c ) {
		Object v = null;
		for ( int i = 0; i < 8; i++ ) v = wrapped.get( key( c ) );
		wrapped.put( K1, 1 );
		return v;
	}

	@Threads( 16 )
	@Benchmark
	public Object getBoundContended( Cursor c ) {
		return bound.get( key( c ) );
	}

	@Threads( 16 )
	@Benchmark
	public void putBoundContended( Cursor c ) {
		bound.put( key( c ), 1 );
	}

	@Threads( 16 )
	@Benchmark
	public void putWrappedContended( Cursor c ) {
		wrapped.put( key( c ), 1 );
	}

	@Threads( 16 )
	@Benchmark
	public Object getWrappedContended( Cursor c ) {
		return wrapped.get( key( c ) );
	}
}
