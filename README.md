# keyvalue-holder-spike

Model of `KeyValueHolder` — a scope publishing its own `[key, value]` array instead of migrating into a `LinkedHashMap` and wrapping it, so `setBind( true )` becomes a flag flip. Companion to the spec `lucee-projects/runtime/scope-pool/bindable-scopes-without-conversion.md`. Plain Java, no Lucee dependency: this isolates the data structure, the same way `../array-sync-reads` isolated `ArrayImpl` for LDEV-6811.

The model follows **shipped 9.0 `ArrayImpl`**, not the older spike: seqlock read with an epoch re-check after the acquire loads (`ArrayImpl.java:166-177`), `VarHandle.storeStoreFence()` after going odd (`:585-586`), growth publishing a new holder, lazy writer lock (`:120-124`). The post-port fixes — the `fill()` fence and the middle-shift discipline — are what the 2026-10-30 ARM runs caught, so they are carried here from the start.

## Differences from `ArrayImpl`

| ArrayImpl | KeyValueArr | Why |
| --- | --- | --- |
| one element per slot | `[key, value]` pair per slot, stride 2 | scopes store pairs |
| `head` / `end` packed into one `long` | `volatile int count`, no packing | `head` is always 0 |
| tombstones on removal | **compaction** — shift live pairs left, shrink `count` | `ArgumentImpl.getE(int)` (`:420-426`) indexes positions directly, so gaps would return the wrong argument |
| epoch bump on reusing a tombstoned slot | epoch bump on in-place update and on delete | no slot reuse |
| `sync` flag | `published` flag | `setBind( true )` is the flip |

## Layout

- `src/main/java/bench/KeyValueArr.java`: the design — holder, epoch, lazy writer lock, compaction delete, positional `getAt`, conversion publishing a new holder, `reset` clearing `published`.
- `src/main/java/bench/MapArr.java`: today's bind path — migrate into a `LinkedHashMap`, wrap in `Collections.synchronizedMap` (`LocalImpl.java:88-97` + `StructImpl.java:122-138`).
- `src/main/java/bench/Verify.java`: correctness gate, run first.
- `BindBench` / `ReadBench` / `DeleteBench`: the cells.
- `jcstress/src/main/java/bench/KeyValueStress.java`: pair publication, in-place update, delete vs positional read, growth, conversion, plus an arbiter on key order.

## Cells

| Cell | Question |
| --- | --- |
| `BindBench.bindFlag` vs `bindConvertAndWrap` | the whole claimed win, in isolation: a flag flip vs migrating pairs + wrapping. Sizes 1 / 5 / 13 / 30 / 50 |
| `ReadBench.get{Plain,Bound,Wrapped}` | must `plain` stay at parity with today, and does the seqlock beat the monitor? |
| `ReadBench.getAt{Plain,Bound,Wrapped}` | positional read — today's map path walks `keySet()`, the array path indexes directly |
| `ReadBench.keys{Plain,Bound,Wrapped}` | `structKeyArray()` / for-in |
| `ReadBench.putBoundContended`, `getBoundContended` | 16 threads — the lazy-lock inflation case |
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
