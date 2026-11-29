package bench;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Does the h64 hash collide on realistic CFML key populations? Not a benchmark -- a correctness probe.
 *
 * The point: {@code KeyImpl.equals} (KeyImpl.java:236) and {@code equalsIgnoreCase} (:250) both short-circuit on
 * {@code h64 == h64}, and Lucee marks h64 {@code transient} -- it is not carried across serialization, so a
 * deserialized KeyImpl has h64 == 0.
 */
public final class Collide {

	public static void main( String[] args ) {
		// 1. Is 0 reachable, and what does a deserialized KeyImpl look like?
		System.out.println( "h64( \"\" )            = " + Key.createHash64( "" ) );
		System.out.println( "h64( \"A\" )           = " + Key.createHash64( "A" ) );

		// 2. Realistic key population: what a CFML app actually puts in a scope.
		String[] realistic = {
			"CGI", "HTTP_HOST", "HTTP_USER_AGENT", "HTTP_REFERER", "HTTP_ACCEPT", "HTTP_ACCEPT_ENCODING",
			"HTTP_ACCEPT_LANGUAGE", "HTTP_CONNECTION", "HTTP_COOKIE", "REMOTE_ADDR", "REMOTE_HOST", "REMOTE_PORT",
			"REQUEST_METHOD", "QUERY_STRING", "SERVER_NAME", "SERVER_PORT", "SERVER_PROTOCOL", "SERVER_SOFTWARE",
			"SERVER_ADDR", "SERVER_ADMIN", "SCRIPT_NAME", "PATH_INFO", "PATH_TRANSLATED", "DOCUMENT_ROOT",
			"GATEWAY_INTERFACE", "CONTENT_TYPE", "CONTENT_LENGTH", "HTTPS", "LOCAL_ADDR", "AUTH_TYPE",
			"WHEELS", "PRESIDE", "APPLICATION", "SESSION", "REQUEST", "URL", "FORM", "ARGUMENTS", "LOCAL",
			"VARIABLES", "THIS", "CALLER", "SUPER", "THISTAGCALLER", "CSRF_TOKEN", "FLASH", "ERRORS", "RESULTS"
		};
		Map<Long, String> seen = new HashMap<>();
		int collisions = 0;
		for ( String k : realistic ) {
			String up = k.toUpperCase();
			long h64 = Key.createHash64( up );
			String prev = seen.put( h64, up );
			if ( prev != null && !prev.equals( up ) ) {
				System.out.println( "COLLISION " + prev + " / " + up );
				collisions++;
			}
		}
		System.out.println( "realistic keys: " + realistic.length + ", collisions: " + collisions );

		// 3. Birthday probe: how wide is the practical space? 1M random keys = 2^20, expect ~0 at 64-bit.
		Random rnd = new Random( 42L );
		Map<Long, String> big = new HashMap<>();
		int bigCollisions = 0;
		StringBuilder sb = new StringBuilder();
		for ( int i = 0; i < 1_000_000; i++ ) {
			sb.setLength( 0 );
			int len = 1 + rnd.nextInt( 12 );
			for ( int j = 0; j < len; j++ ) sb.append( (char) ( 'A' + rnd.nextInt( 26 ) ) );
			String k = sb.toString();
			long h = Key.createHash64( k );
			String prev = big.put( h, k );
			if ( prev != null && !prev.equals( k ) ) {
				bigCollisions++;
				if ( bigCollisions <= 3 ) System.out.println( "RANDOM COLLISION " + prev + " / " + k );
			}
		}
		System.out.println( "1M random keys: collisions: " + bigCollisions );

		// 4. The one that matters: a KeyImpl that lost its transient h64 reads as 0, and 0 is a legal value.
		System.out.println();
		System.out.println( "transient h64 => a deserialized KeyImpl has h64 = 0L" );
		System.out.println( "two such distinct keys compared via equals(): 0L == 0L => true" );
	}
}
