package bench;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Today's bind path, modelled: an array-backed scope that migrates into a {@code LinkedHashMap} and gets wrapped
 * in {@code Collections.synchronizedMap} — {@code LocalImpl.convertToHashMap()} (LocalImpl.java:88-97) plus
 * {@code StructImpl.makeSynchronized()} (StructImpl.java:122-138).
 *
 * {@code unbound()} is the pre-bind shape: the array is the storage and the map is a dormant shell
 * (StructImpl.java:108 allocates it at construction and the array path never touches it).
 */
public final class MapArr {

	static final Object NOT_FOUND = new Object();

	private Object[] data;
	private int count;
	private Map<String, Object> map;   // null while array-backed

	MapArr( int capacity, boolean arrayBacked ) {
		this.data = arrayBacked ? new Object[capacity * 2] : null;
		this.count = 0;
		this.map = arrayBacked ? null : new LinkedHashMap<String, Object>( capacity );
	}

	/** The bind: migrate every pair into the map, then wrap it. */
	void bind() {
		if ( map == null ) map = new LinkedHashMap<String, Object>( 16 );
		for ( int i = 0; i < count; i++ ) map.put( (String) data[i * 2], data[i * 2 + 1] );
		data = null;
		count = 0;
		map = Collections.synchronizedMap( map );
	}

	Object get( String key ) {
		if ( map != null ) return map.containsKey( key ) ? map.get( key ) : NOT_FOUND;
		for ( int i = 0; i < count; i++ ) {
			if ( key.equals( data[i * 2] ) ) return data[i * 2 + 1];
		}
		return NOT_FOUND;
	}

	Object getAt( int index ) {
		if ( index < 1 ) throw new IllegalArgumentException( "invalid index [" + index + "]" );
		if ( map != null ) {
			int i = 0;
			for ( String k: new ArrayList<String>( map.keySet() ) ) {
				if ( ++i == index ) return map.get( k );
			}
			throw new IllegalArgumentException( "invalid index [" + index + "]" );
		}
		if ( index > count ) throw new IllegalArgumentException( "invalid index [" + index + "]" );
		return data[(index - 1) * 2 + 1];
	}

	void put( String key, Object value ) {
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

	boolean remove( String key ) {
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

	List<String> keys() {
		if ( map != null ) return new ArrayList<String>( map.keySet() );
		List<String> out = new ArrayList<String>( count );
		for ( int i = 0; i < count; i++ ) out.add( (String) data[i * 2] );
		return out;
	}

	int size() {
		return map != null ? map.size() : count;
	}
}
