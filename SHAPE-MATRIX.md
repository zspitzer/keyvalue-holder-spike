# The shape matrix — one op, every storage shape

**Spec for `bench.ShapeBench`.** Design reasoning stays here; numbers live in [RESULTS.md](RESULTS.md), round-by-round provenance in [GATE-MEASUREMENTS.md](GATE-MEASUREMENTS.md), commands in [README.md](README.md).

## What it answers

Every other capture in this testbed hides a column or a row:

| capture | what it measures | what it leaves out |
| --- | --- | --- |
| `shapes-{get,put}.txt` | one hit against a prefilled target | no unbound holder — `ScanBench` binds in `@Setup`, so every populated holder cell is the published arm |
| `n-series-quick.txt` | one hit, one overwrite, bound and unbound | no baselines beside it, so a cost has no comparison |
| `shapes-empty.txt` / `shapes-miss.txt` | empty target / miss | same bound-only omission |
| `phase6.txt`, `SizingBench.putScan` | an n-iteration **fill** built inside the op | end-to-end, not per-op — averages the scan over the build |

`ShapeBench` closes the two gaps that mattered: a populated **unbound** holder read, and **bare** maps beside the holder so "the monitor costs N" can be separated from "a hash probe costs M".

## The columns

| # | column | class | scope candidate |
| --: | --- | --- | --- |
| 1 | **holder — bound** | `KeyValueArrHashed` after `bind()` | yes |
| 2 | **holder — unbound** | same class, never bound — the shape during the call | yes |
| 3 | **`HashMap`** | bare `java.util.HashMap` | no — control |
| 4 | **`HashMap` sync** | `Collections.synchronizedMap(HashMap)` — what `local` binds into | yes |
| 5 | **`LinkedHashMap`** | bare, ordered control | no — control |
| 6 | **`LinkedHashMap` sync** | `Collections.synchronizedMap(LinkedHashMap)` — what `arguments` binds into | yes |
| 7 | **CHM** | `ConcurrentHashMapNullSupport` | built (r36) |

Columns 3 and 5 are controls: without them the map arms can't be read. Column 2 is the whole publication question — nothing else measures a populated unbound read, and only `missBare` (on an *empty* holder) ever did.

**Column 7 is the gap.** `MapArr` has a `CHM` shape and `ScanBench` has a `scanHitChm` cell, but `ShapeBench` has no CHM arm, so CHM has never been measured against a bare or unbound holder. `ConcurrentHashMapNullSupport` is not in scope for this build.
**Column 7 was the gap** and is closed as of round 36. `MapArr` has a `CHM` shape and `ScanBench` had a `scanHitChm` cell, but `ShapeBench` had no CHM arm, so CHM was never measured against a bare or unbound holder. `getHitChm`, `putOverwriteChm` and `deleteChm` are now in the capture cell list; `ConcurrentHashMapNullSupport` is still not in scope for the holder itself.
**Same-`h64` lookup keys are baked in, not a column.** Every `present` / `absent` key in `ShapeBench` is a fresh `Key` carrying the same `h64` as the stored one — a cache eviction hands you a distinct instance, and `equals` only runs on a mask hit either way. The identity tier is priced separately by the `*SameInstance` cells, which read a `Key` the target itself holds.

## The rows

`n ∈ { 5, 8, 13, 30, 50, 100 }` — six rows, all built once in `@Setup` and never grown. The `@Param` default is still `{ 5, 8, 13, 30, 50 }`; `gate.sh` passes `-p size=$SWEEP`, so a capture gets whatever the gate's sweep says. Keep the two in sync or a capture quietly omits a row.
| row | why |
| --: | --- |
| 5 | average CFML UDF signature (~5.5) — the dominant shape real code produces |
| 8 | the `ArgumentImpl` floor (`max( ARGUMENT_MIN_CAPACITY /* 8 */, … )`) |
| 13 | the measured win point, and Wheels' median declared count |
| 30 | `cgi`'s lower bound |
| 50 | Preside's ceiling |
| 100 | above the 64-slot Preside ceiling — the row that separates "the bound read loses" from "it's marginal" |

**Nothing below 5.** A one-op cell carries ~1.5–2 ns of fixed harness cost, and `setValueAtOnly` — a floor cell that behaves — is 1.65 ns total. At n=1–4 a populated holder read is a field load and a branch, so the row would report three near-identical numbers separated by harness and give them equal weight with rows that mean something.

**Nothing above 100 in the matrix.** 128–1000 are captured in `shapes-get.txt` / `shapes-put.txt` and outside the scope census — they're the record, not the decision.

## The three tables it ships

Each cell is **one operation**: nothing built, filled or looped inside the op.

