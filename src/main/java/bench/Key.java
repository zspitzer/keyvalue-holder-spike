package bench;

/**
 * Stand-in for {@code lucee.runtime.type.KeyImpl}: the hash is computed once at construction and cached, so the
 * array scan compares a cached {@code long} instead of walking the string, and the map path pays the same
 * {@code hashCode()} Lucee pays. Everything the sizing cells measure turns on this.
 */
public final class Key {

	private static final long[] byteTable = createLookupTable();
	private static final long HSTART = 0xBB40E64DA205B064L;
	private static final long HMULT = 7664345821815920749L;

	private final String key;
	private final String upper;
	private final long h64;

	public Key( String key ) {
		this.key = key;
		this.upper = key.toUpperCase();
		// KeyImpl hashes ucKey, not the raw key: CFML keys are case-insensitive, so "cgi" and "CGI" must produce
		// the same h64. Hashing the raw string made them distinct keys in the model and the same key in Lucee, which
		// is a fidelity bug for exactly the mixed-case population (`http_host`, `CGI`) phase 6 depends on.
		this.h64 = createHash64( this.upper );
	}

	/**
	 * A key carrying a supplied hash - the deserialized shape. {@code KeyImpl.h64} is {@code transient}, so a key that
	 * crossed serialization comes back with {@code h64 == 0} and {@code equals} short-circuits on {@code h64 == h64}.
	 * {@link #createHash64} deliberately never returns 0 for a constructed key, which is the guarantee a cleared slot
	 * sentinel ({@code hashes[i] = 0L}) rests on; this constructor exists so an arm can break that guarantee on
	 * purpose rather than assume it holds.
	 * <p>
	 * Spike only, used by {@code KeyValueStress.DiscardVsZeroHashKey}. Not part of any cell's population.
	 */
	Key( String key, long h64 ) {
		this.key = key;
		this.upper = key.toUpperCase();
		this.h64 = h64;
	}

	private static final long[] createLookupTable() {
		long[] _byteTable = new long[ 256 ];
		long h = 0x544B2FBACAAF1684L;
		for ( int i = 0; i < 256; i++ ) {
			for ( int j = 0; j < 31; j++ ) {
				h = ( h >>> 7 ) ^ h;
				h = ( h << 11 ) ^ h;
				h = ( h >>> 10 ) ^ h;
			}
			_byteTable[ i ] = h;
		}
		return _byteTable;
	}

	static final long createHash64( CharSequence cs ) {
		long h = HSTART;
		final long hmult = HMULT;
		final long[] ht = byteTable;
		final int len = cs.length();
		for ( int i = 0; i < len; i++ ) {
			char ch = cs.charAt( i );
			h = ( h * hmult ) ^ ht[ ch & 0xff ];
			h = ( h * hmult ) ^ ht[ ( ch >>> 8 ) & 0xff ];
		}
		// 0L is reserved for a cleared or padding slot, so a real hash must never be 0L.
		return h == 0L ? 1L : h;
	}

	/** What the holder scan reads instead of recomputing a hash per lookup. */
	public long h64() {
		return h64;
	}

	public String key() {
		return key;
	}

	public String upper() {
		return upper;
	}

	@Override
	public boolean equals( Object other ) {
		if ( this == other ) return true;
		if ( other instanceof Key ) return h64 == ( (Key) other ).h64;
		if ( other instanceof String ) return key.equalsIgnoreCase( (String) other );
		return false;
	}

	public boolean equalsIgnoreCase( Object other ) {
		if ( this == other ) return true;
		if ( other instanceof Key ) return h64 == ( (Key) other ).h64;
		if ( other instanceof String ) return key.equalsIgnoreCase( (String) other );
		return false;
	}

	/** {@code KeyImpl.hashCode()} — the map shapes pay this, the array scan never does. */
	@Override
	public int hashCode() {
		return upper.hashCode();
	}

	@Override
	public String toString() {
		return key;
	}
}
