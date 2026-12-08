# KeyValueArrHashed — the op guide

What the holder is, what each op costs, and what a porter has to keep in sync. One section per op; every section names the bench that measures it. Approach history lives in [CHANGELOG.md](CHANGELOG.md) and the specs — this file is current numbers and the constraints they imply.

**The shape.** `hashes` — a `long[]` of cached 64-bit key hashes, `0L` meaning dead or empty; `data` — an `Object[]` of stride-2 pairs, key then value; `count` — live slots. No buckets, no nodes, no wrapper: a scan of a contiguous array. `TYPE_KV` is unordered; `TYPE_KV_LINKED` (`arguments`) iterates in declaration order because `ArgumentImpl.getE(int)` indexes positionally — that is what the delete lane's shift buys. `bind()` is a **publication** event, not an access trigger: unbound means never escaped (the drain's `values`, a pooled `newArgs` before recycle), synced means escaped, with readers outside the lock. The sidecar is a hash→slot index, built once `count` crosses `INDEX_THRESHOLD` (32), dropped by any op that shifts slots. The one shift body is `compactShifted( Holder, int, boolean )` — see the footgun under **remove**.

## How to read this guide

- Every section opens with a **measured by** block: bench file, methods, what each arm answers. Run the bench before trusting a number you did not measure yourself.
- Every table carries a provenance line: capture, host, JDK, flags, sweep. One line, no narrative.
- **CI numbers are ratios, always.** A GitHub runner moves 10–20% between runs — bigger than most of the gaps this repo resolves. Two cells from the SAME capture cancel the host's systematic error, which is why `ci/matrix.awk` runs with `ratios=1` in the compare job. A desktop capture needs no ratios — its absolutes are the point.
- Oracles before numbers: `bench.Verify` (38 state checks) and `bench.DedupeProbe` (11 key shapes against a `LinkedHashMap` reference, filled through `putBlind`). Both run by hand: `java -cp target/benchmarks.jar bench.Verify`.
- Two methodology limits, learned the hard way: a one-op cell cannot resolve sub-ns work — the fixed per-op cost dominates, which is why the `*Only` cells are retired — and `@Setup( Level.Invocation )` refills land as a constant level shift, not variance, so within-pair deltas are the readable quantity.
- `MapArr.get` is **two probes** (`containsKey` then `get`, because `null` means present-with-null). The `MapArr`-backed cells — `ReadBench`, `IteratorBench`, `DeleteBench`, `FootprintBench` — read ~2× inflated on lookups against a real `Map.get`; `ShapeBench` carries single-probe arms instead. `MapArr` was not changed: the null contract is load-bearing for those benches.