| table | op | key |
| --- | --- | --- |
| `getHit*` | `get( key )` | present |
| `getMiss*` | `get( key )` | absent |
| `putOverwrite*` | `put( key, v )` | present |
| `delete*` | `remove( key )` | present — this gate also sweeps 18, 22, 26 |

## The two design traps, both fixed

- **`MapArr.get` is two probes.** `containsKey( key ) ? map.get( key ) : NOT_FOUND`, because `null` means "present with a null value" the way the holder's `data[]` does. That charges an extra `hashCode` + bucket walk to every map arm — a one-sided penalty the same size as several of the differences the matrix exists to resolve. `ShapeBench` sidesteps it with a `SHARED_NULL` sentinel and a single-probe `map.get`; `MapArr` is left alone so nothing existing moves.
- **A "put miss" is an append, and an append can't be measured at a fixed `n`.** From a `Level.Trial` key pool the pool wraps after `size` ops and the cell silently becomes a second `putOverwrite`; preallocating enough absent keys and capacity instead makes the target's *slots* `2n`, so a later duplicate scan sees a different shape than the one being priced. There is no `putAppend` table, deliberately: the absent-key scan is priced by `getMiss*`, the unpublished append by `SizingBench.putBlind`, growth by `growth.txt`, published write cost by `putOverwriteHolderBound`.

## Not in this matrix, deliberately

- **Empty target** — no `n` axis, so it can't be a row. Captured by `shapes-empty.txt`, the write half being redone.
- **Positional read (`getAt`) and `keys()`** — different ops, belong beside the matrix.
- **Order preservation** — `arguments` is `TYPE_KV_LINKED`; nothing here should measure that. That is `test/general/ScopeOrdering.cfc`.
- **A converted / map-backed holder** — once `convert()` fires the question becomes "which map", which columns 3–6 already answer.
- **`firstKey` / `lastKey`** — implemented on the holder, verified in `Verify.java:450`, **never benchmarked**. The holder answers both from slot 0 and the live tail; a `HashMap` cannot answer them at all, and `LinkedHashMap` has no O(1) eldest. Needs its own gate — see `GATE-MEASUREMENTS.md` round 35 for the pattern to copy.

## Harness floors every cell inherits

| floor | ns/op | where it comes from |
| --- | --: | --- |
| `setValueAtOnly` | 1.65 | one array store + harness — smallest cell that behaves here |
| `missBare` (empty holder) | 1.76 | volatile load + branch not taken + harness |
| `resetOnly` | 6.3 | `reset()` + harness |

So a reported 3 ns at n=5 is roughly 1.7 ns of harness and 1.3 ns of work. `opsPerInvocation` was meant to amortise this on the small rows and **is not implemented** — carry `missBare` as the floor line in every capture instead, and treat n=5 as direction unless the bars say otherwise.

## The reporter

`ci/matrix.awk` turns a capture into the tables. One pass, one awk program, no post-processing step.

| mode | output | where it goes |
| --- | --- | --- |
| `csv` | one row per measurement, raw precision, never rounded, never suppressed | `test-output/ci/<round>/summary.csv` |
| `md` | the tables above, one per op, with an optional `ratios=1` block beside the raw one | the same block, then `run-report` renders it |

The header line is read from the capture itself (`# round=`, `# leg=`, `# jdk=`, `# vector flags=`, `# shards=`), so a table can never mislabel the machine it ran on. A capture with no parseable rows exits 1 instead of printing an empty table.

Two formatting rules, both inherited from `thresholds.awk`:

- **1 decimal on ns.** The second decimal is decoration against a ±0.15 bar; rounding at display time is not the same as rounding at capture time, which is why the CSV keeps raw digits.
- **A delta smaller than the bar is not a result.** `suppress_small=1` replaces those cells with `·`. `straddles` is the only thing the verdict line is allowed to look at.

Allocation is deliberately not reported here. `-prof gc` stays off the grid leg so every grid ratio is a time-only verdict; allocation is captured per-gate (`gate keys`, `gate delete`) and read by hand, because switching the profiler on changes the measured shape. Adding an `alloc_B` column would mean adding the profiler first, and then every old capture stops being comparable.

## Commands

```sh
./verify.bat                                          # 23 assertions — the correctness gate
java -cp target/benchmarks.jar bench.Machine          # host + vector flags before anything else
./ci/gate.sh gate shape                              # get hit, every column
./ci/gate.sh gate miss | overwrite | delete          # the other tables
./ci/gate.sh gate populate                           # build the target from nothing, then fill n
./ci/gate.sh gate populateLazy                       # presized vs lazy start, holder and HashMap
./ci/gate.sh gate refill                             # reset/clear + refill, against the cold build
./ci/gate.sh baseline shape                          # freeze the accepted capture

`-f 3` minimum on a decision capture: `-f 1` bars in this testbed have reached ±87 ns. Absolute ns are host-bound — never quote a laptop figure against a desktop one without re-measuring.
