# The shape matrix — one op, every storage shape, at every size that matters

**Status: design. The capture exists — the numbers are in [RESULTS.md](RESULTS.md).** This file specifies the four tables —
`get` hit, `get` miss, `put` overwrite, `put` append — that price **one operation against a populated target** across every
storage shape a scope can have. Read this for *why* each column and row exists; read `RESULTS.md` for what they measured.

Companion to [README.md](README.md). Results: [RESULTS.md](RESULTS.md).

## Why this exists, and what the existing captures cannot answer

Every table in the README answers a *different* question from this one, and each one hides a column or a row that this
matrix needs:

| existing capture | what it measures | what it leaves out |
| --- | --- | --- |
| `shapes-get.txt` / `shapes-put.txt` | one hit against a prefilled target, holder vs the three maps | **no unbound holder.** `ScanBench` calls `bind()` in `@Setup`, so every populated holder cell is the published arm |
| `n-series-quick.txt` | one hit and one overwrite, bound and unbound | **no baselines.** Four holder cells, no map beside them, so a cost has no comparison |
| `shapes-empty.txt` (2026-11-29) | one op against an **empty** target | empty only, and the write cells advance the key per op so they do not stay empty |
| `shapes-miss.txt` (2026-11-29) | one miss against a prefilled target | same omission as `shapes-get`: bound only, and the map arms double-probe (below) |
| `phase6.txt`, `SizingBench.putScan`/`putBlind` | an n-iteration **fill** built inside the op (fill = build a target and put n pairs into it) | end-to-end, not per-op; it averages the scan over the fill |

**Two of these gaps are load-bearing.** A populated **unbound** holder read has never been measured at all — the only
unbound cell in the jar is `missBare`, on an empty holder, which reads 1.76 ns because there is nothing to do. So the price
of publication on a *working* read has never been observed; it has only been inferred from the empty case (0.9 ns) and
from the n-series difference (2.1 ns), which are two different holders measured two different ways.

And no capture has ever put **bare `HashMap`** or **bare `LinkedHashMap`** beside the holder, so "the monitor costs 16 ns"
has never been separated from "a hash probe costs N ns". Without that column, a reader cannot tell which half of a
`Collections.synchronizedMap` number is the wrapper.

## The columns

| # | column | what it is | why it is in the matrix | scope candidate? |
| --: | --- | --- | --- | --- |
| 1 | **holder — bound** | `KeyValueArrHashed` after `bind()` | the steady state of a shared scope: seqlock read, `lock()` + epoch on write | yes |
| 2 | **holder — unbound** | the same class, never bound | the shape during the call, before publication. **Never measured populated** | yes |
| 3 | **`HashMap`** | bare `java.util.HashMap` | the hash+probe floor with no wrapper. Separates the monitor from the hash | no — control |
| 4 | **`HashMap` sync** | `Collections.synchronizedMap(HashMap)` | what `local` binds into today (`StructImpl.TYPE_REGULAR`) | yes, today |
| 5 | **`LinkedHashMap`** | bare `java.util.LinkedHashMap` | the ordered control. Tells you what the linked list costs on top of the hash | no — control |
| 6 | **`LinkedHashMap` sync** | `Collections.synchronizedMap(LinkedHashMap)` | what `arguments` binds into today (`ArgumentImpl` → `TYPE_KV_LINKED` → `sync()`) | yes, today |
| 7 | **CHM** | `ConcurrentHashMapNullSupport` | the concurrent alternative, no wrapper. `lucee.scope.kvbackend`'s other arm | yes, alternative |
| 8 | **holder — bound, distinct `Key`** | same as 1, but the lookup key is a fresh instance carrying the same `h64` | prices key provenance: tier 1 (`this == other`) vs tier 2/3 (`h64`, then `equals`). The shape a scope has past `lucee.cache.variableKeys` | yes |

**Column 8 is optional and could be dropped for a 7-column grid.** Everything else is required: without 3 and 5 the map
arms cannot be read, and without 2 the whole publication question is unanswerable.

### The trap in the map columns, and it must be fixed first

`MapArr.get` today is:

```java
Object get( Key key ) {
    if ( map != null ) return map.containsKey( key ) ? map.get( key ) : NOT_FOUND;
    ...
}
```

**Two probes per lookup** — `containsKey`, then `get` — because `MapArr` uses `null` to mean "present with a null value" the
way the holder's `data[]` does. A real `HashMap.get` is one probe. As it stands the map arms are charged an extra
`hashCode` + bucket walk on every op, which is a one-sided penalty of a couple of ns that is the same size as several of
the differences the matrix is supposed to resolve.

**Fix before capture:** give `MapArr` a single-probe `get` for the benchmark path (use a `NOT_FOUND` sentinel, which the
holder already has, instead of `null`-as-present). The correctness gate covers `null` values, so the sentinel has to be
introduced in both places at once.

