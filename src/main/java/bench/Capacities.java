package bench;

/**
 * Prints the holder capacity each sweep entry turns into, from {@link SizingBench#shippedCapacity( int )} — the same
 * method the sizing cells allocate with, so this line cannot disagree with the cells it describes.
 * <p>
 * Exists because that method is a hand-copy of {@code ArgumentImpl.java:95} and nothing checks it. Drift there is
 * allowed — changing the sizing implementation is the point of the phase — but it must not be <em>silent</em>. A
 * capture with the capacities in its banner can be re-read against a later impl; one without cannot.
 * <p>
 * {@code ci/jmh-grid.sh} calls this and puts the output in the capture banner, next to the vector line.
 */
public final class Capacities {

	private Capacities() {}

	/** @param args a comma-separated occupancy sweep, e.g. {@code 0,4,13,50} */
	public static void main( String[] args ) {
		if ( args.length == 0 ) {
			System.err.println( "usage: bench.Capacities <occupancy[,occupancy...]>" );
			System.exit( 1 );
		}
		StringBuilder sb = new StringBuilder();
		for ( String part : args[ 0 ].split( "," ) ) {
			String t = part.trim();
			if ( t.isEmpty() ) continue;
			int hint = Integer.parseInt( t );
			sb.append( hint ).append( "->" ).append( SizingBench.shippedCapacity( hint ) ).append( ' ' );
		}
		System.out.println( sb.toString().trim() );
	}
}
