package bench;

/**
 * The three-probe cascade a plain UDF body resolves an unscoped name through, copied from
 * {@code UndefinedImpl.get(PageContext, Key)}.
 * <p>
 * The real method walks ten probes, but six of them are gated behind conditions that never hold in a UDF body:
 * closure captures need a {@code ClosureScope}, query columns need an active {@code qryStack}, and the two thread
 * probes need {@code pc.hasFamily()}. What is left, in the order the real code runs them, is:
 * <ol>
 * <li>{@code local} — runs <b>before</b> arguments, which is why a local can shadow an argument</li>
 * <li>{@code arguments.getFunctionArgument} — the probe under test</li>
 * <li>{@code variables} — the component scope, and the fall-through target for {@link ArgMode#SKIP_NULL}</li>
 * </ol>
 * <p>
 * <b>This models my reading of the cascade, not Lucee's measured behaviour.</b> It exists to compare three ways of
 * answering probe 2 against each other on the same walk; it does not produce a number that can be quoted as "what a
 * cascade costs in Lucee". The scope implementations behind the probes are also stand-ins — a real {@code variables}
 * is a {@code ComponentScope} over a component's {@code _data}, not a holder.
 */
public final class Cascade {

	/** The absent marker, mirroring {@code CollectionUtil.NULL}: a real null value must not read as "not found". */
	static final Object NULL = new Object();

	/** How probe 2 answers. These are the two variants under test plus today's shipped behaviour. */
	public enum ArgMode {
		/** Today: the scope is always built and always populated, so a probe is a holder get. */
		EAGER,
		/** Variant A: the scope is not built until something reads it. Probe 2 is a null check until first hit. */
		LAZY_CREATE,
		/** Variant B: unpassed parameters are not stored, so a miss falls through to {@code variables}. */
		SKIP_NULL
	}

	private final KeyValueArrHashed local;
	private KeyValueArrHashed argument;
	private final KeyValueArrHashed variables;
	private final ArgMode mode;
	/** The declared parameter names, for LAZY_CREATE and SKIP_NULL to answer from. */
	private final Key[] declared;

	public Cascade( KeyValueArrHashed local, KeyValueArrHashed argument, KeyValueArrHashed variables, Key[] declared, ArgMode mode ) {
		this.local = local;
		this.variables = variables;
		this.declared = declared;
		this.mode = mode;
		// Only LAZY_CREATE starts without a scope. SKIP_NULL still has one - it just holds fewer keys - so nulling it
		// there would be a different optimisation wearing the same name.
		this.argument = ( mode == ArgMode.LAZY_CREATE ) ? null : argument;
	}

	public Object get( Key key ) {
		Object rtn = local.get( key );
		if ( rtn != KeyValueArrHashed.NOT_FOUND ) return rtn;

		rtn = argumentValue( key );
		if ( rtn != NULL ) return rtn;

		// A declared-but-unpassed parameter stops the walk here: arguments answers null and the cascade does not
		// continue. Only an *undeclared* name falls through, which is what today's eager scope does too - it holds
		// Argument.NULL for every declared parameter, so a declared name never reaches variables either.
		if ( isDeclared( key ) ) return NULL;

		rtn = variables.get( key );
		if ( rtn != KeyValueArrHashed.NOT_FOUND ) return rtn;

		return NULL;
	}

	/**
	 * Probe 2. The three modes differ only here, which is the point: everything else about the walk is identical, so
	 * the cell delta is the variant and not a different lookup.
	 */
	private Object argumentValue( Key key ) {
		switch ( mode ) {
		case EAGER:
			Object v = argument.get( key );
			return v == KeyValueArrHashed.NOT_FOUND ? NULL : v;

		case LAZY_CREATE:
			// first probe that needs it builds it, which is where the eager scope was needed all along. A read that
			// local answers never reaches here, so a scope whose arguments are all shadowed is never built at all.
			if ( argument == null ) materialise( KeyValueArrHashed.fill( declared, NULL ) );
			v = argument.get( key );
			return v == KeyValueArrHashed.NOT_FOUND ? NULL : v;
		case SKIP_NULL:
			// only what was passed is stored; whether an unpassed declared name falls through is decided by the
			// caller's walk (see get), not here.
			v = argument.get( key );
			return v == KeyValueArrHashed.NOT_FOUND ? NULL : v;
		default:
			throw new IllegalStateException( mode.name() );
		}
	}

	private void materialise( KeyValueArrHashed built ) {
		if ( argument == null ) argument = built;
	}
	/** @return whether the argument scope has been built; always true for EAGER and SKIP_NULL, which start with one */
	boolean hasArgumentScope() {
		return argument != null;
	}


	private boolean isDeclared( Key key ) {
		for ( int i = 0; i < declared.length; i++ ) {
			if ( declared[ i ] == key ) return true;
		}
		return false;
	}

	ArgMode mode() {
		return mode;
	}
}
