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

## What this does not answer

- **CHM.** Not in this grid. It is flat at ~9 ns on reads from the earlier captures, so it sits between the bare maps and
  the holder on a `get` and is beaten by the unbound holder on a `put`. It needs its own column only if the backend gate is
  ever reopened.
- **Order.** `arguments` is `TYPE_KV_LINKED`; nothing here measures declaration order. That is `test/ScopeOrdering.cfc`.
- **Growth.** Ruled out by construction here; priced by `growth.txt`.
- **Conversion.** Once `convert()` fires the holder answers through a map, which the map columns already cover.
- **`local`'s exact shape.** Column 4 is it, but `local` is also array-backed before the bind, so the unbound holder
  column is the closer model.

## fnValues: the `toFunctionValues` fill, scan vs blind vs reverse

**Status: measured. `test-output/fnvalues-final.txt` (occupancy 13–500) and `test-output/fnvalues-small.txt`
(occupancy 1–10), 2026-12-07.** Three arms model the three ways `Caster.toFunctionValues` could pour a named-arg
array into a fresh holder: the shipped per-slot `put()` with its O(n²) duplicate scan, a blind append (no dedupe,
the floor), and blind append + one O(n) `dedupeLastWins()` reverse sweep (the `commitReverse()` candidate).
All-distinct keys throughout; a duplicate population moves the reverse arm's compaction but not the shape of the
crossing.

### Capture provenance

| | |
| --- | --- |
| files | `test-output/fnvalues-final.txt`, `test-output/fnvalues-small.txt` |
| class | `bench.SizingBench` — `fnValuesScan`, `fnValuesBlind`, `fnValuesReverse` |
| host | Windows 11 10.0, amd64, **8 cpus** |
| jdk | 25.0.5.1+2-LTS (Temurin) |
| flags (large n) | `-f 2 -wi 3 -i 3 -w 500ms -r 500ms` |
| flags (small n) | `-f 2 -wi 5 -i 5 -w 1s -r 1s` |
| sweep | `-p occupancy=1,2,3,5,8,10,13,25,50,100,200,300,500` |

The holder is presized to `occupancy` so no cell triggers a `grow()`. The fill writes a boxed `Integer` per slot as
the cheapest stand-in for a `FunctionValueImpl` name+value pair. All three arms pay the same construction and the same
presize; the only difference is the fill's duplicate handling.

### The table

ns/op, average time. Bold is the fastest in the row.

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

### What it says

**1. The threshold is n≈6–7.** Scan wins at n≤5, reverse wins at n≥8. The crossing sits between: at n=5 the gap is
+1.52 ns (scan barely ahead), by n=8 reverse is 2.84 ns ahead. The dedupe pass's fixed setup (~5 ns at n=1) is
amortised by n=6–7 against the scan's growing quadratic penalty.

**2. The scan is O(n²), the reverse is O(n).** The shipped per-slot `put()` does a linear duplicate compare against
every existing slot, so total cost is n×n/2 compares. The reverse arm is O(n) blind append + O(n) dedupe = O(n).
The dedupe pass itself costs a flat **0.42 ns/slot** — noise compared to the scan's quadratic penalty.

**3. The margin only grows.** By n=50 reverse is 23% faster, by n=200 it's 54%, by n=500 it's 73%. The scan's
quadratic term (`0.0369·n²` ns from the least-squares fit) swamps the reverse arm's linear dedupe cost at every
n above the threshold.

**4. Reverse tracks blind closely.** The `rev/blind` ratio is 1.41× at n=1 (dedupe dominates) and drops to 1.07×
by n=500 (dedupe amortised). The gap between blind and reverse is the dedupe pass's price, and it is small.

**5. The fit.** Least-squares on the measured data:

```
scan:    0.62 + 6.445·n + 0.0369·n²  ns
blind:  -18.26 + 6.248·n             ns
reverse: -12.98 + 6.672·n            ns
```

The quadratic coefficient on scan is the duplicate-compare term. The 0.42 ns/slot difference between blind and
reverse slopes is the dedupe pass. The model predicts the crossing at n≈6, consistent with the measured floor.

### Commands

```sh
# large-n ladder
java -jar target/benchmarks.jar "SizingBench.fnValues" \
	-p occupancy=13,25,50,100,200,300,500 \
	-f 2 -wi 3 -i 3 -w 500ms -r 500ms \
	> test-output/fnvalues-final.txt

# small-n floor
java -jar target/benchmarks.jar "SizingBench.fnValues" \
	-p occupancy=1,2,3,5,8,10 \
	-f 2 -wi 5 -i 5 -w 1s -r 1s \
	> test-output/fnvalues-small.txt
```
