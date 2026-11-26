package bench;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Model of {@code KeyValueHolder} with parallel {@code long[] hashes} and a C2 SuperWord-friendly
 * branch-free {@link #matchMask(long[], int, long)} scan (auto-vectorizing to AVX-512 {@code vpcmpeqq}
 * on Zen 5 / 9950X3D).
 *
 * Two modes, mirroring {@code ArrayImpl.sync} (ArrayImpl.java:124):
 * <ul>
 *   <li>{@code !published} — plain array reads and writes, no fence, no lock. Today's fast path.</li>
 *   <li>{@code published} — lock-free validated reads, lazy-locked seqlock writes and deletes.</li>
 * </ul>
 */
public final class KeyValueArrHashed {

	static final Object NOT_FOUND = new Object();

	/** jcstress negative control: reads skip the epoch re-validation. Don't port. */
	static final boolean NO_VALIDATE = Boolean.getBoolean( "kv.novalidate" );

	/** Growth floor, matching {@code KeyValueHolder.grow}: {@code Math.max( n * 2, 16 ) }. Overridable so the
	 * sizing cells can test the floor itself ({@code -Dkv.growfloor=8}). */
	static final int GROW_FLOOR = Integer.getInteger( "kv.growfloor", 16 );

	private static final class Holder {
		final Object[] data;              // pairs at [0, count*2), contiguous
		final long[] hashes;              // parallel 64-bit hashes at [0, count), contiguous
		final Map<String, Object> map;    // null until converted
		volatile int count;
		volatile int epoch;               // odd = a write is in flight

		Holder( Object[] data, long[] hashes, int count, int epoch, Map<String, Object> map ) {
			this.data = data;
			this.hashes = hashes;
			this.count = count;
			this.epoch = epoch;
			this.map = map;
		}
	}

	private static final VarHandle COUNT, EPOCH, ELEMENT;
	static {
		try {
			MethodHandles.Lookup l = MethodHandles.lookup();
			COUNT = l.findVarHandle( Holder.class, "count", int.class );
			EPOCH = l.findVarHandle( Holder.class, "epoch", int.class );
			ELEMENT = MethodHandles.arrayElementVarHandle( Object[].class );
		}
		catch ( Exception e ) {
			throw new ExceptionInInitializerError( e );
		}
	}

	private volatile Holder h;
	private volatile boolean published;
	private volatile Thread owner;
	private volatile int holds;
	private volatile boolean viaLock;
	private volatile ReentrantLock lock;

	KeyValueArrHashed() {
		this( 16 );
	}

	KeyValueArrHashed( int capacity ) {
		h = new Holder( new Object[capacity * 2], new long[capacity], 0, 0, null );
	}

	/** {@code setBind( true )}. The volatile write is the release that publishes plain stores made before it. */
	void bind() {
		published = true;
	}

	boolean isBound() {
		return published;
	}

	boolean isConverted() {
		return h.map != null;
	}

	/**
	 * Mixes 32-bit String.hashCode() into a 64-bit hash to stand in for {@code KeyImpl.h64()} in this
	 * standalone benchmark model. In Lucee 9, replace directly with {@code ((KeyImpl) key).h64()}.
	 */
	private static long hash64( String key ) {
		long h = key.hashCode();
		h ^= ( h >>> 16 );
		h *= 0x85ebca6bL;
		h ^= ( h >>> 13 );
		h *= 0xc2b2ae35L;
		h ^= ( h >>> 16 );
		return h;
	}

	/** Test hook: force two live slots to share one hash so the collision fall-through is exercised. */
	void collideHashes( int fromIndex, int toIndex ) {
		Holder x = h;
		long target = x.hashes[ fromIndex ];
		x.hashes[ toIndex ] = target;
		VarHandle.storeStoreFence();
	}

	/**
	 * Counted reduction loop with zero early exits or method calls so C2 SuperWord auto-vectorizes
	 * it onto SIMD registers (8-wide AVX-512 {@code vpcmpeqq} on Zen 5).
	 *
	 * @return bitmask of matching indices in {@code [0, min(n, 64))}, or {@code 0L} on miss
	 */
	private static long matchMask( long[] hashes, int n, long targetHash ) {
		long mask = 0L;
		int limit = n < 64 ? n : 64;
		for ( int i = 0; i < limit; i++ ) {
			mask |= ( hashes[i] == targetHash ) ? ( 1L << i ) : 0L;
		}
		return mask;
	}

	// ---- reads ----

