# keyvalue-holder-spike

Model of `KeyValueHolder` — a scope publishing its own `[key, value]` array instead of migrating into a `LinkedHashMap` and wrapping it, so `setBind( true )` becomes a flag flip. Plain Java, no Lucee dependency: this isolates the data structure, the same way `../array-sync-reads` isolated `ArrayImpl` for LDEV-6811.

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
| `SizingBench.putScan` vs `putBlind` vs `putBlindToggled` vs `putBlindOnPooled` | does removing the duplicate scan pay, and does a `setPutBlind` flag cost more than the scan saves? |
| `SizingBench.templateCopy` | a template of prebuilt keys/hashes copied per call, then values written by slot index |
| `SizingBench.presizedDirectFill` vs `templateCopyLinked` | the **map** control. `presizedDirectFill` is the production shape — a fresh map sized so it never rehashes, filled once, no template. `templateCopyLinked` clones a template map, which nobody does, so it is secondary. Both pay `Key.hashCode()` per entry where the holder pays one cached `long`, so neither is a fair "template" comparison against `templateCopy` |
| `SizingBench.templateCopyWithDistinctKeys` | the template holds its own `Key` instances, so the fill must not consult a key cache. Tracks `templateCopy` if identity is structural |
| `SizingBench.templateCopyWithBuild` | the amortisation question: build the template inside the op, so `templateCopyWithBuild − templateCopy` is the one-time build cost and `B / ( putScan − templateCopy )` is the call count at which caching pays |
| `SizingBench.putBlindOnly` / `putScanOnly` / `resetOnly` / `setValueAtOnly` | the per-put probe — **tried, and retired**: one-op cells cannot resolve sub-ns work because the fixed per-op cost is larger than the difference. Moved to `Scope.Thread` scratch 2026-11-29 and the delta barely moved (13.98 vs 6.58 at n=13), so the shared field was a contributing cause, not the cause. Kept for the `resetOnly` floor and the negative result |
| `FootprintBench` holder / linked / regular / chm | bytes per struct, which gates defaulting small structs to `TYPE_KV` |
| `DeleteBench.removeUnbound` / `removeBound` | **two lanes, two questions.** `removeUnbound` is a never-published holder — the plain-store `compactShifted` shift, which is what `UDFImpl.resolveValues`' drain actually runs. `removeBound` is the synced inline twin (`bind()` ran): epoch + `setRelease`. They differ by a **~16 ns flat fence cost** across all 12 cells. Sizes × delete index 1 / 13 / 50 |
| `DeleteBench.removeWrapped` / `removeWrappedUnbound` | the two controls, and they answer different questions. `removeWrapped` is the bound `LinkedHashMap` — today's `O(1)` unlink, the shipping baseline. `removeWrappedUnbound` is the pre-bind array shape, which **also shifts**; it was added as a like-for-like for `removeUnbound` but is not one, because `MapArr` has no `ARRAYCOPY_TAIL` path and always walks interleaved pairs scalar-ly, so it loses badly above ~13 entries. Read it as "a naive array delete", never as the holder's peer |
| `SizingBench.getHitAtN` / `putHitAtN` / `getHitAtNBound` / `putHitAtNBound` | **one** ordinary op against a holder that already holds n — the only shape that isolates the scan from construction. `putHitAtN` hits, so it pays scan + overwrite and never grows. Bound is per-thread (a bound hit writes the epoch). Sizes 0 / 13 / 50 / 100 / 250 / 500 / 1000. **The `bound`/unbound `put` split is the `setBind` cliff: 22.36 vs 3.50 ns at n=0** |
| `ScanBench.scanHit{Phase2,Linked,Regular,Chm}` / `put{Phase2,Linked,Regular,Chm}` | the **baseline** for the n series: the identical shape (prefilled, one hit) against the holder and the three maps a scope can bind into. `Phase2` = holder, `Linked` = `synchronizedMap(LinkedHashMap)` (the `ArgumentImpl` shape), `Regular` = `synchronizedMap(HashMap)` (`LocalImpl`), `Chm` = `ConcurrentHashMapNullSupport`. Sizes 13 / 30 / 50 / 64 / 128 / 256 / 500 / 1000. **The holder wins reads to n≈256 against the sync maps, ties CHM only at n=13, and loses every write** |

