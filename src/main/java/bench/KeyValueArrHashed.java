package bench;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Model of {@code KeyValueHolder} (lucee.runtime.type.KeyValueHolder), with parallel {@code long[]} hashes
 * and a C2 SuperWord-friendly branch-free {@link #matchMask(long[], int, long)} scan (auto-vectorizing to
 * AVX-512 {@code vpcmpeqq} on Zen 5 / 9950X3D, {@code vpcmpeqq}/{@code cmeq} on ARM).
 *
 * Two modes, mirroring {@code ArrayImpl.sync} (ArrayImpl.java:124):
 * <ul>
 *   <li>{@code !synced} — plain array reads and writes, no fence, no lock. Today's fast path.</li>
 *   <li>{@code synced} — lock-free validated reads, lazy-locked seqlock writes and deletes.</li>
 * </ul>
 * Deletes compact the live pairs instead of tombstoning, because {@code ArgumentImpl.getE(int)} indexes
 * positions directly and a gap would silently return the wrong argument.
 *
 * <p>Two markers keep the two files comparable. {@code SPIKE ONLY} marks code that exists to measure or verify
 * something and must never be ported. {@code LUCEE IMPL DIFFERENT} marks code that <em>is</em> ported, but whose
 * shipped shape is not this one - say why in the marker, because the reader of either file cannot tell the
 * difference from the code alone. An unmarked method is the shipped shape.
 *
 * Deliberate deviations from the shipped holder, so the spike stays plain Java:
 * <ul>
 *   <li>{@link Key} stands in for {@code Collection.Key}; the scan compares a cached {@code long}.</li>
 *   <li>The converted holder answers through its own map here. The shipped holder hands back to
 *       {@code StructImpl} (a converted read returns null / true) and the struct delegates.</li>
 *   <li>{@link #NO_VALIDATE} is the jcstress negative control; the shipped holder has no such knob.</li>
 *   <li>{@code -Dkv.growfloor} overrides the lazy growth floor so the sizing cells can probe it. The
 *       shipped floor is 8 for a lazily started holder, and the holder's own capacity for a presized one.</li>
 * </ul>
 */
public final class KeyValueArrHashed {

	static final Object NOT_FOUND = new Object();

	/**
	 * c5: the shared empty key array. An empty scan touches no slot, so {@code count} is the whole snapshot - an
	 * empty {@code keys()} returns this without allocating, without a fence, and without revalidating the epoch.
	 */
	static final Key[] EMPTY_KEYS = new Key[ 0 ];

	// Package-private, matching `KeyValueHolder.Holder` on the branch: `beginBulk` hands this type to the caller, so
	// a private nested class would not compile the cursor arm.
	static final class Holder {
		// mutable while unbound: a request-local holder grows into the same snapshot, a synced one is replaced
		Object[] data;              // pairs at [0, count*2), contiguous
		long[] hashes;              // parallel 64-bit hashes at [0, count), contiguous
		final Map<Key, Object> map; // null until converted
		// SPIKE ONLY - arm 3's open-addressed index over the pairs in `data`/`hashes`. Cleared by every write that
		// does not mirror itself into it, so a read can never see a stale entry: the index is valid only while the
		// snapshot it was built over is unchanged. Not ported.
		Sidecar sidecar;
		volatile int count;
		volatile int epoch;         // even = stable, odd = a write is in flight

		Holder( Object[] data, long[] hashes, int count, int epoch, Map<Key, Object> map ) {
			this.data = data;
			this.hashes = hashes;
			this.count = count;
			this.epoch = epoch;
			this.map = map;
		}
	}

	// LUCEE IMPL DIFFERENT - the shipped holder has no null marker: a converted holder hands back to StructImpl,
	// which owns null handling (LDEV-6252), and the map is the storage. This exists so one map.get answers
	// absent-vs-present, and is deliberately not ported.

	/**
	 * The marker a converted holder stores for a present {@code null}, so one {@code map.get} answers
	 * absent-vs-present instead of probing twice. Nothing may put this into the pair arrays, and nothing
	 * may hand it back to a caller: every map read unwraps it.
	 */
	static final Object SHARED_NULL = new Object() {
		@Override
		public boolean equals( Object obj ) { throw new AssertionError( "SHARED_NULL reached a caller" ); }
		@Override
		public int hashCode() { throw new AssertionError( "SHARED_NULL reached a caller" ); }
	};

	// SPIKE ONLY

	/** jcstress negative control: reads skip the epoch re-validation. Don't port. */
	static final boolean NO_VALIDATE = Boolean.getBoolean( "kv.novalidate" );

	// SPIKE ONLY - the shipped holder has no override, the floor is a constant

	/** Lazy growth floor, matching {@code KeyValueHolder.floor}: 8 slots on the first put of an empty holder. */
	static final int LAZY_FLOOR = Integer.getInteger( "kv.growfloor", 8 );

	/**
	 * Shifts of at least this many slots use {@code System.arraycopy}; shorter shifts take the scalar loop.
	 * Measured, not guessed, on x86 with the delete cells' average {@code tail} of about {@code n/2}. The copy is
	 * strictly worse below the crossover and strictly better above it, and the crossover itself moves down with
	 * the JDK: JDK 25 breaks even at tail 17 (bare 1.01x, bound 1.04x) and JDK 27 at about tail 12 (bare 0.83x,
	 * bound 0.97x), because the intrinsic is cheaper on 27. 12 takes the whole 27 gain (0.46x-0.83x bare from
	 * tail 12 up, cutting an n=50 delete by about 45%) and costs JDK 25 only in the narrow 12-17 band, where the
	 * two arms already meet. Scopes below about 13 entries - the overwhelming majority of real {@code arguments}
	 * and small structs - have an average tail under 6 and never reach the copy on either JDK. Gate on
	 * {@code tail}, never on {@code n}: deleting a late slot of a large holder is a short shift and must take
	 * the loop.
	 */
	static final int ARRAYCOPY_TAIL = 12;

	// SPIKE ONLY

	// Item 4 A/B knobs. `-Dkv.noCas=true` restores the opaque-store + fence overwrite; `-Dkv.plainHolds=true` drops the
	// StoreLoad barrier on holds and viaLock, which only the thread that won OWNER.compareAndSet ever touches.
	static final boolean NO_CAS = Boolean.getBoolean( "kv.noCas" );
	static final boolean PLAIN_HOLDS = Boolean.getBoolean( "kv.plainHolds" );

	private static final VarHandle COUNT, EPOCH, ELEMENT;
	private static final VarHandle OWNER, LOCK, HOLDS, VIA_LOCK;
	static {
		try {
			MethodHandles.Lookup l = MethodHandles.lookup();
			COUNT = l.findVarHandle( Holder.class, "count", int.class );
			EPOCH = l.findVarHandle( Holder.class, "epoch", int.class );
			ELEMENT = MethodHandles.arrayElementVarHandle( Object[].class );
			OWNER = l.findVarHandle( KeyValueArrHashed.class, "owner", Thread.class );
			LOCK = l.findVarHandle( KeyValueArrHashed.class, "lock", ReentrantLock.class );
			HOLDS = l.findVarHandle( KeyValueArrHashed.class, "holds", int.class );
			VIA_LOCK = l.findVarHandle( KeyValueArrHashed.class, "viaLock", boolean.class );
		}
		catch ( Exception e ) {
			throw new ExceptionInInitializerError( e );
		}
	}

	private volatile Holder h;
	private volatile boolean synced;
	// lazy writer lock, lifted from ArrayImpl.java:120-124. The thin CAS claims owner before the lock is
	// touched, viaLock records the inflation, and OWNER.setRelease runs before lock.unlock() so the
	// handoff to the next writer is visible.
	private volatile Thread owner;
	private int holds;
	private boolean viaLock;
	private volatile ReentrantLock lock;
	// Growth floor: a presized holder doubles from its own capacity, a lazy one gets 8 slots on its first put.
	private final int floor;

	// LUCEE IMPL DIFFERENT - identical to the shipped bind() except this line, which clears the putBlind flag the
	// holder does not have yet. The shipped flag is flipped by KVBackend.sync(); StructImpl is the only caller.

	/** {@code setBind( true )}. The volatile write is the release that publishes plain stores made before it. */
	void bind() {
		VarHandle.releaseFence();
		synced = true;
		// publication means the holder escapes: a blind append is single-owner only
		putBlind = false;
	}

	boolean isSynced() {
		return synced;
	}

	public boolean isConverted() {
		return h.map != null;
	}

	public int size() {
		Holder x = h;
		if ( x.map != null ) return x.map.size();
		return x.count;
	}

	/** Slots currently available; sizes the map a conversion builds. */
	int capacity() {
		return h.hashes.length;
	}

	/** SPIKE ONLY - the current holder, so a gate can re-point a retained index after a grow. */
	Holder holder() {
		return h;
	}

	/**
	 * The unbound read, at every {@code n}: a direct scalar scan. Read round 25 - the mask loses on hits at every size
	 * the sweep runs (5.21 vs 2.84 ns at n=5, 9.85 vs 5.95 at n=50) and ties on misses, because a hit breaks around
	 * slot n/2 while {@code matchMask} always sweeps all {@code n}. The mask stays on the synced path, where a torn
	 * read retries and branch-free execution is worth its cost.
	 */
	private static Object scanSmall( long[] hashes, Object[] data, int n, long targetHash, Key key ) {
		for ( int i = 0; i < n; i++ ) {
			if ( hashes[i] == targetHash && key.equals( data[i * 2] ) ) return data[i * 2 + 1];
		}
		return NOT_FOUND;
	}

	// ---- reads ----

	// LUCEE IMPL DIFFERENT - the converted read is getOrDefault( key, ABSENT ) against a private sentinel, not
	// containsKey + get, and the holder reads through asMap() rather than a mapRead helper.

	/** SPIKE ONLY - the bound snapshot's arrays, so the phase-12 sidecar arm can index a published holder. Not ported. */
	Holder snapshot() {
		return h;
	}

	/**
	 * SPIKE ONLY - build arm 3's index over the current snapshot and publish it on the holder. Not ported.
	 *
	 * <p>The publish does not bump the epoch, so a reader that loads the index after a write can pair it with a fresh
	 * epoch and answer from a snapshot the write already invalidated. The gates attach with no writer running, so they
	 * do not catch it; it is why this shape is a spike and not a port.
	 */
	void attachSidecar( int capacity ) {
		Holder x = h;
		x.sidecar = Sidecar.build( x.data, x.hashes, x.count, capacity );
	}

	/**
	 * SPIKE ONLY - arm 3's read: {@code get()} with the index consulted ahead of the scan. The synced path is the same
	 * seqlock loop {@code getBound} runs, because a reader that loaded an index before a compaction would otherwise
	 * answer another key's value - the failure {@code Verify.sidecarUnderContention} exists to catch.
	 */
	Object getArm( Key key ) {
		Holder x = h;
		if ( x.map != null ) return mapRead( x.map, key );
		long targetHash = key.h64();
		Sidecar s = x.sidecar;
		if ( s != null && !synced ) return s.get( key, targetHash );
		if ( !synced ) return scanSmall( x.hashes, x.data, x.count, targetHash, key );
		return getArmBound( x, key, targetHash );
	}

	/** The synced arm read: one validated probe, retry on a torn epoch, lock as the last resort. */
	private Object getArmBound( Holder x, Key key, long targetHash ) {
		for ( int spin = 0; spin < 64; spin++ ) {
			x = h;
			if ( x.map != null ) return mapRead( x.map, key );
			int e = (int) EPOCH.getAcquire( x );
			if ( ( e & 1 ) != 0 ) {
				Thread.onSpinWait();
				continue;
			}
			// `count` is read before the probe, so a write that shifted the pairs is caught by the epoch check below
			// rather than by a bounds test inside the probe.
			if ( x.count == 0 ) return NOT_FOUND;
			Sidecar s = x.sidecar;
			Object found = s != null ? s.get( key, targetHash )
				: scanBound( x.hashes, x.data, x.count, targetHash, key );
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return found;
		}
		return readUnderLock( key, targetHash );
	}
	/** SPIKE ONLY - drop the index. A write that does not mirror itself into it would leave it describing pairs it no longer matches. */
	private static void dropIndex( Holder x ) {
		x.sidecar = null;
	}

	/** The validated scan, a copy of {@code getBound}'s loop body: `getBound` stays untouched so its baseline is still the one every earlier round quoted. */
	private static Object scanBound( long[] hs, Object[] d, int n, long targetHash, Key key ) {
		Object found = NOT_FOUND;
		for ( int i = 0; i < n; i++ ) {
			if ( hs[i] == targetHash && key.equals( ELEMENT.getAcquire( d, i * 2 ) ) ) {
				found = ELEMENT.getAcquire( d, i * 2 + 1 );
				break;
			}
		}
		return found;
	}

	/** @return the holder's index, or {@code null}. Gate-visible: a write must have cleared it. */
	Sidecar sidecar() {
		return h.sidecar;
	}

	/** @return true when the index is published. Gate-visible: a write must have dropped it. */
	boolean hasIndex() {
		return h.sidecar != null;
	}

	/** @return the value for the key, or {@code NOT_FOUND}; a converted holder answers through its map */
	public Object get( Key key ) {
		Holder x = h;
		if ( x.map != null ) return mapRead( x.map, key );
		long targetHash = key.h64();
		if ( !synced ) {
			return scanSmall( x.hashes, x.data, x.count, targetHash, key );
		}
		return getBound( x, key, targetHash );
	}

	/**
	 * SPIKE ONLY - the scan a deserialized {@code KeyImpl} drives. Its {@code h64} is {@code transient}, so it comes
	 * back as 0, and {@code KeyImpl.equals} short-circuits on {@code h64 == h64} - which makes {@code 0 == 0} true
	 * against any pair still holding such a key. {@link #get( Key )} cannot model this because {@link Key} never
	 * produces a 0 hash ({@code createHash64} returns 1L instead), so the target hash is passed explicitly here.
	 */
	Object getZeroHash( Key key ) {
		Holder x = h;
		return scanSmall( x.hashes, x.data, x.count, 0L, key );
	}
	/** The synced seqlock read: validated scan, retry on a torn epoch, lock as the last resort. */
	private Object getBound( Holder x, Key key, long targetHash ) {
		for ( int spin = 0; spin < 64; spin++ ) {
			x = h;
			if ( x.map != null ) return mapRead( x.map, key );
			int e = (int) EPOCH.getAcquire( x );
			if ( ( e & 1 ) != 0 ) {
				Thread.onSpinWait();
				continue;
			}
			int n = x.count;
			// c5: an empty scope read touched no slot, so there is nothing to validate - skip the scan and the fence
			if ( n == 0 ) return NOT_FOUND;
			long[] hs = x.hashes;
			Object[] d = x.data;
			Object found = NOT_FOUND;
			// one early-exit scan at every size. A hit stops near slot n/2, where the mask always swept all
			// n; past 64 slots a miss paid for the mask and the tail walk, so the mask never beat the scan.
			for ( int i = 0; i < n; i++ ) {
				if ( hs[i] == targetHash && key.equals( ELEMENT.getAcquire( d, i * 2 ) ) ) {
					found = ELEMENT.getAcquire( d, i * 2 + 1 );
					break;
				}
			}
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return found;
		}
		return readUnderLock( key, targetHash );
	}

	/** {@code ArgumentImpl.getE(int)} - 0-based positional into the declaration order. */
	public Object getAt( int index ) {
		Holder x = h;
		if ( x.map != null ) return positionIn( x.map, index );
		if ( index < 0 ) return NOT_FOUND;
		if ( !synced ) {
			if ( index >= x.count ) return NOT_FOUND;
			return x.data[index * 2 + 1];
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			x = h;
			if ( x.map != null ) return positionIn( x.map, index );
			int e = (int) EPOCH.getAcquire( x );
			if ( ( e & 1 ) != 0 ) {
				Thread.onSpinWait();
				continue;
			}
			int n = x.count;
			// LUCEE IMPL DIFFERENT - no empty guard in the shipped getAt; index >= n covers n == 0.
			// See getAtPair for the reasoning.
			if ( n == 0 ) return NOT_FOUND;
			// an out-of-range answer is validated too, so a mid-shift size transient never reads a hole
			if ( index >= n ) {
				if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return NOT_FOUND;
				continue;
			}
			Object v = ELEMENT.getAcquire( x.data, index * 2 + 1 );
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return v;
		}
		return positionUnderLock( index );
	}

	/** Validated positional key, for a live iterator step. */
	Object getAtKey( int index ) {
		Holder x = h;
		if ( x.map != null ) return positionKeyIn( x.map, index );
		if ( index < 0 ) return NOT_FOUND;
		if ( !synced ) {
			if ( index >= x.count ) return NOT_FOUND;
			return x.data[index * 2];
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			x = h;
			if ( x.map != null ) return positionKeyIn( x.map, index );
			int e = (int) EPOCH.getAcquire( x );
			if ( ( e & 1 ) != 0 ) {
				Thread.onSpinWait();
				continue;
			}
			int n = x.count;
			// LUCEE IMPL DIFFERENT - no empty guard in the shipped getAtKey; index >= n covers n == 0.
			if ( n == 0 ) return NOT_FOUND;
			if ( index >= n ) {
				if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return NOT_FOUND;
				continue;
			}
			Object v = ELEMENT.getAcquire( x.data, index * 2 );
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return v;
		}
		return keyUnderLock( index );
	}

	/**
	 * One validated read for both slots of {@code index}: fills {@code out} with key and value and returns
	 * false when the index is past {@code count}. A shifted key never pairs an unshifted value.
	 */
	boolean getAtPair( int index, Object[] out ) {
		Holder x = h;
		if ( x.map != null ) return pairIn( x.map, index, out );
		if ( index < 0 ) return false;
		if ( !synced ) {
			if ( index >= x.count ) return false;
			out[ 0 ] = x.data[ index * 2 ];
			out[ 1 ] = x.data[ index * 2 + 1 ];
			return true;
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			x = h;
			if ( x.map != null ) return pairIn( x.map, index, out );
			int e = (int) EPOCH.getAcquire( x );
			if ( ( e & 1 ) != 0 ) {
				Thread.onSpinWait();
				continue;
			}
			int n = x.count;
			// LUCEE IMPL DIFFERENT - the shipped getAtPair has no empty guard here: it falls through to
			// index >= n, which is true for n == 0 at any index, so it answers false through the validated path.
			// Same result; this short-circuit only saves the scan and the fence, matching getBound's c5 case.
			// Port it if the empty-scope walk ever shows up in a capture.

			if ( n == 0 ) return false;
			if ( index >= n ) {
				if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return false;
				continue;
			}
			Object[] d = x.data;
			Object key = ELEMENT.getAcquire( d, index * 2 );
			Object value = ELEMENT.getAcquire( d, index * 2 + 1 );
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) {
				out[ 0 ] = key;
				out[ 1 ] = value;
				return true;
			}
		}
		return pairUnderLock( index, out );
	}

	/**
	 * c7: fill the caller's array instead of allocating one, like {@code UnifiedMap.KeySet.toArray( T[] )}. Reuse
	 * {@code dst} whenever it is big enough and terminate it with a {@code null} when it is longer than the count, so
	 * {@code dst} is the whole result and nothing is allocated. The {@code keys()} overload below stays available for
	 * callers that want the allocation, which is what the benchmark compares against.
	 * An empty scope is the one place the two overloads differ: {@code count == 0} sets {@code dst[ 0 ] = null} when
	 * {@code dst.length > 0} and returns {@code dst} rather than the shared {@code EMPTY_KEYS}, because the caller
	 * handed over a buffer and keeping its identity is the contract.
	 * @return {@code dst} when it held at least {@code count} slots, otherwise a fresh array of exactly {@code count}
	 */
	Key[] keys( Key[] dst ) {
		Holder x = h;
		if ( x.map != null ) return keysFromMap( x.map, dst );
		if ( !synced ) {
			int n = x.count;
			Object[] d = x.data;
			Key[] out = dst.length < n ? new Key[ n ] : dst;
			for ( int i = 0; i < n; i++ ) out[ i ] = (Key) d[ i * 2 ];
			if ( out.length > n ) out[ n ] = null;
			return out;
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			x = h;
			if ( x.map != null ) return keysFromMap( x.map, dst );
			int e = (int) EPOCH.getAcquire( x );
			if ( ( e & 1 ) != 0 ) {
				Thread.onSpinWait();
				continue;
			}
			int n = x.count;
			Object[] d = x.data;
			Key[] out = dst.length < n ? new Key[ n ] : dst;
			for ( int i = 0; i < n; i++ ) out[ i ] = (Key) ELEMENT.getAcquire( d, i * 2 );
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) {
				if ( out.length > n ) out[ n ] = null;
				return out;
			}
		}
		return keysUnderLock( dst );
	}

	/** @return the keys in declaration order as a newly allocated array, answering from the backing map once the holder has converted */
	public Key[] keys() {
		Object[] keys = rawKeys();
		if ( keys != null ) return (Key[]) keys;
		return keysFromMap( h.map );
	}

	/** @return the keys in declaration order, or null when the holder has converted */
	private Object[] rawKeys() {
		Holder x = h;
		if ( x.map != null ) return null;
		if ( !synced ) {
			int n = x.count;
			if ( n == 0 ) return EMPTY_KEYS;
			Object[] out = new Key[ n ];
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) out[ i ] = d[ i * 2 ];
			return out;
		}
		for ( int spin = 0; spin < 64; spin++ ) {
			x = h;
			if ( x.map != null ) return null;
			int e = (int) EPOCH.getAcquire( x );
			if ( ( e & 1 ) != 0 ) {
				Thread.onSpinWait();
				continue;
			}
			int n = x.count;
			// an empty holder touched no slot, so there is nothing torn to validate
			if ( n == 0 ) return EMPTY_KEYS;
			Object[] d = x.data;
			Object[] out = new Key[ n ];
			for ( int i = 0; i < n; i++ ) out[ i ] = ELEMENT.getAcquire( d, i * 2 );
			VarHandle.acquireFence();
			if ( NO_VALIDATE || ( h == x && x.epoch == e ) ) return out;
		}
		return keysUnderLock();
	}


	// ---- writes ----

	/** @return true when the caller must delegate to the map instead, false when the holder handled it */
	public boolean put( Key key, Object value ) {
		if ( h.map != null ) {
			h.map.put( key, value == null ? SHARED_NULL : value );
			return true;
		}
		// An index answers from the snapshot it was built over. A write that adds an entry the index never saw would
		// make a present key read as absent forever, so every write drops it rather than trying to mirror itself.
		dropIndex( h );
		long targetHash = key.h64();
		if ( !synced ) return putHolder( key, value, targetHash );
		return putBound( key, value, targetHash );
	}

	/**
	 * The unbound append: no lock, no epoch, plain stores. Valid only while the holder is not bound,
	 * which is checked on entry but can change mid-flight, hence the re-validate below.
	 *
	 * @return true when the caller must delegate to the map instead
	 */
	private boolean putHolder( Key key, Object value, long targetHash ) {
		Holder x = h;
		int n = x.count;
		long[] hs = x.hashes;
		Object[] d = x.data;
		int hit = -1;
		for ( int i = 0; i < n; i++ ) {
			if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) {
				hit = i;
				break;
			}
		}
		if ( hit >= 0 ) {
			d[hit * 2 + 1] = value;
			return false;
		}
		if ( n >= hs.length ) {
			grow( n );
			x = h;
			hs = x.hashes;
			d = x.data;
		}
		hs[n] = targetHash;
		d[n * 2] = key;
		d[n * 2 + 1] = value;
		x.count = n + 1;
		// The unbound append is check-then-act on `synced` and `h` with no lock held, and convert()
		// publishes a fresh holder and abandons this one. If that landed mid-append the pair went into an
		// array nobody reads again - a silently dropped write. Re-validate: if h moved, redo on the map path.
		if ( h != x ) return putBound( key, value, targetHash );
		return false;
	}

	/**
	 * Blind append: the unbound append from {@link #putHolder} with the duplicate scan removed. Valid only
	 * when the target is empty or the caller can prove the keys are distinct, which is a call-site property
	 * - nothing here can check it. Every unexpected state takes the correct slow path instead of corrupting.
	 * 
	 * @return true when the caller must delegate to the map instead
	 */
	boolean putBlind( Key key, Object value ) {
		if ( h.map != null ) {
			h.map.put( key, value == null ? SHARED_NULL : value );
			return true;
		}
		// see `put` - the blind window has the same rule: a key it adds is invisible to an index
		dropIndex( h );
		if ( synced ) return putBound( key, value, key.h64() );
		long targetHash = key.h64();
		Holder x = h;
		int n = x.count;
		long[] hs = x.hashes;
		Object[] d = x.data;
		if ( n >= hs.length ) {
			grow( n );
			x = h;
			hs = x.hashes;
			d = x.data;
		}
		// the hash is still stored: the scan on the next lookup needs it, so only the compare loop goes
		hs[n] = targetHash;
		d[n * 2] = key;
		d[n * 2 + 1] = value;
		x.count = n + 1;
		// same check-then-act hole as the scan path: convert() publishing mid-append abandons this holder,
		// so the pair above landed somewhere nobody reads again. Fall back rather than lose the write.
		if ( h != x ) return putBound( key, value, targetHash );
		return false;
	}

	// SPIKE ONLY - phase 9's bulk arm: the fill a caller could do when it has proved the keys are distinct and has
	// sized the holder to fit them. Nothing in Lucee calls it yet, and the contract below is the contract phase 10
	// would have to honour - unbound, distinct keys, capacity >= count + n. No probe, no per-entry count publish.

	void putBlindBulk( Key[] keys, int n, Object value ) {
		Holder x = h;
		long[] hs = x.hashes;
		Object[] d = x.data;
		int c = x.count;
		for ( int i = 0; i < n; i++ ) {
			int at = c + i;
			Key key = keys[ i ];
			hs[ at ] = key.h64();
			d[ at * 2 ] = key;
			d[ at * 2 + 1 ] = value;
		}
		x.count = c + n;
		if ( h != x ) throw new IllegalStateException( "bulk fill landed on an abandoned holder" );
	}

	// SPIKE ONLY - {@code putBlind} with the safeguards off: no map probe, no synced probe, no post-write
	// revalidate, and no grow. Contract is the one the construction fill already proves: fresh, unbound,
	// unpublished, single writer, distinct keys, capacity >= count + 1.
	void putBlindStripped( Key key, Object value ) {
		Holder x = h;
		int n = x.count;
		x.hashes[ n ] = key.h64();
		x.data[ n * 2 ] = key;
		x.data[ n * 2 + 1 ] = value;
		x.count = n + 1;
	}

	// SPIKE ONLY - Approach B's fill window: hand the caller the arrays so the loop never touches volatile `h` or
	// `count`, and commit once at the end. `beginBulk` returns null on a synced or converted holder so the caller
	// falls back to the safe path instead of filling something it doesn't own.
	Holder beginBulk( int neededCapacity ) {
		if ( synced || h.map != null ) return null;
		if ( neededCapacity > h.hashes.length ) ensureCapacity( neededCapacity );
		return h;
	}

	void endBulk( Holder x, int newCount ) {
		x.count = newCount;
		if ( h != x ) throw new IllegalStateException( "bulk fill landed on an abandoned holder" );
	}




	private boolean putBound( Key key, Object value, long targetHash ) {
		lock();
		try {
			return putLocked( key, value, targetHash );
		}
		finally {
			unlock();
		}
	}

	private boolean putLocked( Key key, Object value, long targetHash ) {
		Holder x = h;
		if ( x.map != null ) {
			x.map.put( key, value == null ? SHARED_NULL : value );
			return true;
		}
		int n = x.count;
		long[] hs = x.hashes;
		Object[] d = x.data;
		int hit = -1;
		for ( int i = 0; i < n; i++ ) {
			if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) {
				hit = i;
				break;
			}
		}
		if ( hit >= 0 ) {
			int e = x.epoch;
			if ( NO_CAS ) {
				// the shipped shape: an odd epoch visible before any slot store, as StampedLock.tryAcquireWrite
				EPOCH.setOpaque( x, e + 1 );
				VarHandle.storeStoreFence();
				ELEMENT.setRelease( d, hit * 2 + 1, value );
				EPOCH.setRelease( x, e + 2 );
				return false;
			}
			// Every writer path goes through lock(), so the owner thin-CAS excludes anyone who could move the epoch;
			// a failure means that contract broke, which is an assertion, not a retry that would mask it.
			if ( !EPOCH.compareAndSet( x, e, e + 1 ) ) {
				throw new AssertionError( "epoch moved from " + e + " under the writer lock" );
			}
			ELEMENT.setOpaque( d, hit * 2 + 1, value );
			EPOCH.setRelease( x, e + 2 );
			return false;
		}
		// an append needs no odd epoch: the hash and both slots are released before count, so a reader
		// that sees count advance also sees the pair, and the epoch never changes
		if ( n < hs.length ) {
			hs[n] = targetHash;
			ELEMENT.setRelease( d, n * 2, key );
			ELEMENT.setRelease( d, n * 2 + 1, value );
			COUNT.setRelease( x, n + 1 );
			return false;
		}
		// growth publishes a NEW holder carrying the new pair: one volatile write, no odd-epoch
		// window, and the old arrays stay frozen for anyone already scanning them
		growBound( x, n, key, targetHash, value );
		return false;
	}

	/** Growth of a bound holder: the new pair carries the appended entry, released before {@code count}. */
	private void growBound( Holder x, int n, Key key, long targetHash, Object value ) {
		resize( Math.max( n * 2, floor ), n, 0, null );
		Holder y = h;
		long[] hs = y.hashes;
		Object[] d = y.data;
		hs[n] = targetHash;
		ELEMENT.setRelease( d, n * 2, key );
		ELEMENT.setRelease( d, n * 2 + 1, value );
		COUNT.setRelease( y, n + 1 );
	}

	/** @return true when the caller must delegate to the map instead */
	public boolean remove( Key key ) {
		// a delete changes the slot layout the blind window was opened against
		putBlind = false;
		// the index is dropped only when there is something to drop it for: a shift invalidates every slot the
		// sidecar holds, but a miss shifts nothing. The map branch indexes `hashes`/`data` that a map remove never
		// touches, so it has to drop here - there is no arr shift to hang it off.
		if ( h.map != null ) {
			dropIndex( h );
			return h.map.remove( key ) != null;
		}
		return removeBound( key, key.h64() );
	}

	/** @return true when the key was present and deleted */
	private boolean removeBound( Key key, long targetHash ) {
		if ( !synced ) {
			Holder x = h;
			int n = x.count;
			long[] hs = x.hashes;
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) {
				if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) {
					dropIndex( x );
					compactShifted( x, i, false );
					return true;
				}
			}
			return false;
		}
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return h.map.remove( key ) != null;
			int n = x.count;
			long[] hs = x.hashes;
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) {
				if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) {
					dropIndex( x );
					compactShifted( x, i, true );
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

	/**
	 * The order-preserving left shift over the hole at {@code index}: moves the tail left and publishes the
	 * vacated slot empty, gated on {@link #ARRAYCOPY_TAIL}. One body for both lanes — {@code synced} wraps
	 * the shared shift in the epoch/fence/release-store bookkeeping a published holder needs. The two call
	 * sites in {@link #removeBound} pass the constant; the JIT can fold the branch at each call site.
	 *
	 * <p>{@code synced = true} — a published holder: odd {@code EPOCH} + {@code storeStoreFence} before
	 * the shift, {@code ELEMENT.setRelease} in the loop, {@code COUNT.setRelease} + even {@code EPOCH}
	 * after the tail zeroing. {@code synced = false} — plain stores throughout; an unbound holder has no
	 * concurrent reader.
	 */
	private void compactShifted( Holder x, int index, boolean synced ) {
		long[] hs = x.hashes;
		Object[] d = x.data;
		int last = x.count - 1;
		int tail = last - index;
		int e = 0;
		if ( synced ) {
			e = x.epoch;
			// the odd epoch must be visible before the shift, as ArrayImpl.java:585-586
			EPOCH.setOpaque( x, e + 1 );
			VarHandle.storeStoreFence();
		}
		if ( tail >= ARRAYCOPY_TAIL ) {
			System.arraycopy( hs, index + 1, hs, index, tail );
			System.arraycopy( d, ( index + 1 ) * 2, d, index * 2, tail * 2 );
		} else {
			for ( int j = index; j < last; j++ ) {
				hs[j] = hs[j + 1];
				if ( synced ) {
					ELEMENT.setRelease( d, j * 2, d[j * 2 + 2] );
					ELEMENT.setRelease( d, j * 2 + 1, d[j * 2 + 3] );
				} else {
					d[j * 2] = d[j * 2 + 2];
					d[j * 2 + 1] = d[j * 2 + 3];
				}
			}
		}
		// null the vacated slots before publishing, or a deleted value is retained until a future append
		hs[last] = 0L;
		if ( synced ) {
			ELEMENT.setRelease( d, last * 2, null );
			ELEMENT.setRelease( d, last * 2 + 1, null );
			COUNT.setRelease( x, last );
			EPOCH.setRelease( x, e + 2 );
		} else {
			d[last * 2] = null;
			d[last * 2 + 1] = null;
			x.count = last;
		}
	}
	// SPIKE ONLY - harness construction, so a cell can start from the shape a call site really produces

	/**
	 * A holder sized the way a shipped argument scope is sized, populated with every declared name at {@code value}.
	 * This is what {@code defineArguments} produces for a call that passes fewer arguments than the signature
	 * declares, and it is what {@code Cascade}'s lazy mode builds on the first probe that needs it.
	 */
	static KeyValueArrHashed fill( Key[] declared, Object value ) {
		KeyValueArrHashed a = new KeyValueArrHashed( SizingBench.shippedCapacity( declared.length ) );
		for ( Key k : declared )
			a.putBlind( k, value );
		return a;
	}

	// SPIKE ONLY - the construction path the shipped templateCopy is competing against; the shipped holder
	// reaches it through KeyValueHolder.templateCopy, which takes keys and hashes separately and writes the
	// keys at stride 2 (nd[i * 2]) rather than copying a pre-interleaved array like this one does

	/**
	 * A fresh holder built straight from a template. The allocation the capacity constructor would have made and
	 * zeroed is never zeroed, because both arrays are sized to the template and filled in one step — this is the
	 * `copyTo` shape, not "allocate, then overwrite". `templateCopy` used to build with
	 * `new KeyValueArrHashed( occupancy )` and copy over both arrays, paying an allocation and a zeroing pass for
	 * values that were immediately discarded, inside the cell whose whole claim is that a copy is cheap.
	 */
	static KeyValueArrHashed fromTemplate( Object[] data, long[] hashes ) {
		long[] nh = new long[ hashes.length ];
		Object[] nd = new Object[ data.length ];
		System.arraycopy( hashes, 0, nh, 0, hashes.length );
		System.arraycopy( data, 0, nd, 0, data.length );
		return new KeyValueArrHashed( nd, nh, hashes.length );
	}

	KeyValueArrHashed() {
		this( 0 );
	}

	KeyValueArrHashed( int capacity ) {
		this.floor = (capacity > 0) ? capacity : LAZY_FLOOR;
		h = new Holder( new Object[capacity * 2], new long[capacity], 0, 0, null );
	}

	private KeyValueArrHashed( Object[] data, long[] hashes, int count ) {
		this.floor = hashes.length;
		h = new Holder( data, hashes, count, 0, null );
	}
	/**
	 * Model of {@code KeyValueHolder.discardBulk} - the duplicate-key arm of {@code commitValidated}. Copied line
	 * for line from the shipped ordering so an arm over this cannot disagree with the code it models: zero the hash
	 * FIRST, then null the pair, loop over {@code [0,n)}, and only after the loop publish {@code count = 0}.
	 * <p>
	 * No fence and no epoch bump, which is the whole hazard: {@code scanSmall} reads {@code hashes[i] == targetHash}
	 * and {@code key.equals( data[i*2] )} as two loads with {@code count} still {@code > i} between them.
	 * <p>
	 * {@code phase 9} advances {@code count} per slot on the slow-lane fill, so this now runs over a populated
	 * {@code [0,n)} rather than {@code [0,0)} - the window widens, it does not open.
	 */
	void discardBulk( Holder x, int n ) {
		long[] hs = x.hashes;
		Object[] d = x.data;
		for ( int i = 0; i < n; i++ ) {
			hs[ i ] = 0L;
			d[ i * 2 ] = null;
			d[ i * 2 + 1 ] = null;
		}
		x.count = 0;
		// core additionally nulls `x.batch` here; the spike's Holder carries no batch handle, because it never
		// models StructImpl.Batch. The ordering that matters for this arm is the count store staying last.
	}

	/** Pool release. Only unbound scopes reach the pool, so {@code synced} is cleared here too. */
	void reset() {
		// a recycled holder is not the one the caller proved anything about
		putBlind = false;
		Holder x = h;
		for ( int i = 0; i < x.count; i++ ) {
			x.hashes[i] = 0L;
			x.data[i * 2] = null;
			x.data[i * 2 + 1] = null;
		}
		x.count = 0;
		// the index is gone with everything else it described; a pooled holder must not carry a stale one
		dropIndex( x );
		x.epoch = 0;
		synced = false;
		owner = null;
		setHolds( 0 );
		setViaLock( false );
		lock = null;
	}

	/** Raise the capacity to at least {@code cap}. The only place capacity grows outside a put. */
	public void ensureCapacity( int cap ) {
		if ( cap <= h.hashes.length ) return;
		Holder x = h;
		resize( Math.max( cap, x.hashes.length * 2 ), x.count, x.epoch, x.map );
		// capacity moved, so the caller's sizing proof no longer describes this holder
		putBlind = false;
	}

	private void grow( int n ) {
		// growth inside a blind window is not a state any call site proves, so the window closes first
		putBlind = false;
		resize( Math.max( n * 2, floor ), n, 0, null );
	}

	/**
	 * Grow the pair. An unbound holder swaps the arrays inside the same {@code Holder}, nobody else has
	 * loaded it; a synced one gets a NEW holder so a reader already scanning the old arrays finishes
	 * against a frozen snapshot.
	 */
	private void resize( int newCap, int count, int epoch, Map<Key, Object> map ) {
		Holder x = h;
		Object[] nd = new Object[newCap * 2];
		long[] nh = new long[newCap];
		System.arraycopy( x.data, 0, nd, 0, count * 2 );
		System.arraycopy( x.hashes, 0, nh, 0, count );
		if ( synced ) {
			h = new Holder( nd, nh, count, epoch, map );
			return;
		}
		// the index describes the OLD capacity and the old arrays, so it cannot survive the swap. Dropping costs
		// one store; keeping it answers from a table that indexes past its own length at the next grow.
		dropIndex( x );
		x.data = nd;
		x.hashes = nh;
		x.count = count;
	}

	// LUCEE IMPL DIFFERENT - these five helpers are the spike's decomposition of shipped behaviour; the holder
	// does the same lookups inline against Collection.Key. Deviation, not a port miss.

	private Object mapRead( Map<Key, Object> map, Key key ) {
		Object v = map.get( key );
		if ( v == null ) return NOT_FOUND;
		return v == SHARED_NULL ? null : v;
	}

	private Object positionIn( Map<Key, Object> map, int index ) {
		int i = 0;
		for ( Key k: map.keySet() ) {
			if ( i++ == index ) return unwrap( map.get( k ) );
		}
		return NOT_FOUND;
	}

	private Object positionKeyIn( Map<Key, Object> map, int index ) {
		int i = 0;
		for ( Key k: map.keySet() ) {
			if ( i++ == index ) return k;
		}
		return NOT_FOUND;
	}

	private boolean pairIn( Map<Key, Object> map, int index, Object[] out ) {
		int i = 0;
		for ( Key k: map.keySet() ) {
			if ( i++ == index ) {
				out[ 0 ] = k;
				out[ 1 ] = unwrap( map.get( k ) );
				return true;
			}
		}
		return false;
	}

	private Key[] keysFromMap( Map<Key, Object> map ) {
		return keysFromMap( map, EMPTY_KEYS );
	}

	/** The {@code keys( Key[] )} shape over a converted holder: reuse {@code dst} when it is big enough. */
	// LUCEE IMPL DIFFERENT - the shipped keys() walks asMap().keySet() inside synchronized ( m ), because that
	// map escapes to callers (StructImpl, CFML keySet() loops, concurrent put) and can tear or throw CME.
	// h.map here is never published, so the walk needs no lock. Do not copy the unlocked shape into the branch.

	private Key[] keysFromMap( Map<Key, Object> map, Key[] dst ) {
		int n = map.size();
		Key[] out = dst.length < n ? new Key[ n ] : dst;
		int i = 0;
		for ( Key k: map.keySet() ) out[ i++ ] = k;
		if ( out.length > n ) out[ n ] = null;
		return out;
	}

	/** A map value is either a real value or {@link #SHARED_NULL}; a pair read never sees the marker. */
	static Object unwrap( Object v ) {
		return v == SHARED_NULL ? null : v;
	}

	private Object readUnderLock( Key key, long targetHash ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return mapRead( x.map, key );
			int n = x.count;
			long[] hs = x.hashes;
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) {
				if ( hs[i] == targetHash && key.equals( d[i * 2] ) ) return d[i * 2 + 1];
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
			if ( index >= x.count ) return NOT_FOUND;
			return x.data[index * 2 + 1];
		}
		finally {
			unlock();
		}
	}

	private Object keyUnderLock( int index ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return positionKeyIn( x.map, index );
			if ( index >= x.count ) return NOT_FOUND;
			return x.data[index * 2];
		}
		finally {
			unlock();
		}
	}

	private boolean pairUnderLock( int index, Object[] out ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return pairIn( x.map, index, out );
			if ( index >= x.count ) return false;
			out[ 0 ] = x.data[ index * 2 ];
			out[ 1 ] = x.data[ index * 2 + 1 ];
			return true;
		}
		finally {
			unlock();
		}
	}

	private Key[] keysUnderLock() {
		return keysUnderLock( EMPTY_KEYS );
	}

	private Key[] keysUnderLock( Key[] dst ) {
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return keysFromMap( x.map, dst );
			int n = x.count;
			Key[] out = dst.length < n ? new Key[ n ] : dst;
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) out[ i ] = (Key) d[ i * 2 ];
			if ( out.length > n ) out[ n ] = null;
			return out;
		}
		finally {
			unlock();
		}
	}
	// ---- lazy writer lock, lifted from ArrayImpl.java:120-124 / :550-605 ----

	void lock() {
		if ( !synced ) return;
		Thread t = Thread.currentThread();
		if ( owner == t ) {
			setHolds( getHolds() + 1 );
			return;
		}
		if ( lock == null && OWNER.compareAndSet( this, null, t ) ) {
			setHolds( 1 );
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
					setHolds( 1 );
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
		setHolds( 1 );
		setViaLock( true );
	}

	void unlock() {
		if ( !synced ) return;
		if ( getHolds() != 1 ) {
			setHolds( getHolds() - 1 );
			return;
		}
		boolean rl = getViaLock();
		setViaLock( false );
		OWNER.setRelease( this, null );
		if ( rl ) lock.unlock();
	}
	// SPIKE ONLY - the four accessors exist only for -Dkv.plainHolds; the shipped holder reads the fields plain

	/**
	 * {@code holds} and {@code viaLock} are only ever read or written by the thread that won {@code OWNER.compareAndSet},
	 * so {@code -Dkv.plainHolds=true} reads and writes them without the StoreLoad barrier.
	 */
	private int getHolds() {
		return PLAIN_HOLDS ? (int) HOLDS.get( this ) : (int) HOLDS.getVolatile( this );
	}

	private void setHolds( int v ) {
		if ( PLAIN_HOLDS ) HOLDS.set( this, v );
		else HOLDS.setVolatile( this, v );
	}

	private boolean getViaLock() {
		return PLAIN_HOLDS ? (boolean) VIA_LOCK.get( this ) : (boolean) VIA_LOCK.getVolatile( this );
	}

	private void setViaLock( boolean v ) {
		if ( PLAIN_HOLDS ) VIA_LOCK.set( this, v );
		else VIA_LOCK.setVolatile( this, v );
	}

	/** @return true when the key is present; a converted holder answers through its map */
	public boolean containsKey( Key key ) {
		return get( key ) != NOT_FOUND;
	}

	public Key firstKey() {
		if ( isConverted() ) {
			Map<Key, Object> m = asMap();
			synchronized ( m ) {
				Iterator<Key> it = m.keySet().iterator();
				return it.hasNext() ? it.next() : null;
			}
		}
		Object key = getAtKey( 0 );
		return key == NOT_FOUND ? null : (Key) key;
	}

	public Key lastKey() {
		if ( isConverted() ) {
			Map<Key, Object> m = asMap();
			Key last = null;
			synchronized ( m ) {
				for ( Iterator<Key> it = m.keySet().iterator(); it.hasNext(); ) last = (Key) it.next();
			}
			return last;
		}
		Object key = getAtKey( size() - 1 );
		return key == NOT_FOUND ? null : (Key) key;
	}

	public void clear() {
		if ( isConverted() ) {
			asMap().clear();
			return;
		}
		reset();
	}

	// LUCEE IMPL DIFFERENT - the holder snapshots under the map monitor when the converted map is ordered
	// (Collections.synchronizedMap over a LinkedHashMap, whose iterators need the monitor). The spike has no
	// ordered mode, so it always walks live.

	public Iterator<Key> keyIterator() {
		if ( isConverted() ) return asMap().keySet().iterator();
		return new LiveKeyIterator();
	}

	/**
	 * The walk a bound scope hands to {@code for-in} / {@code structEach}: one {@code LiveEntry} reused across the
	 * whole walk and one validated {@code getAtPair} read per step, so the iterator allocates nothing and
	 * validates once. Mirrors {@code HolderBackend.LiveEntryIterator}.
	 */
	public Iterator<Map.Entry<Key, Object>> entryIterator() {
		return new LiveEntryIterator();
	}

	public Iterator<Object> valueIterator() {
		if ( isConverted() ) return asMap().values().iterator();
		return new LiveValueIterator();
	}

	/** {@code sync()}: bind the holder, or refuse when it has already migrated to a map. */
	public boolean sync() {
		if ( isConverted() ) return false;
		bind();
		return true;
	}

	// LUCEE IMPL DIFFERENT - placeholders. The shipped holder carries the struct sync type and derives ordered
	// from it at construction; the spike is not attached to a struct, so neither answer means anything here.
	public int syncType() {
		return 0;
	}

	public boolean ordered() {
		return false;
	}

	/** One validated point read per step, so a compaction mid-walk continues rather than throwing. */
	private final class LiveKeyIterator implements Iterator<Key> {
		private int index;

		@Override
		public boolean hasNext() {
			return getAtKey( index ) != NOT_FOUND;
		}

		@Override
		public Key next() {
			Object key = getAtKey( index );
			if ( key == NOT_FOUND ) throw new NoSuchElementException();
			index++;
			return (Key) key;
		}
	}

	private final class LiveValueIterator implements Iterator<Object> {
		private int index;

		@Override
		public boolean hasNext() {
			return getAt( index ) != NOT_FOUND;
		}

		@Override
		public Object next() {
			Object value = getAt( index );
			if ( value == NOT_FOUND ) throw new NoSuchElementException();
			index++;
			return value;
		}
	}

	private final class LiveEntryIterator implements Iterator<Map.Entry<Key, Object>> {
		private int index;
		private final Object[] out = new Object[ 2 ];
		private final LiveEntry entry = new LiveEntry();
		private boolean peeked;

		@Override
		public boolean hasNext() {
			if ( !peeked ) peeked = getAtPair( index, out );
			return peeked;
		}

		@Override
		public Map.Entry<Key, Object> next() {
			if ( !peeked && !getAtPair( index, out ) ) throw new NoSuchElementException();
			entry.set( (Key) out[ 0 ], out[ 1 ] );
			peeked = false;
			index++;
			return entry;
		}
	}

	/** The reused pair. Held across the walk, so a caller must not keep it past {@code next()}. */
	private static final class LiveEntry implements Map.Entry<Key, Object> {
		private Key key;
		private Object value;

		void set( Key key, Object value ) {
			this.key = key;
			this.value = value;
		}

		@Override
		public Key getKey() {
			return key;
		}

		@Override
		public Object getValue() {
			return value;
		}

		@Override
		public Object setValue( Object value ) {
			throw new UnsupportedOperationException();
		}

		@Override
		public boolean equals( Object other ) {
			return other instanceof Map.Entry && key.equals( ( (Map.Entry<?, ?>) other ).getKey() ) && Objects.equals( value, ( (Map.Entry<?, ?>) other ).getValue() );
		}

		@Override
		public int hashCode() {
			return key.hashCode() ^ Objects.hashCode( value );
		}
	}

	// ---- conversion boundary ----

	// LUCEE IMPL DIFFERENT - ordered builds Collections.synchronizedMap( new LinkedHashMap ), unordered comes
	// from MapFactory.getConcurrentMap. Plain maps here so the cells measure the map, not the wrapper.

	/** The map a converted holder delegates to: declaration order for the ordered type, concurrency otherwise. */
	private Map<Key, Object> newMap( boolean ordered ) {
		int cap = Math.max( 16, capacity() );
		if ( ordered ) return new LinkedHashMap<Key, Object>( cap );
		return new java.util.concurrent.ConcurrentHashMap<Key, Object>( cap );
	}

	// LUCEE IMPL DIFFERENT - the shipped asMap() hands convert() a pre-built map and takes its ordering from the
	// struct type the holder was constructed with; the spike decides ordered per convert() call.

	/** @return the converted map, converting first if the holder is still live */
	Map<Key, Object> asMap() {
		Map<Key, Object> existing = h.map;
		if ( existing != null ) return existing;
		return convert( false );
	}

	/**
	 * The op that genuinely needs a {@code java.util.Map}: copy the live pairs and publish a NEW holder.
	 * The old arrays are never cleared, so a reader that already loaded them finishes against a frozen
	 * snapshot rather than a dead array. The map takes the holder's capacity, floored at 16, because the
	 * load factor belongs to the map table, not to the pair array.
	 *
	 * @return the map the struct delegates to from here on
	 */

	Map<Key, Object> convert( boolean ordered ) {
		Map<Key, Object> map = newMap( ordered );
		lock();
		try {
			Holder x = h;
			if ( x.map != null ) return x.map;
			int n = x.count;
			Object[] d = x.data;
			for ( int i = 0; i < n; i++ ) map.put( (Key) d[i * 2], d[i * 2 + 1] == null ? SHARED_NULL : d[i * 2 + 1] );
			// ordered=true keeps declaration order through a synchronized LinkedHashMap; ordered=false is
			// the unordered shape, which goes to a concurrent map and needs no wrapper
			h = new Holder( new Object[0], new long[0], 0, ( x.epoch + 2 ) & ~1, ordered ? Collections.synchronizedMap( map ) : map );
			return map;
		}
		finally {
			unlock();
		}
	}

	/** Shallow copy into a fresh unbound holder: two array copies, insertion order preserved, no rehash. */
	KeyValueArrHashed copyTo( int capacity ) {
		Holder x = h;
		if ( x.map != null ) return null;
		int n = x.count;
		Object[] nd = new Object[Math.max( capacity, n ) * 2];
		long[] nh = new long[Math.max( capacity, n )];
		System.arraycopy( x.data, 0, nd, 0, n * 2 );
		System.arraycopy( x.hashes, 0, nh, 0, n );
		return new KeyValueArrHashed( nd, nh, n );
	}

	/** Write the value of an already-present key by slot index, which a template fill can do without a lookup. */
	void setValueAt( int index, Object value ) {
		h.data[index * 2 + 1] = value;
	}

	// ============================ SPIKE ONLY ============================
// Everything below exists to measure or verify. Nothing here is ported into
// KeyValueHolder - the marker comment above each block says why.

	// SPIKE ONLY - the converted map, for Verify's assertions and the map-mode cells

	Map<Key, Object> map() {

		return h.map;
	}
	// SPIKE ONLY

	/** Test hook: force two live slots to share one hash so the collision fall-through is exercised. */
	void collideHashes( int fromIndex, int toIndex ) {
		Holder x = h;
		long target = x.hashes[ fromIndex ];
		x.hashes[ toIndex ] = target;
		VarHandle.storeStoreFence();
	}
	// SPIKE ONLY - the shipped read path no longer masks; kept so ReadShapeBench can still price the shape

	/**
	 * Counted reduction loop bounded by `n`, so a small-capacity holder never reads past its array. C2 range-check
	 * eliminates it and vectorises it as-is (round 15: `-XX:-UseSuperWord` costs +24% at n=50), so a fixed 64-iteration
	 * trip count buys nothing but dead-slot work - measured +24% against this loop at n=50 (round 18).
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
	// SPIKE ONLY

	/**
	 * Item 1's A/B: the scalar scan over the whole {@code n}, which is now what {@link #get} does on an unbound
	 * holder. Kept so {@code ReadShapeBench} can still price the shape against the mask it replaced. Fails fast on a
	 * bound or converted holder so a cell that silently measures the synced path cannot be mistaken for this one.
	 */
	Object readScan( Key key ) {
		Holder x = h;
		if ( synced || x.map != null ) throw new IllegalStateException( "readScan needs an unbound holder" );
		return scanSmall( x.hashes, x.data, x.count, key.h64(), key );
	}

	// SPIKE ONLY

	/** Item 1's A/B: {@link #get}'s masked loop with the {@code n <= 8} tier removed, so the mask is priced at every {@code n}. */
	Object readMask( Key key ) {
		Holder x = h;
		if ( synced || x.map != null ) throw new IllegalStateException( "readMask needs an unbound holder" );
		long targetHash = key.h64();
		long[] hs = x.hashes;
		Object[] d = x.data;
		int n = x.count;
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
	// ---- SPIKE ONLY: the setPutBlind toggle, as phase 6 item 5 would ship it ----
	//
	// putBlind is a call-site property, so the flag is a performance hint and every transition out of the blind
	// state clears it: a put consumed the window, growth moved the capacity, a delete changed the slot layout, a
	// reset handed the holder to someone else, and a bind means it escapes. A mis-set flag corrupts size() and
	// getAt() silently, which is why this must never become a public switch.

	private boolean putBlind;

	void setPutBlind( boolean putBlind ) {
		this.putBlind = putBlind;
	}

	boolean isPutBlind() {
		return putBlind;
	}

	/** The {@code setEL} shape with the toggle in front of it. The flag is one-shot: the first real write closes the window. */
	boolean setEL( Key key, Object value ) {
		if ( putBlind ) {
			putBlind = false;
			return putBlind( key, value );
		}
		return put( key, value );
	}

	// SPIKE ONLY

	/**
	 * Phase 6 item 5: the template. Keys and hashes only, values null, built once per call site and shared, which is
	 * why it is never reset or synced and why its count is fixed at construction.
	 */
	Object[] templateData() {
		return h.data.clone();
	}
	// SPIKE ONLY

long[] templateHashes() {
		return h.hashes.clone();
	}

	/**
	 * SPIKE ONLY - the commitReverse() candidate: the cleanup half of a blind fill. putBlind appends every
	 * pair without a duplicate scan; this makes the holder look like the fill had gone through putHolder's
	 * scan instead - the EARLIEST occurrence of a duplicate group survives at its own slot and takes the
	 * LAST value, every later occurrence dies, then one batch compaction shifts survivors left. That is the
	 * struct's overwrite semantics, which is the contract: dedupe only ever runs after a blind fill, and its
	 * job is to reproduce what the scan would have produced. Nulling future slots means pass 1 needs a
	 * dead-check the last-position scheme did not.
	 *
	 * @return the number of entries dropped
	 */
	int dedupeLastWins() {
		Holder x = h;
		int n = x.count;
		if ( n <= 1 ) return 0;
		long[] hs = x.hashes;
		Object[] d = x.data;
		int dropped = 0;

		// Pass 1: forward scan. Slot i takes the value of its last equal later slot and nulls every later
		// occurrence - confirmations walk ascending, so the last confirmation's value is the one that
		// lands. A slot an earlier step nulled reads dead and is skipped.
		for ( int i = 0; i < n; i++ ) {
			long hi = hs[ i ];
			if ( hi == 0L ) continue;
			Object ki = d[ i * 2 ];
			// Mask-compare against [i+1, min(i+65, n)) - C2 SuperWord vectorizable
			int limit = Math.min( i + 65, n );
			int len = limit - ( i + 1 );
			long mask = 0L;
			for ( int b = 0; b < len; b++ ) {
				mask |= ( hs[ i + 1 + b ] == hi ) ? ( 1L << b ) : 0L;
			}
			while ( mask != 0L ) {
				int j = i + 1 + Long.numberOfTrailingZeros( mask );
				if ( ki.equals( d[ j * 2 ] ) ) {
					d[ i * 2 + 1 ] = d[ j * 2 + 1 ];
					hs[ j ] = 0L;
					d[ j * 2 ] = null;
					d[ j * 2 + 1 ] = null;
					dropped++;
				}
				mask &= mask - 1L;
			}
			// Tail beyond 64 lookahead slots (dead at n <= 50, kept for correctness)
			if ( limit < n ) {
				for ( int j = limit; j < n; j++ ) {
					if ( hs[ j ] == hi && ki.equals( d[ j * 2 ] ) ) {
						d[ i * 2 + 1 ] = d[ j * 2 + 1 ];
						hs[ j ] = 0L;
						d[ j * 2 ] = null;
						d[ j * 2 + 1 ] = null;
						dropped++;
					}
				}
			}
		}

		if ( dropped == 0 ) return 0;

		// Pass 2: single left-compaction pass over zeroed slots
		int w = 0;
		for ( int i = 0; i < n; i++ ) {
			if ( hs[ i ] != 0L ) {
				if ( w != i ) {
					hs[ w ] = hs[ i ];
					d[ w * 2 ] = d[ i * 2 ];
					d[ w * 2 + 1 ] = d[ i * 2 + 1 ];
				}
				w++;
			}
		}
		for ( int i = w; i < n; i++ ) {
			hs[ i ] = 0L;
			d[ i * 2 ] = null;
			d[ i * 2 + 1 ] = null;
		}
		x.count = w;
		return dropped;
	}

}