	Object get( String key ) {
		if ( h.map != null ) {
			Holder c = h;
			return mapRead( c.map, key );
		}
		long targetHash = hash64( key );
		if ( !published ) {
			Holder x = h;
			int n = x.count;
			long[] hs = x.hashes;
			Object[] d = x.data;
			long mask = matchMask( hs, n, targetHash );
			while ( mask != 0L ) {
				int idx = Long.numberOfTrailingZeros( mask );
				if ( key.equals( d[idx * 2] ) ) return d[idx * 2 + 1];
				mask &= mask - 1L;
			}
			for ( int i = 64; i < n; i++ ) {
				if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) return d[i * 2 + 1];
			}
			return NOT_FOUND;
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			Holder x = h;
			if ( x.map != null ) return mapRead( x.map, key );
			int e = x.epoch;
			if ( ( e & 1 ) != 0 ) continue;
			int n = x.count;
			long[] hs = x.hashes;
			Object[] d = x.data;
			Object found = NOT_FOUND;

			long mask = matchMask( hs, n, targetHash );
			while ( mask != 0L ) {
				int idx = Long.numberOfTrailingZeros( mask );
				Object k = ELEMENT.getAcquire( d, idx * 2 );
				if ( key.equals( k ) ) {
					found = ELEMENT.getAcquire( d, idx * 2 + 1 );
					break;
				}
				mask &= mask - 1L;
			}
			if ( found == NOT_FOUND && n > 64 ) {
				for ( int i = 64; i < n; i++ ) {
					if ( hs[i] == targetHash && key.equals( ELEMENT.getAcquire( d, i * 2 ) ) ) {
						found = ELEMENT.getAcquire( d, i * 2 + 1 );
						break;
					}
				}
			}
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return found;
		}
		return readUnderLock( key, targetHash );
	}

	/** {@code ArgumentImpl.getE( int )} — 1-based positional into the declaration order. */
	Object getAt( int index ) {
		if ( index < 1 ) throw new IllegalArgumentException( "invalid index [" + index + "]" );
		if ( h.map != null ) {
			Holder c = h;
			return positionIn( c.map, index );
		}
		if ( !published ) {
			Holder x = h;
			if ( index > x.count ) throw new IllegalArgumentException( "invalid index [" + index + "]" );
			return x.data[( index - 1 ) * 2 + 1];
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			Holder x = h;
			if ( x.map != null ) return positionIn( x.map, index );
			int e = x.epoch;
			if ( ( e & 1 ) != 0 ) continue;
			int n = x.count;
			if ( index > n ) {
				if ( h == x && x.epoch == e ) throw new IllegalArgumentException( "invalid index [" + index + "]" );
				continue;
			}
			Object[] d = x.data;
			Object v = ELEMENT.getAcquire( d, ( index - 1 ) * 2 + 1 );
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return v;
		}
		return positionUnderLock( index );
	}

	List<String> keys() {
		if ( h.map != null ) {
			Holder c = h;
			return new ArrayList<String>( c.map.keySet() );
		}
		if ( !published ) {
			Holder x = h;
			List<String> out = new ArrayList<String>( x.count );
			for ( int i = 0; i < x.count; i++ ) out.add( (String) x.data[i * 2] );
			return out;
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			Holder x = h;
			if ( x.map != null ) return new ArrayList<String>( x.map.keySet() );
			int e = x.epoch;
			if ( ( e & 1 ) != 0 ) continue;
			int n = x.count;
			Object[] d = x.data;
			List<String> out = new ArrayList<String>( n );
			for ( int i = 0; i < n; i++ ) out.add( (String) ELEMENT.getAcquire( d, i * 2 ) );
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return out;
		}
		return keysUnderLock();
	}

	int size() {
		Holder x = h;
		if ( x.map != null ) return x.map.size();
		return x.count;
	}

	private Object mapRead( Map<String, Object> map, String key ) {
		return map.containsKey( key ) ? map.get( key ) : NOT_FOUND;
	}

	private Object positionIn( Map<String, Object> map, int index ) {
		int i = 0;
		for ( String k: map.keySet() ) {
			if ( ++i == index ) return map.get( k );
		}
		throw new IllegalArgumentException( "invalid index [" + index + "]" );
	}

	private Object readUnderLock( String key, long targetHash ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return mapRead( x.map, key );
			long[] hs = x.hashes;
			for ( int i = 0; i < x.count; i++ ) {
				if ( hs[i] == targetHash && key.equals( x.data[i * 2] ) ) return x.data[i * 2 + 1];
			}
			return NOT_FOUND;
		}
		finally {
			unlock();
		}
	}

	private Object positionUnderLock( int index ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return positionIn( x.map, index );
			if ( index > x.count ) throw new IllegalArgumentException( "invalid index [" + index + "]" );
			return x.data[( index - 1 ) * 2 + 1];
		}
		finally {
			unlock();
		}
	}

	private List<String> keysUnderLock() {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return new ArrayList<String>( x.map.keySet() );
			List<String> out = new ArrayList<String>( x.count );
			for ( int i = 0; i < x.count; i++ ) out.add( (String) x.data[i * 2] );
			return out;
		}
		finally {
			unlock();
		}
	}

	// ---- writes ----

	void put( String key, Object value ) {
		if ( h.map != null ) {
			h.map.put( key, value );
			return;
		}
		long targetHash = hash64( key );
		if ( !published ) {
			Holder x = h;
			long[] hs = x.hashes;
			Object[] d = x.data;
			for ( int i = 0; i < x.count; i++ ) {
				if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) {
					d[i * 2 + 1] = value;
					return;
				}
			}
			if ( x.count >= hs.length ) {
				grow( x.count );
				x = h;
				hs = x.hashes;
				d = x.data;
			}
			hs[x.count] = targetHash;
			d[x.count * 2] = key;
			d[x.count * 2 + 1] = value;
			x.count++;
			return;
		}
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) {
				x.map.put( key, value );
				return;
			}
			int n = x.count;
			long[] hs = x.hashes;
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) {
				if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) {
					int e = x.epoch;
					EPOCH.setOpaque( x, e + 1 );
					// the odd epoch must be visible before any slot store, as StampedLock.tryAcquireWrite (ArrayImpl.java:586)
					VarHandle.storeStoreFence();
					ELEMENT.setRelease( d, i * 2 + 1, value );
					EPOCH.setRelease( x, e + 2 );
					return;
				}
			}
			// an append needs no odd epoch: hs[n] and both data slots are released before count, so a reader
			// that sees count++ also sees the hash and pair, and the epoch never changes
			if ( n + 1 <= hs.length ) {
				hs[n] = targetHash;
				ELEMENT.setRelease( d, n * 2, key );
				ELEMENT.setRelease( d, n * 2 + 1, value );
				COUNT.setRelease( x, n + 1 );
				return;
			}
			// growth publishes a NEW holder carrying the new pair: one volatile write, no odd-epoch window,
			// and the old arrays stay frozen for anyone already scanning them
			int newCap = Math.max( n * 2, hs.length );
			Object[] nd = new Object[newCap * 2];
			long[] nh = new long[newCap];
			System.arraycopy( d, 0, nd, 0, n * 2 );
			System.arraycopy( hs, 0, nh, 0, n );
			nh[n] = targetHash;
			nd[n * 2] = key;
			nd[n * 2 + 1] = value;
			h = new Holder( nd, nh, n + 1, 0, null );
		}
		finally {
			unlock();
		}
	}

	/** {@code structDelete} — compacts the live pairs and hashes, and nulls the vacated slots. */
	boolean remove( String key ) {
		if ( h.map != null ) {
			return h.map.remove( key ) != null;
		}
		long targetHash = hash64( key );
		if ( !published ) {
			Holder x = h;
			long[] hs = x.hashes;
			Object[] d = x.data;
			for ( int i = 0; i < x.count; i++ ) {
				if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) {
					int last = x.count - 1;
					for ( int j = i; j < last; j++ ) {
						hs[j] = hs[j + 1];
						d[j * 2] = d[j * 2 + 2];
						d[j * 2 + 1] = d[j * 2 + 3];
					}
					hs[last] = 0L;
					d[last * 2] = null;
					d[last * 2 + 1] = null;
					x.count = last;
					return true;
				}
			}
			return false;
		}
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return x.map.remove( key ) != null;
			long[] hs = x.hashes;
			Object[] d = x.data;
			int n = x.count;
			for ( int i = 0; i < n; i++ ) {
				if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) {
					int e = x.epoch;
					// the odd epoch must be visible before the shift, as ArrayImpl.java:585-586
					EPOCH.setOpaque( x, e + 1 );
					VarHandle.storeStoreFence();
					for ( int j = i; j < n - 1; j++ ) {
						hs[j] = hs[j + 1];
						ELEMENT.setRelease( d, j * 2, d[j * 2 + 2] );
						ELEMENT.setRelease( d, j * 2 + 1, d[j * 2 + 3] );
					}
					hs[n - 1] = 0L;
					ELEMENT.setRelease( d, ( n - 1 ) * 2, null );
					ELEMENT.setRelease( d, ( n - 1 ) * 2 + 1, null );
					COUNT.setRelease( x, n - 1 );
					EPOCH.setRelease( x, e + 2 );
					return true;
				}
			}
			// a miss changes nothing, so concurrent readers stay valid
			return false;
		}
		finally {
			unlock();
		}
	}

	// ---- conversion boundary ----

	/**
	 * The op that genuinely needs a {@code java.util.Map}: copy the live pairs and publish a NEW holder.
	 * The old arrays are never cleared, so a reader that already loaded them finishes against a frozen snapshot.
	 */
	void convert( boolean ordered ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return;
			// ordered=true is ArgumentImpl (TYPE_LINKED), which must keep declaration order and takes a
			// synchronized LinkedHashMap; ordered=false is the unordered shape, which converts to a concurrent
			// map (MapFactory.getConcurrentMap / ConcurrentHashMapNullSupportJDK) for lock-free reads and native
			// null support, not a synchronizedMap wrap
			Map<String, Object> map = ordered ? new LinkedHashMap<String, Object>() : new java.util.concurrent.ConcurrentHashMap<String, Object>();
			for ( int i = 0; i < x.count; i++ ) map.put( (String) x.data[i * 2], x.data[i * 2 + 1] );
			h = new Holder( new Object[0], new long[0], 0, 0, ordered ? Collections.synchronizedMap( map ) : map );
		}
		finally {
			unlock();
		}
	}

	/** Pool release. Only unbound scopes reach the pool, so {@code published} is cleared here too. */
	void reset( int capacity ) {
		Holder x = h;
		for ( int i = 0; i < x.count; i++ ) {
			x.hashes[i] = 0L;
			x.data[i * 2] = null;
			x.data[i * 2 + 1] = null;
		}
		x.count = 0;
		x.epoch = 0;
		published = false;
		owner = null;
		holds = 0;
		viaLock = false;
		lock = null;
		if ( x.hashes.length < capacity ) {
			h = new Holder( new Object[capacity * 2], new long[capacity], 0, 0, null );
		}
	}

	private void grow( int n ) {
		int newCap = Math.max( n * 2, GROW_FLOOR );
		Object[] nd = new Object[newCap * 2];
		long[] nh = new long[newCap];
		System.arraycopy( h.data, 0, nd, 0, n * 2 );
		System.arraycopy( h.hashes, 0, nh, 0, n );
		h = new Holder( nd, nh, n, 0, null );
	}

	// ---- lazy writer lock, lifted from ArrayImpl.java:120-124 / :550-605 ----

	private void lock() {
		if ( !published ) return;
		Thread t = Thread.currentThread();
		if ( owner == t ) {
			holds++;
			return;
		}
		if ( lock == null && OWNER.compareAndSet( this, null, t ) ) {
			holds = 1;
			return;
		}
		slowLock( t );
	}

	private void slowLock( Thread t ) {
		ReentrantLock l = lock;
		if ( l == null ) {
			for ( int i = 0; i < 64; i++ ) {
				Thread.onSpinWait();
				if ( owner == null && OWNER.compareAndSet( this, null, t ) ) {
					holds = 1;
					return;
				}
			}
			l = new ReentrantLock();
			if ( !LOCK.compareAndSet( this, null, l ) ) l = lock;
		}
		l.lock();
		int spins = 0;
		while ( !OWNER.compareAndSet( this, null, t ) ) {
			if ( ++spins < 1024 ) Thread.onSpinWait();
			else Thread.yield();
		}
		holds = 1;
		viaLock = true;
	}

	private void unlock() {
		if ( !published ) return;
		if ( --holds > 0 ) return;
		boolean rl = viaLock;
		viaLock = false;
		OWNER.setRelease( this, null );
		if ( rl ) lock.unlock();
	}

	private static final VarHandle OWNER, LOCK;
	static {
		try {
			MethodHandles.Lookup l = MethodHandles.lookup();
			OWNER = l.findVarHandle( KeyValueArrHashed.class, "owner", Thread.class );
			LOCK = l.findVarHandle( KeyValueArrHashed.class, "lock", ReentrantLock.class );
		}
		catch ( Exception e ) {
			throw new ExceptionInInitializerError( e );
		}
	}
}
