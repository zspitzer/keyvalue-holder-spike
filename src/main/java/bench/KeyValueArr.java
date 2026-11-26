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
 * Model of {@code KeyValueHolder}: a scope's [key, value] array published the way LDEV-6811 publishes an
 * {@code ArrayImpl} deque, so {@code setBind( true )} is a flag flip instead of a map conversion plus a
 * {@code Collections.synchronizedMap} wrap.
 *
 * Differences from {@code DequeArr}: slots hold pairs, {@code head} is always 0 so bounds are not packed, and
 * {@code remove} compacts the live pairs instead of tombstoning, because {@code ArgumentImpl.getE( int )}
 * (ArgumentImpl.java:420-426) indexes positions directly. Keys are Strings here; Lucee uses {@code KeyImpl}.
 *
 * Two modes, mirroring {@code ArrayImpl.sync} (ArrayImpl.java:124):
 * <ul>
 *   <li>{@code !published} — plain array reads and writes, no fence, no lock. Today's fast path.</li>
 *   <li>{@code published} — lock-free validated reads, lazy-locked seqlock writes and deletes.</li>
 * </ul>
 */
public final class KeyValueArr {

	static final Object NOT_FOUND = new Object();

	/** jcstress negative control: reads skip the epoch re-validation. Don't port. */
	static final boolean NO_VALIDATE = Boolean.getBoolean( "kv.novalidate" );

	private static final class Holder {
		final Object[] data;              // pairs at [0, count*2), contiguous
		final Map<String, Object> map;    // null until converted
		volatile int count;
		volatile int epoch;               // odd = a write is in flight