## The rows

`n ∈ { 5, 6, 8, 10, 13, 20, 30, 50 }` — **eight rows, starting at 5.**

| row | why it is here |
| --: | --- |
| 5 | average CFML UDF signature (~5.5) — the dominant shape real CFML code produces |
| 6 | the row where a key/hash template starts to pay off against a plain fill |
| 8 | the `ArgumentImpl` floor: `ArgumentImpl.java:95` is `max( ARGUMENT_MIN_CAPACITY /* 8 */, … )`, so 8 is the smallest target any shipped argument scope can be |
| 10 | `templateCopy` is decisively ahead by here (−41% vs `putScan`). The last row before the shipped formula's first real step, `hint + 7` rounding up to 16 |
| 13 | the measured win point, and Wheels' median declared count (32 shipped slots) |
| 20 | the last row before the crossover: `shapes-get` puts `CHM` ahead of the holder from n=30 |
| 30 | `cgi`'s lower bound, and the first captured row where the holder loses a hit to CHM |
| 50 | Preside's ceiling (64 shipped slots), and the top of every real scope |

**Why not below 5.** A one-op cell carries ~1.5–2 ns of fixed harness cost, and `setValueAtOnly` — a floor cell that
behaves — is **1.65 ns total**. Every one-op cell in this testbed has been retired once for exactly this: the fixed cost
is the same size as the differences being measured. **At n=1–4 a populated holder read is a field load and a branch**, so
the cells would report three near-identical numbers separated by harness, and a table gives them equal weight with rows
that mean something. Start at 5; if 5 turns out to be noise-dominated too, say so in the capture rather than dropping the
row silently.

**Two rows the earlier sweep had that this one does not:** 4 (below the noise floor), and 64 / 128 / 256 / 500 / 1000
already captured in `shapes-get.txt` / `shapes-put.txt` and outside the scope population census. Keep them in the sweep
for the record; they are not the decision.

## The four tables

Each cell is **one operation**. Nothing is built inside the op, nothing is filled, nothing is looped. The target is
populated once in `@Setup` and read or written once per invocation.

| table | op | key | target |
| --- | --- | --- | --- |
| **T1 — get, hit** | `get( key )` | present | n pairs |
| **T2 — get, miss** | `get( key )` | absent | n pairs |
| **T3 — put, overwrite** | `put( key, v )` | present | n pairs |
| **T4 — put, append** | `put( key, v )` | absent | n pairs before the op |

**T3 and T4 are not "put hit/miss" and the naming matters.** A write has no miss: an absent key becomes an append, which
grows the target. So a "put miss" is really *append*, and it is a different cell shape from an overwrite:

- **T3** writes a key that is already there. It pays the duplicate scan and the store, never grows. This is what every
  existing `put*` cell in the testbed measures, so T3 is the one that can be compared against `shapes-put.txt`.
- **T4** writes a key that is not there. It pays the scan, the append and — once the target hits capacity — a `grow()`.
  Its cost therefore depends on how full the target is, which is a **fifth axis** nobody has controlled for.

### T4 needs a construction that keeps the target at n

The existing `putEmpty*` / `putBare` cells advance the key per op (`hitKeys[ cursor++ % size ]`), so the target fills up to
`size` and then keeps taking new keys forever. By n=256 the cell is measuring a 256-key holder, not the configured target.
**That is the defect that made the 2026-11-29 "empty write" numbers unusable.**

T4 must therefore be one of two shapes, and the capture must say which:

- **T4a — fixed absent keys, no growth.** Preallocate `n` absent keys plus enough capacity that no `grow()` occurs, and
  write them round-robin. Saturation is bounded and the target stays at `n`. Costs: it measures the append without the
  resize, and the target's *slots* do become `2n`, so the scan on a later duplicate check sees more.
- **T4b — append until full, then reset.** Reset the target when it reaches capacity. Costs: `reset()` lands inside the
  measurement, and `reset()` is ~6 ns on its own (`resetOnly`), which is again the same size as the effect.

**Recommendation: T4a, with the capacity stated in the capture.** The `grow()` path is already priced by
`SizingBench.growUnpublished` / `growBound` (`growth.txt`), so T4 does not need to re-measure it — it needs to not include
it.

## What has to change in the harness

The four tables are 8 columns × 8 rows × 4 shapes = **256 cells**, which is the largest sweep in this testbed and needs
design discipline, not a bigger `-p` list. Concretely:

1. **A new benchmark class, not more cells on `ScanBench`.** `ScanBench` binds its holder in `@Setup` and has no bare-map
   arms; adding eight columns and an unbound holder to it would make one class answer two questions. Call it `ShapeBench`.
2. **One `@State( Scope.Thread )` per column that is written.** Every `put` cell mutates its target, so its holder or map
   lives on the per-thread state — a shared one was a real bug here (`cursor` cost 10 ns/op as a `Scope.Benchmark` field;
   see README, Process notes).