> ## ⚠ The sizing cells hand-mirror a formula that lives in Lucee, and nothing checks it
>
> `SizingBench.shippedCapacity()` copies `ArgumentImpl.java:95`:
>
> ```java
> Math.max( ARGUMENT_MIN_CAPACITY /* 8 */, Integer.highestOneBit( sizeHint + 7 ) << 1 )
> ```
>
> with `lucee.scope.arguments.capacity` (default 16) standing in for a `-1` hint. **This is a copy. If Lucee changes the rule,
> the cells keep measuring the old one and the numbers stay plausible.** It has already happened once: before 2026-11-29 every
> presize and pooled cell sized to the *pair count* (`new KeyValueArrHashed( occupancy )`), which no shipped site does. The
> "exact sizing ties with the scan" conclusion was built on it and had to be withdrawn.
>
> **Deliberately not pinned by a test.** Drift here is expected — changing the sizing implementation is a legitimate thing to
> do. What must not happen is drift that goes unnoticed. So: **record the capacities a capture actually used**, put them next
> to the numbers, and re-read them whenever `ArgumentImpl` changes. A capacity appearing next to a figure is the provenance;
> a figure without one is a number whose formula nobody can reconstruct.
>
> | hint | slots today | who asks for it |
> | ---: | ---: | --- |
> | `-1` | 16 | `new ArgumentImpl()`, nobody knows the signature |
> | `0` | **8** | `function getZac() {}` — a zero-parameter call still allocates 8 slots |
> | `4` | 16 | |
> | `13` | **32** | Wheels' median |
> | `50` | **64** | Preside's ceiling |
>
> `emptyArgScopeShipped` vs `emptyArgScopeLazy` is the one pair that exists *because* of this table: `getZac()` pays for 8 slots
> it never fills, on a pool miss only.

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

### The sweep scripts (`ci/`)

These produce the captures above. They print a self-describing banner (host, JDK, vector flags, fork flags, capacities)
before any number, so a capture can be re-read against a later host or a changed impl.

```sh
ci/jmh-grid.sh quick     # the construction threshold sweep: putScan/putBlind/templateCopy/presize*/emptyArgScope*
ci/jmh-grid.sh full      # same, -f 1 -wi 3 -i 5 -w 500ms -r 500ms. ~9 min
ci/n-series.sh quick     # one put/get against a holder holding n, bound and unbound. occupancy 0..1000
ci/shapes.sh get         # the holder vs CHM / LinkedHashMap sync / HashMap sync, reads
ci/shapes.sh put         # the same, writes
```

`JVM_FLAGS` is honoured by all three: `JVM_FLAGS="-XX:MaxVectorSize=16" ci/jmh-grid.sh full` is the width probe. It works,
but **not on a shared runner** — the 16-byte cap pushed the CI bars from ±2% to ±700%, see the width probe note in Results.

`ci/thresholds.awk` reads a `jmh-grid.sh` capture and prints ratios with error bars, refusing to call a straddling bar a
threshold: `awk -v label="x86/JDK25" -f ci/thresholds.awk grid.txt`. It also echoes the fork flags into the report, so a
width-capped or SuperWord-toggled run cannot be mistaken for a host-default one.

## Pre-flight: what this host is, before any number

A capture with no machine line in it cannot be checked later. Two commands, both run before the first cell, both pasted into the capture file.

```bat
java -cp target/benchmarks.jar bench.Machine
java -Xlog:jit+compilation=debug -jar target/benchmarks.jar -f 1 -wi 1 -i 1 "SizingBench.putScan$" -p occupancy=50
```

