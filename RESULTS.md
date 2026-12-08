# The shape matrix — one op, every storage shape, at every size that matters

**Status: measured. `test-output/matrix-study/shape-matrix.txt`, 2026-11-29, 120 cells, 17 min.** The cell design and the
reasoning behind each column are in [SHAPE-MATRIX.md](SHAPE-MATRIX.md); this file is the capture, the four tables, and what
they decide.

## Capture provenance

| | |
| --- | --- |
| file | `test-output/matrix-study/shape-matrix.txt` |
| class | `bench.ShapeBench` — 24 benchmarks × 5 sizes = 120 cells |
| host | Windows 11 10.0, amd64, **8 cpus** |
| jdk | 25.0.5.1+2-LTS (Temurin) |
| vector | 512-bit AVX-512 class, `UseAVX=3`, `MaxVectorSize=64`, `UseSuperWord=true` |
| flags | `-f 2 -wi 3 -i 5 -w 500ms -r 500ms` |
| sweep | `-p size=5,8,13,30,50` |
| gate | `verify.bat` **20/20 PASS** immediately before the run |
| growth | none — every target is presized past `size`, so no cell triggers a `grow()`. `grow()` is priced separately by `growth.txt`. **The append cells did not hold this** — see [the invalidated table](#put-append-key-absent--invalidated-see-below) |

Both arms of every comparison were built in the same `@Setup`, read through the same accessor shape (one operation, one key
per invocation, `cursor++` on a `@State( Scope.Thread )` field), so no cell pays a harness constant its opposite does not.

**One table has been invalidated since this capture** — the PUT, append table measured overwrites after the first `size`
operations and is marked in place. The other three tables stand. See [Why the append table is gone](#put-append-key-absent--invalidated-see-below).

## What the cells are

| table | op | key | target | maps a scope can bind into |
| --- | --- | --- | --- | --- |
| **get, hit** | `get( key )` | present | n pairs | — |
| **get, miss** | `get( key )` | absent | n pairs | — |
| **put, overwrite** | `put( key, v )` | present | n pairs, never grows | — |
| ~~put, append~~ | ~~`put( key, v )`~~ | ~~absent, from a preallocated pool~~ | ~~n pairs, never grows~~ | **invalidated — measured overwrites** |

Six columns: **holder bound**, **holder unbound**, bare `HashMap`, `HashMap` + `Collections.synchronizedMap`, bare
`LinkedHashMap`, `LinkedHashMap` + `synchronizedMap`. `local` is the fourth column (`TYPE_REGULAR`), `arguments` is the
sixth (`ArgumentImpl` → `TYPE_KV_LINKED` → `sync()`).

**The map arms single-probe.** `Map.get` returns `null` for absent; a `SHARED_NULL` sentinel distinguishes present-null, so
each lookup is one probe. That matters — see [the correction](#the-correction-this-capture-forces) below.

## The four tables

ns/op, average time, `±` is the reported error. Bold is the fastest in the row.

### GET, hit

| n | holder bound | holder unbound | `HashMap` | HM sync | `LinkedHashMap` | LHM sync |
| --: | --: | --: | --: | --: | --: | --: |
| 5 | 9.42 ± 0.53 | 7.88 ± 0.19 | **4.06 ± 0.41** | 16.52 ± 0.83 | 4.39 ± 0.71 | 16.26 ± 0.52 |
| 8 | 8.66 ± 0.58 | 6.79 ± 0.13 | **3.92 ± 0.23** | 16.06 ± 0.29 | 4.22 ± 0.17 | 16.24 ± 0.42 |
| 13 | 9.55 ± 0.60 | 7.50 ± 0.35 | **5.10 ± 0.30** | 16.21 ± 0.60 | 5.16 ± 0.24 | 16.56 ± 1.20 |
| 30 | 12.42 ± 0.48 | 10.66 ± 0.82 | **4.56 ± 0.10** | 16.56 ± 1.19 | 5.21 ± 0.39 | 16.52 ± 1.16 |
| 50 | 16.83 ± 0.74 | 14.82 ± 0.47 | **4.10 ± 0.26** | 16.52 ± 1.17 | 4.54 ± 0.25 | 16.12 ± 0.30 |

### GET, miss

| n | holder bound | holder unbound | `HashMap` | HM sync | `LinkedHashMap` | LHM sync |
| --: | --: | --: | --: | --: | --: | --: |
| 5 | 5.76 ± 0.08 | 4.71 ± 0.24 | **2.65 ± 0.12** | 16.07 ± 0.55 | 2.72 ± 0.11 | 16.69 ± 1.26 |
| 8 | 6.58 ± 0.41 | 5.46 ± 0.18 | **2.60 ± 0.16** | 16.85 ± 1.07 | 2.67 ± 0.21 | 16.05 ± 0.08 |
| 13 | 7.28 ± 0.84 | 6.18 ± 0.46 | 3.30 ± 0.27 | 16.08 ± 0.11 | **2.50 ± 0.05** | 16.70 ± 1.14 |
| 30 | 10.41 ± 0.28 | 9.17 ± 0.62 | 2.86 ± 0.16 | 16.62 ± 1.08 | **2.53 ± 0.15** | 16.27 ± 0.62 |
| 50 | 15.19 ± 0.51 | 14.00 ± 0.71 | 2.42 ± 0.16 | 16.07 ± 0.30 | **2.56 ± 0.17** | 17.16 ± 1.28 |

### PUT, overwrite (key present)

| n | holder bound | holder unbound | `HashMap` | HM sync | `LinkedHashMap` | LHM sync |
| --: | --: | --: | --: | --: | --: | --: |
| 5 | 21.91 ± 0.26 | **5.38 ± 0.29** | 8.63 ± 0.56 | 17.29 ± 1.07 | 8.77 ± 0.84 | 17.11 ± 0.33 |
| 8 | 22.22 ± 0.16 | **5.87 ± 0.16** | 8.48 ± 0.69 | 16.85 ± 0.30 | 8.71 ± 0.58 | 17.39 ± 1.12 |
| 13 | 23.37 ± 1.68 | **6.13 ± 0.20** | 9.34 ± 0.29 | 17.55 ± 1.28 | 8.77 ± 0.45 | 17.32 ± 0.43 |
| 30 | 25.42 ± 3.12 | **7.96 ± 0.68** | 10.31 ± 0.44 | 17.45 ± 0.41 | 9.71 ± 0.91 | 18.04 ± 1.43 |
| 50 | 25.28 ± 1.05 | **10.65 ± 0.67** | 9.34 ± 0.41 | 17.83 ± 1.10 | 9.60 ± 0.42 | 17.50 ± 1.12 |

### PUT, append (key absent) — **INVALIDATED, see below**

Every number in this table measured an **overwrite**, not an append, for all but the first few operations of each trial.
`absentKey()` was `absent[ ( cursor++ & 0x7fffffff ) % size ]` against a target that never removes, so after `size`
invocations every key named was already present and `put` took the in-place overwrite path. The table is a second
`putOverwrite` table with a different key-selection rule. **Do not quote it, do not compare against it.**

The cell has since been removed from `ShapeBench` rather than fixed, because it cannot be fixed: a steady-state append at a
fixed `n` needs a key that has never been inserted, and a target that never grows past `size`. Those two requirements
contradict each other for more than `size` operations, so every repair either wraps the key pool (same bug, longer fuse) or
goes through `remove` (prices put-plus-remove, not append).

**Append is measured elsewhere**, with clean numbers:

| what | where | shape |
| --- | --- | --- |
| unpublished append, no scan | `SizingBench.putBlind` vs `putScan` | construction, `count == 0` invariant. Twice reproduced: −11.1% (n=13), −40.2% (n=50) on the shipped presize |
| append that triggers a resize | `growth.txt` | `grow()` priced separately |
| the absent-key scan itself | this file's **GET, miss** table | a miss walks the whole holder; that is the scan an append pays |
| the published write cost | this file's **PUT, overwrite** table | `putOverwriteHolderBound` — `lock()` plus the odd/even epoch, with no compaction noise |

Production never performs a published scanning append at steady state: construction appends are unpublished, and published
writes are overwhelmingly overwrites. Each mechanism above is isolated once, so nothing is lost by dropping the cell.

## What it says

### 1. The monitor is flat, and it is now measured rather than asserted

Every wrapped cell, every op, every n: **16.0–18.0 ns.** The table size never enters it. Subtracting the bare map from its
wrapped twin gives the monitor with no other term in it:

| op | bare `HashMap` | `HashMap` + sync | **monitor** |
| --- | --: | --: | --: |
| get, hit | 4.06 | 16.52 | **12.5** |
| get, miss | 2.65 | 16.07 | **13.4** |
| put, overwrite | 8.63 | 17.29 | **8.7** |
| put, append | 8.47 | 17.34 | **8.9** |

**A read through `Collections.synchronizedMap` costs ~13 ns of monitor. A write costs ~9 ns.** That is the number the
"populate before publish" rule and the `makeSynchronized()` question have both been arguing with, and it now has a bracket
at five sizes and two map types.

### 2. The unbound holder is the fastest write path in the matrix

`putOverwriteHolderBare` is **5.38 ns at n=5 against 8.63 for a bare `HashMap`** — 1.6× faster, and 3.2× faster than the
`HashMap` a `local` scope binds into today. It stays ahead of bare `HashMap` through n=30 on the overwrite table.

> **The append half of this claim is withdrawn.** It rested on the invalidated append table, which measured overwrites for
> all but the first few operations of each trial. The overwrite comparison above is unaffected - that table writes keys that
> are genuinely present. What the append table was being used to show (the holder pulling ahead of bare `HashMap`) must be
> taken from `SizingBench.putBlind`, which measures the unpublished append directly.

That is the whole construction story in one column: **no hash, no bucket, no wrapper — a scan of a contiguous array, and at
scope sizes the scan is cheaper than the hash.** `arguments` is 0–4 keys dominant, ~5.5 average, so the production shape
sits at the left edge of these tables, where the margin is largest.

### 3. Reading is the holder's weakest op, and it never wins

Bare `HashMap` reads at **4.1–5.1 ns regardless of n** — a hash and a bucket probe do not care how many entries there are.
The holder goes 7.88 → 14.82 (unbound) and 9.42 → 16.83 (bound). **It is 1.9× to 3.6× slower than an unwrapped map at
every size measured.**

Against the wrapped shapes a scope actually uses, the unbound holder is **2.1× faster at n=5** (7.88 vs 16.52) and a
**wash at n=50** (14.82 vs 16.52). So the holder's read advantage is entirely "two monitors saved", and it evaporates by
n≈50 as the scan catches up.

### 4. Publication costs ~1.5–2 ns per read and ~16 ns per write

`bound − unbound`, and it is the cleanest number in the capture:

| n | get hit | get miss | put overwrite |
| --: | --: | --: | --: |
| 5 | 1.54 | 1.05 | **16.53** |
| 13 | 2.05 | 1.10 | **17.24** |
| 30 | 1.76 | 1.24 | **17.46** |
| 50 | 2.01 | 1.19 | **14.63** |

**Readers pay 1–2 ns for publication; writers pay 14–17 ns.** The `lock()` + odd/even epoch is what a write costs once the
scope escapes, and it is flat in n because it is not scanning — it is a CAS, two epoch stores and the fences between them.
The 16 is a coincidence of size with the 13 a monitor costs, not the same mechanism: the holder takes no monitor anywhere.

### 5. Hit and miss are 1.1–1.6× apart on the holder, and near 2× apart on the maps

| | hit | miss | miss/hit |
| --- | --: | --: | --: |
| holder unbound n=5 | 7.88 | 4.71 | **0.60** |
| holder unbound n=50 | 14.82 | 14.00 | **0.94** |
| bare `HashMap` n=5 | 4.06 | 2.65 | 0.65 |
| bare `HashMap` n=50 | 4.10 | 2.42 | 0.59 |

The maps save ~40% on a miss at every n — the found path (return the value) is what a miss skips. **The holder saves only
6% by n=50**, because `matchMask` builds the whole n-long mask whether the key is present or not. A holder read has no miss
fast-path: it scans the same array, it just finds no set bits at the end. Above ~50 keys a hit and a miss are the same
operation, which is why the holder's `structKeyExists` on a wide scope is not cheaper than its `get`.

## The correction this capture forces

**The `shapes-get.txt` / `shapes-put.txt` map baselines are inflated ~2× on reads.** `MapArr.get` is
`map.containsKey( key ) ? map.get( key ) : NOT_FOUND` — **two probes per lookup**, because `null` means present-with-null. A
real `Map.get` is one probe.

The symptom was visible and missed: `shapes-get` reports `LinkedHashMap`-sync reads at **32.67 ns** at n=13, and this
capture measures the same shape at **16.21**. The 16 ns difference is exactly one extra monitor + probe per op.

What this invalidates, in the existing log:

| claim | source | status |
| --- | --- | --- |
| "the holder wins reads to n≈256 against the sync maps" | `shapes-get` | **wrong** — the sync baseline was 2× inflated. The real crossover is n≈50 |
| "at n=13 it is a 3.5× win (9.32 vs ~32)" | `shapes-get` | **wrong** — it is 1.7× (7.50 vs 16.21 on the unbound arm) |
| "the holder ties CHM only at n=13, loses from n=30" | `shapes-get` | the *direction* stands (CHM is ~9 ns flat) but the holder's side was measured against the same inflated baseline, so the gap is narrower than stated |
| `shapes-put` "23.21 bound vs 16.48 sync at n=13" | `shapes-put` | **direction stands**, numbers within ~7% of this capture's 23.37 / 17.32 |

The holder's own numbers are unaffected — it never went through `MapArr`. Everything in `n-series-quick.txt` and the fill
cells is also unaffected, for the same reason: the holder was measured directly.

`MapArr` was **not** changed. It is used by `ReadBench`, `IteratorBench`, `DeleteBench`, `FootprintBench` and `Verify`, all
of which depend on the null contract. `ShapeBench` carries its own single-probe arms instead.

## How many cells an accurate guide needs

The capture is 6 columns × 5 rows × 4 ops = **120 cells, 17 minutes**. The decisions above are recoverable from **72**:

| what | cells | why |
| --- | --: | --- |
| the monitor, read and write | 16 | 2 ops × 2 n × (bare + sync) × 2 map types. Everything else about the maps is flat |
| the holder, bound/unbound, all 4 ops | 40 | 2 × 4 × 5 rows. The curves are monotone and near-linear |
| the remainder | 16 | needed to close the crossover, not to state the result |

**Three rows (5, 13, 50) recover every conclusion in this file**, because each curve is monotone and the crossovers are
between rows rather than at them. The two extra rows (8, 30) refine the overwrite curve, which is nearly flat and could have
been recovered from the three anchor rows without them.

**What is not worth cells:** more n above 50 (nothing populates a scope that big and every map is flat), the bare
`LinkedHashMap` vs bare `HashMap` distinction (0.3 ns apart at every n — the linked list costs nothing on a `get`), or a
fourth map shape.

## Bars

Worst cell in the run is `putOverwriteHolderBound` at n=30, **±3.12 on 25.42** (12%). Everything else is under 9%, and the
holder columns are mostly 1–6%. This is a decision-grade capture, not a ranking one — the difference between 12.5 and 13.4
ns of monitor is real, and the between-column gaps that matter are 2–10×.

## Commands

```sh
./verify.bat
java -jar target/benchmarks.jar "ShapeBench\." \
	-p size=5,8,13,30,50 \
	-f 2 -wi 3 -i 5 -w 500ms -r 500ms \
	> test-output/matrix-study/shape-matrix.txt
```

## A guide: which table answers which question

This file grew one capture at a time, so the sections are ordered by *when they were measured*, not by what they answer.
That is how the delete lane stayed invisible. Use this instead of scanning headers:

| your question | read | what it will not tell you |
| --- | --- | --- |
| what does a read cost? | GET hit / GET miss | anything with a delete in it — the index may be gone |
| what does a write cost? | PUT overwrite | appends (see the invalidated table), growth (`growth.txt`) |
| what does construction cost? | fnValues + `SizingBench.putBlind` | the drain that follows it |
| **what does a delete cost?** | **DELETE** — the grid for the shift, *What the hygiene changed* for the index | the read *after* a delete, when the key is near the tail |
| what does a whole call shape cost? | `dino` / JFR, not this file | this file is one op per invocation, never a whole UDF call |

**Three traps this file sets:**

1. **A table where the holder loses looks the same as one where it wins.** The four shape tables are all holder-friendly,
   because none of them deletes. Read the op before the number.
2. **An invalidated table stays in the file, marked.** The put-append table measured overwrites. It is marked in place rather
   than deleted, because the marking is the lesson — but a grep for `put, append` still finds it first.
3. **A single-op benchmark is not a workload.** Every cell here is one operation on a freshly built structure. The
   production regression behind the delete section was **10.7% of a recording** and invisible in this file, because the
   remove lane only hurts when a call shape does it in a loop.


## What this does not answer

- **CHM.** Not in this grid. It is flat at ~9 ns on reads from the earlier captures, so it sits between the bare maps and
  the holder on a `get` and is beaten by the unbound holder on a `put`. It needs its own column only if the backend gate is
  ever reopened.
- **Order.** `arguments` is `TYPE_KV_LINKED`; nothing here measures declaration order. That is `test/ScopeOrdering.cfc`.
- **Growth.** Ruled out by construction here; priced by `growth.txt`.
- **Conversion.** Once `convert()` fires the holder answers through a map, which the map columns already cover.
- **`local`'s exact shape.** Column 4 is it, but `local` is also array-backed before the bind, so the unbound holder
  column is the closer model.
- **Delete.** Deliberately outside this grid — it is the one op where the holder *loses*, and it needed its own capture
  and its own section. See [DELETE](#delete-the-one-op-where-the-holder-loses) below.

## DELETE: the one op where the holder loses

**Status: measured in two lanes — read which one before quoting.** The four tables above make the holder look like a win
across the board. Delete is the op where that stops being true, and this section exists because that fact was not in this
file, so it was not in anyone's head when it mattered.

**The lane matters more than the headline.** Every number in the older tables below called `bind()` in its refill, so it
measured the **synced** lane — epoch + `setRelease` fences on top of the shift. The drain (`UDFImpl.resolveValues`) runs
the **unbound** lane, which pays no fences: that is **~16 ns cheaper per delete, flat across all 12 cells**. Against the
shipped `LinkedHashMap` unlink the unbound holder is **0.77–1.35×** — it *wins* in 7 of 12 cells, and only loses when
the delete index sits in the head of a wide scope. The bound-lane tables below are still correct **as bound**, which is
the published-scope question, not the drain's.

`DeleteBench` was written for this and says so in its own header: *"the cost the design adds that today does not have:
compaction on delete."* Today's bound scope deletes from a wrapped `LinkedHashMap`, which unlinks in O(1) and shifts
nothing. The holder shifts the whole tail.

### The numbers

`test-output/delete-grid.json` / `delete-grid.txt`, 2026-12-08, JDK 25.0.5.1, `-f 3 -wi 3 -i 3 -w 500ms -r 500ms`, `-prof gc`,
48 cells (`size=5,13,30,50` × `index=1,13,50` × 2 arms):

| size | arm | idx=1 | idx=13 | idx=50 |
| --: | --- | --: | --: | --: |
| 5 | `removeBound` | 54.9 ± 1.5 | 49.2 ± 3.2 | 49.6 ± 2.2 |
| 5 | `removeWrapped` | 41.0 ± 0.8 | 40.6 ± 0.5 | 40.4 ± 0.4 |
| 13 | `removeBound` | 66.7 ± 2.4 | 51.7 ± 3.1 | 53.0 ± 3.0 |
| 13 | `removeWrapped` | 41.5 ± 0.5 | 42.7 ± 2.5 | 41.6 ± 0.7 |
| 30 | `removeBound` | 75.7 ± 3.3 | 70.0 ± 1.0 | 56.3 ± 1.1 |
| 30 | `removeWrapped` | 43.0 ± 0.5 | 44.9 ± 1.9 | 42.8 ± 0.5 |
| 50 | `removeBound` | 78.3 ± 5.8 | 78.2 ± 4.4 | 59.1 ± 1.8 |
| 50 | `removeWrapped` | 41.5 ± 0.7 | 41.6 ± 0.9 | 41.2 ± 0.8 |

**The ratio is the readable number** — both arms carry the same refill, so it cancels:

| size | idx=1 | idx=13 | idx=50 |
| --: | --: | --: | --: |
| 5 | 1.34× | 1.21× | 1.23× |
| 13 | **1.61×** | 1.21× | 1.27× |
| 30 | **1.76×** | 1.56× | 1.32× |
| 50 | **1.89×** | **1.88×** | 1.43× |

And the holder's penalty in ns, which is what the shift actually costs on top of the wrapped map:

| size | idx=1 | idx=13 | idx=50 |
| --: | --: | --: | --: |
| 5 | 13.9 | 8.6 | 9.2 |
| 13 | 25.2 | 9.0 | 11.4 |
| 30 | 32.7 | 25.2 | 13.5 |
| 50 | **36.8** | **36.6** | 17.9 |

Both arms are delete-then-re-add (`remove( keys[ targetIdx ] )` then `put( keys[ targetIdx ], index )`), so the number
covers a remove *and* an append, and both arms pay it.

**It is monotone in both directions, exactly as the shift model predicts.** The penalty grows with `n` (more slots to shift)
and shrinks as `index` moves to the tail (`tail = n - 1 - index` gets shorter). The two extremes are the model's two corners:
`(50, idx=1)` shifts 49 slots and costs **36.8 ns** over the wrapped map; `(5, idx=50)` clamps to the tail slot and costs
**9.2 ns**. That `index=50` on `size=5` clamps to `targetIdx = 4` is why the `size=5` row is flat — every index column is
really the same slot.

**The old single figure — 78.17 vs 47.12 at `size=13, index=1` = 1.66× — reproduces at 1.61× on 3 forks × 3 iterations.**
The `-wi 1 -i 1` capture in `delete.txt` was directionally sound; it just had no error bars and no other cells.


### Why it matters more than its share of the workload

A single delete is not the risk. The risk is the shape that deletes a lot, and there are three known ones:

| shape | who | why it hurts |
| --- | --- | --- |
| the drain | `UDFImpl.resolveValues` — `values.remove( name, _null )` per declared arg | removes every declared key from a transient struct, so the cost is O(n²) in the arg count, and it is on **every** UDF call with arguments |
| the rest tail | `while ( values.remove( ArgumentIntKey.init( pos ), _null ) != _null )` | `k + 1` scans of a shrinking array from index 0 — O(k·n), and the terminating miss has no hit to pay for it |
| `structDelete` in a loop | CFML application code | plain O(n) per delete, O(n²) to drain a scope |

The drain is measured on the production workload and it is not small: in the kvonly2 soak round `compact` was **6.1% of
the whole recording** and the remove lane together **~10.7%**. See
`lucee-projects/runtime/scope-pool/kv-phase-14-remove-compact.md` for that capture. This file's job is only to make sure
nobody reads the four tables above and concludes the holder wins everywhere.

### The sidecar interaction — a delete-heavy workload degrades *reads* too

`remove( Key )` calls `dropIndex( h )` **unconditionally, before the scan**. On a hit that is fine. On a miss nothing was
written and the index is destroyed anyway, so every subsequent read on that holder falls back to the linear scan until
something rebuilds it.

That means the cost of the drain is not just the shift: it is the shift *plus* every read after it losing its index. A
scope that takes one `structDelete` and then reads a lot is measurably worse than one that never deleted, and the four
tables above (all measured on a freshly populated, never-deleted holder) cannot see that.

**The `h.map != null` branch is the exception** — the sidecar indexes `hashes`/`data`, and a map remove never shifts them,
so that lane's drop is not justified by compaction at all.

#### Measured: what a delete costs the read that follows it

`test-output/delete-read-grid.json`, 2026-12-08, JDK 25.0.5.1, `-f 3 -wi 3 -i 3`, class `bench.DeleteReadBench`.
Each invocation rebuilds the holder and re-attaches the index, then reads (`readOnlyArm`) or deletes-then-reads
(`deleteThenReadArm`). Both arms read a **bound** holder, so both take `getArm`'s `synced` branch — `getArmBound`'s seqlock
loop with EPOCH loads, not a bare `s.get()`.

| size | read only | delete+read | delta | ratio | ± |
| --: | --: | --: | --: | --: | --: |
| 5 | 20.7 | 38.4 | +17.7 | 1.85× | 0.5 |
| 13 | 21.3 | 50.3 | +29.0 | 2.36× | 0.7 |
| 30 | 21.2 | 56.0 | +34.8 | 2.64× | 0.9 |
| 50 | 20.1 | 55.9 | +35.7 | 2.77× | 0.8 |

**What this table is:** the cost of a delete **on a present key** — the hit path — including the shift and the index drop that
a hit necessarily causes. The wrapped control (`readOnlyWrapped` vs `deleteThenReadWrapped`) sits flat at 1.29× / 1.27× /
1.28× / 1.37×, so the growth with `n` is entirely the holder's shift. Use this table to answer "what does deleting from a
wide scope cost", **not** "what did the hygiene fix buy" — see below.

**What it cannot show:** the hit-path `dropIndex` change. On a **hit** the index must still be dropped, because `compact`
shifts every slot the sidecar holds. A hit cannot keep its index, so this table measures the path the hygiene change
deliberately leaves alone.

The fix is about the **miss** path. Measured separately (`tail-prefix.json` vs `tail-fixed.json`, jar-to-jar so the identical
O(n) miss scan cancels), reading the **tail** slot:

| size | miss+read, index dropped | miss+read, index kept | saving |
| --: | --: | --: | --: |
| 5 | 34.8 | 33.7 | −1.1 |
| 13 | 35.7 | 35.1 | −0.5 |
| 30 | 39.5 | 36.9 | −2.6 |
| 50 | 41.6 | 37.3 | **−4.4** |

**Small, monotone in `n`, and at the harness's resolution limit.** No single cell clears 2σ, but all four point the same way
and both controls (`readOnlyArm`, `hit+read`) sat flat across the two runs — the host did not move, so the consistent direction
is a real if small effect. It scales with `n` because a kept index answers in O(1) while a dropped one walks to the tail.

Do not read more into it than that. The case for the change is the invariant in *What the hygiene changed* below, not this
table: the rest tail terminates with a **guaranteed miss on every call**, and the saving compounds per call rather than per
key.



### Caveats on this capture, stated plainly

1. **`@Setup( Level.Invocation )` rebuilds the holder every invocation, and it dominates the measurement.** Both arms are
   refilled at `2 × size` puts plus two `bind()` calls, so every ns/op above includes a full construction. The allocation
   confirms it: **B/op is ~57 per slot and flat in `size`** (920 / 1,384 / 3,392 / 5,680 at `size=5/13/30/50`, i.e.
   `2 × size` puts × ~28 B). **No absolute ns/op in this section is a delete cost.** The ratios are sound because both arms
   carry the identical refill, and so are the ns deltas *if* the refill is the same in both — which the near-constant
   `removeWrapped` column (40.4–44.9 ns across every cell) is evidence for.
2. **`removeWrapped` is flat at ~41–45 ns across all 12 cells**, which is the control: a wrapped map's delete does not care
   about `n` or position. Every movement in the `removeBound` column is the shift.
3. **Delete-then-re-add, not bare delete.** The re-add goes to the tail, so the holder's next remove at a small index shifts a
   table that has drifted. Unchanged across arms, so it does not bias the ratio — but it is not a pure delete either.
4. **Still one box, one JDK.** Windows 11, 8 cpus, JDK 25.0.5.1 (Temurin), single-threaded. Nothing here says what a
   *concurrent* delete costs, and the synced lane's `EPOCH` fences are a different code path from the unbound one measured.


### What to do about it

- **The remove lane's own spec** is `kv-phase-14-remove-compact.md`. It records the fix: the fast path stops removing
  entirely (`resolveValuesFast` walks instead), the lane is quarantined into `resolveValuesSlow`, and the sidecar drop
  moves onto the hit path. Read that before designing anything that deletes.
- **Do not use the holder's delete in a loop** without measuring it first. If a code path deletes per iteration, that is a
  scan-and-shift per iteration.
- **`structDelete` on a wide scope is the case to worry about**, not the narrow one. At n=5 the shift is a handful of
  slots; at n=50 it is a 50-slot `System.arraycopy` per delete.

### What the hygiene changed

Three changes to `bench/KeyValueArrHashed.java`, gated on `bench.Verify` **PASS** (including the four arm-3 index arms: stale
index under concurrency, grow drops the index, reset clears it, index read storm):

1. **`dropIndex` is dropped only when it buys something.** `remove( Key )` no longer invalidates the index before scanning.
   The drop now sits inside the two `removeBound` hit blocks, and in the `h.map != null` branch of `remove` — which keeps an
   **unconditional** drop, because the sidecar indexes `hashes`/`data` and a map remove never shifts them.
2. **`compact( Holder, int )`** — the `n` parameter is gone; the body reads `x.count` itself.
3. **The synced twin is documented** in `compact`'s javadoc, with *change one, change the other*.

**The effect is on the miss path, and it is binary, not incremental.** Measured directly against the holder state:

| after… | index present | why |
| --- | :---: | --- |
| `attachSidecar` | yes | |
| a **hit** `remove` | **no** | `compact` shifts every slot the sidecar holds, so the index cannot survive |
| a **miss** `remove` | **yes** | nothing shifted, so there was nothing to invalidate |

Before the change every lane read `no`; after it, the third row is `yes`. That matters because the rest tail in
`UDFImpl.resolveValues` terminates with a guaranteed **miss** on every call — that miss was destroying the index for nothing.

**The shift lane did not move, which is the correct result** — none of the three touches the shift:

| | mean ratio delta | sd | n |
| --- | --: | --: | --: |
| `removeBound / removeWrapped`, before → after | **−0.029** | 0.064 | 12 |

Indistinguishable from zero, no systematic direction. The `removeWrapped` control sat flat at 41–44 ns across both runs, so the
host was stable; per-cell deltas ran −0.12 to +0.05.

**This is not a delete speedup.** The shift is still O(n) per remove and, against the shipped unlink, an
**unbound** holder is 0.77–1.35× a wrapped map depending on `n` and index (the 1.2–1.9× figure was the **bound** lane,
which the drain never runs). What changed is that a *miss* — which shifts nothing — no longer destroys an index it had no
reason to touch. Two independent costs; one fixed.

### The collapse: `compactShifted` — one body, measured free

The hygiene section above documented the synced twin with *change one, change the other*. That convention had already
failed once (the spike got the fix, `lucee8/core` did not), so the two bodies were collapsed into one:

```java
private void compactShifted( Holder x, int index, boolean synced )
```

The `synced` flag controls the epoch/fence/release-store bookkeeping; the shared body — `ARRAYCOPY_TAIL` gate, both
`arraycopy` calls, the scalar fallback, the `hs[last] = 0L` clear — exists once. Both call sites in `removeBound`
pass the constant, so the JIT folds the branch per site.

**Measured:** `test-output/delete-grid-collapsed.{json,txt}`, same parameters as the baseline (`-f 3 -wi 3 -i 3
-w 500ms -r 500ms`), 4 arms × 12 cells:

| arm | mean delta | verdict |
| --- | ---: | --- |
| `removeUnbound` | +0.3 ns | noise — mean \|σ\| = 1.5 |
| `removeBound` | +1.3 ns | all within 1σ combined error |
| `removeWrappedUnbound` (control) | +1.6 ns | not touched — harness noise |
| `removeWrapped` (control) | +1.1 ns | same |

The controls moved by the same amount as the real arms. The branch is under 1 ns at n≤50, next to a 50-slot
`arraycopy`. One body, source of truth, zero cost.

`delete-grid-collapsed.json` supersedes `delete-grid-unbound-v2.json` as the current baseline.

Compare script: `test-output/compare-collapse.py`.

### Commands

```sh
# the baseline grid above — RUN 2026-12-08. Invoke java directly and quote every -p.
# Do NOT drive this through run.bat from Git Bash: MSYS re-tokenises a batch file's arguments, so
# "size=5,13,30,50" arrives as size 5 13 30 50 and JMH dies with 'Unable to parse parameter string "size"'.
# run.bat is unchanged and works when invoked from cmd with properly quoted args.
java -jar target/benchmarks.jar -prof gc -rf json -rff test-output/delete-grid.json "DeleteBench\." \
	-p "size=5,13,30,50" -p "index=1,13,50" \
	-f 3 -wi 3 -i 3 -w 500ms -r 500ms \
	> test-output/delete-grid.txt

# the unbound lane — RUN 2026-12-08, capture delete-grid-unbound-v2. Same command; DeleteBench now carries four arms
# (removeUnbound / removeBound / removeWrapped / removeWrappedUnbound), so "DeleteBench\." picks them all up.
# The FIRST run of this (delete-grid-unbound.json) is CONTAMINATED: a shared @Setup(Level.Invocation) built all four
# structures, so every cell reported gc.alloc.rate.norm = 8280 B/op and -prof gc discriminated nothing. DeleteBench
# now uses one @Group per arm; allocation is per-arm (368 / 368 / 1056 / 176). Do not quote the first run.

# the phase-2 remove against the tombstone design, leg C
java -jar target/benchmarks.jar "ScanBench.(removePhase2|deleteReinsertShuffled)" \
	-p size=5,13,50 -p occupancy=13 \
	-f 2 -wi 3 -i 5 -w 500ms -r 500ms \
	> test-output/delete-vs-tombstone.txt
```

### The tombstone alternative, and why the shift exists

The shift is not an accident — it is what `TYPE_KV_LINKED` costs. `arguments` must iterate in declaration order, so the
holder compacts live pairs instead of tombstoning, because `ArgumentImpl.getE(int)` indexes positionally. `ScanBench`
carries the tombstone design (`deleteReinsertSidecar` / `deleteReinsertShuffled`) for the day that constraint is
revisited; against `removePhase2` in the same capture (`test-output/r49-legC-deletes.txt`) it is the comparison to run.


## fnValues: the `toFunctionValues` fill, scan vs blind vs reverse

**Status: measured twice — the 2026-12-07 capture is the broken baseline, the 2026-12-08 single capture is the
current word.** Three arms model the three ways `Caster.toFunctionValues` could pour a named-arg array into a fresh
holder: the shipped per-slot `put()` with its O(n²) duplicate scan, a blind append (no dedupe, the floor), and blind
append + one `dedupeLastWins()` reverse sweep (the `commitReverse()` candidate). All-distinct keys throughout; a
duplicate population moves the reverse arm's compaction but not the shape of the crossing.

**The first capture's reverse column lied.** The dedupe it ran was the backwards-packing loop whose inner scan
checked `[w+1, n)` - dead, uncompacted territory - so on all-distinct keys `w` never moved and every comparison hit
an empty range: the reverse arm measured blind + ~5 ns of overhead, the dedupe itself ~0 ns. The fixed dedupe
(forward mask scan + batch compaction, then re-written to the struct's overwrite semantics - earliest slot, last
value - and proven 11/11 against the LinkedHashMap reference through a `putBlind` fill) does the real O(n²) scan,
and the crossing it was supposed to produce never appears.

### Capture provenance

| | |
| --- | --- |
| files | `test-output/fnvalues-dedupe-fix.txt` (2026-12-08, current); `fnvalues-final.txt` + `fnvalues-small.txt` (2026-12-07, broken baseline) |
| class | `bench.SizingBench` — `fnValuesScan`, `fnValuesBlind`, `fnValuesReverse` |
| host | Windows 11 10.0, amd64, **8 cpus** |
| jdk | 25.0.5.1+2-LTS (Temurin) — the same JDK as the broken capture |
| flags | `-f 3 -wi 3 -i 3 -w 500ms -r 500ms -prof gc` (current); `-f 2 -wi 3 -i 3 -w 500ms -r 500ms` and `-f 2 -wi 5 -i 5 -w 1s -r 1s` (old) |
| sweep | default occupancy grid `0,1,3,8,13,15,50` (current); `1,2,3,5,8,10,13,25,50,100,200,300,500` (old) |

The holder is presized to `occupancy` so no cell triggers a `grow()`. The fill writes a boxed `Integer` per slot as
the cheapest stand-in for a `FunctionValueImpl` name+value pair. All three arms pay the same construction and the same
presize; the only difference is the fill's duplicate handling.

### The table — single capture, 2026-12-08

ns/op, average time. Bold is the fastest in the row.

| n | scan (shipped) | blind (floor) | reverse (fixed dedupe) | rev−scan | winner |
| --: | --: | --: | --: | --: | :--- |
| 0 | **7.19** ± 0.20 | 7.64 ± 0.49 | 7.96 ± 0.13 | +0.77 | scan |
| 1 | **12.97** ± 0.05 | 13.16 ± 0.26 | 13.75 ± 0.29 | +0.78 | scan |
| 3 | 26.17 ± 0.13 | **24.69** ± 0.61 | 28.07 ± 0.45 | +1.90 | blind |
| 8 | 62.61 ± 0.21 | **52.87** ± 0.85 | 63.06 ± 0.98 | +0.46 | blind |
| 13 | 100.79 ± 7.51 | **80.45** ± 0.57 | 101.36 ± 2.66 | +0.57 | blind |
| 15 | 112.08 ± 1.53 | **91.55** ± 1.58 | 117.36 ± 1.82 | +5.28 | blind |
| 50 | 412.89 ± 5.81 | **291.11** ± 4.15 | 484.42 ± 11.71 | +71.53 | blind |

### What it says

**1. Reverse never crosses scan.** It ties at n=8/13 (gaps of 0.46/0.57 ns, inside the error bars - at 13 the scan
cell's own ±7.51 is wider than the gap), then loses: +5.28 ns at 15, +71.53 ns (17%) at 50. The old table's
"reverse wins from n≥8" was the broken dedupe's empty-range scan, not the dedupe's cost.

**2. The O(n²) mask build is the whole cost.** All-distinct is both the common case and dedupe's worst case: every
live slot pays a full forward scan and finds nothing. The `dropped == 0` fast exit saves the compaction but not the
scan - at n=50 that is 1225 hash compares for a result of zero.

**3. Blind stays the floor.** 29% under scan at n=50 (291 vs 413 ns), with reverse tracking 1.66× blind there. The
reverse arm's remaining argument is a duplicate-heavy fill, where the compaction removes work for later slots - a
population the bench grid does not produce and no call site has shown yet.

### The broken baseline (2026-12-07)

Kept because it is the evidence of how the artifact hid. The reverse column was measured with the broken dedupe;
the scan and blind columns do not call dedupe and stand.

| n | scan (shipped) | blind (floor) | reverse (`commitReverse`) | rev−scan | winner |
| --: | --: | --: | --: | --: | :--- |
| 1 | **12.94** ± 0.04 | 12.96 ± 0.03 | 18.32 ± 0.03 | +5.38 | scan |
| 2 | 19.28 ± 0.03 | **18.59** ± 0.06 | 23.94 ± 0.06 | +4.67 | scan |
| 3 | 26.02 ± 0.06 | **24.10** ± 0.06 | 29.96 ± 0.06 | +3.94 | scan |
| 5 | 40.02 ± 0.10 | **35.20** ± 0.21 | 41.54 ± 0.17 | +1.52 | scan |
| 8 | 62.13 ± 0.11 | **52.09** ± 0.17 | 59.29 ± 0.11 | −2.84 | **reverse** |
| 10 | 75.32 ± 0.10 | **62.57** ± 0.17 | 70.54 ± 0.35 | −4.78 | **reverse** |
| 13 | 96.24 ± 0.40 | **80.12** ± 1.40 | 89.91 ± 5.52 | −6.33 | **reverse** |
| 25 | 189.07 ± 1.34 | **147.42** ± 2.27 | 160.31 ± 3.14 | −28.76 | **reverse** |
| 50 | 410.25 ± 5.70 | **288.84** ± 2.66 | 317.73 ± 3.74 | −92.52 | **reverse** |
| 100 | 971.11 ± 8.70 | **581.30** ± 10.95 | 641.20 ± 3.10 | −329.91 | **reverse** |
| 200 | 2853.14 ± 37.11 | **1213.26** ± 41.51 | 1307.51 ± 19.94 | −1545.62 | **reverse** |
| 300 | 5195.27 ± 70.20 | **1881.56** ± 49.97 | 1987.45 ± 8.21 | −3207.82 | **reverse** |
| 500 | 12454.46 ± 392.69 | **3102.51** ± 43.68 | 3331.58 ± 11.60 | −9122.89 | **reverse** |

The old read - threshold n≈6–7, "the margin only grows" (23% at n=50, 73% at n=500), the fit
`reverse: -12.98 + 6.672·n` - was built entirely on the ~0 ns dedupe. The fixed dedupe is O(n²) on the mask build,
the same shape as the shipped `putHolder` duplicate scan, so the reverse arm was never O(n) in the first place.

### Commands

```sh
# current - single capture, three arms, default occupancy grid
java -jar target/benchmarks.jar "SizingBench.fnValues" \
	-f 3 -wi 3 -i 3 -w 500ms -r 500ms -prof gc \
	-rf json -rff test-output/fnvalues-dedupe-fix.json \
	> test-output/fnvalues-dedupe-fix.txt

# broken baseline - large-n ladder + small-n floor (2026-12-07)
java -jar target/benchmarks.jar "SizingBench.fnValues" \
	-p occupancy=13,25,50,100,200,300,500 \
	-f 2 -wi 3 -i 3 -w 500ms -r 500ms \
	> test-output/fnvalues-final.txt

java -jar target/benchmarks.jar "SizingBench.fnValues" \
	-p occupancy=1,2,3,5,8,10 \
	-f 2 -wi 5 -i 5 -w 1s -r 1s \
	> test-output/fnvalues-small.txt
```

---

# CI rounds — what the GitHub runners measured, and where the captures live

**Ratios only, always.** A GitHub runner moves 10-20% between runs, which is bigger than most of the gaps
this repo resolves, so no absolute ns/op off a shared runner is quotable. Two cells from the SAME capture
cancel the host's systematic error, which is why `ci/matrix.awk` runs with `ratios=1` in the compare job.
Each round's merged tables land as the `perf-matrix` artifact (`matrix.md`); the per-leg captures are
`r<round>-<gate>` folders of `gate.txt` (host header), `rNN-<gate>.txt` (the full JMH capture) and
`alloc.txt`.

## Round 62 — arm3build + arm3unbound, 2026-12-05, JDK 25

**Status: measured. `test-output/ci/r62/`, four legs, every one `RC=0`.** Two gates, two runners each.

| leg | runner | cpu | vector flags |
| --- | --- | --- | --- |
| arm3build | `ubuntu-24.04-arm` | aarch64 nproc=4 (arm runners report no model name) | `PartialInlineSize=16 MaxVectorSize=16 UseSuperWord=true` |
| arm3build | `ubuntu-24.04` | Intel Xeon 6975P-C | `PartialInlineSize=32 MaxVectorSize=64 UseAVX=3 UseSuperWord=true` |
| arm3unbound | `ubuntu-24.04-arm` | aarch64 nproc=4 | `PartialInlineSize=16 MaxVectorSize=16 UseSuperWord=true` |
| arm3unbound | `ubuntu-24.04` | AMD EPYC 9V74 80-Core | `PartialInlineSize=0 MaxVectorSize=32 UseAVX=2 UseSuperWord=true` |

The two x86 legs landed on different runner hardware with different vector flags — that is exactly why the
read below stays in ratios. Sweep 5,8,13,30,50,100 (build) and 5,13,50,100 (unbound) · 1 shard ·
`-f 3 -wi 3 x 500ms -i 8 x 500ms` · `-prof gc` on every leg.

### arm3build — the fill legs

ns/op at 1 decimal, `*` = error bar >= 5% of the score (directional). Full grids in
`test-output/ci/r62/perf-matrix/matrix.md`.

**populate** (build from nothing), arm64 / x86:

| n | cursor | cursorSidecar | cursorSidecarIL | floorSidecarIL | holderCold |
| --: | --: | --: | --: | --: | --: |
| 5 | 31.0 / 24.1 | 41.0 / 27.5 | 38.8 / 26.7 | 52.5 / 37.0 | 37.7 / 28.7 |
| 13 | 58.7 / 48.8 | 79.0 / 60.8 | 83.6 / 64.8 | 83.6 / 55.9 | 61.4 / 42.1 |
| 50 | 200.7 / 173.7 | 274.1 / 256.1 | 286.1 / 214.5 | 315.1 / 187.8 | 232.5 / 166.7 |
| 100 | 378.7 / 331.4 | 509.9 / 487.1 | 524.6 / 418.1 | 680.2 / 447.3 | 474.2 / 322.3 |

**refill** (recycled holder), arm64 / x86:

| n | bare | cursorSidecar | cursorSidecarIL | floorSidecarIL | cursorILPub |
| --: | --: | --: | --: | --: | --: |
| 5 | 62.2 / 50.8 | 43.3 / 32.3 | 41.4 / 30.5 | 40.8 / 30.1 | 41.9 / 31.0 |
| 13 | 155.7 / 129.2 | 83.7 / 57.8 | 78.8 / 56.8 | 79.5 / 60.9 | 80.6 / 57.5 |
| 50 | 826.0 / 651.9 | 297.3 / 244.2 | 272.5 / 222.9 | 273.2 / 259.9* | 275.7 / 234.1* |
| 100 | 2175.9 / 1777.4 | 519.4 / 425.3 | 564.6* / 435.3 | 557.4* / 408.7 | 523.7 / 419.4 |

### The pooling verdict — `cursor / refillHolderBare`, same capture so the host cancels

Both cells on the SAME recycled holder: the beginBulk/endBulk window against the holder's own put loop.
This is the number phase 10 has to beat, and it is the cleanest ratio in the corpus:

| n | arm64 | x86 |
| --: | --: | --: |
| 5 | 0.50 | 0.48 |
| 8 | 0.45 | 0.39 |
| 13 | 0.38 | 0.38 |
| 30 | 0.29 | 0.33 |
| 50 | 0.24 | 0.27 |
| 100 | 0.17 | 0.19 |

**The window is 2.1-2.5x cheaper than the bare put loop at n=5, and 5-6x cheaper by n=100**, on both
microarchitectures, same direction, same shape. The ratio falls with n because the bare loop's cost grows
with the scan while the window's does not — the gap widens exactly where construction gets expensive.

### The allocation half (`-prof gc`, identical on both runners)

B/op per op at n=100, the size where the verdict is decided:

| cell | B/op at n=100 | note |
| --- | --: | --- |
| `populateHolderCursor` | **0.005** | the cursor fill allocates nothing |
| `refillCursorSidecar*` / `refillFloorSidecarIL` | 0.006-0.008 | refills are free, as designed |
| `refillHolderBare` | 0.025 | the bare put loop, still free |
| `populateCursorSidecar` | 528 | one sidecar node per slot |
| `populateHolderCold` | 1712 | the cold path's growth copies |
| `populateFloorSidecarInterleaved` | 2264 | the interleaved floor arms allocate the most |

The sidecar's fill cost is structural: `CursorSidecar` pays 48 B/op per slot batch (48/80/144/272/528 at
n=5..100, one allocation per 8 slots), `FloorSidecarInterleaved` 296 at n=5 rising to 2264. The cursor
fill wins on time AND allocates nothing — that combination is what makes it the shipping candidate.

### arm3unbound — the INDEX_THRESHOLD read

The bind() never called, so `getArm()` takes its unbound branch: no EPOCH load, no acquireFence. Phase 9's
census says the hot scopes are unbound, so the threshold decision has to come from here. arm64 / x86:

**scanHit**

| n | phase2Unbound | armLiveUnbound | armFloorUnbound |
| --: | --: | --: | --: |
| 5 | 5.8 / 6.7 | 6.0 / 7.3 | 6.1 / 7.3 |
| 13 | 6.9 / 7.8 | 6.2 / 7.2 | 6.2 / 7.2 |
| 50 | 12.3 / 13.1 | 6.4 / 7.6 | 6.4 / 7.6 |
| 100 | 17.9 / 19.2 | 6.2 / 7.4 | 6.2 / 7.4 |

**scanMiss**

| n | phase2Unbound | armLiveUnbound | armFloorUnbound |
| --: | --: | --: | --: |
| 5 | 5.4 / 6.7 | 4.8 / 5.4 | 3.9 / 3.1 |
| 13 | 8.1 / 9.4 | 5.0 / 5.0 | 5.0 / 5.0 |
| 50 | 18.0 / 18.6 | 4.9 / 5.2 | 4.9 / 5.2 |
| 100 | 26.1 / 28.4 | 4.9 / 5.3 | 4.9 / 5.3 |

**The arm is flat in n and the scan is not.** phase2Unbound walks 5.8 -> 17.9 (arm64) on a hit; the arms
hold 6.0-6.4. On a miss the scan walks 5.4 -> 26.1 while the arms sit at 4.8-5.0. The crossing is between
n=5 and n=13 on every cell — which is what INDEX_THRESHOLD's lower bound has to sit under, and it reads the
same on both microarchitectures with different vector flags. `armLive` and `armFloor` are a wash here; the
floor's advantage is on the miss at n=5 (3.9/3.1 vs 4.8/5.4) and nowhere else.

### What round 62 does not answer

- **The threshold itself.** r62 measures the unbound read, not the `capacityFor` band decision. The
  footprint gate (r62+ `gate=footprint`) carries the allocation half of that call.
- **Published writes.** Every arm3build cell is single-threaded and unbound; `cursorILPub` rides in the
  refill grid as the publishing control and moves nothing.
- **Absolute quotability.** The ratios are the verdicts; the ns columns are shape only.