3. **`opsPerInvocation` above 1 for the small rows.** At n=5 a single bounded op is 2–10 ns, which is harness-sized. Bump
   `@OperationsPerInvocation` so the measured block is ≥100 ns and the harness cost is amortised to under 2%. This does not
   rescue rows below 5, but it makes row 5 real. **Record `opsPerInvocation` in the capture** — without it the numbers are
   not comparable to the one-op captures already in `test-output/`.
4. **The `MapArr` single-probe fix above**, before anything runs.
5. **`bench.Machine` and the JIT log first**, per the README's pre-flight. A capture with no vector line cannot be re-read.
6. **`verify.bat` first.** 20/20 today; if the `MapArr` change touches `null`-as-present semantics, the gate is what proves
   the fast `get` still answers the same.

### Harness cost that must be subtracted or stated

Every one of these tables inherits the same fixed per-op cost, and it is not small relative to the small rows:

| floor | ns/op | where it comes from |
| --- | --: | --- |
| `setValueAtOnly` | 1.65 | one array store + harness — the smallest cell that behaves in this testbed |
| `missBare` (empty holder) | 1.76 | volatile load + branch not taken + harness |
| `resetOnly` | 6.3 | `reset()` + harness |

So a reported 3 ns at n=5 is roughly "1.7 ns of harness and 1.3 ns of work". **The matrix should carry the empty-holder
`missBare` figure in every capture as the floor line**, exactly the way `resetOnly` anchors the per-put cells.

## The shapes that matter beyond the four tables

Deliberately excluded, so that their absence is a decision and not an oversight:

- **Empty target.** Already captured (`shapes-empty.txt` for reads; the write half is being redone). It needs no `n` axis,
  which is why it does not fit a matrix.
- **`local`'s shape.** `local` is `TYPE_REGULAR` — that is column 4, so it is covered as a column rather than a table.
- **A converted / map-backed holder.** Once `convert()` fires, the holder answers through `MapBackend` and the question
  becomes "which map", which the map columns already answer.
- **Positional read (`getAt`) and `keys()`.** `arguments[ n ]` is idiomatic CFML and the map path cannot do it cheaply,
  but it is a different op. It belongs beside this matrix, not in it.
- **Ordered-ness.** `arguments` is `TYPE_KV_LINKED`. Nothing here measures order preservation, and nothing here should —
  that is `test/general/ScopeOrdering.cfc`.

## What the matrix is expected to show, stated in advance

Written down before the capture so a surprise is recognisable as a surprise:

1. **The unbound holder wins its rows.** `put` on an unbound holder should beat every map column up to n≈50 — it is three
   array stores after a scan, with no CAS, no fence and no wrapper.
2. **The bound holder loses the write rows outright**, at every n. `shapes-put.txt` already says so (23.2 vs 16.5 at n=13),
   and the mechanism is publication, not scan. If the unbound column does *not* beat every map here, the publication cost
   is larger than the ~16 ns currently claimed and that matters more than the table does.
3. **Bare maps beat their `sync` twins by roughly the monitor**, on every op, at every n. That is the column the matrix
   exists to add, and it is what makes "the monitor costs 16 ns" a measurement rather than an assertion.
4. **CHM beats the holder on both `get` rows from n≈20–30.** Flat ~9 ns, because a hash probe does not care how many
   entries there are.
5. **Column 8 (distinct `Key`) moves little at these sizes.** The earlier provenance smoke showed a ~2–3% gap at 13–50 keys because
   `matchMask` does the finding and `equals` only runs on a mask hit. If it *does* move, the model's `Key.equals` (which
   short-circuits on `h64`) is under-pricing real `KeyImpl` (which walks `ucKey`) and the model needs a note, not the
   conclusion a change.

**If (1) fails, the rest of the table is a footnote.** The unbound write path is the whole claim: an unpopulated,
unpublished scope is where every construction win lives, and if it does not beat a `HashMap` there is nothing to land.

## Results

*Measured — see [RESULTS.md](RESULTS.md) for the four tables, the provenance, and what they decide. Kept out of this file so
the design and the capture can be read and corrected independently.*

## Commands (as built — `bench.ShapeBench`)

```sh
# pre-flight, per README
./verify.bat
java -cp target/benchmarks.jar bench.Machine

# the matrix, once ShapeBench exists
java -jar target/benchmarks.jar "ShapeBench\.(getHit|getMiss|putOverwrite|putAppend)" \
	-p size=5,6,8,10,13,20,30,50 \
	-f 2 -wi 3 -i 5 -w 500ms -r 500ms \
	> test-output/shape-matrix.txt
```

`-f 2` minimum: this is the capture that decides a land order, and `-f 1` bars in this testbed have reached ±87 ns.
