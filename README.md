# keyvalue-holder-spike

Model of `KeyValueHolder` — a scope publishing its own `[key, value]` array instead of migrating into a `LinkedHashMap` and wrapping it, so `setBind( true )` becomes a flag flip. Companion to the spec `lucee-projects/runtime/scope-pool/bindable-scopes-without-conversion.md`. Plain Java, no Lucee dependency: this isolates the data structure, the same way `../array-sync-reads` isolated `ArrayImpl` for LDEV-6811.

The model follows the **shipped 9.0 holder and `KeyImpl`**, not the older spike: a parallel `long[] hashes` written before the pair store and scanned branch-free, seqlock read with an epoch re-check after the acquire loads (`ArrayImpl.java:166-177`), `VarHandle.storeStoreFence()` after going odd (`:585-586`), growth that swaps the arrays inside the same `Holder` while unpublished and publishes a new one once bound (`KeyValueHolder.resize`), an instance growth floor (`capacity`, or 8 for a lazy start), lazy writer lock (`:120-124`), and a `Key` that caches its hash instead of recomputing one per lookup. The post-port fixes — the `fill()` fence and the middle-shift discipline — are what the 2026-10-30 ARM runs caught, so they are carried here from the start.

## Differences from `ArrayImpl`

| ArrayImpl | KeyValueArrHashed | Why |
| --- | --- | --- |
| one element per slot | `[key, value]` pair per slot, stride 2 | scopes store pairs |
| `head` / `end` packed into one `long` | `volatile int count`, no packing | `head` is always 0 |
| tombstones on removal | **compaction** — shift live pairs left, shrink `count` | `ArgumentImpl.getE(int)` (`:420-426`) indexes positions directly, so gaps would return the wrong argument |
| epoch bump on reusing a tombstoned slot | epoch bump on in-place update and on delete | no slot reuse |
| `sync` flag | `published` flag | `setBind( true )` is the flip |

## Layout

- `src/main/java/bench/KeyValueArrHashed.java`: the model — holder with `Object[] data` + parallel `long[] hashes`, epoch, instance growth floor, lazy writer lock, compaction delete, 0-based positional reads (`getAt`, `getAtKey`, `getAtPair`) answering `NOT_FOUND` past the end, `resize` swapping arrays in place while unpublished, `ensureCapacity`, conversion publishing a new holder, `reset` clearing `count`, `epoch`, `published` and the lock fields without reallocating. The pre-hash `String` model is gone; the shipped holder hashes, so the spike models the shipped holder and nothing else.
- `src/main/java/bench/Key.java`: stand-in for `KeyImpl` — `h64` computed once at construction with the same Wang-Stewart hash, `equals` comparing `h64`, `hashCode()` the upper-string hash. Benchmarks preallocate keys outside the measured op, which is what a compiled page does with its static `keys[]` array.
- `src/main/java/bench/MapArr.java`: today's bind path in three shapes — `LINKED` (synchronized `LinkedHashMap`, what `arguments` does), `REGULAR` (synchronized `HashMap`, what `local` does) and `CHM` (the concurrent map, no wrapper).
- `src/main/java/bench/Verify.java`: correctness gate, run first.
- `BindBench` / `ReadBench` / `DeleteBench` / `ScanBench` / `FootprintBench` / `SizingBench`: the cells.
- `jcstress/src/main/java/bench/KeyValueStress.java`: pair publication, in-place update, delete vs positional read, an iterator pair step vs delete, growth, conversion, reset vs read, plus an arbiter on key order.
## Cells