| your question | section |
| --- | --- |
| what does a write cost? | [put](#put) |
| what does a read cost? | [get](#get) |
| what does a template copy cost? | [copy](#copy) |
| what does a delete cost? | [remove](#remove) |
| what does a walk cost? | [enumeration](#enumeration) |
| what does a fill cost? | [populate](#populate) |
| what does a whole call shape cost? | dino / JFR — not this file |

**Three traps this guide sets:**

1. **A table where the holder loses looks the same as one where it wins.** Read the op before the number.
2. **A single-op benchmark is not a workload.** Every cell here is one operation on a freshly built structure. The production regression behind the remove lane was **10.7% of a recording** and invisible in this file, because the remove lane only hurts when a call shape does it in a loop.
3. **An invalidated cell stays marked, or goes.** The matrix's append cell measured overwrites; it is gone from the tables and its story lives under [put](#append--where-it-is-measured), because a grep for "put, append" should not find a trap first.

## Monitors and publication

Cross-cutting, because both get and put need them: what a wrapper costs and what `bind()` costs, measured as `bound − unbound` on the shape matrix.

*Provenance: `test-output/matrix-study/shape-matrix.txt` — ShapeBench, Windows 11, amd64, 8 cpus, JDK 25.0.5.1+2-LTS Temurin, `-f 2 -wi 3 -i 5 -w 500ms -r 500ms`, `size=5,8,13,30,50`, verify 20/20, 2026-11-29. Run: `./verify.bat` then `java -jar target/benchmarks.jar "ShapeBench\." -p size=5,8,13,30,50 -f 2 -wi 3 -i 5 -w 500ms -r 500ms`.*

Every wrapped cell, every op, every n: **16.0–18.0 ns.** The table size never enters it. Subtracting the bare map from its wrapped twin gives the monitor with no other term in it:

| op | bare `HashMap` | `HashMap` + sync | **monitor** |
| --- | --: | --: | --: |
| get, hit | 4.06 | 16.52 | **12.5** |
| get, miss | 2.65 | 16.07 | **13.4** |
| put, overwrite | 8.63 | 17.29 | **8.7** |
| put, append | 8.47 | 17.34 | **8.9** |

**A read through `Collections.synchronizedMap` costs ~13 ns of monitor. A write costs ~9 ns.** That is the number the "populate before publish" rule and the `makeSynchronized()` question have both been arguing with.

`bound − unbound` on the holder, the cleanest number in the capture:

| n | get hit | get miss | put overwrite |
| --: | --: | --: | --: |
| 5 | 1.54 | 1.05 | **16.53** |
| 13 | 2.05 | 1.10 | **17.24** |
| 30 | 1.76 | 1.24 | **17.46** |
| 50 | 2.01 | 1.19 | **14.63** |

**Readers pay 1–2 ns for publication; writers pay 14–17 ns.** The `lock()` + odd/even epoch is what a write costs once the scope escapes, flat in n because it is not scanning — a CAS, two epoch stores and the fences between them. The 16 is a coincidence of size with the 13 a monitor costs, not the same mechanism: the holder takes no monitor anywhere.

## put

**Measured by** `ShapeBench.putOverwrite*` (the matrix) · `ReadBench.put*` (+`*Contended`, the 16-thread lazy-lock inflation case) · `ScanBench.put*` (the n series against the three maps a scope binds into) · `SizingBench.putScan` / `putBlind` / `putBlindToggled` / `putBlindOnPooled` (construction) · `SizingBench.putHitAtN` / `putHitAtNBound` (the setBind cliff, sizes 0–1000) · `BindBench.bindFlag` vs `bindConvertAndWrap` (what bind buys, in isolation).

### PUT, overwrite (key present)

*Provenance: shape-matrix capture as above. ns/op, average time, `±` is the reported error. Bold is the fastest in the row.*

| n | holder bound | holder unbound | `HashMap` | HM sync | `LinkedHashMap` | LHM sync |
| --: | --: | --: | --: | --: | --: | --: |
| 5 | 21.91 ± 0.26 | **5.38 ± 0.29** | 8.63 ± 0.56 | 17.29 ± 1.07 | 8.77 ± 0.84 | 17.11 ± 0.33 |
| 8 | 22.22 ± 0.16 | **5.87 ± 0.16** | 8.48 ± 0.69 | 16.85 ± 0.30 | 8.71 ± 0.58 | 17.39 ± 1.12 |
| 13 | 23.37 ± 1.68 | **6.13 ± 0.20** | 9.34 ± 0.29 | 17.55 ± 1.28 | 8.77 ± 0.45 | 17.32 ± 0.43 |
| 30 | 25.42 ± 3.12 | **7.96 ± 0.68** | 10.31 ± 0.44 | 17.45 ± 0.41 | 9.71 ± 0.91 | 18.04 ± 1.43 |
| 50 | 25.28 ± 1.05 | **10.65 ± 0.67** | 9.34 ± 0.41 | 17.83 ± 1.10 | 9.60 ± 0.42 | 17.50 ± 1.12 |

**The unbound holder is the fastest write path in the matrix.** 5.38 ns at n=5 against 8.63 for a bare `HashMap` — 1.6× faster — and ahead of bare `HashMap` through n=30. No hash, no bucket, no wrapper: a scan of a contiguous array, and at scope sizes the scan is cheaper than the hash. `arguments` is 0–4 keys dominant, ~5.5 average, so production sits at the left edge of these tables, where the margin is largest.

Worst cell in the whole capture is `putOverwriteHolderBound` at n=30, ±3.12 on 25.42 (12%); everything else is under 9%, holder columns mostly 1–6%.

### The setBind cliff

`putHitAtNBound` vs `putHitAtN` — one ordinary put against a holder that already holds n: **22.36 vs 3.50 ns at n=0**. A bound put pays `lock()` + the odd/even epoch; an unbound put is a scan and two stores. The split is flat in n because neither side scans at n=0 — it is the publication cost of [monitors and publication](#monitors-and-publication), per write.

### Append — where it is measured

The matrix once carried a PUT-append cell. It measured **overwrites**: `absentKey()` cycled the key pool against a target that never removes, so after `size` invocations every key named was already present. It cannot be fixed, only removed: a steady-state append at a fixed `n` needs a key that has never been inserted **and** a target that never grows past `size` — those contradict for more than `size` operations. Every repair either wraps the key pool (same bug, longer fuse) or goes through `remove` (prices put-plus-remove, not append).

Append is measured instead, each mechanism isolated once:

| what | where | shape |
| --- | --- | --- |
| unpublished append, no scan | `SizingBench.putBlind` vs `putScan` | construction, `count == 0` invariant. Twice reproduced: −11.1% (n=13), −40.2% (n=50) on the shipped presize |
| append that triggers a resize | `growth.txt` | `grow()` priced separately |
| the absent-key scan itself | [get](#get-hit--get-miss) | a miss walks the whole holder; that is the scan an append pays |
| the published write cost | [put, overwrite](#put-overwrite-key-present) | `putOverwriteHolderBound` — `lock()` plus the epoch, no compaction noise |

Production never performs a published scanning append at steady state: construction appends are unpublished, and published writes are overwhelmingly overwrites.

### The construction gate

*Provenance: `test-output/phase6.txt` — `-p occupancy=0,1,4,13,50 -f 2 -wi 3 -i 3`, JDK 25.0.5, 2026-11-28. Every cell builds the holder and runs an n-iteration fill **inside** the op — end-to-end, not per-put, so directional only.*

| occ | `putScan` | `putBlind` | Δ blind | `templateCopy` | Δ template | `templateCopyLinked` |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 0 | 11.5 | 11.4 | 0 | 17.5 | +6.0 | 5.4 |
| 1 | 18.9 | 18.5 | −0.4 | 40.7 | +21.8 | 29.8 |
| 4 | 44.7 | 42.7 | −2.0 | 47.0 | +2.3 | 89.9 |
| 13 | 127.2 | 109.1 | −18.1 (−14%) | 77.1 | −39% | 265.1 |
| 50 | 642.1 | 400.9 | −241 (−38%) | 184.1 | −71% | 1013.2 |

`putBlind` is the fill's floor and it widens with n: −14% at 13, −38% at 50. `putBlindOnPooled` at n=0/1 (6.3 / 13.7) beats `putBlind` (11.4 / 18.5) — `reset()` beating `new`, the pool win on its own.

### The toggle

`putBlindToggled` vs no toggle, measured cleanly three times: **+0.18, +0.65, +0.06 ns/put** (`toggle-rebuilt.txt`, `round2-grid.txt`; n=50: 425.9 ± 7.5 vs 423.1 ± 15.0). The toggle is **below ~0.7 ns/put and has never reproduced as a consistent figure** — within noise of free, not 7.8% of the fill. Below n≈13 it measures as zero on every run because the branch is not what those fills spend time on.

## get

**Measured by** `ShapeBench.getHit*` / `getMiss*` (the matrix, single-probe arms) · `ReadBench.get*` / `getAt*` / `mixed*` / `readHeavy*` (+`*Contended`) · `ReadShapeBench.getHitMask` / `getHitScan` (mask vs scan) · `ScanBench.scanHit*` / `scanMiss*` (the n series against the three maps, incl. `*Unbound` and the arm cells) · `DeleteReadBench.readOnly*` / `missThenRead*` (the sidecar's read path).

### GET, hit / GET, miss

*Provenance: shape-matrix capture as above.*

| n | holder bound | holder unbound | `HashMap` | HM sync | `LinkedHashMap` | LHM sync |
| --: | --: | --: | --: | --: | --: | --: |
| 5 | 9.42 ± 0.53 | 7.88 ± 0.19 | **4.06 ± 0.41** | 16.52 ± 0.83 | 4.39 ± 0.71 | 16.26 ± 0.52 |
| 8 | 8.66 ± 0.58 | 6.79 ± 0.13 | **3.92 ± 0.23** | 16.06 ± 0.29 | 4.22 ± 0.17 | 16.24 ± 0.42 |
| 13 | 9.55 ± 0.60 | 7.50 ± 0.35 | **5.10 ± 0.30** | 16.21 ± 0.60 | 5.16 ± 0.24 | 16.56 ± 1.20 |
| 30 | 12.42 ± 0.48 | 10.66 ± 0.82 | **4.56 ± 0.10** | 16.56 ± 1.19 | 5.21 ± 0.39 | 16.52 ± 1.16 |
| 50 | 16.83 ± 0.74 | 14.82 ± 0.47 | **4.10 ± 0.26** | 16.52 ± 1.17 | 4.54 ± 0.25 | 16.12 ± 0.30 |

| n | holder bound | holder unbound | `HashMap` | HM sync | `LinkedHashMap` | LHM sync |
| --: | --: | --: | --: | --: | --: | --: |
| 5 | 5.76 ± 0.08 | 4.71 ± 0.24 | **2.65 ± 0.12** | 16.07 ± 0.55 | 2.72 ± 0.11 | 16.69 ± 1.26 |
| 8 | 6.58 ± 0.41 | 5.46 ± 0.18 | **2.60 ± 0.16** | 16.85 ± 1.07 | 2.67 ± 0.21 | 16.05 ± 0.08 |
| 13 | 7.28 ± 0.84 | 6.18 ± 0.46 | 3.30 ± 0.27 | 16.08 ± 0.11 | **2.50 ± 0.05** | 16.70 ± 1.14 |
| 30 | 10.41 ± 0.28 | 9.17 ± 0.62 | 2.86 ± 0.16 | 16.62 ± 1.08 | **2.53 ± 0.15** | 16.27 ± 0.62 |
| 50 | 15.19 ± 0.51 | 14.00 ± 0.71 | 2.42 ± 0.16 | 16.07 ± 0.30 | **2.56 ± 0.17** | 17.16 ± 1.28 |

**Reading is the holder's weakest op, and it never wins.** Bare `HashMap` reads at 4.1–5.1 ns regardless of n — a hash and a bucket probe do not care how many entries there are. The holder goes 7.88 → 14.82 (unbound) and 9.42 → 16.83 (bound): **1.9× to 3.6× slower than an unwrapped map at every size measured.** Against the wrapped shapes a scope actually uses, the unbound holder is 2.1× faster at n=5 and a **wash at n=50** — the read advantage is entirely "two monitors saved", and it evaporates by n≈50 as the scan catches up. Against the sync maps the crossover is n≈50 (the old "wins to n≈256" read came from the `MapArr`-inflated baseline — see [how to read](#how-to-read-this-guide)).

**Hit and miss are the same operation above ~50 keys.** The maps save ~40% on a miss at every n — the found path is what a miss skips. The holder saves only 6% by n=50, because `matchMask` builds the whole n-long mask whether the key is present or not. A holder read has no miss fast-path: it scans the same array, it just finds no set bits at the end. That is why `structKeyExists` on a wide scope is not cheaper than its `get`.

### The sidecar — the INDEX_THRESHOLD read

*Provenance: CI round 62, 2026-12-05, JDK 25, arm64 + x86 legs (two different x86 runners, Xeon 6975P-C and EPYC 9V74, different vector flags — hence ratios and shape, not absolutes). `bind()` never called, so `getArm()` takes its unbound branch: no EPOCH load, no acquireFence. Sweep 5,13,50,100 · `-f 3 -wi 3 × 500ms -i 8 × 500ms` · `-prof gc`.*

The arm is flat in n and the scan is not. arm64 / x86:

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

phase2Unbound walks 5.8 → 17.9 (arm64) on a hit; the arms hold 6.0–6.4. On a miss the scan walks 5.4 → 26.1 while the arms sit at 4.8–5.0. **The crossing is between n=5 and n=13 on every cell** — which is what INDEX_THRESHOLD's lower bound has to sit under — and it reads the same on both microarchitectures with different vector flags. `armLive` and `armFloor` are a wash here; the floor's advantage is on the miss at n=5 and nowhere else.

### The sidecar invariant

The index is built once `count` crosses 32 and survives exactly the ops that do not shift slots. Measured directly against the holder state:

| after… | index present | why |
| --- | :---: | --- |
| `attachSidecar` | yes | |
| a **hit** `remove` | **no** | `compactShifted` shifts every slot the sidecar holds, so the index cannot survive |
| a **miss** `remove` | **yes** | nothing shifted, so there was nothing to invalidate |

The `h.map != null` branch keeps an **unconditional** drop: the sidecar indexes `hashes`/`data`, and a map remove never shifts them — the "`compact` shifts every index" justification is the arr path's only. The invariant matters because the rest tail in `UDFImpl.resolveValues` terminates with a guaranteed **miss** on every call — that miss was destroying the index for nothing, and the saving compounds per call.

### A delete costs the read that follows it

*Provenance: `test-output/delete-read-grid.json` — DeleteReadBench, same host/JDK as the delete grid, `-f 3 -wi 3 -i 3`, 2026-12-08. Each invocation rebuilds the holder, re-attaches the index, then reads (`readOnlyArm`) or deletes-then-reads (`deleteThenReadArm`). Both arms read a **bound** holder, so both take `getArm`'s synced branch — the seqlock loop with EPOCH loads, not a bare `s.get()`.*

| size | read only | delete+read | delta | ratio | ± |
| --: | --: | --: | --: | --: | --: |
| 5 | 20.7 | 38.4 | +17.7 | 1.85× | 0.5 |
| 13 | 21.3 | 50.3 | +29.0 | 2.36× | 0.7 |
| 30 | 21.2 | 56.0 | +34.8 | 2.64× | 0.9 |
| 50 | 20.1 | 55.9 | +35.7 | 2.77× | 0.8 |

This is the cost of a delete **on a present key** — the hit path — including the shift and the index drop a hit necessarily causes. The wrapped control (`readOnlyWrapped` vs `deleteThenReadWrapped`) sits flat at 1.29× / 1.27× / 1.28× / 1.37×, so the growth with `n` is entirely the holder's shift.

It cannot show the miss-path fix: on a **hit** the index must still be dropped, because the shift moves every slot the sidecar holds. The fix is about the **miss**, measured separately (`tail-prefix.json` vs `tail-fixed.json`, jar-to-jar so the identical O(n) miss scan cancels), reading the **tail** slot:

| size | miss+read, index dropped | miss+read, index kept | saving |
| --: | --: | --: | --: |
| 5 | 34.8 | 33.7 | −1.1 |
| 13 | 35.7 | 35.1 | −0.5 |
| 30 | 39.5 | 36.9 | −2.6 |
| 50 | 41.6 | 37.3 | **−4.4** |

Small, monotone in `n`, at the harness's resolution limit — no single cell clears 2σ, but all four point the same way and both controls sat flat across the two runs. It scales with `n` because a kept index answers in O(1) while a dropped one walks to the tail. Do not read more into it than that: the case for the change is the [invariant](#the-sidecar-invariant), not this table.

## copy

**Measured by** `SizingBench.templateCopy` / `templateCopyLinked` / `templateCopyWithBuild` / `templateCopyWithDistinctKeys` · `PopulateBench.populateTemplateCopy` · map controls `SizingBench.presizedDirectFill` / `presizeExact` (a fresh map sized so it never rehashes, filled once — the production shape; `templateCopyLinked` clones a template map, which nobody does).

### The amortisation question

`templateCopyWithBuild` builds the template inside the op, so:

- `templateCopyWithBuild − templateCopy` is the **one-time build cost**;
- `B / ( putScan − templateCopy )` is the **call count at which caching pays**, B being the build cost.

### The numbers

*Provenance: construction gate as under [put](#the-construction-gate) — end-to-end, directional only; plus `jdk25-grid.txt` / `jdk27-grid.txt` (25.0.5.1+2 vs 27.0.1.0.2+1, both Temurin, both `UseAVX=3`/`MaxVectorSize=64`/`UseSuperWord=true`, 2026-11-29).*

| occ | `templateCopy` (JDK 25) | `templateCopy` (JDK 27) |
| --: | --: | --: |
| 0 | 17.7 ± 0.3 | 18.1 ± 0.4 |
| 1 | 44.3 ± 6.1 | 32.2 ± 1.5 |
| 4 | 45.0 ± 1.7 | 39.5 ± 1.2 |
| 13 | 68.8 ± 2.1 | 63.0 ± 3.3 |
| 50 | 183.2 ± 8.1 | 180.4 ± 5.2 |

Templates are mildly better on 27 at small n (−12% at 4, −8% at 13) — not enough to move a crossover. **The threshold is not a C2-version property**: every n=13 and n=50 cell is identical inside the bars across 25/27.

### The map controls are not fair comparisons

`presizedDirectFill` and `templateCopyLinked` both pay `Key.hashCode()` per entry where the holder pays one cached `long`. Neither is a fair "template" comparison against `templateCopy` — read them as "the map path", never as the holder's peer. `presizedDirectFill` at n=50: 555.6 ± 37.7 (JDK 25) vs `templateCopy` 183.2 ± 8.1.

## remove

**Measured by** `DeleteBench.removeUnbound` / `removeBound` (the holder, the two lanes) · `removeWrapped` / `removeWrappedUnbound` (controls — the bound `LinkedHashMap` unlink is the shipping baseline; the unbound wrapped arm is "a naive array delete", never the holder's peer, because `MapArr` has no `ARRAYCOPY_TAIL` path) · `DeleteReadBench.deleteThenRead*` / `missThenRead*` (the sidecar interaction — numbers under [get](#a-delete-costs-the-read-that-follows-it)) · `ShapeBench.delete*` (the CI delete gate) · `ScanBench.removePhase2` / `deleteReinsertSidecar` / `deleteReinsertShuffled` (the tombstone revisit).

`DeleteBench` says so in its own header: *"the cost the design adds that today does not have: compaction on delete."* Today's bound scope deletes from a wrapped `LinkedHashMap`, which unlinks in O(1) and shifts nothing. The holder shifts the whole tail.

### The lane matters more than the headline

Every number in the older tables called `bind()` in its refill, so it measured the **synced** lane — epoch + `setRelease` fences on top of the shift. The drain (`UDFImpl.resolveValues`) runs the **unbound** lane, which pays no fences: **~16 ns cheaper per delete, flat across all 12 cells**. Against the shipped `LinkedHashMap` unlink the unbound holder is **0.77–1.35×** — it *wins* in 7 of 12 cells, and only loses when the delete index sits in the head of a wide scope. The bound-lane tables are still correct **as bound** — the published-scope question, not the drain's.

### The numbers

*Provenance: `test-output/delete-grid.json` / `.txt` — DeleteBench, Windows 11, 8 cpus, JDK 25.0.5.1 Temurin, `-f 3 -wi 3 -i 3 -w 500ms -r 500ms -prof gc`, `size=5,13,30,50` × `index=1,13,50`, 2026-12-08. The collapsed-baseline capture `delete-grid-collapsed.json` supersedes `delete-grid-unbound-v2.json`; compare script `test-output/compare-collapse.py`.*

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

And the holder's penalty in ns, what the shift actually costs on top of the wrapped map:

| size | idx=1 | idx=13 | idx=50 |
| --: | --: | --: | --: |
| 5 | 13.9 | 8.6 | 9.2 |
| 13 | 25.2 | 9.0 | 11.4 |
| 30 | 32.7 | 25.2 | 13.5 |
| 50 | **36.8** | **36.6** | 17.9 |

**Monotone in both directions, exactly as the shift model predicts.** The penalty grows with `n` (more slots to shift) and shrinks as `index` moves to the tail (`tail = n − 1 − index` gets shorter). `(50, idx=1)` shifts 49 slots and costs **36.8 ns**; `(5, idx=50)` clamps to the tail slot and costs **9.2 ns** — the `index=50` on `size=5` clamps to `targetIdx = 4`, which is why the `size=5` row is flat.

Both arms are delete-then-re-add (`remove( keys[ targetIdx ] )` then `put( keys[ targetIdx ], index )`), so the number covers a remove *and* an append, and both arms pay it.

### Cross-arch / JDK — CI round 70

*Provenance: run `48127226621`, `gate.sh gate delete`, 4 legs = arm64/x86 × JDK 25/27, `SHARDS=4`, all four legs green. Ratios only, per the standing rule — a GitHub runner moves 10–20% between runs. Both legs of the ratio come from the SAME capture, so the host's systematic error cancels. Absolute ns are in the artifacts, not here.*

The earlier rounds could not produce this table. r66 (footprint) and r68 (delete) both failed every leg with `measured 0 cell/size rows`, and r69 failed its verify legs — all three for reasons that had nothing to do with the measurements. r70 is the first round whose gate counted its own rows.

`deleteHolderBare` is the unbound lane, `deleteHolderBound` the published one, both divided by a plain `LinkedHashMap` from the same capture. Each cell is remove + re-add, so the ratio prices the shift against an O(1) unlink.

| size | arm 25 bare | arm 25 bound | arm 27 bare | arm 27 bound | x86 25 bare | x86 25 bound | x86 27 bare | x86 27 bound |
| --: | --: | --: | --: | --: | --: | --: | --: | --: |
| 5 | 1.09× | 3.49× | 1.55× | 5.10× | 1.26× | 1.53× | 1.25× | 1.40× |
| 8 | 1.40× | 4.23× | 1.98× | 6.45× | 1.59× | 1.72× | 1.68× | 1.83× |
| 13 | 1.09× | 2.52× | 1.40× | 3.75× | 1.32× | 1.36× | 1.14× | 1.34× |
| 18 | 1.15× | 2.60× | 1.56× | 3.89× | 1.37× | 1.55× | 1.14× | 1.32× |
| 22 | 1.23× | 2.66× | 1.66× | 3.91× | 1.42× | 1.27× | 1.21× | 1.33× |
| 26 | 1.32× | 2.72× | 1.82× | 3.85× | 1.68× | 1.57× | 1.36× | 1.53× |
| 30 | 1.37× | 2.76× | 1.89× | 4.03× | 1.67× | 1.83× | 1.38× | 1.59× |
| 50 | 1.72× | 3.22× | 2.43× | 4.51× | 1.99× | 2.13× | 1.62× | 1.74× |
| 100 | 2.61× | 4.33× | 3.64× | 6.12× | 2.53× | 2.64× | 2.52× | 2.53× |

**Four things the table says, in the order they matter.**

1. **The bound lane is 2.5–6.5× a `LinkedHashMap` unlink across every cell on every leg.** That is not a runner artefact — it repeats on four independent hosts and two JDKs. A published scope that deletes is strictly worse than what ships today. The unbound lane is 1.1–3.6×, also worse everywhere, but the gap is a different size.
2. **The new sizes 18/22/26 sit on the same monotone curve as 13/30/50**, so the sweep widening did not reveal a knee — the cost is a shift over the tail, and it is smooth in `n`.
3. **Absolute ns track the `size` sweep on both jets, but the ratio does not move with the host.** arm→x86 changes the absolute by up to 1.5× (`HolderBare` at n=5 is 28.8 ns on arm25 and 42.5 ns on x86_25) while the ratio at that size stays 1.09 vs 1.26. That is the cancellation the ratios-only rule is for.
4. **JDK 27 is slower than 25 on ARM, faster on x86.** arm25/n=5 bare is 1.09×, arm27 1.55×; x86_25 is 1.26×, x86_27 1.25×. One dispatch, one host each — this is a direction to re-measure, not a conclusion about JDK 27.

**This contradicts the 0.77–1.35× recorded in [the numbers](#the-numbers) above and the contradiction is not resolved.** That table is `DeleteBench`, this one is `ShapeBench`: different refills, and `DeleteBench` compares against `removeWrappedUnbound`/`removeWrapped` (`MapArr`), not against a plain `Lhm`. `MapArr` has no `ARRAYCOPY_TAIL` path, so a `DeleteBench` ratio prices two different algorithms; a `ShapeBench` `Lhm` column prices the same op on a genuinely shipping structure. **Read the `ShapeBench` table as the shipping comparison and the `DeleteBench` table as the lane comparison** — they answer different questions and neither supersedes the other. What is NOT in doubt is the direction: both say the holder's delete costs more than an unlink, and only the magnitude moves.

### Why it matters more than its share of the workload

A single delete is not the risk. The risk is the shape that deletes a lot, and there are three known ones:

| shape | who | why it hurts |
| --- | --- | --- |
| the drain | `UDFImpl.resolveValues` — `values.remove( name, _null )` per declared arg | removes every declared key from a transient struct: O(n²) in the arg count, on **every** UDF call with arguments |
| the rest tail | `while ( values.remove( ArgumentIntKey.init( pos ), _null ) != _null )` | `k + 1` scans of a shrinking array from index 0 — O(k·n), and the terminating miss has no hit to pay for it |
| `structDelete` in a loop | CFML application code | plain O(n) per delete, O(n²) to drain a scope |

The drain is measured on the production workload and it is not small: in the kvonly2 soak round `compact` was **6.1% of the whole recording** and the remove lane together **~10.7%** — 9.9% of it the unbound lane, the one the drain actually runs.

### Caveats, stated plainly

1. **`@Setup( Level.Invocation )` rebuilds the holder every invocation, and it dominates.** Both arms refill at `2 × size` puts plus two `bind()` calls, so every ns/op includes a full construction: **B/op is ~57 per slot, flat in `size`**. **No absolute ns/op in this section is a delete cost.** The ratios are sound because both arms carry the identical refill, and so are the ns deltas *if* the refill is the same in both — which the near-constant `removeWrapped` column (40.4–44.9 ns across every cell) is evidence for.
2. **`removeWrapped` is flat at ~41–45 ns across all 12 cells** — the control. A wrapped map's delete does not care about `n` or position. Every movement in the `removeBound` column is the shift.
3. **Delete-then-re-add, not bare delete.** The re-add goes to the tail, so the holder's next remove at a small index shifts a table that has drifted. Unchanged across arms, so it does not bias the ratio — but it is not a pure delete either.
4. **One box, one JDK, single-threaded** (until round 68 lands). Nothing here says what a *concurrent* delete costs, and the synced lane's EPOCH fences are a different code path from the unbound one.

### The footgun — `compactShifted`, one body by design

**The porting constraint, not a refactor note.** The shift body existed **twice** — an unbound plain-store `compact( Holder, int )` and a synced inline shift inside `removeBound` — the duplication being the concurrency contract, not laziness: unbound has no concurrent reader, so plain stores suffice. Two copies of one algorithm, both gated on `ARRAYCOPY_TAIL` (12), kept in step by a javadoc convention that said *change one, change the other*. **The convention had already failed once: the spike got the hygiene, `lucee8/core` did not.** A fix lands twice or lands half.

The fix is one body:

```java
private void compactShifted( Holder x, int index, boolean synced )
```

The `synced` flag controls the epoch/fence/release-store bookkeeping; the shared body — `ARRAYCOPY_TAIL` gate, both `arraycopy` calls, the scalar fallback, the `hs[last] = 0L` clear — exists once. Both call sites in `removeBound` pass the constant, so the JIT folds the branch per site. Measured: the branch costs nothing —

| arm | mean delta | verdict |
| --- | ---: | --- |
| `removeUnbound` | +0.3 ns | noise — mean \|σ\| = 1.5 |
| `removeBound` | +1.3 ns | all within 1σ combined error |
| `removeWrappedUnbound` (control) | +1.6 ns | not touched — harness noise |
| `removeWrapped` (control) | +1.1 ns | same |

The controls moved by the same amount as the real arms. Under 1 ns at n≤50, next to a 50-slot `arraycopy`. One body, source of truth, zero cost.

**The two populations, and why the flag exists:**

| | unbound (`synced=false`) | synced (`synced=true`) |
| --- | --- | --- |
| who | never published: the drain's `values`, a pooled `newArgs` before recycle | anything escaped, or a pooled scope republished |
| concurrency | none — plain stores suffice | readers outside the lock: odd/even `EPOCH`, `storeStoreFence`, `ELEMENT`/`COUNT` `setRelease` |
| fix cost | cheap — no fences, no epoch | the concurrency contract; every fence statement is load-bearing |

**Rules for the port:**

1. **Lift from the spike, not from core.** Core still carries the old shape — `compact( Holder, int, int )` taking `n`, `dropIndex` hoisted into `remove(Key)`. Lifting from core puts the fix in twice, differently.
2. **Order of landing is the trap.** Hygiene lift first (hit-path `dropIndex`, `compact` without `n`), then the collapse against the lifted shape, then port the collapsed body back and make `resolveValuesSlow`'s copy read from it. Collapse first and you unify the *old* shape, and the lift has to re-split it.
3. **The sidecar invariant travels with it** — hit-path drop only, `h.map != null` keeps its unconditional drop. See [the invariant](#the-sidecar-invariant).

**Both rules executed 2026-12-08** — the port landed in core's working copy, built, and benched: §The port landed below.

### The port landed — the lane is the lane

*2026-12-08. The port above is done and benched: hygiene + collapse lifted from the spike into `lucee8/core`'s working copy (`KeyValueHolder.java`, branch `LDEV-7005-scopebind-option1`), built as `kvphase14-removecollapse` (sha `e2e1cb62`), run paired against `9-14-base-args` on dino — testlab `tests-args`, jdk25 `vt`, `--jfr soak-jit`, session `testlab-26-12-08_19-14-jfr`, preflight clean, all 200s.*

**Smoke:** 9 of 9 indicative rps cells negative, mean **−12.3%**, worst `args-argcoll-second` −21.8%. Same shape as kvonly2's −19/20 — the collapse did not recover the birth site.

**JFR round** — the six arm frames, frame-search; base and build are the pair, kvonly2 the earlier capture:

| frame | base (sre) | kvonly2 | removecollapse |
| --- | ---: | ---: | ---: |
| compact / compactShifted | 41 | 2,100 | **2,746** |
| removeBound | 4 | 904 | 649 |
| remove | 0 | 718 | 168 |
| resize / grow | 200 | 1,170 | 1,283 |
| **total** | **245** | **4,892** | **4,846** |

- `--by-caller 1`: **2,746 of 2,746 `compactShifted` samples, 100%, from `removeBound`** — `removeBound <- remove <- StructImpl.remove <- UDFImpl.resolveValues <- defineArguments <- fillArguments`. The drain's per-key removes never went away; the collapse gave the shift one body and the samples moved with it.
- **Base pays 245 across all arms** — the untouched jar barely touches compaction. The lifecycle (birth site + drain) added ~4,600 samples base does not pay, 11% of the build's recording. That is the −12.3%, frame for frame.
- `resize`/`grow` stays at 1,283 — the pour-side half, vanishes only with the pour fix.
- Pair-diff corroboration: `compactShifted` picks up 10 new REINTERPRET/unstable_if deopts; allocs `KeyValueHolder$Holder` +226%, `long[]` +217%, `Object[]` +208%; GC pause −7% (fewer, bigger cycles — the smoke's signature).

**Verdict:** the collapse is the refactor it claimed to be — one body, zero cost, lane unmoved. The lane is what **step 5 (design C, `resolveValuesFast`)** deletes: the walk, no removes, the lane quarantined into `resolveValuesSlow`. Spec: `kv-phase-14-remove-compact.md` (lucee-projects, `runtime/scope-pool/`) §Progress log, port entry. Reports beside the JFR: `<capture>/jfr/jdk25-vt-r1-{pair-diff,arm-frames,compactshifted-drill}.txt`.

### The tombstone alternative, and why the shift exists

The shift is not an accident — it is what `TYPE_KV_LINKED` costs. `arguments` must iterate in declaration order, so the holder compacts live pairs instead of tombstoning, because `ArgumentImpl.getE(int)` indexes positionally. `ScanBench` carries the tombstone design (`deleteReinsertSidecar` / `deleteReinsertShuffled`) for the day that constraint is revisited; against `removePhase2` in the same capture (`test-output/r49-legC-deletes.txt`) it is the comparison to run.

### What to do about it

- **The remove lane's own spec** is `kv-phase-14-remove-compact.md`: the fast path stops removing entirely (`resolveValuesFast` walks instead), the lane is quarantined into `resolveValuesSlow`, and the sidecar drop moves onto the hit path. Read that before designing anything that deletes.
- **Do not use the holder's delete in a loop** without measuring it first. If a code path deletes per iteration, that is a scan-and-shift per iteration.
- **`structDelete` on a wide scope is the case to worry about**, not the narrow one. At n=5 the shift is a handful of slots; at n=50 it is a 50-slot `System.arraycopy` per delete.

### Commands

```sh
# the delete grid. Invoke java directly and quote every -p.
# Do NOT drive this through run.bat from Git Bash: MSYS re-tokenises a batch file's arguments, so
# "size=5,13,30,50" arrives as size 5 13 30 50 and JMH dies with 'Unable to parse parameter string "size"'.
java -jar target/benchmarks.jar -prof gc -rf json -rff test-output/delete-grid.json "DeleteBench\." \
	-p "size=5,13,30,50" -p "index=1,13,50" \
	-f 3 -wi 3 -i 3 -w 500ms -r 500ms \
	> test-output/delete-grid.txt

# the phase-2 remove against the tombstone design
java -jar target/benchmarks.jar "ScanBench.(removePhase2|deleteReinsertShuffled)" \
	-p size=5,13,50 -p occupancy=13 \
	-f 2 -wi 3 -i 5 -w 500ms -r 500ms \
	> test-output/delete-vs-tombstone.txt
```

DeleteBench carries one `@Group` per arm so allocation is per-arm (368 / 368 / 1056 / 176 B/op). The first unbound capture (`delete-grid-unbound.json`) is **contaminated** — a shared `@Setup( Level.Invocation )` built all four structures, every cell reported 8280 B/op, `-prof gc` discriminated nothing. Do not quote the first run.

## enumeration

**Measured by** `IteratorBench.entryHolder` / `entryLinked` / `keysArray` (the walk a bound scope hands to `for-in` / `structEach`) · `ShapeBench.getHitStride2*` (the stride-2 read) · `ReadBench.keys*` / `getAt*` (positional read — `structKeyArray()`, 0-based, `NOT_FOUND` past the end, as the holder is).

### The walk

*Provenance: `test-output/iterator.txt` — IteratorBench, `-f 2 -i 2`, Java 21, 2026-11-27.*

| size | `entryHolder` | `entryLinked` | `keysArray` | holder B/op | linked B/op | keys B/op |
| --: | --: | --: | --: | --: | --: | --: |
| 1 | 2.21 | 1.46 | 4.88 | ~0 | ~0 | 24 |
| 8 | 13.29 | 10.05 | 11.49 | ~0 | ~0 | 48 |
| 13 | 18.97 | 16.71 | 16.34 | ~0 | ~0 | 72 |
| 50 | 75.27 | 62.04 | 53.60 | ~0 | ~0 | 216 |

The bar is `LinkedHashMap`, which hands back the live `Node` and allocates nothing. The reused `Entry` meets it — `gc.count` ~0 at every size. The holder walks **1.21–1.52× slower** than the linked map, which is the epoch re-validation per step; it costs less than `keysArray` allocates, and `keysArray` is slower than the holder at 1 and 8 while paying 24–216 B/op for the key array.

### The guarantee

Declaration order, one reused `Entry`, one validated `getAtPair` per step. `TYPE_KV_LINKED` is what makes it a guarantee rather than a hope — and it is the same order the delete lane's shift preserves.

## populate

**Measured by** `PopulateBench.*` — the `populate*` / `refill*` grids (cursor window, sidecar fills, recycled-holder refills) · `SizingBench.fnValuesScan` / `fnValuesBlind` / `fnValuesReverse` (the fill arms) · `SizingBench.presizeExact` / `presizeFloor16` / `lazyStart` / `constructEmpty` (initial capacity) · `BindBench.bindFlag` / `bindConvertAndWrap` · oracles `DedupeProbe` / `Verify`.

### The two fills, and the contract

`putHolder` is the scanning fill: per-slot `put`, duplicates resolved by a linear scan, overwrite in place — **first position, last value**. `putBlind` is the floor: append, no scan, no dedupe. `dedupeLastWins()` is the blind fill's cleanup half, and its contract is the struct's:

- **Earliest occurrence survives at its own slot, carrying the LAST value.** Every later occurrence dies. Dedupe only ever runs after a blind fill — its job is to reproduce what `putHolder`'s scan would have produced.
- Confirmations walk ascending, so each confirmed match copies its value into the surviving slot before nulling itself — the last confirmation's value is the one that lands, no separate last-occurrence search.
- A slot a previous step nulled reads dead (`hs[i] == 0L`) and is skipped; `dropped == 0` fast-exits before compaction.
- Oracle: `DedupeProbe`, **11/11** against the `LinkedHashMap` reference through a `putBlind` fill. The probe's earlier `put` fill masked every duplicate — `putHolder` deduped in place before dedupe ever saw them — which is how a broken dedupe once measured ~0 ns.

### fnValues: scan vs blind vs reverse

*Provenance: `test-output/fnvalues-dedupe-fix.txt` — SizingBench.fnValues*, Windows 11, 8 cpus, JDK 25.0.5.1 Temurin, `-f 3 -wi 3 -i 3 -w 500ms -r 500ms -prof gc`, occupancy grid `0,1,3,8,13,15,50`, 2026-12-08. The holder is presized to `occupancy` so no cell triggers a `grow()`; the fill writes a boxed `Integer` per slot. All three arms pay the same construction and presize; the only difference is the fill's duplicate handling. All-distinct keys throughout.*

| n | scan (shipped) | blind (floor) | reverse (fixed dedupe) | rev−scan | winner |
| --: | --: | --: | --: | --: | :--- |
| 0 | **7.19** ± 0.20 | 7.64 ± 0.49 | 7.96 ± 0.13 | +0.77 | scan |
| 1 | **12.97** ± 0.05 | 13.16 ± 0.26 | 13.75 ± 0.29 | +0.78 | scan |
| 3 | 26.17 ± 0.13 | **24.69** ± 0.61 | 28.07 ± 0.45 | +1.90 | blind |
| 8 | 62.61 ± 0.21 | **52.87** ± 0.85 | 63.06 ± 0.98 | +0.46 | blind |
| 13 | 100.79 ± 7.51 | **80.45** ± 0.57 | 101.36 ± 2.66 | +0.57 | blind |
| 15 | 112.08 ± 1.53 | **91.55** ± 1.58 | 117.36 ± 1.82 | +5.28 | blind |
| 50 | 412.89 ± 5.81 | **291.11** ± 4.15 | 484.42 ± 11.71 | +71.53 | blind |

**1. Reverse never crosses scan.** It ties at n=8/13 (gaps of 0.46/0.57 ns, inside the error bars — at 13 the scan cell's own ±7.51 is wider than the gap), then loses: +5.28 ns at 15, +71.53 ns (17%) at 50.

**2. The O(n²) mask build is the whole cost.** All-distinct is both the common case and dedupe's worst case: every live slot pays a full forward scan and finds nothing. The `dropped == 0` fast exit saves the compaction but not the scan — at n=50 that is 1225 hash compares for a result of zero.

**3. Blind stays the floor.** 29% under scan at n=50 (291 vs 413 ns), with reverse tracking 1.66× blind there. The reverse arm's remaining argument is a duplicate-heavy fill, where the compaction removes work for later slots — a population the bench grid does not produce and no call site has shown yet.

Faster-scan candidates (OR-reduction, tile-vs-tile, probe table) are filed in `kv-phase-14-dedupe.md` §Phase-2 candidates, scored against these numbers.

### The cursor window — the pooling verdict

*Provenance: CI round 62, 2026-12-05, JDK 25, arm64 + x86 legs (different runner hardware, different vector flags — ratios cancel the host). Sweep 5,8,13,30,50,100 · `-f 3 -wi 3 × 500ms -i 8 × 500ms` · `-prof gc`.*

`populateHolderCursor` / `refillHolderBare`, same capture, same recycled holder: the `beginBulk`/`endBulk` window against the holder's own put loop. This is the number phase 10 has to beat:

| n | arm64 | x86 |
| --: | --: | --: |
| 5 | 0.50 | 0.48 |
| 8 | 0.45 | 0.39 |
| 13 | 0.38 | 0.38 |
| 30 | 0.29 | 0.33 |
| 50 | 0.24 | 0.27 |
| 100 | 0.17 | 0.19 |

**The window is 2.1–2.5× cheaper than the bare put loop at n=5, and 5–6× cheaper by n=100**, on both microarchitectures, same direction, same shape. The ratio falls with n because the bare loop's cost grows with the scan while the window's does not.

### The allocation half

B/op per op at n=100, the size where the verdict is decided — identical on both runners:

| cell | B/op at n=100 | note |
| --- | --: | --- |
| `populateHolderCursor` | **0.005** | the cursor fill allocates nothing |
| `refillCursorSidecar*` / `refillFloorSidecarIL` | 0.006–0.008 | refills are free, as designed |
| `refillHolderBare` | 0.025 | the bare put loop, still free |
| `populateCursorSidecar` | 528 | one sidecar node per slot |
| `populateHolderCold` | 1712 | the cold path's growth copies |
| `populateFloorSidecarInterleaved` | 2264 | the interleaved floor arms allocate the most |

The sidecar's fill cost is structural: `CursorSidecar` pays 48 B/op per slot batch (48/80/144/272/528 at n=5..100, one allocation per 8 slots), `FloorSidecarInterleaved` 296 at n=5 rising to 2264. The cursor fill wins on time **and** allocates nothing — that combination is what makes it the shipping candidate.

### The grids

*Provenance: CI round 62, same legs as above. ns/op at 1 decimal, `*` = error bar ≥ 5% of the score (directional).*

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

### Presize — avoiding resize is the whole game

Like every hashmap: presize past the final size and the fill is the only cost. Resize is the enemy in both worlds — `HashMap` rehashes every bucket into a new table; the holder's `grow()` copies both arrays (`hashes` and `data`) and doubles. The difference is where the cost lands: the map's resize is amortised into the put that triggers it, while the holder's growth copies hit the cold path as allocation — `populateHolderCold` pays **1712 B/op at n=100** for the growth copies where the cursor fill pays **0.005**, nothing. The recycled path (`resetThenFill`) never grows after its first fill and sits at ~0 B/op at every occupancy.

So the guide's cells are presized by construction: the shape matrix presizes every target past `size` (no cell triggers a `grow()`), fnValues presizes to `occupancy`, and `growth.txt` prices `grow()` separately. The capacity cells — `presizeExact` / `presizeFloor16` / `lazyStart` / `constructEmpty` — price the initial-capacity question including the growth copies a lazy start pays; the bench's own rule is that the resize is the delta against `constructEmpty`. `presizedDirectFill` is the map control (a fresh map sized so it never rehashes, filled once). JDK 25 vs 27, same host: every n=13 and n=50 cell identical inside the bars — **the threshold is not a C2-version property**.

Two cautions:

- **The mirror is unchecked.** `SizingBench.shippedCapacity()` hand-copies `ArgumentImpl`'s formula — `Math.max( 8, Integer.highestOneBit( sizeHint + 7 ) << 1 )` — and nothing checks the copy. If core's formula moves, the cell lies.
- **`growth.txt` is smoke-grade.** `-f 4`, error bars up to ±370 on a 464 ns score at n=50. Read its deltas against `constructEmpty`, never its absolutes.

### Commands

```sh
# the fnValues arms - single capture, three arms, default occupancy grid
java -jar target/benchmarks.jar "SizingBench.fnValues" \
	-f 3 -wi 3 -i 3 -w 500ms -r 500ms -prof gc \
	-rf json -rff test-output/fnvalues-dedupe-fix.json \
	> test-output/fnvalues-dedupe-fix.txt

# the construction gate
java -jar target/benchmarks.jar "SizingBench.(putScan|putBlind|templateCopy|presize*)" \
	-p occupancy=0,1,4,13,50 -f 2 -wi 3 -i 3 \
	> test-output/phase6.txt
```

## footprint (support)

**Measured by** `FootprintBench.holder` / `linked` / `regular` / `chm` / `wrapped` / `sidecar`. Bytes per struct — the number that gates defaulting small structs to `TYPE_KV`. Capture: `test-output/footprint.txt`.

## What this does not answer

- **CHM.** Not in the shape grid. Flat at ~9 ns on reads from the earlier captures — between the bare maps and the holder on a `get`, beaten by the unbound holder on a `put`. It needs its own column only if the backend gate is ever reopened.
- **Order.** `arguments` is `TYPE_KV_LINKED`; nothing here measures declaration order end-to-end. That is `test/ScopeOrdering.cfc`.
- **Growth.** Ruled out by construction in the matrix; priced by `growth.txt`.
- **Conversion.** Once `convert()` fires the holder answers through a map, which the map columns already cover.
- **`local`'s exact shape.** The matrix's column 4 is it, but `local` is also array-backed before the bind, so the unbound holder column is the closer model.
- **A whole call shape.** Every cell here is one op per invocation on a freshly built structure. The production shape is dino / JFR.
- **Absolute ns off a CI runner.** Runners move 10–20% between runs; the ratios are the verdicts, the ns columns are shape.
