package bench;

import java.util.Collections;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Today's bind path, modelled. Three shapes, all reached by the same migrate-then-bind sequence:
 *
 * <ul>
 * <li>{@code LINKED} — {@code Collections.synchronizedMap(new LinkedHashMap(...))}, the {@code ArgumentImpl}
 * shape: {@code StructImpl.java:111} plus {@code StructImpl.makeSynchronized()} (:122-138).</li>
 * <li>{@code REGULAR} — {@code Collections.synchronizedMap(new HashMap(...))}, the {@code LocalImpl} shape:
 * {@code TYPE_REGULAR} gives a plain {@code HashMap} at {@code StructImpl.java:108}, {@code convertToHashMap()}
 * migrates into it, and {@code makeSynchronized()} wraps it.</li>
 * <li>{@code CHM} — {@code MapFactory.getConcurrentMap()} ({@code ConcurrentHashMapNullSupportJDK}), which needs
 * no wrapper. That is the alternative worth comparing, not today's behaviour.</li>
 * </ul>
 *
 * The array-backed shape is the pre-bind one: the array is the storage and the map is a dormant shell
 * (StructImpl.java:108 allocates it at construction and the array path never touches it).
 */
public final class MapArr {

	static final Object NOT_FOUND = new Object();

	/** Which map the bind migrates into, and whether the result gets wrapped. */
	enum Shape {
		LINKED, REGULAR, CHM
	}

	private Object[] data;
	private int count;
	private final Shape shape;
	private Map<Key, Object> map;     // null while array-backed

	MapArr( int capacity, boolean arrayBacked ) {
		this( capacity, arrayBacked, Shape.LINKED );
	}

	MapArr( int capacity, boolean arrayBacked, Shape shape ) {
		this.data = arrayBacked ? new Object[capacity * 2] : null;
		this.count = 0;
		this.shape = shape;
		this.map = arrayBacked ? null : fresh( shape, capacity );
	}

	private static Map<Key, Object> fresh( Shape shape, int capacity ) {
		if ( shape == Shape.CHM ) return new ConcurrentHashMap<Key, Object>( capacity );
		return shape == Shape.REGULAR ? new HashMap<Key, Object>( capacity ) : new LinkedHashMap<Key, Object>( capacity );
	}

	/** The bind: migrate every pair into the map, then wrap it. The concurrent map needs no wrapper. */
	void bind() {
		if ( map == null ) map = fresh( shape, 16 );
		for ( int i = 0; i < count; i++ ) map.put( (Key) data[i * 2], data[i * 2 + 1] );
		data = null;
		count = 0;
		if ( shape != Shape.CHM ) map = Collections.synchronizedMap( map );
	}

	Object get( Key key ) {
		if ( map != null ) return map.containsKey( key ) ? map.get( key ) : NOT_FOUND;
		for ( int i = 0; i < count; i++ ) {
			if ( key.equals( data[i * 2] ) ) return data[i * 2 + 1];
		}
		return NOT_FOUND;
	}

	/** 0-based positional into the declaration order, answering NOT_FOUND past the end, as the holder does. */
	Object getAt( int index ) {
		if ( index < 0 ) return NOT_FOUND;
		if ( map != null ) {
			int i = 0;
			for ( Key k: map.keySet() ) {
				if ( i++ == index ) return map.get( k );
			}
			return NOT_FOUND;
		}
		if ( index >= count ) return NOT_FOUND;
		return data[index * 2 + 1];
	}

	void put( Key key, Object value ) {
		if ( map != null ) {
			map.put( key, value );
			return;
		}
		for ( int i = 0; i < count; i++ ) {
			if ( key.equals( data[i * 2] ) ) {
				data[i * 2 + 1] = value;
				return;
			}
		}
		if ( count * 2 >= data.length ) {
			Object[] nd = new Object[count * 4];
			System.arraycopy( data, 0, nd, 0, count * 2 );
			data = nd;
		}
		data[count * 2] = key;
		data[count * 2 + 1] = value;
		count++;
	}

	boolean remove( Key key ) {
		if ( map != null ) return map.remove( key ) != null;
		for ( int i = 0; i < count; i++ ) {
			if ( key.equals( data[i * 2] ) ) {
				int last = count - 1;
				for ( int j = i; j < last; j++ ) {
					data[j * 2] = data[j * 2 + 2];
					data[j * 2 + 1] = data[j * 2 + 3];
				}
				data[last * 2] = null;
				data[last * 2 + 1] = null;
				count = last;
				return true;
			}
		}
		return false;
	}

	/** The keys in declaration order, as an array copy. The map path pays the keySet walk; the array path is a copy. */
	Key[] keys() {
		if ( map != null ) {
			Key[] out = new Key[ map.size() ];
			int i = 0;
			for ( Key k: map.keySet() ) out[i++] = k;
			return out;
		}
		Key[] out = new Key[ count ];
		for ( int i = 0; i < count; i++ ) out[i] = (Key) data[i * 2];
		return out;
	}

	int size() {
		return map != null ? map.size() : count;
	}
}