| Cell | Question |
| --- | --- |
| `BindBench.bindFlag` vs `bindConvertAndWrap` | the whole claimed win, in isolation: a flag flip vs migrating pairs + wrapping. Sizes 1 / 5 / 13 / 30 / 50 |
| `ReadBench.get{Plain,Bound,Wrapped,Regular,Chm}` | must the unbound shape stay at parity with today, and does the seqlock beat the monitor? |
| `ReadBench.getAt{...}` / `keys{...}` | positional read and `structKeyArray()` — 0-based, `NOT_FOUND` past the end, as the holder is; the map path walks `keySet()`, the array path indexes directly |
| `ReadBench.readHeavy{...}Contended`, `getBoundContended` | 16 threads — the lazy-lock inflation case |
| `ScanBench` hit/miss vs `linked` / `regular` / `chm` | where the holder stops beating each shape a bound scope migrates into. Sizes 13 / 30 / 50 / 64 / 128 / 256 |
| `SizingBench.getSameInstance` vs `getDistinctInstance` | key provenance: a compiled page hands back the same `Key` instance, a key-cache miss hands back a different one with the same `h64` |
| `SizingBench.presizeExact` / `presizeFloor16` / `lazyStart` / `constructEmpty` | the initial-capacity question, including the growth copies a lazy start pays. Occupancy 0 / 1 / 3 / 8 / 13 / 15 / 50 |
| `SizingBench.growUnpublished` vs `growBound` | the resize allocation: an unpublished growth swaps arrays inside the same `Holder` (2 arrays), a published one publishes a new snapshot (`Holder` + 2 arrays) |
| `SizingBench.ensureCapacityOnPooled` | the pool-borrow path: `reset()` then raise capacity — the grow-only ratchet, which is why reset should shrink |
| `IteratorBench.entryHolder` vs `entryLinked` vs `keysArray` | the walk a bound scope hands to `for-in` / `structEach`: one reused `Entry`, one validated `getAtPair` per step. The bar is `LinkedHashMap`, which hands back the live `Node` and allocates nothing |
| `SizingBench.resetThenFill` vs `freshThenFill` | pool reuse vs a fresh scope |
| `SizingBench.putScan` vs `putBlind` vs `putBlindToggled` vs `putBlindOnPooled` | phase 6 gate: does removing the duplicate scan pay, and does a `setPutBlind` flag cost more than the scan saves? |
| `SizingBench.templateCopy` vs `templateCopyLinked` | phase 6 item 5: a template of prebuilt keys/hashes copied per call, on the holder arm and on a `LinkedHashMap` arm |
| `SizingBench.putBlindOnly` / `putScanOnly` / `resetOnly` / `setValueAtOnly` | the per-put probe — **tried, and retired**: one-op cells cannot resolve sub-ns work because the fixed per-op cost is larger than the difference. Kept for the `resetOnly` floor and the negative result |
| `FootprintBench` holder / linked / regular / chm | bytes per struct, which gates defaulting small structs to `TYPE_KV` |
| `DeleteBench.removeBound` vs `removeWrapped` | the cost this design *adds*: compaction. Sizes × delete index 1 / 13 / 50 |
Sizes are chosen from the census: Wheels clusters at 13-15 args, Preside goes up to 50. The 30-50 axis is the threshold question — whether a concurrent linear scan costs more than the monitor it removes.

## Commands

`verify.bat` first, then one run at a time and nothing else on the host while it runs.

```bat
verify.bat
run.bat bind BindBench
run.bat read-t1 ReadBench -t 1
run.bat read-t16 ReadBench
run.bat delete DeleteBench
run.bat growth SizingBench -f 2 -i 2
run.bat iterator IteratorBench -f 2 -i 2
jcstress/jcstress.bat stress-x86
jcstress/jcstress.bat stress-novalidate -Dkv.novalidate=true
```

Negative control: `-Dkv.novalidate=true` drops the epoch re-validation on reads, so a clean run proves the validation is doing the work rather than the model being trivially safe.

JMH runs 10 s per iteration by default, so a full grid is minutes, not seconds: 12 combos x 3 iterations is ~6 min. A quick cell needs `-wi 1 -i 1` and trimmed `-p`, not just `-f 1`.

`jcstress.bat` fails visibly when the run matched no tests or reported no results — an empty run must not read as success.

## jcstress shapes