		Holder( Object[] data, int count, int epoch, Map<String, Object> map ) {
			this.data = data;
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

	KeyValueArr() {
		this( 16 );
	}

	KeyValueArr( int capacity ) {
		h = new Holder( new Object[capacity * 2], 0, 0, null );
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

	// ---- reads ----

	Object get( String key ) {
		if ( h.map != null ) {
			Holder c = h;
			return mapRead( c.map, key );
		}
		if ( !published ) {
			Holder x = h;
			int n = x.count;
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) {
				if ( key.equals( d[i * 2] ) ) return d[i * 2 + 1];
			}
			return NOT_FOUND;
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			Holder x = h;
			if ( x.map != null ) return mapRead( x.map, key );
			int e = x.epoch;
			if ( (e & 1) != 0 ) continue;
			int n = x.count;
			Object[] d = x.data;
			Object found = NOT_FOUND;
			for ( int i = 0; i < n; i++ ) {
				if ( key.equals( ELEMENT.getAcquire( d, i * 2 ) ) ) {
					found = ELEMENT.getAcquire( d, i * 2 + 1 );
					break;
				}
			}
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return found;
		}
		return readUnderLock( key );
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
			return x.data[(index - 1) * 2 + 1];
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			Holder x = h;
			if ( x.map != null ) return positionIn( x.map, index );
			int e = x.epoch;
			if ( (e & 1) != 0 ) continue;
			int n = x.count;
			if ( index > n ) {
				if ( h == x && x.epoch == e ) throw new IllegalArgumentException( "invalid index [" + index + "]" );
				continue;
			}
			Object[] d = x.data;
			Object v = ELEMENT.getAcquire( d, (index - 1) * 2 + 1 );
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
			if ( (e & 1) != 0 ) continue;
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

	private Object readUnderLock( String key ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return mapRead( x.map, key );
			for ( int i = 0; i < x.count; i++ ) {
				if ( key.equals( x.data[i * 2] ) ) return x.data[i * 2 + 1];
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
			return x.data[(index - 1) * 2 + 1];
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
		if ( !published ) {
			Holder x = h;
			for ( int i = 0; i < x.count; i++ ) {
				if ( key.equals( x.data[i * 2] ) ) {
					x.data[i * 2 + 1] = value;
					return;
				}
			}
			if ( x.count * 2 >= x.data.length ) grow( x.count );
			x.data[x.count * 2] = key;
			x.data[x.count * 2 + 1] = value;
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
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) {
				if ( key.equals( d[ i * 2 ] ) ) {
					int e = x.epoch;
					EPOCH.setOpaque( x, e + 1 );
					// the odd epoch must be visible before any slot store, as StampedLock.tryAcquireWrite (ArrayImpl.java:586)
					VarHandle.storeStoreFence();
					ELEMENT.setRelease( d, i * 2 + 1, value );
					EPOCH.setRelease( x, e + 2 );
					return;
				}
			}
			// an append needs no odd epoch: both slots are released before count, so a reader that sees
			// count++ also sees the pair, and the epoch never changes
			if ( ( n + 1 ) * 2 <= d.length ) {
				ELEMENT.setRelease( d, n * 2, key );
				ELEMENT.setRelease( d, n * 2 + 1, value );
				COUNT.setRelease( x, n + 1 );
				return;
			}
			// growth publishes a NEW holder carrying the new pair, as ArrayImpl does: one volatile write,
			// no odd-epoch window, and the old array stays frozen for anyone already scanning it
			Object[] nd = new Object[Math.max( n * 4, d.length )];
			System.arraycopy( d, 0, nd, 0, n * 2 );
			nd[ n * 2 ] = key;
			nd[ n * 2 + 1 ] = value;
			h = new Holder( nd, n + 1, 0, null );
		}
		finally {
			unlock();
		}
	}

	/** {@code structDelete} — compacts the live pairs and nulls the vacated slots. */
	boolean remove( String key ) {
		if ( h.map != null ) {
			return h.map.remove( key ) != null;
		}
		if ( !published ) {
			Holder x = h;
			for ( int i = 0; i < x.count; i++ ) {
				if ( key.equals( x.data[i * 2] ) ) {
					int last = x.count - 1;
					for ( int j = i; j < last; j++ ) {
						x.data[j * 2] = x.data[j * 2 + 2];
						x.data[j * 2 + 1] = x.data[j * 2 + 3];
					}
					x.data[last * 2] = null;
					x.data[last * 2 + 1] = null;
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
			Object[] d = x.data;
			int n = x.count;
			for ( int i = 0; i < n; i++ ) {
				if ( key.equals( d[ i * 2 ] ) ) {
					int e = x.epoch;
					// the odd epoch must be visible before the shift, as ArrayImpl.java:585-586
					EPOCH.setOpaque( x, e + 1 );
					VarHandle.storeStoreFence();
					for ( int j = i; j < n - 1; j++ ) {
						ELEMENT.setRelease( d, j * 2, d[ j * 2 + 2 ] );
						ELEMENT.setRelease( d, j * 2 + 1, d[ j * 2 + 3 ] );
					}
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
	 * The old array is never cleared, so a reader that already loaded it finishes against a frozen array.
	 */
	void convert( boolean ordered ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return;
			// Lucee port: ordered=false is LocalImpl (TYPE_REGULAR), which takes MapFactory.getConcurrentMap()
			// (ConcurrentHashMapNullSupportJDK) for lock-free reads and native null support, not a synchronizedMap
			// wrap; ordered=true is ArgumentImpl (TYPE_LINKED_NOT_SYNC), which must keep declaration order
			Map<String, Object> map = ordered ? new LinkedHashMap<String, Object>() : new java.util.HashMap<String, Object>();
			for ( int i = 0; i < x.count; i++ ) map.put( (String) x.data[i * 2], x.data[i * 2 + 1] );
			h = new Holder( new Object[0], 0, 0, Collections.synchronizedMap( map ) );
		}
		finally {
			unlock();
		}
	}

	/** Pool release. Only unbound scopes reach the pool, so {@code published} is cleared here too. */
	void reset( int capacity ) {
		Holder x = h;
		for ( int i = 0; i < x.count; i++ ) {
			x.data[i * 2] = null;
			x.data[i * 2 + 1] = null;
		}
		x.count = 0;
		published = false;
		if ( x.data.length < capacity * 2 ) h = new Holder( new Object[capacity * 2], 0, 0, null );
	}

	private void grow( int n ) {
		Object[] nd = new Object[Math.max( n * 4, h.data.length )];
		System.arraycopy( h.data, 0, nd, 0, n * 2 );
		h = new Holder( nd, n, 0, null );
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
		// once inflated, contended writers park here; only fast-path writers already in flight can still
		// hold the thin lock, so the spin below is bounded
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
			OWNER = l.findVarHandle( KeyValueArr.class, "owner", Thread.class );
			LOCK = l.findVarHandle( KeyValueArr.class, "lock", ReentrantLock.class );
		}
		catch ( Exception e ) {
			throw new ExceptionInInitializerError( e );
		}
	}
}