### 1. Vector width — `bench.Machine`

Reads `MaxVectorSize` / `UseAVX` / `UseSuperWord` straight out of the running JVM via the HotSpot diagnostics bean, so it reports what C2 will actually emit, not what the CPU's marketing name says. `MaxVectorSize` is already clamped by the hardware at startup, so it is the honest answer to "how wide is a vector here".

```
host: Windows 11 10.0
arch: amd64
jdk: 25.0.5.1
cpus: 8
vector: 512-bit (AVX-512 class), UseAVX=3 (AVX512), MaxVectorSize=64
superword: true
```

**This is why the line exists.** The spec's host caveat assumed a narrow-AVX laptop and concluded the scan was *inflated* here, making the `putBlind` advantage optimistic. Measured, this box is **full AVX-512** — so that inference was backwards, and any conclusion resting on it needs re-reading, not defending.

If `superword: false` or `MaxVectorSize=0`, **stop**. Every fill delta in the run is meaningless: the scan was never vectorised in the first place, so there is nothing for `putBlind` to remove.

### 2. JIT cleanliness — is the payload compiled, and did it stay compiled

`-Xlog:jit+compilation=debug` gives compile level, `made not entrant`, and the reason. Read it for the payload methods, not for the JMH stub.

**What good looks like** — `put` and the benchmark method both reach level 4 and are never retired:

```
bench.KeyValueArrHashed::put (195 bytes)
bench.KeyValueArrHashed::put (195 bytes)          <- level 4, C2
bench.KeyValueArrHashed::put   made not entrant: not used   <- C1 retired by C2, normal
bench.SizingBench::putScan @ 14 (51 bytes) %      <- OSR into the loop
```

**What is noise, not a finding.** The generated `jmhTest` stub churns constantly — `OSR invalidation back branch`, `uncommon trap`, `OSR invalidation of lower level`. That is JMH's measurement loop re-compiling, and it happens on every run including good ones. Do not chase it. Likewise a one-shot `uncommon trap` in `String`, `CharacterData` or `Unsafe` during the first second is startup, not the hot path.

**What fails the run:**

- the payload method stuck at level 1–3, or `made not entrant` on it *during* measurement rather than after;
- `COMPILE SKIPPED` for it;
- more than one `made not entrant` on the payload with a reason other than `not used`.

### 3. `-XX:-UseSuperWord` — the only vectorisation lever Temurin ships

`TraceSuperWord` / `PrintOptoStatistics` are product-build-only and **absent from the Temurin build**, so a direct "did SuperWord vectorise this loop" log is not available. The flag toggle is the substitute: if turning it off changes nothing, either the loop was not vectorised or vectorisation is not what costs here.

Run both arms, only the flag differing:

```bat
java -jar target/benchmarks.jar -f 2 -wi 3 -i 5 "SizingBench.putScan$" -p occupancy=50
java -XX:-UseSuperWord -jar target/benchmarks.jar -f 2 -wi 3 -i 5 "SizingBench.putScan$" -p occupancy=50
```

**Measured 2026-11-29, this host, n=50, `putScan`, `-f 2 -wi 3 -i 5`:**

| JDK | `UseSuperWord` on | off | Δ |
| --- | ---: | ---: | ---: |
| 25.0.5.1+2 | 649.4 ± 35.0 | 643.6 ± 25.9 | noise |
| 27.0.1.0.2+1 | 656.0 ± 49.6 | **613.5 ± 12.4** | off ahead |

**A wash on 25 and off-ahead on 27.** `put` reached C2 in every arm.

That contradicts the **~72%** cost of `-XX:-UseSuperWord` recorded elsewhere, and **the 72% does not reproduce here**, on either JDK, on the widest vector hardware in the program — and it is the number the blind-append threshold is derived from. Until it is re-established on another host (and re-checked on a *hit scan*, which is what it was originally measured on — a fill averages n/2 compares, which may be the whole explanation), the ≤64-key flat curve and the ~n=10 crossover are **unfounded on this evidence**.