| Test | What it must never show |
| --- | --- |
| `AppendPublishVsGet` | a key visible with a stale or null value (half-written pair) |
| `UpdateVsGet` | null on an in-place value update |
| `DeleteShiftVsPositional` | null at position 2 mid-shift |
| `GrowthVsGet` | a half-copied array after growth publishes a new holder |
| `ConvertVsGet` | null, absent or an error — the old array is never cleared, so either side must answer |
| `DeleteThenKeysArbiter` | key order other than `k1,k3` after a delete races a positional read |
| `IteratorPairVsDelete` | a shifted key paired with an unshifted value — `getAtPair` must read both slots inside one epoch window |
| `ResetVsGet` | a null value under a count that still advertises it. **Currently observed** at 0.19-3.13% on x86, which is the unguarded `reset()` on a published holder: the guard lives in `ScopeFactory.recycle`'s `isBind()`, not in `reset()` |

ARM runs go on GitHub's `ubuntu-24.04-arm` and `ubuntu-24.04` runners, the same way `zspitzer/deque-arm-jcstress` (run `41080930161`) did. x86 never reorders stores, so a fence bug is only visible on ARM — per the LDEV-6811 lesson (`runtime/concurrency/LDEV-6811-arrayimpl-deque-port.md:174`): a new writer goes into the model and gets an ARM run before it goes into Lucee.

## Results

Nothing shipped-measured yet. (Phase 6 cells were added 2026-11-28 — see the gate table below.) Partial smoke on the rewritten model (`smoke-jcs`, `-f 1 -fsm 1 -iters 5`, 2026-11-27): every arm 0% on forbidden outcomes except `ResetVsGet`, which showed `null` at 0.19-3.13% across all 14 forks. `IteratorPairVsDelete` failed pre-test with `NotSerializableException: bench.Key` — the reader stored a `Key` instance in `LL_Result`; it now records the key name, so pair atomicity is still unmeasured. A sanity run across all 11 arms returns RC=0 with no pre-test errors, so the suite is structurally sound.

### Iterator reuse (`iterator.txt`, 2026-11-27, `-f 2 -i 2`, Java 21)

| Size | `entryHolder` | `entryLinked` | `keysArray` | holder B/op | linked B/op | keys B/op |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2.21 ns/op | 1.46 | 4.88 | ~0 | ~0 | 24 |
| 8 | 13.29 | 10.05 | 11.49 | ~0 | ~0 | 48 |
| 13 | 18.97 | 16.71 | 16.34 | ~0 | ~0 | 72 |
| 50 | 75.27 | 62.04 | 53.60 | ~0 | ~0 | 216 |

The reused `Entry` allocates nothing at every size (`gc.count` ~ 0), which is the LinkedHashMap parity bar met — `entryLinked` hands back the live `Node` and also allocates nothing. The holder walks 1.21-1.52x slower than the linked map, which is the epoch re-validation per step; it costs less than `keysArray` allocates, and `keysArray` is slower than the holder at 1 and 8 while paying 24-216 B/op for the key array.

### Phase 6 gate (`phase6.txt`, 2026-11-28, JDK 25.0.5, `-p occupancy=0,1,4,13,50 -f 2 -wi 3 -i 3`)

| occ | `putScan` | `putBlind` | Δ blind | `templateCopy` | Δ template | `templateCopyLinked` |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 0 | 11.5 | 11.4 | 0 | 17.5 | +6.0 | 5.4 |
| 1 | 18.9 | 18.5 | −0.4 | 40.7 | +21.8 | 29.8 |
| 4 | 44.7 | 42.7 | −2.0 | 47.0 | +2.3 | 89.9 |
| 13 | 127.2 | 109.1 | −18.1 (−14%) | 77.1 (−39%) | | 265.1 |
| 50 | 642.1 | 400.9 | −241 (−38%) | 184.1 (−71%) | | 1013.2 |

ns/op, average time. Every cell builds the holder and runs an n-iteration fill **inside** the op, so these are end-to-end, not per-put.

**Read it as directional only.** One problem with this grid, since fixed:

