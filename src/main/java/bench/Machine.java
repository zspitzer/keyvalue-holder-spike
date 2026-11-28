package bench;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

/**
 * What this host can actually vectorise, read from the running JVM rather than guessed from the model name.
 * <p>
 * The phase 6 threshold is the scan's cost, and the scan is C2 {@code SuperWord}'s decision, so the numbers that
 * decide it are the C2 flags — not the CPU's marketing name. {@code UseAVX} and {@code MaxVectorSize} together pick
 * the vector width, and {@code MaxVectorSize} is capped by what the hardware supports, so reading it is sufficient
 * to say which instruction width the scan compiled to.
 * <p>
 * This exists because the spec assumes a narrow-AVX laptop and a Zen 5 desktop and the two are not the same
 * measurement. A capture with no vector line in it cannot be checked against another host later.
 */
final class Machine {

	private Machine() {}

	/** Every line to print at the head of a capture. */
	static List<String> report() {
		List<String> out = new ArrayList<String>();
		out.add( "host: " + System.getProperty( "os.name" ) + " " + System.getProperty( "os.version" ) );
		out.add( "arch: " + System.getProperty( "os.arch" ) );
		out.add( "jvm: " + System.getProperty( "java.vm.name" ) + " " + System.getProperty( "java.vm.version" ) );
		out.add( "jdk: " + System.getProperty( "java.version" ) );
		out.add( "cpus: " + Runtime.getRuntime().availableProcessors() );
		out.add( "vector: " + vectorClass() );
		out.add( "superword: " + flag( "UseSuperWord" ) );
		out.add( "maxVectorSize: " + flag( "MaxVectorSize" ) );
		out.add( "useAVX: " + flag( "UseAVX" ) );
		out.add( "useSSE: " + flag( "UseSSE" ) );
		out.add( "alignVector: " + flag( "AlignVector" ) );
		out.add( "eliminateVector: " + flag( "EliminateVector" ) );
		return out;
	}

	/**
	 * The vector width C2 will emit, named. This is the number that decides where the scan's flat region ends.
	 * <p>
	 * {@code MaxVectorSize} is a byte count and it is the JVM's cap, not the hardware's — the hardware's is what the
	 * cap is clamped to at startup, so a USB-stick AVX-512 machine that booted with {@code -XX:MaxVectorSize=32}
	 * reports 32 and this method reports AVX2, which is honest about what was measured.
	 */
	static String vectorClass() {
		int bytes = intFlag( "MaxVectorSize", 0 );
		String byWidth;
		if ( bytes >= 64 ) byWidth = "512-bit (AVX-512 class)";
		else if ( bytes >= 32 ) byWidth = "256-bit (AVX2 class)";
		else if ( bytes >= 16 ) byWidth = "128-bit (SSE class)";
		else byWidth = "scalar (" + bytes + " byte)";

		int avx = intFlag( "UseAVX", -1 );
		String avxName = switch ( avx ) {
			case 3 -> "AVX512";
			case 2 -> "AVX2";
			case 1 -> "AVX1";
			case 0 -> "none";
			default -> "unknown";
		};
		return byWidth + ", UseAVX=" + avx + " (" + avxName + "), MaxVectorSize=" + bytes;
	}

	/** True when the scan is being vectorised at all. If this is false, every fill delta in a capture is meaningless. */
	static boolean isVectorised() {
		Object sw = flag( "UseSuperWord" );
		return Boolean.TRUE.equals( sw ) && intFlag( "MaxVectorSize", 0 ) > 0;
	}

	/** One C2/arch flag from the HotSpot diagnostics bean, or null when the JVM does not expose it. */
	static Object flag( String name ) {
		try {
			MBeanServer srv = ManagementFactory.getPlatformMBeanServer();
			ObjectName on = new ObjectName( "com.sun.management:type=HotSpotDiagnostic" );
			CompositeData option = (CompositeData) srv.invoke( on, "getVMOption", new Object[] { name },
					new String[] { "java.lang.String" } );
			return option == null ? null : option.get( "value" );
		}
		catch ( Throwable t ) {
			return null;
		}
	}

	private static int intFlag( String name, int fallback ) {
		Object v = flag( name );
		if ( v == null ) return fallback;
		try {
			return Integer.parseInt( v.toString() );
		}
		catch ( NumberFormatException e ) {
			return fallback;
		}
	}
	public static void main( String[] args ) {
		for ( String line : report() )
			System.out.println( line );
	}
}