### Order of operations

1. `verify.bat` — 15/15, or the numbers are on a broken invariant.
2. `bench.Machine` — record the vector line.
3. JIT log — confirm the payload is C2 and stays there.
4. The cells, piped to `test-output/<tag>.txt`, exit code checked (`set -o pipefail`; don't mask JMH's RC through `tail`).
5. **The capacities the sizing cells used** — `shippedCapacity( hint )` for every `occupancy` in the `-p` list, pasted into the capture next to the numbers. See the box in [Cells](#cells). A capture of `presizeShipped`/`putBlindShipped`/`emptyArgScope*` without this cannot be re-read once `ArgumentImpl` changes, which is the exact mistake the 2026-11-29 correction is about.

## Process notes

- **One holder, one thread.** A `KeyValueArrHashed` mutated inside a `@Benchmark` must live on a `@State( Scope.Thread )` subtype. On a `Scope.Benchmark` instance every field access goes through JMH's synchronized wrapper, and threads contend on the same holder. Both were real bugs here: `cursor` cost **10 ns per get** (10.6 → 0.6 once moved), and the toggle pair's ~2% delta was smaller than the contention it was measured through.
- **`bh.consume()` once, after the loop.** Inside the fill loop it adds ~1.5–2 ns/iter and flattens exactly the curve being measured.
- **`@State( Scope.Benchmark )` for immutable inputs only** — keys, templates, the prebuilt bound holder. Anything written goes in `Scratch`.
- **One-op cells cannot resolve sub-ns work** (`*Only`). Retired; use same-`n` comparisons.
- **A stale `jmh.lock` in `%TEMP%` refuses every run.** JMH treats the file's *existence* as "another instance is running" and aborts with `Another JMH instance might be running. Unable to acquire the JMH lock`. Nothing cleans it up: `verify.bat` runs JMH and can leave one behind, and a killed or crashed run definitely does. The symptom is a run that exits in under a second with no results. Check and clear it before blaming your code:

  ```sh
  ls -la "$TEMP/jmh.lock"    # or C:/Users/<you>/AppData/Local/Temp/jmh.lock
  rm -f "$TEMP/jmh.lock"
  ```

  `ci/gate.sh` passes `-Djmh.ignoreLock=true` throughout — legitimately, because it runs shards concurrently on purpose. **Do not copy that flag into a hand run**: it exists to disable the very guard that stops two JMH instances fighting over one host, and two concurrent grids give numbers neither one earned.
- **Do not drive `run.bat` from Git Bash with multi-value params.** MSYS re-tokenises a batch file's arguments, so `-p size=5,13,30,50` arrives as `size 5 13 30 50` and JMH dies with `Unable to parse parameter string "size"`. Either invoke `java -jar target/benchmarks.jar` directly from bash (quoting every `-p`), or run `run.bat` from `cmd`.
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
| `ConvertVsPut` | a write racing a conversion **being dropped**. `putLocked` returns on `x.map != null` without writing; the arm's assertion is an `@Arbiter` so it only judges the settled state |

**The gap: a walk, not a read.** `IteratorPairVsDelete` does one `getAtPair( 1 )` against a delete, which proves a *single* slot is read inside one epoch window. The shape this testbed does **not** cover is a **`for-in` over a holder while another thread `structDelete`s**, where the reader steps slot to slot and compaction shifts the pairs underneath it. That is step-to-step consistency across a walk, and **no arm here covers it**. Neither does `BlindAppendVsPublish`, which races an append against `publish()`.

**Any new arm needs a runner with at least as many cores as it has `@Actor`s.** Short of threads, jcstress prints `N actors: No scheduling is possible, these tests would not run` and **exits clean** — so a dropped arm and a clean arm look identical. Every run before 2026-11-29 silently skipped `BlindAppendVsPublish` (3 actors) on a 2-core runner. `ci/jcstress.sh` asserts the arm count for this reason; keep that check when adding one.

ARM runs go on GitHub's `ubuntu-24.04-arm` and `ubuntu-24.04` runners, the same way `zspitzer/deque-arm-jcstress` (run `41080930161`) did. x86 never reorders stores, so a fence bug is only visible on ARM — per the LDEV-6811 lesson (`runtime/concurrency/LDEV-6811-arrayimpl-deque-port.md:174`): a new writer goes into the model and gets an ARM run before it goes into Lucee.

## Results

**Which capture to trust:** [CHANGELOG.md](CHANGELOG.md) records what changed in the model and which captures each change invalidates. A capture is only valid for the tree that produced it — check there before quoting one.


Nothing shipped-measured yet. (The construction cells were added 2026-11-28 — see the gate table below.) Partial smoke on the rewritten model (`smoke-jcs`, `-f 1 -fsm 1 -iters 5`, 2026-11-27): every arm 0% on forbidden outcomes except `ResetVsGet`, which showed `null` at 0.19-3.13% across all 14 forks. `IteratorPairVsDelete` failed pre-test with `NotSerializableException: bench.Key` — the reader stored a `Key` instance in `LL_Result`; it now records the key name, so pair atomicity is still unmeasured. A sanity run across all 11 arms returns RC=0 with no pre-test errors, so the suite is structurally sound.

### Iterator reuse (`iterator.txt`, 2026-11-27, `-f 2 -i 2`, Java 21)

| Size | `entryHolder` | `entryLinked` | `keysArray` | holder B/op | linked B/op | keys B/op |
| --- | --- | --- | --- | --- | --- | --- |
| 1 | 2.21 ns/op | 1.46 | 4.88 | ~0 | ~0 | 24 |
| 8 | 13.29 | 10.05 | 11.49 | ~0 | ~0 | 48 |
| 13 | 18.97 | 16.71 | 16.34 | ~0 | ~0 | 72 |
| 50 | 75.27 | 62.04 | 53.60 | ~0 | ~0 | 216 |

The reused `Entry` allocates nothing at every size (`gc.count` ~ 0), which is the LinkedHashMap parity bar met — `entryLinked` hands back the live `Node` and also allocates nothing. The holder walks 1.21-1.52x slower than the linked map, which is the epoch re-validation per step; it costs less than `keysArray` allocates, and `keysArray` is slower than the holder at 1 and 8 while paying 24-216 B/op for the key array.

### The construction gate (`phase6.txt`, 2026-11-28, JDK 25.0.5, `-p occupancy=0,1,4,13,50 -f 2 -wi 3 -i 3`)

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

### What changed in Lucee under this model (2026-11-29)

Two commits landed on `LDEV-7005-bindable-scopes` after the model was last checked against it. Neither changes a cell, both change what the model is standing in for:

- **`ea6533ff06` — an ordered map keeps order through an empty bind.** `MapBackend.sync()` now guards `if ( !ordered && map.isEmpty() )`, so an **ordered** map always reaches `Collections.synchronizedMap`. Before it, an empty ordered scope binding for the first time took the concurrent-map branch and silently lost its type. The model's `MapArr.LINKED` shape was already the wrapped form, so the cells were measuring the *correct* arm while production was not. **The monitor is kept deliberately** — removing it is the linked-holder bind, which needs its own A/B.
- **`KeyValueHolder.java:401` still drops a write** that races a conversion. The model is fixed and `ConvertVsPut` is `[OK]`; core is not. Do not read the model's clean arm as evidence about Lucee.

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

**The toggle result, measured cleanly (2026-11-29, `toggle-rebuilt.txt`).** `-f 2 -wi 3 -i 5`, 500 ms, each cell owning its own `@State( Scope.Thread )` holder:

| n | toggle | no toggle | delta |
| ---: | ---: | ---: | ---: |
| 0 | 6.32 | 6.36 | 0 |
| 4 | 37.66 | 37.13 | noise |
| 13 | 111.77 | 110.92 | noise |
| 50 | 451.99 ± 29.8 | 419.42 ± 9.3 | **+32.6 ns ≈ +0.65 ns/put** |

**Superseded — this run overstated the cost.** A third run in the combined grid (`round2-grid.txt`, n=50: **425.9 ± 7.5** toggle vs **423.1 ± 15.0** no toggle, **+2.8 ns ≈ +0.06 ns/put**) puts the delta inside the overlapping error bars. Run 2's ±29.8 bar never excluded zero. **Three runs, three answers: +0.18, +0.65, +0.06 ns/put.** The honest reading is that the toggle is **below ~0.7 ns/put and has never reproduced as a consistent figure** — it is within noise of free, not 7.8% of the fill. Below n≈13 it measures as zero on every run because the branch is not what those fills spend time on.

The toggle's cost has never reproduced as a consistent figure; this repo carries the raw numbers and nothing here decides it.
### JDK 25 vs 27, same host, same hardware (`jdk25-grid.txt` / `jdk27-grid.txt`, 2026-11-29)

`-f 2 -wi 3 -i 5`, 500 ms iterations, AverageTime, ns/op. **25.0.5.1+2** vs **27.0.1.0.2+1**, both Temurin, both reporting `UseAVX=3`/`MaxVectorSize=64`/`UseSuperWord=true` so the arms are comparable. Rebuilt cells (`Scratch`, `presizedDirectFill`) — this is **not** comparable to capture 1 above, which used the broken `Scope.Benchmark` state.

| occ | cell | JDK 25 | JDK 27 |
| ---: | --- | ---: | ---: |
| 0 | `putScan` | 13.3 ± 3.4 | 11.8 ± 0.5 |
| 0 | `putBlind` | 11.4 ± 0.2 | 11.9 ± 0.9 |
| 0 | `templateCopy` | 17.7 ± 0.3 | 18.1 ± 0.4 |
| 0 | `presizeExact` | 11.7 ± 0.7 | 11.6 ± 0.3 |
| 0 | `presizedDirectFill` | 5.9 ± 0.7 | 4.9 ± 0.3 |
| 1 | `putScan` | 17.8 ± 0.2 | 19.3 ± 1.4 |
| 1 | `putBlind` | 18.6 ± 0.9 | 19.0 ± 0.7 |
| 1 | `templateCopy` | 44.3 ± 6.1 | 32.2 ± 1.5 |
| 4 | `putScan` | 45.2 ± 1.1 | 43.8 ± 1.5 |
| 4 | `putBlind` | 41.6 ± 0.7 | 41.0 ± 1.7 |
| 4 | `templateCopy` | 45.0 ± 1.7 | 39.5 ± 1.2 |
| 13 | `putScan` | 126.2 ± 1.8 | 126.6 ± 4.5 |
| 13 | `putBlind` | 112.4 ± 6.3 | 102.7 ± 2.2 |
| 13 | `templateCopy` | 68.8 ± 2.1 | 63.0 ± 3.3 |
| 13 | `presizeExact` | 128.1 ± 4.3 | 127.8 ± 6.3 |
| 13 | `presizedDirectFill` | 147.7 ± 7.1 | 146.7 ± 4.3 |
| 50 | `putScan` | 657.6 ± 27.2 | 661.8 ± 49.3 |
| 50 | `putBlind` | 388.7 ± 9.5 | 386.7 ± 8.6 |
| 50 | `templateCopy` | 183.2 ± 8.1 | 180.4 ± 5.2 |
| 50 | `presizeExact` | 639.3 ± 12.3 | 633.9 ± 8.2 |
| 50 | `presizedDirectFill` | 555.6 ± 37.7 | 554.9 ± 15.5 |

**Three things this settles:**

1. **The threshold is not a C2-version property.** Every n=13 and n=50 cell is identical inside the bars. Templates are mildly better on 27 at small `n` (−12% at 4, −8% at 13), not enough to move a crossover.
2. **Exact sizing does not beat the blind path.** `presizeExact` ≡ `putScan` on both JDKs (639 vs 658 on 25; 634 vs 662 on 27) — same code path, correctly presized, so that equality is the harness agreeing with itself. **`putBlind` is −41% below both at n=50.** The earlier smoke's "501.0 vs 569.4" did not reproduce.
3. **The harness sanity check holds.** Five cells spanning 4× in cost, two JDKs, and the two that *should* agree do agree within 3%.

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

### The n series: one ordinary put and get against a holder that already holds n (`n-series-quick.txt`, 2026-11-29, JDK 25.0.5, `-p occupancy=0,13,50,100,250,500,1000 -f 1 -wi 2 -i 3`)

The fill cells cannot answer this. They build the holder inside the op, so they price construction and average the scan
over the n/2 fill steps that populated it. These four cells prefilled the holder once per trial and do **one** op:

| n | `getHitAtN` | `putHitAtN` | `getHitAtNBound` | `putHitAtNBound` |
| ---: | ---: | ---: | ---: | ---: |
| 0 | 1.59 | 3.50 | 2.28 | **22.36** |
| 13 | 6.38 | 6.64 | 8.52 | 23.01 |
| 50 | 14.45 | 9.74 | 17.86 | 30.60 |
| 100 | 22.36 | 17.49 | 22.21 | 29.86 |
| 250 | 30.06 | 24.53 | 25.98 | 37.07 |
| 500 | 47.41 | 46.68 | 46.20 | 57.50 |
| 1000 | 78.31 | 84.93 | 75.72 | 91.20 |

`putHitAtN` **hits** an existing key, so it pays the duplicate scan and an overwrite: no `grow()`, no append. The probe is
the middle slot (`occupancy / 2`), not slot 0, because `matchMask` builds a mask over the whole array and then walks the
set bits - slot 0 short-circuits on the first candidate and understates the scan. Bound is measured on a per-thread
holder, not the trial-scoped `bound` field, because a bound hit writes an odd epoch, the slot and an even epoch; sharing
one across fork threads would measure the epoch cache line bouncing, not the seqlock.

**What the curve says.**

1. **The flat-to-64 block story does not show up as flat.** Unbound `get` goes 6.38 (n=13) → 14.45 (n=50) → 22.36 (n=100),
   i.e. roughly linear in n with **no plateau below 64**. `matchMask` builds an n-long mask whatever n is, so the mask
   build is already O(n) *before* the block walk; one block is not a constant-cost region, it is a smaller linear one.
   The "7.3-11.4 ns regardless of position" figure that `kv-future-promotion` is built on is a **fill-derived number on a
   different cell**, not this measurement - do not read these columns as contradicting it, read them as the missing shape.
2. **A bound read costs about one extra scan of nothing.** `getHitAtNBound` tracks `getHitAtN` closely (8.52 vs 6.38 at
   n=13, 75.72 vs 78.31 at n=1000), so the seqlock and its fence are a small fixed addition, not a multiplier. That is the
   good news for the publication story.
3. **A bound WRITE is dominated by the lock, not the scan.** `putHitAtNBound` is **22.36 ns at n=0**, where there is
   nothing to scan, against `putHitAtN`'s 3.50 - **6.4x**. It then stays nearly flat (22.4 → 30.6) all the way to n=50
   while the unbound put climbs 3.5 → 9.7. Two different curves: the unbound write is scan-bound and scales with n, the
   bound write is lock-bound and does not. **This is the strongest evidence yet that `setBind( true )` is a cliff, not a
   gradual cost** - the moment a holder is published, every write pays ~20 ns of monitor whatever it contains.
4. **The two curves cross around n≈500.** Past it the scan catches the lock and the bound write is not much worse. Below
   it, the lock is the whole cost. Which is why scopes (`n` 0-50) should never be published before they are populated.

**Bars are wide** (`-f 1`, 3 iterations: ± up to 94 ns at n=250 on `getHitAtN`) because this was a quick capture to find the
shape. The *shape* is what is trustworthy here, not the decimals: the n=0 bound/unbound split is 6.4x with a ±5.2 bar on
22.36, so that one is solid; the 250/500 cells are not. A `full` re-run is the next step if any of these get quoted.

### Where the holder stops winning: the shape baseline (`shapes-get.txt` / `shapes-put.txt`, 2026-11-29, JDK 25, `-p size=13,30,50,64,128,256,500,1000 -f 1 -wi 2 -i 3`)

A curve with no baseline says what the holder costs, not whether that is good. These run the identical shape — holder
prefilled to n, one hit — against every map a scope can bind into. `ci/shapes.sh`.

**Reads.** The hit key is a **fresh instance** (`ScanBench.hit()`), so the map arms pay `hashCode` + bucket probe + `equals`
and the holder pays one cached `h64` per slot. That is the honest floor, not an artefact: a compiled page reuses its `Key`
instance, but a key-cache miss past `lucee.cache.variableKeys` does not.

| n | holder | **CHM** | `LinkedHashMap` sync | `HashMap` sync |
| ---: | ---: | ---: | ---: | ---: |
| 13 | **9.32** | 8.58 | 32.67 | 32.26 |
| 30 | 11.84 | **9.22** | 32.80 | 33.58 |
| 50 | 18.57 | **8.38** | 32.73 | 39.00 |
| 64 | 21.64 | **8.60** | 36.97 | 37.82 |
| 128 | 30.45 | **9.22** | 42.80 | 32.43 |
| 256 | 30.90 | **9.47** | 44.68 | 33.54 |
| 500 | 95.14 | **12.72** | 34.51 | 41.26 |
| 1000 | 177.24 | **9.44** | 32.66 | 33.40 |

- **The holder ties CHM only at n=13, and loses from n=30 up.** CHM is flat at ~9 ns because a hash probe does not care
  how many entries there are.
- **Against the two `synchronized` shapes a scope actually binds into, the holder wins out to n≈256** — and at n=13 it is a
  3.5x win (9.32 vs ~32), because those arms pay a monitor per read.
- **Every scope in the application lives in the window where the holder wins.** `arguments` is 0–4 keys dominant, ~5.5
  average, `cgi` 10–30, Preside ~50. The 500–1000 rows are a curiosity — nothing populates a scope that big.

**Writes.** And here the holder loses to *everything*, at every n:

| n | holder (bound) | CHM | `LinkedHashMap` sync | `HashMap` sync |
| ---: | ---: | ---: | ---: | ---: |
| 13 | 23.21 | 21.05 | **16.48** | 17.70 |
| 50 | 24.91 | 23.00 | **16.37** | 16.64 |
| 128 | 35.33 | 20.53 | 20.88 | **19.04** |
| 256 | 46.10 | **19.31** | 19.61 | 19.95 |
| 1000 | 88.94 | 23.72 | **18.19** | 18.47 |

**That is not a scan effect — it is publication.** At n=13 the scan is ~6 ns and the cell costs 23.21; the difference is the
odd epoch, the store, the even epoch and the lock. The n series above prices that at **~22 ns at n=0**, with nothing to scan
at all. So this column is `putLocked`, and `putLocked` is dominated by the seqlock, not the table.

> **The trap in this table.** A reader who sees "the holder is slower at every n" and stops is reading the **published**
> path. Scope population happens *before* publication — that is exactly what `putBlind`/`put` on an unpublished holder
> measures, and where every construction win lands. Binding is the end of construction, not the steady state of it. This table
> is the price side of the "populate before publish" rule, and it is the first measurement that puts a number on it.