1. **`putBlindToggled` and `putBlindOnPooled` were invalid** — the cell set the flag once and `setEL` cleared it on the first put, so they measured *1 blind + (n−1) scanning*, tracking `putScan` (637/693 at n=50) instead of `putBlind` (401). Re-armed per put and re-run: see the second capture below.
2. **~8 ns per blind append does not make sense — answered.** It is not a per-put figure: it is *end-to-end cost divided by n*, which includes construction (11.4 ns at n=0) and a fixed per-op overhead bigger than the work at low n. `putScan` vs `putBlind` at the same n is the valid comparison, and it already says 0 at n=1, −4.5% at n=4, −14% at n=13, −38% at n=50. The `*Only` probe was built to separate them and could not — see below.

One clean result fell out: `putBlindOnPooled` at n=0/1 (6.3 / 13.7) beats `putBlind` (11.4 / 18.5) — `reset()` beating `new`, which is the pool win on its own.

### Per-put isolation (`putonly2.txt`, 2026-11-28, `-p occupancy=0,13,50 -f 2 -wi 3 -i 3`)

| cell | ns/op | note |
| --- | ---: | --- |
| `setValueAtOnly` | **1.65** | one array store — the floor that behaves |
| `resetOnly` | **6.28** | `reset()` + harness; flat across occupancy, so fixed cost |
| `putScanOnly` | 13.2 | one put with the scan, one-entry holder |
| `putBlindOnly` | 13.5–15.2 | one blind put — indistinguishable from `putScanOnly` |
| `putBlindPooledNoToggle` | 6.3 / 107.7 / 417.2 | occ 0 / 13 / 50 |
| `putBlindOnPooled` (re-armed toggle) | 6.3 / 108.6 / 426.2 | occ 0 / 13 / 50 |

**The `*Only` cells do not work.** `putBlindOnly − resetOnly` ≈ 7 ns for three stores, while `setValueAtOnly` is 1.65 *total*. The fixed per-op cost dominates anything under ~5 ns, so a one-op cell cannot resolve sub-ns differences. **Retired — do not quote as per-put costs.** A methodology limit, not a finding about the holder.

**The real result is the toggle.** `putBlindOnPooled` (426.2) vs `putBlindPooledNoToggle` (417.2) at n=50 = **~2%, ≈0.18 ns/put** — the flag and branch are nearly free, so the toggle survives on cost. The re-armed toggle also halved capture 1's broken cell (426 vs 693), which confirms the original measured 1 blind then 49 scanning.

### Resize allocation (`growth.txt`, same flags)

| Occupancy | `growUnpublished` | `growBound` | delta |
| --- | --- | --- | --- |
| 1 | 15.7 ns/op, 168 B/op | 27.0 ns/op, 168 B/op | +11 ns |
| 8 | 115.0, 328 | 210.4, 360 | +95 ns, +32 B |
| 13 | 194.8, 616 | 351.5, 680 | +157 ns, +64 B |
| 15 | 218.3, 616 | 396.9, 680 | +179 ns, +64 B |
| 50 | 744.4, 2216 | 1313.9, 2344 | +569 ns, +128 B |

A published resize costs ~1.7-1.9x the unpublished one and adds one `Holder` per growth (32 B) on top of the two arrays. That is the argument for growing scopes before they are bound rather than after.

`ensureCapacityOnPooled` tracks `resetThenFill` almost exactly (4.7 / 11.2 / 25.2 / 64.4 / 106 / 132 / 551 ns/op at 0 / 1 / 3 / 8 / 13 / 15 / 50, ~0 B/op) — the pool-borrow ratchet costs the same as filling a reset scope, so the ratchet itself is not the cost, only the grow-only capacity is.

Error bars are wide at 2 forks (`±` up to 32 ns on the holder walk); treat the ratios, not the decimals. The jcstress pair below needs a rerun — the first attempt passed `-m stress` twice and jcstress refused it.

Record tables here when they exist, with the capture tag next to each.
