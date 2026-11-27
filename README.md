# keyvalue-holder-spike

Model of `KeyValueHolder` — a scope publishing its own `[key, value]` array instead of migrating into a `LinkedHashMap` and wrapping it, so `setBind( true )` becomes a flag flip. Companion to the spec `lucee-projects/runtime/scope-pool/bindable-scopes-without-conversion.md`. Plain Java, no Lucee dependency: this isolates the data structure, the same way `../array-sync-reads` isolated `ArrayImpl` for LDEV-6811.

The model follows the **shipped 9.0 holder and `KeyImpl`**, not the older spike: a parallel `long[] hashes` written before the pair store and scanned branch-free, seqlock read with an epoch re-check after the acquire loads (`ArrayImpl.java:166-177`), `VarHandle.storeStoreFence()` after going odd (`:585-586`), growth publishing a new holder (`Math.max( n * 2, 16 )`), lazy writer lock (`:120-124`), and a `Key` that caches its hash instead of recomputing one per lookup. The post-port fixes — the `fill()` fence and the middle-shift discipline — are what the 2026-10-30 ARM runs caught, so they are carried here from the start.

## Differences from `ArrayImpl`

| ArrayImpl | KeyValueArr | Why |
| --- | --- | --- |
| one element per slot | `[key, value]` pair per slot, stride 2 | scopes store pairs |
| `head` / `end` packed into one `long` | `volatile int count`, no packing | `head` is always 0 |
| tombstones on removal | **compaction** — shift live pairs left, shrink `count` | `ArgumentImpl.getE(int)` (`:420-426`) indexes positions directly, so gaps would return the wrong argument |
| epoch bump on reusing a tombstoned slot | epoch bump on in-place update and on delete | no slot reuse |
| `sync` flag | `published` flag | `setBind( true )` is the flip |

## Layout

- `src/main/java/bench/KeyValueArrHashed.java`: the model — holder with `Object[] data` + parallel `long[] hashes`, epoch, lazy writer lock, compaction delete, positional `getAt`, conversion publishing a new holder, `reset` clearing `count`, `epoch`, `published` and the lock fields.
- `src/main/java/bench/Key.java`: stand-in for `KeyImpl` — `h64` computed once at construction with the same Wang-Stewart hash, `equals` comparing `h64`, `hashCode()` the upper-string hash. Benchmarks preallocate keys outside the measured op, which is what a compiled page does with its static `keys[]` array.
- `src/main/java/bench/KeyValueArr.java`: the pre-hash model (linear `String.equals` scan, no hash array). Not benched; `Verify.java` runs it in plain and published mode as the equivalence gate.
- `src/main/java/bench/MapArr.java`: today's bind path in three shapes — `LINKED` (synchronized `LinkedHashMap`, what `arguments` does), `REGULAR` (synchronized `HashMap`, what `local` does) and `CHM` (the concurrent map, no wrapper).
- `src/main/java/bench/Verify.java`: correctness gate, run first.
- `BindBench` / `ReadBench` / `DeleteBench` / `ScanBench` / `FootprintBench` / `SizingBench`: the cells.
- `jcstress/src/main/java/bench/KeyValueStress.java`: pair publication, in-place update, delete vs positional read, growth, conversion, plus an arbiter on key order.
## Cells

| Cell | Question |
| --- | --- |
| `BindBench.bindFlag` vs `bindConvertAndWrap` | the whole claimed win, in isolation: a flag flip vs migrating pairs + wrapping. Sizes 1 / 5 / 13 / 30 / 50 |
| `ReadBench.get{Plain,Bound,Wrapped,Regular,Chm}` | must the unbound shape stay at parity with today, and does the seqlock beat the monitor? |
| `ReadBench.getAt{...}` / `keys{...}` | positional read and `structKeyArray()` — the map path walks `keySet()`, the array path indexes directly |
| `ReadBench.readHeavy{...}Contended`, `getBoundContended` | 16 threads — the lazy-lock inflation case |
| `ScanBench` hit/miss vs `linked` / `regular` / `chm` | where the holder stops beating each shape a bound scope migrates into. Sizes 13 / 30 / 50 / 64 / 128 / 256 |
| `SizingBench.getSameInstance` vs `getDistinctInstance` | key provenance: a compiled page hands back the same `Key` instance, a key-cache miss hands back a different one with the same `h64` |
| `SizingBench.presizeExact` / `presizeFloor16` / `lazyStart` / `constructEmpty` | the initial-capacity question, including the growth copies a lazy start pays. Occupancy 0 / 1 / 3 / 8 / 13 / 15 / 50 |
| `SizingBench.resetThenFill` vs `freshThenFill` | pool reuse vs a fresh scope |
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
jcstress/jcstress.bat stress-x86
jcstress/jcstress.bat stress-novalidate -Dkv.novalidate=true
```

Negative control: `-Dkv.novalidate=true` drops the epoch re-validation on reads, so a clean run proves the validation is doing the work rather than the model being trivially safe.

## jcstress shapes

| Test | What it must never show |
| --- | --- |
| `AppendPublishVsGet` | a key visible with a stale or null value (half-written pair) |
| `UpdateVsGet` | null on an in-place value update |
| `DeleteShiftVsPositional` | null at position 2 mid-shift |
| `GrowthVsGet` | a half-copied array after growth publishes a new holder |
| `ConvertVsGet` | null, absent or an error — the old array is never cleared, so either side must answer |
| `DeleteThenKeysArbiter` | key order other than `1,3` after a delete races a positional read |

ARM runs go on GitHub's `ubuntu-24.04-arm` and `ubuntu-24.04` runners, the same way `zspitzer/deque-arm-jcstress` (run `41080930161`) did. x86 never reorders stores, so a fence bug is only visible on ARM — per the LDEV-6811 lesson (`runtime/concurrency/LDEV-6811-arrayimpl-deque-port.md:174`): a new writer goes into the model and gets an ARM run before it goes into Lucee.

## Results

Nothing measured yet — the box is busy. Record tables here when they exist, with the capture tag next to each.
