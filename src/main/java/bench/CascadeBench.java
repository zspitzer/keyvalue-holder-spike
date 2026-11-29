package bench;

import java.util.concurrent.TimeUnit;

import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.infra.Blackhole;

/**
 * What a lazy {@code arguments} scope would change, on the probe that actually decides it.
 * <p>
 * The allocation question — "what does an empty argument scope cost" — is answered by
 * {@code SizingBench.emptyArgScope*}. This is the other half, and the one that can kill the idea: a cascade read has
 * to <em>find</em> the scope, so making it lazy trades an allocation for a check on every unscoped read. If that check
 * costs more than the allocation it saves, lazy is a loss on any app that reads more than it calls.
 * <p>
 * Three modes, identical in every respect except how probe 2 answers ({@link Cascade.ArgMode}):
 * <ul>
 * <li>{@code EAGER} — today. The scope is built and populated before the call body runs.</li>
 * <li>{@code LAZY_CREATE} — variant A. No scope until a probe needs one; a read fully answered by {@code local}
 * never builds it.</li>
 * <li>{@code SKIP_NULL} — variant B. The scope exists but only holds what was <em>passed</em>, so an unpassed
 * declared parameter is absent rather than {@code Argument.NULL}.</li>
 * </ul>
 * <p>
 * <b>Read the modes against each other, not against a wall clock.</b> The scopes here are holders, and a real
 * {@code variables} is a {@code ComponentScope} over a component's {@code _data} — so the absolute cost of a cascade
 * miss is not a Lucee number. What transfers is the shape: whether the check is cheaper than the allocation, and
 * whether a hit at probe 1 ever pays for probe 2's scope at all.
 */
@BenchmarkMode( Mode.AverageTime )
@OutputTimeUnit( TimeUnit.NANOSECONDS )
@State( Scope.Benchmark )
public class CascadeBench {

	/** Declared parameter count. 0 is {@code getZac()}; 5 is the average UDF; 13 is Wheels' median. */
	@Param( { "0", "5", "13" } )
	int declared;

	Key[] declaredKeys;
	Key localKey;
	Key undeclaredKey;

	/** Built once per trial: what the eager path hands the call body, and the source the lazy path copies from. */
	KeyValueArrHashed eagerArgs;
	/** Variant B's scope: every declared name still present (so the struct looks the same) but only passed ones real. */
	KeyValueArrHashed skipArgs;
	KeyValueArrHashed localScope;
	KeyValueArrHashed variablesScope;

	/**
	 * Per-thread: the lazy modes mutate their {@code argument} field on first probe, so they cannot live on the
	 * benchmark-scoped instance — that is the {@code Scope.Benchmark} mistake the README already documents.
	 */
	@State( Scope.Thread )
	public static class Scratch {
		Cascade eager;
		Cascade lazy;
		Cascade skip;

		@Setup( org.openjdk.jmh.annotations.Level.Trial )
		public void setup( CascadeBench b ) {
			eager = new Cascade( b.localScope, b.eagerArgs, b.variablesScope, b.declaredKeys, Cascade.ArgMode.EAGER );
			lazy = new Cascade( b.localScope, null, b.variablesScope, b.declaredKeys, Cascade.ArgMode.LAZY_CREATE );
			skip = new Cascade( b.localScope, b.skipArgs, b.variablesScope, b.declaredKeys, Cascade.ArgMode.SKIP_NULL );
		}
	}

	@Setup( org.openjdk.jmh.annotations.Level.Trial )
	public void fill() {
		int n = Math.max( declared, 1 );
		declaredKeys = new Key[ declared ];
		for ( int i = 0; i < declared; i++ )
			declaredKeys[ i ] = new Key( "arg" + ( i + 1 ) );
		localKey = new Key( "localOnly" );
		undeclaredKey = new Key( "notAnArgument" );

		// the scope defineArguments builds: every declared name present, unpassed ones at Argument.NULL
		eagerArgs = KeyValueArrHashed.fill( declaredKeys, Cascade.NULL );
		// SKIP_NULL differs from EAGER only in that unpassed names are not stored, which is a shorter fill of the
		// same capacity - not a smaller allocation.
		// hitArgument* probes declaredKeys[ 0 ], so SKIP_NULL has to hold that one or it measures a miss instead of a
		// hit. Everything after it stays unpassed, which is the shape the variant is about.
		skipArgs = new KeyValueArrHashed( SizingBench.shippedCapacity( declared ) );
		if ( declared > 0 ) skipArgs.putBlind( declaredKeys[ 0 ], Cascade.NULL );

		// prove the probe can miss: local holds one key that is not a parameter, variables one that is neither
		localScope = new KeyValueArrHashed( SizingBench.shippedCapacity( n ) );
		localScope.putBlind( localKey, 1 );
		variablesScope = new KeyValueArrHashed( SizingBench.shippedCapacity( n ) );
		variablesScope.putBlind( undeclaredKey, 2 );
	}

	// ---- probe 1 hits: does anything ever reach the argument scope? ----
	//
	// This is the mode that decides lazy: if a read is answered by local, an eager scope paid for nothing and a lazy
	// one never built it. The gap here is the upper bound on variant A's win.

	@Benchmark
	public void hitLocal( Scratch s, Blackhole bh ) {
		bh.consume( s.eager.get( localKey ) );
	}

	@Benchmark
	public void hitLocalLazy( Scratch s, Blackhole bh ) {
		bh.consume( s.lazy.get( localKey ) );
	}

	// ---- probe 2 hits: the scope has to be found either way ----

	@Benchmark
	public void hitArgument( Scratch s, Blackhole bh ) {
		bh.consume( s.eager.get( declaredKeys[ 0 ] ) );
	}

	/** First call materialises, every later one pays the null check. Steady state is what this measures. */
	@Benchmark
	public void hitArgumentLazy( Scratch s, Blackhole bh ) {
		bh.consume( s.lazy.get( declaredKeys[ 0 ] ) );
	}

	/** Variant B: the key was passed, so it is really in the holder. */
	@Benchmark
	public void hitArgumentSkipNull( Scratch s, Blackhole bh ) {
		bh.consume( s.skip.get( declaredKeys[ 0 ] ) );
	}

	// ---- a full miss: the walk to the end ----
	//
	// undeclaredKey is in variables and in neither local nor arguments, so this is the worst case: three probes and
	// the one place a lazy scope has definitely been built by the time the read finishes.

	@Benchmark
	public void missToVariables( Scratch s, Blackhole bh ) {
		bh.consume( s.eager.get( undeclaredKey ) );
	}

	@Benchmark
	public void missToVariablesLazy( Scratch s, Blackhole bh ) {
		bh.consume( s.lazy.get( undeclaredKey ) );
	}

	@Benchmark
	public void missToVariablesSkipNull( Scratch s, Blackhole bh ) {
		bh.consume( s.skip.get( undeclaredKey ) );
	}

	// ---- the call itself: build the scope, do not read it ----
	//
	// The control. If a call never reads an argument, eager paid the allocation for nothing and this is the saving
	// lazy buys. Read against hitArgumentLazy to see what the check costs on the calls that do read.

	@Benchmark
	public void callNoRead( Blackhole bh ) {
		bh.consume( KeyValueArrHashed.fill( declaredKeys, Cascade.NULL ) );
	}

	@Benchmark
	public void callNoReadLazy( Blackhole bh ) {
		// nothing built - the whole of variant A's win, and the reason it is only a win if nothing reads
		bh.consume( 0 );
	}
}
